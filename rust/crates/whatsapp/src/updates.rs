//! Whether WhatsApp's Status and Channels are wanted at all (the app's Settings › WhatsApp
//! Status / WhatsApp Channels, both off until turned on). Off, status updates that arrive are
//! dropped and nothing about channels is fetched or kept; the channels already stored stay out of
//! the chat list. The same for every WhatsApp account.

use std::sync::atomic::{AtomicBool, Ordering};

static STATUS: AtomicBool = AtomicBool::new(false);
static CHANNELS: AtomicBool = AtomicBool::new(false);

/// Status updates are kept and shown.
pub(crate) fn status_on() -> bool {
    STATUS.load(Ordering::Relaxed)
}

/// Followed channels are fetched, kept and shown.
pub(crate) fn channels_on() -> bool {
    CHANNELS.load(Ordering::Relaxed)
}

/// Sets both; returns which of them were just turned on (`(status, channels)`).
pub(crate) fn set(status: bool, channels: bool) -> (bool, bool) {
    let was_status = STATUS.swap(status, Ordering::Relaxed);
    let was_channels = CHANNELS.swap(channels, Ordering::Relaxed);
    (status && !was_status, channels && !was_channels)
}
