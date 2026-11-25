//! Domain types shared across Tern: accounts, mailboxes, threads, emails,
//! identities, and the common error type.
//!
//! Populated from milestone 2 onwards.

/// Name of the application, used for keyring service names, data directories, etc.
pub const APP_NAME: &str = "Tern";

/// Version of the Tern core crates.
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_is_set() {
        assert!(!VERSION.is_empty());
    }
}
