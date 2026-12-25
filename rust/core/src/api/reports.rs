//! For Settings › About: the log to send with a bug report, and what the project's own pages say
//! (a newer version; the widgets the site offers, for the "Add widget" screen).

use estuary_base::{
    redact::{self, Known},
    site,
};

use super::{
    EstuaryCore,
    types::{AccountDetails, GalleryGroup},
};
use crate::{error::CoreError, logging, runtime};

/// How much of the end of the log is looked at, and how many lines of it are kept.
const LOG_BYTES: usize = 512 * 1024;
const LOG_LINES: usize = 400;

#[uniffi::export]
impl EstuaryCore {
    /// What happened lately, for the user to read and send with a bug report: `crash` (what the
    /// app noted when it last failed, if it did), then the end of the core's log. Names,
    /// addresses, numbers and ids are replaced with labels ("[person 1]").
    pub async fn problem_log(&self, crash: Option<String>) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let mut known = Vec::new();
            for network in shared.accounts.list() {
                let account = network.account().borrow().clone();
                known.push(Known {
                    name: account.user_id,
                    kind: "person",
                });
                known.extend(account.display_name.map(|name| Known {
                    name,
                    kind: "person",
                }));
                if let AccountDetails::Matrix { device_id, .. } = account.details {
                    known.push(Known {
                        name: device_id,
                        kind: "id",
                    });
                }
            }
            known.extend(
                shared
                    .inbox
                    .names()
                    .await?
                    .into_iter()
                    .map(|(name, person)| Known {
                        name,
                        kind: if person { "person" } else { "chat" },
                    }),
            );
            let text = tokio::task::spawn_blocking(move || {
                let mut text = String::new();
                if let Some(crash) = crash.filter(|crash| !crash.trim().is_empty()) {
                    text.push_str(crash.trim_end());
                    text.push_str("\n\n");
                }
                text.push_str(&redact::squeeze(&logging::recent(LOG_BYTES), LOG_LINES));
                redact::redact(&text, &known)
            })
            .await
            .map_err(|e| CoreError::storage(format!("cannot prepare the log: {e}")))?;
            Ok(text)
        })
        .await
    }

    /// The newest version of Estuary for this system, if it's newer than `current`. Asks GitHub,
    /// so only when the user said it may.
    pub async fn newer_version(&self, current: String) -> Result<Option<String>, CoreError> {
        runtime::run(async move { site::newer_version(&current).await }).await
    }

    /// The widgets Estuary's site offers for Matrix rooms.
    pub async fn widget_gallery(&self) -> Result<Vec<GalleryGroup>, CoreError> {
        runtime::run(site::widgets()).await
    }
}
