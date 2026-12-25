//! whatsapp-rust's HTTP client (version check, media, large history sync blobs) on reqwest, so
//! WhatsApp shares the TLS stack and Android trust store matrix-sdk already uses, instead of
//! bundling ureq.
//!
//! No request has a fixed time in total: a big file on a slow connection takes as long as it
//! takes. What ends one is standing still. A download fails when nothing arrived for a while. An
//! upload can't be watched that way (reqwest doesn't say how far it is, and its read timeout
//! starts while the body is still going out), so it gets a time that grows with its size.

use std::time::Duration;

use async_trait::async_trait;
use reqwest::{Client, Method};
use whatsapp_rust::http::{HttpClient, HttpError, HttpRequest, HttpResponse};

/// How long a download may go without a byte (also until the server answers).
const STALLED_AFTER: Duration = Duration::from_secs(60);

/// What an upload gets besides the time its bytes take: connecting and the server's answer.
const UPLOAD_BASE: Duration = Duration::from_secs(60);

/// The slowest connection an upload is waited for on, in bytes a second (128 kbit/s).
const SLOWEST_UPLOAD: u64 = 16 * 1024;

/// The most memory set aside for a body because of the size the server announces; a bigger one
/// grows as it arrives.
const MAX_RESERVED: u64 = 64 * 1024 * 1024;

pub(crate) struct ReqwestHttpClient {
    client: Client,
}

impl ReqwestHttpClient {
    pub(crate) fn new() -> Result<Self, reqwest::Error> {
        Ok(Self {
            client: Client::builder()
                .connect_timeout(Duration::from_secs(20))
                // whatsapp-rust checks where media comes from; it can't vouch for a redirect.
                .redirect(reqwest::redirect::Policy::none())
                .build()?,
        })
    }
}

#[async_trait]
impl HttpClient for ReqwestHttpClient {
    /// Must return `Ok` for any HTTP status (redirects included); whatsapp-rust inspects it itself.
    async fn execute(&self, request: HttpRequest) -> Result<HttpResponse, HttpError> {
        let method = Method::from_bytes(request.method.as_bytes()).map_err(HttpError::adapter)?;
        let mut builder = self.client.request(method, &request.url);
        for (name, value) in &request.headers {
            builder = builder.header(name, value);
        }
        let mut response = match request.body.filter(|body| !body.is_empty()) {
            Some(body) => {
                let time = upload_time(body.len());
                builder.timeout(time).body(body).send().await
            }
            None => within(builder.send()).await?,
        }
        .map_err(failed)?;
        let status_code = response.status().as_u16();
        // Straight into the one buffer whatsapp-rust takes: files are megabytes, and collecting
        // the body first would hold it twice.
        let announced = response.content_length().unwrap_or(0).min(MAX_RESERVED);
        let mut body = Vec::with_capacity(usize::try_from(announced).unwrap_or(0));
        while let Some(chunk) = within(response.chunk()).await?.map_err(failed)? {
            body.extend_from_slice(&chunk);
        }
        Ok(HttpResponse::new(status_code, body))
    }
}

/// `step` of a transfer, unless it stands still.
async fn within<T>(step: impl Future<Output = T>) -> Result<T, HttpError> {
    tokio::time::timeout(STALLED_AFTER, step)
        .await
        .map_err(HttpError::timeout)
}

/// How long uploading `bytes` may take.
fn upload_time(bytes: usize) -> Duration {
    let bytes = u64::try_from(bytes).unwrap_or(u64::MAX);
    UPLOAD_BASE + Duration::from_secs(bytes / SLOWEST_UPLOAD)
}

/// A reqwest failure as whatsapp-rust's error (timeouts kept apart: it retries those).
fn failed(error: reqwest::Error) -> HttpError {
    if error.is_timeout() {
        HttpError::timeout(error)
    } else {
        HttpError::adapter(error)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn big_uploads_get_longer() {
        assert_eq!(upload_time(10), UPLOAD_BASE);
        // 100 MiB, which 300 seconds in all cut off below 350 kB/s.
        assert_eq!(
            upload_time(100 * 1024 * 1024),
            UPLOAD_BASE + Duration::from_secs(6400)
        );
    }
}
