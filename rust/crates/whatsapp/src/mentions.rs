//! Mentions: whether an incoming message mentions the user (for notifications; replies to the
//! user's messages count too, see `ingest`), and showing mentions by name.
//!
//! WhatsApp writes a mention of a person as `@<number>` in the text, the user part of their
//! phone-number JID or LID, and lists the JIDs in the message's context (`mentioned_jid`). A
//! group mention (community announcements mention the community's groups) lists the group's
//! JID and subject (`group_mentions`); the text has `@<group JID>` (as WhatsApp Web sends it),
//! and `@<number part>` or `@<subject>` are recognised too. "@all" mentions everyone in the
//! group: the text has `@all` and the context `nonJidMentions` (1), listing nobody. All of it is
//! stored with the message ([`StoredMentions`]). Messages stored before that have none: in them, `@<number>`
//! of someone we know (or of one of our groups) counts as a mention.
//!
//! Mentions are named when a message is shown (timeline, chat list, notifications), from what
//! the store knows then, so a renamed contact shows under their new name. The text gets
//! `@Name` (the address-book name from the phone's contacts, else from WhatsApp, else the push
//! name, else the phone number); the HTML gets a link the app shows as a pill:
//!
//! `<a href="https://wa.me/<number>" data-wa-mention="<jid>">@Name</a>`
//!
//! where `data-wa-mention` is the person's phone-number JID if known, else their LID, or the
//! group's JID; `href` is there for phone numbers only (a link that works anywhere); and
//! `data-wa-chat` marks a group that is one of the user's chats (one that can be opened).

use std::collections::HashMap;

use whatsapp_rust::{
    Jid,
    prelude::{MessageExt, wa},
};

use super::{
    WhatsAppNetwork, convert, markup,
    messages::{MessageStore, StoredBody, StoredGroupMention, StoredMentions},
    rich,
};
use estuary_base::{api::types::MessageBody, search};

/// Stands for a mention while a text is formatted (a private-use character).
const MARK: char = '\u{E000}';

/// Digits a `@<number>` needs to count as a mention (shorter ones are times, prices, …).
const MIN_DIGITS: usize = 5;

/// The user parts (phone number or LID) of the people `message` mentions.
pub(crate) fn mentioned_users(message: &wa::Message) -> Vec<String> {
    rich::context_info(message.get_base_message())
        .map(|context| {
            context
                .mentioned_jid
                .iter()
                .filter_map(|jid| jid.parse::<Jid>().ok())
                .map(|jid| jid.user.to_string())
                .collect()
        })
        .unwrap_or_default()
}

/// Who a message with `context` mentions, to store with it.
pub(crate) fn stored(context: Option<&wa::ContextInfo>) -> StoredMentions {
    let Some(context) = context else {
        return StoredMentions::default();
    };
    let mut people: Vec<String> = Vec::new();
    for jid in &context.mentioned_jid {
        let Ok(jid) = jid.parse::<Jid>() else {
            continue;
        };
        let jid = jid.to_non_ad();
        if (jid.is_pn() || jid.is_lid()) && !people.contains(&jid.to_string()) {
            people.push(jid.to_string());
        }
    }
    let groups = context
        .group_mentions
        .iter()
        .filter_map(|group| {
            let jid = group.group_jid.as_deref()?.parse::<Jid>().ok()?;
            Some(StoredGroupMention {
                jid: jid.to_non_ad().to_string(),
                subject: group
                    .group_subject
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(ToOwned::to_owned),
            })
        })
        .collect();
    StoredMentions {
        people,
        groups,
        everyone: mentions_everyone(Some(context)),
    }
}

/// The text is written "@all" and the context says it mentions everyone in the group
/// (`nonJidMentions`, which WhatsApp sets instead of listing them).
pub(crate) const EVERYONE: &str = "@all";

/// `text` as sent, with the people the app's `mentions` stand for written as `@<number>`, and who
/// it mentions: those people, and everyone if "@all" was picked and is in the text (groups only).
pub(crate) fn outgoing(
    text: String,
    mentions: &[estuary_base::api::types::Mention],
    group: bool,
) -> (String, StoredMentions) {
    let mut text = text;
    let mut people = Vec::new();
    let mut everyone = false;
    for mention in mentions {
        if mention.user_id == EVERYONE {
            everyone = group && text.contains(EVERYONE);
        } else if let Ok(jid) = mention.user_id.parse::<Jid>() {
            text = text.replacen(&mention.text, &format!("@{}", jid.user), 1);
            if !people.contains(&jid.to_string()) {
                people.push(jid.to_string());
            }
        }
    }
    let mentions = StoredMentions {
        people,
        groups: Vec::new(),
        everyone,
    };
    (text, mentions)
}

/// Puts who `mentions` lists in `context`.
pub(crate) fn apply(context: &mut wa::ContextInfo, mentions: &StoredMentions) {
    context.mentioned_jid = mentions.people.clone();
    context.non_jid_mentions = mentions.everyone.then_some(1);
}

/// A message with `context` mentions everyone in its group.
fn mentions_everyone(context: Option<&wa::ContextInfo>) -> bool {
    context
        .and_then(|context| context.non_jid_mentions)
        .is_some_and(|n| n > 0)
}

/// The text of `body` that can mention someone (a text, a caption), and who it mentions.
pub(crate) fn text_of(body: &StoredBody) -> Option<(&str, &StoredMentions)> {
    match body {
        StoredBody::Text { text, mentions, .. } => Some((text, mentions)),
        StoredBody::Media {
            caption: Some(caption),
            mentions,
            ..
        } => Some((caption, mentions)),
        _ => None,
    }
}

/// A `@<number>` in a text, at `start..end` (the `@` included).
#[derive(Debug, Clone, Copy, PartialEq)]
struct Token<'a> {
    start: usize,
    /// The number: a person's phone number or LID, or a group's id (old ones are
    /// `<creator's number>-<time>`).
    user: &'a str,
    /// Its first run of digits (`user` up to a `-`), a person's number if it is one.
    digits: &'a str,
    /// It was written `@<number>@g.us`: a group.
    group_form: bool,
    end: usize,
}

/// The `@<number>`s in `text` (not inside words, as in an email address).
fn tokens(text: &str) -> Vec<Token<'_>> {
    let bytes = text.as_bytes();
    let digits_from = |from: usize| {
        from + bytes[from..]
            .iter()
            .take_while(|b| b.is_ascii_digit())
            .count()
    };
    let mut found = Vec::new();
    let mut from = 0;
    while let Some(offset) = text[from..].find('@') {
        let at = from + offset;
        from = at + 1;
        if text[..at]
            .chars()
            .next_back()
            .is_some_and(char::is_alphanumeric)
        {
            continue;
        }
        let digits_end = digits_from(at + 1);
        if digits_end - (at + 1) < MIN_DIGITS {
            continue;
        }
        let mut end = digits_end;
        if bytes.get(end) == Some(&b'-') {
            let more = digits_from(end + 1);
            if more > end + 1 {
                end = more;
            }
        }
        let group_form = text[end..].starts_with("@g.us");
        let user = &text[at + 1..end];
        if group_form {
            end += "@g.us".len();
        }
        found.push(Token {
            start: at,
            user,
            digits: &text[at + 1..digits_end],
            group_form,
            end,
        });
        from = end;
    }
    found
}

/// What the store knows about a person.
#[derive(Debug, Clone, Default, PartialEq)]
struct KnownPerson {
    name: Option<String>,
    /// Their phone number (digits).
    phone: Option<String>,
}

/// What is known about the people and groups some messages mention ([`names_for`]).
#[derive(Debug, Default)]
pub(crate) struct MentionNames {
    /// By JID asked about (phone-number and LID forms).
    people: HashMap<String, KnownPerson>,
    /// In a group: the members' tags (identity id → tag), shown by their names.
    pub(crate) member_labels: HashMap<String, String>,
    /// Our group chats, by JID: their subject, if known.
    groups: HashMap<String, Option<String>>,
}

impl MentionNames {
    fn is_empty(&self) -> bool {
        self.people.is_empty() && self.groups.is_empty()
    }

    /// How to show person `jid` (a phone-number JID or LID) by name: the name known for them,
    /// else their phone number, else the id.
    pub(crate) fn label_of(&self, jid: &str) -> String {
        let user = jid.split('@').next().unwrap_or(jid);
        let stored = StoredMentions {
            people: vec![jid.to_owned()],
            ..Default::default()
        };
        self.person(user, &stored)
            .map_or_else(|| user.to_owned(), |shown| shown.name())
    }

    /// The person `@<digits>` mentions, if it is one (by what the message says or the store
    /// knows) we can name.
    fn person(&self, digits: &str, stored: &StoredMentions) -> Option<Shown> {
        let mentioned = stored
            .people
            .iter()
            .find(|jid| jid.split('@').next() == Some(digits));
        let forms = [
            mentioned.cloned(),
            Some(format!("{digits}@s.whatsapp.net")),
            Some(format!("{digits}@lid")),
        ];
        let known = forms
            .into_iter()
            .flatten()
            .find_map(|form| self.people.get(&form).map(|known| (form, known)));
        let (wire, known) = match (known, mentioned) {
            (Some((form, known)), _) => (form, Some(known)),
            (None, Some(mentioned)) => (mentioned.clone(), None),
            (None, None) => return None,
        };
        let phone = known.and_then(|k| k.phone.clone()).or_else(|| {
            wire.parse::<Jid>()
                .ok()
                .filter(Jid::is_pn)
                .map(|jid| jid.user.to_string())
        });
        let label = known
            .and_then(|k| k.name.clone())
            .or_else(|| phone.as_ref().map(|p| format!("+{p}")))?;
        Some(Shown {
            label,
            jid: phone
                .as_ref()
                .map_or(wire, |p| format!("{p}@s.whatsapp.net")),
            phone,
            chat: false,
        })
    }

    /// Group `jid`, if the message mentions it or it is one of our chats, and it has a name.
    fn group(&self, jid: &str, stored: &StoredMentions) -> Option<Shown> {
        let mentioned = stored.groups.iter().find(|g| g.jid == jid);
        let ours = self.groups.get(jid);
        if mentioned.is_none() && ours.is_none() {
            return None;
        }
        let label = ours
            .cloned()
            .flatten()
            .or_else(|| mentioned.and_then(|g| g.subject.clone()))?;
        Some(Shown {
            label,
            jid: jid.to_owned(),
            phone: None,
            chat: ours.is_some(),
        })
    }
}

/// A mention as shown.
#[derive(Debug, Clone, PartialEq)]
struct Shown {
    label: String,
    /// The person's phone-number JID (else their LID), or the group's JID.
    jid: String,
    /// The person's phone number (digits).
    phone: Option<String>,
    /// A group that is one of our chats.
    chat: bool,
}

impl Shown {
    /// The name, on one line.
    fn name(&self) -> String {
        self.label.split_whitespace().collect::<Vec<_>>().join(" ")
    }

    /// The link that stands for it in HTML (see the module docs).
    fn link(&self) -> String {
        let mut link = String::from("<a ");
        if let Some(phone) = &self.phone {
            link.push_str("href=\"https://wa.me/");
            link.push_str(&markup::escape(phone));
            link.push_str("\" ");
        }
        link.push_str("data-wa-mention=\"");
        link.push_str(&markup::escape(&self.jid));
        link.push('"');
        if self.chat {
            link.push_str(" data-wa-chat=\"1\"");
        }
        link.push_str(">@");
        link.push_str(&markup::escape(&self.name()));
        link.push_str("</a>");
        link
    }
}

/// `text` with its mentions by name: the plain text with `@Name` for each, and HTML (the
/// text's WhatsApp formatting, a link per mention). `None` if it mentions nobody we can name.
pub(crate) fn show(
    text: &str,
    stored: &StoredMentions,
    names: &MentionNames,
) -> Option<(String, String)> {
    if !text.contains('@') || (stored.is_empty() && names.is_empty()) {
        return None;
    }
    // `(start, end, how)`, in the order found.
    let mut found: Vec<(usize, usize, Shown)> = Vec::new();
    for token in tokens(text) {
        if let Some(shown) = names.group(&format!("{}@g.us", token.user), stored) {
            found.push((token.start, token.end, shown));
        } else if !token.group_form
            && let Some(shown) = names.person(token.digits, stored)
        {
            found.push((token.start, token.start + 1 + token.digits.len(), shown));
        }
    }
    // Groups written by their subject.
    for group in &stored.groups {
        let Some(subject) = &group.subject else {
            continue;
        };
        if found.iter().any(|(.., shown)| shown.jid == group.jid) {
            continue;
        }
        let needle = format!("@{subject}");
        let free = |start: usize, end: usize| !found.iter().any(|(s, e, _)| start < *e && *s < end);
        let place = text
            .match_indices(&needle)
            .map(|(start, _)| (start, start + needle.len()))
            .find(|&(start, end)| free(start, end));
        if let Some((start, end)) = place
            && let Some(shown) = names.group(&group.jid, stored)
        {
            found.push((start, end, shown));
        }
    }
    if found.is_empty() {
        return None;
    }
    found.sort_by_key(|(start, ..)| *start);
    let mut plain = String::with_capacity(text.len() + 16 * found.len());
    let mut marked = String::with_capacity(text.len());
    let mut at = 0;
    for (start, end, shown) in &found {
        plain.push_str(&text[at..*start]);
        plain.push('@');
        plain.push_str(&shown.name());
        marked.push_str(&text[at..*start]);
        marked.push(MARK);
        at = *end;
    }
    plain.push_str(&text[at..]);
    marked.push_str(&text[at..]);
    let html = if text.contains(MARK) {
        // Can't tell our marks from the text's: names without links.
        markup::render(&plain)
    } else {
        let formatted = markup::render(&marked);
        let mut links = found.iter().map(|(.., shown)| shown.link());
        let mut html = String::with_capacity(formatted.len() + 64 * found.len());
        for c in formatted.chars() {
            if c == MARK {
                html.push_str(&links.next().unwrap_or_default());
            } else {
                html.push(c);
            }
        }
        html
    };
    Some((plain, html))
}

/// The JIDs `text` may mention, to look up: those `stored` lists, and for each `@<number>`
/// the person or group it could be.
fn candidates(
    text: &str,
    stored: &StoredMentions,
    people: &mut Vec<String>,
    groups: &mut Vec<String>,
) {
    people.extend(stored.people.iter().cloned());
    groups.extend(stored.groups.iter().map(|g| g.jid.clone()));
    if !text.contains('@') {
        return;
    }
    for token in tokens(text) {
        groups.push(format!("{}@g.us", token.user));
        if !token.group_form {
            people.push(format!("{}@s.whatsapp.net", token.digits));
            people.push(format!("{}@lid", token.digits));
        }
    }
}

/// The people and groups some messages may mention ([`wanted`]), to look up ([`names_for`]).
#[derive(Debug, Default)]
pub(crate) struct Wanted {
    people: Vec<String>,
    groups: Vec<String>,
}

impl Wanted {
    /// The people's JIDs (phone-number and LID forms).
    pub(crate) fn people(&self) -> &[String] {
        &self.people
    }
}

/// Who `bodies` may mention.
pub(crate) fn wanted<'a>(bodies: impl IntoIterator<Item = &'a StoredBody>) -> Wanted {
    let mut wanted = Wanted::default();
    for body in bodies {
        if let StoredBody::Group { event } = body {
            // The people a group event is about, to name them.
            wanted.people.extend(event.people().iter().cloned());
        } else if let StoredBody::Poll { added_by, .. } = body {
            // Who added answers to a poll.
            wanted.people.extend(added_by.values().cloned());
        } else if let StoredBody::Event { responses, .. } = body {
            // Who answered an event.
            wanted.people.extend(responses.keys().cloned());
        } else if let Some((text, stored)) = text_of(body) {
            candidates(text, stored, &mut wanted.people, &mut wanted.groups);
        }
    }
    for list in [&mut wanted.people, &mut wanted.groups] {
        list.sort_unstable();
        list.dedup();
    }
    wanted
}

/// Who search snippets (`snippet()` output, with match marks) may mention.
pub(crate) fn wanted_in_snippets<'a>(
    found: impl IntoIterator<Item = (&'a str, &'a StoredMentions)>,
) -> Wanted {
    let mut wanted = Wanted::default();
    for (snippet, stored) in found {
        let plain: String = snippet
            .chars()
            .filter(|&c| c != search::MATCH_START && c != search::MATCH_END)
            .collect();
        candidates(&plain, stored, &mut wanted.people, &mut wanted.groups);
    }
    for list in [&mut wanted.people, &mut wanted.groups] {
        list.sort_unstable();
        list.dedup();
    }
    wanted
}

/// A search snippet (`snippet()` output) with the people it mentions as `@Name`. A number that
/// matched (the search named the person) stays marked: the name is.
pub(crate) fn name_snippet(snippet: &str, stored: &StoredMentions, names: &MentionNames) -> String {
    if !snippet.contains('@') {
        return snippet.to_owned();
    }
    let mut out = String::with_capacity(snippet.len());
    let mut rest = snippet;
    while let Some(at) = rest.find('@') {
        out.push_str(&rest[..at]);
        let after = &rest[at + 1..];
        let (marked, number) = match after.strip_prefix(search::MATCH_START) {
            Some(number) => (true, number),
            None => (false, after),
        };
        let digits = number.bytes().take_while(u8::is_ascii_digit).count();
        let in_word = out.chars().next_back().is_some_and(char::is_alphanumeric);
        let shown = (digits >= MIN_DIGITS && !in_word && !number[digits..].starts_with("@g.us"))
            .then(|| names.person(&number[..digits], stored))
            .flatten();
        out.push('@');
        match shown {
            Some(shown) => {
                if marked {
                    out.push(search::MATCH_START);
                }
                out.push_str(&shown.name());
                rest = &number[digits..];
            }
            None => rest = after,
        }
    }
    out.push_str(rest);
    out
}

/// Looks up the people and groups in `wanted`, in one query (none if there are none).
pub(crate) async fn names_for(store: &MessageStore, wanted: Wanted) -> MentionNames {
    let Wanted { people, groups } = wanted;
    if people.is_empty() && groups.is_empty() {
        return MentionNames::default();
    }
    match store.mention_lookup(people, groups).await {
        Ok(rows) => MentionNames {
            member_labels: HashMap::new(),
            people: rows
                .people
                .into_iter()
                .map(|(jid, name, phone)| {
                    let phone = phone
                        .and_then(|p| p.split('@').next().map(ToOwned::to_owned))
                        .filter(|p| !p.is_empty());
                    let name = name.filter(|n| !n.trim().is_empty());
                    (jid, KnownPerson { name, phone })
                })
                .collect(),
            groups: rows
                .groups
                .into_iter()
                .map(|(jid, name)| (jid, name.filter(|n| !n.trim().is_empty())))
                .collect(),
        },
        Err(e) => {
            tracing::warn!("cannot look up mentioned people: {e}");
            MentionNames::default()
        }
    }
}

/// The unified view of `body` ([`convert::message_body`]) with its mentions by name: texts as
/// `@Name` with a link each, captions as `@Name`.
pub(crate) fn shown_body(
    body: &StoredBody,
    at: Option<(&str, &str)>,
    names: &MentionNames,
) -> MessageBody {
    let mut shown = convert::message_body(body, at);
    match (body, &mut shown) {
        (
            StoredBody::Text { text, mentions, .. },
            MessageBody::Text {
                text: shown_text,
                html,
            },
        ) => {
            if let Some((plain, marked)) = show(text, mentions, names) {
                *shown_text = plain;
                *html = Some(marked);
            }
        }
        (
            StoredBody::Media {
                caption: Some(caption),
                mentions,
                ..
            },
            MessageBody::Media {
                caption: shown_caption,
                caption_html,
                ..
            },
        ) => {
            // Mentions as pills, like in a text message.
            if let Some((plain, marked)) = show(caption, mentions, names) {
                *shown_caption = plain;
                *caption_html = Some(marked);
            }
        }
        (
            StoredBody::Poll { .. },
            MessageBody::Poll {
                poll: Some(poll), ..
            },
        ) => {
            for answer in &mut poll.answers {
                if let Some(adder) = &mut answer.added_by {
                    adder.name = names.label_of(&adder.user_id);
                }
            }
        }
        (StoredBody::Event { .. }, MessageBody::Event { event }) => {
            for person in event
                .going
                .iter_mut()
                .chain(event.maybe.iter_mut())
                .chain(event.not_going.iter_mut())
            {
                person.name = names.label_of(&person.user_id);
            }
        }
        _ => {}
    }
    shown
}

/// LIDs mentioned per message whose phone numbers are looked up ([`WhatsAppNetwork::learn_mentioned`]).
const LEARN_LIMIT: usize = 16;

impl WhatsAppNetwork {
    /// `message` mentions the user, by phone number or LID.
    pub(super) fn mentions_me(&self, message: &wa::Message) -> bool {
        if mentions_everyone(rich::context_info(message.get_base_message())) {
            return true;
        }
        let mentioned = mentioned_users(message);
        if mentioned.is_empty() {
            return false;
        }
        let Some(client) = self.client_opt() else {
            return false;
        };
        [client.pn(), client.lid()]
            .into_iter()
            .flatten()
            .any(|own| {
                mentioned
                    .iter()
                    .any(|user| user.as_str() == own.user.as_str())
            })
    }

    /// Records the people `body` mentions by LID with their phone number, when the client
    /// knows it, so the mention shows the name the user knows them by.
    pub(super) async fn learn_mentioned(&self, body: &StoredBody) {
        let Some((_, mentions)) = text_of(body) else {
            return;
        };
        let lids = mentions
            .people
            .iter()
            .filter_map(|jid| jid.parse::<Jid>().ok())
            .filter(Jid::is_lid)
            .take(LEARN_LIMIT);
        for lid in lids {
            if let Err(e) = self.identity(&lid, None).await {
                tracing::warn!("cannot record a mentioned person: {e}");
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use whatsapp_rust::prelude::{MessageBuilderExt, MessageField};

    use super::*;

    #[test]
    fn mentions_in_text_and_captions() {
        let context = whatsapp_rust::waproto::proto!(wa::ContextInfo {
            mentioned_jid: vec![
                "15551234567@s.whatsapp.net".into(),
                "100000012345678@lid".into(),
                "not a jid".into(),
            ],
            ..Default::default()
        });
        let text = whatsapp_rust::waproto::proto!(wa::Message {
            extended_text_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::ExtendedTextMessage {
                    text: Some("@15551234567 hi".into()),
                    context_info: MessageField::some(context.clone()),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        let photo = whatsapp_rust::waproto::proto!(wa::Message {
            ephemeral_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::FutureProofMessage {
                    message: MessageField::some(whatsapp_rust::waproto::proto!(wa::Message {
                        image_message: MessageField::some(whatsapp_rust::waproto::proto!(
                            wa::message::ImageMessage {
                                context_info: MessageField::some(context),
                                ..Default::default()
                            }
                        )),
                        ..Default::default()
                    })),
                }
            )),
            ..Default::default()
        });
        for message in [text, photo] {
            let users = mentioned_users(&message);
            assert!(users.contains(&"15551234567".to_owned()), "{users:?}");
            assert!(users.contains(&"100000012345678".to_owned()));
        }
        assert!(mentioned_users(&wa::Message::text("hi")).is_empty());
    }

    const PHONE: &str = "919876543210";
    const LID: &str = "100000012345678";
    const GROUP: &str = "120363012345678901@g.us";

    fn person(name: Option<&str>, phone: Option<&str>) -> KnownPerson {
        KnownPerson {
            name: name.map(Into::into),
            phone: phone.map(Into::into),
        }
    }

    fn names(people: &[(&str, KnownPerson)], groups: &[(&str, Option<&str>)]) -> MentionNames {
        MentionNames {
            member_labels: HashMap::new(),
            people: people
                .iter()
                .map(|(jid, known)| ((*jid).to_owned(), known.clone()))
                .collect(),
            groups: groups
                .iter()
                .map(|(jid, name)| ((*jid).to_owned(), name.map(Into::into)))
                .collect(),
        }
    }

    fn mentions(people: &[&str], groups: &[(&str, Option<&str>)]) -> StoredMentions {
        StoredMentions {
            people: people.iter().map(|p| (*p).to_owned()).collect(),
            groups: groups
                .iter()
                .map(|(jid, subject)| StoredGroupMention {
                    jid: (*jid).to_owned(),
                    subject: subject.map(Into::into),
                })
                .collect(),
            everyone: false,
        }
    }

    #[test]
    fn search_snippets_name_mentions() {
        let jid = format!("{PHONE}@s.whatsapp.net");
        let known = names(&[(&jid, person(Some("Ann Lee"), Some(PHONE)))], &[]);
        let stored = mentions(&[&jid], &[]);
        let (s, e) = (search::MATCH_START, search::MATCH_END);
        // A matched number: the name is marked instead.
        assert_eq!(
            name_snippet(&format!("ask @{s}{PHONE}{e} about {s}lunch{e}"), &stored, &known),
            format!("ask @{s}Ann Lee{e} about {s}lunch{e}")
        );
        assert_eq!(
            name_snippet(&format!("…@{PHONE}, hi"), &stored, &known),
            "…@Ann Lee, hi"
        );
        // Not a mention: inside a word, or someone unknown.
        assert_eq!(
            name_snippet(&format!("mail x@{PHONE}"), &stored, &known),
            format!("mail x@{PHONE}")
        );
        assert_eq!(name_snippet("@12345678 hi", &stored, &known), "@12345678 hi");
        let wanted = wanted_in_snippets([(format!("@{s}{PHONE}{e}").as_str(), &stored)]);
        assert!(wanted.people.contains(&jid));
    }

    #[test]
    fn everyone_is_mentioned_without_a_list() {
        let context = whatsapp_rust::waproto::proto!(wa::ContextInfo {
            non_jid_mentions: Some(1),
            ..Default::default()
        });
        let all = stored(Some(&context));
        assert!(all.everyone);
        assert!(all.people.is_empty());
        assert!(!all.is_empty());
        assert!(!stored(Some(&wa::ContextInfo::default())).everyone);
        // Kept with the message, and older rows (without it) read back as before.
        let json = serde_json::to_string(&all).unwrap();
        assert_eq!(json, r#"{"everyone":true}"#);
        let old: StoredMentions =
            serde_json::from_str(r#"{"people":["1@s.whatsapp.net"]}"#).unwrap();
        assert!(!old.everyone);
    }

    #[test]
    fn stores_what_the_context_lists() {
        let context = whatsapp_rust::waproto::proto!(wa::ContextInfo {
            mentioned_jid: vec![
                format!("{PHONE}@s.whatsapp.net"),
                format!("{LID}:3@lid"),
                format!("{PHONE}@s.whatsapp.net"),
                "867051314767696@bot".into(),
                "nonsense".into(),
            ],
            group_mentions: vec![
                whatsapp_rust::waproto::proto!(wa::GroupMention {
                    group_jid: Some(GROUP.into()),
                    group_subject: Some(" Announcements ".into()),
                }),
                whatsapp_rust::waproto::proto!(wa::GroupMention {
                    group_jid: None,
                    group_subject: Some("No id".into()),
                }),
            ],
            ..Default::default()
        });
        assert_eq!(
            stored(Some(&context)),
            mentions(
                &[&format!("{PHONE}@s.whatsapp.net"), &format!("{LID}@lid")],
                &[(GROUP, Some("Announcements"))]
            )
        );
        assert!(stored(None).is_empty());
        // Kept with the message, and read back from JSON (without it when there are none).
        let message = whatsapp_rust::waproto::proto!(wa::Message {
            extended_text_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::ExtendedTextMessage {
                    text: Some(format!("@{PHONE} hi")),
                    context_info: MessageField::some(context),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        let body = convert::body(&message).unwrap();
        let Some((_, kept)) = text_of(&body) else {
            panic!("not text");
        };
        assert_eq!(kept.people.len(), 2);
        let json = serde_json::to_string(&body).unwrap();
        assert_eq!(serde_json::from_str::<StoredBody>(&json).unwrap(), body);
        let plain =
            serde_json::to_string(&convert::body(&wa::Message::text("hi")).unwrap()).unwrap();
        assert!(!plain.contains("mentions"), "{plain}");
        let old: StoredBody = serde_json::from_str(r#"{"type":"text","text":"hi"}"#).unwrap();
        assert_eq!(text_of(&old).map(|(_, m)| m.is_empty()), Some(true));
    }

    #[test]
    fn unwraps_group_mentioned_messages() {
        // A message mentioning a group can come wrapped for older clients.
        let inner = whatsapp_rust::waproto::proto!(wa::Message {
            extended_text_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::ExtendedTextMessage {
                    text: Some(format!("Read @{GROUP}")),
                    context_info: MessageField::some(whatsapp_rust::waproto::proto!(
                        wa::ContextInfo {
                            group_mentions: vec![whatsapp_rust::waproto::proto!(
                                wa::GroupMention {
                                    group_jid: Some(GROUP.into()),
                                    group_subject: Some("Team".into()),
                                }
                            )],
                            ..Default::default()
                        }
                    )),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        let wrapped = whatsapp_rust::waproto::proto!(wa::Message {
            group_mentioned_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::FutureProofMessage {
                    message: MessageField::some(inner),
                }
            )),
            ..Default::default()
        });
        let Some(StoredBody::Text { text, mentions, .. }) = convert::body(&wrapped) else {
            panic!("not text");
        };
        assert_eq!(text, format!("Read @{GROUP}"));
        assert_eq!(mentions, self::mentions(&[], &[(GROUP, Some("Team"))]));
    }

    #[test]
    fn finds_numbers_not_words() {
        let found = tokens("@919876543210, mail a@123456789 or @1234 at @120363012345678901@g.us");
        let users: Vec<_> = found.iter().map(|t| (t.user, t.group_form)).collect();
        assert_eq!(
            users,
            [("919876543210", false), ("120363012345678901", true)]
        );
        let old = tokens("see @15551234567-1600000000 now");
        assert_eq!(old[0].user, "15551234567-1600000000");
        assert_eq!(old[0].digits, "15551234567");
    }

    #[test]
    fn names_people_by_what_is_known() {
        let stored = mentions(
            &[&format!("{PHONE}@s.whatsapp.net"), &format!("{LID}@lid")],
            &[],
        );
        let known = names(
            &[(
                &format!("{LID}@lid"),
                person(Some("Bob"), Some("15551234567")),
            )],
            &[],
        );
        let (text, html) = show(&format!("hi @{PHONE} and @{LID}!"), &stored, &known).unwrap();
        // Not known by name: the number.
        assert_eq!(text, "hi @+919876543210 and @Bob!");
        assert_eq!(
            html,
            format!(
                "hi <a href=\"https://wa.me/{PHONE}\" data-wa-mention=\"{PHONE}@s.whatsapp.net\">@+{PHONE}</a> \
                 and <a href=\"https://wa.me/15551234567\" data-wa-mention=\"15551234567@s.whatsapp.net\">@Bob</a>!"
            )
        );
        // A LID nobody knows stays as it is.
        let unknown = mentions(&[&format!("{LID}@lid")], &[]);
        assert_eq!(
            show(&format!("@{LID}"), &unknown, &MentionNames::default()),
            None
        );
        // A LID known by name only: linked by LID, no web link.
        let lid_only = names(&[(&format!("{LID}@lid"), person(Some("Lee"), None))], &[]);
        let (_, html) = show(&format!("@{LID}"), &unknown, &lid_only).unwrap();
        assert_eq!(html, format!("<a data-wa-mention=\"{LID}@lid\">@Lee</a>"));
    }

    #[test]
    fn keeps_formatting_and_escapes() {
        let known = names(
            &[(
                &format!("{PHONE}@s.whatsapp.net"),
                person(Some("<Ann> *A*"), Some(PHONE)),
            )],
            &[],
        );
        let stored = mentions(&[&format!("{PHONE}@s.whatsapp.net")], &[]);
        let (text, html) = show(
            &format!("*hey @{PHONE}* look\n> quoted _@{PHONE}_"),
            &stored,
            &known,
        )
        .unwrap();
        assert_eq!(text, "*hey @<Ann> *A** look\n> quoted _@<Ann> *A*_");
        let link = format!(
            "<a href=\"https://wa.me/{PHONE}\" data-wa-mention=\"{PHONE}@s.whatsapp.net\">@&lt;Ann&gt; *A*</a>"
        );
        assert_eq!(
            html,
            format!("<b>hey {link}</b> look<blockquote>quoted <i>{link}</i></blockquote>")
        );
    }

    #[test]
    fn old_messages_name_known_people_only() {
        // Stored without mentions: `@<number>` of someone we know, or of one of our groups.
        let known = names(
            &[(
                &format!("{PHONE}@s.whatsapp.net"),
                person(Some("Ann"), Some(PHONE)),
            )],
            &[(GROUP, Some("Team"))],
        );
        let none = StoredMentions::default();
        let (text, _) = show(
            &format!("@{PHONE} meet @5550000000 in @120363012345678901@g.us"),
            &none,
            &known,
        )
        .unwrap();
        assert_eq!(text, "@Ann meet @5550000000 in @Team");
        assert_eq!(show("no mentions", &none, &known), None);
        assert_eq!(
            show(&format!("@{PHONE}"), &none, &MentionNames::default()),
            None
        );
    }

    #[test]
    fn names_groups_in_any_form() {
        let stored = mentions(&[], &[(GROUP, Some("Announcements"))]);
        let ours = names(&[], &[(GROUP, Some("News"))]);
        // The full JID (WhatsApp Web), the number part, or the subject.
        for written in [
            "@120363012345678901@g.us",
            "@120363012345678901",
            "@Announcements",
        ] {
            let (text, html) = show(&format!("Read {written} now"), &stored, &ours).unwrap();
            assert_eq!(text, "Read @News now", "{written}");
            assert_eq!(
                html,
                format!("Read <a data-wa-mention=\"{GROUP}\" data-wa-chat=\"1\">@News</a> now")
            );
            // Not one of our chats: the subject it was sent with, not openable.
            let (text, html) = show(
                &format!("Read {written} now"),
                &stored,
                &MentionNames::default(),
            )
            .unwrap();
            assert_eq!(text, "Read @Announcements now");
            assert_eq!(
                html,
                format!("Read <a data-wa-mention=\"{GROUP}\">@Announcements</a> now")
            );
        }
        // Without a subject or a chat, there's no name to show.
        let nameless = mentions(&[], &[(GROUP, None)]);
        assert_eq!(
            show(
                "@120363012345678901@g.us",
                &nameless,
                &MentionNames::default()
            ),
            None
        );
    }

    #[test]
    fn captions_and_texts_shown_by_name() {
        let known = names(
            &[(
                &format!("{PHONE}@s.whatsapp.net"),
                person(Some("Ann"), Some(PHONE)),
            )],
            &[],
        );
        let stored = mentions(&[&format!("{PHONE}@s.whatsapp.net")], &[]);
        let text = StoredBody::Text {
            text: format!("hi @{PHONE}"),
            preview: None,
            mentions: stored.clone(),
        };
        let MessageBody::Text { text, html } = shown_body(&text, None, &known) else {
            panic!("not text");
        };
        assert_eq!(text, "hi @Ann");
        assert!(html.unwrap().contains("data-wa-mention"));
        let photo = StoredBody::Media {
            kind: crate::messages::StoredMedia::Image,
            caption: Some(format!("@{PHONE} look")),
            info: None,
            mentions: stored,
        };
        let MessageBody::Media { caption, .. } = shown_body(&photo, None, &known) else {
            panic!("not media");
        };
        assert_eq!(caption, "@Ann look");
    }

    #[test]
    fn looks_up_what_could_be_mentioned() {
        let (mut people, mut groups) = (Vec::new(), Vec::new());
        candidates(
            &format!("@{PHONE} @120363012345678901@g.us @12"),
            &mentions(&[&format!("{LID}@lid")], &[(GROUP, None)]),
            &mut people,
            &mut groups,
        );
        assert_eq!(
            people,
            [
                format!("{LID}@lid"),
                format!("{PHONE}@s.whatsapp.net"),
                format!("{PHONE}@lid")
            ]
        );
        assert_eq!(
            groups,
            [GROUP.to_owned(), format!("{PHONE}@g.us"), GROUP.to_owned()]
        );
    }
}
