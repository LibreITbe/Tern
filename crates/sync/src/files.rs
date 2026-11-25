//! File storage listing: keep the cached folder tree up to date.

use tern_jmap::{JmapError, MailServer};
use tern_store::StateKind;

use crate::{SyncEngine, SyncError, with_db};

impl<S: MailServer> SyncEngine<S> {
    /// Bring the cached file tree up to date. Returns whether it changed.
    pub async fn sync_files(&self) -> Result<bool, SyncError> {
        if !self.server.supports_files() {
            return Ok(false);
        }
        let account = self.account.clone();
        let state = with_db(&self.db, move |s| s.state(&account, StateKind::FileNode)).await?;
        if let Some(since) = &state {
            match self.server.file_node_changes(since).await {
                Ok(ch) => {
                    if ch.changed.is_empty() && ch.destroyed.is_empty() && ch.new_state == *since {
                        return Ok(false);
                    }
                    let changed = !ch.changed.is_empty() || !ch.destroyed.is_empty();
                    let account = self.account.clone();
                    with_db(&self.db, move |s| {
                        s.apply_file_node_changes(
                            &account,
                            &ch.changed,
                            &ch.destroyed,
                            &ch.new_state,
                        )
                    })
                    .await?;
                    return Ok(changed);
                }
                Err(JmapError::CannotCalculateChanges) => {}
                Err(e) => return Err(e.into()),
            }
        }
        let all = self.server.all_file_nodes().await?;
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            s.replace_file_nodes(&account, &all.list, &all.state)
        })
        .await?;
        Ok(true)
    }
}
