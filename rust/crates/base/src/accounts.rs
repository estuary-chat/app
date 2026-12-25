//! The account registry: every signed-in account of every network.
//!
//! Each account has a random local id and its own directory, `<data_dir>/accounts/<id>/`:
//! - `account.json` records which network owns the directory. It is written last when an account
//!   is added, so a directory without it is an abandoned sign-in and is deleted at startup.
//! - Everything else in the directory belongs to the network backend.
//!
//! Adding a network means implementing [`Backend`] (restore a saved account) and [`Network`]
//! (a live account); nothing here is network-specific.

use std::{
    path::{Path, PathBuf},
    sync::{Arc, Weak},
};

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use tokio::sync::{Mutex, watch};
use tracing::{info, warn};

use crate::{
    api::types::{Account, NetworkKind},
    error::CoreError,
    networks::Network,
    runtime,
};

const META_FILE: &str = "account.json";

/// Restores a network's saved accounts.
#[async_trait]
pub trait Backend: Send + Sync {
    fn kind(&self) -> NetworkKind;

    /// Re-opens a saved account and starts it. An error means the account can no longer be used
    /// (e.g. its storage is unreadable); it is then deleted and the user has to sign in again.
    async fn restore(&self, account: AccountHandle) -> Result<Arc<dyn Network>, CoreError>;
}

#[derive(Serialize, Deserialize)]
struct AccountMeta {
    network: NetworkKind,
    /// When the account was added (Unix milliseconds); orders the account list.
    #[serde(default)]
    created_ms: u64,
}

/// What a network needs to know about its place in the registry.
#[derive(Clone)]
pub struct AccountHandle {
    id: Arc<str>,
    dir: PathBuf,
    registry: Weak<AccountRegistry>,
}

impl AccountHandle {
    pub fn id(&self) -> &Arc<str> {
        &self.id
    }

    /// The account's private directory.
    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// The network ended the session by itself (revoked, unlinked from the phone): remove the
    /// account and its local data. Runs detached, because removing the account stops the network,
    /// which may own the task that calls this.
    pub fn forget(&self) {
        let (Some(registry), id) = (self.registry.upgrade(), self.id.clone()) else {
            return;
        };
        runtime::handle().spawn(async move {
            if let Err(e) = registry.remove(&id, false).await {
                warn!(account = %id, "cannot remove account: {e}");
            }
        });
    }
}

/// A directory for an account that is being created (a sign-in in progress). Deleted on drop
/// unless [`AccountRegistry::add`] took it over.
pub struct NewAccount {
    handle: AccountHandle,
    kind: NetworkKind,
    committed: bool,
}

impl NewAccount {
    pub fn handle(&self) -> &AccountHandle {
        &self.handle
    }
}

impl Drop for NewAccount {
    fn drop(&mut self) {
        if !self.committed {
            let _ = std::fs::remove_dir_all(&self.handle.dir);
        }
    }
}

pub struct AccountRegistry {
    dir: PathBuf,
    backends: Vec<Arc<dyn Backend>>,
    accounts: watch::Sender<Vec<Arc<dyn Network>>>,
    /// Serialises adding and removing accounts.
    lock: Mutex<()>,
}

impl AccountRegistry {
    pub fn new(dir: PathBuf, backends: Vec<Arc<dyn Backend>>) -> Arc<Self> {
        Arc::new(Self {
            dir,
            backends,
            accounts: watch::channel(Vec::new()).0,
            lock: Mutex::new(()),
        })
    }

    /// Live accounts, in the order they were added.
    pub fn list(&self) -> Vec<Arc<dyn Network>> {
        self.accounts.borrow().clone()
    }

    pub fn subscribe(&self) -> watch::Receiver<Vec<Arc<dyn Network>>> {
        self.accounts.subscribe()
    }

    pub fn get(&self, id: &str) -> Result<Arc<dyn Network>, CoreError> {
        self.accounts
            .borrow()
            .iter()
            .find(|network| &**network.id() == id)
            .cloned()
            .ok_or_else(|| CoreError::not_signed_in(format!("no account {id}")))
    }

    /// Restores all saved accounts and deletes leftovers of interrupted sign-ins.
    pub async fn restore(self: &Arc<Self>) -> Result<(), CoreError> {
        let _guard = self.lock.lock().await;
        tokio::fs::create_dir_all(&self.dir)
            .await
            .map_err(|e| CoreError::storage(format!("cannot create account directory: {e}")))?;

        let mut saved = Vec::new();
        let mut entries = tokio::fs::read_dir(&self.dir)
            .await
            .map_err(|e| CoreError::storage(format!("cannot list accounts: {e}")))?;
        while let Ok(Some(entry)) = entries.next_entry().await {
            let path = entry.path();
            let Some(id) = path
                .file_name()
                .and_then(|n| n.to_str())
                .map(Arc::<str>::from)
            else {
                continue;
            };
            if !entry.file_type().await.is_ok_and(|t| t.is_dir()) {
                continue;
            }
            match read_meta(&path).await {
                Some(meta) => saved.push((id, path, meta)),
                None => {
                    info!(account = %id, "deleting an unfinished sign-in");
                    remove_dir(&path).await;
                }
            }
        }
        // Oldest first, so the account list keeps a stable order across restarts.
        saved.sort_by(|a, b| {
            a.2.created_ms
                .cmp(&b.2.created_ms)
                .then_with(|| a.0.cmp(&b.0))
        });

        // Together: the app waits for all of them before it shows the chats. In order still.
        let restoring = saved.into_iter().map(|(id, dir, meta)| async move {
            let Some(backend) = self.backends.iter().find(|b| b.kind() == meta.network) else {
                warn!(account = %id, "no backend for {:?}; skipping", meta.network);
                return None;
            };
            let handle = AccountHandle {
                id: id.clone(),
                dir,
                registry: Arc::downgrade(self),
            };
            match backend.restore(handle).await {
                Ok(network) => {
                    info!(account = %id, network = ?meta.network, "restored account");
                    Some(network)
                }
                // Keep its data: the failure may be fixed by an update (e.g. a broken
                // migration), and deleting would lose the account for good.
                Err(e) => {
                    warn!(account = %id, "cannot restore account, skipping it: {e}");
                    None
                }
            }
        });
        let restored: Vec<Arc<dyn Network>> = futures_util::future::join_all(restoring)
            .await
            .into_iter()
            .flatten()
            .collect();
        // The same user signed in twice (e.g. the app stopped while a new sign-in replaced an
        // old one): keep the newest, drop the older copies.
        let mut kept: Vec<Arc<dyn Network>> = Vec::new();
        for network in restored.into_iter().rev() {
            let account = network.account().borrow().clone();
            let duplicate = !account.user_id.is_empty()
                && kept.iter().any(|k| {
                    let other = k.account().borrow().clone();
                    other.network == account.network && other.user_id == account.user_id
                });
            if duplicate {
                info!(account = %network.id(), "removing an older copy of a signed-in account");
                network.shutdown().await;
                remove_dir(&self.dir.join(&**network.id())).await;
            } else {
                kept.push(network);
            }
        }
        kept.reverse();
        self.accounts.send_replace(kept);
        Ok(())
    }

    /// Creates the directory for an account that is about to be signed in.
    pub async fn begin(self: &Arc<Self>, kind: NetworkKind) -> Result<NewAccount, CoreError> {
        let id = new_account_id()?;
        let dir = self.dir.join(&*id);
        tokio::fs::create_dir_all(&dir)
            .await
            .map_err(|e| CoreError::storage(format!("cannot create account directory: {e}")))?;
        Ok(NewAccount {
            handle: AccountHandle {
                id,
                dir,
                registry: Arc::downgrade(self),
            },
            kind,
            committed: false,
        })
    }

    /// Adds a freshly signed-in account. If the same user was already signed in on this network,
    /// the older copy is signed out and removed: the new session replaces it.
    pub async fn add(
        &self,
        mut new: NewAccount,
        network: Arc<dyn Network>,
    ) -> Result<Account, CoreError> {
        let replaced = {
            let _guard = self.lock.lock().await;
            write_meta(&new.handle.dir, new.kind).await?;
            new.committed = true;

            let account = network.account().borrow().clone();
            let mut replaced = Vec::new();
            self.accounts.send_modify(|accounts| {
                accounts.retain(|existing| {
                    let same = existing.kind() == account.network
                        && existing.account().borrow().user_id == account.user_id;
                    if same {
                        replaced.push(existing.clone());
                    }
                    !same
                });
                accounts.push(network.clone());
            });
            info!(account = %new.handle.id, network = ?account.network, "added account");
            replaced
        };
        for old in replaced {
            info!(account = %old.id(), "signing out the session this sign-in replaces");
            old.sign_out().await;
            remove_dir(&self.dir.join(&**old.id())).await;
        }
        Ok(network.account().borrow().clone())
    }

    /// Removes an account and deletes its local data. With `sign_out`, the session is first ended
    /// on the server too (best effort: local data is deleted regardless).
    pub async fn remove(&self, id: &str, sign_out: bool) -> Result<(), CoreError> {
        let network = {
            let _guard = self.lock.lock().await;
            let mut removed = None;
            self.accounts.send_if_modified(|accounts| {
                let index = accounts.iter().position(|n| &**n.id() == id);
                removed = index.map(|i| accounts.remove(i));
                removed.is_some()
            });
            removed.ok_or_else(|| CoreError::not_signed_in(format!("no account {id}")))?
        };
        if sign_out {
            network.sign_out().await;
        } else {
            network.shutdown().await;
        }
        remove_dir(&self.dir.join(id)).await;
        info!(account = %id, "removed account");
        Ok(())
    }
}

fn new_account_id() -> Result<Arc<str>, CoreError> {
    let mut bytes = [0u8; 10];
    getrandom::fill(&mut bytes)
        .map_err(|e| CoreError::storage(format!("no randomness for an account id: {e}")))?;
    Ok(bytes
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<String>()
        .into())
}

async fn read_meta(dir: &Path) -> Option<AccountMeta> {
    let bytes = tokio::fs::read(dir.join(META_FILE)).await.ok()?;
    match serde_json::from_slice(&bytes) {
        Ok(meta) => Some(meta),
        Err(e) => {
            warn!("unreadable {}: {e}", dir.join(META_FILE).display());
            None
        }
    }
}

async fn write_meta(dir: &Path, network: NetworkKind) -> Result<(), CoreError> {
    let created_ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX));
    let json = serde_json::to_vec(&AccountMeta {
        network,
        created_ms,
    })
    .map_err(|e| CoreError::storage(e.to_string()))?;
    let tmp = dir.join(format!("{META_FILE}.tmp"));
    tokio::fs::write(&tmp, json)
        .await
        .map_err(|e| CoreError::storage(format!("cannot write account record: {e}")))?;
    tokio::fs::rename(&tmp, dir.join(META_FILE))
        .await
        .map_err(|e| CoreError::storage(format!("cannot write account record: {e}")))
}

pub async fn remove_dir(path: &Path) {
    if let Err(e) = tokio::fs::remove_dir_all(path).await
        && e.kind() != std::io::ErrorKind::NotFound
    {
        warn!("cannot delete {}: {e}", path.display());
    }
}
