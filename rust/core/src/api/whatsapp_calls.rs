//! WhatsApp calls in Estuary (with one person or a group, voice and video): the core does the
//! signalling, the relays, the media encryption (whatsapp-rust) and encoding the microphone
//! (libopus, the way WhatsApp does); the app records the microphone and plays the others, and
//! encodes its camera and decodes the others' (H.264). With one person their sound comes as Opus
//! packets (16 kHz mono) for the app to decode; in a group call everyone's sound comes decoded and
//! mixed (16 kHz mono PCM). Offers ring through [`EstuaryCore::subscribe_incoming_calls`], as an
//! `IncomingCall` whose `event_id` is the call id to answer or decline.

use std::sync::Arc;

use super::{
    EstuaryCore,
    call_media::{CallAudioOutput, CallVideoFrame, ScreenShareSource},
    task::TaskHandle,
    types::ChatRef,
    whatsapp_sound::Sound,
    whatsapp_video::{PEER, Video},
};
use crate::{
    error::CoreError,
    networks::{
        Network,
        whatsapp::{
            WhatsAppNetwork,
            calls::{
                CallEnd, CallEvents, CallStatus, NativeCall, Participant, ParticipantState,
                Picture, RingEnd, Roster,
            },
        },
    },
    runtime,
};

fn whatsapp(network: &Arc<dyn Network>) -> Result<&WhatsAppNetwork, CoreError> {
    network
        .as_any()
        .downcast_ref::<WhatsAppNetwork>()
        .ok_or_else(|| CoreError::unsupported("only WhatsApp accounts have this"))
}

/// Why a WhatsApp call ended, when it wasn't just someone hanging up.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum WhatsAppCallEnd {
    /// The other side declined.
    Declined,
    /// Nobody answered.
    NoAnswer,
    /// The connection to WhatsApp's relay failed or was lost.
    ConnectionLost,
    /// The other side's app can't do this kind of call.
    Unsupported,
}

/// Where a WhatsApp call is.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum WhatsAppCallState {
    /// Our call rings at the other side.
    Ringing,
    /// Both sides are in the call: audio flows.
    Connected,
    Ended { reason: Option<WhatsAppCallEnd> },
}

/// How a WhatsApp call that rang here stopped ringing.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum WhatsAppRingEnd {
    /// The caller gave up (a missed call).
    Missed,
    /// Answered on another of the user's devices.
    AnsweredElsewhere,
    /// Declined on another of the user's devices.
    DeclinedElsewhere,
}

/// Where someone of a WhatsApp group call is.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum WhatsAppParticipantState {
    InCall,
    /// Being rung (invited, not answered yet).
    Ringing,
    /// Not in the call: left, declined, or didn't answer. They can be rung again.
    Away,
}

/// Someone of a WhatsApp group call (not the user).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WhatsAppCallParticipant {
    /// Their WhatsApp id in the call: what `on_participant_video` and `on_reaction` name them
    /// by, and what [`WhatsAppCall::ring`] takes.
    pub key: String,
    /// Their id in Estuary (their direct chat; their picture's `avatar_url`).
    pub person_id: String,
    pub name: String,
    pub state: WhatsAppParticipantState,
    /// Their camera (or shared screen) is on, as they last said.
    pub video: bool,
    /// What they send is their shared screen.
    pub screen_sharing: bool,
    pub hand_raised: bool,
    /// Their microphone is muted, as they last said.
    #[uniffi(default = false)]
    pub muted: bool,
}

/// Hears a WhatsApp call's state, audio and video (on core threads: return quickly).
#[uniffi::export(foreign)]
pub trait WhatsAppCallListener: Send + Sync {
    fn on_state(&self, state: WhatsAppCallState);
    /// One Opus packet from the other side (16 kHz mono, usually 60 ms), to decode and play.
    /// Calls with one person only.
    fn on_audio(&self, packet: Vec<u8>);
    /// The other side's camera: an H.264 access unit (Annex-B), whether a decoder can start at
    /// it, and the degrees to turn it clockwise (0, 90, 180, 270). Calls with one person only.
    fn on_video(&self, data: Vec<u8>, keyframe: bool, rotation: u32);
    /// The camera's encoder must make a keyframe now.
    fn on_keyframe_needed(&self);
    /// The other side's camera went on or off (calls with one person).
    fn on_peer_video(&self, on: bool);
    /// Turning the camera on didn't work (the other side's app didn't take video): it's off.
    fn on_camera_refused(&self);
    /// Group calls: everyone else's sound, mixed: 16 kHz mono 16-bit PCM, little-endian bytes,
    /// usually 20 ms (it keeps coming, silent when nobody speaks), to play as it comes.
    fn on_group_audio(&self, pcm: Vec<u8>);
    /// Group calls: everyone else, whenever anything about them changes. `video_call`: cameras
    /// can be on (a voice call stays one); `hand_raised`: the user's own hand.
    fn on_participants(
        &self,
        participants: Vec<WhatsAppCallParticipant>,
        video_call: bool,
        hand_raised: bool,
    );
    /// Group calls: one picture from `participant`'s camera or shared screen, as
    /// [`Self::on_video`].
    fn on_participant_video(&self, participant: String, data: Vec<u8>, keyframe: bool, rotation: u32);
    /// Group calls: `participant` reacted with `emoji` (`None`: their reaction went).
    fn on_reaction(&self, participant: String, emoji: Option<String>);
    /// Calls with one person: the other side muted (or unmuted) their microphone.
    fn on_peer_muted(&self, muted: bool);
    /// The others' sound stopped coming through (`true`: a "poor connection" hint), or came
    /// back (`false`).
    fn on_connection_poor(&self, poor: bool);
}

/// Told how a ringing WhatsApp call stopped ringing.
#[uniffi::export(foreign)]
pub trait WhatsAppRingListener: Send + Sync {
    fn on_ring_end(&self, end: WhatsAppRingEnd);
}

struct Events {
    listener: Arc<dyn WhatsAppCallListener>,
    /// The desktop's own sound, once started: it gets the other side's audio instead of the app.
    sound: Sound,
    /// The desktop's own video, once started: it gets the others' pictures instead of the app.
    video: Video,
}

impl CallEvents for Events {
    fn state(&self, state: CallStatus) {
        if matches!(state, CallStatus::Ended { .. }) {
            self.sound.stop();
            self.video.stop();
        }
        self.listener.on_state(match state {
            CallStatus::Ringing => WhatsAppCallState::Ringing,
            CallStatus::Connected => WhatsAppCallState::Connected,
            CallStatus::Ended { reason } => WhatsAppCallState::Ended {
                reason: reason.map(|reason| match reason {
                    CallEnd::Declined => WhatsAppCallEnd::Declined,
                    CallEnd::NoAnswer => WhatsAppCallEnd::NoAnswer,
                    CallEnd::ConnectionLost => WhatsAppCallEnd::ConnectionLost,
                    CallEnd::Unsupported => WhatsAppCallEnd::Unsupported,
                }),
            },
        });
    }

    fn audio(&self, packet: Vec<u8>) {
        if !self.sound.play_packet(&packet) {
            self.listener.on_audio(packet);
        }
    }

    fn video(&self, picture: Picture) {
        let Some(picture) = self.video.receive(PEER, picture) else {
            return;
        };
        self.listener
            .on_video(picture.data, picture.keyframe, u32::from(picture.rotation) * 90);
    }

    fn keyframe_needed(&self) {
        if !self.video.keyframe_needed() {
            self.listener.on_keyframe_needed();
        }
    }

    fn peer_video(&self, on: bool) {
        self.listener.on_peer_video(on);
    }

    fn camera_refused(&self) {
        self.listener.on_camera_refused();
    }

    fn pcm(&self, pcm: Vec<i16>) {
        if !self.sound.play_pcm(&pcm) {
            self.listener
                .on_group_audio(pcm.iter().flat_map(|s| s.to_le_bytes()).collect());
        }
    }

    fn roster(&self, roster: Roster) {
        let participants = roster
            .people
            .into_iter()
            .inspect(|p: &Participant| {
                // Someone not in the call any more: their picture goes.
                if matches!(p.state, ParticipantState::Away) {
                    self.video.forget(&p.key);
                }
            })
            .map(|p: Participant| WhatsAppCallParticipant {
                key: p.key,
                person_id: p.person,
                name: p.name,
                state: match p.state {
                    ParticipantState::InCall => WhatsAppParticipantState::InCall,
                    ParticipantState::Ringing => WhatsAppParticipantState::Ringing,
                    ParticipantState::Away => WhatsAppParticipantState::Away,
                },
                video: p.video,
                screen_sharing: p.screen,
                hand_raised: p.hand_raised,
                muted: p.muted,
            })
            .collect();
        self.listener
            .on_participants(participants, roster.video_call, roster.hand_raised);
    }

    fn participant_video(&self, key: String, picture: Picture) {
        let Some(picture) = self.video.receive(&key, picture) else {
            return;
        };
        self.listener.on_participant_video(
            key,
            picture.data,
            picture.keyframe,
            u32::from(picture.rotation) * 90,
        );
    }

    fn reaction(&self, key: String, emoji: Option<String>) {
        self.listener.on_reaction(key, emoji);
    }

    fn peer_muted(&self, muted: bool) {
        self.listener.on_peer_muted(muted);
    }

    fn connection_poor(&self, poor: bool) {
        self.listener.on_connection_poor(poor);
    }
}

/// A WhatsApp call this device is in. Feed it the microphone with [`Self::send_audio`] and the
/// camera with [`Self::send_video`]; it ends with [`Self::hang_up`] or from the other side (the
/// listener hears `Ended` either way).
#[derive(uniffi::Object)]
pub struct WhatsAppCall {
    call: Arc<NativeCall>,
    sound: Sound,
    video: Video,
}

impl Drop for WhatsAppCall {
    fn drop(&mut self) {
        self.sound.stop();
        self.video.stop();
    }
}

#[uniffi::export]
impl WhatsAppCall {
    /// Microphone audio: 16 kHz mono 16-bit PCM, little-endian bytes, any length (60 ms, 1920
    /// bytes, makes one packet). Dropped until the other side answers.
    pub fn send_audio(&self, pcm: Vec<u8>) {
        let samples: Vec<i16> = pcm
            .as_chunks::<2>()
            .0
            .iter()
            .map(|b| i16::from_le_bytes(*b))
            .collect();
        self.call.send_audio(&samples);
    }

    /// One picture from the camera: an H.264 access unit (Annex-B, Constrained Baseline;
    /// keyframes with their SPS and PPS), upright, captured at `timestamp_us` (microseconds, any
    /// steady clock). `false` when it was dropped: make the next one a keyframe.
    pub fn send_video(&self, data: Vec<u8>, timestamp_us: u64) -> bool {
        // The 90 kHz RTP clock, wrapping.
        #[allow(clippy::cast_possible_truncation)]
        let timestamp = (timestamp_us.wrapping_mul(9) / 100) as u32;
        self.call.send_video(data, timestamp)
    }

    /// Turns our video on (a voice call becomes a video call; in a group call only a video call's
    /// cameras can go on) or off: the camera's, or the screen's pictures (sent the same way; with
    /// one person this is how a screen is shared).
    pub fn set_camera(&self, on: bool) {
        self.call.set_camera(on);
    }

    /// Group calls: shares the screen (its pictures go through [`Self::send_video`]; the others
    /// are told it's a screen) or stops sharing it, turning our video off. With one person it's
    /// [`Self::set_camera`].
    pub fn set_screen_share(&self, on: bool) {
        self.call.set_screen_share(on);
    }

    /// Asks the other side for a keyframe (the decoder lost pictures; in a group call everyone
    /// is asked).
    pub fn request_keyframe(&self) {
        self.call.request_keyframe();
    }

    /// Whether it's a group call (the listener hears `on_group_audio` and the participants).
    pub fn is_group(&self) -> bool {
        self.call.is_group()
    }

    /// Tells the others whether the microphone is muted (keep sending silence either way). With
    /// the core's own sound ([`Self::start_device_audio`]) it also sends silence instead of the
    /// microphone.
    pub fn set_muted(&self, muted: bool) {
        self.call.set_muted(muted);
        self.sound.set_muted(muted);
    }

    /// The desktop: the core records the computer's microphone into the call and plays the
    /// others on its speakers (echo cancelled), instead of the app with [`Self::send_audio`] and
    /// the listener's audio. "Unsupported" on Android, whose app does it.
    pub fn start_device_audio(&self) -> Result<(), CoreError> {
        self.sound.start(Arc::downgrade(&self.call))
    }

    /// Group calls: raises or lowers the user's hand.
    pub async fn set_hand_raised(&self, raised: bool) -> Result<(), CoreError> {
        let call = self.call.clone();
        runtime::run(async move { call.set_hand_raised(raised).await }).await
    }

    /// Group calls: shows an emoji to everyone (an empty one takes the user's back).
    pub fn send_reaction(&self, emoji: String) -> Result<(), CoreError> {
        self.call.send_reaction(emoji)
    }

    /// Group calls: rings `person` into the call: a participant's `key` (who left or didn't
    /// answer), or a group member's id (who isn't in the call's list).
    pub async fn ring(&self, person: String) -> Result<(), CoreError> {
        let call = self.call.clone();
        runtime::run(async move { call.ring(&person).await }).await
    }

    /// Ends the call (leaves a group call); the others see it.
    pub fn hang_up(&self) {
        self.call.hang_up();
        self.sound.stop();
        self.video.stop();
    }

    /// The desktop: the core decodes the others' pictures ([`Self::video_frame`]) and sends the
    /// computer's camera or screen ([`Self::set_device_camera`], [`Self::set_device_screen`]),
    /// instead of the app with [`Self::send_video`] and the listener's pictures. "Unsupported" on
    /// Android, whose app does it.
    pub fn start_device_video(&self) -> Result<(), CoreError> {
        self.video.start(Arc::downgrade(&self.call))
    }

    /// The desktop: sends the computer's camera (a voice call asks to become a video call), or
    /// stops.
    pub async fn set_device_camera(self: Arc<Self>, on: bool) -> Result<(), CoreError> {
        let (video, call) = (self.video.clone(), self.call.clone());
        runtime::run(async move {
            tokio::task::spawn_blocking(move || video.camera(&call, on))
                .await
                .map_err(|e| CoreError::unsupported(format!("the camera didn't start: {e}")))?
        })
        .await
    }

    /// The desktop: switches to the next camera while it's sent (with several).
    pub async fn flip_device_camera(self: Arc<Self>) -> Result<(), CoreError> {
        let (video, call) = (self.video.clone(), self.call.clone());
        runtime::run(async move {
            tokio::task::spawn_blocking(move || video.flip_camera(&call))
                .await
                .map_err(|e| CoreError::unsupported(format!("the camera didn't start: {e}")))?
        })
        .await
    }

    /// The desktop: the sound outputs the call can play on.
    pub fn audio_outputs(&self) -> Vec<CallAudioOutput> {
        #[cfg(desktop_calls)]
        {
            estuary_desktop_calls::DeviceAudio::outputs()
                .into_iter()
                .map(|o| CallAudioOutput {
                    id: o.id,
                    name: o.name,
                })
                .collect()
        }
        #[cfg(not(desktop_calls))]
        {
            Vec::new()
        }
    }

    /// The desktop: plays the call on output `id` (from [`Self::audio_outputs`]).
    pub fn set_audio_output(&self, id: String) {
        self.sound.set_output(id);
    }

    /// The desktop: shares `source` in place of the camera (a group is told it's a screen), or
    /// stops sharing.
    pub async fn set_device_screen(
        self: Arc<Self>,
        source: Option<ScreenShareSource>,
    ) -> Result<(), CoreError> {
        let (video, call) = (self.video.clone(), self.call.clone());
        runtime::run(async move {
            tokio::task::spawn_blocking(move || video.screen(&call, source))
                .await
                .map_err(|e| CoreError::unsupported(format!("the screen can't be shared: {e}")))?
        })
        .await
    }

    /// The desktop: the latest picture of `key` (a group call's participant key, "peer" for the
    /// other person, "" for our camera) after `after`, scaled down to fit `max_width` ×
    /// `max_height`. For the call screen to ask each time it draws.
    pub fn video_frame(
        &self,
        key: String,
        after: u64,
        max_width: u32,
        max_height: u32,
    ) -> Option<CallVideoFrame> {
        self.video.frame(&key, after, max_width, max_height)
    }

    /// The desktop: how long ago `key`'s latest picture came (see [`Self::video_frame`]).
    pub fn video_age_ms(&self, key: String) -> Option<u64> {
        self.video.age_ms(&key)
    }
}

#[uniffi::export]
impl EstuaryCore {
    /// Calls the person of the direct WhatsApp chat `chat`, or everyone in the WhatsApp group
    /// `chat` (up to 32); `video`: a video call (send the camera from the start). The listener
    /// hears it ring, connect (someone answered) and end. Fails if a WhatsApp call is going on
    /// already.
    pub async fn whatsapp_start_call(
        &self,
        chat: ChatRef,
        video: bool,
        listener: Arc<dyn WhatsAppCallListener>,
    ) -> Result<Arc<WhatsAppCall>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let sound = Sound::default();
            let pictures = Video::default();
            let network = shared.accounts.get(&chat.account_id)?;
            let call = whatsapp(&network)?
                .start_call(
                    &chat.id,
                    video,
                    Arc::new(Events {
                        listener,
                        sound: sound.clone(),
                        video: pictures.clone(),
                    }),
                )
                .await?;
            Ok(Arc::new(WhatsAppCall {
                call,
                sound,
                video: pictures,
            }))
        })
        .await
    }

    /// Joins the call of WhatsApp call link `link` with account `account_id` (as `chat` would be
    /// called); `video`: with the camera on, in a video call. Its maker may have people wait to
    /// be let in.
    pub async fn whatsapp_join_call_link(
        &self,
        account_id: String,
        link: String,
        video: bool,
        listener: Arc<dyn WhatsAppCallListener>,
    ) -> Result<Arc<WhatsAppCall>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let sound = Sound::default();
            let pictures = Video::default();
            let network = shared.accounts.get(&account_id)?;
            let call = whatsapp(&network)?
                .join_call_link(
                    &link,
                    video,
                    Arc::new(Events {
                        listener,
                        sound: sound.clone(),
                        video: pictures.clone(),
                    }),
                )
                .await?;
            Ok(Arc::new(WhatsAppCall {
                call,
                sound,
                video: pictures,
            }))
        })
        .await
    }

    /// A new WhatsApp call link of account `account_id` (`video`: for a video call), to share.
    pub async fn whatsapp_create_call_link(
        &self,
        account_id: String,
        video: bool,
    ) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.create_call_link(video).await
        })
        .await
    }

    /// Answers the WhatsApp call `call_id` (an `IncomingCall`'s `event_id`) ringing in `chat`
    /// (a direct chat, or a group for a group call); `video`: with the camera on, when it's a
    /// video call (the others' video shows either way).
    pub async fn whatsapp_answer_call(
        &self,
        chat: ChatRef,
        call_id: String,
        video: bool,
        listener: Arc<dyn WhatsAppCallListener>,
    ) -> Result<Arc<WhatsAppCall>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let sound = Sound::default();
            let pictures = Video::default();
            let network = shared.accounts.get(&chat.account_id)?;
            let call = whatsapp(&network)?
                .answer_call(
                    &call_id,
                    video,
                    Arc::new(Events {
                        listener,
                        sound: sound.clone(),
                        video: pictures.clone(),
                    }),
                )
                .await?;
            Ok(Arc::new(WhatsAppCall {
                call,
                sound,
                video: pictures,
            }))
        })
        .await
    }

    /// Declines the WhatsApp call `call_id` ringing in `chat`, so the caller stops ringing this
    /// device (their phone may go on ringing).
    pub async fn whatsapp_decline_call(
        &self,
        chat: ChatRef,
        call_id: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            whatsapp(&network)?.decline_call(&call_id).await
        })
        .await
    }

    /// Tells `listener` how the WhatsApp call `call_id` ringing in `chat` stops ringing: the
    /// caller gave up, or another of the user's devices answered or declined it. Nothing is told
    /// when it's answered or declined here; cancel the handle then.
    pub fn whatsapp_watch_ringing(
        &self,
        chat: ChatRef,
        call_id: String,
        listener: Arc<dyn WhatsAppRingListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        let network = self.shared.accounts.get(&chat.account_id)?;
        whatsapp(&network)?;
        Ok(TaskHandle::new(runtime::handle().spawn(async move {
            let Ok(account) = whatsapp(&network) else {
                return;
            };
            let end = account.ring_end(&call_id).await;
            listener.on_ring_end(match end {
                RingEnd::Missed => WhatsAppRingEnd::Missed,
                RingEnd::AnsweredElsewhere => WhatsAppRingEnd::AnsweredElsewhere,
                RingEnd::DeclinedElsewhere => WhatsAppRingEnd::DeclinedElsewhere,
            });
        })))
    }
}
