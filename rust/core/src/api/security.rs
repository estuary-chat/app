//! Matrix device verification and recovery.
//!
//! - [`MatrixSecurity`]: one account's verification and recovery state; verify this device by
//!   entering the recovery key or with another session; set up or change recovery.
//! - [`MatrixVerification`]: one emoji (SAS) verification with another of the user's sessions,
//!   or with another person (see `matrix_account.rs`), started here or there.
//!
//! - [`IdentityReset`]: replaces the account's cryptographic identity, when every session and
//!   the recovery key are lost (or the account never set one up). Needs the password or an
//!   approval in the browser.

use std::{
    sync::{Arc, Mutex, PoisonError},
    time::Duration,
};

use futures_util::{StreamExt, stream};
use matrix_sdk::{
    Client,
    encryption::{
        CrossSigningResetAuthType, VerificationState,
        recovery::{IdentityResetHandle, RecoveryState},
        verification::{
            SasState, SasVerification, Verification, VerificationRequest, VerificationRequestState,
        },
    },
    ruma::{DeviceId, UserId},
};
use tokio::sync::watch;

use super::{
    TaskHandle,
    types::{
        DeviceVerification, IdentityResetAuth, OtherDevice, RecoveryStatus, SecurityListener,
        SecurityState, VerificationEmoji, VerificationListener, VerificationPhase,
    },
};
use crate::{
    error::CoreError,
    networks::matrix::FollowedVerification,
    runtime::{self, AbortOnDrop},
    util::watch_stream,
};

/// Verification and recovery of one Matrix account's device.
#[derive(uniffi::Object)]
pub struct MatrixSecurity {
    client: Client,
}

impl MatrixSecurity {
    pub(crate) fn new(client: Client) -> Arc<Self> {
        Arc::new(Self { client })
    }
}

/// How often to ask the server again while it's not known whether the account has an identity
/// (offline).
const ASK_AGAIN: Duration = Duration::from_secs(10);

/// The account's verification and recovery as they are now.
async fn read_state(client: &Client) -> SecurityState {
    let encryption = client.encryption();
    // While this device knows no identity of the account, this asks the server for one. So when
    // there's still none after it worked, the account never made one; before that nobody can say,
    // and a new sign-in mustn't look like an account without encryption.
    let can_verify_with_other_device = encryption.has_devices_to_verify_against().await;
    let own = client.user_id();
    let verification = match (encryption.verification_state().get(), own) {
        (VerificationState::Verified, _) => DeviceVerification::Verified,
        (VerificationState::Unverified, _) => DeviceVerification::Unverified,
        (VerificationState::Unknown, Some(own)) if can_verify_with_other_device.is_ok() => {
            match encryption.get_user_identity(own).await {
                Ok(None) => DeviceVerification::NoIdentity,
                _ => DeviceVerification::Unknown,
            }
        }
        (VerificationState::Unknown, _) => DeviceVerification::Unknown,
    };
    let other_devices = match own {
        Some(own) if verification != DeviceVerification::Unknown => {
            other_devices(client, own).await
        }
        _ => Vec::new(),
    };
    SecurityState {
        verification,
        recovery: match encryption.recovery().state() {
            RecoveryState::Enabled => RecoveryStatus::Enabled,
            RecoveryState::Disabled => RecoveryStatus::Disabled,
            RecoveryState::Incomplete => RecoveryStatus::Incomplete,
            RecoveryState::Unknown => RecoveryStatus::Unknown,
        },
        can_verify_with_other_device: can_verify_with_other_device.unwrap_or(false),
        other_devices,
    }
}

/// The account's other sessions with encryption, by ID.
async fn other_devices(client: &Client, own: &UserId) -> Vec<OtherDevice> {
    let Ok(devices) = client.encryption().get_user_devices(own).await else {
        return Vec::new();
    };
    let mut others: Vec<OtherDevice> = devices
        .devices()
        .filter(|device| Some(device.device_id()) != client.device_id() && !device.is_dehydrated())
        .map(|device| OtherDevice {
            device_id: device.device_id().to_string(),
            name: device_name(device.display_name()),
            verified: device.is_cross_signed_by_owner(),
        })
        .collect();
    others.sort_by(|a, b| a.device_id.cmp(&b.device_id));
    others
}

/// What a device calls itself, if anything.
fn device_name(name: Option<&str>) -> Option<String> {
    name.map(str::trim)
        .filter(|name| !name.is_empty())
        .map(ToOwned::to_owned)
}

fn crypto_error(action: &str, error: impl std::fmt::Display) -> CoreError {
    CoreError::network(format!("{action}: {error}"))
}

#[uniffi::export]
impl MatrixSecurity {
    /// Streams whether this device is verified, whether recovery is set up, and the user's other
    /// sessions.
    pub fn subscribe(&self, listener: Arc<dyn SecurityListener>) -> Arc<TaskHandle> {
        let client = self.client.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let encryption = client.encryption();
            let mut verification = encryption.verification_state();
            let recovery = encryption.recovery();
            let mut recovery_states = Box::pin(recovery.state_stream());
            let own = client.user_id();
            let mut own_devices = match encryption.devices_stream().await {
                Ok(updates) => updates
                    .filter(|update| {
                        let ours = own.is_some_and(|own| {
                            update.new.contains_key(own) || update.changed.contains_key(own)
                        });
                        std::future::ready(ours)
                    })
                    .boxed(),
                Err(_) => stream::pending().boxed(),
            };
            let mut last = None;
            loop {
                let state = read_state(&client).await;
                let unknown = state.verification == DeviceVerification::Unknown;
                if last.as_ref() != Some(&state) {
                    listener.on_state(state.clone());
                    last = Some(state);
                }
                tokio::select! {
                    Some(_) = verification.next() => {}
                    Some(_) = recovery_states.next() => {}
                    Some(_) = own_devices.next() => {}
                    () = tokio::time::sleep(ASK_AGAIN), if unknown => {}
                    else => return,
                }
            }
        }))
    }

    /// Verifies this device with the recovery key (or passphrase) set up on another session, and
    /// restores the keys of the encrypted history from the backup.
    pub async fn recover(&self, recovery_key: String) -> Result<(), CoreError> {
        let client = self.client.clone();
        runtime::run(async move {
            client
                .encryption()
                .recovery()
                .recover(recovery_key.trim())
                .await
                .map_err(|e| {
                    CoreError::invalid_argument(format!("that recovery key didn't work ({e})"))
                })
        })
        .await
    }

    /// Sets up recovery: backs up message keys and stores this account's secrets on the server,
    /// protected by the returned recovery key. Show it once; the user must keep it.
    pub async fn enable_recovery(&self) -> Result<String, CoreError> {
        let client = self.client.clone();
        runtime::run(async move {
            client
                .encryption()
                .recovery()
                .enable()
                .await
                .map_err(|e| crypto_error("cannot set up recovery", e))
        })
        .await
    }

    /// Replaces the recovery key with a new one, which is returned.
    pub async fn reset_recovery_key(&self) -> Result<String, CoreError> {
        let client = self.client.clone();
        runtime::run(async move {
            client
                .encryption()
                .recovery()
                .reset_key()
                .await
                .map_err(|e| crypto_error("cannot change the recovery key", e))
        })
        .await
    }

    /// Starts replacing the account's cryptographic identity: new cross-signing keys, and the
    /// key backup and recovery are deleted. Messages only other sessions could read stay
    /// unreadable here, and contacts see that the identity changed. Then finish it with the
    /// returned object (password or browser approval); afterwards set up recovery again.
    pub async fn reset_identity(&self) -> Result<Arc<IdentityReset>, CoreError> {
        let client = self.client.clone();
        runtime::run(async move {
            let handle = client
                .encryption()
                .recovery()
                .reset_identity()
                .await
                .map_err(|e| crypto_error("cannot reset your identity", e))?;
            let auth = match handle.as_ref().map(IdentityResetHandle::auth_type) {
                None => IdentityResetAuth::Done,
                Some(CrossSigningResetAuthType::Uiaa(_)) => IdentityResetAuth::Password,
                Some(CrossSigningResetAuthType::OAuth(oauth)) => IdentityResetAuth::Approve {
                    url: oauth.approval_url.to_string(),
                },
            };
            Ok(Arc::new(IdentityReset {
                client,
                handle: handle.map(Arc::new),
                auth,
            }))
        })
        .await
    }

    /// Asks the user's other sessions to verify this one; follow it with the returned object.
    pub async fn verify_with_other_device(&self) -> Result<Arc<MatrixVerification>, CoreError> {
        let client = self.client.clone();
        runtime::run(async move {
            let own = client
                .user_id()
                .ok_or_else(|| CoreError::not_signed_in("not signed in"))?
                .to_owned();
            let identity = client
                .encryption()
                .request_user_identity(&own)
                .await
                .map_err(|e| crypto_error("cannot load your identity", e))?
                .ok_or_else(|| {
                    CoreError::unsupported(
                        "this account hasn't set up encryption yet, so there's nothing to verify with",
                    )
                })?;
            let request = identity
                .request_verification()
                .await
                .map_err(|e| crypto_error("cannot ask your other sessions", e))?;
            Ok(MatrixVerification::new(request))
        })
        .await
    }

    /// Asks the user's session `device_id` to verify, from this (verified) one. Follow it with
    /// the returned object.
    pub async fn verify_device(
        &self,
        device_id: String,
    ) -> Result<Arc<MatrixVerification>, CoreError> {
        let client = self.client.clone();
        runtime::run(async move {
            let own = client
                .user_id()
                .ok_or_else(|| CoreError::not_signed_in("not signed in"))?;
            let device = client
                .encryption()
                .get_device(own, <&DeviceId>::from(device_id.as_str()))
                .await
                .map_err(|e| crypto_error("cannot load that session", e))?
                .ok_or_else(|| CoreError::not_found("that session"))?;
            let request = device
                .request_verification()
                .await
                .map_err(|e| crypto_error("cannot ask that session", e))?;
            Ok(MatrixVerification::new(request))
        })
        .await
    }
}

/// An identity reset waiting for the user to authenticate (see [`MatrixSecurity::reset_identity`]).
#[derive(uniffi::Object)]
pub struct IdentityReset {
    client: Client,
    handle: Option<Arc<IdentityResetHandle>>,
    auth: IdentityResetAuth,
}

#[uniffi::export]
impl IdentityReset {
    /// What is needed to finish.
    pub fn auth(&self) -> IdentityResetAuth {
        self.auth.clone()
    }

    /// Finishes the reset: with the account `password`, or (browser approval) after the user
    /// approved it, in which case it waits until the server sees the approval.
    pub async fn confirm(&self, password: Option<String>) -> Result<(), CoreError> {
        let Some(handle) = self.handle.clone() else {
            return Ok(());
        };
        let client = self.client.clone();
        runtime::run(async move {
            let auth = match handle.auth_type() {
                CrossSigningResetAuthType::Uiaa(uiaa) => {
                    let user = client
                        .user_id()
                        .ok_or_else(|| CoreError::not_signed_in("not signed in"))?
                        .to_owned();
                    let password = password
                        .filter(|p| !p.is_empty())
                        .ok_or_else(|| CoreError::invalid_argument("enter your password"))?;
                    uiaa.as_password_auth_data(user.into(), password)
                }
                CrossSigningResetAuthType::OAuth(oauth) => oauth.as_auth_data(),
            };
            handle
                .reset(auth)
                .await
                .map_err(|e| crypto_error("cannot reset your identity", e))
        })
        .await
    }

    /// Stops waiting for the approval.
    pub async fn cancel(&self) {
        if let Some(handle) = self.handle.clone() {
            let _ = runtime::run(async move {
                handle.cancel().await;
                Ok(())
            })
            .await;
        }
    }
}

/// One emoji verification between this device and another session of the user, or another
/// person.
#[derive(uniffi::Object)]
pub struct MatrixVerification {
    request: VerificationRequest,
    sas: Arc<Mutex<Option<SasVerification>>>,
    phase: watch::Receiver<VerificationPhase>,
    /// The device that asks, for a request that came in.
    asking_device: Option<String>,
    _driver: AbortOnDrop<()>,
    /// Kept while the verification lives (e.g. the chat it happens in stays subscribed).
    _hold: Option<Box<dyn std::any::Any + Send + Sync>>,
}

impl MatrixVerification {
    pub(crate) fn new(request: VerificationRequest) -> Arc<Self> {
        Self::holding(request, None)
    }

    /// One the Matrix backend follows (see `MatrixNetwork::follow_verification`).
    pub(crate) fn followed(followed: FollowedVerification) -> Arc<Self> {
        Self::holding(followed.request, followed.hold)
    }

    /// Like [`Self::new`], keeping `hold` until the verification is dropped.
    pub(crate) fn holding(
        request: VerificationRequest,
        hold: Option<Box<dyn std::any::Any + Send + Sync>>,
    ) -> Arc<Self> {
        let initial = if request.we_started() {
            VerificationPhase::Waiting
        } else {
            VerificationPhase::Incoming
        };
        let asking_device = match request.state() {
            VerificationRequestState::Requested {
                other_device_data, ..
            } if !request.we_started() => Some(
                device_name(other_device_data.display_name())
                    .unwrap_or_else(|| other_device_data.device_id().to_string()),
            ),
            _ => None,
        };
        let (tx, phase) = watch::channel(initial);
        let sas = Arc::new(Mutex::new(None));
        let driver = runtime::spawn_guarded(drive(request.clone(), tx, sas.clone()));
        Arc::new(Self {
            request,
            sas,
            phase,
            asking_device,
            _driver: driver,
            _hold: hold,
        })
    }

    fn sas(&self) -> Result<SasVerification, CoreError> {
        self.sas
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
            .ok_or_else(|| CoreError::invalid_argument("nothing to compare yet"))
    }
}

#[uniffi::export]
impl MatrixVerification {
    /// The other person's user ID, or `None` when verifying one of the user's own sessions.
    pub fn other_user_id(&self) -> Option<String> {
        (!self.request.is_self_verification()).then(|| self.request.other_user_id().to_string())
    }

    /// What the device that asks calls itself (or its ID), for a request that came in.
    pub fn asking_device(&self) -> Option<String> {
        self.asking_device.clone()
    }

    /// Streams where the verification is.
    pub fn subscribe(&self, listener: Arc<dyn VerificationListener>) -> Arc<TaskHandle> {
        let mut phases = watch_stream(self.phase.clone());
        TaskHandle::new(runtime::handle().spawn(async move {
            while let Some(phase) = phases.next().await {
                listener.on_phase(phase);
            }
        }))
    }

    /// Accepts a verification another session asked for.
    pub async fn accept(&self) -> Result<(), CoreError> {
        let request = self.request.clone();
        runtime::run(async move {
            request
                .accept()
                .await
                .map_err(|e| crypto_error("cannot accept", e))
        })
        .await
    }

    /// The emojis match those on the other device.
    pub async fn confirm(&self) -> Result<(), CoreError> {
        let sas = self.sas()?;
        runtime::run(async move {
            sas.confirm()
                .await
                .map_err(|e| crypto_error("cannot confirm", e))
        })
        .await
    }

    /// The emojis don't match: someone may be interfering. Cancels.
    pub async fn mismatch(&self) -> Result<(), CoreError> {
        let sas = self.sas()?;
        runtime::run(async move {
            sas.mismatch()
                .await
                .map_err(|e| crypto_error("cannot cancel", e))
        })
        .await
    }

    pub async fn cancel(&self) -> Result<(), CoreError> {
        let (request, sas) = (self.request.clone(), self.sas().ok());
        runtime::run(async move {
            if let Some(sas) = sas {
                let _ = sas.cancel().await;
            }
            if !request.is_done() && !request.is_cancelled() {
                request
                    .cancel()
                    .await
                    .map_err(|e| crypto_error("cannot cancel", e))?;
            }
            Ok(())
        })
        .await
    }
}

/// Follows the request until it turns into an emoji verification, then follows that.
async fn drive(
    request: VerificationRequest,
    phase: watch::Sender<VerificationPhase>,
    slot: Arc<Mutex<Option<SasVerification>>>,
) {
    let mut changes = Box::pin(request.changes());
    let mut state = request.state();
    loop {
        match state {
            VerificationRequestState::Created { .. } => {
                phase.send_replace(VerificationPhase::Waiting);
            }
            VerificationRequestState::Requested { .. } => {
                phase.send_replace(if request.we_started() {
                    VerificationPhase::Waiting
                } else {
                    VerificationPhase::Incoming
                });
            }
            VerificationRequestState::Ready { .. } => {
                phase.send_replace(VerificationPhase::Waiting);
                // The side that asked starts the emoji comparison.
                if request.we_started() {
                    match request.start_sas().await {
                        Ok(Some(sas)) => return drive_sas(sas, phase, slot).await,
                        Ok(None) => {}
                        Err(e) => {
                            phase.send_replace(VerificationPhase::Cancelled {
                                reason: e.to_string(),
                            });
                            return;
                        }
                    }
                }
            }
            VerificationRequestState::Transitioned { verification, .. } => {
                if let Verification::SasV1(sas) = verification {
                    if !sas.we_started() {
                        let _ = sas.accept().await;
                    }
                    return drive_sas(sas, phase, slot).await;
                }
                phase.send_replace(VerificationPhase::Cancelled {
                    reason: "the other session chose a method Estuary doesn't support".to_owned(),
                });
                return;
            }
            VerificationRequestState::Done => {
                phase.send_replace(VerificationPhase::Done);
                return;
            }
            VerificationRequestState::Cancelled(info) => {
                phase.send_replace(VerificationPhase::Cancelled {
                    reason: info.reason().to_owned(),
                });
                return;
            }
        }
        match changes.next().await {
            Some(next) => state = next,
            None => return,
        }
    }
}

async fn drive_sas(
    sas: SasVerification,
    phase: watch::Sender<VerificationPhase>,
    slot: Arc<Mutex<Option<SasVerification>>>,
) {
    *slot.lock().unwrap_or_else(PoisonError::into_inner) = Some(sas.clone());
    let mut changes = Box::pin(sas.changes());
    let mut state = sas.state();
    loop {
        match state {
            SasState::KeysExchanged { .. } => match sas.emoji() {
                Some(emojis) => {
                    phase.send_replace(VerificationPhase::CompareEmojis {
                        emojis: emojis
                            .iter()
                            .map(|e| VerificationEmoji {
                                symbol: e.symbol.to_owned(),
                                description: e.description.to_owned(),
                            })
                            .collect(),
                    });
                }
                None => {
                    let _ = sas.cancel().await;
                    phase.send_replace(VerificationPhase::Cancelled {
                        reason: "the other session can't compare emojis".to_owned(),
                    });
                    return;
                }
            },
            SasState::Confirmed => {
                phase.send_replace(VerificationPhase::Confirmed);
            }
            SasState::Done { .. } => {
                phase.send_replace(VerificationPhase::Done);
                return;
            }
            SasState::Cancelled(info) => {
                phase.send_replace(VerificationPhase::Cancelled {
                    reason: info.reason().to_owned(),
                });
                return;
            }
            _ => {
                phase.send_replace(VerificationPhase::Waiting);
            }
        }
        match changes.next().await {
            Some(next) => state = next,
            None => return,
        }
    }
}
