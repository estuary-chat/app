//! Matrix account features beyond the chats: verifying other people, the account's sessions,
//! signing in with a QR code, notification settings (push rules), exporting and importing
//! message keys, and leaving a space with its rooms.

use std::{
    path::PathBuf,
    sync::{Arc, Mutex, PoisonError},
};

use zeroize::Zeroizing;

use super::{
    EstuaryCore, MatrixVerification,
    types::{ChatRef, EditablePack, ImagePack, StickerSource},
};
use crate::{
    error::CoreError,
    networks::{
        Network,
        matrix::{MatrixNetwork, keys, login, qr_login, sessions},
    },
    runtime::{self, AbortOnDrop},
};

// --- Types --------------------------------------------------------------------------------------

// The types the Matrix backend produces are defined in estuary-base.
pub use estuary_base::api::matrix_account::{
    DefaultNotificationMode, MatrixNotificationSettings, MatrixQrLoginProgress, MatrixSessionList,
    RoomKeyImport, SpaceLeaveRoom, UserTrust,
};

#[uniffi::export(foreign)]
pub trait MatrixQrLoginListener: Send + Sync {
    fn on_progress(&self, progress: MatrixQrLoginProgress);
}

/// A sign-in with a QR code in progress, from [`EstuaryCore::matrix_login_with_qr_code`].
/// Progress arrives at the listener passed there; closing this object cancels.
#[derive(uniffi::Object)]
pub struct MatrixQrLogin {
    task: Mutex<Option<AbortOnDrop<()>>>,
}

#[uniffi::export]
impl MatrixQrLogin {
    /// Stops signing in. Does nothing once it has finished.
    pub fn cancel(&self) {
        self.task
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take();
    }
}

// --- API ----------------------------------------------------------------------------------------

/// The error's own words, without the kind prefix of its `Display`.
fn reason(error: CoreError) -> String {
    match error {
        CoreError::InvalidArgument { reason }
        | CoreError::Storage { reason }
        | CoreError::Task { reason }
        | CoreError::Network { reason }
        | CoreError::Authentication { reason }
        | CoreError::Unsupported { reason }
        | CoreError::NotFound { reason }
        | CoreError::NotSignedIn { reason } => reason,
    }
}

pub(super) fn matrix_of(network: &dyn Network) -> Result<&MatrixNetwork, CoreError> {
    network
        .as_any()
        .downcast_ref::<MatrixNetwork>()
        .ok_or_else(|| CoreError::invalid_argument("not a Matrix account"))
}

#[uniffi::export]
impl EstuaryCore {
    /// Keeps Matrix messages the app doesn't know off the timelines opened from now on when their
    /// type starts with one of `types`: other apps' and widgets' own data, not messages. Until
    /// it's called, a list of the usual ones applies (the app's default is the same).
    pub fn matrix_set_hidden_event_types(&self, types: Vec<String>) {
        crate::networks::matrix::set_hidden_types(types);
    }

    /// Adds a picture to the user's own sticker pack on Matrix account `account_id` ("Save as
    /// sticker", or a picture picked to add), named `name`. Returns its shortcode.
    pub async fn matrix_add_sticker(
        &self,
        account_id: String,
        source: StickerSource,
        name: String,
    ) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?.add_sticker(source, name).await
        })
        .await
    }

    /// The user's own image pack on Matrix account `account_id` (`room_id` `None`), or room
    /// `room_id`'s, to manage.
    pub async fn matrix_image_pack(
        &self,
        account_id: String,
        room_id: Option<String>,
    ) -> Result<EditablePack, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?.image_pack(room_id).await
        })
        .await
    }

    /// Adds a picture to a pack (the user's own, or room `room_id`'s) as an emoji and/or a
    /// sticker, named `name`. Returns its shortcode.
    pub async fn matrix_image_pack_add(
        &self,
        account_id: String,
        room_id: Option<String>,
        source: StickerSource,
        name: String,
        emoji: bool,
        sticker: bool,
    ) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?
                .image_pack_add(room_id, source, name, emoji, sticker)
                .await
        })
        .await
    }

    /// Renames picture `shortcode` of a pack to `name` and sets what it's used as.
    pub async fn matrix_image_pack_edit(
        &self,
        account_id: String,
        room_id: Option<String>,
        shortcode: String,
        name: String,
        emoji: bool,
        sticker: bool,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?
                .image_pack_edit(room_id, shortcode, name, emoji, sticker)
                .await
        })
        .await
    }

    /// Takes picture `shortcode` out of a pack.
    pub async fn matrix_image_pack_remove(
        &self,
        account_id: String,
        room_id: Option<String>,
        shortcode: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?.image_pack_remove(room_id, shortcode).await
        })
        .await
    }

    /// Names a pack.
    pub async fn matrix_image_pack_rename(
        &self,
        account_id: String,
        room_id: Option<String>,
        name: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?.image_pack_rename(room_id, name).await
        })
        .await
    }

    /// Uses (or stops using) room `room_id`'s pack in every chat.
    pub async fn matrix_image_pack_use_everywhere(
        &self,
        account_id: String,
        room_id: String,
        on: bool,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?.image_pack_use_everywhere(room_id, on).await
        })
        .await
    }

    /// The packs of rooms the user uses in every chat (each pack's id is its room's).
    pub async fn matrix_image_packs_used_everywhere(
        &self,
        account_id: String,
    ) -> Result<Vec<ImagePack>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?.image_packs_used_everywhere().await
        })
        .await
    }

    // Verifying other people.

    /// How far the user trusts `user_id`'s identity (asks the server for their latest keys).
    pub async fn matrix_user_trust(
        &self,
        account_id: String,
        user_id: String,
    ) -> Result<UserTrust, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?.user_trust(&user_id).await
        })
        .await
    }

    /// Asks `user_id` to verify with an emoji comparison, in the direct chat with them (made if
    /// there is none). Follow it with the returned object, as for the user's own sessions.
    pub async fn matrix_verify_user(
        &self,
        account_id: String,
        user_id: String,
    ) -> Result<Arc<MatrixVerification>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            let followed = matrix_of(&*network)?.verify_user(&user_id).await?;
            Ok(MatrixVerification::followed(followed))
        })
        .await
    }

    /// Accepts `user_id`'s new identity after it changed ([`UserTrust::IdentityChanged`] or
    /// [`UserTrust::VerificationBroken`]), without verifying it.
    pub async fn matrix_accept_identity(
        &self,
        account_id: String,
        user_id: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?.accept_identity(&user_id).await
        })
        .await
    }

    // Sessions.

    /// The account's sessions (devices).
    pub async fn matrix_sessions(
        &self,
        account_id: String,
    ) -> Result<MatrixSessionList, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            sessions::list(matrix_of(&*network)?.client()).await
        })
        .await
    }

    /// Renames session `device_id` (any of the account's sessions).
    pub async fn matrix_rename_session(
        &self,
        account_id: String,
        device_id: String,
        name: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            sessions::rename(matrix_of(&*network)?.client(), &device_id, &name).await
        })
        .await
    }

    /// Signs out other sessions of an account signed in with a password. `password` confirms it
    /// when the server asks (it usually does); it is sent only then.
    pub async fn matrix_sign_out_sessions(
        &self,
        account_id: String,
        device_ids: Vec<String>,
        password: Option<String>,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            sessions::sign_out(matrix_of(&*network)?.client(), device_ids, password).await
        })
        .await
    }

    /// OAuth (MAS) accounts: the server's page that signs out session `device_id`, to open in
    /// the browser.
    pub async fn matrix_session_end_url(
        &self,
        account_id: String,
        device_id: String,
    ) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            sessions::session_end_url(matrix_of(&*network)?.client(), &device_id).await
        })
        .await
    }

    // Signing in with a QR code.

    /// Signs in with a QR code that another signed-in session shows (`qr_code`: the code's raw
    /// bytes). Checks the code and that its homeserver supports this, then signs in in the
    /// background: `listener` gets the check code to type into the other session, then the
    /// outcome. On success the account is added (accounts listeners fire). Keep the returned
    /// object meanwhile; closing it cancels.
    pub async fn matrix_login_with_qr_code(
        &self,
        qr_code: Vec<u8>,
        listener: Arc<dyn MatrixQrLoginListener>,
    ) -> Result<Arc<MatrixQrLogin>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let (qr, server) = qr_login::parse(&qr_code)?;
            let details = login::discover(&server, &shared.user_agent).await?;
            if !details.supports_qr_login {
                return Err(CoreError::unsupported(
                    "your server doesn't support signing in with a QR code; sign in with your password or in the browser instead",
                ));
            }
            listener.on_progress(MatrixQrLoginProgress::Connecting);
            let task = runtime::spawn_guarded(async move {
                let progress = {
                    let listener = listener.clone();
                    move |step| listener.on_progress(step)
                };
                let outcome = qr_login::login(
                    &shared.matrix,
                    &shared.accounts,
                    &details,
                    &qr,
                    &progress,
                )
                .await;
                listener.on_progress(match outcome {
                    Ok(account) => MatrixQrLoginProgress::Done { account },
                    Err(e) => MatrixQrLoginProgress::Failed { message: reason(e) },
                });
            });
            Ok(Arc::new(MatrixQrLogin {
                task: Mutex::new(Some(task)),
            }))
        })
        .await
    }

    // Notification settings.

    /// The account's notification settings.
    pub async fn matrix_notification_settings(
        &self,
        account_id: String,
    ) -> Result<MatrixNotificationSettings, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            Ok(matrix_of(&*network)?.notification_settings().await)
        })
        .await
    }

    /// Turns all notifications of the account on or off (in every Matrix app of the user).
    pub async fn matrix_set_notifications_enabled(
        &self,
        account_id: String,
        enabled: bool,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?
                .set_notifications_enabled(enabled)
                .await
        })
        .await
    }

    /// Sets the default notifications of one-to-one chats (`one_to_one`) or group chats,
    /// encrypted and unencrypted alike. Chats with their own setting keep it.
    pub async fn matrix_set_default_notification_mode(
        &self,
        account_id: String,
        one_to_one: bool,
        mode: DefaultNotificationMode,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?
                .set_default_notification_mode(one_to_one, mode)
                .await
        })
        .await
    }

    /// Whether @room mentions notify.
    pub async fn matrix_set_room_mention_notifications(
        &self,
        account_id: String,
        enabled: bool,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?
                .set_room_mention_notifications(enabled)
                .await
        })
        .await
    }

    /// Adds a keyword: messages containing it notify.
    pub async fn matrix_add_notification_keyword(
        &self,
        account_id: String,
        keyword: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?
                .add_notification_keyword(&keyword)
                .await
        })
        .await
    }

    pub async fn matrix_remove_notification_keyword(
        &self,
        account_id: String,
        keyword: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            matrix_of(&*network)?
                .remove_notification_keyword(&keyword)
                .await
        })
        .await
    }

    // Message keys as a file.

    /// Writes the keys of the account's encrypted messages on this device to the file at
    /// `path`, encrypted with `passphrase`. Returns how many keys it holds.
    pub async fn matrix_export_room_keys(
        &self,
        account_id: String,
        path: String,
        passphrase: String,
    ) -> Result<u64, CoreError> {
        let shared = self.shared.clone();
        let passphrase = Zeroizing::new(passphrase);
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            keys::export(
                matrix_of(&*network)?.client(),
                PathBuf::from(path),
                passphrase,
            )
            .await
        })
        .await
    }

    /// Reads message keys from a key export file at `path` (from any Matrix app), decrypted
    /// with its `passphrase`.
    pub async fn matrix_import_room_keys(
        &self,
        account_id: String,
        path: String,
        passphrase: String,
    ) -> Result<RoomKeyImport, CoreError> {
        let shared = self.shared.clone();
        let passphrase = Zeroizing::new(passphrase);
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            keys::import(
                matrix_of(&*network)?.client(),
                PathBuf::from(path),
                passphrase,
            )
            .await
        })
        .await
    }

    // Leaving a space.

    /// The rooms and sub-spaces in Matrix space `space` that the user is in, to offer leaving
    /// along with it.
    pub async fn matrix_space_leave_rooms(
        &self,
        space: ChatRef,
    ) -> Result<Vec<SpaceLeaveRoom>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&space.account_id)?;
            matrix_of(&*network)?.space_leave_rooms(&space.id).await
        })
        .await
    }

    /// Leaves Matrix space `space`, and first the rooms in it listed in `rooms` (room IDs from
    /// [`Self::matrix_space_leave_rooms`]).
    pub async fn matrix_leave_space(
        &self,
        space: ChatRef,
        rooms: Vec<String>,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&space.account_id)?;
            matrix_of(&*network)?.leave_space(&space.id, rooms).await
        })
        .await
    }
}
