//! JMAP client wrapper for Tern.
//!
//! Wraps the `jmap-client` crate behind our own trait so it can be swapped or
//! extended with raw requests. Handles session discovery (`/.well-known/jmap`),
//! method batching with back-references, and push (EventSource / WebSocket).
//!
//! Populated from milestone 2 onwards.
