//! Answers to a community's announcements. Only admins write in a community's announcement group,
//! but everyone can answer a post in it. WhatsApp sends such an answer as a "comment": a message
//! encrypted once more, with the post's own secret, naming the post it is for.
//!
//! Here an answer is stored like any message, with the post it answers
//! (`NewMessage::thread_root`), and shown as the post's thread. The user's own go through
//! `outgoing` like every message; what makes them comments happens right before they are sent
//! ([`WhatsAppNetwork::as_sent`]). whatsapp-rust can send comments itself, but under an id it
//! picks and only tells afterwards, while ours are stored under theirs before they go out (which
//! retrying, discarding and receipts need). So the envelope is built here, the way its
//! `features/comments.rs` does.
//!
//! A post's secret comes with the post, and whatsapp-rust keeps it for 30 days: older posts, and
//! those from before the device was linked, can be read but not answered.

use whatsapp_rust::{
    Jid, NodeBuilder,
    prelude::{Client, MessageExt, MessageField, SendOptions, wa},
    store::traits::MsgSecretEntry,
    wacore::{comment::encrypt_comment_with_secret, msg_secret},
    wacore_binary::Node,
};

use super::{WhatsAppNetwork, message_info, poll_answers};
use estuary_base::error::CoreError;

/// The post a comment in the open answers, and the message in it; `None` for any other message.
/// Live comments come encrypted, and whatsapp-rust opens them: this is how the phone's history
/// has them.
pub(crate) fn opened(message: &wa::Message) -> Option<(String, &wa::Message)> {
    let comment = message.get_base_message().comment_message.as_option()?;
    let post = post_id(comment.target_message_key.as_option()?)?;
    Some((post, comment.message.as_option()?))
}

/// The post a message from the phone's history answers, as noted beside it. (Posts have the same
/// note, with how many answers they have.)
pub(crate) fn history_root(info: &wa::WebMessageInfo) -> Option<String> {
    let note = info.comment_metadata.as_option()?;
    post_id(note.comment_parent_key.as_option()?)
}

/// The id of the post `key` names.
pub(crate) fn post_id(key: &wa::MessageKey) -> Option<String> {
    key.id.clone().filter(|id| !id.is_empty())
}

/// A post being answered.
struct Post {
    id: String,
    /// Who wrote it, as WhatsApp addressed them: the answer's encryption is bound to it.
    author: Jid,
    from_me: bool,
    secret: Vec<u8>,
}

impl WhatsAppNetwork {
    /// Our message `id` of `chat` as it goes out: `message` itself or, if it's stored as an
    /// answer to a post, a comment on the post with `message` in it.
    pub(crate) async fn as_sent(
        &self,
        client: &Client,
        to: &Jid,
        (chat, id): (&str, &str),
        message: wa::Message,
        mut options: SendOptions,
    ) -> Result<(wa::Message, SendOptions), CoreError> {
        let Some(root) = self.store.thread_root(chat, id).await? else {
            return Ok((message, options));
        };
        let post = self.post(client, to, chat, root).await?;
        // Comments are written under the user's LID, as WhatsApp Web does.
        let commenter = client
            .lid()
            .or_else(|| client.pn())
            .ok_or_else(|| CoreError::not_signed_in("WhatsApp isn't linked yet"))?
            .to_non_ad();
        let mut body = message;
        message_info::extend_text(&mut body);
        if let Some(seconds) = options.ephemeral_expiration.take() {
            // The timer belongs to the message, not to the envelope around it.
            body.set_ephemeral_expiration(seconds);
        }
        // The answer's own secret, for reactions to it.
        let secret = poll_answers::new_secret()?;
        let comment = envelope(to, &post, &body, &commenter, &secret)?;
        options
            .extra_stanza_nodes
            .push(self.thread_note(client, &post).await?);
        keep_secret(client, to, &commenter, id, secret).await?;
        Ok((comment, options))
    }

    /// The post `id` of `chat`, with what answering it takes.
    async fn post(
        &self,
        client: &Client,
        to: &Jid,
        chat: &str,
        id: String,
    ) -> Result<Post, CoreError> {
        let quoted = self
            .store
            .quoted(chat, &id)
            .await?
            .ok_or_else(|| CoreError::not_found("the announcement to answer"))?;
        // Every form of the author the secret may be kept under, the one to answer to first.
        let mut authors: Vec<Jid> = Vec::new();
        if quoted.from_me {
            authors.push(self.own_identity_in(client, to).await?);
            authors.extend([client.lid(), client.pn()].into_iter().flatten());
        } else {
            authors.extend(quoted.wire_sender.parse::<Jid>().ok());
            if let Some(author) = authors.first() {
                authors.extend(self.other_form(author).await);
            }
        }
        let Some(author) = authors
            .first()
            .map(Jid::to_non_ad)
            .filter(|author| author.is_pn() || author.is_lid())
        else {
            return Err(CoreError::not_found("who wrote the announcement"));
        };
        let backend = client.persistence_manager().backend();
        let group = to.to_non_ad().to_string();
        for form in &authors {
            let secret = backend
                .get_msg_secret(&group, &form.to_non_ad().to_string(), &id)
                .await
                .map_err(|e| {
                    CoreError::storage(format!("cannot read the announcement's key: {e}"))
                })?;
            if let Some(secret) = secret {
                return Ok(Post {
                    id,
                    author,
                    from_me: quoted.from_me,
                    secret,
                });
            }
        }
        Err(CoreError::unsupported(
            "this announcement can't be answered from here: it's over a month old, or from \
             before Estuary was linked",
        ))
    }

    /// The note beside an answer that tells receivers which post it is for (they need it to open
    /// the answer). It names the post's author by LID.
    async fn thread_note(&self, client: &Client, post: &Post) -> Result<Node, CoreError> {
        let lid = if post.author.is_lid() {
            Some(post.author.clone())
        } else if post.from_me {
            client.lid().map(|lid| lid.to_non_ad())
        } else {
            self.other_form(&post.author).await
        }
        .ok_or_else(|| CoreError::not_found("who wrote the announcement"))?;
        Ok(NodeBuilder::new("meta")
            .attr("thread_msg_id", post.id.as_str())
            .attr("thread_msg_sender_jid", lid)
            .build())
    }

    /// Whether posts in `chat` are answered in threads: it's a community's announcement group.
    /// `None` if that can't be told now (offline).
    pub(crate) async fn answers_in_threads(&self, chat: &str) -> Option<bool> {
        let jid: Jid = chat.parse().ok()?;
        if !whatsapp_rust::wacore_binary::JidExt::is_group(&jid) {
            return Some(false);
        }
        let client = self.client_opt()?;
        let info = client.groups().routing_info(&jid).await.ok()?;
        if let Some(known) = info.is_community_announce {
            return Some(known);
        }
        let meta = client.groups().fetch_metadata(&jid).await.ok()?;
        Some(meta.is_default_sub_group)
    }
}

/// The comment that brings `body` to `post` of `group`, from `commenter`. `secret`: its own.
fn envelope(
    group: &Jid,
    post: &Post,
    body: &wa::Message,
    commenter: &Jid,
    secret: &[u8],
) -> Result<wa::Message, CoreError> {
    let author = post.author.to_non_ad().to_string();
    let (payload, iv) = encrypt_comment_with_secret(
        body,
        &post.secret,
        &post.id,
        &author,
        &commenter.to_non_ad().to_string(),
    )
    .map_err(|e| CoreError::Task {
        reason: format!("cannot encrypt the answer: {e}"),
    })?;
    let key = whatsapp_rust::waproto::proto!(wa::MessageKey {
        remote_jid: Some(group.to_non_ad().to_string()),
        from_me: Some(post.from_me),
        id: Some(post.id.clone()),
        // Always named: receivers open the answer with it.
        participant: Some(author),
        ..Default::default()
    });
    Ok(whatsapp_rust::waproto::proto!(wa::Message {
        enc_comment_message: MessageField::some(whatsapp_rust::waproto::proto!(
            wa::message::EncCommentMessage {
                target_message_key: MessageField::some(key),
                enc_payload: Some(payload),
                enc_iv: Some(iv.to_vec()),
                ..Default::default()
            }
        )),
        message_context_info: MessageField::some(whatsapp_rust::waproto::proto!(
            wa::MessageContextInfo {
                message_secret: Some(secret.to_vec()),
                ..Default::default()
            }
        )),
        ..Default::default()
    }))
}

/// Keeps the secret of our answer `id` where whatsapp-rust looks for it (it only keeps those of
/// messages it makes itself): reactions to the answer are encrypted with it.
async fn keep_secret(
    client: &Client,
    group: &Jid,
    commenter: &Jid,
    id: &str,
    secret: [u8; 32],
) -> Result<(), CoreError> {
    let now = chrono::Utc::now().timestamp();
    let expires_at = msg_secret::expires_at(
        msg_secret::MsgSecretPolicy::Managed,
        &msg_secret::MsgSecretRetention::default(),
        msg_secret::RetentionClass::Text,
        u64::try_from(now).ok(),
        now,
    );
    client
        .persistence_manager()
        .backend()
        .put_msg_secrets(vec![MsgSecretEntry::new(
            group, commenter, id, secret, expires_at, now,
        )])
        .await
        .map(drop)
        .map_err(|e| CoreError::storage(format!("cannot keep the answer's key: {e}")))
}

#[cfg(test)]
mod tests {
    use whatsapp_rust::prelude::MessageBuilderExt as _;

    use super::*;

    const AUTHOR: &str = "111111111111111@lid";
    const COMMENTER: &str = "222222222222222@lid";

    #[test]
    fn an_answer_opens_with_the_posts_secret() {
        let group: Jid = "120363000000000000@g.us".parse().unwrap();
        let commenter: Jid = COMMENTER.parse().unwrap();
        let post = Post {
            id: "POST".into(),
            author: AUTHOR.parse().unwrap(),
            from_me: false,
            secret: vec![7; 32],
        };
        let mut body = wa::Message::text("nice".to_owned());
        message_info::extend_text(&mut body);
        let sent = envelope(&group, &post, &body, &commenter, &[9; 32]).unwrap();

        let comment = sent.enc_comment_message.as_option().unwrap();
        let key = comment.target_message_key.as_option().unwrap();
        assert_eq!(post_id(key).as_deref(), Some("POST"));
        assert_eq!(key.participant.as_deref(), Some(AUTHOR));
        let context = sent.message_context_info.as_option().unwrap();
        assert_eq!(context.message_secret.as_deref(), Some(&[9; 32][..]));
        let opened = whatsapp_rust::wacore::comment::decrypt_comment_with_secret(
            comment.enc_payload.as_deref().unwrap(),
            comment.enc_iv.as_deref().unwrap(),
            &post.secret,
            "POST",
            AUTHOR,
            COMMENTER,
        )
        .unwrap();
        let text = opened.extended_text_message.as_option().unwrap();
        assert_eq!(text.text.as_deref(), Some("nice"));
    }

    #[test]
    fn comments_in_history_name_their_post() {
        let comment = whatsapp_rust::waproto::proto!(wa::Message {
            comment_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::CommentMessage {
                    message: MessageField::some(wa::Message::text("nice".to_owned())),
                    target_message_key: MessageField::some(whatsapp_rust::waproto::proto!(
                        wa::MessageKey {
                            id: Some("POST".into()),
                            ..Default::default()
                        }
                    )),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        let (post, inner) = opened(&comment).unwrap();
        assert_eq!(post, "POST");
        assert_eq!(inner.conversation.as_deref(), Some("nice"));
        assert!(opened(inner).is_none());
    }
}
