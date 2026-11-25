//! Local storage for Tern.
//!
//! For now this only holds the account list as a JSON file ([`AccountsFile`]).
//! The SQLite cache (schema, migrations, FTS5 index) arrives in milestone 4,
//! at which point accounts move into the database.

mod accounts;

pub use accounts::AccountsFile;

#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    #[error("could not read or write {path}: {source}")]
    Io {
        path: String,
        #[source]
        source: std::io::Error,
    },
    #[error("{path} is corrupt: {source}")]
    Corrupt {
        path: String,
        #[source]
        source: serde_json::Error,
    },
}
