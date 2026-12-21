//! Native voice and video calls, with one person or a group. whatsapp-rust's voip runtime does the
//! signalling, the relays and the media encryption; the app records and plays the audio, and
//! encodes and decodes video. In a call with one person the microphone (16 kHz mono PCM from the
//! app) is encoded here with libopus the way WhatsApp's apps do it: one 60 ms SILK frame per
//! packet, 24 kbit/s. (Android's own encoder makes 20 ms frames, which WhatsApp receives but
//! doesn't play.) Incoming audio is passed on as it comes: 60 ms Opus packets, which Android's
//! decoder plays. Group calls are in [`group`]: there the library encodes the microphone the same
//! way, and decodes and mixes everyone else into one sound.
//!
//! Video is H.264 both ways (Annex-B access units; the app's encoder sends upright pictures, so no
//! rotation is announced). The camera can go on and off during a call: a voice call asks the other
//! side to switch to video, and their asking is accepted at once (WhatsApp's apps do the same; the
//! request times out in 5 s), with our own camera left off until the user turns it on.
//!
//! Offers ring through [`Network::incoming_calls`](estuary_base::networks::Network): an
//! `IncomingCall` whose `event_id` is the call id. [`WhatsAppNetwork::ring_end`] says how one
//! stopped ringing (unless it was answered or declined here). One call at a time.

mod group;

pub use group::{Participant, ParticipantState, Roster};

use std::{
    collections::HashMap,
    sync::{
        Arc, Mutex as StdMutex, Weak,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

use bytes::Bytes;
use tokio::sync::{Notify, broadcast};
use tracing::{debug, info, warn};
use whatsapp_rust::{
    Client, Jid,
    types::call::{CallAction, IncomingCall as WaCall},
    voip::{
        AudioCodec, AudioFormat, CallEvent, CallHandle, EncodedAudioFrame, KeyframeUrgency,
        TimedVideoFrame, VIDEO_UPGRADE_TIMEOUT, VideoFrame, VideoSource, VideoState,
        VideoUpgradeToken,
    },
    wacore::stanza::call::{
        REJECT_REASON_BUSY, RelayLatencyParams, TERMINATE_REASON_ACCEPTED_ELSEWHERE,
        TERMINATE_REASON_REJECTED_ELSEWHERE, TransportParams, build_relay_latency,
        build_transport,
    },
    wacore::voip_control::relay_parse::get_media_relay_endpoint,
    wacore_binary::{JidExt, Node},
};

use whatsapp_rust::voip::audio::{WA_FRAME_SAMPLES, WaOpusEncoder};

use super::{
    WhatsAppNetwork,
    call_log::CallEntry,
    locked, person_label,
};
use estuary_base::{
    api::types::{CallOutcome, ChatRef, IncomingCall, NetworkKind},
    error::CoreError,
};

/// How long an offer rings at most (the caller gives up sooner, WhatsApp rings ~45 s).
const RING_MS: u64 = 60_000;
/// Our own call ends unanswered after this.
const OUTGOING_RING: Duration = Duration::from_secs(50);
/// Microphone packets waiting to go out (60 ms each): any more and the newest are dropped.
const SEND_QUEUE: usize = 3;
/// Packets received, waiting for the app.
const PLAY_QUEUE: usize = 8;
/// WhatsApp's native Opus profile: 16 kHz, one packet per 60 ms.
const FORMAT: AudioFormat = AudioFormat::OPUS_16KHZ_60MS;
/// Camera pictures waiting to go out: any more and the newest are dropped (the app then makes a
/// keyframe, so the other side doesn't decode from a missing picture).
const VIDEO_SEND_QUEUE: usize = 3;
/// Pictures received, waiting for the app.
const VIDEO_PLAY_QUEUE: usize = 8;
/// RTP clock ticks between pictures at 15 fps (pictures carry their own capture times; this is
/// only the cadence the library is told).
const VIDEO_STRIDE: u32 = 90_000 / 15;

/// What the app hears about a call it's in (on core threads: return quickly).
pub trait CallEvents: Send + Sync {
    fn state(&self, state: CallStatus);
    /// One Opus packet from the other side (16 kHz mono), to decode and play.
    fn audio(&self, packet: Vec<u8>);
    /// One picture from the other side's camera, to decode and show.
    fn video(&self, picture: Picture);
    /// Our camera's encoder must make a keyframe (the call can't send before one, or the other
    /// side lost pictures).
    fn keyframe_needed(&self);
    /// The other side's camera went on or off.
    fn peer_video(&self, on: bool);
    /// Turning our camera on didn't work (the other side didn't take video): it's off again.
    fn camera_refused(&self);
    /// Group calls: everyone else's sound, mixed (16 kHz mono PCM, usually 20 ms), to play.
    fn pcm(&self, pcm: Vec<i16>);
    /// Group calls: who's in the call and who's still being rung, whenever that changes.
    fn roster(&self, roster: Roster);
    /// Group calls: one picture from someone's camera or shared screen (`key`: whose, as in the
    /// roster).
    fn participant_video(&self, key: String, picture: Picture);
    /// Group calls: someone reacted (`None`: their reaction went).
    fn reaction(&self, key: String, emoji: Option<String>);
    /// Calls with one person: they muted or unmuted their microphone.
    fn peer_muted(&self, _muted: bool) {}
    /// Their sound stopped coming through (`true`), or came back (`false`).
    fn connection_poor(&self, _poor: bool) {}
}

/// One H.264 access unit from the other side.
#[derive(Debug, Clone)]
pub struct Picture {
    /// Annex-B (start codes included).
    pub data: Vec<u8>,
    /// Starts a new sequence (IDR, SPS, PPS): a decoder can start here.
    pub keyframe: bool,
    /// Quarter turns to rotate it by, clockwise, 0..=3.
    pub rotation: u8,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CallStatus {
    /// Our call rings at the other side.
    Ringing,
    /// Both sides are in the call.
    Connected,
    /// Over; `reason` says why when it wasn't just someone hanging up.
    Ended { reason: Option<CallEnd> },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CallEnd {
    /// The other side declined.
    Declined,
    /// Nobody answered.
    NoAnswer,
    /// The connection to WhatsApp's relay failed or was lost.
    ConnectionLost,
    /// The other side's app can't do this kind of call.
    Unsupported,
}

/// How an offer stopped ringing.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RingEnd {
    /// The caller gave up.
    Missed,
    /// Answered on another of the user's devices.
    AnsweredElsewhere,
    /// Declined on another of the user's devices.
    DeclinedElsewhere,
}

/// Signalling about a call, for whoever follows it.
#[derive(Debug, Clone)]
enum Signal {
    Accepted(String),
    /// Declined (not just one device being busy).
    Rejected(String),
    Terminated {
        call_id: String,
        reason: Option<String>,
    },
    Missed(String),
    Elsewhere {
        call_id: String,
        accepted: bool,
    },
}

impl Signal {
    fn call_id(&self) -> &str {
        match self {
            Self::Accepted(id) | Self::Rejected(id) | Self::Missed(id) => id,
            Self::Terminated { call_id, .. } | Self::Elsewhere { call_id, .. } => call_id,
        }
    }
}

/// One account's calls.
pub(crate) struct Calls {
    /// Offers ringing now, by call id.
    ringing: StdMutex<HashMap<String, Arc<WaCall>>>,
    /// Offers, until their call is in its chat (see `call_log`), by call id.
    offered: StdMutex<HashMap<String, Offered>>,
    /// Group calls offered (their call ids): put in their group when they stop ringing, never
    /// in the chat of whoever WhatsApp says rang.
    group_offers: StdMutex<std::collections::HashSet<String>>,
    signals: broadcast::Sender<Signal>,
    offers: broadcast::Sender<IncomingCall>,
    /// A call is going on here.
    busy: Arc<AtomicBool>,
}

/// A call offered to the user, to put in its chat once it's over.
#[derive(Debug, Clone)]
struct Offered {
    /// The caller's direct chat, or the group the call is in.
    chat: String,
    /// Who rang the user.
    caller: String,
    is_group: bool,
    video: bool,
    at_ms: i64,
}

impl Offered {
    fn entry(self, call_id: &str, outcome: CallOutcome) -> CallEntry {
        CallEntry {
            call_id: call_id.to_owned(),
            caller: Some(self.caller),
            chat: self.chat,
            is_group: self.is_group,
            video: self.video,
            outcome,
            duration_secs: None,
            at_ms: self.at_ms,
        }
    }
}

/// What a call of ours puts in its chat when it's over.
struct LogTo {
    network: Weak<WhatsAppNetwork>,
    call_id: String,
    chat: String,
    /// `chat` is a group.
    is_group: bool,
    /// Who called when it was someone else; `None` for the user's own call.
    caller: Option<String>,
    video: bool,
    at_ms: i64,
}

impl Calls {
    pub(crate) fn new() -> Self {
        Self {
            ringing: StdMutex::new(HashMap::new()),
            offered: StdMutex::new(HashMap::new()),
            group_offers: StdMutex::new(std::collections::HashSet::new()),
            signals: broadcast::channel(32).0,
            offers: broadcast::channel(8).0,
            busy: Arc::new(AtomicBool::new(false)),
        }
    }

    pub(crate) fn offers(&self) -> broadcast::Receiver<IncomingCall> {
        self.offers.subscribe()
    }

    fn signal(&self, signal: Signal) {
        let _ = self.signals.send(signal);
    }

    /// Marks a call as going on; fails if one already is.
    fn claim(&self) -> Result<(), CoreError> {
        if self.busy.swap(true, Ordering::SeqCst) {
            return Err(CoreError::invalid_argument("already in a WhatsApp call"));
        }
        Ok(())
    }
}

/// The answering side's half of the relay election, after answering a call with one person:
/// `<relaylatency>` for the relay our media dials, then our `<transport>` (round 1 over the relay,
/// as the phone sends it). whatsapp-rust sends these only as the caller (its #1098, #1794); without
/// them WhatsApp's relay carried no media to or from a device that answered, and answered calls
/// were silent both ways while calls we made worked. Each goes in a `<call>` with an `id`, which
/// the server needs to take it. Mirrors the callee fix on an upstream fork (commit 424a868).
async fn announce_callee_relay(client: &Client, offer: &WaCall, call_id: &str) {
    let CallAction::Offer { call_creator, .. } = &offer.action else {
        return;
    };
    let Some(endpoint) = offer
        .media()
        .and_then(|media| media.relay.as_ref())
        .and_then(get_media_relay_endpoint)
    else {
        warn!("WhatsApp call {call_id}: no relay in the offer to announce");
        return;
    };
    match endpoint.ipv4_te2_bytes {
        Some(address) => {
            let node = build_relay_latency(&RelayLatencyParams {
                call_id,
                to: &offer.from,
                call_creator,
                latency_ms: endpoint.c2r_rtt_ms.unwrap_or(40),
                relay_name: &endpoint.relay_name,
                address_bytes: &address,
                devices: &[],
            });
            send_call_signal(client, node, "relaylatency", call_id).await;
        }
        None => warn!(
            "WhatsApp call {call_id}: relay {} has no address to announce",
            endpoint.relay_name
        ),
    }
    let node = build_transport(&TransportParams {
        call_id,
        to: &offer.from,
        call_creator,
        p2p_cand_round: Some("1"),
        transport_message_type: Some("1"),
        relay_te: None,
    });
    send_call_signal(client, node, "transport", call_id).await;
}

/// Sends a call stanza with an `id` on its `<call>` (the server ignores call signals without one).
async fn send_call_signal(client: &Client, mut node: Node, what: &str, call_id: &str) {
    node.attrs.insert("id", client.generate_message_id().to_string());
    match client.send_node(node).await {
        Ok(()) => info!("WhatsApp call {call_id}: our {what} sent"),
        Err(e) => warn!("WhatsApp call {call_id}: cannot send our {what}: {e}"),
    }
}

impl WhatsAppNetwork {
    /// Call signalling from WhatsApp: offers ring, the rest goes to the calls following it.
    pub(crate) async fn on_call(&self, call: &WaCall) {
        let calls = &self.calls;
        if let CallAction::Transport {
            call_id,
            transport_message_type,
            p2p_cand_round,
            ..
        } = &call.action
        {
            debug!(
                "WhatsApp call {call_id}: transport signal type {transport_message_type:?} round {p2p_cand_round:?}"
            );
        } else {
            info!(
                "WhatsApp call {}: {} signal (offline {})",
                call.action.call_id(),
                call.action.wire_tag(),
                call.offline
            );
        }
        match &call.action {
            CallAction::Offer {
                call_id,
                call_creator,
                caller_pn,
                is_video,
                group_jid,
                ..
            } => {
                let is_group_call = group_jid.is_some() || call.group.is_some();
                // A group call rings in its group; one made for a few people (no group) in the
                // chat with whoever rang.
                let group = group_jid
                    .clone()
                    .or_else(|| call.group.as_ref().and_then(|g| g.group_jid.clone()))
                    .map(|g| g.to_non_ad().to_string());
                // Whoever rang us. WhatsApp sends `caller_pn` for the offer's sender (the stanza's
                // `from`), not for the call's creator, who in a group call made from a link, or one
                // someone added us to, is someone else: 0.8.0 paired the creator with the sender's
                // number, and people merged into one (the store now refuses such a link too). In a
                // group call another device may have rung us (someone in the call adding us): that
                // one, with no number. A sender that isn't a person: the creator, with none either.
                let from = call.from.to_non_ad();
                let person = |jid: &Jid| jid.is_pn() || jid.is_lid();
                let adder = call
                    .participant
                    .as_ref()
                    .map(Jid::to_non_ad)
                    .filter(|sender| is_group_call && person(sender) && sender.user != from.user);
                let caller = match adder {
                    Some(sender) => self.identity(&sender, None).await,
                    None if person(&from) => self.identity(&from, caller_pn.as_ref()).await,
                    None => self.identity(call_creator, None).await,
                };
                let Ok(caller) = caller else {
                    return;
                };
                let chat = group.clone().unwrap_or_else(|| caller.clone());
                if is_group_call {
                    locked(&calls.group_offers).insert(call_id.clone());
                }
                let at_ms = call
                    .timestamp
                    .map_or_else(|| chrono::Utc::now().timestamp_millis(), |t| t.as_millis());
                locked(&calls.offered).insert(
                    call_id.clone(),
                    Offered {
                        chat: chat.clone(),
                        caller: caller.clone(),
                        is_group: group.is_some(),
                        video: *is_video,
                        at_ms,
                    },
                );
                // An offer without our key can't be answered here (a group call's comes from
                // its roster's relay instead, once answered).
                if call.offline || (!is_group_call && call.media().is_none()) {
                    return;
                }
                if calls.busy.load(Ordering::SeqCst) {
                    info!("a WhatsApp call came in during another one; not ringing");
                    return;
                }
                let name = self.name_of(&chat).await;
                let caller_name = if chat == caller {
                    name.clone()
                } else {
                    self.name_of(&caller).await
                };
                locked(&calls.ringing).insert(call_id.clone(), Arc::new(call.clone()));
                let now = u64::try_from(chrono::Utc::now().timestamp_millis()).unwrap_or(0);
                let _ = calls.offers.send(IncomingCall {
                    chat: ChatRef {
                        account_id: self.handle.id().to_string(),
                        network: NetworkKind::WhatsApp,
                        id: chat.clone(),
                    },
                    chat_name: name,
                    chat_avatar: Some(chat),
                    is_direct: group.is_none(),
                    caller_id: caller,
                    caller_name: Some(caller_name),
                    event_id: call_id.clone(),
                    ring: true,
                    video: *is_video,
                    expires_ms: now + RING_MS,
                });
            }
            CallAction::Accept { call_id, .. } => calls.signal(Signal::Accepted(call_id.clone())),
            CallAction::Reject {
                call_id, reason, ..
            } if reason.as_deref() != Some(REJECT_REASON_BUSY) => {
                calls.signal(Signal::Rejected(call_id.clone()));
            }
            CallAction::Terminate {
                call_id, reason, ..
            } => {
                locked(&calls.ringing).remove(call_id);
                calls.signal(Signal::Terminated {
                    call_id: call_id.clone(),
                    reason: reason.clone(),
                });
                // An offer that wasn't answered here.
                let offered = locked(&calls.offered).remove(call_id);
                if let Some(offered) = offered {
                    let outcome = match reason.as_deref() {
                        Some(TERMINATE_REASON_ACCEPTED_ELSEWHERE) => CallOutcome::AnsweredElsewhere,
                        Some(TERMINATE_REASON_REJECTED_ELSEWHERE) => CallOutcome::Declined,
                        _ => CallOutcome::Missed,
                    };
                    self.log_call(offered.entry(call_id, outcome)).await;
                }
            }
            _ => {}
        }
    }

    /// An offer stopped ringing: the caller gave up, or another of our devices took it (also
    /// offers replayed after this device was offline: missed). `from`: the caller, at `at_ms`.
    pub(crate) async fn on_ring_over(
        &self,
        call_id: &str,
        answered_elsewhere: Option<bool>,
        from: &Jid,
        at_ms: i64,
    ) {
        locked(&self.calls.ringing).remove(call_id);
        self.calls.signal(match answered_elsewhere {
            None => Signal::Missed(call_id.to_owned()),
            Some(accepted) => Signal::Elsewhere {
                call_id: call_id.to_owned(),
                accepted,
            },
        });
        let outcome = match answered_elsewhere {
            None => CallOutcome::Missed,
            Some(true) => CallOutcome::AnsweredElsewhere,
            Some(false) => CallOutcome::Declined,
        };
        let offered = locked(&self.calls.offered).remove(call_id);
        let group_call = locked(&self.calls.group_offers).remove(call_id);
        let offered = match offered {
            Some(offered) => offered,
            // Never seen ringing (it came while offline): the caller from the event. A group
            // call is in its group already (or WhatsApp's own call history brings it).
            None if group_call || !(from.is_pn() || from.is_lid()) => return,
            None => match self.identity(from, None).await {
                Ok(chat) => Offered {
                    caller: chat.clone(),
                    chat,
                    is_group: false,
                    video: false,
                    at_ms,
                },
                Err(_) => return,
            },
        };
        self.log_call(offered.entry(call_id, outcome)).await;
    }

    /// The name to show for the person `chat`.
    async fn name_of(&self, chat: &str) -> String {
        let listed = self.chats.borrow().as_ref().and_then(|chats| {
            chats
                .iter()
                .find(|c| c.chat.id == chat)
                .map(|c| c.name.clone())
        });
        if let Some(name) = listed.filter(|n| !n.is_empty()) {
            return name;
        }
        match self.store.contact_name(chat).await {
            Ok(Some(name)) => name,
            _ => person_label(None, chat),
        }
    }

    /// How the offer `call_id` stops ringing. Waits until it does (answering or declining it here
    /// doesn't count: stop waiting then).
    pub async fn ring_end(&self, call_id: &str) -> RingEnd {
        let mut signals = self.calls.signals.subscribe();
        if !locked(&self.calls.ringing).contains_key(call_id) {
            return RingEnd::Missed;
        }
        loop {
            let signal = match signals.recv().await {
                Ok(signal) => signal,
                Err(broadcast::error::RecvError::Lagged(_)) => continue,
                Err(broadcast::error::RecvError::Closed) => return RingEnd::Missed,
            };
            if signal.call_id() != call_id {
                continue;
            }
            match signal {
                Signal::Elsewhere { accepted: true, .. } => return RingEnd::AnsweredElsewhere,
                Signal::Elsewhere {
                    accepted: false, ..
                } => return RingEnd::DeclinedElsewhere,
                Signal::Terminated { reason, .. } => {
                    return match reason.as_deref() {
                        Some(TERMINATE_REASON_ACCEPTED_ELSEWHERE) => RingEnd::AnsweredElsewhere,
                        Some(TERMINATE_REASON_REJECTED_ELSEWHERE) => RingEnd::DeclinedElsewhere,
                        _ => RingEnd::Missed,
                    };
                }
                Signal::Missed(_) => return RingEnd::Missed,
                Signal::Accepted(_) | Signal::Rejected(_) => {}
            }
        }
    }

    /// Calls the person of the direct chat `chat_id`, or the members of the group `chat_id`;
    /// `video`: a video call (the app sends its camera from the start).
    /// Joins the call of WhatsApp call link `link` (`https://call.whatsapp.com/voice/…` or
    /// `/video/…`); `video`: with the camera on, in a video call.
    pub async fn join_call_link(
        &self,
        link: &str,
        video: bool,
        events: Arc<dyn CallEvents>,
    ) -> Result<Arc<NativeCall>, CoreError> {
        let client = self.client()?;
        self.join_link_call(&client, link, video, events).await
    }

    /// A new WhatsApp call link (`video`: for a video call) to share.
    pub async fn create_call_link(&self, video: bool) -> Result<String, CoreError> {
        let client = self.client()?;
        self.new_call_link(&client, video).await
    }

    pub async fn start_call(
        &self,
        chat_id: &str,
        video: bool,
        events: Arc<dyn CallEvents>,
    ) -> Result<Arc<NativeCall>, CoreError> {
        let client = self.client()?;
        let peer: Jid = chat_id
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp id: {e}")))?;
        if peer.is_group() {
            return self.start_group_call(&client, peer, video, events).await;
        }
        if !(peer.is_pn() || peer.is_lid()) {
            return Err(CoreError::unsupported("only people and groups can be called"));
        }
        let encoder = new_encoder()?;
        self.calls.claim()?;
        // Before the offer goes out, so a quick answer isn't missed.
        let signals = self.calls.signals.subscribe();
        let (send, outgoing) = async_channel::bounded::<Bytes>(SEND_QUEUE);
        let (incoming, play) = async_channel::bounded::<EncodedAudioFrame>(PLAY_QUEUE);
        let (camera, pictures) = VideoIo::new();
        let voip = client.voip();
        let mut builder = voip.call(&peer).encoded_audio(FORMAT, outgoing, incoming);
        if video {
            let (source, sink) = camera.endpoints();
            builder = builder.video(source, sink);
        }
        let started = builder.start().await;
        let handle = match started {
            Ok(handle) => handle,
            Err(e) => {
                self.calls.busy.store(false, Ordering::SeqCst);
                return Err(CoreError::network(format!("cannot start the call: {e}")));
            }
        };
        info!("WhatsApp call {} started", handle.call_id());
        let log = LogTo {
            network: self.me.clone(),
            call_id: handle.call_id().to_owned(),
            chat: chat_id.to_owned(),
            is_group: false,
            caller: None,
            video,
            at_ms: chrono::Utc::now().timestamp_millis(),
        };
        Ok(NativeCall::run(
            Setup {
                handle,
                log,
                mic: Mic::opus(encoder, send),
                camera,
                camera_on: video,
                video_attached: video,
                group: false,
                events,
                busy: self.calls.busy.clone(),
                outgoing: true,
            },
            play,
            pictures,
            signals,
        ))
    }

    /// Answers the offer `call_id` (it must still ring); `video`: with the camera on, if it's a
    /// video call (else with voice; the other side's video still shows).
    pub async fn answer_call(
        &self,
        call_id: &str,
        video: bool,
        events: Arc<dyn CallEvents>,
    ) -> Result<Arc<NativeCall>, CoreError> {
        let client = self.client()?;
        let offer = locked(&self.calls.ringing)
            .remove(call_id)
            .ok_or_else(|| CoreError::not_found("the call is over"))?;
        if offer.group.is_some() {
            return self
                .answer_group_call(&client, offer, call_id, video, events)
                .await;
        }
        let encoder = new_encoder()?;
        self.calls.claim()?;
        let signals = self.calls.signals.subscribe();
        let (send, outgoing) = async_channel::bounded::<Bytes>(SEND_QUEUE);
        let (incoming, play) = async_channel::bounded::<EncodedAudioFrame>(PLAY_QUEUE);
        let (camera, pictures) = VideoIo::new();
        let offered_video = matches!(offer.action, CallAction::Offer { is_video: true, .. });
        let voip = client.voip();
        let mut builder = voip.accept(&offer).encoded_audio(FORMAT, outgoing, incoming);
        // A video call is answered with video either way, so its pictures come; without the
        // camera, our direction is stopped right after.
        if offered_video {
            let (source, sink) = camera.endpoints();
            builder = builder.video(source, sink);
        }
        let started = builder.start().await;
        let handle = match started {
            Ok(handle) => handle,
            Err(e) => {
                self.calls.busy.store(false, Ordering::SeqCst);
                return Err(CoreError::network(format!("cannot answer the call: {e}")));
            }
        };
        info!("WhatsApp call {} answered", handle.call_id());
        announce_callee_relay(&client, &offer, call_id).await;
        let offered = locked(&self.calls.offered).remove(call_id);
        let log = LogTo {
            network: self.me.clone(),
            call_id: call_id.to_owned(),
            chat: offered.as_ref().map_or_else(String::new, |o| o.chat.clone()),
            is_group: false,
            caller: offered.as_ref().map(|o| o.caller.clone()),
            video: offered.as_ref().is_some_and(|o| o.video),
            at_ms: offered.map_or_else(|| chrono::Utc::now().timestamp_millis(), |o| o.at_ms),
        };
        let call = NativeCall::run(
            Setup {
                handle,
                log,
                mic: Mic::opus(encoder, send),
                camera,
                camera_on: offered_video && video,
                video_attached: offered_video,
                group: false,
                events,
                busy: self.calls.busy.clone(),
                outgoing: false,
            },
            play,
            pictures,
            signals,
        );
        if offered_video && !video {
            call.set_camera(false);
        }
        Ok(call)
    }

    /// Declines the offer `call_id`, so the caller stops ringing this device.
    pub async fn decline_call(&self, call_id: &str) -> Result<(), CoreError> {
        let Some(offer) = locked(&self.calls.ringing).remove(call_id) else {
            return Ok(());
        };
        self.client()?
            .voip()
            .reject(&offer)
            .await
            .map_err(|e| CoreError::network(format!("cannot decline the call: {e}")))?;
        locked(&self.calls.group_offers).remove(call_id);
        let offered = locked(&self.calls.offered).remove(call_id);
        if let Some(offered) = offered {
            self.log_call(offered.entry(call_id, CallOutcome::Declined))
                .await;
        }
        Ok(())
    }
}

/// WhatsApp's own encoder settings (16 kHz, 60 ms, 24 kbit/s, voice, DTX).
fn new_encoder() -> Result<WaOpusEncoder, CoreError> {
    WaOpusEncoder::new()
        .map_err(|e| CoreError::unsupported(format!("cannot set up the call's audio: {e}")))
}

/// Our camera, as the call reads it: access units with their capture times.
#[derive(Clone)]
struct CameraSource {
    timed: async_channel::Receiver<TimedVideoFrame>,
    /// Only for the trait: the call reads the timed pictures.
    plain: async_channel::Receiver<Vec<u8>>,
}

impl VideoSource for CameraSource {
    fn frames(&self) -> async_channel::Receiver<Vec<u8>> {
        self.plain.clone()
    }

    fn timed_frames(&self) -> Option<async_channel::Receiver<TimedVideoFrame>> {
        Some(self.timed.clone())
    }

    fn rtp_timestamp_stride(&self) -> u32 {
        VIDEO_STRIDE
    }
}

/// A call's video endpoints: the same ones each time video (re)starts.
struct VideoIo {
    send: async_channel::Sender<TimedVideoFrame>,
    source: CameraSource,
    sink: async_channel::Sender<VideoFrame>,
}

impl VideoIo {
    /// The endpoints, and where the other side's pictures arrive.
    fn new() -> (Self, async_channel::Receiver<VideoFrame>) {
        let (send, timed) = async_channel::bounded(VIDEO_SEND_QUEUE);
        let (_, plain) = async_channel::bounded(1);
        let (sink, pictures) = async_channel::bounded(VIDEO_PLAY_QUEUE);
        let io = Self {
            send,
            source: CameraSource { timed, plain },
            sink,
        };
        (io, pictures)
    }

    fn endpoints(&self) -> (CameraSource, async_channel::Sender<VideoFrame>) {
        (self.source.clone(), self.sink.clone())
    }

    /// Forgets pictures from before the camera went off.
    fn drain(&self) {
        while self.source.timed.try_recv().is_ok() {}
    }
}

/// Where the microphone goes.
enum Mic {
    /// A call with one person: encoded here (see the module's notes), with samples waiting for a
    /// whole packet.
    Opus {
        send: async_channel::Sender<Bytes>,
        encoder: StdMutex<(WaOpusEncoder, Vec<i16>)>,
    },
    /// A group call: 60 ms of PCM at a time for the library, which encodes it the same way; with
    /// samples waiting for a whole frame.
    Pcm {
        send: async_channel::Sender<Vec<i16>>,
        pending: StdMutex<Vec<i16>>,
    },
}

impl Mic {
    fn opus(encoder: WaOpusEncoder, send: async_channel::Sender<Bytes>) -> Self {
        Self::Opus {
            send,
            encoder: StdMutex::new((encoder, Vec::with_capacity(WA_FRAME_SAMPLES * 2))),
        }
    }

    fn pcm(send: async_channel::Sender<Vec<i16>>) -> Self {
        Self::Pcm {
            send,
            pending: StdMutex::new(Vec::with_capacity(WA_FRAME_SAMPLES * 2)),
        }
    }
}

/// What a call starts with.
struct Setup {
    handle: CallHandle,
    log: LogTo,
    mic: Mic,
    camera: VideoIo,
    camera_on: bool,
    /// The call was set up with video (its pictures come).
    video_attached: bool,
    group: bool,
    events: Arc<dyn CallEvents>,
    busy: Arc<AtomicBool>,
    outgoing: bool,
}

/// A call this device is in. [`Self::hang_up`] ends it; it also ends from the other side.
pub struct NativeCall {
    handle: CallHandle,
    log: LogTo,
    mic: Mic,
    /// Audio goes out (the other side answered).
    live: AtomicBool,
    /// Packets handed to the call (for the log).
    sent: std::sync::atomic::AtomicU64,
    camera: VideoIo,
    /// The user wants the camera on.
    camera_on: AtomicBool,
    /// Our video is the shared screen (group calls mark it as such).
    screen_on: AtomicBool,
    /// The group was told we share the screen.
    screen_told: AtomicBool,
    /// The call has video endpoints (the other side's pictures can come).
    video_attached: AtomicBool,
    /// One camera change at a time (they wait for signalling).
    camera_change: tokio::sync::Mutex<()>,
    /// Pictures handed to the call (for the log).
    pictures_sent: std::sync::atomic::AtomicU64,
    /// A group call (see [`group`]).
    group: bool,
    /// Group calls: the user muted the microphone (the others are told).
    muted: AtomicBool,
    /// One mute change at a time, so the last one wins.
    mute_change: tokio::sync::Mutex<()>,
    events: Arc<dyn CallEvents>,
    hang_up: Notify,
    busy: Arc<AtomicBool>,
}

impl NativeCall {
    fn new(setup: Setup) -> Arc<Self> {
        Arc::new(Self {
            handle: setup.handle,
            log: setup.log,
            mic: setup.mic,
            live: AtomicBool::new(!setup.outgoing || setup.group),
            sent: std::sync::atomic::AtomicU64::new(0),
            camera: setup.camera,
            camera_on: AtomicBool::new(setup.camera_on),
            screen_on: AtomicBool::new(false),
            screen_told: AtomicBool::new(false),
            video_attached: AtomicBool::new(setup.video_attached),
            camera_change: tokio::sync::Mutex::new(()),
            pictures_sent: std::sync::atomic::AtomicU64::new(0),
            group: setup.group,
            muted: AtomicBool::new(false),
            mute_change: tokio::sync::Mutex::new(()),
            events: setup.events,
            hang_up: Notify::new(),
            busy: setup.busy,
        })
    }

    /// A call with one person, followed until it ends.
    fn run(
        setup: Setup,
        play: async_channel::Receiver<EncodedAudioFrame>,
        pictures: async_channel::Receiver<VideoFrame>,
        signals: broadcast::Receiver<Signal>,
    ) -> Arc<Self> {
        let outgoing = setup.outgoing;
        let call = Self::new(setup);
        estuary_base::runtime::handle().spawn(call.clone().drive(play, pictures, signals, outgoing));
        call
    }

    /// Whether it's a group call.
    pub fn is_group(&self) -> bool {
        self.group
    }

    /// One picture from our camera: an H.264 access unit (Annex-B; keyframes with their SPS and
    /// PPS), `timestamp` its capture time on the 90 kHz clock. `false` when it was dropped (the
    /// network can't keep up): the next one should be a keyframe.
    pub fn send_video(&self, data: Vec<u8>, timestamp: u32) -> bool {
        if !self.camera_on.load(Ordering::Relaxed) {
            return true;
        }
        let picture = TimedVideoFrame::builder()
            .data(data)
            .timestamp(timestamp)
            .build();
        let sent = self.camera.send.try_send(picture).is_ok();
        if sent && self.pictures_sent.fetch_add(1, Ordering::Relaxed) == 0 {
            debug!("WhatsApp call {}: first picture out", self.handle.call_id());
        }
        sent
    }

    /// Asks the other side for a keyframe (our decoder lost track).
    pub fn request_keyframe(&self) {
        self.handle
            .request_peer_keyframe(KeyframeUrgency::Coalesced);
    }

    /// Turns our camera on or off. On: the call becomes a video call if it wasn't (the other
    /// side's app switches; if it doesn't, the listener hears `camera_refused`). In a group call
    /// only a video call's cameras can go on.
    pub fn set_camera(self: &Arc<Self>, on: bool) {
        self.set_video(on, false);
    }

    /// Shares the screen (its pictures come through [`Self::send_video`] like the camera's) or
    /// stops it, turning our video off. A group is told the video is a shared screen; a call
    /// with one person just gets the pictures (WhatsApp marks a shared screen only in groups).
    pub fn set_screen_share(self: &Arc<Self>, on: bool) {
        self.set_video(on, true);
    }

    /// Our video on or off; `screen`: it's the shared screen.
    fn set_video(self: &Arc<Self>, on: bool, screen: bool) {
        let screen = on && screen && self.group;
        self.camera_on.store(on, Ordering::SeqCst);
        self.screen_on.store(screen, Ordering::SeqCst);
        let call = self.clone();
        estuary_base::runtime::handle().spawn(async move {
            let _change = call.camera_change.lock().await;
            // Changed again meanwhile: that change follows.
            if call.camera_on.load(Ordering::SeqCst) != on
                || call.screen_on.load(Ordering::SeqCst) != screen
            {
                return;
            }
            let call_id = call.handle.call_id().to_owned();
            if !on {
                call.tell_screen(false).await;
                if let Err(e) = call.handle.stop_video().await {
                    warn!("WhatsApp call {call_id}: cannot stop the camera: {e}");
                }
                return;
            }
            // Already sending (the screen instead of the camera, or the camera again) or not.
            if call.handle.video_states().map(|(ours, _)| ours) != Some(VideoState::Enabled)
                && !call.video_on(&call_id).await
            {
                return;
            }
            call.tell_screen(screen).await;
        });
    }

    /// Turns our video direction on (under `camera_change`). `false` when it can't be: it's off
    /// again, and the listener heard `camera_refused`.
    async fn video_on(self: &Arc<Self>, call_id: &str) -> bool {
        self.camera.drain();
        let (source, sink) = self.camera.endpoints();
        // Back on in a video call; else the call switches to video (a group call can't).
        let upgrade = match self.handle.resume_video(source, sink).await {
            Ok(()) => false,
            Err(resume) => {
                let (source, sink) = self.camera.endpoints();
                match self.handle.start_video(source, sink).await {
                    Ok(()) => !self.group,
                    Err(e) => {
                        warn!("WhatsApp call {call_id}: cannot turn the camera on: {resume}; {e}");
                        self.camera_on.store(false, Ordering::SeqCst);
                        self.screen_on.store(false, Ordering::SeqCst);
                        self.events.camera_refused();
                        return false;
                    }
                }
            }
        };
        self.video_attached.store(true, Ordering::SeqCst);
        info!("WhatsApp call {call_id}: camera on (switching to video: {upgrade})");
        if upgrade {
            // Unanswered, the library stops our video after its timeout, silently.
            let call = self.clone();
            let call_id = call_id.to_owned();
            estuary_base::runtime::handle().spawn(async move {
                tokio::time::sleep(VIDEO_UPGRADE_TIMEOUT + Duration::from_secs(1)).await;
                let ours = call.handle.video_states().map(|(ours, _)| ours);
                if call.camera_on.load(Ordering::SeqCst) && ours != Some(VideoState::Enabled) {
                    info!("WhatsApp call {call_id}: switching to video not taken ({ours:?})");
                    call.camera_on.store(false, Ordering::SeqCst);
                    call.events.camera_refused();
                }
            });
        }
        true
    }

    /// Tells a group whether our video is the shared screen (once per change; nothing for a call
    /// with one person).
    async fn tell_screen(&self, screen: bool) {
        if !self.group || self.screen_told.load(Ordering::SeqCst) == screen {
            return;
        }
        let told = if screen {
            self.handle.start_screen_share(None).await
        } else {
            self.handle.stop_screen_share().await
        };
        match told {
            Ok(()) => self.screen_told.store(screen, Ordering::SeqCst),
            Err(e) => warn!(
                "WhatsApp call {}: cannot tell the group about the shared screen: {e}",
                self.handle.call_id()
            ),
        }
    }

    /// The other side asked to switch to video: their pictures come, our camera stays as it is.
    async fn take_video(self: Arc<Self>, request: VideoUpgradeToken) {
        let _change = self.camera_change.lock().await;
        let call_id = self.handle.call_id().to_owned();
        let (source, sink) = self.camera.endpoints();
        if let Err(e) = self.handle.accept_video(request, source, sink).await {
            warn!("WhatsApp call {call_id}: cannot take the other side's video: {e}");
            return;
        }
        info!("WhatsApp call {call_id}: switched to video by the other side");
        if !self.camera_on.load(Ordering::SeqCst)
            && let Err(e) = self.handle.stop_video().await
        {
            warn!("WhatsApp call {call_id}: cannot keep the camera off: {e}");
        }
    }

    /// Microphone audio: 16 kHz mono 16-bit PCM, any length (encoded once 60 ms are in). Dropped
    /// until the other side answers, and when the network can't keep up.
    pub fn send_audio(&self, pcm: &[i16]) {
        let (send, encoder) = match &self.mic {
            Mic::Opus { send, encoder } => (send, encoder),
            Mic::Pcm { send, pending } => {
                let mut pending = locked(pending);
                pending.extend_from_slice(pcm);
                while pending.len() >= WA_FRAME_SAMPLES {
                    let frame: Vec<i16> = pending.drain(..WA_FRAME_SAMPLES).collect();
                    if send.try_send(frame).is_ok() {
                        self.sent.fetch_add(1, Ordering::Relaxed);
                    }
                }
                return;
            }
        };
        let mut encoder = locked(encoder);
        let (opus, pending) = &mut *encoder;
        if !self.live.load(Ordering::Relaxed) {
            pending.clear();
            return;
        }
        pending.extend_from_slice(pcm);
        while pending.len() >= WA_FRAME_SAMPLES {
            let packet = opus.encode(&pending[..WA_FRAME_SAMPLES]);
            pending.drain(..WA_FRAME_SAMPLES);
            let packet = match packet {
                Ok(packet) => packet,
                Err(e) => {
                    warn!("cannot encode the microphone: {e}");
                    continue;
                }
            };
            let (len, toc) = (packet.len(), packet.first().copied().unwrap_or(0));
            if send.try_send(Bytes::from(packet)).is_ok()
                && self.sent.fetch_add(1, Ordering::Relaxed) < 3
            {
                debug!("WhatsApp call: packet out: {len} bytes, TOC {toc:#04x}");
            }
        }
    }

    /// Ends the call; the other side sees it end. The listener hears `Ended` once it is.
    pub fn hang_up(&self) {
        self.hang_up.notify_one();
    }

    /// Follows the call until it ends, passing on its audio and how it goes.
    async fn drive(
        self: Arc<Self>,
        play: async_channel::Receiver<EncodedAudioFrame>,
        pictures: async_channel::Receiver<VideoFrame>,
        mut signals: broadcast::Receiver<Signal>,
        outgoing: bool,
    ) {
        let events = self.events.clone();
        let call_id = self.handle.call_id().to_owned();
        let Some(mut media) = self.handle.take_events() else {
            warn!("WhatsApp call {call_id}: its events were taken already");
            return;
        };
        let mut answered = !outgoing;
        // When both sides were in it, for how long it lasted.
        let mut connected_at = (!outgoing).then(std::time::Instant::now);
        let (mut media_open, mut play_open, mut pictures_open) = (true, true, true);
        // Their sound stopped coming through (and the app was told).
        let mut poor = false;
        events.state(if outgoing {
            CallStatus::Ringing
        } else {
            CallStatus::Connected
        });
        let unanswered = tokio::time::sleep(OUTGOING_RING);
        tokio::pin!(unanswered);
        // How the media goes, logged every few seconds in debug builds (counts only, no content).
        let mut report = tokio::time::interval(Duration::from_secs(5));
        let (mut opus, mut other, mut sent_before) = (0u64, 0u64, 0u64);
        let (mut received_pictures, mut pictures_before) = (0u64, 0u64);
        // The other side's RTCP: whether it gets our audio (the highest packet it has had from us).
        let (mut rtcp, mut their_view) = (0u64, String::new());
        // Why it ended, and whether the other side ended it (then there's nobody to tell).
        let (reason, by_them) = loop {
            tokio::select! {
                signal = signals.recv() => match signal {
                    Ok(signal) if signal.call_id() == call_id => match signal {
                        Signal::Accepted(_) if !answered => {
                            info!("WhatsApp call {call_id} answered by the other side");
                            answered = true;
                            connected_at = Some(std::time::Instant::now());
                            self.live.store(true, Ordering::Relaxed);
                            events.state(CallStatus::Connected);
                        }
                        Signal::Rejected(_) => break (Some(CallEnd::Declined), true),
                        Signal::Terminated { .. } => break (None, true),
                        _ => {}
                    },
                    Ok(_) | Err(broadcast::error::RecvError::Lagged(_)) => {}
                    Err(broadcast::error::RecvError::Closed) => break (None, false),
                },
                event = media.recv(), if media_open => match event {
                    Ok(CallEvent::AudioFormatMismatch { expected_rate, received_rates }) => {
                        warn!("WhatsApp call {call_id}: audio mismatch, {expected_rate} vs {received_rates:?}");
                        break (Some(CallEnd::Unsupported), false)
                    }
                    Ok(CallEvent::RelayAllocated) => info!("WhatsApp call {call_id}: relay allocated"),
                    Ok(
                        CallEvent::RelayAllocateFailed(_)
                        | CallEvent::RelayAllocateTimedOut
                        | CallEvent::RelayReconnectTimedOut,
                    ) => {
                        warn!("WhatsApp call {call_id}: relay failed: {event:?}");
                        break (Some(CallEnd::ConnectionLost), false)
                    }
                    Ok(CallEvent::OutboundMediaDropped { packets, video_access_units }) => {
                        warn!(
                            "WhatsApp call {call_id}: {packets} packets, {video_access_units} pictures dropped going out"
                        );
                    }
                    Ok(CallEvent::VideoKeyframeNeeded) => events.keyframe_needed(),
                    Ok(CallEvent::PeerMuteChanged { muted, .. }) => events.peer_muted(muted),
                    // Their sound stopped arriving, or arrives without becoming sound: told until
                    // a packet plays again.
                    Ok(CallEvent::AudioReceptionStalled { .. } | CallEvent::AudioSilent { .. })
                        if answered && !poor =>
                    {
                        poor = true;
                        events.connection_poor(true);
                    }
                    Ok(CallEvent::PeerVideoStateChanged { state, orientation, upgrade_token, .. }) => {
                        info!("WhatsApp call {call_id}: other side's video {state:?} (rotation {orientation:?})");
                        match state {
                            VideoState::UpgradeRequest | VideoState::UpgradeRequestV2 => {
                                events.peer_video(true);
                                if let Some(request) = upgrade_token {
                                    estuary_base::runtime::handle()
                                        .spawn(self.clone().take_video(request));
                                }
                            }
                            VideoState::Enabled => events.peer_video(true),
                            VideoState::Disabled | VideoState::Paused | VideoState::Stopped => {
                                events.peer_video(false);
                            }
                            // Our asking to switch to video was turned down.
                            VideoState::UpgradeReject | VideoState::UpgradeRejectByTimeout => {
                                if self.camera_on.swap(false, Ordering::SeqCst) {
                                    events.camera_refused();
                                }
                            }
                            // Their asking was withdrawn.
                            VideoState::UpgradeCancel | VideoState::UpgradeCancelByTimeout => {
                                events.peer_video(false);
                            }
                            _ => {}
                        }
                    }
                    Ok(CallEvent::RtcpReceived { packet_types, report_blocks, reports_audio, .. }) => {
                        rtcp += 1;
                        their_view = format!(
                            "types {packet_types:?}, audio {reports_audio}, blocks {:?}",
                            report_blocks
                                .iter()
                                .map(|b| (b.extended_highest_sequence, b.cumulative_lost, b.fraction_lost))
                                .collect::<Vec<_>>()
                        );
                    }
                    Ok(_) => {}
                    Err(_) => media_open = false,
                },
                frame = play.recv(), if play_open => match frame {
                    // A peer that still sends MLOW can't be played (no MLOW decoder here).
                    Ok(frame) if frame.codec == AudioCodec::Opus => {
                        opus += 1;
                        if poor {
                            poor = false;
                            events.connection_poor(false);
                        }
                        if opus <= 3 {
                            debug!(
                                "WhatsApp call {call_id}: packet in: {} bytes, TOC {:#04x}, PT {}",
                                frame.data.len(),
                                frame.data.first().copied().unwrap_or(0),
                                frame.payload_type
                            );
                        }
                        events.audio(frame.data.to_vec());
                    }
                    Ok(_) => other += 1,
                    Err(_) => play_open = false,
                },
                picture = pictures.recv(), if pictures_open => match picture {
                    Ok(picture) => {
                        received_pictures += 1;
                        if received_pictures == 1 {
                            debug!(
                                "WhatsApp call {call_id}: first picture in: {} bytes, keyframe {}, rotation {}",
                                picture.data.len(),
                                picture.keyframe,
                                picture.orientation
                            );
                        }
                        events.video(Picture {
                            data: picture.data,
                            keyframe: picture.keyframe,
                            // WhatsApp counts the camera's quarter turns the other way (a phone
                            // held upright sends 1, for pictures to be turned a quarter left).
                            rotation: (4 - (picture.orientation & 0x03)) % 4,
                        });
                    }
                    Err(_) => pictures_open = false,
                },
                () = self.handle.wait_ended() => {
                    break (if answered { None } else { Some(CallEnd::ConnectionLost) }, false)
                }
                () = self.hang_up.notified() => break (None, false),
                () = &mut unanswered, if !answered => break (Some(CallEnd::NoAnswer), false),
                _ = report.tick() => {
                    let sent = self.sent.load(Ordering::Relaxed);
                    let pictures_sent = self.pictures_sent.load(Ordering::Relaxed);
                    debug!(
                        "WhatsApp call {call_id}: received {opus} Opus + {other} other packets, sent {} (+{}); pictures in {received_pictures} (+{}), out {pictures_sent}; RTCP in {rtcp}: {their_view}",
                        sent,
                        sent - sent_before,
                        received_pictures - pictures_before,
                    );
                    sent_before = sent;
                    pictures_before = received_pictures;
                }
            }
        };
        self.finish(reason, by_them, connected_at).await;
    }

    /// The call is over: tells the others unless they ended it, frees the line, tells the app,
    /// and puts the call in its chat.
    async fn finish(
        &self,
        reason: Option<CallEnd>,
        by_them: bool,
        connected_at: Option<std::time::Instant>,
    ) {
        let call_id = self.handle.call_id();
        self.live.store(false, Ordering::Relaxed);
        self.camera_on.store(false, Ordering::SeqCst);
        if by_them {
            self.handle.hangup_local().await;
        } else {
            let outcome = self.handle.terminate().await;
            info!("WhatsApp call {call_id}: hung up ({outcome:?})");
        }
        self.busy.store(false, Ordering::SeqCst);
        info!("WhatsApp call {call_id} ended ({reason:?})");
        self.events.state(CallStatus::Ended { reason });
        // In its chat.
        let outcome = match (connected_at, reason) {
            (Some(_), _) => CallOutcome::Answered,
            (None, Some(CallEnd::Declined)) => CallOutcome::Declined,
            (None, Some(CallEnd::NoAnswer) | None) => CallOutcome::Missed,
            (None, Some(CallEnd::ConnectionLost | CallEnd::Unsupported)) => CallOutcome::Failed,
        };
        if let Some(network) = self.log.network.upgrade()
            && !self.log.chat.is_empty()
        {
            network
                .log_call(CallEntry {
                    call_id: self.log.call_id.clone(),
                    chat: self.log.chat.clone(),
                    is_group: self.log.is_group,
                    caller: self.log.caller.clone(),
                    video: self.log.video,
                    outcome,
                    duration_secs: connected_at
                        .map(|t| u32::try_from(t.elapsed().as_secs()).unwrap_or(u32::MAX)),
                    at_ms: self.log.at_ms,
                })
                .await;
        }
    }
}
