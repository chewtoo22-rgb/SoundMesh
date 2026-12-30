# Changelog

All notable changes to SoundMesh are documented here.

## Unreleased

### Security (protocol v2 — every phone needs this build)
- LAN pairing: the master shows a 12-character pairing code; speakers enter it once. Codes are stored app-private and excluded from backups.
- Every packet (audio, sync, control, telemetry, announces) carries an HMAC-SHA256 tag and a replay counter; speakers no longer accept the first sender on the network as master.
- Replay state and the speaker's master lock follow an authenticated per-install sender id, not the source IP, so packets re-sent from another address cannot pose as a new sender.
- A speaker that is just starting or re-pairing only accepts a master after a sealed ping echoing a random join challenge from its own announce, so recorded traffic cannot be replayed to it.
- Recovers on its own when a phone restarts after its clock was set back (speaker re-joins after 8 s, master forgets an idle speaker after 30 s); a speaker refuses counters ahead of the live master's, so recordings from before such a restart cannot be replayed to it.
- Version 1.2.0 (versionCode 3): protocol v2 does not interoperate with 1.1.
- Unauthenticated, tampered, replayed and SoundMesh 1.1 packets are dropped, with an on-screen reason (old version, wrong code, not paired, clock off).
- Protocol version moved into the header flags byte (`0x21` for v2). Unit tests cover signing, tampering, truncation, wrong key, replay window and PBKDF2 vectors.

### CI
- CI: APK file name, release name and release notes now come from `versionName` in `app/build.gradle.kts` instead of a hard-coded version.
- CI: workflow token is read-only by default; only a separate release job (never run for pull requests) can write, and it does not re-publish a build tag that already exists.

## 1.1.0 — 2026-12-29

Published as GitHub release `apk-37` (debug-signed).

First tested on 2026-10-04 as the 1.1-test build.

- Four-timestamp clock synchronization with network-delay compensation and a low-jitter sample filter.
- Auto-Sync buffer changes no longer overwrite clock offsets or reset duplicate-frame protection.
- Service-owned engines survive Activity teardown; notification Stop releases audio/network resources.
- Correct media-projection/microphone foreground types; capture revocation pauses playback and requests new consent.
- Blocking AudioRecord teardown unblocks reads before releasing the recorder.
- Restarted-master session IDs reset sequence/clock state; master timeout and explicit-IP pinning support reconnecting.
- Exact nanosecond synth pacing avoids accumulating a 44.1 kHz rate mismatch.
- Unit tests must pass before APK publication; clock/session and service-lifetime regressions covered.
- Version code incremented to 2. Hardware sync and Bluetooth latency remain device-test items.

## 1.0.0

### Added
- Project README, MIT LICENSE, CONTRIBUTING guide
- Wire protocol documentation (`docs/PROTOCOL.md`)
- Unit tests for `MeshProtocol` header encode/decode
- Shared protocol header builder + `parseHeader` validation helpers

### Changed
- Branding: `SoundMeshTheme` (legacy `MyApplicationTheme` kept as alias)
- Android theme resource → `Theme.SoundMesh`
- Notification channel / service copy use string resources
- Notification small icon uses launcher mipmap (more reliable than large logo art)
- Android CI uses Gradle wrapper, caches JDK, uploads APK artifact
- `.gitignore` expanded for keystores, APKs, and secrets

### Fixed
- Safer payload length handling when building audio packets
