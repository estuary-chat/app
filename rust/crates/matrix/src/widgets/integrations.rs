//! Element's integration manager (scalar.vector.im): the widgets it hosts (its Etherpad and the
//! like) work only with a token for the user there, which Element adds to their address
//! (`scalar_token`). Estuary gets one only for such a widget, and only once the user has agreed:
//! an OpenID token from the homeserver (proving the user's Matrix ID) is exchanged for it at the
//! manager, whose terms are accepted if it asks (the integration manager API: register, account,
//! terms). Tokens are kept in memory for the session, never logged.

use std::{
    collections::HashMap,
    sync::{LazyLock, Mutex, PoisonError},
};

use matrix_sdk::ruma::api::client::account::request_openid_token;
use reqwest::{StatusCode, Url};
use serde_json::{Value, json};

use estuary_base::error::CoreError;

/// The managers Element knows, by host, and the paths of the widgets it signs the user in for
/// (its `integrations_widgets_urls`).
const MANAGERS: &[&str] = &["scalar.vector.im", "scalar-staging.vector.im"];
const WIDGET_PATHS: &[&str] = &["/api/", "/_matrix/integrations/v1/"];

/// Tokens by user and manager.
static TOKENS: LazyLock<Mutex<HashMap<(String, String), String>>> = LazyLock::new(Default::default);

/// The manager (its host) whose widget `url` is, if it's one of Element's.
pub(super) fn manager_of(url: &str) -> Option<String> {
    let url = Url::parse(url).ok()?;
    let host = url.host_str()?;
    (url.scheme() == "https" && MANAGERS.contains(&host) && WIDGET_PATHS.iter().any(|path| url.path().starts_with(path)))
        .then(|| host.to_owned())
}

pub(super) fn token(user: &str, manager: &str) -> Option<String> {
    TOKENS.lock().unwrap_or_else(PoisonError::into_inner).get(&(user.to_owned(), manager.to_owned())).cloned()
}

fn base(manager: &str) -> Result<String, CoreError> {
    if !MANAGERS.contains(&manager) {
        return Err(CoreError::invalid_argument("not an integration manager Estuary knows"));
    }
    Ok(format!("https://{manager}/_matrix/integrations/v1"))
}

fn failed(what: &str, error: impl std::fmt::Display) -> CoreError {
    CoreError::network(format!("integration manager: {what}: {error}"))
}

/// A request with a JSON body (the workspace's reqwest has no `json` feature).
fn with_json(request: reqwest::RequestBuilder, body: &Value) -> reqwest::RequestBuilder {
    request.header(reqwest::header::CONTENT_TYPE, "application/json").body(body.to_string())
}

async fn json_of(response: reqwest::Response, what: &str) -> Result<Value, CoreError> {
    let bytes = response.bytes().await.map_err(|e| failed(what, e))?;
    serde_json::from_slice(&bytes).map_err(|e| failed(what, e))
}

/// The manager's policies, to show before signing in: (name, address). Public, no sign-in needed.
pub(super) async fn policies(manager: &str) -> Result<Vec<(String, String)>, CoreError> {
    let response = super::framing::client()
        .get(format!("{}/terms", base(manager)?))
        .send()
        .await
        .map_err(|e| failed("terms", e))?;
    let terms = json_of(response, "terms").await?;
    Ok(read_policies(&terms))
}

/// Each policy's name and address, in English if it has it.
fn read_policies(terms: &Value) -> Vec<(String, String)> {
    let Some(policies) = terms.get("policies").and_then(Value::as_object) else {
        return Vec::new();
    };
    let mut found: Vec<(String, String)> = policies
        .values()
        .filter_map(|policy| {
            let text = policy.get("en").or_else(|| policy.as_object()?.values().find(|v| v.is_object()))?;
            Some((text.get("name")?.as_str()?.to_owned(), text.get("url")?.as_str()?.to_owned()))
        })
        .collect();
    found.sort();
    found
}

/// Signs `user` in at `manager`, accepting the policies at `accepted` (addresses) if it asks.
pub(super) async fn sign_in(client: &matrix_sdk::Client, manager: &str, accepted: &[String]) -> Result<(), CoreError> {
    let base = base(manager)?;
    let user = client.user_id().ok_or_else(|| CoreError::not_signed_in("not signed in"))?.to_owned();
    let openid = client
        .send(request_openid_token::v3::Request::new(user.clone()))
        .await
        .map_err(|e| failed("identity token", e))?;
    let http = super::framing::client();
    let identity = json!({
        "access_token": openid.access_token,
        "token_type": openid.token_type.to_string(),
        "matrix_server_name": openid.matrix_server_name.to_string(),
        "expires_in": openid.expires_in.as_secs(),
    });
    let response = with_json(http.post(format!("{base}/account/register")), &identity)
        .send()
        .await
        .and_then(reqwest::Response::error_for_status)
        .map_err(|e| failed("sign-in", e))?;
    let registered = json_of(response, "sign-in").await?;
    let token = registered
        .get("token")
        .and_then(Value::as_str)
        .ok_or_else(|| failed("sign-in", "no token in its answer"))?
        .to_owned();
    // Its terms, if it asks for them to be accepted first.
    let account = http.get(format!("{base}/account")).bearer_auth(&token).send().await.map_err(|e| failed("account", e))?;
    if account.status() == StatusCode::FORBIDDEN {
        let errcode = json_of(account, "account").await.ok().and_then(|v| v.get("errcode").and_then(Value::as_str).map(str::to_owned));
        if errcode.as_deref() != Some("M_TERMS_NOT_SIGNED") {
            return Err(failed("account", errcode.unwrap_or_else(|| "refused".into())));
        }
        with_json(http.post(format!("{base}/terms")).bearer_auth(&token), &json!({ "user_accepts": accepted }))
            .send()
            .await
            .and_then(reqwest::Response::error_for_status)
            .map_err(|e| failed("terms", e))?;
    }
    TOKENS
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .insert((user.to_string(), manager.to_owned()), token);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn knows_elements_widgets_only() {
        assert_eq!(manager_of("https://scalar.vector.im/api/widgets/etherpad.html?padName=x").as_deref(), Some("scalar.vector.im"));
        assert_eq!(manager_of("https://scalar.vector.im/_matrix/integrations/v1/widgets/x").as_deref(), Some("scalar.vector.im"));
        assert_eq!(manager_of("https://scalar.vector.im/elsewhere"), None);
        assert_eq!(manager_of("http://scalar.vector.im/api/x"), None);
        assert_eq!(manager_of("https://scalar.vector.im.evil.example/api/x"), None);
        assert_eq!(manager_of("https://nordeck.github.io/matrix-neoboard/"), None);
    }

    #[test]
    fn reads_the_policies() {
        let terms = json!({ "policies": { "privacy_notice": { "version": "1",
            "en": { "name": "Privacy Notice", "url": "https://vector.im/integration-manager-privacy-notice-1" } } } });
        assert_eq!(
            read_policies(&terms),
            vec![("Privacy Notice".to_owned(), "https://vector.im/integration-manager-privacy-notice-1".to_owned())]
        );
        assert!(read_policies(&json!({})).is_empty());
    }
}
