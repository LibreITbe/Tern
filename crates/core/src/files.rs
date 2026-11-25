//! File storage (JMAP FileNode, still an IETF draft): folders and files as
//! Tern shows them, parsed from the server's node JSON.

use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileNode {
    pub id: String,
    /// None for top-level nodes.
    pub parent_id: Option<String>,
    pub name: String,
    pub is_folder: bool,
    /// File content (None for folders).
    pub blob_id: Option<String>,
    pub size: u64,
    pub media_type: Option<String>,
    /// Unix seconds.
    pub modified: i64,
}

/// "2026-11-25T20:23:00Z" → unix seconds (0 when missing or malformed).
pub fn parse_utc(s: &str) -> i64 {
    let (date, time) = s.split_once('T').unwrap_or((s, "00:00:00Z"));
    let Some(day) = crate::parse_date(date) else {
        return 0;
    };
    let mut parts = time.trim_end_matches('Z').split(':');
    let mut next = || {
        parts
            .next()
            .and_then(|p| p.get(..2))
            .and_then(|p| p.parse::<i64>().ok())
            .unwrap_or(0)
    };
    let (h, m, sec) = (next(), next(), next());
    day + h * 3600 + m * 60 + sec
}

impl FileNode {
    pub fn from_json(v: &Value) -> Option<FileNode> {
        Some(FileNode {
            id: v["id"].as_str()?.to_owned(),
            parent_id: v["parentId"].as_str().map(str::to_owned),
            name: v["name"].as_str().unwrap_or_default().to_owned(),
            is_folder: v["@type"] == "Directory" || (v["@type"].is_null() && v["blobId"].is_null()),
            blob_id: v["blobId"].as_str().map(str::to_owned),
            size: v["size"].as_u64().unwrap_or(0),
            media_type: v["mediaType"].as_str().map(str::to_owned),
            modified: v["modified"].as_str().map(parse_utc).unwrap_or(0),
        })
    }
}

/// Is this a usable file or folder name (the server has its own rules too)?
pub fn check_file_name(name: &str) -> Result<String, String> {
    let n = name.trim();
    if n.is_empty() {
        return Err("give it a name".into());
    }
    if n == "." || n == ".." {
        return Err(format!("not allowed as a name: {n}"));
    }
    if let Some(c) = n.chars().find(|c| {
        matches!(c, '/' | '\\' | '<' | '>' | ':' | '"' | '|' | '?' | '*') || c.is_control()
    }) {
        return Err(format!("names can't contain this character: {c}"));
    }
    if n.len() > 255 {
        return Err("that name is too long".into());
    }
    Ok(n.to_owned())
}

/// "report.pdf" → "report (2).pdf" (for name clashes).
pub fn numbered_name(name: &str, n: u32) -> String {
    match name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() => format!("{stem} ({n}).{ext}"),
        _ => format!("{name} ({n})"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn nodes_from_stalwart_json() {
        let dir = json!({"id": "b", "parentId": null, "@type": "Directory", "name": "Documents",
                         "modified": "2026-11-25T20:23:00Z"});
        let f = json!({"id": "c", "parentId": "b", "@type": "File", "blobId": "x", "size": 12,
                       "name": "notes.txt", "mediaType": "text/plain", "modified": "2026-11-25T20:23:09Z"});
        let d = FileNode::from_json(&dir).unwrap();
        assert!(d.is_folder && d.parent_id.is_none() && d.blob_id.is_none());
        let f = FileNode::from_json(&f).unwrap();
        assert!(!f.is_folder);
        assert_eq!(
            (f.parent_id.as_deref(), f.size, f.media_type.as_deref()),
            (Some("b"), 12, Some("text/plain"))
        );
        assert_eq!(f.modified - d.modified, 9);
        assert_eq!(parse_utc("1970-01-02T00:00:01Z"), 86_401);
        assert_eq!(parse_utc("nonsense"), 0);
        assert!(FileNode::from_json(&json!({"name": "no id"})).is_none());
    }

    #[test]
    fn names() {
        assert_eq!(check_file_name("  Report.pdf ").unwrap(), "Report.pdf");
        assert!(check_file_name("").is_err());
        assert!(check_file_name("..").is_err());
        assert!(check_file_name("a/b").unwrap_err().contains('/'));
        assert!(check_file_name("tab\there").is_err());
        assert!(check_file_name(&"x".repeat(256)).is_err());
        assert_eq!(numbered_name("report.pdf", 2), "report (2).pdf");
        assert_eq!(numbered_name("Makefile", 3), "Makefile (3)");
        assert_eq!(numbered_name(".bashrc", 2), ".bashrc (2)");
    }
}
