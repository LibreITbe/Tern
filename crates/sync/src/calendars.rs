//! Calendars: keep the cached calendars and events up to date (read side;
//! changes go straight to the server from the app).

use tern_jmap::{JmapError, MailServer};
use tern_store::StateKind;

use crate::{SyncEngine, SyncError, with_db};

impl<S: MailServer> SyncEngine<S> {
    /// Returns whether anything changed.
    pub async fn sync_calendars(&self) -> Result<bool, SyncError> {
        if !self.server.supports_calendars() {
            return Ok(false);
        }
        let account = self.account.clone();
        let state = with_db(&self.db, move |s| {
            s.state(&account, StateKind::CalendarEvent)
        })
        .await?;
        if let Some(since) = &state {
            match self.server.event_changes(since).await {
                Ok(ch) => {
                    if ch.changed.is_empty() && ch.destroyed.is_empty() && ch.new_state == *since {
                        return Ok(false);
                    }
                    self.refresh_calendars().await?;
                    let account = self.account.clone();
                    with_db(&self.db, move |s| {
                        s.apply_event_changes(&account, &ch.changed, &ch.destroyed, &ch.new_state)
                    })
                    .await?;
                    return Ok(true);
                }
                Err(JmapError::CannotCalculateChanges) => {}
                Err(e) => return Err(e.into()),
            }
        }
        self.refresh_calendars().await?;
        let all = self.server.all_events().await?;
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            s.replace_events(&account, &all.list, &all.state)
        })
        .await?;
        Ok(true)
    }

    async fn refresh_calendars(&self) -> Result<(), SyncError> {
        let list = self.server.calendars().await?;
        let account = self.account.clone();
        with_db(&self.db, move |s| s.replace_calendars(&account, &list)).await
    }
}
