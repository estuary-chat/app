//! Link previews made on the device, for the links the user sends where the network expects the
//! sender to attach one (WhatsApp): the page's Open Graph title, description and site name.
//! Only fetched for the user's own outgoing links, never for received ones (that would tell the
//! sender's server when the user read the message).

use std::{
    sync::atomic::{AtomicBool, Ordering},
    time::Duration,
};

/// Whether previews are attached to links the user sends (an app setting, on by default).
static SEND_PREVIEWS: AtomicBool = AtomicBool::new(true);

/// Whether previews are attached to links the user sends.
pub fn sending_previews() -> bool {
    SEND_PREVIEWS.load(Ordering::Relaxed)
}

/// Turns previews of links the user sends on or off (they're then sent without one).
pub fn set_sending_previews(enabled: bool) {
    SEND_PREVIEWS.store(enabled, Ordering::Relaxed);
}

/// A web page's preview.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct PagePreview {
    pub url: String,
    pub title: Option<String>,
    pub description: Option<String>,
    pub site_name: Option<String>,
}

/// Pages are read up to this size (titles and meta tags are near the top).
const MAX_BYTES: usize = 512 * 1024;
/// Bigger pages aren't fetched at all.
const MAX_PAGE_BYTES: u64 = 8 * 1024 * 1024;

/// The first web link in `text`, if any.
pub fn first_link(text: &str) -> Option<&str> {
    text.split(|c: char| c.is_whitespace() || c == '<' || c == '>' || c == '"')
        .find(|word| word.starts_with("https://") || word.starts_with("http://"))
        .map(|word| word.trim_end_matches(['.', ',', ';', ':', '!', '?', ')', ']', '}', '\'']))
        .filter(|link| link.len() > "https://".len())
}

/// Fetches `url` and reads its preview; `None` if it isn't an HTML page or has no title.
pub async fn fetch(client: &reqwest::Client, url: &str) -> Option<PagePreview> {
    let response = client
        .get(url)
        .timeout(Duration::from_secs(5))
        .header("Accept", "text/html")
        .send()
        .await
        .ok()?
        .error_for_status()
        .ok()?;
    let html_page = response
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.contains("html"));
    if !html_page {
        return None;
    }
    if response
        .content_length()
        .is_some_and(|n| n > MAX_PAGE_BYTES)
    {
        return None;
    }
    // Read only as far as is used: a page without a Content-Length (chunked) could otherwise be
    // read whole, however big. The rest isn't downloaded.
    let mut response = response;
    let mut body = Vec::new();
    while body.len() < MAX_BYTES {
        match response.chunk().await {
            Ok(Some(chunk)) => body.extend_from_slice(&chunk),
            Ok(None) => break,
            Err(_) if !body.is_empty() => break,
            Err(_) => return None,
        }
    }
    parse(
        url,
        &String::from_utf8_lossy(&body[..body.len().min(MAX_BYTES)]),
    )
}

/// Reads the Open Graph tags (falling back to `<title>` and the description meta tag).
pub fn parse(url: &str, html: &str) -> Option<PagePreview> {
    let head = &html[..html.find("</head>").unwrap_or(html.len())];
    let mut preview = PagePreview {
        url: url.to_owned(),
        ..Default::default()
    };
    let mut plain_description = None;
    for tag in head
        .split('<')
        .filter(|t| t.get(..5).is_some_and(|p| p.eq_ignore_ascii_case("meta ")))
    {
        let key = attribute(tag, "property").or_else(|| attribute(tag, "name"));
        let Some(content) = attribute(tag, "content") else {
            continue;
        };
        match key.map(|k| k.to_ascii_lowercase()).as_deref() {
            Some("og:title") => preview.title = Some(content),
            Some("og:description") => preview.description = Some(content),
            Some("og:site_name") => preview.site_name = Some(content),
            Some("description") => plain_description = Some(content),
            _ => {}
        }
    }
    if preview.title.is_none() {
        let lower = head.to_ascii_lowercase();
        if let Some(start) = lower.find("<title")
            && let Some(open_end) = lower[start..].find('>')
            && let Some(end) = lower[start..].find("</title>")
        {
            let text = &head[start + open_end + 1..start + end];
            preview.title = Some(decode(text.trim())).filter(|t| !t.is_empty());
        }
    }
    preview.description = preview.description.or(plain_description);
    let clip = |s: String, max: usize| -> String {
        if s.chars().count() > max {
            s.chars().take(max).collect::<String>() + "…"
        } else {
            s
        }
    };
    preview.title = preview.title.map(|t| clip(t, 200));
    preview.description = preview.description.map(|d| clip(d, 300));
    preview.title.is_some().then_some(preview)
}

/// The value of attribute `name` in the inside of a tag (`meta property="…" content="…"`).
fn attribute(tag: &str, name: &str) -> Option<String> {
    let lower = tag.to_ascii_lowercase();
    let mut from = 0;
    while let Some(found) = lower[from..].find(name) {
        let at = from + found;
        from = at + name.len();
        let before_ok = at == 0 || lower.as_bytes()[at - 1].is_ascii_whitespace();
        let rest = lower[from..].trim_start();
        if !before_ok || !rest.starts_with('=') {
            continue;
        }
        let value_start = tag.len() - rest.len() + 1;
        let value = tag[value_start..].trim_start();
        let (quote, value) = match value.chars().next() {
            Some(q @ ('"' | '\'')) => (q, &value[1..]),
            _ => (' ', value),
        };
        let end = value.find(quote).unwrap_or(value.len());
        let decoded = decode(value[..end].trim());
        return Some(decoded).filter(|v| !v.is_empty());
    }
    None
}

/// The common HTML entities.
fn decode(text: &str) -> String {
    text.replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finds_links() {
        assert_eq!(
            first_link("see https://example.org/a."),
            Some("https://example.org/a")
        );
        assert_eq!(first_link("no link"), None);
    }

    #[test]
    fn reads_open_graph_then_title() {
        let page = r#"<html><head><title>Fallback</title>
            <meta property="og:title" content="Tom &amp; Jerry">
            <meta name="description" content='A cat, a mouse'>
            <meta property="og:site_name" content="Cartoons"></head><body>x</body></html>"#;
        let preview = parse("https://e.org", page).unwrap();
        assert_eq!(preview.title.as_deref(), Some("Tom & Jerry"));
        assert_eq!(preview.description.as_deref(), Some("A cat, a mouse"));
        assert_eq!(preview.site_name.as_deref(), Some("Cartoons"));
        let plain = parse(
            "https://e.org",
            "<head><title> Just a title </title></head>",
        )
        .unwrap();
        assert_eq!(plain.title.as_deref(), Some("Just a title"));
        assert!(parse("https://e.org", "<p>nothing</p>").is_none());
    }
}
