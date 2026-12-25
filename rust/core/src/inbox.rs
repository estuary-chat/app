//! The unified inbox: every chat of every account in one SQLite table (`inbox.db` in the data
//! directory), plus the accounts' spaces.
//!
//! Networks don't know about it. [`Inbox::mirror`] follows each account's chat and space streams
//! and writes only what changed; the UI reads from the database alone, a page at a time with the
//! filters applied in SQL ([`Inbox::subscribe`]). Because the index persists, the inbox is there
//! at startup before any network has reconnected, and an account that can't connect keeps its
//! chats.
//!
//! Message search ([`Inbox::search_messages`]) runs on every account's own message index (see
//! [`crate::search`]) and fills in the chats from this one.

use std::{
    collections::{HashMap, HashSet},
    path::PathBuf,
    sync::Arc,
    time::Duration,
};

use futures_util::StreamExt;
use rusqlite::{Connection, OptionalExtension, Row, ToSql, params, params_from_iter, types::Type};
use serde::{Serialize, de::DeserializeOwned};
use tokio::{sync::watch, task::JoinHandle};
use tracing::warn;

use crate::{
    api::types::{
        ChatKind, ChatRef, ChatSummary, InboxListener, InboxPage, InboxQuery, MessageBody,
        MessageSearchHit, MessageSearchPage, NetworkKind, SpaceListListener, SpaceSummary,
        StarredMessage, UndecryptableReason,
    },
    error::CoreError,
    networks::{Network, NetworkSpace, StarChange},
    runtime::{self, AbortOnDrop},
    search::{self, MessageMatch, MessageQuery},
    store::Database,
};

// One schema for a fresh 0.1 install. From here on migrations are append-only: add a new entry
// at the end, never edit or insert before an existing one (stores past it would skip it).
const MIGRATIONS: &[&str] = &[
    r"
    CREATE TABLE chats (
        account_id TEXT NOT NULL,
        chat_id TEXT NOT NULL,
        network TEXT NOT NULL,
        name TEXT NOT NULL,
        -- The name folded for search: lowercase, without accents.
        name_key TEXT NOT NULL,
        avatar_url TEXT,
        is_direct INTEGER NOT NULL,
        last_activity_ms INTEGER,
        unread_count INTEGER NOT NULL,
        mention_count INTEGER NOT NULL,
        marked_unread INTEGER NOT NULL,
        -- JSON of ChatPreview and ChatInvite.
        preview TEXT,
        invite TEXT,
        -- Element X style filters (Matrix tags; WhatsApp pin and archive).
        is_favourite INTEGER NOT NULL DEFAULT 0,
        is_low_priority INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (account_id, chat_id)
    ) WITHOUT ROWID;
    CREATE INDEX chats_by_activity ON chats (last_activity_ms);
    CREATE TABLE spaces (
        account_id TEXT NOT NULL,
        space_id TEXT NOT NULL,
        network TEXT NOT NULL,
        name TEXT NOT NULL,
        avatar_url TEXT,
        member_count INTEGER NOT NULL,
        is_top_level INTEGER NOT NULL,
        PRIMARY KEY (account_id, space_id)
    ) WITHOUT ROWID;
    CREATE TABLE space_children (
        account_id TEXT NOT NULL,
        space_id TEXT NOT NULL,
        child_id TEXT NOT NULL,
        PRIMARY KEY (account_id, space_id, child_id)
    ) WITHOUT ROWID;
    -- Starred messages (a copy, so they show without loading the chat).
    CREATE TABLE starred (
        account_id TEXT NOT NULL,
        chat_id TEXT NOT NULL,
        event_id TEXT NOT NULL,
        network TEXT NOT NULL,
        chat_name TEXT,
        sender_name TEXT,
        is_own INTEGER NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        body TEXT NOT NULL,
        starred_ms INTEGER NOT NULL,
        PRIMARY KEY (account_id, chat_id, event_id)
    ) WITHOUT ROWID;
    -- Messages deleted for the user only, where the network can't (Matrix).
    CREATE TABLE hidden (
        account_id TEXT NOT NULL,
        chat_id TEXT NOT NULL,
        event_id TEXT NOT NULL,
        PRIMARY KEY (account_id, chat_id, event_id)
    ) WITHOUT ROWID;
",
    r"
    -- 0.2.0: muted chats get a mark in the list.
    ALTER TABLE chats ADD COLUMN is_muted INTEGER NOT NULL DEFAULT 0;
",
    r"
    -- 0.7.0: WhatsApp channels, a kind of chat of their own (filtered apart from groups).
    ALTER TABLE chats ADD COLUMN is_channel INTEGER NOT NULL DEFAULT 0;
",
];

/// Lets bursts of writes (initial sync, history import, catching up after a while) settle before
/// subscriptions query again: each query rebuilds its whole page and hands it to the app.
const REFRESH_DELAY: Duration = Duration::from_millis(250);

/// Upper bound on one page of message search results.
const MAX_SEARCH_PAGE: u32 = 200;

const CHAT_COLUMNS: &str = "c.account_id, c.chat_id, c.network, c.name, c.avatar_url, \
                            c.is_direct, c.last_activity_ms, c.unread_count, c.mention_count, \
                            c.marked_unread, c.preview, c.invite, c.is_favourite, \
                            c.is_low_priority, c.is_muted, c.is_channel";

pub(crate) struct Inbox {
    db: Database,
    /// Bumped after every write that changed something; subscriptions query again.
    version: watch::Sender<u64>,
    /// Bumped with it for a change the user just made: subscriptions query again at once.
    urgent: watch::Sender<u64>,
}

impl Inbox {
    /// Opens (or creates) the index. Blocking file I/O.
    pub(crate) fn open(path: PathBuf) -> Result<Arc<Self>, CoreError> {
        Ok(Arc::new(Self {
            db: Database::open_blocking(path, MIGRATIONS)?,
            version: watch::channel(0).0,
            urgent: watch::channel(0).0,
        }))
    }

    fn changed(&self) {
        self.version.send_modify(|v| *v = v.wrapping_add(1));
    }

    /// Shows a chat as read right away, ahead of its network's own update (which says the same).
    pub(crate) async fn mark_read(&self, chat: ChatRef) -> Result<(), CoreError> {
        let changed = self
            .db
            .call(move |conn| {
                conn.execute(
                    "UPDATE chats SET unread_count = 0, mention_count = 0, marked_unread = 0
                     WHERE account_id = ?1 AND chat_id = ?2
                       AND (unread_count > 0 OR mention_count > 0 OR marked_unread)",
                    [&chat.account_id, &chat.id],
                )
            })
            .await?;
        if changed > 0 {
            self.urgent.send_modify(|v| *v = v.wrapping_add(1));
            self.changed();
        }
        Ok(())
    }

    /// Keeps the index equal to the chats and spaces of the accounts in `accounts` until the
    /// returned guard is dropped. Start it once the saved accounts are restored: rows of accounts
    /// that aren't in the registry then (or leave it later) are deleted.
    pub(crate) fn mirror(
        self: &Arc<Self>,
        accounts: watch::Receiver<Vec<Arc<dyn Network>>>,
    ) -> AbortOnDrop<()> {
        runtime::spawn_guarded(mirror(self.clone(), accounts))
    }

    /// Streams the first `limit` chats matching `query` to `listener`: now, and whenever they
    /// change.
    pub(crate) fn subscribe(
        self: &Arc<Self>,
        query: InboxQuery,
        limit: u32,
        listener: Arc<dyn InboxListener>,
    ) -> JoinHandle<()> {
        self.watch(
            move |conn| page(conn, &query, limit),
            move |page| listener.on_inbox(page),
        )
    }

    /// Streams all spaces (top-level ones first, then by name) to `listener`, like
    /// [`Self::subscribe`].
    pub(crate) fn subscribe_spaces(
        self: &Arc<Self>,
        listener: Arc<dyn SpaceListListener>,
    ) -> JoinHandle<()> {
        self.watch(spaces, move |spaces| listener.on_spaces(spaces))
    }

    /// Runs `query` now and after every change, and hands its result to `deliver` whenever it
    /// differs from the last one.
    fn watch<T, Q, D>(self: &Arc<Self>, query: Q, deliver: D) -> JoinHandle<()>
    where
        T: PartialEq + Clone + Send + 'static,
        Q: Fn(&mut Connection) -> rusqlite::Result<T> + Clone + Send + 'static,
        D: Fn(T) + Send + 'static,
    {
        let inbox = self.clone();
        let mut version = self.version.subscribe();
        let mut urgent = self.urgent.subscribe();
        runtime::handle().spawn(async move {
            let mut last: Option<T> = None;
            loop {
                version.mark_unchanged();
                urgent.mark_unchanged();
                match inbox.db.call(query.clone()).await {
                    Ok(value) if last.as_ref() != Some(&value) => {
                        deliver(value.clone());
                        last = Some(value);
                    }
                    Ok(_) => {}
                    Err(e) => warn!("cannot read the inbox index: {e}"),
                }
                if version.changed().await.is_err() {
                    return;
                }
                tokio::select! {
                    () = tokio::time::sleep(REFRESH_DELAY) => {}
                    _ = urgent.changed() => {}
                }
            }
        })
    }

    /// Searches the messages of `networks` for `text` (see [`search::match_expression`]), newest
    /// first, `limit` per page. `before_ms` continues from a previous page.
    pub(crate) async fn search_messages(
        &self,
        networks: Vec<Arc<dyn Network>>,
        text: &str,
        before_ms: Option<u64>,
        limit: u32,
    ) -> Result<MessageSearchPage, CoreError> {
        self.search_in(networks, None, text, before_ms, limit).await
    }

    /// Like [`Self::search_messages`], only in chat `chat_id` when given (pass its network).
    pub(crate) async fn search_in(
        &self,
        networks: Vec<Arc<dyn Network>>,
        chat_id: Option<String>,
        text: &str,
        before_ms: Option<u64>,
        limit: u32,
    ) -> Result<MessageSearchPage, CoreError> {
        let Some(expression) = search::match_expression(text) else {
            return Ok(MessageSearchPage {
                hits: Vec::new(),
                next_before_ms: None,
            });
        };
        let limit = limit.clamp(1, MAX_SEARCH_PAGE);
        // One more than a page: if any is left over after merging, there are more.
        let query = MessageQuery {
            expression,
            words: search::search_words(text),
            before_ms: before_ms.map(|ms| i64::try_from(ms).unwrap_or(i64::MAX)),
            limit: limit + 1,
            chat_id,
        };
        let results = futures_util::future::join_all(networks.iter().map(|network| {
            let query = &query;
            async move { (network.id().clone(), network.search_messages(query).await) }
        }))
        .await;

        let mut found = Vec::new();
        let mut failure = None;
        for (account, result) in results {
            match result {
                Ok(matches) => found.extend(matches.into_iter().map(|m| (account.clone(), m))),
                Err(e) => {
                    warn!(account = %account, "message search failed: {e}");
                    failure = Some(e);
                }
            }
        }
        if found.is_empty()
            && let Some(e) = failure
        {
            return Err(e);
        }
        let (found, next_before_ms) = newest_first(found, limit);

        let keys: Vec<(String, String)> = found
            .iter()
            .map(|(account, m)| (account.to_string(), m.chat_id.clone()))
            .collect();
        let chats = self.db.call(move |conn| chats_by_key(conn, keys)).await?;
        // Matches in chats that are no longer in the inbox (e.g. left) are dropped.
        let hits = found
            .into_iter()
            .filter_map(|(account, m)| {
                let chat = chats.get(&(account.to_string(), m.chat_id))?.clone();
                Some(MessageSearchHit {
                    chat,
                    event_id: m.event_id,
                    sender_id: m.sender_id,
                    sender_name: m.sender_name,
                    is_own: m.is_own,
                    timestamp_ms: u64::try_from(m.timestamp_ms).unwrap_or(0),
                    snippet: m.snippet,
                })
            })
            .collect();
        Ok(MessageSearchPage {
            hits,
            next_before_ms,
        })
    }

    /// Deletes the rows of every account not in `live`.
    async fn retain_accounts(&self, live: Vec<String>) -> Result<(), CoreError> {
        let ids = to_json(&live).map_err(crate::store::storage_error)?;
        let removed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let mut removed = 0;
                for table in ["chats", "spaces", "space_children"] {
                    removed += tx.execute(
                        &format!(
                            "DELETE FROM {table}
                             WHERE account_id NOT IN (SELECT value FROM json_each(?1))"
                        ),
                        [&ids],
                    )?;
                }
                tx.commit()?;
                Ok(removed)
            })
            .await?;
        if removed > 0 {
            self.changed();
        }
        Ok(())
    }

    /// Makes the account's chats in the index equal to `chats`.
    async fn write_chats(
        &self,
        account: &Arc<str>,
        chats: Vec<ChatSummary>,
        state: &mut Indexed,
    ) -> Result<(), CoreError> {
        let known = match state.chats.take() {
            Some(known) => known,
            None => {
                let account_id = account.to_string();
                self.db
                    .call(move |conn| account_chats(conn, &account_id))
                    .await?
            }
        };
        let known = state.chats.insert(known);
        let mut present = HashSet::with_capacity(chats.len());
        let mut upserts = Vec::new();
        for chat in chats {
            present.insert(chat.chat.id.clone());
            if known.get(&chat.chat.id) != Some(&chat) {
                upserts.push(chat);
            }
        }
        let removed: Vec<String> = known
            .keys()
            .filter(|id| !present.contains(*id))
            .cloned()
            .collect();
        if upserts.is_empty() && removed.is_empty() {
            return Ok(());
        }

        let account_id = account.to_string();
        let (to_write, to_delete) = (upserts.clone(), removed.clone());
        self.db
            .call(move |conn| {
                let tx = conn.transaction()?;
                {
                    let mut upsert = tx.prepare_cached(UPSERT_CHAT)?;
                    for chat in &to_write {
                        upsert_chat(&mut upsert, chat)?;
                    }
                    let mut delete = tx.prepare_cached(
                        "DELETE FROM chats WHERE account_id = ?1 AND chat_id = ?2",
                    )?;
                    for id in &to_delete {
                        delete.execute(params![account_id, id])?;
                    }
                }
                tx.commit()
            })
            .await?;
        for id in removed {
            known.remove(&id);
        }
        for chat in upserts {
            known.insert(chat.chat.id.clone(), chat);
        }
        self.changed();
        Ok(())
    }

    /// Replaces the account's spaces in the index with `spaces`.
    async fn write_spaces(
        &self,
        account: &Arc<str>,
        network: NetworkKind,
        spaces: Vec<NetworkSpace>,
        state: &mut Indexed,
    ) -> Result<(), CoreError> {
        if state.spaces.as_ref() == Some(&spaces) {
            return Ok(());
        }
        let account_id = account.to_string();
        let rows = spaces.clone();
        self.db
            .call(move |conn| {
                let tx = conn.transaction()?;
                tx.execute("DELETE FROM spaces WHERE account_id = ?1", [&account_id])?;
                tx.execute(
                    "DELETE FROM space_children WHERE account_id = ?1",
                    [&account_id],
                )?;
                {
                    let mut space = tx.prepare_cached(
                        "INSERT OR REPLACE INTO spaces (account_id, space_id, network, name,
                             avatar_url, member_count, is_top_level)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
                    )?;
                    let mut child = tx.prepare_cached(
                        "INSERT OR IGNORE INTO space_children (account_id, space_id, child_id)
                         VALUES (?1, ?2, ?3)",
                    )?;
                    for s in &rows {
                        space.execute(params![
                            account_id,
                            s.id,
                            network_name(network),
                            s.name,
                            s.avatar_url,
                            i64::try_from(s.member_count).unwrap_or(i64::MAX),
                            s.is_top_level,
                        ])?;
                        for id in &s.children {
                            child.execute(params![account_id, s.id, id])?;
                        }
                    }
                }
                tx.commit()
            })
            .await?;
        state.spaces = Some(spaces);
        self.changed();
        Ok(())
    }
}

/// Keeps only the `limit` newest matches; also returns where the next page starts, if there are
/// more.
fn newest_first(
    mut found: Vec<(Arc<str>, MessageMatch)>,
    limit: u32,
) -> (Vec<(Arc<str>, MessageMatch)>, Option<u64>) {
    found.sort_by_key(|(_, m)| std::cmp::Reverse(m.timestamp_ms));
    let limit = usize::try_from(limit).unwrap_or(usize::MAX);
    let more = found.len() > limit;
    found.truncate(limit);
    let next = found
        .last()
        .filter(|_| more)
        .map(|(_, m)| u64::try_from(m.timestamp_ms).unwrap_or(0));
    (found, next)
}

// --- Mirroring the networks ---------------------------------------------------------------------

enum Update {
    Chats(Vec<ChatSummary>),
    Spaces(Vec<NetworkSpace>),
    Star(StarChange),
}

/// What the index holds for one account, so only changes are written.
#[derive(Default)]
struct Indexed {
    /// By chat id; `None` until loaded from the database.
    chats: Option<HashMap<String, ChatSummary>>,
    /// `None` until first written.
    spaces: Option<Vec<NetworkSpace>>,
}

async fn mirror(inbox: Arc<Inbox>, mut accounts: watch::Receiver<Vec<Arc<dyn Network>>>) {
    let mut indexed: HashMap<Arc<str>, Indexed> = HashMap::new();
    loop {
        let networks = accounts.borrow_and_update().clone();
        let live: Vec<String> = networks.iter().map(|n| n.id().to_string()).collect();
        indexed.retain(|id, _| live.iter().any(|live| **live == **id));
        if let Err(e) = inbox.retain_accounts(live).await {
            warn!("cannot update the inbox index: {e}");
        }

        let mut updates = futures_util::stream::select_all(networks.iter().flat_map(|network| {
            let (id, kind) = (network.id().clone(), network.kind());
            let spaces_id = id.clone();
            let stars_id = id.clone();
            [
                network
                    .chats()
                    .map(move |chats| (id.clone(), kind, Update::Chats(chats)))
                    .boxed(),
                network
                    .spaces()
                    .map(move |spaces| (spaces_id.clone(), kind, Update::Spaces(spaces)))
                    .boxed(),
                network
                    .star_changes()
                    .map(move |change| (stars_id.clone(), kind, Update::Star(change)))
                    .boxed(),
            ]
        }));
        loop {
            tokio::select! {
                changed = accounts.changed() => {
                    if changed.is_err() {
                        return;
                    }
                    break;
                }
                Some((account, kind, update)) = updates.next() => {
                    let state = indexed.entry(account.clone()).or_default();
                    let result = match update {
                        Update::Chats(chats) => inbox.write_chats(&account, chats, state).await,
                        Update::Spaces(spaces) => {
                            inbox.write_spaces(&account, kind, spaces, state).await
                        }
                        // Starred or unstarred on another device.
                        Update::Star(StarChange::Starred(message)) => inbox.star(*message).await,
                        Update::Star(StarChange::Unstarred { chat_id, event_id }) => {
                            let chat = crate::api::types::ChatRef {
                                account_id: account.to_string(),
                                network: kind,
                                id: chat_id,
                            };
                            inbox.unstar(chat, event_id).await
                        }
                    };
                    if let Err(e) = result {
                        warn!(account = %account, "cannot update the inbox index: {e}");
                    }
                }
            }
        }
    }
}

// --- SQL ----------------------------------------------------------------------------------------

const UPSERT_CHAT: &str = "INSERT OR REPLACE INTO chats (account_id, chat_id, network, name,
                               name_key, avatar_url, is_direct, last_activity_ms, unread_count,
                               mention_count, marked_unread, preview, invite, is_favourite,
                               is_low_priority, is_muted, is_channel)
                           VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14,
                                   ?15, ?16, ?17)";

fn upsert_chat(
    stmt: &mut rusqlite::CachedStatement<'_>,
    chat: &ChatSummary,
) -> rusqlite::Result<()> {
    stmt.execute(params![
        chat.chat.account_id,
        chat.chat.id,
        network_name(chat.chat.network),
        chat.name,
        search::fold(&chat.name),
        chat.avatar_url,
        chat.is_direct,
        chat.last_activity_ms
            .map(|ms| i64::try_from(ms).unwrap_or(i64::MAX)),
        chat.unread_count,
        chat.mention_count,
        chat.is_marked_unread,
        chat.preview.as_ref().map(to_json).transpose()?,
        chat.invite.as_ref().map(to_json).transpose()?,
        chat.is_favourite,
        chat.is_low_priority,
        chat.is_muted,
        chat.is_channel,
    ])
    .map(drop)
}

fn page(conn: &mut Connection, query: &InboxQuery, limit: u32) -> rusqlite::Result<InboxPage> {
    let mut conditions: Vec<String> = Vec::new();
    let mut args: Vec<Box<dyn ToSql>> = Vec::new();
    if let Some(network) = query.network {
        args.push(Box::new(network_name(network)));
        conditions.push(format!("c.network = ?{}", args.len()));
    }
    if query.unread_only {
        conditions
            .push("(c.unread_count > 0 OR c.marked_unread OR c.invite IS NOT NULL)".to_owned());
    }
    match query.kind {
        Some(ChatKind::People) => conditions.push("c.is_direct".to_owned()),
        Some(ChatKind::Groups) => conditions.push("NOT c.is_direct AND NOT c.is_channel".to_owned()),
        Some(ChatKind::Channels) => conditions.push("c.is_channel".to_owned()),
        None => {}
    }
    if query.favourites_only {
        conditions.push("c.is_favourite".to_owned());
    }
    if query.low_priority_only {
        conditions.push("c.is_low_priority".to_owned());
    }
    if query.invites_only {
        conditions.push("c.invite IS NOT NULL".to_owned());
    }
    if let Some(space) = &query.space {
        args.push(Box::new(space.account_id.clone()));
        let account = args.len();
        args.push(Box::new(space.id.clone()));
        conditions.push(format!(
            "c.account_id = ?{account} AND EXISTS (SELECT 1 FROM space_children k
                 WHERE k.account_id = ?{account} AND k.space_id = ?{} AND k.child_id = c.chat_id)",
            args.len()
        ));
    }
    if let Some(account) = &query.account_id {
        args.push(Box::new(account.clone()));
        conditions.push(format!("c.account_id = ?{}", args.len()));
    }
    if let Some(ids) = &query.chat_ids {
        args.push(Box::new(
            serde_json::to_string(ids).unwrap_or_else(|_| "[]".to_owned()),
        ));
        conditions.push(format!(
            "c.chat_id IN (SELECT value FROM json_each(?{}))",
            args.len()
        ));
    }
    if let Some(name) = query.name.as_deref().map(search::fold)
        && !name.trim().is_empty()
    {
        args.push(Box::new(format!("%{}%", escape_like(name.trim()))));
        // WhatsApp chat ids hold the phone number, so people can be found by number too.
        conditions.push(format!(
            "(c.name_key LIKE ?{n} ESCAPE '\\'
              OR (c.network = 'whatsapp' AND c.chat_id LIKE ?{n} ESCAPE '\\'))",
            n = args.len()
        ));
    }
    let filter = if conditions.is_empty() {
        String::new()
    } else {
        format!("WHERE {}", conditions.join(" AND "))
    };

    let total: u32 = conn.query_row(
        &format!("SELECT COUNT(*) FROM chats c {filter}"),
        params_from_iter(args.iter()),
        |r| r.get(0),
    )?;
    args.push(Box::new(limit));
    let favourites = if query.favourites_first {
        "NOT c.is_favourite, "
    } else {
        ""
    };
    let mut stmt = conn.prepare_cached(&format!(
        "SELECT {CHAT_COLUMNS} FROM chats c {filter}
         ORDER BY c.invite IS NULL, {favourites}c.is_low_priority, c.last_activity_ms DESC,
                  c.name_key, c.chat_id
         LIMIT ?{}",
        args.len()
    ))?;
    let chats = stmt
        .query_map(params_from_iter(args.iter()), chat_row)?
        .collect::<rusqlite::Result<_>>()?;
    Ok(InboxPage { chats, total })
}

fn account_chats(
    conn: &mut Connection,
    account_id: &str,
) -> rusqlite::Result<HashMap<String, ChatSummary>> {
    let mut stmt = conn.prepare_cached(&format!(
        "SELECT {CHAT_COLUMNS} FROM chats c WHERE c.account_id = ?1"
    ))?;
    stmt.query_map([account_id], chat_row)?
        .map(|chat| chat.map(|chat| (chat.chat.id.clone(), chat)))
        .collect()
}

fn chats_by_key(
    conn: &mut Connection,
    keys: Vec<(String, String)>,
) -> rusqlite::Result<HashMap<(String, String), ChatSummary>> {
    let mut stmt = conn.prepare_cached(&format!(
        "SELECT {CHAT_COLUMNS} FROM chats c WHERE c.account_id = ?1 AND c.chat_id = ?2"
    ))?;
    let mut chats = HashMap::new();
    for key in keys {
        if chats.contains_key(&key) {
            continue;
        }
        if let Some(chat) = stmt.query_row(params![key.0, key.1], chat_row).optional()? {
            chats.insert(key, chat);
        }
    }
    Ok(chats)
}

fn spaces(conn: &mut Connection) -> rusqlite::Result<Vec<SpaceSummary>> {
    // `tree`: every space with everything inside it, sub-spaces' contents included (a few levels
    // deep, which also stops a loop of spaces inside each other); `activity`: the joined chats
    // among those, for the space's latest activity and unread chats.
    let mut stmt = conn.prepare_cached(
        "WITH RECURSIVE tree(account_id, space_id, child_id, depth) AS (
             SELECT account_id, space_id, child_id, 0 FROM space_children
             UNION
             SELECT t.account_id, t.space_id, k.child_id, t.depth + 1 FROM tree t
             JOIN space_children k ON k.account_id = t.account_id AND k.space_id = t.child_id
             WHERE t.depth < 4
         ),
         activity AS (
             SELECT t.account_id, t.space_id,
                    MAX(c.last_activity_ms) AS last_activity_ms,
                    COUNT(DISTINCT CASE WHEN (c.unread_count > 0 OR c.marked_unread)
                                             AND NOT c.is_muted THEN c.chat_id END) AS unread,
                    COUNT(DISTINCT CASE WHEN c.mention_count > 0 THEN c.chat_id END) AS mentions
             FROM (SELECT DISTINCT account_id, space_id, child_id FROM tree) t
             JOIN chats c ON c.account_id = t.account_id AND c.chat_id = t.child_id
             WHERE c.invite IS NULL
             GROUP BY t.account_id, t.space_id
         )
         SELECT s.account_id, s.space_id, s.network, s.name, s.avatar_url, s.member_count,
                s.is_top_level,
                (SELECT json_group_array(k.child_id) FROM space_children k
                 WHERE k.account_id = s.account_id AND k.space_id = s.space_id),
                (SELECT COUNT(*) FROM space_children k
                 JOIN chats c ON c.account_id = k.account_id AND c.chat_id = k.child_id
                 WHERE k.account_id = s.account_id AND k.space_id = s.space_id
                   AND c.invite IS NULL),
                a.last_activity_ms, COALESCE(a.unread, 0), COALESCE(a.mentions, 0)
         FROM spaces s
         LEFT JOIN activity a ON a.account_id = s.account_id AND a.space_id = s.space_id
         ORDER BY s.is_top_level DESC, lower(s.name), s.space_id",
    )?;
    stmt.query_map([], |row| {
        Ok(SpaceSummary {
            space: ChatRef {
                account_id: row.get(0)?,
                network: network_kind(row, 2)?,
                id: row.get(1)?,
            },
            name: row.get(3)?,
            avatar_url: row.get(4)?,
            member_count: u64::try_from(row.get::<_, i64>(5)?).unwrap_or(0),
            is_top_level: row.get(6)?,
            chat_ids: from_json(row.get(7)?).unwrap_or_default(),
            joined_chat_count: row.get(8)?,
            last_activity_ms: row
                .get::<_, Option<i64>>(9)?
                .and_then(|ms| u64::try_from(ms).ok()),
            unread_chat_count: row.get(10)?,
            mention_chat_count: row.get(11)?,
        })
    })?
    .collect()
}

fn chat_row(row: &Row<'_>) -> rusqlite::Result<ChatSummary> {
    Ok(ChatSummary {
        chat: ChatRef {
            account_id: row.get(0)?,
            network: network_kind(row, 2)?,
            id: row.get(1)?,
        },
        name: row.get(3)?,
        avatar_url: row.get(4)?,
        is_direct: row.get(5)?,
        last_activity_ms: row
            .get::<_, Option<i64>>(6)?
            .and_then(|ms| u64::try_from(ms).ok()),
        unread_count: row.get(7)?,
        mention_count: row.get(8)?,
        is_marked_unread: row.get(9)?,
        // A preview stored by an older version that no longer parses is replaced by the next
        // update from the network; until then the row has none.
        preview: from_json(row.get(10)?),
        invite: from_json(row.get(11)?),
        is_favourite: row.get(12)?,
        is_low_priority: row.get(13)?,
        is_muted: row.get(14)?,
        is_channel: row.get(15)?,
    })
}

fn network_name(kind: NetworkKind) -> &'static str {
    match kind {
        NetworkKind::Matrix => "matrix",
        NetworkKind::WhatsApp => "whatsapp",
    }
}

fn network_kind(row: &Row<'_>, index: usize) -> rusqlite::Result<NetworkKind> {
    match row.get::<_, String>(index)?.as_str() {
        "matrix" => Ok(NetworkKind::Matrix),
        "whatsapp" => Ok(NetworkKind::WhatsApp),
        other => Err(rusqlite::Error::FromSqlConversionFailure(
            index,
            Type::Text,
            format!("unknown network {other:?}").into(),
        )),
    }
}

fn to_json<T: Serialize>(value: &T) -> rusqlite::Result<String> {
    serde_json::to_string(value).map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))
}

fn from_json<T: DeserializeOwned>(json: Option<String>) -> Option<T> {
    serde_json::from_str(&json?).ok()
}

/// Escapes `%`, `_` and the escape character itself for `LIKE … ESCAPE '\'`.
fn escape_like(text: &str) -> String {
    let mut escaped = String::with_capacity(text.len());
    for c in text.chars() {
        if matches!(c, '\\' | '%' | '_') {
            escaped.push('\\');
        }
        escaped.push(c);
    }
    escaped
}

/// The body of a starred message as it was kept. Before 0.10 an undecryptable one was a bare name.
fn starred_body(json: &str) -> Option<MessageBody> {
    if json == "\"UnableToDecrypt\"" {
        return Some(MessageBody::UnableToDecrypt {
            reason: UndecryptableReason::Waiting,
        });
    }
    serde_json::from_str(json).ok()
}

/// Starred and hidden messages.
impl Inbox {
    /// The first `limit` chats matching `query`, once (no subscription).
    pub(crate) async fn chats(&self, query: InboxQuery, limit: u32) -> Result<InboxPage, CoreError> {
        self.db
            .call(move |conn| page(conn, &query, limit))
            .await
            .map_err(|e| CoreError::storage(format!("cannot read the chat list: {e}")))
    }

    /// The chats' and spaces' names (to take them out of a log), and whether each is a person's.
    pub(crate) async fn names(&self) -> Result<Vec<(String, bool)>, CoreError> {
        self.db
            .call(|conn| {
                conn.prepare(
                    "SELECT DISTINCT name, is_direct FROM chats
                     UNION SELECT DISTINCT name, 0 FROM spaces",
                )?
                .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?
                .collect()
            })
            .await
            .map_err(|e| CoreError::storage(format!("cannot read the chats' names: {e}")))
    }

    pub(crate) async fn star(&self, message: StarredMessage) -> Result<(), CoreError> {
        let body = serde_json::to_string(&message.body)
            .map_err(|e| CoreError::storage(format!("cannot keep the message: {e}")))?;
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT OR REPLACE INTO starred (account_id, chat_id, event_id, network,
                         chat_name, sender_name, is_own, timestamp_ms, body, starred_ms)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
                    params![
                        message.chat.account_id,
                        message.chat.id,
                        message.event_id,
                        network_name(message.chat.network),
                        message.chat_name,
                        message.sender_name,
                        message.is_own,
                        i64::try_from(message.timestamp_ms).unwrap_or(i64::MAX),
                        body,
                        chrono::Utc::now().timestamp_millis(),
                    ],
                )
            })
            .await
            .map(drop)
    }

    pub(crate) async fn unstar(&self, chat: ChatRef, event_id: String) -> Result<(), CoreError> {
        self.db
            .call(move |conn| {
                conn.execute(
                    "DELETE FROM starred WHERE account_id = ?1 AND chat_id = ?2 AND event_id = ?3",
                    params![chat.account_id, chat.id, event_id],
                )
            })
            .await
            .map(drop)
    }

    /// Starred messages, newest first; of one chat, or of all.
    pub(crate) async fn starred(
        &self,
        chat: Option<ChatRef>,
    ) -> Result<Vec<StarredMessage>, CoreError> {
        self.db
            .call(move |conn| {
                let (account, id) = chat
                    .map(|c| (Some(c.account_id), Some(c.id)))
                    .unwrap_or((None, None));
                let mut stmt = conn.prepare_cached(
                    "SELECT account_id, chat_id, event_id, network, chat_name, sender_name, is_own,
                            timestamp_ms, body
                     FROM starred
                     WHERE (?1 IS NULL OR account_id = ?1) AND (?2 IS NULL OR chat_id = ?2)
                     ORDER BY timestamp_ms DESC LIMIT 500",
                )?;
                let rows = stmt
                    .query_map(params![account, id], |row| {
                        let body: String = row.get(8)?;
                        Ok((
                            ChatRef {
                                account_id: row.get(0)?,
                                network: network_kind(row, 3)?,
                                id: row.get(1)?,
                            },
                            row.get::<_, String>(2)?,
                            row.get::<_, Option<String>>(4)?,
                            row.get::<_, Option<String>>(5)?,
                            row.get::<_, bool>(6)?,
                            row.get::<_, i64>(7)?,
                            body,
                        ))
                    })?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                Ok(rows
                    .into_iter()
                    .filter_map(
                        |(chat, event_id, chat_name, sender_name, is_own, ts, body)| {
                            Some(StarredMessage {
                                chat,
                                chat_name,
                                event_id,
                                sender_name,
                                is_own,
                                timestamp_ms: u64::try_from(ts).unwrap_or(0),
                                body: starred_body(&body)?,
                            })
                        },
                    )
                    .collect())
            })
            .await
    }

    /// Hides a message from the user (deleted for them only).
    pub(crate) async fn hide(&self, chat: ChatRef, event_id: String) -> Result<(), CoreError> {
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT OR IGNORE INTO hidden (account_id, chat_id, event_id) VALUES (?1, ?2, ?3)",
                    params![chat.account_id, chat.id, event_id],
                )
            })
            .await
            .map(drop)
    }

    pub(crate) async fn hidden(&self, chat: ChatRef) -> Result<Vec<String>, CoreError> {
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT event_id FROM hidden WHERE account_id = ?1 AND chat_id = ?2",
                )?;
                stmt.query_map(params![chat.account_id, chat.id], |row| {
                    row.get::<_, String>(0)
                })?
                .collect::<rusqlite::Result<Vec<_>>>()
            })
            .await
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Mutex;

    use async_trait::async_trait;
    use futures_util::stream::BoxStream;

    use super::*;
    use crate::{
        api::types::{
            Account, AccountDetails, ChatInvite, ChatPreview, ConnectionState, EventContent,
            MessageBody, TextSpan,
        },
        networks::NetworkTimeline,
        util::watch_stream,
    };

    fn chat(account: &str, id: &str, name: &str, last: Option<u64>, unread: u32) -> ChatSummary {
        ChatSummary {
            chat: ChatRef {
                account_id: account.to_owned(),
                network: if account == "wa" {
                    NetworkKind::WhatsApp
                } else {
                    NetworkKind::Matrix
                },
                id: id.to_owned(),
            },
            name: name.to_owned(),
            avatar_url: None,
            is_direct: false,
            last_activity_ms: last,
            unread_count: unread,
            mention_count: 0,
            is_marked_unread: false,
            is_favourite: false,
            is_low_priority: false,
            is_muted: false,
            is_channel: false,
            preview: Some(ChatPreview {
                sender_name: Some("Zoë".to_owned()),
                is_own: false,
                is_sending: false,
                content: EventContent::Message {
                    body: MessageBody::Text {
                        text: format!("hello from {id}"),
                        html: None,
                    },
                },
            }),
            invite: None,
        }
    }

    fn inbox(name: &str) -> Arc<Inbox> {
        let path =
            std::env::temp_dir().join(format!("estuary-inbox-{name}-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        Inbox::open(path).unwrap()
    }

    async fn ids(inbox: &Inbox, query: InboxQuery) -> Vec<String> {
        inbox
            .db
            .call(move |conn| page(conn, &query, 100))
            .await
            .unwrap()
            .chats
            .into_iter()
            .map(|c| c.chat.id)
            .collect()
    }

    /// A network whose chats and spaces the test sets.
    struct FakeNetwork {
        id: Arc<str>,
        kind: NetworkKind,
        account: watch::Receiver<Account>,
        chats: watch::Receiver<Option<Vec<ChatSummary>>>,
        spaces: watch::Receiver<Option<Vec<NetworkSpace>>>,
        matches: Mutex<Vec<MessageMatch>>,
    }

    struct FakeControl {
        chats: watch::Sender<Option<Vec<ChatSummary>>>,
        spaces: watch::Sender<Option<Vec<NetworkSpace>>>,
    }

    fn fake(id: &str, kind: NetworkKind) -> (Arc<FakeNetwork>, FakeControl) {
        let account = Account {
            id: id.to_owned(),
            network: kind,
            user_id: id.to_owned(),
            display_name: None,
            connection: ConnectionState::Connected,
            details: AccountDetails::WhatsApp { device_id: 1 },
        };
        let (chats_tx, chats) = watch::channel(None);
        let (spaces_tx, spaces) = watch::channel(None);
        (
            Arc::new(FakeNetwork {
                id: id.into(),
                kind,
                account: watch::channel(account).1,
                chats,
                spaces,
                matches: Mutex::new(Vec::new()),
            }),
            FakeControl {
                chats: chats_tx,
                spaces: spaces_tx,
            },
        )
    }

    #[async_trait]
    impl Network for FakeNetwork {
        fn id(&self) -> &Arc<str> {
            &self.id
        }
        fn kind(&self) -> NetworkKind {
            self.kind
        }
        fn as_any(&self) -> &dyn std::any::Any {
            self
        }
        fn account(&self) -> watch::Receiver<Account> {
            self.account.clone()
        }
        async fn sign_out(&self) {}
        async fn shutdown(&self) {}
        fn chats(&self) -> BoxStream<'static, Vec<ChatSummary>> {
            watch_stream(self.chats.clone())
                .filter_map(|chats| async move { chats })
                .boxed()
        }
        fn spaces(&self) -> BoxStream<'static, Vec<NetworkSpace>> {
            watch_stream(self.spaces.clone())
                .filter_map(|spaces| async move { spaces })
                .boxed()
        }
        async fn search_messages(
            &self,
            query: &MessageQuery,
        ) -> Result<Vec<MessageMatch>, CoreError> {
            let mut matches = self.matches.lock().unwrap().clone();
            matches.retain(|m| query.before_ms.is_none_or(|before| m.timestamp_ms < before));
            matches.sort_by_key(|m| std::cmp::Reverse(m.timestamp_ms));
            matches.truncate(query.limit as usize);
            Ok(matches)
        }
        async fn open_timeline(&self, _: &str) -> Result<Arc<dyn NetworkTimeline>, CoreError> {
            Err(CoreError::unsupported("fake"))
        }
        async fn start_chat(&self, _: &str) -> Result<ChatSummary, CoreError> {
            Err(CoreError::unsupported("fake"))
        }
        async fn respond_to_invite(&self, _: &str, _: bool) -> Result<(), CoreError> {
            Err(CoreError::unsupported("fake"))
        }
        async fn mark_chat_read(&self, _: &str) -> Result<(), CoreError> {
            Err(CoreError::unsupported("fake"))
        }
    }

    /// Waits until the index holds exactly `expected` (by id, in inbox order).
    async fn wait_for(inbox: &Inbox, expected: &[&str]) {
        for _ in 0..200 {
            if ids(inbox, InboxQuery::default()).await == expected {
                return;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!(
            "index holds {:?}, expected {expected:?}",
            ids(inbox, InboxQuery::default()).await
        );
    }

    #[tokio::test]
    async fn a_chat_read_here_shows_so_ahead_of_its_network() {
        let inbox = inbox("read");
        let mut state = Indexed::default();
        let unread = vec![chat("mx", "!a", "A", Some(30), 3)];
        inbox.write_chats(&"mx".into(), unread.clone(), &mut state).await.unwrap();
        let mut urgent = inbox.urgent.subscribe();
        inbox.mark_read(unread[0].chat.clone()).await.unwrap();
        assert!(urgent.has_changed().unwrap());
        urgent.mark_unchanged();
        // The network says the same as before once more (its own update is on the way): still read.
        inbox.write_chats(&"mx".into(), unread.clone(), &mut state).await.unwrap();
        let page = inbox.chats(InboxQuery::default(), 10).await.unwrap();
        assert_eq!(page.chats[0].unread_count, 0);
        // Read already: nothing to tell anyone.
        inbox.mark_read(unread[0].chat.clone()).await.unwrap();
        assert!(!urgent.has_changed().unwrap());
        // A new message makes it unread again.
        let more = vec![chat("mx", "!a", "A", Some(40), 1)];
        inbox.write_chats(&"mx".into(), more, &mut state).await.unwrap();
        let page = inbox.chats(InboxQuery::default(), 10).await.unwrap();
        assert_eq!(page.chats[0].unread_count, 1);
    }

    #[tokio::test]
    async fn pages_filter_and_order() {
        let inbox = inbox("page");
        let mut state = Indexed::default();
        let mut invite = chat("mx", "!inv", "Invite", Some(1), 0);
        invite.invite = Some(ChatInvite {
            inviter_id: Some("@bob:x".into()),
            inviter_name: None,
        });
        let mut books = chat("mx", "!b", "Books", None, 0);
        books.is_favourite = true;
        let chats = vec![
            chat("mx", "!a", "Café Crew", Some(30), 2),
            books,
            chat("mx", "!c", "50%_off", Some(20), 0),
            invite,
        ];
        inbox
            .write_chats(&"mx".into(), chats.clone(), &mut state)
            .await
            .unwrap();
        let mut wa = Indexed::default();
        inbox
            .write_chats(
                &"wa".into(),
                vec![chat("wa", "1@s", "Zoë", Some(40), 0)],
                &mut wa,
            )
            .await
            .unwrap();

        // Invitations first, then newest first; unknown activity last.
        assert_eq!(
            ids(&inbox, InboxQuery::default()).await,
            ["!inv", "1@s", "!a", "!c", "!b"]
        );
        let page = inbox
            .db
            .call(|conn| page(conn, &InboxQuery::default(), 2))
            .await
            .unwrap();
        assert_eq!((page.chats.len(), page.total), (2, 5));
        // Rows read back are the rows written.
        assert_eq!(page.chats[1], chat("wa", "1@s", "Zoë", Some(40), 0));

        let query = |q: InboxQuery| ids(&inbox, q);
        // Favourites pinned: after invitations, before the rest.
        assert_eq!(
            query(InboxQuery {
                favourites_first: true,
                ..Default::default()
            })
            .await,
            ["!inv", "!b", "1@s", "!a", "!c"]
        );
        assert_eq!(
            query(InboxQuery {
                network: Some(NetworkKind::WhatsApp),
                ..Default::default()
            })
            .await,
            ["1@s"]
        );
        assert_eq!(
            query(InboxQuery {
                unread_only: true,
                ..Default::default()
            })
            .await,
            ["!inv", "!a"]
        );
        for (name, expected) in [("cafe", "!a"), ("ZOE", "1@s"), ("%_", "!c"), ("1@", "1@s")] {
            assert_eq!(
                query(InboxQuery {
                    name: Some(name.into()),
                    ..Default::default()
                })
                .await,
                [expected],
                "{name}"
            );
        }

        // A snapshot without a chat removes it; unchanged rows aren't rewritten.
        let version = *inbox.version.borrow();
        inbox
            .write_chats(&"mx".into(), chats.clone(), &mut state)
            .await
            .unwrap();
        assert_eq!(*inbox.version.borrow(), version);
        inbox
            .write_chats(&"mx".into(), chats[..2].to_vec(), &mut state)
            .await
            .unwrap();
        assert_eq!(
            ids(&inbox, InboxQuery::default()).await,
            ["1@s", "!a", "!b"]
        );

        inbox.retain_accounts(vec!["wa".into()]).await.unwrap();
        assert_eq!(ids(&inbox, InboxQuery::default()).await, ["1@s"]);
    }

    #[tokio::test]
    async fn spaces_count_joined_chats_and_filter() {
        let inbox = inbox("spaces");
        let mut state = Indexed::default();
        inbox
            .write_chats(
                &"mx".into(),
                vec![
                    chat("mx", "!a", "A", Some(2), 0),
                    chat("mx", "!b", "B", Some(5), 3),
                ],
                &mut state,
            )
            .await
            .unwrap();
        let space = |id: &str, top: bool, children: &[&str]| NetworkSpace {
            id: id.into(),
            name: id.trim_start_matches('!').into(),
            avatar_url: None,
            member_count: 3,
            children: children.iter().map(|c| (*c).to_owned()).collect(),
            is_top_level: top,
        };
        inbox
            .write_spaces(
                &"mx".into(),
                NetworkKind::Matrix,
                vec![
                    space("!sub", false, &["!b"]),
                    space("!top", true, &["!a", "!sub", "!unjoined"]),
                ],
                &mut state,
            )
            .await
            .unwrap();
        let spaces = inbox.db.call(spaces).await.unwrap();
        let summary: Vec<_> = spaces
            .iter()
            .map(|s| (s.space.id.as_str(), s.joined_chat_count, s.chat_ids.len()))
            .collect();
        assert_eq!(summary, [("!top", 1, 3), ("!sub", 1, 1)]);
        // The top-level space's latest activity and unread chats include its sub-space's.
        let activity: Vec<_> = spaces
            .iter()
            .map(|s| (s.space.id.as_str(), s.last_activity_ms, s.unread_chat_count))
            .collect();
        assert_eq!(activity, [("!top", Some(5), 1), ("!sub", Some(5), 1)]);

        let in_space = |id: &str| InboxQuery {
            space: Some(ChatRef {
                account_id: "mx".into(),
                network: NetworkKind::Matrix,
                id: id.into(),
            }),
            ..Default::default()
        };
        assert_eq!(ids(&inbox, in_space("!top")).await, ["!a"]);
        assert_eq!(ids(&inbox, in_space("!sub")).await, ["!b"]);
    }

    #[tokio::test]
    async fn mirrors_accounts_and_drops_removed_ones() {
        let inbox = inbox("mirror");
        // Left over from a previous run: an account that no longer exists, and a chat of a live
        // account that it has since left.
        let mut stale = Indexed::default();
        inbox
            .write_chats(
                &"gone".into(),
                vec![chat("gone", "!x", "X", Some(1), 0)],
                &mut stale,
            )
            .await
            .unwrap();
        let mut old = Indexed::default();
        inbox
            .write_chats(
                &"mx".into(),
                vec![chat("mx", "!left", "L", Some(1), 0)],
                &mut old,
            )
            .await
            .unwrap();

        let (mx, mx_control) = fake("mx", NetworkKind::Matrix);
        let (wa, wa_control) = fake("wa", NetworkKind::WhatsApp);
        let (registry, accounts) = watch::channel(vec![mx.clone() as Arc<dyn Network>]);
        let _mirror = inbox.mirror(accounts);

        // Until the network has loaded its list, its rows stay as they are.
        wait_for(&inbox, &["!left"]).await;
        mx_control
            .chats
            .send_replace(Some(vec![chat("mx", "!a", "A", Some(5), 0)]));
        wait_for(&inbox, &["!a"]).await;

        registry.send_modify(|list| list.push(wa.clone()));
        wa_control
            .chats
            .send_replace(Some(vec![chat("wa", "1@s", "One", Some(9), 1)]));
        wait_for(&inbox, &["1@s", "!a"]).await;
        mx_control.spaces.send_replace(Some(vec![NetworkSpace {
            id: "!s".into(),
            name: "S".into(),
            avatar_url: None,
            member_count: 1,
            children: vec!["!a".into()],
            is_top_level: true,
        }]));

        registry.send_modify(|list| list.retain(|n| &**n.id() != "mx"));
        wait_for(&inbox, &["1@s"]).await;
        assert!(inbox.db.call(spaces).await.unwrap().is_empty());
    }

    #[tokio::test]
    async fn subscriptions_follow_changes() {
        struct Collect(tokio::sync::mpsc::UnboundedSender<InboxPage>);
        impl InboxListener for Collect {
            fn on_inbox(&self, page: InboxPage) {
                let _ = self.0.send(page);
            }
        }
        let inbox = inbox("subscribe");
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let task = inbox.subscribe(
            InboxQuery {
                unread_only: true,
                ..Default::default()
            },
            10,
            Arc::new(Collect(tx)),
        );
        assert_eq!(rx.recv().await.unwrap().total, 0);
        let mut state = Indexed::default();
        inbox
            .write_chats(
                &"mx".into(),
                vec![
                    chat("mx", "!a", "A", Some(1), 0),
                    chat("mx", "!b", "B", Some(2), 3),
                ],
                &mut state,
            )
            .await
            .unwrap();
        let page = rx.recv().await.unwrap();
        assert_eq!((page.total, page.chats[0].chat.id.as_str()), (1, "!b"));
        task.abort();
    }

    #[tokio::test]
    async fn search_merges_accounts_newest_first_and_pages() {
        let inbox = inbox("search");
        let mut state = Indexed::default();
        inbox
            .write_chats(
                &"mx".into(),
                vec![chat("mx", "!a", "A", Some(1), 0)],
                &mut state,
            )
            .await
            .unwrap();
        let mut wa_state = Indexed::default();
        inbox
            .write_chats(
                &"wa".into(),
                vec![chat("wa", "1@s", "One", Some(1), 0)],
                &mut wa_state,
            )
            .await
            .unwrap();
        let found = |chat: &str, id: &str, ts: i64| MessageMatch {
            chat_id: chat.into(),
            event_id: id.into(),
            sender_id: "s".into(),
            sender_name: None,
            is_own: false,
            timestamp_ms: ts,
            snippet: vec![TextSpan {
                text: id.into(),
                highlighted: true,
            }],
        };
        let (mx, _mx) = fake("mx", NetworkKind::Matrix);
        let (wa, _wa) = fake("wa", NetworkKind::WhatsApp);
        *mx.matches.lock().unwrap() = vec![
            found("!a", "m1", 10),
            found("!a", "m3", 30),
            found("!left", "gone", 35),
        ];
        *wa.matches.lock().unwrap() = vec![found("1@s", "w2", 20), found("1@s", "w4", 40)];
        let networks: Vec<Arc<dyn Network>> = vec![mx, wa];

        assert!(
            inbox
                .search_messages(networks.clone(), " ! ", None, 10)
                .await
                .unwrap()
                .hits
                .is_empty()
        );
        let first = inbox
            .search_messages(networks.clone(), "hello", None, 3)
            .await
            .unwrap();
        let ids: Vec<_> = first.hits.iter().map(|h| h.event_id.as_str()).collect();
        // "gone" is in a chat that is no longer in the inbox.
        assert_eq!(ids, ["w4", "m3"]);
        assert_eq!(first.next_before_ms, Some(30));
        assert_eq!(first.hits[0].chat.name, "One");

        let second = inbox
            .search_messages(networks, "hello", first.next_before_ms, 3)
            .await
            .unwrap();
        let ids: Vec<_> = second.hits.iter().map(|h| h.event_id.as_str()).collect();
        assert_eq!(ids, ["w2", "m1"]);
        assert_eq!(second.next_before_ms, None);
    }
}
