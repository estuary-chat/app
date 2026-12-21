//! Files that expired on WhatsApp's servers (they keep them for a few weeks): the sender's
//! phone is asked to upload them again (whatsapp-rust's media reupload, as WhatsApp's own apps
//! do), and they are downloaded from there.

use whatsapp_rust::{
    Client, MediaReuploadRequest, MediaRetryResult,
    download::{DownloadLimits, DownloadParams, Downloadable},
};

use super::{WhatsAppNetwork, extras::message_ref};
use estuary_base::error::CoreError;
use tracing::info;

impl WhatsAppNetwork {
    /// Downloads the file of message `id` of `chat` (`media`, from its stored message) from where
    /// its sender's phone uploaded it again: earlier, or now (asked to). `Ok(None)`: their phone
    /// doesn't have it either.
    pub(crate) async fn download_reuploaded(
        &self,
        client: &Client,
        chat: &str,
        id: &str,
        media: &dyn Downloadable,
        ask: bool,
    ) -> Result<Option<Vec<u8>>, CoreError> {
        if let Some(path) = self.store.reupload_path(chat, id).await? {
            match download_from(client, media, &path).await {
                Ok(bytes) => return Ok(Some(bytes)),
                // That copy expired too: asked again below.
                Err(e) if ask => info!("a re-uploaded WhatsApp file is gone again: {e}"),
                Err(e) => return Err(e),
            }
        }
        if !ask {
            return Ok(None);
        }
        let media_key: [u8; 32] = media
            .media_key()
            .and_then(|key| key.try_into().ok())
            .ok_or_else(|| CoreError::not_found("that file's key"))?;
        let (to, participant, from_me) = self.key_parts(chat, id).await?;
        let target = message_ref(&to, id, participant.as_ref(), from_me)?;
        let result = client
            .media_reupload()
            .request(&MediaReuploadRequest {
                target,
                media_key: &media_key,
            })
            .await
            .map_err(|e| CoreError::network(format!("cannot ask the phone for the file again: {e}")))?;
        match result {
            MediaRetryResult::Success { direct_path, .. } => {
                info!("a WhatsApp file that had expired was uploaded again");
                self.store.set_reupload_path(chat, id, &direct_path).await?;
                download_from(client, media, &direct_path).await.map(Some)
            }
            MediaRetryResult::NotFound => Ok(None),
            other => Err(CoreError::network(format!(
                "the phone couldn't upload the file again ({other:?})"
            ))),
        }
    }
}

/// Downloads `media` from `direct_path`, where a phone uploaded it again: its encrypted copy
/// differs from the first, so only its key and the file's own hash are checked.
async fn download_from(
    client: &Client,
    media: &dyn Downloadable,
    direct_path: &str,
) -> Result<Vec<u8>, CoreError> {
    let (Some(key), Some(sha256)) = (media.media_key(), media.file_sha256()) else {
        return Err(CoreError::not_found("that file's key"));
    };
    let params = DownloadParams::reupload(
        direct_path,
        key,
        sha256,
        media.file_length().unwrap_or(0),
        media.app_info(),
    )
    .map_err(|e| CoreError::invalid_argument(format!("cannot download that file: {e}")))?;
    client
        .download(&params, DownloadLimits::default())
        .await
        .map_err(|e| CoreError::network(format!("cannot download the file: {e}")))
}
