//! App-owned SQLite databases: the inbox index, WhatsApp messages, the Matrix message index.
//!
//! rusqlite on the same bundled SQLite that matrix-sdk uses. A [`Database`] is one file with one
//! connection behind a mutex; every query runs on Tokio's blocking pool, so callers just `await`.
//! Schemas are versioned with `PRAGMA user_version`: `migrations[i]` takes the schema from
//! version `i` to `i + 1`, inside a transaction.
//!
//! Files live in the app's private, non-backed-up storage and are not encrypted beyond Android's
//! file-based encryption (see decisions.md › "Storage and secrets").

use std::{
    path::PathBuf,
    sync::{Arc, Mutex, PoisonError},
};

use rusqlite::Connection;

use crate::error::CoreError;

/// SQLite's page cache per connection, in KiB. Small: the core's memory must stay bounded.
const CACHE_SIZE_KIB: i64 = 2048;
/// How big a database's write-ahead log may stay after a checkpoint, in bytes.
const JOURNAL_LIMIT_BYTES: i64 = 4 * 1024 * 1024;

#[derive(Clone)]
pub struct Database {
    conn: Arc<Mutex<Connection>>,
}

impl Database {
    /// Opens (creating if needed) the database at `path` and brings its schema up to date.
    pub async fn open(
        path: PathBuf,
        migrations: &'static [&'static str],
    ) -> Result<Self, CoreError> {
        tokio::task::spawn_blocking(move || Self::open_blocking(path, migrations))
            .await
            .map_err(|e| CoreError::storage(format!("database task failed: {e}")))?
    }

    /// [`Self::open`] on the calling thread, for callers outside the runtime.
    pub fn open_blocking(path: PathBuf, migrations: &[&str]) -> Result<Self, CoreError> {
        let mut conn = Connection::open(&path)
            .map_err(|e| CoreError::storage(format!("cannot open {}: {e}", path.display())))?;
        configure(&conn).map_err(storage_error)?;
        migrate(&mut conn, migrations)?;
        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
        })
    }

    /// Runs `f` with the connection on the blocking pool.
    pub async fn call<T, F>(&self, f: F) -> Result<T, CoreError>
    where
        F: FnOnce(&mut Connection) -> rusqlite::Result<T> + Send + 'static,
        T: Send + 'static,
    {
        let conn = self.conn.clone();
        tokio::task::spawn_blocking(move || {
            let mut conn = conn.lock().unwrap_or_else(PoisonError::into_inner);
            f(&mut conn)
        })
        .await
        .map_err(|e| CoreError::storage(format!("database task failed: {e}")))?
        .map_err(storage_error)
    }
}

/// Prepared statements each database keeps.
const STATEMENT_CACHE: usize = 64;

fn configure(conn: &Connection) -> rusqlite::Result<()> {
    conn.pragma_update(None, "journal_mode", "WAL")?;
    conn.pragma_update(None, "synchronous", "NORMAL")?;
    conn.pragma_update(None, "foreign_keys", "ON")?;
    conn.pragma_update(None, "cache_size", -CACHE_SIZE_KIB)?;
    // A write-ahead log that grew in a burst (history sync) is cut back after each checkpoint,
    // rather than keeping that size on disk.
    conn.pragma_update(None, "journal_size_limit", JOURNAL_LIMIT_BYTES)?;
    // Sorts and temporary results that don't fit the cache stay in memory, not in files.
    conn.pragma_update(None, "temp_store", "MEMORY")?;
    // rusqlite keeps 16 prepared statements; an account's busiest work alone uses more, and each
    // one dropped is parsed again.
    conn.set_prepared_statement_cache_capacity(STATEMENT_CACHE);
    Ok(())
}

fn migrate(conn: &mut Connection, migrations: &[&str]) -> Result<(), CoreError> {
    let version: usize = conn
        .pragma_query_value(None, "user_version", |row| row.get::<_, i64>(0))
        .map_err(storage_error)?
        .try_into()
        .unwrap_or(0);
    if version > migrations.len() {
        return Err(CoreError::storage(format!(
            "database schema {version} is newer than this app ({}); was the app downgraded?",
            migrations.len()
        )));
    }
    for (index, sql) in migrations.iter().enumerate().skip(version) {
        let tx = conn.transaction().map_err(storage_error)?;
        tx.execute_batch(sql).map_err(storage_error)?;
        tx.pragma_update(None, "user_version", index + 1)
            .map_err(storage_error)?;
        tx.commit().map_err(storage_error)?;
    }
    Ok(())
}

pub fn storage_error(error: rusqlite::Error) -> CoreError {
    CoreError::storage(error.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    const MIGRATIONS: &[&str] = &[
        "CREATE TABLE a (x INTEGER);",
        "ALTER TABLE a ADD COLUMN y TEXT;",
    ];

    #[tokio::test]
    async fn migrates_once_and_reopens() {
        let path = std::env::temp_dir().join(format!("estuary-store-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        let db = Database::open(path.clone(), MIGRATIONS).await.unwrap();
        db.call(|c| c.execute("INSERT INTO a (x, y) VALUES (1, 'one')", []))
            .await
            .unwrap();
        drop(db);
        let db = Database::open(path.clone(), MIGRATIONS).await.unwrap();
        let (count, version): (i64, i64) = db
            .call(|c| {
                let count = c.query_row("SELECT COUNT(*) FROM a", [], |r| r.get(0))?;
                let version = c.pragma_query_value(None, "user_version", |r| r.get(0))?;
                Ok((count, version))
            })
            .await
            .unwrap();
        assert_eq!((count, version), (1, 2));
        assert!(
            Database::open(path.clone(), &MIGRATIONS[..1])
                .await
                .is_err()
        );
        drop(db);
        let _ = std::fs::remove_file(&path);
    }
}
