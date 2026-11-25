//! The long-running account session: connect, sync, listen for push, and
//! recover from network trouble with exponential backoff.

use std::future::Future;
use std::sync::Arc;
use std::time::Duration;

use futures_util::StreamExt;
use tern_jmap::{JmapClient, JmapError};

use crate::{Db, SyncEngine, SyncError, SyncReport};

/// EventSource keep-alive interval requested from the server.
const PING_SECONDS: u32 = 60;
/// Periodic sync even without push: a fallback, and our liveness check
/// (the EventSource parser swallows pings, so silence proves nothing).
const PERIODIC_SYNC: Duration = Duration::from_secs(5 * 60);
const BACKOFF_START: Duration = Duration::from_secs(2);
const BACKOFF_MAX: Duration = Duration::from_secs(5 * 60);

pub enum SessionEvent {
    /// A (re)connected engine; use it for on-demand fetches.
    Connected(Arc<SyncEngine<JmapClient>>),
    /// A sync finished and changed the cache.
    Synced(SyncReport),
    /// Lost the server; retrying after the given delay.
    Offline { message: String, retry_in: Duration },
    /// The server rejected the credentials; the session has stopped.
    AuthFailed(JmapError),
}

fn is_auth(e: &SyncError) -> bool {
    matches!(
        e,
        SyncError::Jmap(JmapError::Unauthorized | JmapError::TwoFactorRequired)
    )
}

/// Runs until the credentials are rejected (or the task is aborted).
/// `connect` is called for every (re)connection. Notifying `wake` asks for a
/// sync now (e.g. after a local action was queued); while offline it cuts the
/// backoff short so a reconnect is attempted right away.
pub async fn run_session<C, Fut>(
    connect: C,
    db: Db,
    account: String,
    wake: Arc<tokio::sync::Notify>,
    mut on_event: impl FnMut(SessionEvent) + Send,
) where
    C: Fn() -> Fut + Send,
    Fut: Future<Output = Result<JmapClient, JmapError>> + Send,
{
    let mut backoff = BACKOFF_START;
    loop {
        let error = match connect().await {
            Ok(client) => {
                let client = Arc::new(client);
                let engine = Arc::new(SyncEngine::new(client.clone(), db.clone(), account.clone()));
                on_event(SessionEvent::Connected(engine.clone()));
                connected(&client, &engine, &wake, &mut on_event, &mut backoff).await
            }
            Err(e) => SyncError::Jmap(e),
        };
        if is_auth(&error) {
            if let SyncError::Jmap(e) = error {
                on_event(SessionEvent::AuthFailed(e));
            }
            return;
        }
        on_event(SessionEvent::Offline {
            message: error.to_string(),
            retry_in: backoff,
        });
        tokio::select! {
            _ = tokio::time::sleep(backoff) => {}
            _ = wake.notified() => {}
        }
        backoff = (backoff * 2).min(BACKOFF_MAX);
    }
}

/// Sync, then follow push until something fails; returns that failure.
async fn connected(
    client: &JmapClient,
    engine: &SyncEngine<JmapClient>,
    wake: &tokio::sync::Notify,
    on_event: &mut (impl FnMut(SessionEvent) + Send),
    backoff: &mut Duration,
) -> SyncError {
    let mut sync = async || -> Result<(), SyncError> {
        let report = engine.sync_all().await?;
        if report.any() {
            on_event(SessionEvent::Synced(report));
        }
        Ok(())
    };
    if let Err(e) = sync().await {
        return e;
    }
    *backoff = BACKOFF_START;

    let mut stream = match client.push_events(PING_SECONDS).await {
        Ok(s) => s,
        Err(e) => return e.into(),
    };
    let mut periodic = tokio::time::interval(PERIODIC_SYNC);
    periodic.tick().await; // the first tick is immediate
    loop {
        tokio::select! {
            event = stream.next() => match event {
                Some(Ok(_change)) => {
                    if let Err(e) = sync().await {
                        return e;
                    }
                }
                Some(Err(e)) => return e.into(),
                None => return SyncError::Jmap(JmapError::Network("push connection closed".into())),
            },
            _ = periodic.tick() => {
                if let Err(e) = sync().await {
                    return e;
                }
            }
            _ = wake.notified() => {
                if let Err(e) = sync().await {
                    return e;
                }
            }
        }
    }
}
