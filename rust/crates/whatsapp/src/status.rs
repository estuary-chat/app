//! WhatsApp Status: the user's contacts' status updates (stories) of the last 24 hours and the
//! user's own, only with Settings › WhatsApp › Status on (see `updates`).
//!
//! Updates arrive like messages, in `status@broadcast` from their author, and are kept in
//! `statuses` until they're a day old. Seeing one sends WhatsApp's seen receipt to its author,
//! unless the user turned read receipts off (WhatsApp then reports neither way, and the library
//! leaves that to us). The user's own updates go to the people their phone's status privacy names
//! ("My contacts", "My contacts except…", "Only share with…"); Estuary works out who that is from
//! the contacts the phone synced, and posts nothing while the phone hasn't said (or chose close
//! friends or a custom list, which Estuary can't send to). Viewers of the user's updates (and
//! their reactions) come as receipts and reactions, into `status_views`.
//!
//! Updates from before Estuary was linked aren't shown: whatsapp-rust doesn't read the ones
//! history sync carries.

use std::collections::{HashMap, HashSet};

use rusqlite::{OptionalExtension, params};
use tracing::warn;
use whatsapp_rust::{
    Jid, StatusPrivacySetting, StatusSendOptions,
    prelude::{MessageBuilderExt as _, MessageExt as _, MessageField, MessageInfo, wa},
    types::{events::Receipt, presence::ReceiptType},
    waproto::protobuf::Enumeration as _,
};

use estuary_base::{
    api::types::{MediaKind, MediaUpload, StatusAudience, StatusAuthor, StatusUpdate, StatusViewer},
    error::CoreError,
    networks::Network as _,
};

use crate::{
    WhatsAppNetwork,
    convert::{self, Incoming, incoming, media_reference, quote_text},
    mentions::{self, MentionNames},
    messages::{MessageStore, StoredBody, StoredMedia, StoredMediaInfo, StoredReply},
    person_label, updates,
};

/// Where status updates are addressed.
pub(crate) const STATUS_CHAT: &str = "status@broadcast";

/// How long an update is shown.
const DAY_MS: i64 = 24 * 60 * 60 * 1000;

/// The media source id of update `id` by `author` (see `convert::media_source`): both, as the
/// part after [`STATUS_CHAT`].
fn media_id(author: &str, id: &str) -> String {
    format!("{author}{}{id}", convert::SEP)
}

/// `(author, id)` back from [`media_id`].
pub(crate) fn parse_media_id(media_id: &str) -> Option<(&str, &str)> {
    media_id.split_once(convert::SEP)
}

/// A stored status update, with its author's name.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct StatusRow {
    pub(crate) author: String,
    pub(crate) id: String,
    pub(crate) from_me: bool,
    pub(crate) timestamp_ms: i64,
    pub(crate) body: StoredBody,
    pub(crate) background: Option<u32>,
    pub(crate) font: Option<i32>,
    pub(crate) seen: bool,
    pub(crate) name: Option<String>,
    pub(crate) phone: Option<String>,
}

/// A new update to store.
pub(crate) struct NewStatus {
    pub(crate) author: String,
    pub(crate) id: String,
    pub(crate) from_me: bool,
    pub(crate) timestamp_ms: i64,
    pub(crate) body: StoredBody,
    pub(crate) background: Option<u32>,
    pub(crate) font: Option<i32>,
    pub(crate) media: Option<Vec<u8>>,
    pub(crate) wire_sender: String,
    /// The user's own: who it went to.
    pub(crate) recipients: Option<Vec<String>>,
}

/// Someone who saw one of the user's updates.
struct ViewRow {
    id: String,
    viewer: String,
    name: Option<String>,
    phone: Option<String>,
    timestamp_ms: i64,
    reaction: Option<String>,
}

fn json<T: serde::Serialize>(value: &T) -> rusqlite::Result<String> {
    serde_json::to_string(value).map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))
}

// --- Store --------------------------------------------------------------------------------------

impl MessageStore {
    pub(crate) async fn put_status(&self, status: NewStatus) -> Result<(), CoreError> {
        self.database()
            .call(move |conn| {
                let body = json(&status.body)?;
                let recipients = status.recipients.as_ref().map(json).transpose()?;
                conn.execute(
                    "INSERT OR IGNORE INTO statuses (author, id, from_me, timestamp_ms, body,
                         background, font, media, wire_sender, seen, recipients)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?3, ?10)",
                    params![
                        status.author,
                        status.id,
                        status.from_me,
                        status.timestamp_ms,
                        body,
                        status.background,
                        status.font,
                        status.media,
                        status.wire_sender,
                        recipients,
                    ],
                )
            })
            .await?;
        Ok(())
    }

    /// Takes update `id` by `author` away (they deleted it); returns whether it was there.
    pub(crate) async fn remove_status(&self, author: &str, id: &str) -> Result<bool, CoreError> {
        let (author, id) = (author.to_owned(), id.to_owned());
        self.database()
            .call(move |conn| {
                let tx = conn.transaction()?;
                let removed = tx.execute(
                    "DELETE FROM statuses WHERE author = ?1 AND id = ?2",
                    params![author, id],
                )?;
                tx.execute("DELETE FROM status_views WHERE id = ?1", [&id])?;
                tx.commit()?;
                Ok(removed > 0)
            })
            .await
    }

    /// Updates of the last day (older ones are deleted), oldest first.
    pub(crate) async fn statuses(&self, now_ms: i64) -> Result<Vec<StatusRow>, CoreError> {
        self.database()
            .call(move |conn| {
                let tx = conn.transaction()?;
                tx.execute(
                    "DELETE FROM status_views WHERE id IN
                         (SELECT id FROM statuses WHERE timestamp_ms < ?1)",
                    [now_ms - DAY_MS],
                )?;
                tx.execute("DELETE FROM statuses WHERE timestamp_ms < ?1", [now_ms - DAY_MS])?;
                let rows = {
                    let mut stmt = tx.prepare(
                        "SELECT s.author, s.id, s.from_me, s.timestamp_ms, s.body, s.background,
                                s.font, s.seen,
                                COALESCE(k.phonebook_name, k.full_name, k.push_name),
                                (SELECT i.wire FROM identities i
                                 WHERE i.id = s.author AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1)
                         FROM statuses s LEFT JOIN contacts k ON k.jid = s.author
                         ORDER BY s.timestamp_ms",
                    )?;
                    stmt.query_map([], |row| {
                        let body: String = row.get(4)?;
                        Ok(StatusRow {
                            author: row.get(0)?,
                            id: row.get(1)?,
                            from_me: row.get(2)?,
                            timestamp_ms: row.get(3)?,
                            body: serde_json::from_str(&body).unwrap_or(StoredBody::Unsupported {
                                kind: "status".to_owned(),
                            }),
                            background: row
                                .get::<_, Option<i64>>(5)?
                                .and_then(|v| u32::try_from(v).ok()),
                            font: row.get(6)?,
                            seen: row.get(7)?,
                            name: row.get(8)?,
                            phone: row.get(9)?,
                        })
                    })?
                    .collect::<rusqlite::Result<Vec<_>>>()?
                };
                tx.commit()?;
                Ok(rows)
            })
            .await
    }

    /// Marks update `id` by `author` seen; returns how WhatsApp addressed its author if it
    /// wasn't seen before (for the receipt).
    pub(crate) async fn set_status_seen(
        &self,
        author: &str,
        id: &str,
    ) -> Result<Option<String>, CoreError> {
        let (author, id) = (author.to_owned(), id.to_owned());
        self.database()
            .call(move |conn| {
                let wire: Option<String> = conn
                    .query_row(
                        "SELECT wire_sender FROM statuses
                         WHERE author = ?1 AND id = ?2 AND NOT seen AND NOT from_me",
                        params![author, id],
                        |row| row.get(0),
                    )
                    .optional()?;
                conn.execute(
                    "UPDATE statuses SET seen = 1 WHERE author = ?1 AND id = ?2",
                    params![author, id],
                )?;
                Ok(wire)
            })
            .await
    }

    /// Seen on another of the user's devices.
    pub(crate) async fn set_statuses_seen(&self, ids: Vec<String>) -> Result<(), CoreError> {
        self.database()
            .call(move |conn| {
                let ids = json(&ids)?;
                conn.execute(
                    "UPDATE statuses SET seen = 1 WHERE id IN (SELECT value FROM json_each(?1))",
                    [ids],
                )
            })
            .await?;
        Ok(())
    }

    /// `viewer` saw the user's update `id` (and reacted with `reaction`, if given). Nothing if
    /// `id` isn't one of the user's updates.
    pub(crate) async fn add_status_view(
        &self,
        id: &str,
        viewer: &str,
        timestamp_ms: i64,
        reaction: Option<String>,
    ) -> Result<bool, CoreError> {
        let (id, viewer) = (id.to_owned(), viewer.to_owned());
        self.database()
            .call(move |conn| {
                let own: bool = conn.query_row(
                    "SELECT EXISTS (SELECT 1 FROM statuses WHERE id = ?1 AND from_me)",
                    [&id],
                    |row| row.get(0),
                )?;
                if !own {
                    return Ok(false);
                }
                conn.execute(
                    "INSERT INTO status_views (id, viewer, timestamp_ms, reaction)
                     VALUES (?1, ?2, ?3, ?4)
                     ON CONFLICT (id, viewer) DO UPDATE SET
                         reaction = COALESCE(excluded.reaction, status_views.reaction)",
                    params![id, viewer, timestamp_ms, reaction],
                )?;
                Ok(true)
            })
            .await
    }

    async fn status_views(&self) -> Result<Vec<ViewRow>, CoreError> {
        self.database()
            .call(|conn| {
                let mut stmt = conn.prepare(
                    "SELECT v.id, v.viewer, COALESCE(k.phonebook_name, k.full_name, k.push_name),
                            (SELECT i.wire FROM identities i
                             WHERE i.id = v.viewer AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1),
                            v.timestamp_ms, v.reaction
                     FROM status_views v LEFT JOIN contacts k ON k.jid = v.viewer
                     ORDER BY v.timestamp_ms DESC",
                )?;
                stmt.query_map([], |row| {
                    Ok(ViewRow {
                        id: row.get(0)?,
                        viewer: row.get(1)?,
                        name: row.get(2)?,
                        phone: row.get(3)?,
                        timestamp_ms: row.get(4)?,
                        reaction: row.get(5)?,
                    })
                })?
                .collect()
            })
            .await
    }

    /// What's needed to download update `id`'s file.
    pub(crate) async fn status_media(
        &self,
        author: &str,
        id: &str,
    ) -> Result<Option<Vec<u8>>, CoreError> {
        let (author, id) = (author.to_owned(), id.to_owned());
        self.database()
            .call(move |conn| {
                conn.query_row(
                    "SELECT media FROM statuses WHERE author = ?1 AND id = ?2",
                    params![author, id],
                    |row| row.get(0),
                )
                .optional()
                .map(Option::flatten)
            })
            .await
    }

    /// The user's update `id`: who it went to.
    async fn status_recipients(&self, id: &str) -> Result<Option<Vec<String>>, CoreError> {
        let id = id.to_owned();
        self.database()
            .call(move |conn| {
                let text: Option<Option<String>> = conn
                    .query_row(
                        "SELECT recipients FROM statuses WHERE id = ?1 AND from_me",
                        [&id],
                        |row| row.get(0),
                    )
                    .optional()?;
                Ok(text
                    .flatten()
                    .and_then(|t| serde_json::from_str::<Vec<String>>(&t).ok()))
            })
            .await
    }

    /// Update `id` by `author`, as stored: its body and how WhatsApp addressed its author.
    async fn status_body(
        &self,
        author: &str,
        id: &str,
    ) -> Result<Option<(StoredBody, String)>, CoreError> {
        let (author, id) = (author.to_owned(), id.to_owned());
        self.database()
            .call(move |conn| {
                conn.query_row(
                    "SELECT body, wire_sender FROM statuses WHERE author = ?1 AND id = ?2",
                    params![author, id],
                    |row| {
                        let body: String = row.get(0)?;
                        Ok((
                            serde_json::from_str(&body).unwrap_or(StoredBody::Unsupported {
                                kind: "status".to_owned(),
                            }),
                            row.get::<_, String>(1)?,
                        ))
                    },
                )
                .optional()
            })
            .await
    }

    /// The people in the user's address book (as their phone synced it): `(identity id, LID,
    /// phone-number JID)`.
    async fn address_book(
        &self,
    ) -> Result<Vec<(String, Option<String>, Option<String>)>, CoreError> {
        self.database()
            .call(|conn| {
                let mut stmt = conn.prepare(
                    "SELECT k.jid,
                            (SELECT i.wire FROM identities i
                             WHERE i.id = k.jid AND i.wire LIKE '%@lid' LIMIT 1),
                            (SELECT i.wire FROM identities i
                             WHERE i.id = k.jid AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1)
                     FROM contacts k WHERE k.full_name IS NOT NULL",
                )?;
                stmt.query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?
                    .collect()
            })
            .await
    }
}

// --- The network --------------------------------------------------------------------------------

impl WhatsAppNetwork {
    /// A status update (or its deletion, or a reaction to one of the user's) that came in.
    pub(crate) async fn on_status(&self, info: &MessageInfo, message: &wa::Message) {
        if !updates::status_on() {
            return;
        }
        if let Err(e) = self.store_status(info, message).await {
            warn!("cannot store a WhatsApp status update: {e}");
        }
    }

    async fn store_status(&self, info: &MessageInfo, message: &wa::Message) -> Result<(), CoreError> {
        let source = &info.source;
        let author = if source.is_from_me {
            self.own_id().await?
        } else {
            self.identity(&source.sender.to_non_ad(), source.sender_alt.as_ref())
                .await?
        };
        match incoming(message) {
            Incoming::New(body) => {
                if !matches!(body, StoredBody::Text { .. } | StoredBody::Media { .. })
                    || info.is_expired_status()
                {
                    return Ok(());
                }
                let push_name = Some(info.push_name.to_string()).filter(|n| !n.is_empty());
                if !source.is_from_me {
                    self.store.set_contact(&author, None, push_name).await?;
                }
                let text = message.get_base_message().extended_text_message.as_option().cloned();
                let media = media_reference(message, &body);
                self.store
                    .put_status(NewStatus {
                        author,
                        id: info.id.to_string(),
                        from_me: source.is_from_me,
                        timestamp_ms: info.timestamp.as_millis(),
                        body,
                        background: text.as_ref().and_then(|t| t.background_argb),
                        font: text.as_ref().and_then(|t| t.font.as_ref()).map(|f| f.to_i32()),
                        media,
                        wire_sender: source.sender.to_non_ad().to_string(),
                        recipients: None,
                    })
                    .await?;
            }
            Incoming::Revoke { target } => {
                self.store.remove_status(&author, &target).await?;
            }
            Incoming::React { target, emoji } if !source.is_from_me => {
                let reaction = (!emoji.is_empty()).then_some(emoji);
                self.store
                    .add_status_view(&target, &author, info.timestamp.as_millis(), reaction)
                    .await?;
            }
            _ => return Ok(()),
        }
        self.statuses_changed();
        Ok(())
    }

    /// A receipt about a status update: someone saw one of the user's, or the user saw one on
    /// another device.
    pub(crate) async fn on_status_receipt(&self, receipt: &Receipt) -> Result<(), CoreError> {
        if !updates::status_on() {
            return Ok(());
        }
        let ids: Vec<String> = receipt.message_ids.iter().map(ToString::to_string).collect();
        match receipt.r#type {
            ReceiptType::ReadSelf | ReceiptType::PlayedSelf => {
                self.store.set_statuses_seen(ids).await?;
            }
            ReceiptType::Read | ReceiptType::Played if !receipt.source.is_from_me => {
                let viewer = self
                    .identity(
                        &receipt.source.sender.to_non_ad(),
                        receipt.source.sender_alt.as_ref(),
                    )
                    .await?;
                for id in ids {
                    self.store
                        .add_status_view(&id, &viewer, receipt.timestamp.as_millis(), None)
                        .await?;
                }
            }
            _ => return Ok(()),
        }
        self.statuses_changed();
        Ok(())
    }

    pub(crate) fn statuses_changed(&self) {
        let _ = self.status_changes.send(());
    }

    /// The status updates of the last day, by author: the user's own first, then the others,
    /// those with unseen updates first, latest first.
    pub async fn statuses(&self) -> Result<Vec<StatusAuthor>, CoreError> {
        let account_id = self.id().to_string();
        let own = self.own_id().await.ok();
        let rows = self
            .store
            .statuses(chrono::Utc::now().timestamp_millis())
            .await?;
        let mut views: HashMap<String, Vec<StatusViewer>> = HashMap::new();
        for view in self.store.status_views().await? {
            views.entry(view.id.clone()).or_default().push(StatusViewer {
                name: view
                    .name
                    .clone()
                    .unwrap_or_else(|| person_label(view.phone.as_deref(), &view.viewer)),
                avatar_url: Some(view.phone.clone().unwrap_or_else(|| view.viewer.clone())),
                user_id: view.viewer,
                timestamp_ms: u64::try_from(view.timestamp_ms).unwrap_or(0),
                reaction: view.reaction,
            });
        }
        let names = MentionNames::default();
        let mut authors: Vec<StatusAuthor> = Vec::new();
        for row in rows {
            let is_own = row.from_me || own.as_deref() == Some(row.author.as_str());
            let update = StatusUpdate {
                account_id: account_id.clone(),
                author_id: row.author.clone(),
                id: row.id.clone(),
                is_own,
                timestamp_ms: u64::try_from(row.timestamp_ms).unwrap_or(0),
                body: mentions::shown_body(
                    &row.body,
                    Some((STATUS_CHAT, &media_id(&row.author, &row.id))),
                    &names,
                ),
                background_argb: row.background,
                font: row.font,
                seen: row.seen || is_own,
                viewers: if is_own {
                    views.remove(&row.id).unwrap_or_default()
                } else {
                    Vec::new()
                },
            };
            match authors.iter_mut().find(|a| a.user_id == row.author) {
                Some(author) => {
                    author.all_seen &= update.seen;
                    author.updates.push(update);
                }
                None => authors.push(StatusAuthor {
                    account_id: account_id.clone(),
                    user_id: row.author.clone(),
                    name: if is_own {
                        String::new()
                    } else {
                        row.name
                            .clone()
                            .unwrap_or_else(|| person_label(row.phone.as_deref(), &row.author))
                    },
                    avatar_url: Some(row.phone.clone().unwrap_or_else(|| row.author.clone())),
                    is_own,
                    all_seen: update.seen,
                    updates: vec![update],
                }),
            }
        }
        let latest = |a: &StatusAuthor| a.updates.last().map_or(0, |u| u.timestamp_ms);
        authors.sort_by(|a, b| {
            b.is_own
                .cmp(&a.is_own)
                .then(a.all_seen.cmp(&b.all_seen))
                .then(latest(b).cmp(&latest(a)))
        });
        Ok(authors)
    }

    /// The user saw update `id` by `author`: its author is told (unless the user doesn't send
    /// read receipts).
    pub async fn mark_status_seen(&self, author: &str, id: &str) -> Result<(), CoreError> {
        let Some(wire) = self.store.set_status_seen(author, id).await? else {
            return Ok(());
        };
        self.statuses_changed();
        let sends_receipts = self
            .prefs_impl()
            .await
            .map(|p| p.send_read_receipts)
            .unwrap_or(true);
        if !sends_receipts {
            return Ok(());
        }
        let sender: Jid = wire
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad status author: {e}")))?;
        self.client()?
            .mark_as_read(&Jid::status_broadcast(), Some(&sender), &[id])
            .await
            .map_err(|e| CoreError::network(format!("cannot mark the status seen: {e}")))
    }

    /// Who sees the user's updates, as their phone set it.
    pub fn status_audience(&self) -> Result<StatusAudience, CoreError> {
        use wa::sync_action_value::status_privacy_action::StatusDistributionMode as Mode;
        let Some(action) = self.client()?.status().audience() else {
            return Ok(StatusAudience::Unknown);
        };
        let count = u32::try_from(action.user_jid.len()).unwrap_or(u32::MAX);
        Ok(match action.mode.as_ref().and_then(|m| m.as_known()) {
            Some(Mode::CONTACTS) => StatusAudience::MyContacts,
            Some(Mode::DENY_LIST) => StatusAudience::ContactsExcept { count },
            Some(Mode::ALLOW_LIST) => StatusAudience::OnlyShareWith { count },
            Some(_) => StatusAudience::Unsupported,
            None => StatusAudience::Unknown,
        })
    }

    /// Who a new update goes to, and how WhatsApp is told so: from the phone's status privacy
    /// and the contacts it synced. Fails when the phone hasn't said, or chose a list Estuary
    /// can't send to.
    async fn audience_recipients(&self) -> Result<(Vec<Jid>, StatusPrivacySetting), CoreError> {
        let client = self.client()?;
        let audience = self.status_audience()?;
        let setting = match audience {
            StatusAudience::MyContacts => StatusPrivacySetting::Contacts,
            StatusAudience::ContactsExcept { .. } => StatusPrivacySetting::DenyList,
            StatusAudience::OnlyShareWith { .. } => StatusPrivacySetting::AllowList,
            StatusAudience::Unknown => {
                return Err(CoreError::unsupported(
                    "WhatsApp hasn't told Estuary yet who sees your status. Open Status \
                     privacy in WhatsApp on your phone once, then try again.",
                ));
            }
            StatusAudience::Unsupported => {
                return Err(CoreError::unsupported(
                    "your status goes to close friends or a custom list, which Estuary can't \
                     send to: post it from your phone",
                ));
            }
        };
        let listed: Vec<Jid> = client
            .status()
            .audience()
            .map(|a| a.user_jid.iter().filter_map(|j| j.parse().ok()).collect())
            .unwrap_or_default();
        let mut listed_ids = HashSet::new();
        for jid in &listed {
            if let Ok(id) = self.identity(&jid.to_non_ad(), None).await {
                listed_ids.insert(id);
            }
        }
        let mut recipients: Vec<Jid> = Vec::new();
        let mut unknown_lids: Vec<Jid> = Vec::new();
        let deny = matches!(setting, StatusPrivacySetting::DenyList);
        match setting {
            StatusPrivacySetting::AllowList => recipients = listed,
            _ => {
                for (id, lid, phone) in self.store.address_book().await? {
                    if deny && listed_ids.contains(&id) {
                        continue;
                    }
                    match (lid.and_then(|j| j.parse::<Jid>().ok()), phone.and_then(|j| j.parse::<Jid>().ok())) {
                        (Some(lid), _) => recipients.push(lid),
                        (None, Some(phone)) => {
                            unknown_lids.push(phone.clone());
                            recipients.push(phone);
                        }
                        (None, None) => {
                            if let Ok(jid) = id.parse::<Jid>() {
                                recipients.push(jid);
                            }
                        }
                    }
                }
            }
        }
        // WhatsApp sends to people by their LID: asking whether the others are on WhatsApp
        // teaches the library theirs (it skips anyone whose LID it doesn't know).
        for chunk in unknown_lids.chunks(100) {
            if let Err(e) = client.contacts().is_on_whatsapp(chunk).await {
                warn!("cannot look up WhatsApp contacts for a status update: {e}");
            }
        }
        if recipients.is_empty() {
            return Err(CoreError::unsupported(
                "no one to send your status to: your phone hasn't synced any contacts",
            ));
        }
        Ok((recipients, setting))
    }

    /// Posts a text update on a `background_argb` background in `font` (WhatsApp's numbering).
    pub async fn post_text_status(
        &self,
        text: String,
        background_argb: u32,
        font: i32,
    ) -> Result<(), CoreError> {
        use wa::message::extended_text_message::FontType;
        let font_type = FontType::from_i32(font)
            .or_else(|| FontType::from_i32(0))
            .ok_or_else(|| CoreError::invalid_argument("unknown font"))?;
        let (recipients, setting) = self.audience_recipients().await?;
        let result = self
            .client()?
            .status()
            .send_text(
                &text,
                background_argb,
                font_type,
                &recipients,
                StatusSendOptions::default().with_privacy(setting),
            )
            .await
            .map_err(|e| CoreError::network(format!("cannot post the status: {e}")))?;
        self.store
            .put_status(NewStatus {
                author: self.own_id().await?,
                id: result.message_id.to_string(),
                from_me: true,
                timestamp_ms: chrono::Utc::now().timestamp_millis(),
                body: StoredBody::Text {
                    text,
                    preview: None,
                    mentions: Default::default(),
                },
                background: Some(background_argb),
                font: Some(font),
                media: None,
                wire_sender: self.own_id().await?,
                recipients: Some(recipients.iter().map(ToString::to_string).collect()),
            })
            .await?;
        self.statuses_changed();
        Ok(())
    }

    /// Posts a photo or video update (with its caption), prepared as for a message.
    pub async fn post_media_status(&self, upload: MediaUpload) -> Result<(), CoreError> {
        use whatsapp_rust::{download::MediaType, protobuf::Message as _};
        let (media_type, kind) = match upload.kind {
            MediaKind::Image => (MediaType::Image, StoredMedia::Image),
            MediaKind::Video => (MediaType::Video, StoredMedia::Video),
            _ => return Err(CoreError::invalid_argument("a status is a photo or a video")),
        };
        let read = |e: std::io::Error| CoreError::storage(format!("cannot read the file: {e}"));
        let bytes = tokio::fs::read(&upload.path).await.map_err(read)?;
        let thumbnail = match &upload.thumbnail_path {
            Some(path) => Some(tokio::fs::read(path).await.map_err(read)?),
            None => None,
        };
        let caption = upload.caption.clone().filter(|c| !c.trim().is_empty());
        let seconds = upload
            .duration_ms
            .map(|ms| u32::try_from(ms.div_ceil(1000)).unwrap_or(u32::MAX));
        let (recipients, setting) = self.audience_recipients().await?;
        let client = self.client()?;
        let size = bytes.len() as u64;
        let uploaded = client
            .upload(bytes, media_type, whatsapp_rust::UploadOptions::default())
            .await
            .map_err(|e| CoreError::network(format!("cannot upload the file: {e}")))?;
        let message = match kind {
            StoredMedia::Image => whatsapp_rust::waproto::proto!(wa::Message {
                image_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::ImageMessage {
                        url: Some(uploaded.url.clone()),
                        direct_path: Some(uploaded.direct_path.clone()),
                        media_key: Some(uploaded.media_key.to_vec()),
                        file_enc_sha256: Some(uploaded.file_enc_sha256.to_vec()),
                        file_sha256: Some(uploaded.file_sha256.to_vec()),
                        file_length: Some(uploaded.file_length),
                        media_key_timestamp: Some(uploaded.media_key_timestamp),
                        mimetype: Some(upload.mimetype.clone()),
                        caption: caption.clone(),
                        width: upload.width,
                        height: upload.height,
                        jpeg_thumbnail: thumbnail,
                        ..Default::default()
                    }
                )),
                ..Default::default()
            }),
            _ => whatsapp_rust::waproto::proto!(wa::Message {
                video_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::VideoMessage {
                        url: Some(uploaded.url.clone()),
                        direct_path: Some(uploaded.direct_path.clone()),
                        media_key: Some(uploaded.media_key.to_vec()),
                        file_enc_sha256: Some(uploaded.file_enc_sha256.to_vec()),
                        file_sha256: Some(uploaded.file_sha256.to_vec()),
                        file_length: Some(uploaded.file_length),
                        media_key_timestamp: Some(uploaded.media_key_timestamp),
                        mimetype: Some(upload.mimetype.clone()),
                        caption: caption.clone(),
                        width: upload.width,
                        height: upload.height,
                        seconds: seconds,
                        jpeg_thumbnail: thumbnail,
                        streaming_sidecar: uploaded.streaming_sidecar.clone(),
                        ..Default::default()
                    }
                )),
                ..Default::default()
            }),
        };
        let media = message.encode_to_vec();
        let result = client
            .status()
            .send_raw(
                message,
                &recipients,
                StatusSendOptions::default().with_privacy(setting),
            )
            .await
            .map_err(|e| CoreError::network(format!("cannot post the status: {e}")))?;
        let own = self.own_id().await?;
        self.store
            .put_status(NewStatus {
                author: own.clone(),
                id: result.message_id.to_string(),
                from_me: true,
                timestamp_ms: chrono::Utc::now().timestamp_millis(),
                body: StoredBody::Media {
                    kind,
                    caption,
                    info: Some(StoredMediaInfo {
                        mimetype: Some(upload.mimetype.clone()),
                        size: Some(size),
                        width: upload.width,
                        height: upload.height,
                        seconds,
                        thumbnail: upload.thumbnail_path.is_some(),
                        ..Default::default()
                    }),
                    mentions: Default::default(),
                },
                background: None,
                font: None,
                media: Some(media),
                wire_sender: own,
                recipients: Some(recipients.iter().map(ToString::to_string).collect()),
            })
            .await?;
        self.statuses_changed();
        Ok(())
    }

    /// Deletes the user's update `id` for everyone it went to.
    pub async fn delete_status(&self, id: &str) -> Result<(), CoreError> {
        let own = self.own_id().await?;
        let recipients: Vec<Jid> = match self.store.status_recipients(id).await? {
            Some(list) => list.iter().filter_map(|j| j.parse().ok()).collect(),
            // Posted from the phone: to whoever sees the user's updates now.
            None => self.audience_recipients().await?.0,
        };
        self.client()?
            .status()
            .revoke(crate::message_id(id)?, &recipients, StatusSendOptions::default())
            .await
            .map_err(|e| CoreError::network(format!("cannot delete the status: {e}")))?;
        self.store.remove_status(&own, id).await?;
        self.statuses_changed();
        Ok(())
    }

    /// Reacts to update `id` by `author` (WhatsApp tells its author).
    pub async fn react_to_status(
        &self,
        author: &str,
        id: &str,
        emoji: &str,
    ) -> Result<(), CoreError> {
        let (_, wire) = self
            .store
            .status_body(author, id)
            .await?
            .ok_or_else(|| CoreError::not_found("that status update"))?;
        let sender: Jid = wire
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad status author: {e}")))?;
        let chat = Jid::status_broadcast();
        let target = whatsapp_rust::MessageRef::new(&chat, crate::message_id(id)?, Some(&sender), false)
            .map_err(|e| CoreError::invalid_argument(format!("bad status update: {e}")))?;
        self.client()?
            .send_reaction(&target, emoji)
            .await
            .map_err(|e| CoreError::network(format!("cannot react: {e}")))?;
        Ok(())
    }

    /// Answers update `id` by `author` with `text`: a message in the user's chat with them,
    /// quoting it (as WhatsApp does).
    pub async fn reply_to_status(
        &self,
        author: &str,
        id: &str,
        text: String,
    ) -> Result<(), CoreError> {
        let (body, wire) = self
            .store
            .status_body(author, id)
            .await?
            .ok_or_else(|| CoreError::not_found("that status update"))?;
        let mut context = whatsapp_rust::wacore::proto_helpers::build_quote_context(
            id,
            wire.clone(),
            &wa::Message::text(quote_text(&body)),
        );
        context.remote_jid = Some(STATUS_CHAT.to_owned());
        let message = wa::Message::text_with_context(text.clone(), context);
        self.store.ensure_chat(author, false).await?;
        self.send_built_reply(
            author,
            message,
            StoredBody::Text {
                text,
                preview: None,
                mentions: Default::default(),
            },
            Some(StoredReply {
                id: id.to_owned(),
                sender: Some(author.to_owned()),
                from_me: false,
                body: Some(body),
                chat: None,
            }),
        )
        .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn media_ids_round_trip() {
        let id = media_id("123@s.whatsapp.net", "ABC");
        assert_eq!(parse_media_id(&id), Some(("123@s.whatsapp.net", "ABC")));
        let source = convert::media_source(STATUS_CHAT, &id);
        let (thumbnail, chat, rest) = convert::parse_media_source(&source).unwrap();
        assert!(!thumbnail);
        assert_eq!(chat, STATUS_CHAT);
        assert_eq!(parse_media_id(rest), Some(("123@s.whatsapp.net", "ABC")));
    }
}
