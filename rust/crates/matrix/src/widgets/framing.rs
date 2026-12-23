//! Whether a widget's page lets the app show it in a frame. Many web pages refuse to be shown
//! inside another site's page (`X-Frame-Options`, or `frame-ancestors` in their
//! Content-Security-Policy), and a widget that is an ordinary site may be one of them: asked before
//! the page opens, so the app can say so, and offer the browser, instead of showing the web view's
//! own error page.
//!
//! Decided as browsers decide (HTML's "check a navigation response's adherence to
//! `X-Frame-Options`", CSP 3's `frame-ancestors`), and leniently: whatever can't be told (the site
//! out of reach, a source this doesn't read) counts as allowed, and the frame shows what happens.

use std::{collections::HashSet, sync::OnceLock, time::Duration};

use reqwest::{
    Url,
    header::{CONTENT_SECURITY_POLICY, HeaderMap, X_FRAME_OPTIONS},
};

/// Its own client: no cookies, and quick to give up (the integration manager's calls use it too).
pub(super) fn client() -> &'static reqwest::Client {
    static CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(8))
            .build()
            .unwrap_or_default()
    })
}

/// Whether the page at `url` may be shown in a frame of the page at `parent` (the app's host
/// page). Its body isn't read.
pub async fn allowed(url: &str, parent: &str) -> bool {
    let Ok(parent) = Url::parse(parent) else {
        return true;
    };
    match client().get(url).header("Accept", "text/html").send().await {
        // Where it ended up, after any redirects, is the page the frame would show.
        Ok(response) => allowed_by(response.headers(), response.url(), &parent),
        Err(_) => true,
    }
}

/// What the page's response headers say: `frame-ancestors` if a policy has it (then
/// `X-Frame-Options` doesn't count), else `X-Frame-Options`.
fn allowed_by(headers: &HeaderMap, page: &Url, parent: &Url) -> bool {
    let policies: Vec<Vec<String>> = headers
        .get_all(CONTENT_SECURITY_POLICY)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(','))
        .filter_map(frame_ancestors)
        .collect();
    if !policies.is_empty() {
        // Every policy must allow it.
        return policies.iter().all(|sources| {
            // 'none' alone (or nothing) allows no frame; next to other sources it's ignored.
            sources.iter().filter(|source| *source != "'none'").any(|source| matches(source, page, parent))
        });
    }
    x_frame_options_allow(headers, page, parent)
}

/// A policy's `frame-ancestors` sources (lowercase), if it has the directive.
fn frame_ancestors(policy: &str) -> Option<Vec<String>> {
    policy.split(';').find_map(|directive| {
        let mut tokens = directive.split_ascii_whitespace();
        let name = tokens.next()?;
        name.eq_ignore_ascii_case("frame-ancestors")
            .then(|| tokens.map(str::to_ascii_lowercase).collect())
    })
}

/// Whether a `frame-ancestors` source allows `parent`. Paths and ports aren't compared (leniently).
fn matches(source: &str, page: &Url, parent: &Url) -> bool {
    let scheme = parent.scheme();
    // A scheme the source names: http also lets https through.
    let scheme_allows = |wanted: &str| wanted == scheme || (wanted == "http" && scheme == "https");
    match source {
        "*" => matches!(scheme, "http" | "https") || scheme == page.scheme(),
        "'self'" => page.origin() == parent.origin(),
        // Other keywords, nonces and hashes mean nothing here.
        _ if source.starts_with('\'') => false,
        _ if source.ends_with(':') && !source.contains('/') => scheme_allows(&source[..source.len() - 1]),
        _ => {
            let (wanted, rest) = source.split_once("://").unwrap_or((page.scheme(), source));
            let host = rest.split(['/', ':']).next().unwrap_or_default();
            let Some(parent_host) = parent.host_str() else {
                return false;
            };
            let host_allows = match host.strip_prefix("*.") {
                Some(suffix) => parent_host.len() > suffix.len() + 1 && parent_host.ends_with(&format!(".{suffix}")),
                None => host == "*" || host.eq_ignore_ascii_case(parent_host),
            };
            scheme_allows(wanted) && host_allows
        }
    }
}

/// HTML's rules for `X-Frame-Options`.
fn x_frame_options_allow(headers: &HeaderMap, page: &Url, parent: &Url) -> bool {
    let values: HashSet<String> = headers
        .get_all(X_FRAME_OPTIONS)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(','))
        .map(|value| value.trim().to_ascii_lowercase())
        .filter(|value| !value.is_empty())
        .collect();
    if values.len() > 1 {
        // Conflicting values refuse; several unknown ones don't.
        return !values.iter().any(|value| matches!(value.as_str(), "deny" | "allowall" | "sameorigin"));
    }
    if values.contains("deny") {
        return false;
    }
    if values.contains("sameorigin") {
        return page.origin() == parent.origin();
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    const ANDROID: &str = "https://appassets.androidplatform.net/widget/host.html";
    const DESKTOP: &str = "http://127.0.0.1:52011/widget/host.html";

    fn check(headers: &[(&'static str, &str)], parent: &str) -> bool {
        let mut map = HeaderMap::new();
        for (name, value) in headers {
            map.append(*name, value.parse().unwrap());
        }
        allowed_by(&map, &Url::parse("https://pad.example.org/p/notes").unwrap(), &Url::parse(parent).unwrap())
    }

    #[test]
    fn x_frame_options() {
        assert!(check(&[], ANDROID));
        assert!(!check(&[("x-frame-options", "DENY")], ANDROID));
        assert!(!check(&[("x-frame-options", "sameorigin")], DESKTOP));
        // ALLOW-FROM is obsolete: browsers ignore it.
        assert!(check(&[("x-frame-options", "ALLOW-FROM https://example.org/")], ANDROID));
        assert!(!check(&[("x-frame-options", "deny, sameorigin")], ANDROID));
        assert!(!check(&[("x-frame-options", "deny"), ("x-frame-options", "allowall")], ANDROID));
    }

    #[test]
    fn frame_ancestors_rules() {
        let csp = |value: &str| check(&[("content-security-policy", value)], ANDROID);
        assert!(!csp("default-src 'self'; frame-ancestors 'none'"));
        assert!(!csp("frame-ancestors"));
        assert!(!csp("frame-ancestors 'self'"));
        assert!(!csp("frame-ancestors 'self' https://*.example.org"));
        assert!(csp("frame-ancestors *"));
        assert!(csp("frame-ancestors 'none' *"));
        assert!(csp("frame-ancestors https:"));
        assert!(csp("frame-ancestors https://*.androidplatform.net"));
        assert!(csp("script-src 'self'"));
        // https: isn't http (the desktop's host page).
        assert!(!check(&[("content-security-policy", "frame-ancestors https:")], DESKTOP));
        assert!(check(&[("content-security-policy", "frame-ancestors http:")], DESKTOP));
        assert!(check(&[("content-security-policy", "frame-ancestors http://127.0.0.1:*")], DESKTOP));
    }

    #[test]
    fn frame_ancestors_overrules_x_frame_options() {
        assert!(check(&[("content-security-policy", "frame-ancestors *"), ("x-frame-options", "DENY")], ANDROID));
        assert!(!check(&[("content-security-policy", "script-src 'self'"), ("x-frame-options", "DENY")], ANDROID));
        // Every policy must allow it.
        assert!(!check(&[("content-security-policy", "frame-ancestors *, frame-ancestors 'none'")], ANDROID));
    }
}
