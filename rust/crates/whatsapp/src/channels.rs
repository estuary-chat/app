//! WhatsApp Channels the user follows, as chats of their own kind (only with Settings ›
//! WhatsApp Channels on, see `updates`).
//!
//! Posts come from a channel's admins, unencrypted, and WhatsApp's server keeps them: the newest
//! are fetched when a channel is followed or opened, older ones as its chat scrolls back, and new
//! ones arrive like messages. A post has a message id (as stored in `messages`) and a server id,
//! which reactions, poll votes and paging go by (`channel_posts`). WhatsApp counts reactions and
//! votes itself: who reacted or voted isn't known, only how many. While a channel is open its
//! counts stay live (WhatsApp's live updates, renewed as they run out); view counts come only
//! with fetched posts. Seeing a post isn't reported: whatsapp-rust has no receipt for it.

use std::{collections::HashMap, sync::Arc, time::Duration};

use rusqlite::{OptionalExtension, params};
use tracing::warn;
use whatsapp_rust::{
    Jid, NewsletterMessage, NewsletterMetadata, NewsletterState, NewsletterVerification,
    prelude::{MessageInfo, wa},
    wacore::types::message::EditAttribute,
};

use estuary_base::{
    api::types::{
        ChannelDetails, EventContent, MessageBody, ReactionGroup, TimelineItem,
        TimelineItemContent,
    },
    error::CoreError,
    networks::Network as _,
    runtime::{self, AbortOnDrop},
};

use crate::{
    WhatsAppNetwork,
    convert::{Incoming, incoming, media_reference},
    messages::{MessageStore, NewMessage, Status, StoredBody},
    updates,
};

/// Posts fetched at a time (when following, opening, or scrolling back).
const POSTS_PER_FETCH: u32 = 30;

/// Whether `chat` (a chat id) is a WhatsApp channel.
pub(crate) fn is_channel(chat: &str) -> bool {
    chat.ends_with("@newsletter")
}

/// The code of a channel link (`https://whatsapp.com/channel/<code>`), if `link` is one.
pub(crate) fn invite_code(link: &str) -> Option<&str> {
    let rest = link
        .trim()
        .strip_prefix("https://")
        .or_else(|| link.trim().strip_prefix("http://"))?;
    let rest = rest.strip_prefix("www.").unwrap_or(rest);
    let code = rest.strip_prefix("whatsapp.com/channel/")?;
    let code = code.split(['/', '?', '#']).next()?;
    (!code.is_empty() && code.chars().all(|c| c.is_ascii_alphanumeric())).then_some(code)
}

fn channel_link(code: &str) -> String {
    format!("https://whatsapp.com/channel/{code}")
}

/// What the server last said about a post (see `channel_posts`).
#[derive(Debug, Clone, Default, PartialEq)]
pub(crate) struct PostCounts {
    pub(crate) server_id: u64,
    pub(crate) views: Option<u64>,
    pub(crate) reactions: Vec<(String, u64)>,
    /// `(option hash, count)`.
    pub(crate) votes: Vec<([u8; 32], u64)>,
    pub(crate) own_reaction: Option<String>,
    pub(crate) own_votes: Vec<String>,
}

fn hex(bytes: &[u8; 32]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn unhex(text: &str) -> Option<[u8; 32]> {
    let mut out = [0u8; 32];
    if text.len() != 64 {
        return None;
    }
    for (i, byte) in out.iter_mut().enumerate() {
        *byte = u8::from_str_radix(text.get(i * 2..i * 2 + 2)?, 16).ok()?;
    }
    Some(out)
}

fn to_json<T: serde::Serialize>(value: &T) -> rusqlite::Result<String> {
    serde_json::to_string(value).map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))
}

// --- Store --------------------------------------------------------------------------------------

impl MessageStore {
    /// Records a followed channel as a chat (and what's known about it).
    pub(crate) async fn put_channel(&self, meta: &NewsletterMetadata) -> Result<(), CoreError> {
        let jid = meta.jid.to_string();
        let (name, description) = (meta.name.clone(), meta.description.clone());
        let followers = i64::try_from(meta.subscriber_count).unwrap_or(i64::MAX);
        let verified = matches!(meta.verification, NewsletterVerification::Verified);
        let (code, picture, preview) = (
            meta.invite_code.clone(),
            meta.picture_url.clone(),
            meta.preview_url.clone(),
        );
        let muted = meta.muted;
        let key = jid.clone();
        self.database()
            .call(move |conn| {
                let tx = conn.transaction()?;
                tx.execute(
                    "INSERT INTO chats (jid, name, is_group, is_channel) VALUES (?1, ?2, 0, 1)
                     ON CONFLICT (jid) DO UPDATE SET name = excluded.name, is_channel = 1",
                    params![jid, name],
                )?;
                tx.execute(
                    "INSERT OR REPLACE INTO channels (jid, description, followers, verified,
                         invite_code, picture_url, preview_url)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
                    params![jid, description, followers, verified, code, picture, preview],
                )?;
                match muted {
                    Some(true) => tx.execute(
                        "INSERT OR REPLACE INTO mutes (chat, until_ms) VALUES (?1, -1)",
                        [&jid],
                    )?,
                    Some(false) => tx.execute("DELETE FROM mutes WHERE chat = ?1", [&jid])?,
                    None => 0,
                };
                tx.commit()
            })
            .await?;
        self.touch(&key);
        Ok(())
    }

    /// Channels stored as followed.
    pub(crate) async fn channel_ids(&self) -> Result<Vec<String>, CoreError> {
        self.database()
            .call(|conn| {
                let mut stmt = conn.prepare("SELECT jid FROM chats WHERE is_channel")?;
                stmt.query_map([], |row| row.get(0))?.collect()
            })
            .await
    }

    /// Forgets a channel the user stopped following: its chat, posts and details.
    pub(crate) async fn remove_channel(&self, jid: &str) -> Result<(), CoreError> {
        let key = jid.to_owned();
        let jid = jid.to_owned();
        self.database()
            .call(move |conn| {
                let tx = conn.transaction()?;
                for table in ["messages", "channel_posts", "reactions", "poll_votes"] {
                    tx.execute(&format!("DELETE FROM {table} WHERE chat = ?1"), [&jid])?;
                }
                tx.execute("DELETE FROM channels WHERE jid = ?1", [&jid])?;
                tx.execute("DELETE FROM mutes WHERE chat = ?1", [&jid])?;
                tx.execute("DELETE FROM chats WHERE jid = ?1", [&jid])?;
                tx.commit()
            })
            .await?;
        self.touch(&key);
        Ok(())
    }

    /// What's stored about channel `jid`: `(name, description, followers, verified, invite
    /// code, picture URL, preview URL)`.
    #[allow(clippy::type_complexity)]
    pub(crate) async fn channel(
        &self,
        jid: &str,
    ) -> Result<
        Option<(
            Option<String>,
            Option<String>,
            u64,
            bool,
            Option<String>,
            Option<String>,
            Option<String>,
        )>,
        CoreError,
    > {
        let jid = jid.to_owned();
        self.database()
            .call(move |conn| {
                conn.query_row(
                    "SELECT c.name, d.description, d.followers, d.verified, d.invite_code,
                            d.picture_url, d.preview_url
                     FROM chats c JOIN channels d ON d.jid = c.jid WHERE c.jid = ?1",
                    [&jid],
                    |row| {
                        Ok((
                            row.get(0)?,
                            row.get(1)?,
                            row.get::<_, Option<i64>>(2)?
                                .and_then(|n| u64::try_from(n).ok())
                                .unwrap_or(0),
                            row.get(3)?,
                            row.get(4)?,
                            row.get(5)?,
                            row.get(6)?,
                        ))
                    },
                )
                .optional()
            })
            .await
    }

    /// Records what the server said about post `id` (keeping the user's own reaction and votes).
    pub(crate) async fn set_post_counts(
        &self,
        chat: &str,
        id: &str,
        counts: PostCounts,
    ) -> Result<(), CoreError> {
        let (key, chat, id) = (chat.to_owned(), chat.to_owned(), id.to_owned());
        self.database()
            .call(move |conn| {
                let reactions = to_json(&counts.reactions)?;
                let votes = to_json(
                    &counts
                        .votes
                        .iter()
                        .map(|(hash, n)| (hex(hash), *n))
                        .collect::<Vec<_>>(),
                )?;
                let server_id = i64::try_from(counts.server_id).unwrap_or(i64::MAX);
                let views = counts.views.and_then(|v| i64::try_from(v).ok());
                conn.execute(
                    "INSERT INTO channel_posts (chat, id, server_id, views, reactions, votes)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6)
                     ON CONFLICT (chat, id) DO UPDATE SET server_id = excluded.server_id,
                         views = COALESCE(excluded.views, channel_posts.views),
                         reactions = excluded.reactions, votes = excluded.votes",
                    params![chat, id, server_id, views, reactions, votes],
                )
            })
            .await?;
        self.touch(&key);
        Ok(())
    }

    /// Updates a post's counts from a live update (by its server id); returns whether it's stored.
    pub(crate) async fn set_live_counts(
        &self,
        chat: &str,
        server_id: u64,
        reactions: Vec<(String, u64)>,
        votes: Vec<([u8; 32], u64)>,
    ) -> Result<bool, CoreError> {
        let chat = chat.to_owned();
        self.database()
            .call(move |conn| {
                let reactions = to_json(&reactions)?;
                let votes = to_json(
                    &votes
                        .iter()
                        .map(|(hash, n)| (hex(hash), *n))
                        .collect::<Vec<_>>(),
                )?;
                let server_id = i64::try_from(server_id).unwrap_or(i64::MAX);
                Ok(conn.execute(
                    "UPDATE channel_posts SET reactions = ?3, votes = ?4
                     WHERE chat = ?1 AND server_id = ?2",
                    params![chat, server_id, reactions, votes],
                )? > 0)
            })
            .await
    }

    /// The counts of posts `ids` of channel `chat`, by post id.
    pub(crate) async fn post_counts(
        &self,
        chat: &str,
        ids: Vec<String>,
    ) -> Result<HashMap<String, PostCounts>, CoreError> {
        let chat = chat.to_owned();
        self.database()
            .call(move |conn| {
                let mut stmt = conn.prepare(
                    "SELECT id, server_id, views, reactions, votes, own_reaction, own_votes
                     FROM channel_posts
                     WHERE chat = ?1 AND id IN (SELECT value FROM json_each(?2))",
                )?;
                let ids = to_json(&ids)?;
                stmt.query_map(params![chat, ids], |row| {
                    let parse = |text: Option<String>| text.unwrap_or_default();
                    let reactions: Vec<(String, u64)> =
                        serde_json::from_str(&parse(row.get(3)?)).unwrap_or_default();
                    let votes: Vec<(String, u64)> =
                        serde_json::from_str(&parse(row.get(4)?)).unwrap_or_default();
                    let own_votes: Vec<String> =
                        serde_json::from_str(&parse(row.get(6)?)).unwrap_or_default();
                    Ok((
                        row.get::<_, String>(0)?,
                        PostCounts {
                            server_id: u64::try_from(row.get::<_, i64>(1)?).unwrap_or(0),
                            views: row
                                .get::<_, Option<i64>>(2)?
                                .and_then(|v| u64::try_from(v).ok()),
                            reactions,
                            votes: votes
                                .into_iter()
                                .filter_map(|(hash, n)| Some((unhex(&hash)?, n)))
                                .collect(),
                            own_reaction: row.get(5)?,
                            own_votes,
                        },
                    ))
                })?
                .collect()
            })
            .await
    }

    /// The server id of post `id`, and the user's reaction to it.
    pub(crate) async fn post_ref(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Option<(u64, Option<String>)>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.database()
            .call(move |conn| {
                conn.query_row(
                    "SELECT server_id, own_reaction FROM channel_posts WHERE chat = ?1 AND id = ?2",
                    params![chat, id],
                    |row| {
                        Ok((
                            u64::try_from(row.get::<_, i64>(0)?).unwrap_or(0),
                            row.get(1)?,
                        ))
                    },
                )
                .optional()
            })
            .await
    }

    /// The user's own reaction to (`None`: none) or votes in a post, as sent from here.
    pub(crate) async fn set_own_post_reaction(
        &self,
        chat: &str,
        id: &str,
        reaction: Option<String>,
    ) -> Result<(), CoreError> {
        let (key, chat, id) = (chat.to_owned(), chat.to_owned(), id.to_owned());
        self.database()
            .call(move |conn| {
                conn.execute(
                    "UPDATE channel_posts SET own_reaction = ?3 WHERE chat = ?1 AND id = ?2",
                    params![chat, id, reaction],
                )
            })
            .await?;
        self.touch(&key);
        Ok(())
    }

    pub(crate) async fn set_own_post_votes(
        &self,
        chat: &str,
        id: &str,
        votes: Vec<String>,
    ) -> Result<(), CoreError> {
        let (key, chat, id) = (chat.to_owned(), chat.to_owned(), id.to_owned());
        self.database()
            .call(move |conn| {
                let votes = to_json(&votes)?;
                conn.execute(
                    "UPDATE channel_posts SET own_votes = ?3 WHERE chat = ?1 AND id = ?2",
                    params![chat, id, votes],
                )
            })
            .await?;
        self.touch(&key);
        Ok(())
    }

    /// The oldest stored post's server id: older ones are fetched from before it.
    pub(crate) async fn oldest_server_id(&self, chat: &str) -> Result<Option<u64>, CoreError> {
        let chat = chat.to_owned();
        self.database()
            .call(move |conn| {
                conn.query_row(
                    "SELECT MIN(server_id) FROM channel_posts WHERE chat = ?1",
                    [&chat],
                    |row| row.get::<_, Option<i64>>(0),
                )
            })
            .await
            .map(|id| id.and_then(|id| u64::try_from(id).ok()))
    }
}

// --- The network --------------------------------------------------------------------------------

impl WhatsAppNetwork {
    /// Brings the stored channels in step with the ones the user follows (on any device): new
    /// ones are added with their newest posts, unfollowed ones removed. Nothing without
    /// Settings › WhatsApp › Channels.
    pub async fn sync_channels(&self) -> Result<(), CoreError> {
        if !updates::channels_on() {
            return Ok(());
        }
        let client = self.client()?;
        let followed = client
            .newsletter()
            .list_subscribed()
            .await
            .map_err(|e| CoreError::network(format!("cannot list your channels: {e}")))?;
        let stored = self.store.channel_ids().await?;
        for meta in followed.iter().filter(|m| is_live(&m.state)) {
            let jid = meta.jid.to_string();
            let new = !stored.contains(&jid);
            self.store.put_channel(meta).await?;
            if new && let Err(e) = self.fetch_posts(&jid, None).await {
                warn!("cannot fetch a WhatsApp channel's posts: {e}");
            }
        }
        for jid in stored {
            if !followed
                .iter()
                .any(|m| m.jid.to_string() == jid && is_live(&m.state))
            {
                self.store.remove_channel(&jid).await?;
            }
        }
        Ok(())
    }

    /// Fetches up to [`POSTS_PER_FETCH`] posts of channel `chat` before server id `before`
    /// (`None`: the newest) and stores them. Returns how many came.
    pub(crate) async fn fetch_posts(
        &self,
        chat: &str,
        before: Option<u64>,
    ) -> Result<usize, CoreError> {
        let jid: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad channel id: {e}")))?;
        let posts = self
            .client()?
            .newsletter()
            .get_messages(jid, POSTS_PER_FETCH, before)
            .await
            .map_err(|e| CoreError::network(format!("cannot fetch the channel's posts: {e}")))?;
        let count = posts.len();
        for post in posts {
            if let Err(e) = self.store_fetched_post(chat, post).await {
                warn!("cannot store a WhatsApp channel post: {e}");
            }
        }
        Ok(count)
    }

    async fn store_fetched_post(&self, chat: &str, post: NewsletterMessage) -> Result<(), CoreError> {
        let id = post
            .message_id
            .as_ref()
            .map_or_else(|| format!("s{}", post.server_id), ToString::to_string);
        let counts = PostCounts {
            server_id: post.server_id,
            views: post.views_count,
            reactions: post
                .reactions
                .iter()
                .map(|r| (r.code.clone(), r.count))
                .collect(),
            votes: post.votes.iter().map(|v| (v.option_hash, v.count)).collect(),
            ..PostCounts::default()
        };
        let seconds = post.original_timestamp.unwrap_or(post.timestamp);
        let timestamp_ms = i64::try_from(seconds.saturating_mul(1000)).unwrap_or(i64::MAX);
        match &post.message {
            // Deleted by its admin.
            None if matches!(post.edit, EditAttribute::AdminRevoke) => {
                let _ = self.store.edit(chat, &id, StoredBody::Revoked).await;
            }
            None => return Ok(()),
            Some(message) => {
                let edited = matches!(post.edit, EditAttribute::AdminEdit);
                self.store_post(chat, &id, timestamp_ms, message, false, edited)
                    .await?;
            }
        }
        self.store.set_post_counts(chat, &id, counts).await
    }

    /// Stores a post (`message`, id `id`) of channel `chat`, or applies it if it edits one.
    async fn store_post(
        &self,
        chat: &str,
        id: &str,
        timestamp_ms: i64,
        message: &wa::Message,
        unread: bool,
        edited: bool,
    ) -> Result<(), CoreError> {
        match incoming(message) {
            Incoming::New(body) => {
                let media = media_reference(message, &body);
                let new = NewMessage {
                    chat: chat.to_owned(),
                    id: id.to_owned(),
                    sender: chat.to_owned(),
                    sender_name: None,
                    from_me: false,
                    timestamp_ms,
                    body: body.clone(),
                    media,
                    status: Status::Received,
                    wire_chat: chat.to_owned(),
                    wire_sender: chat.to_owned(),
                    is_group: false,
                    reply_to: None,
                    forwarded: 0,
                    thread_root: None,
                };
                let inserted = self.store.insert(new, unread).await?;
                // Fetched again after an edit: the stored post takes the new text.
                if edited && inserted == crate::messages::Inserted::Duplicate {
                    self.store.edit(chat, id, body).await?;
                }
            }
            Incoming::Edit { target, body } => {
                self.store.edit(chat, &target, body).await?;
            }
            Incoming::Revoke { target } => {
                self.store.edit(chat, &target, StoredBody::Revoked).await?;
            }
            _ => {}
        }
        Ok(())
    }

    /// A post that just came in on a followed channel.
    pub(crate) async fn on_channel_post(&self, info: &MessageInfo, message: &wa::Message) {
        if !updates::channels_on() {
            return;
        }
        let chat = info.source.chat.to_non_ad().to_string();
        // A channel followed since the last sync: its details first.
        if !matches!(self.store.chat(&chat).await, Ok(Some(row)) if row.is_channel)
            && let Err(e) = self.sync_channels().await
        {
            warn!("cannot fetch the WhatsApp channels followed: {e}");
        }
        let id = info.id.to_string();
        let result = self
            .store_post(&chat, &id, info.timestamp.as_millis(), message, true, false)
            .await;
        if let Err(e) = result {
            warn!("cannot store a WhatsApp channel post: {e}");
            return;
        }
        if let Some(server_id) = info.newsletter_server_id {
            let counts = PostCounts {
                server_id,
                ..PostCounts::default()
            };
            if let Err(e) = self.store.set_post_counts(&chat, &id, counts).await {
                warn!("cannot store a WhatsApp channel post: {e}");
            }
        }
    }

    /// New reaction and vote counts of an open channel's posts.
    pub(crate) async fn on_channel_counts(
        &self,
        update: &whatsapp_rust::types::events::NewsletterLiveUpdate,
    ) {
        let chat = update.newsletter_jid.to_non_ad().to_string();
        let mut changed = false;
        for post in &update.messages {
            let reactions = post
                .reactions
                .iter()
                .map(|r| (r.code.clone(), r.count))
                .collect();
            let votes = post.votes.iter().map(|v| (v.option_hash, v.count)).collect();
            match self
                .store
                .set_live_counts(&chat, post.server_id, reactions, votes)
                .await
            {
                Ok(found) => changed |= found,
                Err(e) => warn!("cannot store a WhatsApp channel's counts: {e}"),
            }
        }
        if changed {
            self.store.touch(&chat);
        }
    }

    /// While the returned task runs (an open channel), its newest posts are fetched once and its
    /// counts kept live.
    pub(crate) fn follow_open_channel(self: &Arc<Self>, chat: &str) -> AbortOnDrop<()> {
        let (network, chat) = (Arc::downgrade(self), chat.to_owned());
        runtime::spawn_guarded(async move {
            let Ok(jid) = chat.parse::<Jid>() else {
                return;
            };
            if let Some(network) = network.upgrade()
                && let Err(e) = network.fetch_posts(&chat, None).await
            {
                warn!("cannot fetch a WhatsApp channel's posts: {e}");
            }
            loop {
                let Some(client) = network.upgrade().and_then(|n| n.client_opt()) else {
                    return;
                };
                let wait = match client.newsletter().subscribe_live_updates(jid.clone()).await {
                    // Renewed a little before it runs out.
                    Ok(seconds) => Duration::from_secs(seconds.saturating_sub(10).max(20)),
                    Err(e) => {
                        warn!("cannot follow a WhatsApp channel's counts: {e}");
                        Duration::from_secs(120)
                    }
                };
                drop(client);
                tokio::time::sleep(wait).await;
            }
        })
    }

    /// The channel a link (`https://whatsapp.com/channel/<code>`) leads to, without following it.
    pub async fn channel_preview(&self, link: &str) -> Result<ChannelDetails, CoreError> {
        let code = invite_code(link)
            .ok_or_else(|| CoreError::invalid_argument("not a WhatsApp channel link"))?;
        let meta = self
            .client()?
            .newsletter()
            .get_metadata_by_invite(code)
            .await
            .map_err(|e| CoreError::network(format!("cannot find that channel: {e}")))?;
        if !is_live(&meta.state) {
            return Err(CoreError::not_found("that channel (it was closed)"));
        }
        let following = matches!(self.store.chat(&meta.jid.to_string()).await, Ok(Some(row)) if row.is_channel);
        Ok(self.details(&meta, following))
    }

    /// The details of channel `jid` (followed or not), from WhatsApp.
    pub async fn channel_details(&self, jid: &str) -> Result<ChannelDetails, CoreError> {
        let parsed: Jid = jid
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad channel id: {e}")))?;
        let following = matches!(self.store.chat(jid).await, Ok(Some(row)) if row.is_channel);
        match self.client()?.newsletter().get_metadata(&parsed).await {
            Ok(meta) => {
                if following {
                    self.store.put_channel(&meta).await?;
                }
                Ok(self.details(&meta, following))
            }
            // Offline: what's stored.
            Err(e) => match self.store.channel(jid).await? {
                Some((name, description, followers, verified, code, _, _)) => {
                    let muted = self.store.is_muted(jid, chrono::Utc::now().timestamp_millis()).await?;
                    Ok(ChannelDetails {
                        account_id: self.id().to_string(),
                        id: jid.to_owned(),
                        name: name.unwrap_or_default(),
                        description,
                        followers,
                        verified,
                        avatar_url: Some(jid.to_owned()),
                        link: code.as_deref().map(channel_link),
                        following,
                        muted,
                    })
                }
                None => Err(CoreError::network(format!("cannot fetch the channel: {e}"))),
            },
        }
    }

    fn details(&self, meta: &NewsletterMetadata, following: bool) -> ChannelDetails {
        ChannelDetails {
            account_id: self.id().to_string(),
            id: meta.jid.to_string(),
            name: meta.name.clone(),
            description: meta.description.clone(),
            followers: meta.subscriber_count,
            verified: matches!(meta.verification, NewsletterVerification::Verified),
            avatar_url: Some(meta.jid.to_string()),
            link: meta.invite_code.as_deref().map(channel_link),
            following,
            muted: meta.muted.unwrap_or(false),
        }
    }

    /// Follows channel `jid`: it becomes a chat, with its newest posts.
    pub async fn follow_channel(&self, jid: &str) -> Result<(), CoreError> {
        if !updates::channels_on() {
            return Err(CoreError::unsupported(
                "turn on WhatsApp Channels in Settings › WhatsApp first",
            ));
        }
        let parsed: Jid = jid
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad channel id: {e}")))?;
        let meta = self
            .client()?
            .newsletter()
            .join(&parsed)
            .await
            .map_err(|e| CoreError::network(format!("cannot follow the channel: {e}")))?;
        self.store.put_channel(&meta).await?;
        if let Err(e) = self.fetch_posts(jid, None).await {
            warn!("cannot fetch a WhatsApp channel's posts: {e}");
        }
        Ok(())
    }

    /// Stops following channel `jid`: its chat goes.
    pub async fn unfollow_channel(&self, jid: &str) -> Result<(), CoreError> {
        let parsed: Jid = jid
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad channel id: {e}")))?;
        self.client()?
            .newsletter()
            .leave(&parsed)
            .await
            .map_err(|e| CoreError::network(format!("cannot unfollow the channel: {e}")))?;
        self.store.remove_channel(jid).await
    }

    /// Mutes or unmutes a followed channel (its "Mute" on WhatsApp).
    pub(crate) async fn mute_channel(&self, jid: &str, muted: bool) -> Result<(), CoreError> {
        let parsed: Jid = jid
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad channel id: {e}")))?;
        self.client()?
            .newsletter()
            .set_admin_mute(&parsed, muted)
            .await
            .map_err(|e| CoreError::network(format!("cannot change the channel's notifications: {e}")))?;
        self.store.set_muted(jid, muted.then_some(-1)).await
    }

    /// Reacts to post `id` with `emoji`, or takes the user's reaction back if it's the same.
    pub(crate) async fn react_in_channel(
        &self,
        chat: &str,
        id: &str,
        emoji: &str,
    ) -> Result<(), CoreError> {
        let (server_id, current) = self
            .store
            .post_ref(chat, id)
            .await?
            .ok_or_else(|| CoreError::not_found("that post"))?;
        let jid: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad channel id: {e}")))?;
        let emoji = if current.as_deref() == Some(emoji) { "" } else { emoji };
        self.client()?
            .newsletter()
            .send_reaction_raw(&jid, server_id, emoji)
            .await
            .map_err(|e| CoreError::network(format!("cannot react: {e}")))?;
        self.store
            .set_own_post_reaction(chat, id, (!emoji.is_empty()).then(|| emoji.to_owned()))
            .await
    }

    /// Votes for `answers` (their names) in poll post `id`.
    pub(crate) async fn vote_in_channel(
        &self,
        chat: &str,
        id: &str,
        answers: Vec<String>,
    ) -> Result<(), CoreError> {
        let (server_id, _) = self
            .store
            .post_ref(chat, id)
            .await?
            .ok_or_else(|| CoreError::not_found("that poll"))?;
        let jid: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad channel id: {e}")))?;
        let hashes: Vec<[u8; 32]> = answers
            .iter()
            .map(|answer| whatsapp_rust::wacore::poll::compute_option_hash(answer))
            .collect();
        self.client()?
            .newsletter()
            .send_poll_vote_raw(&jid, server_id, &hashes)
            .await
            .map_err(|e| CoreError::network(format!("cannot vote: {e}")))?;
        self.store.set_own_post_votes(chat, id, answers).await
    }

    /// A channel's picture (`preview`: the small one), fetched over HTTPS from where WhatsApp
    /// said it is.
    pub(crate) async fn channel_picture(
        &self,
        jid: &str,
        preview: bool,
    ) -> Result<Option<Vec<u8>>, CoreError> {
        let stored = self.store.channel(jid).await?;
        let url = match stored {
            Some((.., picture, small)) => if preview { small.or(picture) } else { picture.or(small) },
            None => {
                // Not followed (a link's preview): ask WhatsApp.
                let parsed: Jid = jid
                    .parse()
                    .map_err(|e| CoreError::invalid_argument(format!("bad channel id: {e}")))?;
                let meta = self
                    .client()?
                    .newsletter()
                    .get_metadata(&parsed)
                    .await
                    .map_err(|e| CoreError::network(format!("cannot fetch the channel: {e}")))?;
                if preview { meta.preview_url.or(meta.picture_url) } else { meta.picture_url.or(meta.preview_url) }
            }
        };
        let Some(url) = url else {
            return Ok(None);
        };
        let url = if url.starts_with("https://") {
            url
        } else {
            format!("https://mmg.whatsapp.net{url}")
        };
        let response = super::http_client()
            .get(&url)
            .send()
            .await
            .and_then(reqwest::Response::error_for_status)
            .map_err(|e| CoreError::network(format!("cannot fetch the channel's picture: {e}")))?;
        let bytes = response
            .bytes()
            .await
            .map_err(|e| CoreError::network(format!("cannot fetch the channel's picture: {e}")))?;
        Ok(Some(bytes.to_vec()))
    }
}

/// A channel that can be read (not closed or suspended).
fn is_live(state: &NewsletterState) -> bool {
    matches!(state, NewsletterState::Active)
}

// --- The timeline -------------------------------------------------------------------------------

/// Gives a channel's posts WhatsApp's counts: reactions (counts only; the user's own marked),
/// poll votes and views. Nothing can be replied to, edited or deleted.
pub(crate) fn apply_counts(items: &mut [TimelineItem], counts: &HashMap<String, PostCounts>) {
    for item in items {
        let TimelineItemContent::Event { event } = &mut item.content else {
            continue;
        };
        event.can_reply = false;
        event.can_edit = false;
        event.can_delete = false;
        event.sender_name = None;
        let Some(post) = event.event_id.as_deref().and_then(|id| counts.get(id)) else {
            continue;
        };
        event.views = post.views;
        event.reactions = post
            .reactions
            .iter()
            .filter(|(_, n)| *n > 0)
            .map(|(emoji, n)| ReactionGroup {
                key: emoji.clone(),
                count: u32::try_from(*n).unwrap_or(u32::MAX),
                senders: Vec::new(),
                reactors: Vec::new(),
                is_own: post.own_reaction.as_deref() == Some(emoji.as_str()),
            })
            .collect();
        if let EventContent::Message {
            body: MessageBody::Poll {
                poll: Some(poll), ..
            },
        } = &mut event.content
        {
            let mut voters = 0u64;
            for answer in &mut poll.answers {
                let hash = whatsapp_rust::wacore::poll::compute_option_hash(&answer.id);
                let n = post
                    .votes
                    .iter()
                    .find(|(h, _)| *h == hash)
                    .map_or(0, |(_, n)| *n);
                answer.votes = u32::try_from(n).unwrap_or(u32::MAX);
                answer.is_own_vote = post.own_votes.contains(&answer.id);
                voters = voters.max(n);
            }
            poll.voters = u32::try_from(voters).unwrap_or(u32::MAX);
            // Followers can't add answers to a channel's polls.
            poll.can_add_answer = false;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_channel_links() {
        assert_eq!(
            invite_code("https://whatsapp.com/channel/0029VaABCdef123"),
            Some("0029VaABCdef123")
        );
        assert_eq!(
            invite_code("https://www.whatsapp.com/channel/0029Va?utm=x"),
            Some("0029Va")
        );
        assert_eq!(invite_code("https://chat.whatsapp.com/ABC"), None);
        assert_eq!(invite_code("https://whatsapp.com/channel/"), None);
    }

    #[test]
    fn hashes_round_trip() {
        let hash = [7u8; 32];
        assert_eq!(unhex(&hex(&hash)), Some(hash));
        assert_eq!(unhex("zz"), None);
    }
}
