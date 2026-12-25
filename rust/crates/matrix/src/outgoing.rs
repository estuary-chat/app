//! The text of messages sent to Matrix. What the user typed (Markdown) becomes the HTML body, with
//! the references the app passes along as [`Mention`]s:
//!
//! - people (`@…` user IDs): listed in `m.mentions` (which notifies them) and linked like Element,
//!   Element X and FluffyChat do: `<a href="https://matrix.to/#/@alice:example.org">Alice</a>`,
//!   which those apps show as a pill with the person's name;
//! - the whole room (`@room`, picked from the suggestions): `m.mentions.room`, which notifies
//!   everyone if the sender may (the room's "notify everyone" power level);
//! - rooms (`#alias:server` or `!id`, picked with "#"): linked, by alias when the room has one,
//!   else by ID with servers that can find it. Not mentions;
//! - custom emoji from image packs (`mxc://` URLs, `text` being the `:shortcode:`): shown as
//!   `<img data-mx-emoticon>` wherever the shortcode appears.
//!
//! Room addresses written out by hand (`#rust:matrix.org`) are linked too when they exist. The
//! plain body keeps the text as typed (people by the name picked, "@Alice"), with room addresses in
//! place of room names.
//!
//! The app's rich-text composer sends its own HTML with the plain text ([`formatted`]): the
//! references are linked in the HTML's text the same way (not inside code or links), and an
//! action (`/me`) goes out as `m.emote`.

use std::{collections::HashSet, ops::Range, time::Duration};

use futures_util::future::join_all;
use matrix_sdk::{
    Client, Room,
    ruma::{
        OwnedRoomAliasId, OwnedUserId, RoomAliasId, RoomId, UserId,
        events::{
            Mentions,
            room::message::{
                EmoteMessageEventContent, FormattedBody, MessageFormat, MessageType,
                RoomMessageEventContentWithoutRelation,
            },
        },
        html::{Html, NodeRef},
    },
};

use estuary_base::api::types::{CuteEvent, FormattedText, Mention};

/// How long sending waits for the server to confirm a room address written out by hand.
const ALIAS_TIMEOUT: Duration = Duration::from_secs(3);

/// At most this many hand-written room addresses are looked up per message.
const MAX_TYPED_ALIASES: usize = 8;

/// At most this many references are linked per message.
const MAX_SPANS: usize = 1000;

/// Marks a reference's place while the Markdown becomes HTML (private-use characters, which
/// Markdown leaves alone). The reference's number is a third one in between.
const MARK_OPEN: char = '\u{E000}';
const MARK_CLOSE: char = '\u{E001}';
const MARK_BASE: u32 = 0xE100;
/// Stands for a `<` that is only text, while the Markdown around it is made HTML.
const MARK_LESS: char = '\u{E002}';

/// The reference id the app passes for mentioning the whole room.
pub(super) const ROOM_MENTION: &str = "@room";

/// What a piece of a message stands for.
#[derive(Debug, Clone, PartialEq)]
enum Piece {
    /// A person mentioned: linked to them, and in `m.mentions`.
    User(OwnedUserId),
    /// The whole room mentioned (`@room`): `m.mentions.room`.
    Everyone,
    /// A link to a room; `plain` stands for it in the plain body.
    Room { link: String, plain: String },
    /// A custom emoji (its `mxc://` URL).
    Emoji(String),
}

/// A reference from the app: the text standing for it in the message, and what it is.
#[derive(Debug, Clone, PartialEq)]
struct Reference {
    text: String,
    piece: Piece,
}

/// A reference found in the message, at bytes `start..end`.
#[derive(Debug, Clone, PartialEq)]
struct Span {
    start: usize,
    end: usize,
    text: String,
    piece: Piece,
}

/// The message to send for `body` (Markdown) with `mentions` (see the module docs), in `room`.
pub(super) async fn content(
    room: &Room,
    body: &str,
    mentions: &[Mention],
) -> RoomMessageEventContentWithoutRelation {
    let mut references = Vec::new();
    for mention in mentions {
        if let Some(reference) = reference(room, mention).await {
            references.push(reference);
        }
    }
    let code = code_ranges(body);
    let mut spans = locate(body, &references, &code);
    let typed = typed_aliases(body, &spans, &code);
    if !typed.is_empty() {
        spans.extend(existing_rooms(&room.client(), typed).await);
    }
    let composed = render(body, spans);
    let mut content = match composed.html {
        Some(html) => RoomMessageEventContentWithoutRelation::text_html(composed.plain, html),
        None => RoomMessageEventContentWithoutRelation::text_plain(composed.plain),
    };
    content.mentions = mentions_of(composed.users, composed.everyone);
    content
}

/// `m.mentions` for these people and the whole room, if any.
fn mentions_of(users: Vec<OwnedUserId>, everyone: bool) -> Option<Mentions> {
    if users.is_empty() && !everyone {
        return None;
    }
    let mut mentions = Mentions::with_user_ids(users);
    mentions.room = everyone;
    Some(mentions)
}

/// What `mention` stands for; `None` if it's not something Matrix can link.
async fn reference(room: &Room, mention: &Mention) -> Option<Reference> {
    let id = mention.user_id.trim();
    let text = mention.text.clone();
    if text.trim().is_empty() {
        return None;
    }
    let piece = if id.starts_with("mxc://") {
        Piece::Emoji(id.to_owned())
    } else if id == ROOM_MENTION {
        Piece::Everyone
    } else if let Ok(user) = UserId::parse(id) {
        Piece::User(user)
    } else if let Ok(alias) = RoomAliasId::parse(id) {
        Piece::Room {
            link: matrix_to(alias.as_str()),
            plain: alias.to_string(),
        }
    } else if let Ok(room_id) = RoomId::parse(id) {
        Piece::Room {
            link: room_link(room, &room_id).await,
            plain: text.clone(),
        }
    } else {
        return None;
    };
    Some(Reference { text, piece })
}

/// A link to the room `room_id` (seen from `room`'s account): by its alias if it has one, else
/// by ID with servers that can find it (the user's own when none are known).
async fn room_link(room: &Room, room_id: &RoomId) -> String {
    let client = room.client();
    if let Some(target) = client.get_room(room_id) {
        if let Some(alias) = target.canonical_alias() {
            return matrix_to(alias.as_str());
        }
        if let Ok(link) = target.matrix_to_permalink().await
            && !link.via().is_empty()
        {
            return link.to_string();
        }
    }
    let own = client.user_id().map(|user| user.server_name().to_owned());
    room_id.matrix_to_uri_via(own).to_string()
}

/// The hand-written room addresses in `found` that exist: rooms the account knows, or that its
/// server resolves (in time). As links.
async fn existing_rooms(
    client: &Client,
    found: Vec<(Range<usize>, OwnedRoomAliasId)>,
) -> Vec<Span> {
    let aliases = found.iter().map(|(_, alias)| alias.clone()).collect();
    let existing = existing_aliases(client, aliases).await;
    found
        .into_iter()
        .filter(|(_, alias)| existing.contains(alias))
        .map(|(range, alias)| Span {
            start: range.start,
            end: range.end,
            text: alias.to_string(),
            piece: Piece::Room {
                link: matrix_to(alias.as_str()),
                plain: alias.to_string(),
            },
        })
        .collect()
}

/// Where `references` are in `body`: people and rooms at the first place their text appears (one
/// place per reference), emoji everywhere. Never in code. Longer texts first, so "@Al" doesn't
/// take the start of "@Alice".
fn locate(body: &str, references: &[Reference], code: &[Range<usize>]) -> Vec<Span> {
    let mut ordered: Vec<&Reference> = references.iter().collect();
    ordered.sort_by_key(|reference| std::cmp::Reverse(reference.text.len()));
    let mut spans: Vec<Span> = Vec::new();
    for reference in ordered {
        let everywhere = matches!(reference.piece, Piece::Emoji(_));
        for (start, _) in body.match_indices(reference.text.as_str()) {
            let range = start..start + reference.text.len();
            if spans.len() >= MAX_SPANS {
                return spans;
            }
            if code.iter().any(|c| overlaps(c, &range))
                || spans.iter().any(|s| overlaps(&(s.start..s.end), &range))
            {
                continue;
            }
            spans.push(Span {
                start: range.start,
                end: range.end,
                text: reference.text.clone(),
                piece: reference.piece.clone(),
            });
            if !everywhere {
                break;
            }
        }
    }
    spans
}

/// Which of `aliases` (the first few) exist: rooms the account knows, or that its server resolves
/// in time.
async fn existing_aliases(
    client: &Client,
    aliases: Vec<OwnedRoomAliasId>,
) -> HashSet<OwnedRoomAliasId> {
    let mut unique: Vec<OwnedRoomAliasId> = Vec::new();
    for alias in aliases {
        if !unique.contains(&alias) && unique.len() < MAX_TYPED_ALIASES {
            unique.push(alias);
        }
    }
    let checks = unique.into_iter().map(|alias| async move {
        let known = super::references::room_with_alias(client, &alias).is_some()
            || matches!(
                tokio::time::timeout(ALIAS_TIMEOUT, client.resolve_room_alias(&alias)).await,
                Ok(Ok(_))
            );
        known.then_some(alias)
    });
    join_all(checks).await.into_iter().flatten().collect()
}

fn overlaps(a: &Range<usize>, b: &Range<usize>) -> bool {
    a.start < b.end && b.start < a.end
}

/// Room addresses written out in `body` (`#name:server.tld`, after a space, an opening
/// parenthesis or brace, or a quote), outside code and the references already found.
fn typed_aliases(
    body: &str,
    taken: &[Span],
    code: &[Range<usize>],
) -> Vec<(Range<usize>, OwnedRoomAliasId)> {
    let bytes = body.as_bytes();
    let mut found = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] != b'#' {
            i += 1;
            continue;
        }
        let start = i;
        let starts_word = body[..start]
            .chars()
            .next_back()
            // Not after "[": that's the text of a Markdown link, which can't hold another link.
            .is_none_or(|c| c.is_whitespace() || "({\"'".contains(c));
        let mut colon = start + 1;
        while colon < bytes.len() && is_alias_char(bytes[colon]) {
            colon += 1;
        }
        if !starts_word || colon == start + 1 || bytes.get(colon) != Some(&b':') {
            i = colon.max(start + 1);
            continue;
        }
        let host_start = colon + 1;
        let mut end = host_start;
        while end < bytes.len()
            && (bytes[end].is_ascii_alphanumeric() || matches!(bytes[end], b'.' | b'-'))
        {
            end += 1;
        }
        // Not the full stop of a sentence.
        while end > host_start && matches!(bytes[end - 1], b'.' | b'-') {
            end -= 1;
        }
        let host = &body[host_start..end];
        let mut stop = end;
        if bytes.get(stop) == Some(&b':') {
            let digits = bytes[stop + 1..]
                .iter()
                .take_while(|b| b.is_ascii_digit())
                .count();
            if digits > 0 {
                stop += 1 + digits;
            }
        }
        let range = start..stop;
        if (host.contains('.') || host == "localhost")
            && let Ok(alias) = RoomAliasId::parse(&body[range.clone()])
            && !code.iter().any(|c| overlaps(c, &range))
            && !taken.iter().any(|s| overlaps(&(s.start..s.end), &range))
        {
            found.push((range, alias));
        }
        i = stop.max(start + 1);
    }
    found
}

fn is_alias_char(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'=' | b'-' | b'/' | b'+')
}

/// Byte ranges of code in Markdown `text` (fenced blocks and inline code spans), where nothing
/// is linked.
fn code_ranges(text: &str) -> Vec<Range<usize>> {
    let mut ranges = Vec::new();
    let mut outside = Vec::new();
    // The open fence: its character, its length, where the block starts.
    let mut fence: Option<(u8, usize, usize)> = None;
    let mut rest_start = 0;
    let mut offset = 0;
    for line in text.split_inclusive('\n') {
        let trimmed = line.trim_start_matches(' ');
        let indent = line.len() - trimmed.len();
        let marker = trimmed.bytes().next().filter(|b| matches!(b, b'`' | b'~'));
        let run = marker.map_or(0, |m| trimmed.bytes().take_while(|b| *b == m).count());
        match (fence, marker) {
            (None, Some(m)) if indent <= 3 && run >= 3 => {
                fence = Some((m, run, offset));
                outside.push(rest_start..offset);
            }
            (Some((open, len, start)), Some(m))
                if indent <= 3 && m == open && run >= len && trimmed[run..].trim().is_empty() =>
            {
                ranges.push(start..offset + line.len());
                fence = None;
                rest_start = offset + line.len();
            }
            _ => {}
        }
        offset += line.len();
    }
    match fence {
        Some((_, _, start)) => ranges.push(start..text.len()),
        None => outside.push(rest_start..text.len()),
    }
    for part in outside {
        inline_code(text.as_bytes(), part, &mut ranges);
    }
    ranges
}

/// Adds the inline code spans of `bytes[part]` (between backtick runs of the same length).
fn inline_code(bytes: &[u8], part: Range<usize>, ranges: &mut Vec<Range<usize>>) {
    let run_end = |mut at: usize| {
        while at < part.end && bytes[at] == b'`' {
            at += 1;
        }
        at
    };
    let mut i = part.start;
    while i < part.end {
        if bytes[i] != b'`' {
            i += 1;
            continue;
        }
        let open = i;
        i = run_end(i);
        let len = i - open;
        let mut j = i;
        while j < part.end {
            if bytes[j] != b'`' {
                j += 1;
                continue;
            }
            let close = j;
            j = run_end(j);
            if j - close == len {
                ranges.push(open..j);
                i = j;
                break;
            }
        }
    }
}

/// The message's plain and HTML bodies and who it mentions.
#[derive(Debug, PartialEq)]
struct Composed {
    plain: String,
    html: Option<String>,
    users: Vec<OwnedUserId>,
    /// The whole room (`@room`).
    everyone: bool,
}

fn render(body: &str, mut spans: Vec<Span>) -> Composed {
    if spans.is_empty() || body.contains([MARK_OPEN, MARK_CLOSE]) {
        return Composed {
            plain: body.to_owned(),
            html: markdown(body),
            users: Vec::new(),
            everyone: false,
        };
    }
    spans.sort_by_key(|span| span.start);
    let mut source = String::with_capacity(body.len());
    let mut plain = String::with_capacity(body.len());
    let mut users: Vec<OwnedUserId> = Vec::new();
    let mut everyone = false;
    let mut at = 0;
    for (index, span) in spans.iter().enumerate() {
        source.push_str(&body[at..span.start]);
        plain.push_str(&body[at..span.start]);
        source.push_str(&mark(index));
        match &span.piece {
            Piece::Room { plain: text, .. } => plain.push_str(text),
            Piece::User(user) => {
                plain.push_str(&span.text);
                if !users.contains(user) {
                    users.push(user.clone());
                }
            }
            Piece::Everyone => {
                plain.push_str(ROOM_MENTION);
                everyone = true;
            }
            Piece::Emoji(_) => plain.push_str(&span.text),
        }
        at = span.end;
    }
    source.push_str(&body[at..]);
    plain.push_str(&body[at..]);
    // Only `@room` alone needs no HTML (it's plain text there too).
    let needs_html = spans
        .iter()
        .any(|span| !matches!(span.piece, Piece::Everyone));
    let mut html = match markdown(&source) {
        Some(html) => html,
        // No formatting and nothing to link: a plain-text message.
        None if !needs_html => {
            return Composed {
                plain,
                html: None,
                users,
                everyone,
            };
        }
        // No formatting besides the references: the text as it is, line breaks kept.
        None => escape(&source).replace('\n', "<br>"),
    };
    for (index, span) in spans.iter().enumerate() {
        html = html.replace(&mark(index), &snippet(span));
    }
    Composed {
        plain,
        html: Some(html),
        users,
        everyone,
    }
}

/// `source` (Markdown) as HTML; `None` if it has no formatting: then it goes out as plain text,
/// which keeps every line as typed.
///
/// Markdown makes a paragraph of what a blank line sets apart, and drops the blank lines beyond
/// the first. People use them for the space they make, so text with nothing but paragraphs
/// counts as plain, and among formatting the extra blank lines stay, as empty paragraphs.
fn markdown(source: &str) -> Option<String> {
    let html = FormattedBody::markdown(keep_blank_lines(&mark_text_tags(source)))?
        .body
        .replace(MARK_LESS, "&lt;");
    (!is_only_paragraphs(&html, source)).then_some(html)
}

/// The tags people may write in Markdown: those the Matrix spec lets messages have.
const TAGS: [&str; 41] = [
    "a", "b", "blockquote", "br", "caption", "code", "del", "details", "div", "em", "font", "h1", "h2", "h3", "h4",
    "h5", "h6", "hr", "i", "img", "li", "ol", "p", "pre", "s", "span", "strike", "strong", "sub", "summary", "sup",
    "table", "tbody", "td", "th", "thead", "tr", "tt", "u", "ul", "mx-reply",
];

/// `source` with [`MARK_LESS`] for each `<` that starts something like a tag that isn't one of
/// [`TAGS`]. Markdown would take `<name>` for HTML, and apps drop tags they don't know: whoever
/// reads the message would never see it.
fn mark_text_tags(source: &str) -> String {
    let mut out = String::with_capacity(source.len());
    for (index, char) in source.char_indices() {
        let is_text = char == '<' && !source[..index].ends_with('\\') && is_text_tag(&source[index + 1..]);
        out.push(if is_text { MARK_LESS } else { char });
    }
    out
}

/// Whether what follows a `<` reads as a tag to Markdown, though not one of [`TAGS`].
fn is_text_tag(rest: &str) -> bool {
    let rest = rest.strip_prefix('/').unwrap_or(rest);
    let end = rest.find(|c: char| !c.is_ascii_alphanumeric() && c != '-').unwrap_or(rest.len());
    let (name, after) = rest.split_at(end);
    name.starts_with(|c: char| c.is_ascii_alphabetic())
        && after.starts_with(|c: char| c.is_whitespace() || c == '>' || c == '/')
        && !TAGS.iter().any(|tag| tag.eq_ignore_ascii_case(name))
}

/// `source` with every blank line after the first of a run, outside code, made a paragraph of
/// its own (a no-break space).
fn keep_blank_lines(source: &str) -> String {
    let code = code_ranges(source);
    let mut out = String::with_capacity(source.len());
    let mut offset = 0;
    let mut blank = 0;
    for line in source.split_inclusive('\n') {
        let in_code = code.iter().any(|range| range.contains(&offset));
        // Not before the text's first line, nor after its last.
        let within = !out.trim().is_empty() && !source[offset..].trim().is_empty();
        blank = if line.trim().is_empty() && !in_code && within { blank + 1 } else { 0 };
        if blank > 1 {
            out.push_str("\u{a0}\n\n");
        } else {
            out.push_str(line);
        }
        offset += line.len();
    }
    out
}

/// Whether `html` is `source` with nothing added but paragraphs and line breaks.
fn is_only_paragraphs(html: &str, source: &str) -> bool {
    let text = html
        .replace("<p>", " ")
        .replace("</p>", " ")
        .replace("<br />", " ")
        .replace("<br>", " ");
    if text.contains('<') {
        return false;
    }
    let text = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&amp;", "&");
    text.split_whitespace().eq(source.split_whitespace())
}

fn mark(index: usize) -> String {
    let number = u32::try_from(index)
        .ok()
        .and_then(|i| char::from_u32(MARK_BASE + i))
        .unwrap_or(MARK_CLOSE);
    format!("{MARK_OPEN}{number}{MARK_CLOSE}")
}

/// The HTML of a reference.
fn snippet(span: &Span) -> String {
    match &span.piece {
        // A link with their name, as Element does (other apps show a pill).
        Piece::User(user) => {
            let name = span.text.trim().trim_start_matches('@').trim();
            let name = if name.is_empty() { user.as_str() } else { name };
            format!(
                r#"<a href="{}">{}</a>"#,
                escape(&matrix_to(user.as_str())),
                escape(name)
            )
        }
        Piece::Everyone => ROOM_MENTION.to_owned(),
        Piece::Room { link, plain } => {
            format!(r#"<a href="{}">{}</a>"#, escape(link), escape(plain))
        }
        Piece::Emoji(url) => {
            let text = escape(&span.text);
            format!(
                r#"<img data-mx-emoticon height="32" src="{}" alt="{text}" title="{text}">"#,
                escape(url)
            )
        }
    }
}

/// `https://matrix.to/#/<id>`, encoding only what would break the link (as other clients do,
/// so `#room:example.org` stays readable).
fn matrix_to(id: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut link = String::from("https://matrix.to/#/");
    for (index, byte) in id.bytes().enumerate() {
        let unsafe_byte = byte <= 0x20 || byte >= 0x7F || b"\"#%&<>?`{}/\\".contains(&byte);
        if index > 0 && unsafe_byte {
            link.push('%');
            link.push(char::from(HEX[usize::from(byte >> 4)]));
            link.push(char::from(HEX[usize::from(byte & 0x0F)]));
        } else if index == 0 || byte.is_ascii() {
            link.push(char::from(byte));
        }
    }
    link
}

fn escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            c => out.push(c),
        }
    }
    out
}

/// Adds the references of `previous` (the message being edited) whose text is still in the new
/// `body` to `mentions`, unless the app passed them already.
pub(super) fn keep_references(previous: &MessageType, body: &str, mentions: &mut Vec<Mention>) {
    let formatted = match previous {
        MessageType::Text(content) => content.formatted.as_ref(),
        MessageType::Emote(content) => content.formatted.as_ref(),
        MessageType::Notice(content) => content.formatted.as_ref(),
        _ => None,
    };
    let Some(formatted) = formatted.filter(|f| f.format == MessageFormat::Html) else {
        return;
    };
    for reference in previous_references(&formatted.body, body) {
        if !mentions.iter().any(|m| m.text == reference.text) {
            mentions.push(reference);
        }
    }
}

/// The references of a message being edited (from its HTML `html`) whose text is still in the
/// new `body`, so the edit keeps them: people and rooms it linked, and its custom emoji.
fn previous_references(html: &str, body: &str) -> Vec<Mention> {
    let mut found = Vec::new();
    for node in Html::parse(html).children() {
        collect_references(&node, body, &mut found);
    }
    found
}

fn collect_references(node: &NodeRef, body: &str, found: &mut Vec<Mention>) {
    if let Some(element) = node.as_element() {
        let attribute = |name: &str| {
            element
                .attrs
                .borrow()
                .iter()
                .find(|a| &*a.name.local == name)
                .map(|a| a.value.to_string())
        };
        match &*element.name.local {
            "a" => {
                let reference = attribute("href")
                    .and_then(|href| linked_id(&href))
                    .and_then(|id| anchor_reference(id, &text_of(node), body));
                found.extend(reference);
                return;
            }
            "img" => {
                if let (Some(src), Some(alt)) = (attribute("src"), attribute("alt"))
                    && src.starts_with("mxc://")
                    && !alt.trim().is_empty()
                    && body.contains(alt.as_str())
                    && !found.iter().any(|m| m.text == alt)
                {
                    found.push(Mention {
                        user_id: src,
                        text: alt,
                    });
                }
                return;
            }
            _ => {}
        }
    }
    for child in node.children() {
        collect_references(&child, body, found);
    }
}

/// The text standing for a link to `id` whose text was `text`, if it's still in `body`. People
/// were typed as "@Name".
fn anchor_reference(id: String, text: &str, body: &str) -> Option<Mention> {
    let text = text.trim();
    if text.is_empty() {
        return None;
    }
    let shown = match id.chars().next() {
        Some('@') if text.starts_with('@') => text.to_owned(),
        Some('@') => format!("@{text}"),
        Some('#' | '!') => text.to_owned(),
        _ => return None,
    };
    body.contains(shown.as_str()).then_some(Mention {
        user_id: id,
        text: shown,
    })
}

/// The person or room a `https://matrix.to/#/<id>` link points at (not a message in a room).
fn linked_id(href: &str) -> Option<String> {
    let route = href.strip_prefix("https://matrix.to/#/")?;
    let path = route.split('?').next()?;
    if path.is_empty() || path.contains('/') {
        return None;
    }
    Some(percent_decode(path))
}

fn percent_decode(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && let Some(hex) = text.get(i + 1..i + 3)
            && let Ok(byte) = u8::from_str_radix(hex, 16)
        {
            out.push(byte);
            i += 3;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn text_of(node: &NodeRef) -> String {
    let mut text = String::new();
    if let Some(own) = node.as_text() {
        text.push_str(&own.borrow());
    }
    for child in node.children() {
        text.push_str(&text_of(&child));
    }
    text
}

/// The `msgtype` of FluffyChat's cute events (MSC3935), whose `cute_type` FluffyChat animates;
/// other apps show the emoji in `body`.
pub(super) const CUTE_EVENT: &str = "im.fluffychat.cute_event";

/// A cute event (`/hug`, `/googly`, `/cuddle`) as FluffyChat sends it.
pub(super) fn cute_event(event: CuteEvent) -> RoomMessageEventContentWithoutRelation {
    let (kind, emoji) = cute_kind(event);
    let mut data = serde_json::Map::new();
    data.insert("cute_type".to_owned(), kind.into());
    let msgtype = MessageType::new(CUTE_EVENT, emoji.to_owned(), data)
        .unwrap_or_else(|_| MessageType::text_plain(emoji));
    RoomMessageEventContentWithoutRelation::new(msgtype)
}

/// A cute event's `cute_type` and emoji.
fn cute_kind(event: CuteEvent) -> (&'static str, &'static str) {
    match event {
        CuteEvent::Hug => ("hug", "🤗"),
        CuteEvent::GooglyEyes => ("googly_eyes", "👀"),
        CuteEvent::Cuddle => ("cuddle", "😊"),
    }
}

/// How a received cute event of `cute_type` reads after its sender's name ("hugs you 🤗").
pub(super) fn cute_event_text(cute_type: &str) -> Option<&'static str> {
    Some(match cute_type {
        "hug" => "hugs you 🤗",
        "googly_eyes" => "gives you googly eyes 👀",
        "cuddle" => "cuddles you 😊",
        _ => return None,
    })
}

/// The message to send for `text` as the composer made it (see [`FormattedText`]) with `mentions`,
/// in `room`: its HTML as is (with the references linked in it), else `body` as Markdown or as
/// plain text; an `m.emote` for an action.
pub(super) async fn formatted(
    room: &Room,
    text: &FormattedText,
    mentions: &[Mention],
) -> RoomMessageEventContentWithoutRelation {
    let mut content = if text.html.is_none() && text.markdown {
        content(room, &text.body, mentions).await
    } else {
        content_html(room, &text.body, text.html.as_deref(), mentions).await
    };
    if text.emote
        && let MessageType::Text(message) = content.msgtype
    {
        let mut emote = EmoteMessageEventContent::plain(message.body);
        emote.formatted = message.formatted;
        content.msgtype = MessageType::Emote(emote);
    }
    content
}

/// The message for plain `body` and its `html` (`None`: plain text, whose line breaks are kept if
/// a reference needs HTML), the references linked in the HTML outside code and links.
async fn content_html(
    room: &Room,
    body: &str,
    html: Option<&str>,
    mentions: &[Mention],
) -> RoomMessageEventContentWithoutRelation {
    let mut references = Vec::new();
    for mention in mentions {
        if let Some(reference) = reference(room, mention).await {
            references.push(reference);
        }
    }
    let source = html.map_or_else(|| escape(body).replace('\n', "<br>"), str::to_owned);
    let parts = html_parts(&source);
    let mut spans = locate_html(&parts, &references);
    // Room addresses written out by hand, in each piece of text.
    let mut typed = Vec::new();
    for (index, part) in parts.iter().enumerate() {
        if let Part::Text { text, open: true } = part {
            typed.extend(
                typed_aliases(text, &spans[index], &[])
                    .into_iter()
                    .map(|(range, alias)| (index, range, alias)),
            );
        }
    }
    if !typed.is_empty() {
        let aliases = typed.iter().map(|(_, _, alias)| alias.clone()).collect();
        let existing = existing_aliases(&room.client(), aliases).await;
        for (index, range, alias) in typed {
            if existing.contains(&alias) {
                spans[index].push(Span {
                    start: range.start,
                    end: range.end,
                    text: alias.to_string(),
                    piece: Piece::Room {
                        link: matrix_to(alias.as_str()),
                        plain: alias.to_string(),
                    },
                });
            }
        }
    }
    let composed = render_html(body, html.is_some(), &parts, spans, &references);
    let mut content = match composed.html {
        Some(html) => RoomMessageEventContentWithoutRelation::text_html(composed.plain, html),
        None => RoomMessageEventContentWithoutRelation::text_plain(composed.plain),
    };
    content.mentions = mentions_of(composed.users, composed.everyone);
    content
}

/// A piece of HTML: a tag, kept as it is, or text, where references are linked unless it's inside
/// code or a link (`open: false`).
#[derive(Debug, PartialEq)]
enum Part {
    Tag(String),
    Text { text: String, open: bool },
}

/// `html` as tags and text.
fn html_parts(html: &str) -> Vec<Part> {
    let mut parts = Vec::new();
    // How deep inside `<code>`, `<pre>` and `<a>` the text is.
    let mut closed = 0usize;
    let mut rest = html;
    while !rest.is_empty() {
        if rest.starts_with('<')
            && let Some(end) = tag_end(rest)
        {
            let tag = &rest[..=end];
            let (name, closing) = tag_name(tag);
            if matches!(name.as_str(), "code" | "pre" | "a") && !tag.ends_with("/>") {
                if closing {
                    closed = closed.saturating_sub(1);
                } else {
                    closed += 1;
                }
            }
            parts.push(Part::Tag(tag.to_owned()));
            rest = &rest[end + 1..];
            continue;
        }
        let next = rest
            .char_indices()
            .skip(1)
            .find_map(|(i, c)| (c == '<').then_some(i))
            .unwrap_or(rest.len());
        parts.push(Part::Text {
            text: rest[..next].to_owned(),
            open: closed == 0,
        });
        rest = &rest[next..];
    }
    parts
}

/// Where the tag at the start of `html` ends (its `>`, outside quoted attributes), if it's one.
fn tag_end(html: &str) -> Option<usize> {
    let second = html.as_bytes().get(1)?;
    if !(second.is_ascii_alphabetic() || *second == b'/' || *second == b'!') {
        return None;
    }
    let mut quote = None;
    for (i, byte) in html.bytes().enumerate().skip(1) {
        match quote {
            Some(q) if byte == q => quote = None,
            Some(_) => {}
            None if byte == b'"' || byte == b'\'' => quote = Some(byte),
            None if byte == b'>' => return Some(i),
            None => {}
        }
    }
    None
}

/// A tag's name (lowercase) and whether it closes.
fn tag_name(tag: &str) -> (String, bool) {
    let inner = tag.trim_start_matches('<');
    let closing = inner.starts_with('/');
    let name = inner
        .trim_start_matches('/')
        .chars()
        .take_while(char::is_ascii_alphanumeric)
        .collect::<String>()
        .to_ascii_lowercase();
    (name, closing)
}

/// Where `references` are in the text of `parts` (as there, HTML-escaped), per part: people and
/// rooms at the first place their text appears, emoji everywhere. Longer texts first, as in
/// [`locate`].
fn locate_html(parts: &[Part], references: &[Reference]) -> Vec<Vec<Span>> {
    let mut spans: Vec<Vec<Span>> = parts.iter().map(|_| Vec::new()).collect();
    let mut ordered: Vec<&Reference> = references.iter().collect();
    ordered.sort_by_key(|reference| std::cmp::Reverse(reference.text.len()));
    let mut total = 0;
    'references: for reference in ordered {
        let everywhere = matches!(reference.piece, Piece::Emoji(_));
        let needle = escape(&reference.text);
        for (index, part) in parts.iter().enumerate() {
            let Part::Text { text, open: true } = part else {
                continue;
            };
            for (start, _) in text.match_indices(needle.as_str()) {
                if total >= MAX_SPANS {
                    return spans;
                }
                let range = start..start + needle.len();
                if spans[index]
                    .iter()
                    .any(|s| overlaps(&(s.start..s.end), &range))
                {
                    continue;
                }
                spans[index].push(Span {
                    start: range.start,
                    end: range.end,
                    text: reference.text.clone(),
                    piece: reference.piece.clone(),
                });
                total += 1;
                if !everywhere {
                    continue 'references;
                }
            }
        }
    }
    spans
}

/// The message's bodies: `parts` with the references at `spans` linked (HTML only if `given` or a
/// reference needs it), and `body` with room addresses in place of room names.
fn render_html(
    body: &str,
    given: bool,
    parts: &[Part],
    mut spans: Vec<Vec<Span>>,
    references: &[Reference],
) -> Composed {
    let mut html = String::new();
    let mut users: Vec<OwnedUserId> = Vec::new();
    let mut everyone = false;
    let mut linked = false;
    for (part, part_spans) in parts.iter().zip(spans.iter_mut()) {
        match part {
            Part::Tag(tag) => html.push_str(tag),
            Part::Text { text, .. } => {
                part_spans.sort_by_key(|span| span.start);
                let mut at = 0;
                for span in part_spans.iter() {
                    html.push_str(&text[at..span.start]);
                    html.push_str(&snippet(span));
                    match &span.piece {
                        Piece::User(user) => {
                            if !users.contains(user) {
                                users.push(user.clone());
                            }
                            linked = true;
                        }
                        Piece::Everyone => everyone = true,
                        Piece::Room { .. } | Piece::Emoji(_) => linked = true,
                    }
                    at = span.end;
                }
                html.push_str(&text[at..]);
            }
        }
    }
    // The plain body: as the app wrote it, room names replaced by the rooms' addresses.
    let rooms: Vec<Reference> = references
        .iter()
        .filter(|reference| matches!(reference.piece, Piece::Room { .. }))
        .cloned()
        .collect();
    let mut plain = String::with_capacity(body.len());
    let mut at = 0;
    let mut room_spans = locate(body, &rooms, &[]);
    room_spans.sort_by_key(|span| span.start);
    for span in &room_spans {
        plain.push_str(&body[at..span.start]);
        if let Piece::Room { plain: address, .. } = &span.piece {
            plain.push_str(address);
        }
        at = span.end;
    }
    plain.push_str(&body[at..]);
    Composed {
        plain,
        html: (given || linked).then_some(html),
        users,
        everyone,
    }
}

#[cfg(test)]
mod tests {
    use matrix_sdk::ruma::user_id;

    use super::*;

    fn user(id: &str) -> Piece {
        Piece::User(OwnedUserId::try_from(id).unwrap())
    }

    fn reference(text: &str, piece: Piece) -> Reference {
        Reference {
            text: text.to_owned(),
            piece,
        }
    }

    fn compose(body: &str, references: &[Reference]) -> Composed {
        let code = code_ranges(body);
        let spans = locate(body, references, &code);
        render(body, spans)
    }

    #[test]
    fn plain_text_and_markdown_stay_as_before() {
        let plain = compose("hello there", &[]);
        assert_eq!(plain.plain, "hello there");
        assert_eq!(plain.html, None);
        let bold = compose("**hi**", &[]);
        assert_eq!(bold.plain, "**hi**");
        assert_eq!(bold.html.as_deref(), Some("<strong>hi</strong>"));
    }

    #[test]
    fn blank_lines_stay_as_typed() {
        // Only paragraphs: plain text, lines and all.
        let plain = compose("one\n\ntwo\n\n\n\nthree & <four>", &[]);
        assert_eq!(plain.plain, "one\n\ntwo\n\n\n\nthree & <four>");
        assert_eq!(plain.html, None);
        // With formatting, the extra ones are empty paragraphs.
        let bold = compose("**one**\n\n\ntwo", &[]);
        assert_eq!(
            bold.html.as_deref().map(|html| html.replace('\n', "")).as_deref(),
            Some("<p><strong>one</strong></p><p>\u{a0}</p><p>two</p>")
        );
        // Code keeps its own, and escapes aren't plain.
        assert_eq!(keep_blank_lines("```\na\n\n\nb\n```"), "```\na\n\n\nb\n```");
        assert!(compose("1\\. not a list\n\nnext", &[]).html.is_some());
        // Someone mentioned: a link, with the lines between.
        let mention = compose("hi @Al\n\nbye", &[reference("@Al", user("@al:example.org"))]);
        assert_eq!(
            mention.html.as_deref(),
            Some(r#"hi <a href="https://matrix.to/#/@al:example.org">Al</a><br><br>bye"#)
        );
    }

    #[test]
    fn unknown_tags_are_text() {
        // Nothing else: plain text.
        assert_eq!(compose("a <four> or </four> here", &[]).html, None);
        // With formatting, and in code.
        assert_eq!(
            compose("**one** <Name here>", &[]).html.as_deref(),
            Some("<strong>one</strong> &lt;Name here&gt;")
        );
        assert_eq!(compose("`<four>`", &[]).html.as_deref(), Some("<code>&lt;four&gt;</code>"));
        // What the formatting bar writes stays formatting, and web addresses links.
        assert_eq!(compose("<u>one</u>", &[]).html.as_deref(), Some("<u>one</u>"));
        assert_eq!(
            compose("<https://example.org>", &[]).html.as_deref(),
            Some(r#"<a href="https://example.org">https://example.org</a>"#)
        );
    }

    #[test]
    fn people_are_linked_like_element() {
        let composed = compose(
            "@Alice <b> and @Al, hi **all**",
            &[
                reference("@Al", user("@al:example.org")),
                reference("@Alice <b>", user("@alice:example.org")),
            ],
        );
        assert_eq!(composed.plain, "@Alice <b> and @Al, hi **all**");
        assert_eq!(
            composed.html.as_deref(),
            Some(concat!(
                r#"<a href="https://matrix.to/#/@alice:example.org">Alice &lt;b&gt;</a> and "#,
                r#"<a href="https://matrix.to/#/@al:example.org">Al</a>, hi <strong>all</strong>"#,
            ))
        );
        assert_eq!(
            composed.users,
            vec![
                user_id!("@alice:example.org").to_owned(),
                user_id!("@al:example.org").to_owned()
            ]
        );
        assert!(!composed.everyone);
        // Even without other formatting, the link needs HTML.
        let plain = compose("hi @Al", &[reference("@Al", user("@al:example.org"))]);
        assert_eq!(plain.plain, "hi @Al");
        assert_eq!(
            plain.html.as_deref(),
            Some(r#"hi <a href="https://matrix.to/#/@al:example.org">Al</a>"#)
        );
        assert_eq!(plain.users, vec![user_id!("@al:example.org").to_owned()]);
    }

    #[test]
    fn the_whole_room_is_mentioned_when_picked() {
        let room = compose("@room meeting now", &[reference("@room", Piece::Everyone)]);
        assert_eq!(room.plain, "@room meeting now");
        assert_eq!(room.html, None);
        assert!(room.everyone);
        assert!(room.users.is_empty());
        let mentions = mentions_of(room.users, room.everyone).unwrap();
        assert!(mentions.room);
        // Typed without picking it, it's just text.
        let typed = compose("@room meeting now", &[]);
        assert!(!typed.everyone);
        assert!(mentions_of(Vec::new(), false).is_none());
    }

    #[test]
    fn edits_keep_their_people_linked() {
        let previous = r#"<a href="https://matrix.to/#/@alice:example.org">Alice</a> hi"#;
        let found = previous_references(previous, "@Alice hi again");
        let references: Vec<Reference> = found
            .iter()
            .map(|m| reference(&m.text, user(&m.user_id)))
            .collect();
        let edited = compose("@Alice hi again", &references);
        assert_eq!(
            edited.html.as_deref(),
            Some(r#"<a href="https://matrix.to/#/@alice:example.org">Alice</a> hi again"#)
        );
    }

    #[test]
    fn rooms_are_linked_but_not_mentioned() {
        let room = Piece::Room {
            link: matrix_to("#rust:matrix.org"),
            plain: "#rust:matrix.org".to_owned(),
        };
        let composed = compose("join #Rust Lang\nnow", &[reference("#Rust Lang", room)]);
        assert_eq!(composed.plain, "join #rust:matrix.org\nnow");
        assert_eq!(
            composed.html.as_deref(),
            Some(
                r#"join <a href="https://matrix.to/#/#rust:matrix.org">#rust:matrix.org</a><br>now"#
            )
        );
        assert!(composed.users.is_empty());
    }

    #[test]
    fn emoji_become_images_everywhere_but_in_code() {
        let emoji = Piece::Emoji("mxc://example.org/abc".to_owned());
        let composed = compose(":wave: hi :wave: `:wave:`", &[reference(":wave:", emoji)]);
        assert_eq!(composed.plain, ":wave: hi :wave: `:wave:`");
        let image = concat!(
            r#"<img data-mx-emoticon height="32" src="mxc://example.org/abc" "#,
            r#"alt=":wave:" title=":wave:">"#,
        );
        assert_eq!(
            composed.html.unwrap(),
            format!("{image} hi {image} <code>:wave:</code>")
        );
    }

    #[test]
    fn finds_code() {
        let text = "a `b` c\n```\n:x:\n```\nd ``e ` f`` g `h";
        let ranges = code_ranges(text);
        let pieces: Vec<&str> = ranges.iter().map(|r| &text[r.clone()]).collect();
        assert!(pieces.contains(&"`b`"), "{pieces:?}");
        assert!(pieces.contains(&"```\n:x:\n```\n"), "{pieces:?}");
        assert!(pieces.contains(&"``e ` f``"), "{pieces:?}");
        assert_eq!(pieces.len(), 3, "{pieces:?}");
    }

    #[test]
    fn finds_room_addresses_written_out() {
        let text = "see #rust:matrix.org. or (#a-b:x.org:8448), not a#b:c.org, #1:30, \
                    [#c:d.org](x) or `#e:f.org`";
        let code = code_ranges(text);
        let found: Vec<String> = typed_aliases(text, &[], &code)
            .into_iter()
            .map(|(range, alias)| {
                assert_eq!(&text[range], alias.as_str());
                alias.to_string()
            })
            .collect();
        assert_eq!(found, vec!["#rust:matrix.org", "#a-b:x.org:8448"]);
    }

    #[test]
    fn links_encode_only_what_breaks_them() {
        assert_eq!(
            matrix_to("#rust:matrix.org"),
            "https://matrix.to/#/#rust:matrix.org"
        );
        assert_eq!(matrix_to("@a/b:x.org"), "https://matrix.to/#/@a%2Fb:x.org");
        assert_eq!(matrix_to("#a?b:x.org"), "https://matrix.to/#/#a%3Fb:x.org");
    }

    #[test]
    fn edits_keep_their_references() {
        let html = concat!(
            r#"<a href="https://matrix.to/#/@alice:example.org">Alice</a> see "#,
            r#"<a href="https://matrix.to/#/!abc:example.org?via=example.org">#Room</a> "#,
            r#"<a href="https://matrix.to/#/%23gone:example.org">#gone:example.org</a> "#,
            r#"<a href="https://matrix.to/#/!abc:example.org/$event">message</a> "#,
            r#"<img data-mx-emoticon src="mxc://example.org/abc" alt=":wave:">"#,
        );
        let body = "@Alice see #Room :wave: again";
        let found = previous_references(html, body);
        let pairs: Vec<(&str, &str)> = found
            .iter()
            .map(|m| (m.user_id.as_str(), m.text.as_str()))
            .collect();
        assert_eq!(
            pairs,
            vec![
                ("@alice:example.org", "@Alice"),
                ("!abc:example.org", "#Room"),
                ("mxc://example.org/abc", ":wave:"),
            ]
        );
    }
    fn compose_html(body: &str, html: Option<&str>, references: &[Reference]) -> Composed {
        let source = html.map_or_else(|| escape(body).replace('\n', "<br>"), str::to_owned);
        let parts = html_parts(&source);
        let spans = locate_html(&parts, references);
        render_html(body, html.is_some(), &parts, spans, references)
    }

    #[test]
    fn composer_html_gets_its_references_outside_code() {
        let emoji = Piece::Emoji("mxc://example.org/abc".to_owned());
        let composed = compose_html(
            "@Alice <b> see `@Alice <b>` :wave:",
            Some("<strong>@Alice &lt;b&gt;</strong> see <code>@Alice &lt;b&gt;</code> :wave:"),
            &[
                reference("@Alice <b>", user("@alice:example.org")),
                reference(":wave:", emoji),
            ],
        );
        assert_eq!(composed.plain, "@Alice <b> see `@Alice <b>` :wave:");
        assert_eq!(
            composed.html.as_deref(),
            Some(concat!(
                r#"<strong><a href="https://matrix.to/#/@alice:example.org">Alice &lt;b&gt;</a></strong>"#,
                r#" see <code>@Alice &lt;b&gt;</code> "#,
                r#"<img data-mx-emoticon height="32" src="mxc://example.org/abc" alt=":wave:" title=":wave:">"#,
            ))
        );
        assert_eq!(composed.users, vec![user_id!("@alice:example.org").to_owned()]);
    }

    #[test]
    fn plain_text_needs_html_only_for_references() {
        let plain = compose_html("a < b\nc", None, &[]);
        assert_eq!(plain.plain, "a < b\nc");
        assert_eq!(plain.html, None);
        let linked = compose_html("hi @Al\nbye", None, &[reference("@Al", user("@al:example.org"))]);
        assert_eq!(
            linked.html.as_deref(),
            Some(r#"hi <a href="https://matrix.to/#/@al:example.org">Al</a><br>bye"#)
        );
        let room = compose_html("@room now", None, &[reference("@room", Piece::Everyone)]);
        assert_eq!(room.html, None);
        assert!(room.everyone);
    }

    #[test]
    fn composer_rooms_are_linked_and_written_out_in_the_plain_body() {
        let room = Piece::Room {
            link: matrix_to("#rust:matrix.org"),
            plain: "#rust:matrix.org".to_owned(),
        };
        let composed = compose_html(
            "join #Rust Lang",
            Some("<em>join</em> #Rust Lang"),
            &[reference("#Rust Lang", room)],
        );
        assert_eq!(composed.plain, "join #rust:matrix.org");
        assert_eq!(
            composed.html.as_deref(),
            Some(r#"<em>join</em> <a href="https://matrix.to/#/#rust:matrix.org">#rust:matrix.org</a>"#)
        );
    }

    #[test]
    fn splits_html_into_tags_and_text() {
        let parts = html_parts(r#"a <a href="x>y">b</a> <pre><code>c</code></pre> d < e"#);
        assert_eq!(
            parts,
            vec![
                Part::Text { text: "a ".to_owned(), open: true },
                Part::Tag(r#"<a href="x>y">"#.to_owned()),
                Part::Text { text: "b".to_owned(), open: false },
                Part::Tag("</a>".to_owned()),
                Part::Text { text: " ".to_owned(), open: true },
                Part::Tag("<pre>".to_owned()),
                Part::Tag("<code>".to_owned()),
                Part::Text { text: "c".to_owned(), open: false },
                Part::Tag("</code>".to_owned()),
                Part::Tag("</pre>".to_owned()),
                Part::Text { text: " d ".to_owned(), open: true },
                Part::Text { text: "< e".to_owned(), open: true },
            ]
        );
    }

    #[test]
    fn cute_events_read_as_actions() {
        assert_eq!(cute_event_text("hug"), Some("hugs you 🤗"));
        assert_eq!(cute_event_text("unknown"), None);
        let sent = cute_event(CuteEvent::GooglyEyes);
        assert_eq!(sent.msgtype.msgtype(), CUTE_EVENT);
        assert_eq!(sent.msgtype.body(), "👀");
        assert_eq!(
            sent.msgtype.data().get("cute_type").and_then(|v| v.as_str()),
            Some("googly_eyes")
        );
    }
}
