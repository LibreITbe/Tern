//! JMAP file storage (FileNode, draft-ietf-jmap-filenode; Stalwart's
//! implementation) over raw calls.

use serde_json::{Map, Value, json};

use crate::server::{Changes, Snapshot};
use crate::{JmapClient, JmapError};

pub(crate) const FILES: &str = "urn:ietf:params:jmap:filenode";
const USING: [&str; 2] = ["urn:ietf:params:jmap:core", FILES];
const PAGE: usize = 200;

/// Why a FileNode change failed. `AlreadyExists` carries the existing node.
fn set_error(e: &Value) -> JmapError {
    let kind = e["type"].as_str().unwrap_or("error");
    let detail = e["description"]
        .as_str()
        .map(|d| format!(": {d}"))
        .unwrap_or_default();
    match kind {
        "alreadyExists" => {
            JmapError::Rejected("a file or folder with that name already exists here".into())
        }
        "nodeHasChildren" => JmapError::Rejected("the folder isn't empty".into()),
        _ => JmapError::Rejected(format!("{kind}{detail}")),
    }
}

impl JmapClient {
    /// The largest blob the server accepts in one upload.
    pub fn max_upload_size(&self) -> u64 {
        self.inner
            .session()
            .core_capabilities()
            .map(|c| c.max_size_upload() as u64)
            .unwrap_or(50_000_000)
    }

    pub fn supports_files(&self) -> bool {
        !self.mail_only && self.inner.session().has_capability(FILES)
    }

    fn files_account(&self) -> String {
        self.inner
            .session()
            .primary_accounts()
            .find(|(cap, _)| cap.as_str() == FILES)
            .map(|(_, id)| id.to_owned())
            .unwrap_or_else(|| self.mail_account_id.clone())
    }

    /// Every node, paged (query + get).
    pub async fn all_file_nodes(&self) -> Result<Snapshot<Value>, JmapError> {
        let account = self.files_account();
        let (mut list, mut state) = (Vec::new(), String::new());
        loop {
            let query = json!({ "accountId": account, "position": list.len(), "limit": PAGE });
            let get = json!({
                "accountId": account,
                "#ids": { "resultOf": "c0", "name": "FileNode/query", "path": "/ids" },
            });
            let r = self
                .raw_call(
                    &USING,
                    vec![("FileNode/query", query), ("FileNode/get", get)],
                )
                .await?;
            if state.is_empty() {
                state = r[1]["state"].as_str().unwrap_or_default().to_owned();
            }
            let n = r[0]["ids"].as_array().map_or(0, Vec::len);
            list.extend(r[1]["list"].as_array().cloned().unwrap_or_default());
            if n < PAGE {
                break;
            }
        }
        Ok(Snapshot { state, list })
    }

    pub async fn file_node_changes(&self, since: &str) -> Result<Changes<Value>, JmapError> {
        let account = self.files_account();
        let mut state = since.to_owned();
        let (mut changed, mut destroyed) = (Vec::<String>::new(), Vec::<String>::new());
        loop {
            let args = json!({ "accountId": account, "sinceState": state, "maxChanges": 500 });
            let r = self
                .raw_call(&USING, vec![("FileNode/changes", args)])
                .await
                .map_err(|e| match e {
                    JmapError::Rejected(m) if m.starts_with("cannotCalculateChanges") => {
                        JmapError::CannotCalculateChanges
                    }
                    other => other,
                })?;
            let ids = |k: &str| -> Vec<String> {
                r[0][k]
                    .as_array()
                    .map(|a| {
                        a.iter()
                            .filter_map(|v| v.as_str().map(str::to_owned))
                            .collect()
                    })
                    .unwrap_or_default()
            };
            for id in ids("created").into_iter().chain(ids("updated")) {
                destroyed.retain(|d| d != &id);
                if !changed.contains(&id) {
                    changed.push(id);
                }
            }
            for id in ids("destroyed") {
                changed.retain(|c| c != &id);
                destroyed.push(id);
            }
            state = r[0]["newState"].as_str().unwrap_or_default().to_owned();
            if !r[0]["hasMoreChanges"].as_bool().unwrap_or(false) {
                break;
            }
        }
        let mut nodes = Vec::new();
        for chunk in changed.chunks(PAGE) {
            let args = json!({ "accountId": account, "ids": chunk });
            let r = self.raw_call(&USING, vec![("FileNode/get", args)]).await?;
            nodes.extend(r[0]["list"].as_array().cloned().unwrap_or_default());
        }
        Ok(Changes {
            new_state: state,
            has_more: false,
            changed: nodes,
            destroyed,
        })
    }

    /// `FileNode/set`; a refused change comes back as its SetError object.
    async fn file_set_raw(&self, mut args: Value) -> Result<Result<Value, Value>, JmapError> {
        args["accountId"] = json!(self.files_account());
        let r = self.raw_call(&USING, vec![("FileNode/set", args)]).await?;
        for field in ["notCreated", "notUpdated", "notDestroyed"] {
            if let Some((_, e)) = r[0][field].as_object().and_then(|m| m.iter().next()) {
                return Ok(Err(e.clone()));
            }
        }
        Ok(Ok(r[0].clone()))
    }

    async fn file_set(&self, args: Value) -> Result<Value, JmapError> {
        self.file_set_raw(args).await?.map_err(|e| set_error(&e))
    }

    /// Like [`Self::create_file`], but a name that's taken becomes
    /// "name (2).ext", "name (3).ext", … Returns the id and the name used.
    pub async fn create_file_unique(
        &self,
        parent: Option<&str>,
        name: &str,
        blob_id: &str,
        media_type: &str,
    ) -> Result<(String, String), JmapError> {
        for n in 1..=50 {
            let candidate = if n == 1 {
                name.to_owned()
            } else {
                tern_core::numbered_name(name, n)
            };
            let r = self
                .file_set_raw(json!({ "create": { "n": {
                    "@type": "File", "name": candidate, "parentId": parent,
                    "blobId": blob_id, "mediaType": media_type,
                } } }))
                .await?;
            match r {
                Ok(v) => {
                    return Ok((
                        v["created"]["n"]["id"]
                            .as_str()
                            .unwrap_or_default()
                            .to_owned(),
                        candidate,
                    ));
                }
                Err(e) if e["type"] == "alreadyExists" => continue,
                Err(e) => return Err(set_error(&e)),
            }
        }
        Err(JmapError::Rejected(
            "too many files with that name here".into(),
        ))
    }

    /// New folder; returns its id.
    pub async fn create_folder(
        &self,
        parent: Option<&str>,
        name: &str,
    ) -> Result<String, JmapError> {
        let r = self
            .file_set(json!({ "create": { "n": { "@type": "Directory", "name": name, "parentId": parent } } }))
            .await?;
        Ok(r["created"]["n"]["id"]
            .as_str()
            .unwrap_or_default()
            .to_owned())
    }

    /// New file from a blob of this account (uploaded, or e.g. a mail attachment).
    pub async fn create_file(
        &self,
        parent: Option<&str>,
        name: &str,
        blob_id: &str,
        media_type: &str,
    ) -> Result<String, JmapError> {
        let r = self
            .file_set(json!({ "create": { "n": {
                "@type": "File", "name": name, "parentId": parent,
                "blobId": blob_id, "mediaType": media_type,
            } } }))
            .await?;
        Ok(r["created"]["n"]["id"]
            .as_str()
            .unwrap_or_default()
            .to_owned())
    }

    /// Rename and/or move a node (`parent`: Some(None) = to the top level).
    pub async fn update_file_node(
        &self,
        id: &str,
        name: Option<&str>,
        parent: Option<Option<&str>>,
    ) -> Result<(), JmapError> {
        let mut patch = Map::new();
        if let Some(n) = name {
            patch.insert("name".into(), json!(n));
        }
        if let Some(p) = parent {
            patch.insert("parentId".into(), json!(p));
        }
        self.file_set(json!({ "update": { id: patch } }))
            .await
            .map(|_| ())
    }

    /// The folder `name` in `parent`, created when missing. Stalwart (v1.2,
    /// verified) answers a clash with `alreadyExists` + `existingId`.
    pub async fn ensure_folder(
        &self,
        parent: Option<&str>,
        name: &str,
    ) -> Result<String, JmapError> {
        let r = self
            .file_set_raw(json!({ "create": { "n": {
                "@type": "Directory", "name": name, "parentId": parent,
            } } }))
            .await?;
        match r {
            Ok(v) => Ok(v["created"]["n"]["id"]
                .as_str()
                .unwrap_or_default()
                .to_owned()),
            Err(e) if e["type"] == "alreadyExists" && e["existingId"].is_string() => {
                Ok(e["existingId"].as_str().unwrap_or_default().to_owned())
            }
            Err(e) => Err(set_error(&e)),
        }
    }

    /// Write a small file: replaces the content of `existing` (or of a file
    /// with that name already there), else creates it. Returns the node id.
    /// Stalwart (v1.2, verified) replaces content with `FileNode/set update
    /// {blobId}` (size recomputed, the server keeps its own copy under a new
    /// blobId).
    pub async fn put_file(
        &self,
        parent: Option<&str>,
        name: &str,
        existing: Option<&str>,
        bytes: Vec<u8>,
        media_type: &str,
    ) -> Result<String, JmapError> {
        let blob = self.upload(bytes, media_type).await?;
        let blob = blob.as_str();
        let replace = |id: String| async move {
            self.file_set(json!({ "update": { id.as_str(): { "blobId": blob } } }))
                .await
                .map(|_| id)
        };
        if let Some(id) = existing {
            match replace(id.to_owned()).await {
                Ok(id) => return Ok(id),
                // Gone meanwhile (deleted elsewhere): create it again.
                Err(JmapError::Rejected(m)) if m.starts_with("notFound") => {}
                Err(e) => return Err(e),
            }
        }
        let r = self
            .file_set_raw(json!({ "create": { "n": {
                "@type": "File", "name": name, "parentId": parent,
                "blobId": blob, "mediaType": media_type,
            } } }))
            .await?;
        match r {
            Ok(v) => Ok(v["created"]["n"]["id"]
                .as_str()
                .unwrap_or_default()
                .to_owned()),
            Err(e) if e["type"] == "alreadyExists" && e["existingId"].is_string() => {
                replace(e["existingId"].as_str().unwrap_or_default().to_owned()).await
            }
            Err(e) => Err(set_error(&e)),
        }
    }

    /// One node's server JSON (None: not found).
    pub async fn file_node(&self, id: &str) -> Result<Option<Value>, JmapError> {
        let args = json!({ "accountId": self.files_account(), "ids": [id] });
        let r = self.raw_call(&USING, vec![("FileNode/get", args)]).await?;
        Ok(r[0]["list"].as_array().and_then(|l| l.first()).cloned())
    }

    /// Delete nodes (folders with everything in them when `recursive`).
    pub async fn destroy_file_nodes(
        &self,
        ids: &[String],
        recursive: bool,
    ) -> Result<(), JmapError> {
        self.file_set(json!({ "destroy": ids, "onDestroyRemoveChildren": recursive }))
            .await
            .map(|_| ())
    }
}
