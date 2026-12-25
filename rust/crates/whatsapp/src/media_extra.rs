//! Media extras: the stickers used recently (sent or received), sending one of them again, and
//! marking round video notes and GIFs among the videos stored before Estuary told them apart.
//!
//! WhatsApp has no sticker store here. The recent stickers are the sticker messages in the
//! message store, newest first, one per file. Sending one again reuses its media reference (the
//! file stays on WhatsApp's servers for a while after it was uploaded, which is how WhatsApp
//! forwards media); an older one is downloaded and uploaded again first. Favourite stickers sync
//! through app state (`StickerAction`), which whatsapp-rust 0.7 doesn't pass on.

use std::collections::HashSet;

use rusqlite::params;
use tracing::{info, warn};
use whatsapp_rust::{
    download::MediaType,
    prelude::{MessageBuilderExt as _, MessageExt as _, MessageField, SendOptions, wa},
    protobuf::Message as _,
    wacore_binary::JidExt as _,
};

use super::{
    WhatsAppNetwork,
    convert::{self, quote_text},
    messages::{NewMessage, Status, StoredBody, StoredMedia, StoredMediaInfo, StoredReply},
};
use estuary_base::error::CoreError;

/// How many different stickers the recent list holds.
const RECENT_STICKERS: usize = 48;
/// How many sticker messages are looked at to find them (many repeat the same sticker).
const RECENT_SCAN: u32 = 400;
/// A sticker uploaded longer ago than this is uploaded again before it's sent (its file may be
/// gone from WhatsApp's servers).
const REUSE_FOR_SECS: i64 = 14 * 24 * 60 * 60;
/// Set once round video notes and GIFs stored before 0.1.1 were marked.
const META_MEDIA_FLAGS: &str = "media_flags_repaired";

/// A sticker from [`WhatsAppNetwork::recent_stickers`].
#[derive(Debug, Clone, PartialEq)]
pub struct RecentStickerRow {
    /// The media source of the newest message with it (see [`convert::media_source`]).
    pub source: String,
    pub timestamp_ms: i64,
    pub mimetype: Option<String>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub animated: bool,
}

impl WhatsAppNetwork {
    /// The stickers sent or received most recently, newest first, each once.
    pub async fn recent_stickers(&self) -> Result<Vec<RecentStickerRow>, CoreError> {
        let rows: Vec<(String, String, i64, Vec<u8>)> = self
            .store
            .database()
            .call(|conn| {
                let mut stmt = conn.prepare(
                    "SELECT chat, id, timestamp_ms, media FROM messages
                     WHERE media IS NOT NULL
                       AND json_extract(body, '$.type') = 'media'
                       AND json_extract(body, '$.kind') = 'sticker'
                     ORDER BY timestamp_ms DESC LIMIT ?1",
                )?;
                stmt.query_map([RECENT_SCAN], |r| {
                    Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
                })?
                .collect()
            })
            .await?;
        Ok(recent_from_rows(rows))
    }

    /// Sends the sticker of media source `source` (from [`Self::recent_stickers`]) to `chat`.
    pub async fn send_sticker_again(
        &self,
        chat: &str,
        source: &str,
        reply_to: Option<&str>,
    ) -> Result<(), CoreError> {
        let (_, from_chat, from_id) = convert::parse_media_source(source)
            .filter(|(thumbnail, ..)| !thumbnail)
            .ok_or_else(|| CoreError::invalid_argument("bad sticker"))?;
        let blob = self
            .store
            .media_blob(from_chat, from_id)
            .await?
            .ok_or_else(|| CoreError::not_found("that sticker"))?;
        let message = wa::Message::decode_from_slice(&blob)
            .map_err(|e| CoreError::storage(format!("cannot read the stored message: {e}")))?;
        let original = message
            .get_base_message()
            .sticker_message
            .as_option()
            .cloned()
            .ok_or_else(|| CoreError::not_found("that sticker"))?;

        let client = self.client()?;
        let to = self.send_to(chat).await?;
        // Answering an answer to an announcement: under the same one.
        let thread_root = self.thread_for(chat, None, reply_to).await?;
        let own = self.own_id().await?;
        let now = chrono::Utc::now();
        let mut sticker = reusable_sticker(&original);
        let reusable = original.direct_path.is_some()
            && original.media_key.is_some()
            && original
                .media_key_timestamp
                .is_some_and(|at| now.timestamp() - at < REUSE_FOR_SECS);
        if !reusable {
            let bytes = client
                .download(
                    &original,
                    whatsapp_rust::download::DownloadLimits::default(),
                )
                .await
                .map_err(|e| {
                    CoreError::network(format!("cannot get the sticker (it may have expired): {e}"))
                })?;
            let uploaded = client
                .upload(
                    bytes,
                    MediaType::Sticker,
                    whatsapp_rust::UploadOptions::default(),
                )
                .await
                .map_err(|e| CoreError::network(format!("sticker not sent: {e}")))?;
            sticker.url = Some(uploaded.url);
            sticker.direct_path = Some(uploaded.direct_path);
            sticker.media_key = Some(uploaded.media_key.to_vec());
            sticker.file_enc_sha256 = Some(uploaded.file_enc_sha256.to_vec());
            sticker.file_sha256 = Some(uploaded.file_sha256.to_vec());
            sticker.file_length = Some(uploaded.file_length);
            sticker.media_key_timestamp = Some(uploaded.media_key_timestamp);
            // These describe the old upload.
            sticker.first_frame_length = None;
            sticker.first_frame_sidecar = None;
        }

        let stored_reply = match reply_to {
            Some(target) => {
                let quoted = self
                    .store
                    .quoted(chat, target)
                    .await?
                    .ok_or_else(|| CoreError::not_found("the message to reply to"))?;
                sticker.context_info =
                    MessageField::some(whatsapp_rust::wacore::proto_helpers::build_quote_context(
                        target,
                        quoted.wire_sender.clone(),
                        &wa::Message::text(quote_text(&quoted.body)),
                    ));
                Some(StoredReply {
                    id: target.to_owned(),
                    sender: Some(quoted.sender),
                    from_me: quoted.from_me,
                    body: Some(quoted.body),
                    chat: None,
                })
            }
            None => None,
        };
        let info = StoredMediaInfo {
            mimetype: sticker.mimetype.clone(),
            size: sticker.file_length,
            width: sticker.width,
            height: sticker.height,
            ..Default::default()
        };
        let message = whatsapp_rust::waproto::proto!(wa::Message {
            sticker_message: MessageField::some(sticker),
            ..Default::default()
        });

        let id = client.generate_message_id().into_string();
        self.store
            .insert(
                NewMessage {
                    chat: chat.to_owned(),
                    id: id.clone(),
                    sender: own.clone(),
                    sender_name: None,
                    from_me: true,
                    timestamp_ms: now.timestamp_millis(),
                    body: StoredBody::Media {
                        kind: StoredMedia::Sticker,
                        caption: None,
                        info: Some(info),
                        mentions: Default::default(),
                    },
                    media: Some(message.encode_to_vec()),
                    status: Status::Sending,
                    wire_chat: chat.to_owned(),
                    wire_sender: own,
                    is_group: to.is_group(),
                    reply_to: stored_reply,
                    forwarded: 0,
                    thread_root,
                },
                false,
            )
            .await?;
        let outgoing = self.start_send(chat, &id);
        let options = SendOptions::default().with_message_id(crate::message_id(&id)?);
        self.send_out(outgoing, &to, message, options, "sticker")
            .await
    }

    /// Once: marks round video notes and GIFs among the videos stored before Estuary 0.1.1, so
    /// they show as such.
    pub(super) async fn repair_media_flags_once(&self) {
        if matches!(self.store.meta(META_MEDIA_FLAGS).await, Ok(Some(_))) {
            return;
        }
        match self.mark_video_notes_and_gifs().await {
            Ok(0) => {}
            Ok(marked) => info!(marked, "marked WhatsApp video notes and GIFs"),
            Err(e) => {
                warn!("cannot mark WhatsApp video notes and GIFs: {e}");
                return;
            }
        }
        let _ = self.store.set_meta(META_MEDIA_FLAGS, "1".to_owned()).await;
    }

    async fn mark_video_notes_and_gifs(&self) -> Result<usize, CoreError> {
        self.store
            .database()
            .call(|conn| {
                let tx = conn.transaction()?;
                let videos: Vec<(i64, String, Vec<u8>)> = {
                    let mut stmt = tx.prepare(
                        "SELECT rowid, body, media FROM messages
                         WHERE media IS NOT NULL
                           AND json_extract(body, '$.type') = 'media'
                           AND json_extract(body, '$.kind') = 'video'",
                    )?;
                    stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
                        .collect::<rusqlite::Result<_>>()?
                };
                let mut marked = 0;
                for (rowid, body, blob) in videos {
                    let Some(info) = marked_info(&body, &blob) else {
                        continue;
                    };
                    tx.execute(
                        "UPDATE messages SET body = json_set(body, '$.info', json(?2))
                         WHERE rowid = ?1",
                        params![rowid, info],
                    )?;
                    marked += 1;
                }
                tx.commit()?;
                Ok(marked)
            })
            .await
    }
}

/// The recent stickers among sticker messages `(chat, id, time, media reference)`, newest first.
fn recent_from_rows(rows: Vec<(String, String, i64, Vec<u8>)>) -> Vec<RecentStickerRow> {
    let mut seen = HashSet::new();
    let mut stickers = Vec::new();
    for (chat, id, timestamp_ms, blob) in rows {
        let Ok(message) = wa::Message::decode_from_slice(&blob) else {
            continue;
        };
        let Some(sticker) = message.get_base_message().sticker_message.as_option() else {
            continue;
        };
        // Lottie stickers stay out: the recent grid shows pictures (packs play them).
        if sticker.is_lottie == Some(true) {
            continue;
        }
        let key = sticker
            .file_sha256
            .clone()
            .filter(|hash| !hash.is_empty())
            .unwrap_or_else(|| format!("{chat}/{id}").into_bytes());
        if !seen.insert(key) {
            continue;
        }
        stickers.push(RecentStickerRow {
            source: convert::media_source(&chat, &id),
            timestamp_ms,
            mimetype: sticker.mimetype.clone(),
            width: sticker.width,
            height: sticker.height,
            animated: sticker.is_animated.unwrap_or(false),
        });
        if stickers.len() == RECENT_STICKERS {
            break;
        }
    }
    stickers
}

/// What of a received or sent sticker can go out again unchanged: the file and how it looks,
/// not the original's reply or forwarding details.
fn reusable_sticker(original: &wa::message::StickerMessage) -> wa::message::StickerMessage {
    whatsapp_rust::waproto::proto!(wa::message::StickerMessage {
        url: original.url.clone(),
        file_sha256: original.file_sha256.clone(),
        file_enc_sha256: original.file_enc_sha256.clone(),
        media_key: original.media_key.clone(),
        mimetype: original.mimetype.clone(),
        height: original.height,
        width: original.width,
        direct_path: original.direct_path.clone(),
        file_length: original.file_length,
        media_key_timestamp: original.media_key_timestamp,
        first_frame_length: original.first_frame_length,
        first_frame_sidecar: original.first_frame_sidecar.clone(),
        is_animated: original.is_animated,
        png_thumbnail: original.png_thumbnail.clone(),
        is_avatar: original.is_avatar,
        is_ai_sticker: original.is_ai_sticker,
        accessibility_label: original.accessibility_label.clone(),
        emojis: original.emojis.clone(),
        ..Default::default()
    })
}

/// The stored file details of video message `body` (JSON) with the round / GIF marks its media
/// reference `blob` calls for; `None` if it is neither.
fn marked_info(body: &str, blob: &[u8]) -> Option<String> {
    let Ok(StoredBody::Media { info, .. }) = serde_json::from_str::<StoredBody>(body) else {
        return None;
    };
    let message = wa::Message::decode_from_slice(blob).ok()?;
    let found = convert::media_info(&message)?;
    if !found.round && !found.gif {
        return None;
    }
    let mut info = info.unwrap_or_default();
    info.round = found.round;
    info.gif = found.gif;
    serde_json::to_string(&info).ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sticker(hash: &[u8], animated: bool) -> Vec<u8> {
        whatsapp_rust::waproto::proto!(wa::Message {
            sticker_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::StickerMessage {
                    file_sha256: Some(hash.to_vec()),
                    mimetype: Some("image/webp".into()),
                    is_animated: Some(animated),
                    ..Default::default()
                }
            )),
            ..Default::default()
        })
        .encode_to_vec()
    }

    #[test]
    fn recent_stickers_once_each() {
        let rows = vec![
            ("c1".into(), "m3".into(), 30, sticker(b"a", false)),
            ("c2".into(), "m2".into(), 20, sticker(b"b", true)),
            ("c1".into(), "m1".into(), 10, sticker(b"a", false)),
            ("c1".into(), "m0".into(), 5, b"not a message".to_vec()),
        ];
        let recent = recent_from_rows(rows);
        assert_eq!(recent.len(), 2);
        assert_eq!(recent[0].source, convert::media_source("c1", "m3"));
        assert_eq!(recent[0].timestamp_ms, 30);
        assert!(recent[1].animated);
        assert_eq!(recent[1].source, convert::media_source("c2", "m2"));
    }

    #[test]
    fn marks_old_videos() {
        let note = whatsapp_rust::waproto::proto!(wa::Message {
            ptv_message: MessageField::some(wa::message::VideoMessage::default()),
            ..Default::default()
        })
        .encode_to_vec();
        let plain = whatsapp_rust::waproto::proto!(wa::Message {
            video_message: MessageField::some(wa::message::VideoMessage::default()),
            ..Default::default()
        })
        .encode_to_vec();
        let body = r#"{"type":"media","kind":"video","caption":null,"info":{"seconds":3,"voice":false,"thumbnail":true}}"#;
        let info: StoredMediaInfo =
            serde_json::from_str(&marked_info(body, &note).unwrap()).unwrap();
        assert!(info.round && !info.gif && info.thumbnail);
        assert_eq!(info.seconds, Some(3));
        assert_eq!(marked_info(body, &plain), None);
    }
}
