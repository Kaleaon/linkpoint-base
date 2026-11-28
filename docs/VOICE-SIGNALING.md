# Voice signaling (WebRTC) — design and app-facing API

*Landed Nov 28, 2026 (work-queue: "Voice signaling (WebRTC)"). Code:
`src/jvmMain/kotlin/app/linkpoint/core/voice/`. Tests:
`src/jvmTest/kotlin/app/linkpoint/core/voice/` (VoiceSignalingTest,
VoiceSessionTest — fake caps + fake engine, no network).*

## Why this exists

The session already requested the voice caps
(`ProvisionVoiceAccountRequest`, `ParcelVoiceInfoRequest`) but nothing
consumed them: no gate, no SDP/ICE handling, so no app on any platform
could join a voice channel. This chunk adds the consumer — signaling
only. The media engine stays platform-side (see the boundary below);
this repo contains no WebRTC native code.

## Sources

Protocol behaviour is the official viewer's (`indra/newview/llvoicewebrtc.cpp`,
`indra/llwebrtc/llwebrtc.cpp`), cross-checked against the
`secondlife_voice_webrtc` skill and the Lumiya tree's gated-off Kotlin
voice client (P4), whose cap payload shapes, SLData framing and viewer
quirks were adapted to this core's idioms (its `Http`/`Llsd`, its
session/state-flow patterns). Where the sources disagreed, the official
viewer won. Vivox is not implemented and never initialised — Joe
removed it Nov 25, 2026; a Vivox region is a clean "unavailable" state,
not a second stack.

## The flow

All signaling is HTTPS POSTs of XML LLSD to per-region caps — not
WebSockets. `VoiceSignaling` is the only wire-touching class.

1. **Gate (per region entry).** `ViewerSession` fetches
   `SimulatorFeatures` from the region's seed capability on every entry
   (login, teleport, crossing) and hands them to
   `VoiceController.onRegionEntered`, which sets `availability` from
   `VoiceServerType` — strictly:
   - `"webrtc"` → `VoiceAvailability.WebRtc`, joins allowed;
   - anything else (in practice `"vivox"`) → `Unavailable(reason)`,
     joins refused before anything is touched;
   - features never arrive → `Unknown`. A join then proceeds and lets
     the parcel check decide, for grids that do not answer
     SimulatorFeatures; an explicit non-WebRTC answer is still a hard
     refusal.
2. **Parcel check (local joins).** POST an empty LLSD map to
   `ParcelVoiceInfoRequest` → `parcel_local_id`, `region_name`,
   `voice_credentials { channel_uri, channel_credentials,
   voice_server_type }`. A parcel reporting a non-WebRTC
   `voice_server_type`, or an empty `channel_uri` (voice disabled
   parcel), vetoes the join — before any engine work happens.
3. **Peer connection (engine).** Created with the grid's default STUN
   servers (Agni 3 hosts `stun1..3.agni.secondlife.io:3478`, other SL
   grids 2; see `IceServerConfig.defaultStunServers`). The provision
   answer also carries `ice_servers`, but they arrive too late for the
   peer connection that made the offer — they are exposed on the
   session (`provisionedIceServers`) for reconnects.
4. **SLData before offer.** The engine creates the ordered `"SLData"`
   data channel BEFORE `createOffer()`, or the offer has no SCTP
   m-line and the voice server rejects spatial control. The mic track
   is attached before the offer too.
5. **Offer munging.** `SdpMunger` rewrites the offer's Opus
   `a=rtpmap` to `opus/48000/2` and its `a=fmtp` to the canonical
   `minptime=10;useinbandfec=1;stereo=1;sprop-stereo=1;maxplaybackrate=48000;sprop-maxplaybackrate=48000;sprop-maxcapturerate=48000`
   before `setLocalDescription` and before provisioning.
6. **Provision.** POST to `ProvisionVoiceAccountRequest`:
   `voice_server_type = "webrtc"`, `channel_type = "local"` (+ optional
   integer `parcel_local_id`) or `"multiagent"` (+ `channel`,
   `credentials` from ChatSessionRequest), and
   `jsep = { type: "offer", sdp }`. The answer's `jsep.sdp` is applied
   verbatim as the remote description; `viewer_session` keys all later
   signaling.
7. **ICE trickle.** Only after the answer is applied.
   `VoiceSignalingRequest` POSTs carry `viewer_session` +
   `voice_server_type` + EITHER `candidates` (batch array of
   `{ candidate, sdpMid, sdpMLineIndex }`, flushed every 150 ms) OR
   `candidate = { completed: true }` — never both in one request
   (enforced by construction in `VoiceSignaling.trickle`). Candidates
   gathered before the answer are queued, never sent early (premature
   trickle is a known HTTP 400/500 cause). If the cap is absent,
   trickle is silently dropped — the viewer's behaviour. A failed
   trickle POST surfaces as `VoiceEvent.TrickleFailed`; session retry
   policy belongs to the app layer, as in the viewer.
8. **SLData (data channel).** JSON text frames (`SlData`):
   - join/primary: `{"j":{"p":true|false}}` once the channel opens and
     the session is CONNECTED; `setPrimary` re-sends it — region
     crossings swap the primary flag instead of renegotiating;
   - spatial: `sp`/`sh` (speaker) + `lp`/`lh` (listener), global world
     centimetres and quaternions ×100, throttled to 100 ms, latest
     value wins (`updateSpatial` is one AtomicReference swap);
   - mute `{"m":{uuid:bool}}`, per-peer gain `{"ug":{uuid:int}}` with
     the viewer's quirk preserved: volume ×200 when a participant
     first joins, ×220 from `setUserVolume`;
   - inbound: peer join/leave, mixer power frames mapped to UI levels
     on the viewer's curve (`LEVEL_START_POINT 0.18`, `LEVEL_SCALE
     0.005`, speaking at `>= 0.3` or VAD), moderator `m`/`ug` maps —
     all folded into the `participants` StateFlow. Malformed or unknown
     frames are skipped, never thrown.
9. **Teardown.** Leave sends the SLData `{"l":true}` frame, then POSTs
   `{ logout: true, viewer_session, voice_server_type: "webrtc" }` to
   `ProvisionVoiceAccountRequest` (HTTP 404 is benign — the server
   already reaped the session), then closes the peer. Leave is
   idempotent and cancellation-proof (a region switch cancelling the
   caps job cannot strand a half-closed peer). An engine-reported ICE
   failure fails the session and logs it out the same way.

## App-facing API

`ViewerSession.voice` (`VoiceController`):

- `engine: VoiceEngine?` — the app installs its platform engine here;
  joins fail cleanly ("No voice engine installed") until it does.
- `gridKey: String?` — the app sets its login grid's key ("agni", …)
  for STUN defaults.
- `availability: StateFlow<VoiceAvailability>` — the gate.
- `state: StateFlow<VoiceSessionState>`, `failure: StateFlow<String?>`.
- `participants: StateFlow<Map<UUID, VoiceParticipant>>` — level,
  speaking, muted, gain per participant.
- `parcelVoice: StateFlow<ParcelVoiceInfo?>`, `refreshParcelVoice()`.
- `joinLocal(parcelLocalId?)`, `joinMultiagent(channel, credentials)`,
  `leave()`, `setPrimary(bool)`, `setMicrophoneMuted(bool)`,
  `setPeerMuted(id, bool)`, `setPeerVolume(id, volume, initialJoin)`,
  `updateSpatial(sp, sh, lp, lh)`.

`Caps.WANTED` now also requests `VoiceSignalingRequest`,
`SimulatorFeatures` and `ChatSessionRequest` (the latter feeds
multiagent channel/credentials; consuming ChatSessionRequest itself is
app/session work above this layer).

## The engine boundary

`VoiceEngine.kt` is the whole contract. The core emits/consumes SDP
strings, ICE candidates and SLData text; the engine owns everything
media: peer connections (Unified Plan, `max-bundle`, required RTCP
mux), capture/render, and the data channel transport. Interfaces:
`VoiceEngine.createPeerConnection(iceServers)`,
`VoicePeerConnection` (`createDataChannel` — before `createOffer`,
`addMicrophoneTrack`, `createOffer`, `setLocalDescription`,
`setRemoteDescription`, `setMicrophoneEnabled`, `close`), and the
listener interfaces for ICE candidates / gathering completion / ICE
failure and channel open/message. Listener callbacks may arrive on any
engine thread and must never block; the core funnels them onto its
signaling scope.

Known engine candidates: `dev.onvoid.webrtc:webrtc-java` on the JVM
(the PC bridge app), libwebrtc wrappers on Android (the Lumiya P4 work
used `com.infobip:google-webrtc`), Swift/WebRTC on Apple platforms.
None is bundled here.

## Deliberate simplifications of this chunk

- **One active session.** The viewer keeps one session per
  neighbouring region and swaps primaries. `VoiceChannelSession` is
  written to be reusable per region, and `setPrimary` already speaks
  the swap protocol, but `VoiceController` holds a single session and
  leaves it on region entry. A multi-region client layer is a later
  chunk.
- **No session retry.** Trickle failure and ICE failure are surfaced
  (event + state); re-provisioning policy is the app's, as it is the
  viewer's client layer's.
- **Group/P2P** channels can be provisioned (`joinMultiagent`), but
  obtaining `channel`/`credentials` via ChatSessionRequest is not
  implemented here.

## What remains for a live voice call

1. A platform engine behind `VoiceEngine` per platform (JVM first:
   webrtc-java in linkpoint-pc), installed on `session.voice.engine`
   with `gridKey` set.
2. App wiring: mic/speaker device selection in the engine, voice UI
   (the PC app's M4 voice panel already has the pickers + readiness
   check), spatial updates fed from the 3D view at render cadence.
3. Joe's on-grid test: join a WebRTC region, speak, hear, cross a
   region border. Nothing in this chunk has touched a live grid —
   verification is the unit suite against fake caps/engine plus the
   Lumiya P4 design's prior art.
