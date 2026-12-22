//! A Matrix call's media on the desktop (MatrixRTC with LiveKit): the same room options and
//! end-to-end encryption as the Android app's (`ActiveCall.kt`) and Element Call, so they all
//! hear each other.

use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
};

use futures_util::StreamExt;
use livekit::e2ee::key_provider::{KeyProvider, KeyProviderOptions};
use livekit::e2ee::{E2eeOptions, EncryptionType};
use livekit::id::{ParticipantIdentity, TrackSid};
use livekit::options::TrackPublishOptions;
use livekit::track::{LocalAudioTrack, LocalTrack, LocalVideoTrack, RemoteTrack, TrackSource};
use livekit::webrtc::native::frame_cryptor::KeyDerivationAlgorithm;
use livekit::webrtc::peer_connection_factory::IceServer as RtcIceServer;
use livekit::webrtc::prelude::{RtcVideoSource, VideoResolution};
use livekit::webrtc::video_source::native::NativeVideoSource;
use livekit::webrtc::video_stream::native::NativeVideoStream;
use livekit::{PlatformAudio, Room, RoomEvent, RoomOptions};
use tokio::task::JoinHandle;

use crate::video::{
    CAMERA_RESOLUTION, CameraCapture, Pictures, ScreenCapture, ShareSource, into_source,
};

/// A STUN or TURN server.
#[derive(Clone, Debug)]
pub struct IceServer {
    pub urls: Vec<String>,
    pub username: Option<String>,
    pub credential: Option<String>,
}

/// What the core's `CallConnection` says: where and as whom to connect, and this device's key.
#[derive(Clone, Debug)]
pub struct MatrixMediaConfig {
    pub server_url: String,
    pub token: String,
    pub participant_id: String,
    /// `None`: the call isn't end-to-end encrypted.
    pub own_key: Option<Vec<u8>>,
    /// The homeserver's TURN servers.
    pub ice_servers: Vec<IceServer>,
}

/// Another device in the call, as the call screen shows it.
#[derive(Clone, Debug, PartialEq)]
pub struct RemoteState {
    pub identity: String,
    pub speaking: bool,
    pub muted: bool,
    /// Their camera or shared screen is on and received ([`MatrixMedia::picture`]).
    pub video: bool,
    /// What shows is their shared screen.
    pub screen: bool,
}

/// What happened to the call's media.
#[derive(Clone, Debug)]
pub enum MediaEvent {
    Connected,
    Reconnecting,
    /// Gone for good (the server ended it, the network is lost for too long).
    Disconnected,
    /// The other devices, whenever any of them changes.
    Remote(Vec<RemoteState>),
}

/// A Matrix call's media, connected: the microphone published, the others heard through the
/// computer's audio devices (WebRTC's own, with its echo cancellation).
/// Our camera while it's on: its capture, which camera, the source it feeds, its track's id.
struct CameraOn {
    /// `None` only while switching cameras.
    capture: Option<CameraCapture>,
    index: usize,
    source: NativeVideoSource,
    sid: TrackSid,
}

pub struct MatrixMedia {
    room: Arc<Room>,
    keys: Option<KeyProvider>,
    microphone: LocalAudioTrack,
    // Kept while the call lasts: the audio devices stay on.
    audio: PlatformAudio,
    pictures: Pictures,
    /// Our camera while it's on.
    camera: tokio::sync::Mutex<Option<CameraOn>>,
    /// Our shared screen while it's on: its capture and its track's id.
    screen: tokio::sync::Mutex<Option<(ScreenCapture, TrackSid)>>,
}

impl MatrixMedia {
    /// Connects (on a Tokio runtime). `on_event` hears what happens, on the runtime's threads.
    pub async fn connect(
        config: MatrixMediaConfig,
        on_event: impl Fn(MediaEvent) + Send + Sync + 'static,
    ) -> Result<Self, String> {
        let audio = PlatformAudio::new().map_err(|e| format!("no audio devices: {e}"))?;
        // Per-device keys (not one shared key), derived with HKDF, as Element Call does.
        let keys = config.own_key.as_ref().map(|own| {
            let provider = KeyProvider::new(KeyProviderOptions {
                ratchet_window_size: 0,
                key_ring_size: 256,
                key_derivation_algorithm: KeyDerivationAlgorithm::HKDF,
                ..Default::default()
            });
            provider.set_key(&identity(&config.participant_id), 0, own.clone());
            provider
        });

        let mut options = RoomOptions::default();
        options.adaptive_stream = true;
        options.dynacast = true;
        // FlexFEC for video (on by default since livekit 0.15): off until it's been tried with the
        // Android app and Element Call on the other end.
        options.flex_fec = false;
        options.encryption = keys.clone().map(|key_provider| E2eeOptions {
            encryption_type: EncryptionType::Gcm,
            key_provider,
        });
        // The homeserver's relays and the media server's STUN: LiveKit then ignores the servers
        // its own server names (and any public fallback), as on Android.
        let mut servers: Vec<RtcIceServer> = config
            .ice_servers
            .iter()
            .map(|server| RtcIceServer {
                urls: server.urls.clone(),
                username: server.username.clone().unwrap_or_default(),
                password: server.credential.clone().unwrap_or_default(),
            })
            .collect();
        if let Some(host) = host_of(&config.server_url) {
            servers.push(RtcIceServer {
                urls: vec![format!("stun:{host}:3478")],
                username: String::new(),
                password: String::new(),
            });
        }
        options.rtc_config.ice_servers = servers;

        let (room, mut events) = Room::connect(&config.server_url, &config.token, options)
            .await
            .map_err(|e| format!("cannot connect the call: {e}"))?;
        let room = Arc::new(room);

        // The token names this device; its key must be under that name too.
        if let (Some(keys), Some(own)) = (&keys, &config.own_key) {
            let local = room.local_participant().identity();
            if local.as_str() != config.participant_id {
                keys.set_key(&local, 0, own.clone());
            }
        }

        let microphone = LocalAudioTrack::create_audio_track("microphone", audio.rtc_source());
        room.local_participant()
            .publish_track(
                LocalTrack::Audio(microphone.clone()),
                TrackPublishOptions {
                    source: TrackSource::Microphone,
                    ..Default::default()
                },
            )
            .await
            .map_err(|e| format!("cannot send the microphone: {e}"))?;

        let on_event = Arc::new(on_event);
        let pictures = Pictures::default();
        on_event(MediaEvent::Connected);
        // Whoever was in the call already (joining reports them without events).
        let first = remote_states(&room);
        if !first.is_empty() {
            on_event(MediaEvent::Remote(first.clone()));
        }
        let state = Arc::new(Mutex::new(first));
        let watched = room.clone();
        let received = pictures.clone();
        tokio::spawn(async move {
            // The others' video, each read by a task of its own, by picture key.
            let mut streams: HashMap<String, JoinHandle<()>> = HashMap::new();
            while let Some(event) = events.recv().await {
                match &event {
                    RoomEvent::TrackSubscribed {
                        track: RemoteTrack::Video(track),
                        publication,
                        participant,
                    } => {
                        let key =
                            picture_key(participant.identity().as_str(), publication.source());
                        let mut stream = NativeVideoStream::new(track.rtc_track());
                        let (pictures, shown) = (received.clone(), key.clone());
                        let reader = tokio::spawn(async move {
                            while let Some(frame) = stream.next().await {
                                pictures.put(&shown, frame.buffer, frame.rotation);
                            }
                            pictures.remove(&shown);
                        });
                        if let Some(old) = streams.insert(key, reader) {
                            old.abort();
                        }
                    }
                    RoomEvent::TrackUnsubscribed {
                        track: RemoteTrack::Video(_),
                        publication,
                        participant,
                    } => {
                        let key =
                            picture_key(participant.identity().as_str(), publication.source());
                        if let Some(reader) = streams.remove(&key) {
                            reader.abort();
                        }
                        received.remove(&key);
                    }
                    _ => {}
                }
                match event {
                    RoomEvent::Reconnecting => on_event(MediaEvent::Reconnecting),
                    RoomEvent::Reconnected => on_event(MediaEvent::Connected),
                    RoomEvent::Disconnected { .. } => {
                        on_event(MediaEvent::Disconnected);
                        break;
                    }
                    RoomEvent::ParticipantDisconnected(participant) => {
                        let identity = participant.identity().to_string();
                        streams.retain(|key, reader| {
                            let theirs = key == &identity
                                || key.strip_suffix(SCREEN).is_some_and(|id| id == identity);
                            if theirs {
                                reader.abort();
                                received.remove(key);
                            }
                            !theirs
                        });
                        report(&watched, &state, &*on_event);
                    }
                    RoomEvent::ParticipantConnected(_)
                    | RoomEvent::ActiveSpeakersChanged { .. }
                    | RoomEvent::TrackPublished { .. }
                    | RoomEvent::TrackUnpublished { .. }
                    | RoomEvent::TrackMuted { .. }
                    | RoomEvent::TrackUnmuted { .. }
                    | RoomEvent::TrackSubscribed { .. }
                    | RoomEvent::TrackUnsubscribed { .. } => report(&watched, &state, &*on_event),
                    _ => {}
                }
            }
            for reader in streams.into_values() {
                reader.abort();
            }
        });

        Ok(Self {
            room,
            keys,
            microphone,
            audio,
            pictures,
            camera: tokio::sync::Mutex::new(None),
            screen: tokio::sync::Mutex::new(None),
        })
    }

    /// Turns our camera on (published as the camera, shown as [`crate::OWN_PICTURE`]) or off.
    pub async fn set_camera(&self, on: bool) -> Result<(), String> {
        let mut camera = self.camera.lock().await;
        if on == camera.is_some() {
            return Ok(());
        }
        if !on {
            if let Some(on) = camera.take() {
                let _ = self.room.local_participant().unpublish_track(&on.sid).await;
                // Stopping waits for the camera's thread.
                let _ = tokio::task::spawn_blocking(move || drop(on.capture)).await;
                self.pictures.remove(crate::OWN_PICTURE);
            }
            return Ok(());
        }
        let (width, height) = CAMERA_RESOLUTION;
        let source = NativeVideoSource::new(VideoResolution { width, height }, false);
        let sink = into_source(source.clone(), Some(self.pictures.clone()));
        // Opening a camera blocks for a moment.
        let capture = tokio::task::spawn_blocking(move || CameraCapture::start(sink))
            .await
            .map_err(|e| format!("the camera didn't start: {e}"))??;
        let track =
            LocalVideoTrack::create_video_track("camera", RtcVideoSource::Native(source.clone()));
        let publication = self
            .room
            .local_participant()
            .publish_track(
                LocalTrack::Video(track),
                TrackPublishOptions {
                    source: TrackSource::Camera,
                    ..Default::default()
                },
            )
            .await
            .map_err(|e| format!("cannot send the camera: {e}"))?;
        *camera = Some(CameraOn {
            capture: Some(capture),
            index: 0,
            source,
            sid: publication.sid(),
        });
        Ok(())
    }

    /// Switches to the next camera, while ours is on and there are several.
    pub async fn flip_camera(&self) -> Result<(), String> {
        let mut camera = self.camera.lock().await;
        let Some(on) = camera.as_mut() else {
            return Ok(());
        };
        let count = tokio::task::spawn_blocking(CameraCapture::count)
            .await
            .unwrap_or(0);
        if count < 2 {
            return Ok(());
        }
        let next = (on.index + 1) % count;
        let sink = into_source(on.source.clone(), Some(self.pictures.clone()));
        // The old camera closes first (a camera opens once).
        let old = on.capture.take();
        let _ = tokio::task::spawn_blocking(move || drop(old)).await;
        on.capture = Some(
            tokio::task::spawn_blocking(move || CameraCapture::start_at(next, sink))
                .await
                .map_err(|e| format!("the camera didn't start: {e}"))??,
        );
        on.index = next;
        Ok(())
    }

    /// The sound outputs WebRTC can play the call on.
    pub fn audio_outputs(&self) -> Vec<crate::AudioOutput> {
        self.audio
            .playout_devices()
            .map(|device| crate::AudioOutput {
                id: device.id.as_str().to_owned(),
                name: device.name,
            })
            .collect()
    }

    /// Plays the call on output `id` (from [`Self::audio_outputs`]).
    pub fn set_audio_output(&self, id: &str) -> Result<(), String> {
        self.audio
            .switch_playout_device(&livekit::PlayoutDeviceId::from_unchecked_guid(id))
            .map_err(|e| format!("cannot play there: {e}"))
    }

    /// Shares `source` (a screen or a window; published as a shared screen, not shown back to us),
    /// or stops sharing (`None`).
    pub async fn set_screen_share(&self, source: Option<ShareSource>) -> Result<(), String> {
        let mut screen = self.screen.lock().await;
        if let Some((capture, sid)) = screen.take() {
            let _ = self.room.local_participant().unpublish_track(&sid).await;
            let _ = tokio::task::spawn_blocking(move || drop(capture)).await;
        }
        let Some(source) = source else {
            return Ok(());
        };
        let video = NativeVideoSource::new(
            VideoResolution {
                width: 1920,
                height: 1080,
            },
            true,
        );
        let sink = into_source(video.clone(), None);
        let capture =
            tokio::task::spawn_blocking(move || ScreenCapture::start(&source, 15, 1920, sink))
                .await
                .map_err(|e| format!("the screen can't be shared: {e}"))??;
        let track = LocalVideoTrack::create_video_track("screen", RtcVideoSource::Native(video));
        let publication = self
            .room
            .local_participant()
            .publish_track(
                LocalTrack::Video(track),
                TrackPublishOptions {
                    source: TrackSource::Screenshare,
                    ..Default::default()
                },
            )
            .await
            .map_err(|e| format!("cannot share the screen: {e}"))?;
        *screen = Some((capture, publication.sid()));
        Ok(())
    }

    /// `participant`'s latest picture (their shared screen, else their camera; `""`: our camera)
    /// if newer than `after`, fitted into `max_width` × `max_height`.
    pub fn picture(
        &self,
        participant: &str,
        after: u64,
        max_width: u32,
        max_height: u32,
    ) -> Option<crate::Picture> {
        let screen = format!("{participant}{SCREEN}");
        self.pictures
            .get(&[&screen, participant], after, max_width, max_height)
    }

    /// Another device's key (from the core's `MatrixCallListener::on_key`).
    pub fn set_key(&self, participant_id: &str, index: u32, key: Vec<u8>) {
        if let Some(keys) = &self.keys {
            keys.set_key(&identity(participant_id), index as i32, key);
        }
    }

    /// Mutes or unmutes this device's microphone.
    pub fn set_microphone(&self, on: bool) {
        if on {
            self.microphone.unmute();
        } else {
            self.microphone.mute();
        }
    }

    /// Leaves the call's media (the Matrix call itself is left by the core).
    pub async fn leave(&self) {
        if let Some(on) = self.camera.lock().await.take() {
            let _ = tokio::task::spawn_blocking(move || drop(on.capture)).await;
        }
        if let Some((capture, _)) = self.screen.lock().await.take() {
            let _ = tokio::task::spawn_blocking(move || drop(capture)).await;
        }
        let _ = self.room.close().await;
        self.pictures.clear();
    }
}

fn identity(participant_id: &str) -> ParticipantIdentity {
    ParticipantIdentity::from(participant_id.to_owned())
}

/// The other devices: who's speaking and who has muted their microphone.
fn remote_states(room: &Room) -> Vec<RemoteState> {
    let mut states: Vec<RemoteState> = room
        .remote_participants()
        .values()
        .map(|participant| {
            let identity = participant.identity().to_string();
            let publications = participant.track_publications();
            let muted = publications
                .values()
                .filter(|publication| publication.source() == TrackSource::Microphone)
                .all(|publication| publication.is_muted());
            // Video that's on and coming: a shared screen first, else the camera.
            let showing = |source: TrackSource| {
                publications
                    .values()
                    .any(|p| p.source() == source && p.is_subscribed() && !p.is_muted())
            };
            let screen = showing(TrackSource::Screenshare);
            RemoteState {
                speaking: participant.is_speaking(),
                identity,
                muted,
                video: screen || showing(TrackSource::Camera),
                screen,
            }
        })
        .collect();
    states.sort_by(|a, b| a.identity.cmp(&b.identity));
    states
}

/// Tells the others' state when it changed.
fn report(
    room: &Room,
    last: &Mutex<Vec<RemoteState>>,
    on_event: &(dyn Fn(MediaEvent) + Send + Sync),
) {
    let now = remote_states(room);
    let mut last = last
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    if *last != now {
        *last = now.clone();
        drop(last);
        on_event(MediaEvent::Remote(now));
    }
}

/// A shared screen's picture key: the participant's identity with this after it (a camera's is
/// the identity alone).
const SCREEN: &str = "#screen";

fn picture_key(identity: &str, source: TrackSource) -> String {
    if source == TrackSource::Screenshare {
        format!("{identity}{SCREEN}")
    } else {
        identity.to_owned()
    }
}

/// The host of a `wss://host[:port]/…` URL.
fn host_of(url: &str) -> Option<String> {
    let rest = url.split_once("://").map_or(url, |(_, rest)| rest);
    let authority = rest.split(['/', '?', '#']).next()?;
    let host = authority
        .rsplit_once('@')
        .map_or(authority, |(_, host)| host);
    let host = if host.starts_with('[') {
        host.split_inclusive(']').next()?
    } else {
        host.split(':').next()?
    };
    (!host.is_empty()).then(|| host.to_owned())
}

#[cfg(test)]
mod tests {
    use super::host_of;

    #[test]
    fn the_media_servers_host() {
        assert_eq!(
            host_of("wss://livekit.example.org/sfu").as_deref(),
            Some("livekit.example.org")
        );
        assert_eq!(
            host_of("wss://livekit.example.org:7881").as_deref(),
            Some("livekit.example.org")
        );
        assert_eq!(
            host_of("wss://[2001:db8::1]:443/x").as_deref(),
            Some("[2001:db8::1]")
        );
    }
}
