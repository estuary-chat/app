//! Takes what could tell who's who out of a log before the user sends it with a bug report: names
//! and addresses of people and chats, message ids, phone numbers, web and IP addresses, the
//! user's folder name. Each becomes a label ("[person 2]"), the same one every time, so the log
//! still says what happened to what.

use std::collections::HashMap;

/// A name the app knows, with what to call it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Known {
    pub name: String,
    pub kind: &'static str,
}

/// Names shorter than this stay: they'd match inside ordinary text.
const SHORTEST_NAME: usize = 3;

/// Names that say nothing about anyone, and are all over a log.
const EVERYDAY: [&str; 8] = [
    "error", "warn", "info", "matrix", "whatsapp", "estuary", "element", "message",
];

/// Letters that end a web address, besides white space.
const AFTER_URL: [char; 7] = ['"', '<', '>', '`', '|', '\\', '^'];

#[derive(Default)]
struct Labels {
    seen: HashMap<(&'static str, String), usize>,
    count: HashMap<&'static str, usize>,
}

impl Labels {
    fn of(&mut self, kind: &'static str, value: &str) -> String {
        let number = *self
            .seen
            .entry((kind, value.to_lowercase()))
            .or_insert_with(|| {
                let count = self.count.entry(kind).or_default();
                *count += 1;
                *count
            });
        format!("[{kind} {number}]")
    }
}

/// `text` without anything personal this knows how to find. `known`: names to look for (the
/// accounts', the chats').
pub fn redact(text: &str, known: &[Known]) -> String {
    let mut labels = Labels::default();
    let text = without_names(text, known, &mut labels);
    let mut out = String::with_capacity(text.len());
    let mut rest = text.as_str();
    // Whether the character before `rest` is part of a word: then nothing starts here.
    let mut in_word = false;
    while let Some(first) = rest.chars().next() {
        if !in_word && let Some((kind, len)) = personal(rest) {
            out.push_str(&labels.of(kind, &rest[..len]));
            rest = &rest[len..];
            in_word = false;
            continue;
        }
        if let Some(len) = home_prefix(rest) {
            out.push_str(&rest[..len]);
            rest = &rest[len..];
            let end = rest
                .find(['\\', '/', '"', '\n'])
                .unwrap_or_else(|| rest.find(char::is_whitespace).unwrap_or(rest.len()));
            if end > 0 {
                out.push_str("[user]");
            }
            rest = &rest[end..];
            in_word = false;
            continue;
        }
        out.push(first);
        rest = &rest[first.len_utf8()..];
        in_word = first.is_alphanumeric() || first == '_';
    }
    out
}

fn without_names(text: &str, known: &[Known], labels: &mut Labels) -> String {
    let mut names: Vec<&Known> = known
        .iter()
        .filter(|k| {
            k.name.trim().chars().count() >= SHORTEST_NAME
                && !EVERYDAY.contains(&k.name.trim().to_lowercase().as_str())
        })
        .collect();
    // "Asha Rao" before "Asha".
    names.sort_by_key(|k| std::cmp::Reverse(k.name.len()));
    let mut text = text.to_owned();
    for known in names {
        let name = known.name.trim();
        if !text.contains(name) {
            continue;
        }
        let label = labels.of(known.kind, name);
        let mut out = String::with_capacity(text.len());
        let mut rest = text.as_str();
        while let Some(at) = rest.find(name) {
            let (before, after) = (&rest[..at], &rest[at + name.len()..]);
            out.push_str(before);
            let whole = !out.chars().next_back().is_some_and(char::is_alphanumeric)
                && !after.chars().next().is_some_and(char::is_alphanumeric);
            out.push_str(if whole { &label } else { name });
            rest = after;
        }
        out.push_str(rest);
        text = out;
    }
    text
}

/// What personal thing `text` starts with, if any, and how long it is.
fn personal(text: &str) -> Option<(&'static str, usize)> {
    url(text)
        .or_else(|| matrix_id(text))
        .or_else(|| at_address(text))
        .or_else(|| ip_address(text))
        .or_else(|| opaque(text))
}

fn run(text: &str, accept: impl Fn(char) -> bool) -> usize {
    text.find(|c| !accept(c)).unwrap_or(text.len())
}

fn url(text: &str) -> Option<(&'static str, usize)> {
    let schemes = [
        "https://",
        "http://",
        "wss://",
        "ws://",
        "mxc://",
        "content://",
        "file://",
        "matrix:",
        "mailto:",
        "tel:",
        "geo:",
    ];
    if !schemes.iter().any(|scheme| text.starts_with(scheme)) {
        return None;
    }
    let whole = &text[..run(text, |c| !c.is_whitespace() && !AFTER_URL.contains(&c))];
    Some((
        "web address",
        whole
            .trim_end_matches(['.', ',', ';', ':', ')', ']', '}', '\''])
            .len(),
    ))
}

/// `@person:server`, `#chat:server`, `!chat:server` (or without a server) and `$message`.
fn matrix_id(text: &str) -> Option<(&'static str, usize)> {
    let sigil = text.chars().next()?;
    let body = &text[1..];
    let local = run(body, |c| {
        c.is_alphanumeric() || matches!(c, '.' | '_' | '=' | '-' | '/' | '+')
    });
    let server = body[local..].strip_prefix(':').map(|server| {
        let host = run(server, |c| {
            c.is_ascii_alphanumeric() || matches!(c, '.' | '-')
        });
        let host = server[..host].trim_end_matches(['.', '-']).len();
        let port = server[host..]
            .strip_prefix(':')
            .map_or(0, |port| run(port, |c| c.is_ascii_digit()));
        host + if port > 0 { port + 1 } else { 0 }
    });
    let with_server = server
        .filter(|len| *len > 0)
        .map_or(local, |len| local + 1 + len);
    match sigil {
        '@' if local > 0 && with_server > local => Some(("person", 1 + with_server)),
        '#' if local > 0 && with_server > local => Some(("chat", 1 + with_server)),
        '!' if local >= 10 => Some(("chat", 1 + with_server)),
        '$' if local >= 20 => Some(("message", 1 + with_server)),
        _ => None,
    }
}

/// WhatsApp's `12025550123:4@s.whatsapp.net` and email addresses.
fn at_address(text: &str) -> Option<(&'static str, usize)> {
    let local = run(text, |c| {
        c.is_alphanumeric() || matches!(c, '.' | '_' | '+' | '-' | ':')
    });
    if local == 0 {
        return None;
    }
    let domain = text[local..].strip_prefix('@')?;
    let len = run(domain, |c| {
        c.is_ascii_alphanumeric() || matches!(c, '.' | '-')
    });
    let domain = domain[..len].trim_end_matches(['.', '-']);
    let kind = match domain {
        "g.us" | "newsletter" | "broadcast" => "chat",
        "s.whatsapp.net" | "c.us" | "lid" | "hosted" | "hosted.lid" | "bot" | "msgr" => "person",
        _ if domain.contains('.') => "email address",
        _ => return None,
    };
    Some((kind, local + 1 + domain.len()))
}

fn ip_address(text: &str) -> Option<(&'static str, usize)> {
    let len = run(text, |c| c.is_ascii_hexdigit() || matches!(c, ':' | '.'));
    let candidate = text[..len].trim_end_matches(['.', ':']);
    // Not the start of a longer word.
    if text[candidate.len()..]
        .chars()
        .next()
        .is_some_and(char::is_alphanumeric)
    {
        return None;
    }
    if let Ok(address) = candidate.parse::<std::net::IpAddr>() {
        // Every computer's own.
        return (!address.is_loopback() && !address.is_unspecified())
            .then_some(("IP address", candidate.len()));
    }
    candidate
        .parse::<std::net::SocketAddr>()
        .ok()
        .filter(|address| !address.ip().is_loopback())
        .map(|_| ("IP address", candidate.len()))
}

/// Phone numbers, message ids, device ids, keys: long runs of digits, or of letters with digits.
fn opaque(text: &str) -> Option<(&'static str, usize)> {
    let plus = usize::from(text.starts_with('+'));
    let len = run(&text[plus..], |c| {
        c.is_ascii_alphanumeric() || matches!(c, '_' | '-')
    });
    let word = text[plus..plus + len].trim_end_matches(['-', '_']);
    let len = plus + word.len();
    let digits = word.chars().filter(char::is_ascii_digit).count();
    let longest_number = word
        .split(|c: char| !c.is_ascii_digit())
        .map(str::len)
        .max()
        .unwrap_or(0);
    if word.chars().all(|c| c.is_ascii_digit() || c == '-') && digits >= 8 && !is_date(word) {
        return Some(("number", len));
    }
    let plain = word.chars().all(|c| c.is_ascii_alphanumeric());
    let device = word.len() == 10
        && plain
        && !word.contains(|c: char| c.is_ascii_lowercase())
        && !word.starts_with("ECONN");
    let long = word.len() >= 16 && digits > 0 && !is_date(word);
    // Keys in base64 without a digit are rare, but mix cases in every few letters.
    let mixed = word.len() >= 24
        && !word.contains('_')
        && word
            .as_bytes()
            .windows(2)
            .filter(|w| w[0].is_ascii_lowercase() && w[1].is_ascii_uppercase())
            .count()
            >= 4;
    (device || long || mixed || longest_number >= 8).then_some(("id", len))
}

/// `2026-12-25`, alone or before a time (`2026-12-25T18`).
fn is_date(word: &str) -> bool {
    let date = word.split('T').next().unwrap_or_default();
    let mut parts = date.split('-');
    let ok = |part: Option<&str>, len: usize| {
        part.is_some_and(|p| p.len() == len && p.chars().all(|c| c.is_ascii_digit()))
    };
    ok(parts.next(), 4) && ok(parts.next(), 2) && ok(parts.next(), 2) && parts.next().is_none()
}

/// How far into `text` the user's folder name starts, if it's a path to their home folder.
fn home_prefix(text: &str) -> Option<usize> {
    ["\\Users\\", "/Users/", "/home/", "\\\\Users\\\\"]
        .into_iter()
        .find(|prefix| {
            text.get(..prefix.len())
                .is_some_and(|start| start.eq_ignore_ascii_case(prefix))
        })
        .map(str::len)
}

/// The last `max` lines of a log, with lines that say the same again and again (numbers and
/// labels aside) told once.
pub fn squeeze(log: &str, max: usize) -> String {
    let mut lines: Vec<(String, &str, usize)> = Vec::new();
    for line in log.lines().filter(|line| !line.trim().is_empty()) {
        // What it says, without when.
        let said: String = line
            .split_once(' ')
            .filter(|(first, _)| {
                first.contains('T') && first.starts_with(|c: char| c.is_ascii_digit())
            })
            .map_or(line, |(_, rest)| rest)
            .chars()
            .filter(|c| !c.is_ascii_digit())
            .collect();
        match lines.last_mut() {
            Some((last, _, times)) if *last == said => *times += 1,
            _ => lines.push((said, line, 1)),
        }
    }
    let skipped = lines.len().saturating_sub(max);
    lines
        .into_iter()
        .skip(skipped)
        .map(|(_, line, times)| {
            if times > 1 {
                format!("{line}  (and {} more like it)\n", times - 1)
            } else {
                format!("{line}\n")
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn clean(text: &str) -> String {
        redact(text, &[])
    }

    #[test]
    fn takes_out_matrix_ids() {
        assert_eq!(
            clean(
                "cannot send to !AbCdEfGhIjKlMnOp:example.org for @asha.rao:example.org: timed out"
            ),
            "cannot send to [chat 1] for [person 1]: timed out"
        );
        assert_eq!(
            clean(
                "room_id=!AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcdE event=$aBcDeFgHiJkLmNoPqRsTuVwXyZ0123456789_-abcdE"
            ),
            "room_id=[chat 1] event=[message 1]"
        );
        assert_eq!(clean("alias #cats:example.org:8448."), "alias [chat 1].");
    }

    #[test]
    fn takes_out_whatsapp_ids_and_numbers() {
        assert_eq!(
            clean(
                "from 12025550123:4@s.whatsapp.net in 120363041234567890@g.us, 98765432101234@lid"
            ),
            "from [person 1] in [chat 1], [person 2]"
        );
        assert_eq!(
            clean("call to +12025550123 failed"),
            "call to [number 1] failed"
        );
        assert_eq!(
            clean("message 3EB0C7B2A9D1E5F60718 lost"),
            "message [id 1] lost"
        );
    }

    #[test]
    fn takes_out_addresses() {
        assert_eq!(
            clean(
                "GET (https://matrix.example.org/_matrix/client?x=1) from 203.0.113.7:443, mail a.b@example.com"
            ),
            "GET ([web address 1]) from [IP address 1], mail [email address 1]"
        );
        assert_eq!(
            clean("peer 2001:db8::8a2e:370:7334 left"),
            "peer [IP address 1] left"
        );
        assert_eq!(clean("on 127.0.0.1:8080"), "on 127.0.0.1:8080");
    }

    #[test]
    fn takes_out_the_users_folder() {
        assert_eq!(
            clean(r"cannot open C:\Users\Asha Rao\AppData\Local\Estuary\a.db"),
            r"cannot open C:\Users\[user]\AppData\Local\Estuary\a.db"
        );
        assert_eq!(
            clean("/home/asha/.local/share"),
            "/home/[user]/.local/share"
        );
    }

    #[test]
    fn takes_out_known_names() {
        let known = [
            Known {
                name: "Asha".into(),
                kind: "person",
            },
            Known {
                name: "Asha Rao".into(),
                kind: "person",
            },
            Known {
                name: "Error".into(),
                kind: "chat",
            },
            Known {
                name: "Hi".into(),
                kind: "chat",
            },
        ];
        assert_eq!(
            redact(
                "Error: Asha Rao left, Asha stayed, Ashanti too. High",
                &known
            ),
            "Error: [person 1] left, [person 2] stayed, Ashanti too. High"
        );
    }

    #[test]
    fn same_thing_same_label() {
        assert_eq!(
            clean("@a:x.org @b:x.org @A:x.org"),
            "[person 1] [person 2] [person 1]"
        );
    }

    #[test]
    fn keeps_what_a_developer_needs() {
        for line in [
            "2026-12-25T18:11:02.123456Z  WARN matrix_sdk_crypto::olm::group_sessions: cannot find the room key",
            "2026-12-25T18:11:02.123456Z  INFO estuary_core::api::whatsapp_sound: started after 1200 ms",
            "    at chat.estuary.ui.timeline.TimelineViewModel$markAsRead$1.invokeSuspend(TimelineViewModel.kt:812)",
            "error sending request: 502 Bad Gateway, M_UNKNOWN_TOKEN, ECONNRESET",
            r#"panicked at crates\matrix\src\timeline.rs:442:17"#,
        ] {
            assert_eq!(clean(line), line);
        }
    }

    #[test]
    fn says_repeats_once() {
        let log = "2026-12-25T18:11:02Z WARN no key for [id 1]\n2026-12-25T18:11:03Z WARN no key for [id 2]\n\n2026-12-25T18:11:04Z INFO done\n";
        assert_eq!(
            squeeze(log, 10),
            "2026-12-25T18:11:02Z WARN no key for [id 1]  (and 1 more like it)\n2026-12-25T18:11:04Z INFO done\n"
        );
        assert_eq!(squeeze(log, 1), "2026-12-25T18:11:04Z INFO done\n");
    }
}
