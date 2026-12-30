# SoundMesh wire protocol

Transport: **UDP** on the local LAN (multicast group `239.255.42.99` plus unicast where useful).

| Port | Purpose |
|------|---------|
| `9876` | Audio + control (`AUDIO_PORT`) |
| `9877` | Discovery helpers (`DISCOVERY_PORT`) |

## Packet layout (protocol v2, SoundMesh 1.2+, big-endian)

| Offset | Size | Field |
|--------|------|--------|
| 0 | 2 | Magic `0x53 0x4D` (`SM`) |
| 2 | 1 | Message type |
| 3 | 1 | Flags: high nibble = protocol version (`2`), bit 0 = authenticated (`1`), bits 1-3 reserved. v2 packets carry `0x21`. |
| 4 | 8 | Sequence number |
| 12 | 8 | Timestamp (nanos, presentation or event time) |
| 20 | 2 | Payload length N (unsigned, max 32000) |
| 22 | N | Payload |
| 22+N | 8 | `senderId`: random 64-bit id of the sending install |
| 30+N | 8 | `authSeq`: per-sender replay counter |
| 38+N | 32 | HMAC-SHA256 over bytes `0 .. 38+N` (header, payload, senderId and authSeq) |

A packet is valid only if its length is exactly `22 + N + 48`. The first 22 bytes are
the 1.0/1.1 header, so `MeshProtocol.parseHeader` still reads them.

Helpers: `MeshProtocol.create*` build the unsigned body, `MeshAuth.seal` sets the flags
and appends the trailer, `MeshAuth.open` verifies, `ReplayGuard.check` filters replays.

## Pairing and authentication (1.2)

SoundMesh 1.1 and older accepted the first host that sent a packet as the master and
carried no authentication, so anyone on the same Wi-Fi could take over a speaker or
inject audio, volume, EQ or timing. 1.2 requires every phone in a mesh to be paired.

**Pairing code.** The master creates a random 12-character code from the Crockford
base32 alphabet `0-9 A-Z` without `I L O U` (60 bits from `SecureRandom`), shown as
`XXXX-XXXX-XXXX` in *Pair Satellite Speakers*. Each speaker types it once. Input is
case-insensitive, ignores spaces and dashes, and reads `O` as `0` and `I`/`L` as `1`.
Codes live in app-private SharedPreferences `soundmesh_pairing`, which is excluded
from cloud backup and device transfer. The master can issue a new code at any time;
every speaker then has to enter it again.

**Key.** `key = PBKDF2-HMAC-SHA256(code, salt = "SoundMesh/pairing/v2", 10000 iterations, 32 bytes)`.
All phones in a mesh share it. It is never logged or sent.

**What is authenticated.** Every packet in both directions: audio frames, sync ping/pong,
clock sync, stream session, beacon, stats, config, auto-align, speaker tuning, chirp
and speaker announce. There is no unauthenticated mode.

**Sender identity.** Each install picks a random 64-bit `senderId` once (kept in
`soundmesh_pairing`) and puts it in every packet, under the MAC. Receivers key replay
state and the speaker's master lock on `senderId`, never on the source IP: a UDP source
address is not authenticated, so a device without the code could otherwise re-send a
captured packet from a new address and have it treated as first contact (taking over an
unlocked speaker, or pointing the master's unicast traffic for a speaker at itself).

**Receive order.** (1) a speaker with a pinned master IP drops other addresses, and a
speaker locked onto a master drops packets that claim another `senderId` (both before
any crypto); (2) length/magic/version/flags and exact-length checks; (3) HMAC compared
in constant time; (4) message type must be one the role accepts (a speaker only takes
master messages, the master only announce/pong), and a locked speaker re-checks the
now-authenticated `senderId`; (5) a speaker that is not locked yet drops everything except
a sync ping that echoes its current join challenge (below); (6) replay check; (7) only then
may the packet lock the speaker onto its master or change any state.

**Join challenge.** Counters alone cannot tell a recording from live traffic on a speaker
that has no replay state yet (app just started, code just entered, new master IP pinned,
or no accepted master packet for 8 s):
any counter inside the first-contact window looks fresh. So each speaker picks a random
64-bit challenge (16 lower-case hex digits) whenever it starts joining, sends it as the
last field of its sealed announces, and acts on nothing from a master until it gets a
sealed `TYPE_SYNC_PING` whose payload is exactly that challenge. The master stores the
latest challenge from each speaker's authenticated announce and echoes it in the unicast
ping it sends that speaker every 1.5 s. Only a master that holds the key and runs now
can seal such a ping, and a recording carries an older challenge or none. The speaker
then locks onto that ping's `senderId`, and its replay window starts at that ping's
counter, so recorded packets more than 2 seconds older are refused. Joining therefore
takes one announce plus one ping (up to about 3.5 s). The challenge is not secret.
A recording can also be *newer* than live traffic: a master restarted after its wall
clock was stepped back counts from below what it sent before. So a speaker also refuses
any packet whose counter is more than 2 seconds ahead of the newest live challenge echo's
counter plus the local (monotonic) time elapsed since it. Live echoes move that ceiling,
so a forward clock step on the master costs at most one ping period (1.5 s).

**Replay protection.** `authSeq` is `max(previous + 1, wall-clock microseconds)` on the
sender (one counter per process), so it rises with every packet and keeps rising across
a restart. Consecutive packets are usually thousands of counter units apart, and one
sender's multicast (audio, stats) and unicast (pings, clock sync, tuning) reorder freely
on Wi-Fi, so receivers accept any counter that is at most 2 seconds (2,000,000 units)
behind the highest one seen from that `senderId` and is not one already accepted. The
last 512 accepted counters per sender are remembered exactly; anything older than those
is below a floor and refused, so no counter is ever accepted twice. The first packet from a
sender must also be within 10 minutes of the receiver's wall clock (on a speaker that is
the challenge-answering ping). Duplicates are dropped silently,
because the master gets each announce by both unicast and multicast.

**Versioning and mixed meshes.** 1.1 packets have flags `0` (version 0); 1.2 drops them
and shows "runs SoundMesh 1.1 or older" on screen. A 1.1 speaker never plays from a 1.2
master: its unsigned announces are dropped, so it never gets sync pings. Install 1.2
on every phone. Other failures shown on screen: wrong pairing code (HMAC mismatch),
unpaired speaker, newer protocol version, and a sender clock more than 10 minutes off.

**Limits.** This is authentication, not encryption: audio and telemetry can still be
read by anyone on the LAN. The key is shared, so any paired phone could act as a
master. A sender whose wall clock was stepped back across a restart has counters below
what its peers saw; a speaker re-joins from scratch (new challenge) after 8 s without an
accepted master packet, and the master forgets a speaker's counter after 30 s without an
accepted packet from it, so both recover on their own (recordings from before the
step are refused by the ceiling above). A packet that was lost on its way can be
injected by someone who captured it for up to 2 seconds, the same as a late delivery.
The master has no join challenge: a master that has just started accepts a speaker
announce recorded in the last 10 minutes (as does a running master for a speaker it has
not heard from for 30 s) and sends that speaker's pings, clock sync and tuning to the
address it came from until the speaker's next real announce (every 2 s). If that speaker
is switched off, the recorded announces can keep a stale entry for it in the master's
list for as long as the recording runs. This cannot make any phone play or obey
anything: the pings carry an old challenge, and tuning and clock sync name that speaker. HMAC adds 48 bytes and one SHA-256
pass per packet (2118-byte audio frames).

## Message types

| Code | Name | Payload |
|------|------|---------|
| `0x01` | `TYPE_AUDIO_DATA` | Raw interleaved stereo PCM 16-bit LE frames |
| `0x02` | `TYPE_SYNC_PING` | Sync probe, unicast; payload is the target speaker's join challenge (16 hex digits) or empty |
| `0x03` | `TYPE_SYNC_PONG` | `speakerId|speakerReceiveNanos|speakerSendNanos`; header echoes ping sequence/send time |
| `0x04` | `TYPE_ANNOUNCE_SPEAKER` | `id\|name\|battery\|…\|deviceModel\|joinChallenge` pipe fields (challenge always last) |
| `0x05` | `TYPE_MASTER_BEACON` | `name\|ip\|isPlaying` |
| `0x06` | `TYPE_COMMAND_VOLUME` | Volume command |
| `0x07` | `TYPE_COMMAND_PLAYSTATE` | Play / pause |
| `0x08` | `TYPE_IDENTIFY_CHIRP` | Locate speaker |
| `0x09` | `TYPE_AUTO_SYNC_ALIGN` | `targetPlayNano\|delayOffsetMs` |
| `0x0A` | `TYPE_CONFIG_UPDATE` | `latencyMode\|audioProfile` |
| `0x0B` | `TYPE_MASTER_STATS` | Telemetry pipe fields |
| `0x0C` | `TYPE_SPEAKER_TUNING_UPDATE` | Per-speaker DSP assignment |
| `0x0D` | `TYPE_CLOCK_SYNC` | `speakerId|masterMinusSpeakerNanos|roundTripNanos`; ping sequence |
| `0x0E` | `TYPE_STREAM_SESSION` | Master lifetime UUID; changed session resets receiver clock and sequences |

## Audio framing

- Sample rate: **44100 Hz**
- Channels: **2** (stereo)
- Sample format: **16-bit PCM**
- Default samples per frame: **512** (~11.6 ms) → **2048** payload bytes

Receivers use a bounded priority queue ordered by presentation timestamp, drop oldest when backlog grows, and ignore non-increasing sequence numbers to avoid doubled frames.

## Extending the protocol

1. Add a `TYPE_*` constant in `MeshProtocol`.
2. Build packets with the shared header helpers and send only `MeshAuth.seal(...)` output.
3. On receipt, `MeshAuth.open` then `ReplayGuard.check` before reading the payload, and
   add the type to the receiving role's accepted set.
4. Add encode/decode unit tests under `app/src/test`.
5. A change to the layout or the MAC input needs a new `PROTOCOL_VERSION`.

## Clock synchronization (1.1)

Master sends t1, speaker timestamps receive t2 and response t3, master timestamps t4.
Round-trip network time is `(t4-t1)-(t3-t2)` and master-minus-speaker offset is
`((t1-t2)+(t4-t3))/2`. Invalid or >1 second exchanges are rejected. The master returns
the lowest-RTT of the last 8 samples; delayed replies cannot overwrite newer estimates.
Receivers translate audio PTS using the measured offset and local trim. Auto-align
never treats future PTS as the current clock. Symmetric network delay is assumed;
hardware output latency and clock-rate correction still need physical-device testing.
Install 1.1 on every phone; old builds only provide a coarse ping offset.
