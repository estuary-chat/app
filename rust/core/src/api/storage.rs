//! Storage: which chat each downloaded file is from, how much each chat's files take, and
//! clearing them.
//!
//! The media cache names a file by a hash of its source, which says nothing of its chat. So the
//! chats' timelines note which chat each file they show is from (in memory), and a download
//! records it in the account's cache folder ([`INDEX`], a line per file). Networks that can list
//! their files (WhatsApp, from its message store) fill in files downloaded before Estuary kept
//! track; the rest show as "other files".

use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::{LazyLock, Mutex, PoisonError},
    time::UNIX_EPOCH,
};

use super::{EstuaryCore, Shared, cache_name};
use crate::{error::CoreError, runtime};
use estuary_base::api::types::{
    EventContent, MessageBody, TimelineDiff, TimelineItem, TimelineItemContent,
};

/// The account's record of which chat its cached files are from: `<file>\t<chat>` lines.
pub(crate) const INDEX: &str = "chats.idx";

/// Sources noted from timelines, by a hash of account and source → chat; forgotten all at once
/// past this.
const MAX_NOTED: usize = 20_000;

static NOTED: LazyLock<Mutex<HashMap<u64, String>>> = LazyLock::new(Default::default);

fn noted() -> std::sync::MutexGuard<'static, HashMap<u64, String>> {
    NOTED.lock().unwrap_or_else(PoisonError::into_inner)
}

/// A source's key in [`NOTED`]: a hash rather than the source itself (an encrypted Matrix file's
/// source is JSON of half a kilobyte, its keys included, kept in memory for no reason). Only
/// in memory, so the hasher's fixed keys are fine; a clash of 64-bit hashes only misfiles a file.
fn noted_key(account: &str, source: &str) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    account.hash(&mut hasher);
    source.hash(&mut hasher);
    hasher.finish()
}

/// Notes which chat the files of a timeline's new items are from.
pub(crate) fn note_media(account: &str, chat: &str, diffs: &[TimelineDiff]) {
    let mut sources = Vec::new();
    let mut add = |item: &TimelineItem| {
        if let TimelineItemContent::Event { event } = &item.content
            && let EventContent::Message {
                body: MessageBody::Media { media: Some(media), .. },
            } = &event.content
        {
            sources.push(media.source.clone());
            sources.extend(media.thumbnail.clone());
        }
    };
    for diff in diffs {
        match diff {
            TimelineDiff::Reset { items } | TimelineDiff::Append { items } => items.iter().for_each(&mut add),
            TimelineDiff::PushFront { item }
            | TimelineDiff::PushBack { item }
            | TimelineDiff::Insert { item, .. }
            | TimelineDiff::Set { item, .. } => add(item),
            _ => {}
        }
    }
    if sources.is_empty() {
        return;
    }
    let mut noted = noted();
    if noted.len() > MAX_NOTED {
        noted.clear();
    }
    for source in sources {
        noted.insert(noted_key(account, &source), chat.to_owned());
    }
}

/// The chat a WhatsApp media source names (`[t␟]chat␟id`).
fn chat_in_source(source: &str) -> Option<&str> {
    let rest = source.strip_prefix("t\u{1f}").unwrap_or(source);
    let (chat, _id) = rest.split_once('\u{1f}')?;
    chat.contains('@').then_some(chat)
}

/// Records which chat the file just downloaded into `dir` for `source` is from, if known.
pub(crate) async fn note_download(dir: &Path, account: &str, source: &str) {
    let chat = noted()
        .get(&noted_key(account, source))
        .cloned()
        .or_else(|| chat_in_source(source).map(str::to_owned));
    let Some(chat) = chat else { return };
    let line = format!("{}\t{chat}\n", cache_name(source));
    let path = dir.join(INDEX);
    let _ = tokio::task::spawn_blocking(move || {
        use std::io::Write;
        std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(path)
            .and_then(|mut file| file.write_all(line.as_bytes()))
    })
    .await;
}

/// How much one chat's downloaded files take.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ChatStorage {
    pub account_id: String,
    /// `None`: files whose chat isn't known (downloaded before Estuary kept track, or of a chat
    /// that is gone).
    pub chat_id: Option<String>,
    pub bytes: u64,
    pub files: u32,
}

/// What a cached file is, from its first bytes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CachedKind {
    Image,
    Video,
    Audio,
    Document,
    Other,
}

/// A downloaded file.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct CachedFile {
    /// Its name in the cache (pass it to `delete_cached_files`).
    pub name: String,
    pub path: String,
    pub bytes: u64,
    /// When it was downloaded (Unix ms).
    pub downloaded_ms: u64,
    pub kind: CachedKind,
}

/// What the cache holds besides chats' files.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct StorageUsage {
    /// Downloaded files, by chat, biggest first.
    pub chats: Vec<ChatStorage>,
    /// Profile pictures.
    pub avatar_bytes: u64,
    /// Copies the app made of files to send them (deleted after a week).
    pub sending_bytes: u64,
}

struct Scanned {
    name: String,
    path: PathBuf,
    bytes: u64,
    modified_ms: u64,
    chat: Option<String>,
}

/// The account's cached files, each with its chat if known. Rewrites the index so it lists only
/// files that are there, with what was learned from the network.
async fn scan(shared: &Shared, account: &str) -> Vec<Scanned> {
    let dir = shared.cache_dir.join("media").join(account);
    let index_path = dir.join(INDEX);
    let mut chats: HashMap<String, String> = tokio::fs::read_to_string(&index_path)
        .await
        .unwrap_or_default()
        .lines()
        .filter_map(|line| line.split_once('\t'))
        .map(|(file, chat)| (file.to_owned(), chat.to_owned()))
        .collect();
    let mut files = Vec::new();
    let Ok(mut entries) = tokio::fs::read_dir(&dir).await else {
        return files;
    };
    while let Ok(Some(entry)) = entries.next_entry().await {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name == INDEX || name.ends_with(".part") {
            continue;
        }
        let Ok(meta) = entry.metadata().await else { continue };
        if !meta.is_file() {
            continue;
        }
        let modified_ms = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map_or(0, |d| u64::try_from(d.as_millis()).unwrap_or(0));
        files.push(Scanned {
            name,
            path: entry.path(),
            bytes: meta.len(),
            modified_ms,
            chat: None,
        });
    }
    // Files the index doesn't know: their chat from the network's list of files, if it has one.
    if files.iter().any(|f| !chats.contains_key(&f.name))
        && let Ok(network) = shared.accounts.get(account)
    {
        for (chat, source) in network.media_sources().await {
            chats.entry(cache_name(&source)).or_insert(chat);
        }
    }
    let mut index = String::new();
    for file in &mut files {
        file.chat = chats.get(&file.name).cloned();
        if let Some(chat) = &file.chat {
            index.push_str(&file.name);
            index.push('\t');
            index.push_str(chat);
            index.push('\n');
        }
    }
    let _ = tokio::fs::write(&index_path, index).await;
    files
}

/// The total size of the files under `dir`.
async fn size_of(dir: PathBuf) -> u64 {
    let mut total = 0;
    let mut stack = vec![dir];
    while let Some(dir) = stack.pop() {
        let Ok(mut entries) = tokio::fs::read_dir(&dir).await else { continue };
        while let Ok(Some(entry)) = entries.next_entry().await {
            let Ok(meta) = entry.metadata().await else { continue };
            if meta.is_dir() {
                stack.push(entry.path());
            } else {
                total += meta.len();
            }
        }
    }
    total
}

/// What a file is, from its first bytes.
fn kind_of(path: &Path) -> CachedKind {
    use std::io::Read;
    let mut head = [0u8; 12];
    let read = std::fs::File::open(path)
        .and_then(|mut file| file.read(&mut head))
        .unwrap_or(0);
    let head = &head[..read];
    let starts = |magic: &[u8]| head.starts_with(magic);
    let webp = starts(b"RIFF") && head.get(8..12) == Some(b"WEBP");
    if starts(&[0xff, 0xd8, 0xff]) || starts(b"\x89PNG") || starts(b"GIF8") || webp {
        CachedKind::Image
    } else if head.get(4..8) == Some(b"ftyp") {
        // MP4 and its kin; M4A is sound.
        if head.get(8..11) == Some(b"M4A") {
            CachedKind::Audio
        } else {
            CachedKind::Video
        }
    } else if starts(b"OggS") || starts(b"ID3") || starts(&[0xff, 0xfb]) || starts(b"fLaC") {
        CachedKind::Audio
    } else if starts(b"%PDF") || starts(b"PK\x03\x04") {
        CachedKind::Document
    } else if starts(&[0x1a, 0x45, 0xdf, 0xa3]) {
        CachedKind::Video
    } else {
        CachedKind::Other
    }
}

/// A plain file name (no folders), so deleting stays inside the account's cache folder.
fn plain_name(name: &str) -> bool {
    !name.is_empty()
        && name != INDEX
        && !name.contains(['/', '\\'])
        && name != "."
        && name != ".."
}

#[uniffi::export]
impl EstuaryCore {
    /// How much space downloaded files take, by chat, biggest first.
    pub async fn storage_usage(&self) -> Result<StorageUsage, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let media = shared.cache_dir.join("media");
            let mut accounts = Vec::new();
            if let Ok(mut entries) = tokio::fs::read_dir(&media).await {
                while let Ok(Some(entry)) = entries.next_entry().await {
                    if entry.metadata().await.is_ok_and(|m| m.is_dir()) {
                        accounts.push(entry.file_name().to_string_lossy().into_owned());
                    }
                }
            }
            let mut chats: HashMap<(String, Option<String>), (u64, u32)> = HashMap::new();
            for account in accounts {
                for file in scan(&shared, &account).await {
                    let entry = chats.entry((account.clone(), file.chat)).or_default();
                    entry.0 += file.bytes;
                    entry.1 += 1;
                }
            }
            let mut chats: Vec<ChatStorage> = chats
                .into_iter()
                .map(|((account_id, chat_id), (bytes, files))| ChatStorage {
                    account_id,
                    chat_id,
                    bytes,
                    files,
                })
                .collect();
            chats.sort_by_key(|c| std::cmp::Reverse(c.bytes));
            Ok(StorageUsage {
                chats,
                avatar_bytes: size_of(shared.cache_dir.join("avatars")).await,
                sending_bytes: size_of(shared.cache_dir.join("outgoing")).await,
            })
        })
        .await
    }

    /// The downloaded files of chat `chat_id` (`None`: those whose chat isn't known), newest
    /// first.
    pub async fn chat_cached_files(
        &self,
        account_id: String,
        chat_id: Option<String>,
    ) -> Result<Vec<CachedFile>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let files: Vec<Scanned> = scan(&shared, &account_id)
                .await
                .into_iter()
                .filter(|f| f.chat == chat_id)
                .collect();
            let mut files = tokio::task::spawn_blocking(move || {
                files
                    .into_iter()
                    .map(|f| CachedFile {
                        kind: kind_of(&f.path),
                        name: f.name,
                        path: f.path.to_string_lossy().into_owned(),
                        bytes: f.bytes,
                        downloaded_ms: f.modified_ms,
                    })
                    .collect::<Vec<_>>()
            })
            .await
            .map_err(|e| CoreError::storage(format!("cannot list the files: {e}")))?;
            files.sort_by_key(|f| std::cmp::Reverse(f.downloaded_ms));
            Ok(files)
        })
        .await
    }

    /// Deletes downloaded files of an account (names from `chat_cached_files`). The messages stay,
    /// and their files can be downloaded again while the network keeps them. Returns the bytes
    /// freed.
    pub async fn delete_cached_files(
        &self,
        account_id: String,
        names: Vec<String>,
    ) -> Result<u64, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            if !plain_name(&account_id) {
                return Err(CoreError::invalid_argument("not an account"));
            }
            let dir = shared.cache_dir.join("media").join(&account_id);
            let mut freed = 0;
            for name in names.iter().filter(|n| plain_name(n)) {
                let path = dir.join(name);
                let size = tokio::fs::metadata(&path).await.map(|m| m.len()).unwrap_or(0);
                if tokio::fs::remove_file(&path).await.is_ok() {
                    freed += size;
                }
            }
            Ok(freed)
        })
        .await
    }
}
