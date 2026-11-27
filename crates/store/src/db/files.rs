//! File storage listing (the folder tree; file contents aren't cached).

use rusqlite::{OptionalExtension, Transaction, params};
use serde_json::Value;
use tern_core::FileNode;

use super::{Result, StateKind, Store, from_json, json};

fn put(tx: &Transaction, account: &str, node: &Value) -> Result<()> {
    let Some(n) = FileNode::from_json(node) else {
        return Ok(());
    };
    tx.execute(
        "INSERT INTO file_node (account, id, parent_id, data) VALUES (?1, ?2, ?3, ?4)
         ON CONFLICT (account, id) DO UPDATE SET parent_id = excluded.parent_id, data = excluded.data",
        params![account, n.id, n.parent_id, json(&n)],
    )?;
    Ok(())
}

fn save_state(tx: &Transaction, account: &str, state: &str) -> Result<()> {
    tx.execute(
        "INSERT INTO sync_state (account, kind, state) VALUES (?1, ?2, ?3)
         ON CONFLICT (account, kind) DO UPDATE SET state = excluded.state",
        params![account, StateKind::FileNode.as_str(), state],
    )?;
    Ok(())
}

impl Store {
    pub fn replace_file_nodes(
        &mut self,
        account: &str,
        nodes: &[Value],
        state: &str,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM file_node WHERE account = ?1", [account])?;
        for n in nodes {
            put(&tx, account, n)?;
        }
        save_state(&tx, account, state)?;
        tx.commit()?;
        Ok(())
    }

    pub fn apply_file_node_changes(
        &mut self,
        account: &str,
        changed: &[Value],
        destroyed: &[String],
        state: &str,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        for n in changed {
            put(&tx, account, n)?;
        }
        for id in destroyed {
            tx.execute(
                "DELETE FROM file_node WHERE account = ?1 AND id = ?2",
                params![account, id],
            )?;
        }
        save_state(&tx, account, state)?;
        tx.commit()?;
        Ok(())
    }

    fn nodes(&self, sql: &str, p: impl rusqlite::Params) -> Result<Vec<FileNode>> {
        let mut stmt = self.conn.prepare_cached(sql)?;
        let rows = stmt.query_map(p, |r| r.get::<_, String>(0))?;
        let mut out: Vec<FileNode> = rows.map(|r| from_json(&r?)).collect::<Result<_>>()?;
        // Folders first, then by name (case-insensitive).
        out.sort_by(|a, b| {
            b.is_folder
                .cmp(&a.is_folder)
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });
        Ok(out)
    }

    /// The contents of a folder (None: the top level).
    /// Every cached file and folder of an account.
    pub fn file_nodes(&self, account: &str) -> Result<Vec<FileNode>> {
        self.nodes("SELECT data FROM file_node WHERE account = ?1", [account])
    }

    pub fn file_children(&self, account: &str, parent: Option<&str>) -> Result<Vec<FileNode>> {
        match parent {
            Some(p) => self.nodes(
                "SELECT data FROM file_node WHERE account = ?1 AND parent_id = ?2",
                params![account, p],
            ),
            None => self.nodes(
                "SELECT data FROM file_node WHERE account = ?1 AND parent_id IS NULL",
                params![account],
            ),
        }
    }

    pub fn file_node(&self, account: &str, id: &str) -> Result<Option<FileNode>> {
        let data: Option<String> = self
            .conn
            .query_row(
                "SELECT data FROM file_node WHERE account = ?1 AND id = ?2",
                params![account, id],
                |r| r.get(0),
            )
            .optional()?;
        data.map(|d| from_json(&d)).transpose()
    }

    /// From the top level down to `id` (inclusive); empty if unknown.
    pub fn file_path(&self, account: &str, id: &str) -> Result<Vec<FileNode>> {
        let mut out = Vec::new();
        let mut next = Some(id.to_owned());
        while let Some(current) = next {
            let Some(node) = self.file_node(account, &current)? else {
                break;
            };
            next = node.parent_id.clone();
            out.push(node);
            if out.len() > 64 {
                break; // a cycle would be a server bug; don't loop forever
            }
        }
        out.reverse();
        Ok(out)
    }

    /// The total size of the cached files (bytes; folders count 0).
    pub fn files_size(&self, account: &str) -> Result<u64> {
        let total: i64 = self.conn.query_row(
            "SELECT COALESCE(SUM(json_extract(data, '$.size')), 0) FROM file_node WHERE account = ?1",
            [account],
            |r| r.get(0),
        )?;
        Ok(total.max(0) as u64)
    }

    /// Every folder (for "move to" / "save to" pickers).
    pub fn file_folders(&self, account: &str) -> Result<Vec<FileNode>> {
        Ok(self
            .nodes(
                "SELECT data FROM file_node WHERE account = ?1",
                params![account],
            )?
            .into_iter()
            .filter(|n| n.is_folder)
            .collect())
    }
}
