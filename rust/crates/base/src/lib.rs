//! What Estuary's crates share: the unified API types, the error type, the account registry, the
//! network traits and the infrastructure every backend needs.
//!
//! estuary-core (the library Kotlin loads) is built from this crate, one crate per network
//! (estuary-matrix, estuary-whatsapp) and its own API layer. Keeping these apart lets them be
//! type-checked in parallel, and an edit to one network doesn't recheck the other.
//!
//! - `api`       the unified types ([`api::types`]) and other data the API returns; exported to
//!   Kotlin by estuary-core (see `estuary_ffi`)
//! - `error`     [`CoreError`], returned by every fallible call
//! - `accounts`  the account registry: every signed-in account of every network
//! - `networks`  the `Network` / `NetworkTimeline` traits each backend implements
//! - `search`    full-text message search helpers shared by the networks
//! - `store`     app-owned SQLite (the inbox index, WhatsApp messages, message indexes)
//! - `runtime`   the single Tokio runtime shared by every backend
//! - `secrets`   keys for the encrypted local stores
//! - `og`, `vcard`, `util`: link previews, contact cards and small helpers

pub mod accounts;
pub mod api;
pub mod error;
pub mod networks;
pub mod og;
pub mod redact;
pub mod runtime;
pub mod search;
pub mod secrets;
pub mod site;
pub mod store;
pub mod util;
pub mod vcard;

pub use error::CoreError;
