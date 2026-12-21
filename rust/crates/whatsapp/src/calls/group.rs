//! Group calls: started from a group (everyone in it rings) or answered when someone rings the
//! user into one. whatsapp-rust runs the call through a relay that forwards everyone's streams: we
//! send one sound and one video, and get everyone else's. The library decodes each person's sound
//! with libopus and mixes them (16 kHz PCM, which the app plays as it comes), and encodes our
//! microphone the way WhatsApp's apps do; pictures come per person (each with its own decoder in
//! the app).
//!
//! Who's in the call comes as the call's roster: the library's latest snapshot (each person's
//! state, the call's media), with raised hands and shared screens, and each person's camera from
//! their `<video>` states. A shared screen is our video marked as such. There's no way to join a
//! group call that's going on without being rung (only call links, which Estuary doesn't do).

use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, Weak, atomic::Ordering},
    time::{Duration, Instant},
};

use tracing::{debug, info, warn};
use whatsapp_rust::{
    Jid,
    prelude::Client,
    types::call::{CallAction, IncomingCall as WaCall},
    voip::{CallEvent, CallHandle, CallLinkMedia, ScreenShareState, VideoFrame, VideoState},
};

use super::{
    CallEnd, CallEvents, CallStatus, LogTo, Mic, NativeCall, OUTGOING_RING, Picture, SEND_QUEUE,
    Setup, VideoIo, WhatsAppNetwork,
};
use crate::locked;
use estuary_base::error::CoreError;

/// Mixed sound waiting for the app (20 ms each): any more and the newest are dropped.
const PCM_PLAY_QUEUE: usize = 10;
/// Left alone after everyone else went: the call ends after this (people being rung count as
/// still coming).
const ALONE: Duration = Duration::from_secs(20);

/// One person of a group call (not the user).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Participant {
    /// Their WhatsApp id in the call: what their pictures and reactions are named by, and what
    /// [`NativeCall::ring`] takes.
    pub key: String,
    /// Their id in Estuary (their direct chat; their picture is named by it).
    pub person: String,
    pub name: String,
    pub state: ParticipantState,
    /// Their camera (or shared screen) is on, as they last said.
    pub video: bool,
    /// What they send is their shared screen.
    pub screen: bool,
    pub hand_raised: bool,
    /// Their microphone is muted, as they last said.
    pub muted: bool,
}

/// Where someone of a group call is.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ParticipantState {
    InCall,
    /// Being rung (invited, not answered yet).
    Ringing,
    /// Not in the call: left, declined, or didn't answer. They can be rung again.
    Away,
}

/// Who's in a group call.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Roster {
    /// A video call: cameras can be on. (A voice call stays one.)
    pub video_call: bool,
    /// The user's own hand is raised.
    pub hand_raised: bool,
    /// Everyone else, in the call's order.
    pub people: Vec<Participant>,
}

/// A roster entry's state, from the words WhatsApp uses ("connected", "invited", "disconnected"
/// and the like; an entry without one was just rung).
fn state_of(state: Option<&str>) -> ParticipantState {
    match state {
        Some("connected") => ParticipantState::InCall,
        None => ParticipantState::Ringing,
        Some(other)
            if ["invit", "ring", "pending", "calling", "connecting"]
                .iter()
                .any(|word| other.contains(word)) =>
        {
            ParticipantState::Ringing
        }
        Some(_) => ParticipantState::Away,
    }
}

/// The user's own WhatsApp ids (phone number and LID), to leave them out of rosters.
fn own_ids(client: &Client) -> Vec<Jid> {
    [client.pn(), client.lid()]
        .into_iter()
        .flatten()
        .map(|jid| jid.to_non_ad())
        .collect()
}

/// The call's channels and video endpoints, before it starts.
struct Media {
    mic: async_channel::Sender<Vec<i16>>,
    mic_frames: async_channel::Receiver<Vec<i16>>,
    speaker: async_channel::Sender<Vec<i16>>,
    play: async_channel::Receiver<Vec<i16>>,
    camera: VideoIo,
    pictures: async_channel::Receiver<VideoFrame>,
}

impl Media {
    fn new() -> Self {
        let (mic, mic_frames) = async_channel::bounded(SEND_QUEUE);
        let (speaker, play) = async_channel::bounded(PCM_PLAY_QUEUE);
        let (camera, pictures) = VideoIo::new();
        Self {
            mic,
            mic_frames,
            speaker,
            play,
            camera,
            pictures,
        }
    }
}

impl WhatsAppNetwork {
    /// Calls the members of `group`; `video`: a video call (the app sends its camera from the
    /// start). It fails for groups of more than 32.
    pub(super) async fn start_group_call(
        &self,
        client: &Arc<Client>,
        group: Jid,
        video: bool,
        events: Arc<dyn CallEvents>,
    ) -> Result<Arc<NativeCall>, CoreError> {
        let group = group.to_non_ad();
        self.calls.claim()?;
        let media = Media::new();
        let voip = client.voip();
        let mut builder = voip
            .group_call_by_id(&group)
            .audio_opus(media.mic_frames.clone(), media.speaker.clone());
        if video {
            let (source, sink) = media.camera.endpoints();
            builder = builder.video(source, sink);
        }
        let handle = match builder.start().await {
            Ok(handle) => handle,
            Err(e) => {
                self.calls.busy.store(false, Ordering::SeqCst);
                warn!("cannot start a WhatsApp group call: {e}");
                return Err(CoreError::network(format!("cannot start the call: {e}")));
            }
        };
        info!("WhatsApp group call {} started", handle.call_id());
        let log = LogTo {
            network: self.me.clone(),
            call_id: handle.call_id().to_owned(),
            chat: group.to_string(),
            is_group: true,
            caller: None,
            video,
            at_ms: chrono::Utc::now().timestamp_millis(),
        };
        Ok(self.run_group(client, handle, log, media, video, video, true, events))
    }

    /// Answers the group call `offer` (`call_id`); `video`: with the camera on, when it's a
    /// video call (the others' video shows either way).
    pub(super) async fn answer_group_call(
        &self,
        client: &Arc<Client>,
        offer: Arc<WaCall>,
        call_id: &str,
        video: bool,
        events: Arc<dyn CallEvents>,
    ) -> Result<Arc<NativeCall>, CoreError> {
        self.calls.claim()?;
        let media = Media::new();
        let offered_video = matches!(offer.action, CallAction::Offer { is_video: true, .. });
        let voip = client.voip();
        let mut builder = voip
            .accept(&offer)
            .audio_opus(media.mic_frames.clone(), media.speaker.clone());
        // A video call is answered with video either way, so the others' pictures come; without
        // the camera, our direction is stopped right after.
        if offered_video {
            let (source, sink) = media.camera.endpoints();
            builder = builder.video(source, sink);
        }
        let handle = match builder.start().await {
            Ok(handle) => handle,
            Err(e) => {
                self.calls.busy.store(false, Ordering::SeqCst);
                warn!("cannot answer a WhatsApp group call: {e}");
                return Err(CoreError::network(format!("cannot answer the call: {e}")));
            }
        };
        info!("WhatsApp group call {} answered", handle.call_id());
        locked(&self.calls.group_offers).remove(call_id);
        let offered = locked(&self.calls.offered).remove(call_id);
        let log = LogTo {
            network: self.me.clone(),
            call_id: call_id.to_owned(),
            chat: offered.as_ref().map_or_else(String::new, |o| o.chat.clone()),
            is_group: offered.as_ref().is_some_and(|o| o.is_group),
            caller: offered.as_ref().map(|o| o.caller.clone()),
            video: offered_video,
            at_ms: offered.map_or_else(|| chrono::Utc::now().timestamp_millis(), |o| o.at_ms),
        };
        let camera = offered_video && video;
        let call = self.run_group(
            client,
            handle,
            log,
            media,
            camera,
            offered_video,
            false,
            events,
        );
        if offered_video && !video {
            call.set_camera(false);
        }
        Ok(call)
    }

    /// Joins the call of WhatsApp call link `link`; `video`: with the camera on, in a video
    /// call. Whoever made the link may have people wait to be let in.
    pub(super) async fn join_link_call(
        &self,
        client: &Arc<Client>,
        link: &str,
        video: bool,
        events: Arc<dyn CallEvents>,
    ) -> Result<Arc<NativeCall>, CoreError> {
        let kind = link_media(link)
            .ok_or_else(|| CoreError::invalid_argument("not a WhatsApp call link"))?;
        let video_call = kind == CallLinkMedia::Video;
        self.calls.claim()?;
        let media = Media::new();
        let voip = client.voip();
        let mut builder = voip
            .call_link(link, kind)
            .audio_opus(media.mic_frames.clone(), media.speaker.clone());
        if video_call {
            let (source, sink) = media.camera.endpoints();
            builder = builder.video(source, sink);
        }
        let handle = match builder.start().await {
            Ok(handle) => handle,
            Err(e) => {
                self.calls.busy.store(false, Ordering::SeqCst);
                warn!("cannot join a WhatsApp call by its link: {e}");
                return Err(CoreError::network(format!("cannot join the call: {e}")));
            }
        };
        info!("joined WhatsApp call {} by its link", handle.call_id());
        // No chat to note it in.
        let log = LogTo {
            network: self.me.clone(),
            call_id: handle.call_id().to_owned(),
            chat: String::new(),
            is_group: true,
            caller: None,
            video: video_call,
            at_ms: chrono::Utc::now().timestamp_millis(),
        };
        let camera = video_call && video;
        let call = self.run_group(client, handle, log, media, camera, video_call, false, events);
        if video_call && !video {
            call.set_camera(false);
        }
        Ok(call)
    }

    /// A new WhatsApp call link (`video`: for a video call), to share: whoever opens it joins.
    pub(super) async fn new_call_link(&self, client: &Client, video: bool) -> Result<String, CoreError> {
        let kind = if video {
            CallLinkMedia::Video
        } else {
            CallLinkMedia::Audio
        };
        let link = client
            .voip()
            .create_call_link(kind)
            .await
            .map_err(|e| CoreError::network(format!("cannot make a call link: {e}")))?;
        Ok(link.url())
    }

    /// A group call, followed until it ends.
    #[allow(clippy::too_many_arguments)]
    fn run_group(
        &self,
        client: &Client,
        handle: CallHandle,
        log: LogTo,
        media: Media,
        camera_on: bool,
        video_attached: bool,
        outgoing: bool,
        events: Arc<dyn CallEvents>,
    ) -> Arc<NativeCall> {
        let call = NativeCall::new(Setup {
            handle,
            log,
            mic: Mic::pcm(media.mic),
            camera: media.camera,
            camera_on,
            video_attached,
            group: true,
            events,
            busy: self.calls.busy.clone(),
            outgoing,
        });
        let roster = RosterView::new(self.me.clone(), own_ids(client));
        estuary_base::runtime::handle().spawn(call.clone().drive_group(
            media.play,
            media.pictures,
            roster,
            outgoing,
        ));
        call
    }
}

impl NativeCall {
    /// Tells the others our microphone is muted or not (the app also sends silence). Since
    /// whatsapp-rust 0.9 calls with one person too: their app shows it.
    pub fn set_muted(self: &Arc<Self>, muted: bool) {
        self.muted.store(muted, Ordering::SeqCst);
        let call = self.clone();
        estuary_base::runtime::handle().spawn(async move {
            let _change = call.mute_change.lock().await;
            let muted = call.muted.load(Ordering::SeqCst);
            if call.handle.is_muted() == muted {
                return;
            }
            if let Err(e) = call.handle.set_muted(muted).await {
                warn!(
                    "WhatsApp call {}: cannot tell the others about the microphone: {e}",
                    call.handle.call_id()
                );
            }
        });
    }

    /// Group calls: raises or lowers the user's hand.
    pub async fn set_hand_raised(&self, raised: bool) -> Result<(), CoreError> {
        if !self.group {
            return Err(CoreError::unsupported("only group calls have raised hands"));
        }
        self.handle
            .set_hand_raised(raised)
            .await
            .map_err(|e| CoreError::network(format!("cannot raise the hand: {e}")))
    }

    /// Group calls: shows an emoji to everyone (an empty one takes ours back).
    pub fn send_reaction(&self, emoji: String) -> Result<(), CoreError> {
        if !self.group {
            return Err(CoreError::unsupported("only group calls have reactions"));
        }
        self.handle
            .send_reaction(emoji)
            .map_err(|e| CoreError::network(format!("cannot send the reaction: {e}")))
    }

    /// Group calls: rings `person` (a WhatsApp id: a roster key, or a group member's id) into the
    /// call: again if they're in the roster but not in the call, else as someone new.
    pub async fn ring(&self, person: &str) -> Result<(), CoreError> {
        if !self.group {
            return Err(CoreError::unsupported("only group calls can ring more people"));
        }
        let jid = person
            .parse::<Jid>()
            .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp id: {e}")))?
            .to_non_ad();
        let listed = self.handle.group_state().is_some_and(|state| {
            state.snapshot().is_some_and(|snapshot| {
                snapshot.participants.iter().any(|p| {
                    p.jid.user == jid.user || p.pn.as_ref().is_some_and(|pn| pn.user == jid.user)
                })
            })
        });
        let rung = if listed {
            self.handle.ring_participant(&jid).await
        } else {
            // Someone the roster names by their other id is in it after all.
            match self.handle.invite_participant(&jid).await {
                Ok(()) => Ok(()),
                Err(invite) => self.handle.ring_participant(&jid).await.map_err(|_| invite),
            }
        };
        rung.map_err(|e| CoreError::network(format!("cannot ring them: {e}")))
    }

    /// The call became a video call while we had no video (someone turned their camera on): the
    /// others' pictures come from now on, our camera stays off.
    async fn take_group_video(self: Arc<Self>) {
        let _change = self.camera_change.lock().await;
        if self.video_attached.load(Ordering::SeqCst) {
            return;
        }
        let call_id = self.handle.call_id().to_owned();
        let (source, sink) = self.camera.endpoints();
        if let Err(e) = self.handle.resume_video(source, sink).await {
            warn!("WhatsApp call {call_id}: cannot take the others' video: {e}");
            return;
        }
        self.video_attached.store(true, Ordering::SeqCst);
        info!("WhatsApp call {call_id}: now a video call");
        if !self.camera_on.load(Ordering::SeqCst)
            && let Err(e) = self.handle.stop_video().await
        {
            warn!("WhatsApp call {call_id}: cannot keep the camera off: {e}");
        }
    }

    /// Follows a group call until it ends: its roster, mixed sound, everyone's pictures.
    async fn drive_group(
        self: Arc<Self>,
        play: async_channel::Receiver<Vec<i16>>,
        pictures: async_channel::Receiver<VideoFrame>,
        mut roster: RosterView,
        outgoing: bool,
    ) {
        let events = self.events.clone();
        let call_id = self.handle.call_id().to_owned();
        let Some(mut media) = self.handle.take_events() else {
            warn!("WhatsApp call {call_id}: its events were taken already");
            self.finish(Some(CallEnd::ConnectionLost), false, None)
                .await;
            return;
        };
        events.state(if outgoing {
            CallStatus::Ringing
        } else {
            CallStatus::Connected
        });
        // When someone else first was in it (answered: at once), for how long it lasted.
        let mut connected_at = (!outgoing).then(Instant::now);
        // Since when nobody else is in it, after someone was.
        let mut alone_since = None;
        let mut asked_for_video = self.video_attached.load(Ordering::SeqCst);
        let in_call = roster.publish(&self.handle, &*events).await;
        if in_call > 0 && connected_at.is_none() {
            connected_at = Some(Instant::now());
            events.state(CallStatus::Connected);
        }
        let unanswered = tokio::time::sleep(OUTGOING_RING);
        tokio::pin!(unanswered);
        let mut tick = tokio::time::interval(Duration::from_secs(1));
        let (mut media_open, mut play_open, mut pictures_open) = (true, true, true);
        // How the media goes, logged every few seconds in debug builds (counts only).
        let (mut sounds, mut received_pictures, mut reported) = (0u64, 0u64, Instant::now());
        // Why it ended, and whether it's already over (then there's nobody to tell).
        let (reason, over) = loop {
            tokio::select! {
                event = media.recv(), if media_open => match event {
                    Ok(
                        CallEvent::GroupUpdated(_)
                        | CallEvent::HandRaised { .. }
                        | CallEvent::ScreenShareChanged { .. },
                    ) => {
                        let in_call = roster.publish(&self.handle, &*events).await;
                        if in_call > 0 {
                            alone_since = None;
                            if connected_at.is_none() {
                                info!("WhatsApp call {call_id}: someone joined");
                                connected_at = Some(Instant::now());
                                events.state(CallStatus::Connected);
                            }
                        } else if connected_at.is_some() && !roster.ringing() {
                            alone_since.get_or_insert_with(Instant::now);
                        } else {
                            // Someone is being rung: they may still come.
                            alone_since = None;
                        }
                        if roster.video_call && !asked_for_video {
                            asked_for_video = true;
                            estuary_base::runtime::handle().spawn(self.clone().take_group_video());
                        }
                    }
                    Ok(CallEvent::PeerVideoStateChanged { source, state, .. }) => {
                        let on = match state {
                            VideoState::Enabled => Some(true),
                            VideoState::Stopped | VideoState::Disabled | VideoState::Paused => {
                                Some(false)
                            }
                            _ => None,
                        };
                        if let Some(on) = on
                            && roster.set_camera(&source, on)
                        {
                            roster.publish(&self.handle, &*events).await;
                        }
                    }
                    Ok(CallEvent::PeerMuteChanged { participant, muted }) => {
                        if roster.set_muted(&participant, muted) {
                            roster.publish(&self.handle, &*events).await;
                        }
                    }
                    Ok(CallEvent::Reaction { participant, emoji, removed, .. }) => {
                        events.reaction(roster.key_of(&participant), emoji.filter(|_| !removed));
                    }
                    Ok(CallEvent::VideoKeyframeNeeded) => events.keyframe_needed(),
                    Ok(
                        CallEvent::RelayAllocateFailed(_)
                        | CallEvent::RelayAllocateTimedOut
                        | CallEvent::RelayReconnectTimedOut
                        | CallEvent::MediaSetupFailed(_),
                    ) => {
                        warn!("WhatsApp call {call_id}: relay failed: {event:?}");
                        break (Some(CallEnd::ConnectionLost), false);
                    }
                    Ok(CallEvent::GroupRekeyFailed) => {
                        warn!("WhatsApp call {call_id}: the group's new media key failed");
                    }
                    Ok(CallEvent::OutboundMediaDropped { packets, video_access_units }) => {
                        debug!(
                            "WhatsApp call {call_id}: {packets} packets, {video_access_units} pictures dropped going out"
                        );
                    }
                    Ok(_) => {}
                    Err(_) => media_open = false,
                },
                pcm = play.recv(), if play_open => match pcm {
                    Ok(pcm) => {
                        sounds += 1;
                        events.pcm(pcm);
                    }
                    Err(_) => play_open = false,
                },
                picture = pictures.recv(), if pictures_open => match picture {
                    Ok(picture) => {
                        received_pictures += 1;
                        if let Some(key) = roster.sender_of(&picture) {
                            events.participant_video(key, Picture {
                                keyframe: picture.keyframe,
                                // WhatsApp counts quarter turns the other way (see `drive`).
                                rotation: (4 - (picture.orientation & 0x03)) % 4,
                                data: picture.data,
                            });
                        }
                    }
                    Err(_) => pictures_open = false,
                },
                () = self.handle.wait_ended() => {
                    let reason = (outgoing && connected_at.is_none()).then_some(CallEnd::NoAnswer);
                    break (reason, true);
                }
                () = self.hang_up.notified() => break (None, false),
                () = &mut unanswered, if connected_at.is_none() => {
                    break (Some(CallEnd::NoAnswer), false);
                }
                _ = tick.tick() => {
                    if alone_since.is_some_and(|since: Instant| since.elapsed() >= ALONE) {
                        info!("WhatsApp call {call_id}: everyone else left");
                        break (None, false);
                    }
                    if reported.elapsed() >= Duration::from_secs(5) {
                        reported = Instant::now();
                        debug!(
                            "WhatsApp call {call_id}: {sounds} sounds in, {} microphone frames out; pictures in {received_pictures}, out {}",
                            self.sent.load(Ordering::Relaxed),
                            self.pictures_sent.load(Ordering::Relaxed),
                        );
                    }
                }
            }
        };
        self.finish(reason, over, connected_at).await;
    }
}

/// A group call's roster as the driver keeps it: who each person is, and what the app was told.
struct RosterView {
    network: Weak<WhatsAppNetwork>,
    /// The user's own ids, left out.
    own: Vec<Jid>,
    /// Each person's Estuary id and name, once looked up, by key.
    known: HashMap<String, (String, String)>,
    /// Every user part (LID, phone number) of the people in the roster, to their key.
    users: HashMap<String, String>,
    /// The relay's participant ids, to keys.
    pids: HashMap<u32, String>,
    /// Keys of people whose camera is on (from their `<video>` states).
    cameras: HashSet<String>,
    /// Keys of those whose microphone is muted.
    muted: HashSet<String>,
    video_call: bool,
    /// What the app was last told.
    last: Option<Roster>,
    /// Participant states seen, for the log (what WhatsApp calls them isn't documented).
    states: HashSet<String>,
}

impl RosterView {
    fn new(network: Weak<WhatsAppNetwork>, own: Vec<Jid>) -> Self {
        Self {
            network,
            own,
            known: HashMap::new(),
            users: HashMap::new(),
            pids: HashMap::new(),
            cameras: HashSet::new(),
            muted: HashSet::new(),
            video_call: false,
            last: None,
            states: HashSet::new(),
        }
    }

    fn is_own(&self, jid: &Jid) -> bool {
        self.own.iter().any(|own| own.user == jid.user)
    }

    /// The key of the person `jid` (any of their ids or devices).
    fn key_of(&self, jid: &Jid) -> String {
        self.users
            .get(jid.user.as_str())
            .cloned()
            .unwrap_or_else(|| jid.to_non_ad().to_string())
    }

    /// Whose a picture is: its sender, else its relay participant id.
    fn sender_of(&self, picture: &VideoFrame) -> Option<String> {
        picture
            .sender
            .as_ref()
            .map(|sender| self.key_of(sender))
            .or_else(|| picture.pid.and_then(|pid| self.pids.get(&pid).cloned()))
    }

    /// Notes someone's camera going on or off; `true` when that's news.
    fn set_camera(&mut self, source: &Jid, on: bool) -> bool {
        let key = self.key_of(source);
        if on {
            self.cameras.insert(key)
        } else {
            self.cameras.remove(&key)
        }
    }

    /// Notes someone muting or unmuting; `true` when that's news.
    fn set_muted(&mut self, source: &Jid, muted: bool) -> bool {
        let key = self.key_of(source);
        if muted {
            self.muted.insert(key)
        } else {
            self.muted.remove(&key)
        }
    }

    /// Someone is still being rung.
    fn ringing(&self) -> bool {
        self.last.as_ref().is_some_and(|roster| {
            roster
                .people
                .iter()
                .any(|p| p.state == ParticipantState::Ringing)
        })
    }

    /// Tells the app the roster if it changed; how many others are in the call.
    async fn publish(&mut self, handle: &CallHandle, events: &dyn CallEvents) -> usize {
        let Some(roster) = self.build(handle).await else {
            return 0;
        };
        let in_call = roster
            .people
            .iter()
            .filter(|p| p.state == ParticipantState::InCall)
            .count();
        if self.last.as_ref() != Some(&roster) {
            events.roster(roster.clone());
            self.last = Some(roster);
        }
        in_call
    }

    /// The roster from the call's latest group state.
    async fn build(&mut self, handle: &CallHandle) -> Option<Roster> {
        let state = handle.group_state()?;
        let snapshot = state.snapshot()?;
        self.video_call = snapshot.media == "video";
        let shared_screen = |jid: &Jid| {
            state
                .screen_shares()
                .iter()
                .any(|(who, share)| who.user == jid.user && share.state == ScreenShareState::Started)
        };
        let raised = |jid: &Jid| state.raised_hands().iter().any(|who| who.user == jid.user);
        let hand_raised = self.own.iter().any(raised);
        let mut people = Vec::with_capacity(snapshot.participants.len());
        for participant in &snapshot.participants {
            let pn = participant.pn.as_ref();
            if self.is_own(&participant.jid) || pn.is_some_and(|pn| self.is_own(pn)) {
                continue;
            }
            let key = participant.jid.to_non_ad().to_string();
            self.users
                .insert(participant.jid.user.to_string(), key.clone());
            if let Some(pn) = pn {
                self.users.insert(pn.user.to_string(), key.clone());
            }
            for device in &participant.devices {
                if let Some(pid) = device.pid {
                    self.pids.insert(pid, key.clone());
                }
            }
            if let Some(state) = participant.state.as_deref()
                && self.states.insert(state.to_owned())
            {
                debug!("WhatsApp group call: roster state \"{state}\" seen");
            }
            let (person, name) = self.look_up(&key, &participant.jid, pn).await;
            let either = |check: &dyn Fn(&Jid) -> bool| {
                check(&participant.jid) || pn.is_some_and(check)
            };
            people.push(Participant {
                state: state_of(participant.state.as_deref()),
                video: self.cameras.contains(&key),
                screen: either(&shared_screen),
                hand_raised: either(&raised),
                muted: self.muted.contains(&key),
                key,
                person,
                name,
            });
        }
        Some(Roster {
            video_call: self.video_call,
            hand_raised,
            people,
        })
    }

    /// Who `key` (`jid`, phone number `pn`) is in Estuary: their id and name.
    async fn look_up(&mut self, key: &str, jid: &Jid, pn: Option<&Jid>) -> (String, String) {
        if let Some(known) = self.known.get(key) {
            return known.clone();
        }
        let Some(network) = self.network.upgrade() else {
            return (key.to_owned(), key.to_owned());
        };
        let person = network
            .identity(jid, pn)
            .await
            .unwrap_or_else(|_| key.to_owned());
        let name = network.name_of(&person).await;
        self.known
            .insert(key.to_owned(), (person.clone(), name.clone()));
        (person, name)
    }
}

/// Whether call link `link` is for a voice or a video call: the segment before its token
/// (`call.whatsapp.com/voice/<token>`, `/video/`, also `web.whatsapp.com/call/voice/…`).
fn link_media(link: &str) -> Option<CallLinkMedia> {
    let path = link.split_once("://").map_or(link, |(_, rest)| rest);
    let path = path.split(['?', '#']).next().unwrap_or_default();
    let mut parts = path.split('/').filter(|part| !part.is_empty()).skip(1).collect::<Vec<_>>();
    parts.pop()?;
    CallLinkMedia::from_url_segment(parts.pop()?)
}

#[cfg(test)]
mod tests {
    #[test]
    fn call_links_say_voice_or_video() {
        use super::{CallLinkMedia, link_media};
        assert_eq!(link_media("https://call.whatsapp.com/voice/AbC12"), Some(CallLinkMedia::Audio));
        assert_eq!(link_media("https://call.whatsapp.com/video/AbC12?x=1#y"), Some(CallLinkMedia::Video));
        assert_eq!(link_media("https://web.whatsapp.com/call/voice/AbC12"), Some(CallLinkMedia::Audio));
        assert_eq!(link_media("https://call.whatsapp.com/AbC12"), None);
        assert_eq!(link_media("https://call.whatsapp.com/chat/AbC12"), None);
    }

    use super::*;

    #[test]
    fn roster_states() {
        assert_eq!(state_of(Some("connected")), ParticipantState::InCall);
        assert_eq!(state_of(None), ParticipantState::Ringing);
        assert_eq!(state_of(Some("invited")), ParticipantState::Ringing);
        assert_eq!(state_of(Some("disconnected")), ParticipantState::Away);
        assert_eq!(state_of(Some("rejected")), ParticipantState::Away);
    }
}
