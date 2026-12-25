//! What Estuary asks its own project's pages: the widgets the site offers, when the user looks for
//! one to add, and whether a newer version is out, when they said it may.

use std::{sync::OnceLock, time::Duration};

use reqwest::Url;
use serde::Deserialize;

use crate::{
    api::types::{GalleryGroup, GalleryWidget},
    error::CoreError,
};

/// The site's list of widgets (made from its own `widgets/catalog.ts`).
const WIDGETS_URL: &str = "https://estuary.devs.surf/widgets.json";
/// The app's releases, newest first.
const RELEASES_URL: &str = "https://api.github.com/repos/estuary-chat/app/releases?per_page=10";
/// Neither is ever near this big.
const MAX_BYTES: usize = 2 * 1024 * 1024;

/// Its own client: no cookies, and nothing about the device in its name.
fn client() -> &'static reqwest::Client {
    static CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .user_agent("Estuary")
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(20))
            .build()
            .unwrap_or_default()
    })
}

async fn get(url: &str) -> Result<Vec<u8>, CoreError> {
    let failed = |e: reqwest::Error| CoreError::network(e.without_url().to_string());
    let mut response = client()
        .get(url)
        .header(reqwest::header::ACCEPT, "application/json")
        .send()
        .await
        .and_then(reqwest::Response::error_for_status)
        .map_err(failed)?;
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(failed)? {
        body.extend_from_slice(&chunk);
        if body.len() > MAX_BYTES {
            return Err(CoreError::network("the answer is too big"));
        }
    }
    Ok(body)
}

/// The widgets the site offers, in its groups.
pub async fn widgets() -> Result<Vec<GalleryGroup>, CoreError> {
    parse_widgets(&get(WIDGETS_URL).await?)
}

fn parse_widgets(json: &[u8]) -> Result<Vec<GalleryGroup>, CoreError> {
    #[derive(Deserialize)]
    struct List {
        groups: Vec<Group>,
    }
    #[derive(Deserialize)]
    struct Group {
        title: String,
        // One this version can't read doesn't hide the others.
        widgets: Vec<serde_json::Value>,
    }
    #[derive(Deserialize)]
    struct Widget {
        name: String,
        title: String,
        #[serde(default)]
        about: String,
        players: Option<String>,
        icon: Option<String>,
        address: String,
        page: Option<String>,
    }
    let list: List = serde_json::from_slice(json)
        .map_err(|_| CoreError::network("the list of widgets can't be read"))?;
    let https = |url: &str| Url::parse(url).is_ok_and(|url| url.scheme() == "https");
    Ok(list
        .groups
        .into_iter()
        .map(|group| GalleryGroup {
            title: group.title,
            widgets: group
                .widgets
                .into_iter()
                .filter_map(|widget| serde_json::from_value::<Widget>(widget).ok())
                .filter(|widget| https(&widget.address) && !widget.title.trim().is_empty())
                .map(|widget| GalleryWidget {
                    name: widget.name,
                    title: widget.title,
                    about: widget.about,
                    players: widget.players,
                    icon: widget.icon,
                    page: widget.page.filter(|page| https(page)),
                    address: widget.address,
                })
                .collect(),
        })
        .filter(|group: &GalleryGroup| !group.widgets.is_empty())
        .collect())
}

/// The newest version there is for this system, if it's newer than `current`. A release goes out
/// with whatever was ready, so one without a file for this system isn't news here.
pub async fn newer_version(current: &str) -> Result<Option<String>, CoreError> {
    let newest = newest_version(&get(RELEASES_URL).await?, files())?;
    Ok(newest.filter(|version| is_newer(version, current)))
}

/// How this system's files end (as `.github/workflows/release.yml` names them).
const fn files() -> &'static [&'static str] {
    if cfg!(target_os = "android") {
        &[".apk"]
    } else if cfg!(all(windows, target_arch = "aarch64")) {
        &["-arm64.msi", "-arm64.exe"]
    } else if cfg!(windows) {
        &["-x64.msi", "-x64.exe"]
    } else if cfg!(target_os = "macos") {
        &["-macos-arm64.dmg"]
    } else if cfg!(target_arch = "aarch64") {
        &["_arm64.deb", ".aarch64.rpm", "-aarch64.AppImage"]
    } else {
        &["_amd64.deb", ".x86_64.rpm", "-x86_64.AppImage"]
    }
}

fn newest_version(json: &[u8], files: &[&str]) -> Result<Option<String>, CoreError> {
    #[derive(Deserialize)]
    struct Release {
        tag_name: String,
        #[serde(default)]
        draft: bool,
        #[serde(default)]
        prerelease: bool,
        #[serde(default)]
        assets: Vec<Asset>,
    }
    #[derive(Deserialize)]
    struct Asset {
        name: String,
    }
    let releases: Vec<Release> = serde_json::from_slice(json)
        .map_err(|_| CoreError::network("the list of versions can't be read"))?;
    Ok(releases
        .into_iter()
        .filter(|release| !release.draft && !release.prerelease)
        .filter(|release| {
            release
                .assets
                .iter()
                .any(|asset| files.iter().any(|end| asset.name.ends_with(end)))
        })
        .map(|release| release.tag_name.trim_start_matches('v').to_owned())
        .filter(|version| numbers(version).is_some())
        .max_by_key(|version| numbers(version)))
}

/// `0.10.1` as numbers, to compare (`0.10` is newer than `0.9`).
fn numbers(version: &str) -> Option<[u32; 3]> {
    let mut parts = version.split('.').map(|part| part.parse().ok());
    let numbers = [
        parts.next()??,
        parts.next().unwrap_or(Some(0))?,
        parts.next().unwrap_or(Some(0))?,
    ];
    parts.next().is_none().then_some(numbers)
}

fn is_newer(version: &str, current: &str) -> bool {
    match (numbers(version), numbers(current)) {
        (Some(version), Some(current)) => version > current,
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compares_versions_by_number() {
        assert!(is_newer("0.10.0", "0.9.0"));
        assert!(is_newer("0.10.1", "0.10.0"));
        assert!(is_newer("1.0", "0.99.9"));
        assert!(!is_newer("0.9.0", "0.10.0"));
        assert!(!is_newer("0.10.0", "0.10.0"));
        assert!(!is_newer("nightly", "0.10.0"));
        assert!(!is_newer("0.11.0", ""));
    }

    #[test]
    fn finds_the_newest_release_with_a_file_for_this_system() {
        let json = br#"[
            {"tag_name":"v0.12.0","draft":true,"assets":[{"name":"Estuary-0.12.0-x64.msi"}]},
            {"tag_name":"v0.11.1","prerelease":true,"assets":[{"name":"Estuary-0.11.1-x64.msi"}]},
            {"tag_name":"v0.11.0","assets":[{"name":"Estuary-0.11.0.apk"}]},
            {"tag_name":"v0.10.0","assets":[{"name":"Estuary-0.10.0-x64.msi"},{"name":"Estuary-0.10.0.apk"}]},
            {"tag_name":"v0.9.0","assets":[{"name":"Estuary-0.9.0-x64.msi"}]}
        ]"#;
        let newest = |files| newest_version(json, files).unwrap();
        assert_eq!(newest(&["-x64.msi"]).as_deref(), Some("0.10.0"));
        assert_eq!(newest(&[".apk"]).as_deref(), Some("0.11.0"));
        assert_eq!(newest(&["-macos-arm64.dmg"]), None);
        assert!(newest_version(b"{}", files()).is_err());
    }

    #[test]
    fn reads_the_widgets_it_can() {
        let json = br#"{"groups":[
            {"title":"Games","widgets":[
                {"name":"ludo","title":"Ludo","about":"Race home.","players":"2 to 6 players","icon":"M0 0z",
                 "address":"https://estuary.devs.surf/widgets/ludo#?user=$matrix_user_id","page":"https://estuary.devs.surf/widgets/ludo?try","new":1},
                {"name":"later","title":"Of another shape"},
                {"name":"plain","title":"Not secure","address":"http://example.org"}
            ]},
            {"title":"Empty","widgets":[]}
        ]}"#;
        let groups = parse_widgets(json).unwrap();
        assert_eq!(groups.len(), 1);
        assert_eq!(groups[0].widgets.len(), 1);
        let ludo = &groups[0].widgets[0];
        assert_eq!(ludo.title, "Ludo");
        assert_eq!(ludo.players.as_deref(), Some("2 to 6 players"));
        assert!(ludo.address.ends_with("$matrix_user_id"));
        assert!(parse_widgets(b"<html>").is_err());
    }
}
