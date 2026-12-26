# Decisions that deviate from, or resolve open points in, `PLAN.md`

## D1 — Identity keys are EC P-256, not Ed25519

`PLAN.md` §2.2 specifies Ed25519 identity keys in the Android Keystore. Implemented as
**secp256r1 (P-256) with ECDSA-SHA256** instead.

The plan's actual requirement is that the private key is generated on-device, is
hardware-backed where available, and never leaves. Android Keystore only supports Ed25519
from **API 33**, and only on some vendor implementations; below that an Ed25519 key would
have to live in app storage wrapped by a Keystore AES key — software, exportable in
principle, and weaker than what the plan asks for. P-256 has been Keystore-native since
API 23 and StrongBox-eligible since API 28, so on `minSdk 26` every device gets the
property the plan wanted.

It also makes §2.2's second clause work: the WebSocket's self-signed certificate is
issued *directly from the identity key*, so "bound to its identity key" is an identity
rather than a derivation. Android's TLS stack (Conscrypt) does not accept Ed25519
certificates, so with Ed25519 the cert key and the identity key would have to be
different keys with a signed statement linking them.

Nothing above the `IdentityKey` / `IdentitySigner` interfaces knows the algorithm.

The key permits `DIGEST_NONE` as well as SHA-256. Conscrypt signs the TLS handshake as a
pre-hashed digest through the key handle, and a key restricted to SHA-256 refuses that
operation — every connection to the camera fails. Do not narrow it.

## D2 — Verification phrase is a character code, not words

§2.3 calls for "a short verification phrase" shown on both devices during pairing. It is
rendered as **8 characters in two groups** (`MK4T-9QPX`) over the same ambiguity-free
alphabet as the roster fingerprints, rather than a wordlist.

Both devices display it at the same moment and the user compares them side by side; that
is a matching task, not a recall task, so the memorability a wordlist buys is not used,
and 256 words of embedded data is a maintenance liability. 40 bits over a 120-second
window is far beyond what a relay attack can search.

## D3 — Handshake transcripts are length-prefixed and domain-separated

Every signature covers a canonical transcript in which each field is length-prefixed, so
no two different field splits can produce the same bytes. Camera and viewer signatures
cover the *same* transcript under *different* role labels, so a signature from one role
can never be replayed as the other's.

## D4 — The invite pins the identity key, not the certificate

`PLAN.md` §2.3 puts four things in the QR: the camera's identity public key, its
certificate fingerprint, host/port, and the one-time token. The certificate fingerprint
is gone.

D1 made the TLS certificate an artifact of the identity key — the Keystore issues it from
that key and nothing else. Pinning both is therefore pinning the same secret twice, and
two pins for one key is a state that can disagree with itself for no benefit. The viewer
pins the SubjectPublicKeyInfo and its trust manager checks the served certificate's key
against it, which additionally survives the camera reissuing its certificate.

The transcript still binds a certificate hash, and that binding is not redundant: it is
the SHA-256 of the certificate **actually presented on this connection**, which the viewer
reads off the live TLS session rather than from the QR. That is what makes the signature
say something about *which* channel was authenticated (§2.5's argument, one layer down).
It is why `ViewerHandshake` is constructed in `onOpen` and not before — the value does not
exist until TLS has completed.

Dropping the field also takes the invite from ~280 to ~245 characters, back inside a
version-10 QR.

## D5 — RPC rides the signaling channel, not a DataChannel

`PLAN.md` §4.2 puts the RPC envelope on the WebRTC DataChannel. Here it goes over the
signaling WebSocket.

Alfred puts RPC on the DataChannel because its signaling is a cloud relay it does not want
to route control traffic through. Ours is a direct, pinned, mutually authenticated
WebSocket to the camera itself — so the reason does not carry over, and insisting on the
DataChannel would mean **spinning up a peer connection and a media session to read the
battery level or the access roster**. Browsing clips or checking who has access should not
cost a camera wakeup and an H.264 encode.

A DataChannel as a second path while a session is up would buy nothing: the WebSocket has to
stay open for the session anyway, because closing it is how a revoke ends one.

## D6 — One encoder continuously; a second one only while somebody is watching

`PLAN.md` §6 makes "one H.264 encode feeds both the live session and the recorder" the
key battery and thermal trick. Implemented as: **the continuous path has exactly one
encoder**, and a second encoder exists only for the minutes a viewer is actually
connected.

With nobody watching — which is the state the camera is in essentially always — there is
no WebRTC encode at all, only the recorder's MediaCodec. That is where the trick pays,
and it is paid in full.

Teeing WebRTC's encoder into the muxer during a live session was the alternative, and it
is worse for a reason that has nothing to do with effort: **WebRTC's bitrate is driven by
congestion control**. Feeding its output to the file would mean a recording that gets
worse because the Wi-Fi was busy — degrading the one artifact that has to be good later,
in exchange for saving encoder time during the rarest state. The recording keeps its own
encoder and its own bitrate.

Both encoders read the same masked frames from the same capture, so the privacy mask and
the camera controls apply identically to each.

## D7 — The audit log keeps a tail marker outside the database

§2.7's hash chain detects an edited or deleted row, and the instrumented test written to
prove it found the gap: **deleting the last row leaves a chain that verifies perfectly.**
A chain proves nothing about entries that were never there.

That is not a corner case. The last row is `CONNECTION_REJECTED` for somebody who was just
refused, or `SESSION_OPENED` for somebody who just looked — truncation is the natural
attack, not an exotic one.

So `AuditLog` also writes `{seq, chainHash}` to `audit-head.bin` in app-private storage
after every append, and `verify()` reports a log shorter than its own marker as tampering
rather than as a short history. It is defence in depth rather than a proof — somebody who
can rewrite the database can rewrite the file next to it — but it turns a silent,
single-statement truncation into one that has to know about and match a second artifact.

Covered by `AuditTamperTest` on device, which deletes from the middle, deletes the tail,
and empties the table.


## D8 — LiteRT instead of the TFLite Task Library, for 16 KB page compatibility

Android 15 allows a 16 KB memory page, and a native library whose ELF `LOAD` segments are
aligned to 4 KB cannot be mapped on such a device. Of the six native libraries this APK
packages with that library, exactly one was 4 KB aligned: `libtask_vision_jni.so`, from
`org.tensorflow:tensorflow-lite-task-vision:0.4.4`. The other five — including libwebrtc —
were already at `0x4000`.

`0.4.4` is that library's **last** release; the Task Library was deprecated before the
16 KB requirement existed, so there is no version to upgrade to. Two replacements were
measured rather than assumed:

| Candidate | Alignment | Why not / why |
|---|---|---|
| MediaPipe `tasks-vision` | 16 KB | Pulls `datatransport` + `firebase-encoders`, a telemetry stack. §2.9 says no analytics — not "disabled", absent. |
| `com.google.ai.edge.litert:litert:1.4.0` | 16 KB | Depends on nothing but its own API. **Chosen.** |
| `litert:2.0.2` | — | Pulls Play services and asset delivery. |

Re-checked at `litert:2.2.0` (August 2026): it still resolves `litert-api`, which still
depends on `com.google.android.play:ai-delivery`. The 1.4.0 pin stands, and this note
exists so the next person does not resolve those POMs a third time.

LiteRT is the interpreter alone, so the two things the Task Library was doing now live in
our code: the label map ships beside the model as an asset, and the four output tensors are
read directly. That is less of a change than it sounds, because the model ends in a
`TFLite_Detection_PostProcess` op — decoding and non-maximum suppression already happened
inside the graph, so there is no postprocessing to get wrong. The output *order* is a
contract of that op rather than of this file, so `ObjectDetector.create` verifies the
tensor shapes and returns null instead of producing confident nonsense.

**The property is now checked at build time.** Every `.so` here comes from a prebuilt
dependency, so 16 KB compatibility is decided entirely by which versions are pinned —
exactly the thing that regresses silently on a routine bump. `verifyDebugNativeAlignment`
and `verifyReleaseNativeAlignment` parse the ELF program headers of every packaged library
and fail the build below 16 KB, each finalizing its own `assemble` task and taking that
variant's APK directory as a declared input.

The check is only worth having if it has been watched to fail, so it is re-tested against a
deliberately 4 KB-aligned APK whenever it changes.

## D9 — The toolchain tracks the current stable line, not `PLAN.md` §8

§8 pins a December 2024 toolchain and says checksums are locked in
`gradle/verification-metadata.xml`. Both statements have been replaced rather than
adjusted: the versions are now the current stable line — AGP 9, Gradle 9, Kotlin 2.4,
compileSdk 37 — and the lock file exists.

The bump was not optional. Current AndroidX refuses to be consumed below AGP 9.1 and
compileSdk 37, so the alternative was pinning AndroidX backwards to keep AGP 8, which
inverts the intent: the project would be old because it was old.

Two consequences worth knowing before touching the build:

- **AGP 9 carries Kotlin itself.** Applying `org.jetbrains.kotlin.android` to `:app` is
  now an error, and `kotlinOptions` is `compilerOptions`. `:core` still applies
  `kotlin-jvm`; it is not an Android module.
- **compileSdk and targetSdk are deliberately different.** Compile against the newest
  APIs, but opt into Android 16 runtime behaviour, which is what the viewer phone runs.
  Android 17's behaviour changes have not been reviewed here, and raising targetSdk is
  the act that opts into them.

The version that matters for reasons other than currency is **libwebrtc**, which was
twenty months behind. It is a C++ stack parsing untrusted RTP, SRTP and STUN from anyone
who can reach the port, which is T3 and T5 — so it is on the short list of dependencies
where being behind is a vulnerability rather than an inconvenience, along with
Java-WebSocket. Bump those two on their own schedule, not only when something else forces
it.

## D10 — Clips are fragmented MP4 written by media3, not `MediaMuxer`

§5 says "fragmented MP4" and the recorder used `MediaMuxer`, which writes the `moov`
index only on `stop()`. A camera phone that lost power or was killed mid-clip therefore
produced a file with no index and no recoverable video at all — not a truncated clip,
nothing. That is the ordinary way this device dies, and it gets more likely the longer a
clip runs, which phase 4 is about to make routine.

`androidx.media3:media3-muxer` writes the index up front and completes a fragment every
keyframe interval, so the same interruption costs seconds. Fragment duration is tied to
the keyframe interval because a fragment that does not begin on an IDR is not
independently decodable, so no other boundary is worth anything.

It also removed the API 29 floor on timed metadata: media3 writes the `mett` sample entry
itself, so the detection track — and with it the self-describing clip §6 wants — now
exists on every device the app supports, not only Android 10 and up.

## D11 — The recorder picks HEVC; the live path stays H.264

§6 assumes H.264 throughout because Alfred needed it: browsers and a decade-wide device
fleet. Neither applies to two phones that both encode and decode HEVC in hardware.

The recorder now probes for a hardware HEVC encoder and uses it, at 60% of the H.264
bitrate for the same quality — which is 40% more history inside the same `maxSizeGb`
ceiling, on a device where storage is what bounds how far back you can look. Only a
hardware encoder counts: a software one would spend more battery and heat than the
smaller file saves, which is the entire justification, so the probe rejects it and falls
back. That also keeps an older camera phone working, since the choice is per device
rather than per build.

The live path is untouched. It has its own encoder (D6) and its bitrate is set by
congestion control rather than by us, so there is nothing to win there and interop to
lose.

## D12 — Alerts run under `specialUse`, and there is a boot receiver

Two ways the app quietly stopped working on a current Android release.

**The alert listener was a `dataSync` foreground service.** For apps targeting Android 15
that type is capped at six hours in any twenty-four. The listener holds one long-lived
connection to the user's own push endpoint for as long as alerts are on, so alerts would
have stopped part-way through every day, silently — the failure §2.8 exists to prevent.
`specialUse` is the type for a connection the app must keep because there is no
third-party push service to keep it for us, and it carries no timeout.

**§9.3's boot receiver did not exist**, though the permission was declared —
`CameraService` was only ever started from a composable, so after a power cut the camera
stayed down until somebody opened the app.

The receiver restarts whichever role the install is, after a reboot or an app update.
When the system refuses a start there is nothing the receiver can do about it, so it posts
an ongoing "not running, tap to resume" notification instead. Stopping is survivable;
stopping silently is not, which is the same argument §2.7 makes about the audit log. The
camera role has a further problem, and a further route, in D13.

## D13 — A blind camera is detected by its frames, and reopened by a visible window

A camera foreground service started from the background — by the boot receiver, after an
app update, or by Android restarting the sticky service after killing it — may keep
running while Android denies it the camera. Nothing fails: CameraX reports
`ERROR_CAMERA_DISABLED` once and gives up, the service is up, and no frame ever arrives.
From Android 15 a `camera` service cannot be started from `BOOT_COMPLETED` at all.

Only a start made while the app has a visible window is granted the camera, so recovery
is a window. `ResumeCameraActivity` is transparent, shows over the lock screen, asks the
service to re-enter the foreground and restart capture, and closes. The trigger is the
frame count rather than any error callback, because silence is the only symptom common to
every way the camera can be lost: fifteen seconds without a frame while capture runs.

The window is not opened when CameraX reports the camera in use by another app. Coming to
the front would take the camera back from an app the phone's owner opened on purpose;
that case gets only the notification, and CameraX reopens by itself when the other app
lets go.

**`SYSTEM_ALERT_WINDOW` is requested for this and nothing else.** It lets the app open an
activity from the background; it does not grant a service the camera, and nothing in the
app draws an overlay. It is optional and granted by the user from the camera's home
screen. Without it, or when the window brings no frames within fifteen seconds, the
service posts a "Camera paused — tap to resume" notification, whose tap opens the same
window. Either way the loss is logged (`camera_blind` / `camera_recovered`) and said on the
camera phone; it is never silent.

## D14 — A session alert skips the viewer that opened the session

§2.7 sends a push to every paired viewer when a session starts. The viewer that started it
learns nothing from being told so, and an alert on every open trains its owner to ignore
the one that matters: a session they did not start. Every other paired viewer is still
told, and the session is in the audit log either way.

## D15 — Protection caps the recording mode; it never rewrites it

The `recording_mode` setting is the user's request and only the user changes it: from a
viewer or the camera's own screen (both audited), or by a timed revert the camera enforces
itself. `HealthPolicy` (`:core` `health/`) turns heat, charge and storage into a cap (after heat has first been met by throttling, D17), and
the recorder applies `effective = min(requested, cap)` through `RecordingGate`. When the
cap lifts the requested mode resumes on the next tick, because a camera that paused itself
at 3 a.m. must not wait for someone to notice and re-enable it.

`NO_CONTINUOUS` degrades `CONTINUOUS` to `DETECTION`, not `OFF`: a camera that stops
recording when it is heated can be blinded with a hair dryer, one that falls back to event
recording and says so cannot. `NO_RECORDING` (critical heat, storage below half its floor)
keeps nothing and refuses a manual clip with the cause; alerts still fire. A level rises at
once and falls only after ten minutes lower, so a reading at a threshold makes one
transition. Turning thermal or battery auto-pause off removes only the `PAUSE` rung;
`CRITICAL` always caps, because past it the risk is the battery, not the footage.

Auto-pause is the camera protecting itself, not an access, so it is in the diagnostics
log (`health_state`, `recording_cap`) and not the audit chain. The pause saves less heat
than it sounds: one encoder runs in every mode (D6), so a pause stops the muxer and the
flash writes, not the encode. Whether that is enough is measured at GATE-H; if it is not,
the next lever is a lower capture tier.

## D16 — The DTLS check is a consistency check, and the guarantee is the channel

`Sdp.dtls_fingerprint` travels in the same message as the `sdp` it describes, so comparing
the two does not make an independent commitment. What protects the media path is that an
SDP is accepted only over the pinned, mutually authenticated signaling channel (D3), and
that `DtlsCommitment` refuses a fingerprint that differs from the one an earlier SDP of the
same session established. A real independent commitment would declare the fingerprint in
the signed handshake before any SDP; it was not built because nothing reachable without
authentication can inject an SDP, and it would change the handshake transcript.

## D17 — Heat is met by throttling at 36 °C, then pausing, and the limit is set to be watched

Throttling and pausing are different things. **Throttling sheds load and leaves recording
as asked.** While it is engaged, capture runs at the idle frame rate and the detector
interval is doubled, in any recording mode; a live session's bitrate cap is lowered, and
the resolution is lowered while a session is open; the app's own windows are dimmed.
Each of those is undone when the throttle releases, and none of them
changes what is kept. A recorder and capture tier drop is not built; it is planned for
phase 5.1. Charger hold is not built (`SCOPE.md`). **Pausing is the recording cap of
D15**: continuous recording falls back to detection clips. Throttling comes first and
pausing only if throttling has not been enough.

Samsung advises keeping a phone under 35 °C. The thermal axis of `HealthPolicy` warns at
34 °C, throttles at 36 °C battery temperature, pauses at 40 °C, caps recording outright at
50 °C, and releases a level only after ten minutes at least 2 °C below it. 36 is one degree
above the advice on purpose: liberal enough not to fight a phone that sits near 35 °C while
charging, tight enough to act well before the platform's own `SEVERE` status. The platform
status maps the same way: `MODERATE` throttles, `SEVERE` pauses, `CRITICAL` caps. The 40 °C
pause point is a starting value to retune from observation.

The temperature rungs apply on every device together with the platform status, and the worse
of the two sets the level; a temperature rung that only runs when the platform gives no
status never acts on a modern phone. `RuntimeStatus.thermal_throttled` is true while the
axis is at the throttle rung or above, and the recording cap is reported separately.

The limit is an observed guess, not a measured one: an unattended 18-hour soak plugged in
reached 39 °C, so a continuous recorder on a charger will throttle often at 36. What would
show it is too low or that throttling itself hurts, and the conditions that reopen it, are in
the roadmap's *Observation* section. Do not raise the limit without those logs.

## D18 — A flood of refused connections may cost CPU; it must not strain the camera

A 60 s flood of 100 connections from one unpaired address raises the camera's process CPU by
11 to 17 points over its reading while it encodes a live session (one `top` spike of 40 as the
sockets close together). The camera keeps recording, the held session never drops, nothing
restarts, and the audit log grows by single digits a minute. That is accepted: the goal is that
refusing a peer does not waste or strain CPU, and a bounded handshake cost per refused
connection meets it. The GATE-SEC criterion is the median of six flood samples within 25 points
of the median of three pre-flood samples.

Do not add a per-source ban or tarpit to shave that cost without new evidence that it strains the
camera: it adds state, and a viewer retrying after a failed pairing would be locked out of its own
camera. The per-source and total connection limits (`ConnectionLimiter`) and the coalesced
`CONNECTION_REJECTED` rows are the bound.

## D19 — The default alert endpoint has a budget of 250 messages a day per public IP

Anonymous ntfy.sh counts every publish against the sender's public IP: 250 messages, shared by
every device behind it. Both phones and the dev box share one home address, so the camera's
alerts, a viewer's health pushes and any harness run draw on the same budget. Past it, publishes
return 429 (`code 42908`) and alerts stop until the counter resets. `GET https://ntfy.sh/v1/account`
reports `messages_remaining`.

The camera's `alert` line carries `status` (the first non-2xx answer) when a push is refused, so a
429 is visible in `camera.jsonl` rather than only as `delivered` below `recipients`. If normal use
approaches the budget, point the alert endpoint at a self-hosted https server (`AlertEndpoint`
accepts any https host); do not add retries, which spend the same budget.

## D20 — Urgent alerts spend a reserve of the push budget that ordinary detections cannot

A detection alert is urgent when two independent signals agree within a short window: a person
and a distress sound, or two different distress sounds (`AlertUrgency`). A lone shout or a
person in view stays ordinary. Urgency travels as `AlertPayload.urgent` inside the sealed body;
it is never a provider-visible priority, so the push provider learns nothing it did not before.

The last `AlertReserve.RESERVE` messages of an endpoint's budget (D19) are for urgent, session
and health alerts. Before an ordinary detection or response-action push the camera reads the
provider's own counter (`GET /v1/account`, which does not spend it) and holds the push back when
it would cut into the reserve; `held` and `remaining` on the `alert` line in `camera.jsonl` say
when that happened. An unreadable counter, or a server that reports no limit, holds nothing:
dropping an alert on a guess is worse than spending the reserve.

## D21 — Lenses: the ultra-wide is its own camera id, and a second lens runs only on proven pairs

On the camera phone the ultra-wide is a separate back camera (`LensInfo.Reach.CAMERA_ID`, camera id 2),
so it opens directly rather than as a zoom ratio below 1.0 on the logical camera. No logical
camera there exposes its physical lenses, so two back lenses can never run at once.

The camera phone's 4× telephoto is not reachable and is not to be re-investigated: it is HAL camera 52
(19 mm, inside logical cameras 20 and 21), and Samsung lists only ids 0–4 to apps outside a
package allowlist compiled into `libcameraservice.so` (its own camera app, Snapchat, …) —
`getCameraCharacteristics` and `openCamera` on 52, 20, 21 and 23 throw "Unknown camera ID". Id 4
is the depth (ToF) sensor, `DEPTH_OUTPUT` only. Reach beyond the wide is the wide's own zoom
(ratio 1–8, digital on id 0).

Concurrent capture runs only a pair the camera has itself proven: `LensProbe` keeps the sets that
held 24 fps through a full trial (`ConcurrencyVerdict`), and `ConcurrentPairs` is the only source
`LensSelections.rejection` accepts. What the HAL lists as concurrent is a claim, not evidence; a
listed pair that drops frames is the common case. A device that has never been probed refuses
every second lens.

Each lens detects on its own frames and a detection keeps only that lens's clip, because the two
lenses watch different places. Sound, manual clips and continuous mode drive every lens. Urgency
(D20) matches the raw category, while the alert text names the lens. One TFLite interpreter is
shared between the lenses. The second lens is the first thing heat or a recording cap drops
(`HealthState.secondaryAllowed`). One `CameraBinder` owns the camera provider: a capturer that
calls `unbindAll` itself takes the other lens's camera down with it.

## D22 — The camera signs its alerts, and a viewer holds a camera to it once it has

Sealing an alert takes only the viewer's public key, so an alert that opens says nothing about who
wrote it. The camera therefore signs each one with its identity key, the key the viewer pinned at
pairing (`AlertSignature`). The signature is bound to the viewer's alert key and separated by
domain from the handshake's signatures. It sits inside the sealed body, so the push provider
cannot tell a signed alert from an unsigned one.

It is an ordinary field that an older viewer skips, and it covers the bytes before it rather than
a list of fields, so either end can be the newer one. A viewer accepts an unsigned alert from a
paired camera only until that camera's first signed one. Pairing the camera again starts that over,
which is what to do after moving a camera back to a build that does not sign.

A refused alert shows the same "Check your camera" as a body that does not open, never what it
claimed, and `refused` on the `alert` line in `viewer.jsonl` says why. Do not make refusal silent:
a missed alert costs more than a nudge. For the same reason a camera that cannot sign sends the
content-free ping, not an unsigned alert.

## D23 — A camera's state is readable before the first unlock, its clips are not

Android keeps ordinary app storage sealed after a reboot until somebody enters the PIN. A camera
that waits for that is off after every power cut, so the camera role keeps its database, settings,
audit marker and diagnostics in device-protected storage, which is readable from boot. Capture
never starts without the privacy masks, which is why the settings had to move and not be defaulted.

The cost falls on one state only: a phone taken while it has been restarted and not yet unlocked.
Whoever holds it can read the viewers' labels, public keys and alert topics, the access history and
the settings. They cannot act as the camera, because its identity key does not leave the keystore.
A phone that has been unlocked since it booted protects both kinds of storage equally.

Clips keep the stronger protection. Those recorded before the first unlock wait in open storage and
are copied into sealed storage at that unlock, one at a time, so the move needs one clip's worth of
spare space. While the phone is locked a sealed clip looks missing, so retention, clean-up and
delete leave its record alone. Pairing still needs an unlocked phone, and a viewer's state stays
sealed: that phone is unlocked daily and gains nothing.
