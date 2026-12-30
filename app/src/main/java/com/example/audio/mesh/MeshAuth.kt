package com.example.audio.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * LAN pairing and packet authentication for SoundMesh wire protocol v2 (1.2.0).
 *
 * Every device in a mesh holds the same 256-bit key, derived from a pairing code
 * shown on the master. Every packet carries an HMAC-SHA256 trailer and a per-sender
 * counter; receivers drop anything that is unauthenticated, tampered, replayed or
 * from SoundMesh 1.0/1.1. There is no unauthenticated mode.
 *
 * Pure JVM code (javax.crypto only) so it is unit tested without a device.
 */
object PairingCode {
    /** Crockford base32: no I, L, O or U, so codes are easy to read aloud and type. */
    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** 12 symbols x 5 bits = 60 bits of entropy from SecureRandom. */
    const val LENGTH = 12

    const val PBKDF2_ITERATIONS = 10_000
    const val KEY_BYTES = 32
    private val SALT = "SoundMesh/pairing/v2".toByteArray(Charsets.UTF_8)

    fun generate(random: SecureRandom = SecureRandom()): String {
        val chars = CharArray(LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] }
        return String(chars)
    }

    /**
     * Canonical form of a typed code: separators and spaces removed, upper case,
     * and the usual look-alikes mapped (O->0, I/L->1). Returns null when the result
     * is not exactly [LENGTH] alphabet symbols.
     */
    fun normalize(input: String): String? {
        val out = StringBuilder(LENGTH)
        for (raw in input) {
            if (raw == '-' || raw == ' ' || raw == '\t') continue
            val c = when (val u = raw.uppercaseChar()) {
                'O' -> '0'
                'I', 'L' -> '1'
                else -> u
            }
            if (ALPHABET.indexOf(c) < 0) return null
            out.append(c)
            if (out.length > LENGTH) return null
        }
        return if (out.length == LENGTH) out.toString() else null
    }

    /** Display form, e.g. `K7QF-2MXD-9RTA`. Input must already be normalized. */
    fun format(code: String): String = code.chunked(4).joinToString("-")

    /** Derives the mesh key. Throws [IllegalArgumentException] for an invalid code. */
    fun deriveKey(code: String): ByteArray {
        val normalized = requireNotNull(normalize(code)) { "Invalid pairing code" }
        return pbkdf2HmacSha256(normalized.toByteArray(Charsets.US_ASCII), SALT, PBKDF2_ITERATIONS, KEY_BYTES)
    }
}

/**
 * RFC 8018 PBKDF2 with HMAC-SHA256. Implemented on top of javax.crypto.Mac because
 * the `PBKDF2WithHmacSHA256` SecretKeyFactory only exists from Android API 26 and
 * SoundMesh supports API 24.
 */
internal fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray {
    require(password.isNotEmpty() && iterations > 0 && keyLength > 0)
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(password, "HmacSHA256"))
    val hLen = mac.macLength
    val blocks = (keyLength + hLen - 1) / hLen
    val out = ByteArray(keyLength)
    val t = ByteArray(hLen)
    for (block in 1..blocks) {
        mac.update(salt)
        mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
        var u = mac.doFinal()
        u.copyInto(t)
        for (i in 1 until iterations) {
            u = mac.doFinal(u)
            for (j in 0 until hLen) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
        }
        val offset = (block - 1) * hLen
        t.copyInto(out, offset, 0, minOf(hLen, keyLength - offset))
    }
    return out
}

/** Constant-time comparison: run time depends only on the lengths, never on content. */
internal fun constantTimeEquals(a: ByteArray, aOffset: Int, b: ByteArray, bOffset: Int, length: Int): Boolean {
    var diff = 0
    for (i in 0 until length) diff = diff or (a[aOffset + i].toInt() xor b[bOffset + i].toInt())
    return diff == 0
}

enum class AuthFailure {
    /** This device has no pairing code yet. */
    NOT_PAIRED,
    /** Too short, truncated, trailing bytes, bad magic or payload length out of range. */
    MALFORMED,
    /** Protocol v0 (SoundMesh 1.0/1.1) or the authenticated flag is missing. */
    UNAUTHENTICATED,
    /** A protocol version this build does not understand. */
    UNSUPPORTED_VERSION,
    /** HMAC mismatch: wrong pairing code or a modified packet. */
    BAD_MAC,
    /** Counter already seen or older than the replay window. */
    REPLAY,
    /** First packet from a sender whose counter is too far from local wall-clock time. */
    STALE
}

sealed class OpenResult {
    data class Ok(
        val header: MeshProtocol.Header,
        /** Absolute index of the payload in the buffer passed to [MeshAuth.open]. */
        val payloadOffset: Int,
        /** Authenticated sender identity. Key replay state and master locks on this, never on the IP. */
        val senderId: Long,
        val authSeq: Long
    ) : OpenResult()

    data class Rejected(val reason: AuthFailure) : OpenResult()
}

/**
 * Per-sender counter for the authSeq field. It never goes backwards in a process and
 * follows wall-clock microseconds, so a restarted sender continues above the value it
 * used before (provided the wall clock did not move back), and receivers can apply a
 * freshness check on first contact.
 */
class AuthCounter(private val clockMicros: () -> Long = { System.currentTimeMillis() * 1_000L }) {
    private var last = 0L

    @Synchronized fun next(): Long {
        val n = maxOf(last + 1, clockMicros())
        last = n
        return n
    }
}

/**
 * Seals outgoing packets and opens incoming ones with a mesh key. Thread safe.
 * The key is held privately and never printed (see [toString]).
 *
 * [senderId] identifies this device inside the MAC. Receivers key replay windows and
 * master locks on it, because a UDP source address can be spoofed or changed by anyone
 * on the LAN: keyed by IP, a captured packet re-sent from another address would look
 * like fresh first contact. Every [MeshAuth] a device uses should share one
 * [senderId] and one [counter] (see PairingStore), so its counters never repeat.
 */
class MeshAuth(
    key: ByteArray,
    val senderId: Long = newSenderId(),
    private val counter: AuthCounter = AuthCounter()
) {
    private val keySpec: SecretKeySpec

    init {
        require(key.size == PairingCode.KEY_BYTES) { "Mesh key must be ${PairingCode.KEY_BYTES} bytes" }
        keySpec = SecretKeySpec(key.copyOf(), "HmacSHA256")
    }

    // Mac is not thread safe; audio, ping and UI threads all send packets.
    private val mac = object : ThreadLocal<Mac>() {
        override fun initialValue(): Mac = Mac.getInstance("HmacSHA256").apply { init(keySpec) }
    }

    /**
     * Returns a v2 copy of an unsigned packet built by [MeshProtocol]: version and
     * authenticated bits set in the flags byte, then authSeq and the HMAC appended.
     */
    fun seal(packet: ByteArray): ByteArray {
        val header = requireNotNull(MeshProtocol.parseHeader(packet)) { "Not a SoundMesh packet" }
        val bodySize = MeshProtocol.HEADER_SIZE + header.payloadLength
        require(packet.size == bodySize) { "Packet already sealed or has trailing bytes" }

        val out = packet.copyOf(bodySize + MeshProtocol.AUTH_TRAILER_SIZE)
        val reservedBits = packet[MeshProtocol.FLAGS_OFFSET].toInt() and 0x0E
        out[MeshProtocol.FLAGS_OFFSET] =
            ((MeshProtocol.PROTOCOL_VERSION shl 4) or reservedBits or MeshProtocol.FLAG_AUTHENTICATED).toByte()
        ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
            .putLong(bodySize, senderId)
            .putLong(bodySize + MeshProtocol.AUTH_SENDER_ID_SIZE, counter.next())

        val macStart = bodySize + MeshProtocol.AUTH_SENDER_ID_SIZE + MeshProtocol.AUTH_SEQ_SIZE
        val m = mac.get()!!
        m.update(out, 0, macStart)
        m.doFinal(out, macStart)
        return out
    }

    /**
     * Verifies `data[offset, offset + length)`. Checks layout first, then the MAC in
     * constant time. Replay is checked separately with [ReplayGuard], after the MAC,
     * so unauthenticated traffic can never create or move replay state.
     */
    fun open(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): OpenResult {
        if (offset < 0 || length < 0 || offset > data.size - length) return OpenResult.Rejected(AuthFailure.MALFORMED)
        if (length < MeshProtocol.HEADER_SIZE + MeshProtocol.AUTH_TRAILER_SIZE) {
            // A 1.1 packet with a short payload lands here; report it as unauthenticated
            // when it otherwise looks like SoundMesh so mixed meshes fail with a clear reason.
            return if (length >= MeshProtocol.HEADER_SIZE && MeshProtocol.isValidMagic(data, offset) &&
                MeshProtocol.protocolVersion(data[offset + MeshProtocol.FLAGS_OFFSET]) == 0
            ) OpenResult.Rejected(AuthFailure.UNAUTHENTICATED) else OpenResult.Rejected(AuthFailure.MALFORMED)
        }
        if (!MeshProtocol.isValidMagic(data, offset)) return OpenResult.Rejected(AuthFailure.MALFORMED)

        val flags = data[offset + MeshProtocol.FLAGS_OFFSET]
        when (MeshProtocol.protocolVersion(flags)) {
            0 -> return OpenResult.Rejected(AuthFailure.UNAUTHENTICATED)
            MeshProtocol.PROTOCOL_VERSION -> Unit
            else -> return OpenResult.Rejected(AuthFailure.UNSUPPORTED_VERSION)
        }
        if (flags.toInt() and MeshProtocol.FLAG_AUTHENTICATED == 0) return OpenResult.Rejected(AuthFailure.UNAUTHENTICATED)

        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val payloadLength = buf.getShort(offset + 20).toInt() and 0xFFFF
        if (payloadLength > MeshProtocol.MAX_PAYLOAD_LENGTH) return OpenResult.Rejected(AuthFailure.MALFORMED)
        val bodySize = MeshProtocol.HEADER_SIZE + payloadLength
        if (length != bodySize + MeshProtocol.AUTH_TRAILER_SIZE) return OpenResult.Rejected(AuthFailure.MALFORMED)

        val macInputLength = bodySize + MeshProtocol.AUTH_SENDER_ID_SIZE + MeshProtocol.AUTH_SEQ_SIZE
        val m = mac.get()!!
        m.update(data, offset, macInputLength)
        val expected = m.doFinal()
        if (!constantTimeEquals(expected, 0, data, offset + macInputLength, MeshProtocol.MAC_SIZE)) {
            return OpenResult.Rejected(AuthFailure.BAD_MAC)
        }

        val header = MeshProtocol.Header(
            type = data[offset + 2],
            flags = flags,
            seq = buf.getLong(offset + 4),
            timestampNanos = buf.getLong(offset + 12),
            payloadLength = payloadLength
        )
        return OpenResult.Ok(
            header = header,
            payloadOffset = offset + MeshProtocol.HEADER_SIZE,
            senderId = buf.getLong(offset + bodySize),
            authSeq = buf.getLong(offset + bodySize + MeshProtocol.AUTH_SENDER_ID_SIZE)
        )
    }

    override fun toString(): String = "MeshAuth(key=<redacted>)"

    companion object {
        /** A random 64-bit sender identity. */
        fun newSenderId(random: SecureRandom = SecureRandom()): Long = random.nextLong()

        /**
         * The sender id a packet *claims*, read without verifying it, or null when the
         * layout is not a v2 packet. Only for cheaply dropping traffic that names a
         * different sender before spending a MAC on it; never trust it otherwise.
         */
        fun claimedSenderId(data: ByteArray, offset: Int, length: Int): Long? {
            if (offset < 0 || length < 0 || offset > data.size - length) return null
            if (length < MeshProtocol.HEADER_SIZE + MeshProtocol.AUTH_TRAILER_SIZE) return null
            val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            val bodySize = MeshProtocol.HEADER_SIZE + (buf.getShort(offset + 20).toInt() and 0xFFFF)
            if (length != bodySize + MeshProtocol.AUTH_TRAILER_SIZE) return null
            return buf.getLong(offset + bodySize)
        }
    }
}

/**
 * Replay filter keyed by the authenticated sender id (never by IP address).
 *
 * The counters a sender emits follow wall-clock microseconds, so consecutive packets
 * are usually thousands of units apart, and one sender's traffic arrives on two paths
 * that reorder freely: multicast (audio, beacons, stats, which Wi-Fi access points may
 * hold until the next DTIM beacon) and unicast (pings, clock sync, tuning). A classic
 * 64-counter bitmap would therefore drop almost every packet that arrives after a later
 * one. Instead a packet is accepted when it is
 *  - no more than [reorderWindowMicros] older than the highest counter accepted, and
 *  - not equal to any counter accepted before.
 * The last [historySize] accepted counters are kept exactly; when one is evicted the
 * floor rises to it, so a counter that was accepted and then forgotten is always at or
 * below the floor and can never be accepted twice.
 *
 * The first packet from a sender must carry a counter within [maxFirstContactSkewMicros]
 * of local wall-clock time. On a speaker that first packet is also required to answer a
 * live join challenge ([MasterJoinGate]); on the master this window alone bounds replay of
 * recorded announces to a master that has just started. Only packets that passed the MAC reach this class, so the sender table can
 * only hold real paired devices; [maxSenders] bounds it anyway.
 *
 * When [idleResetNanos] is positive, a sender with no accepted packet for that long
 * (monotonic time) is forgotten and its next packet is first contact again. Without
 * this, a sender whose counter went backwards across a restart (its wall clock was
 * stepped back) would be refused as REPLAY for as long as this receiver runs. The
 * master uses it; a speaker instead re-joins through [MasterJoinGate.reset].
 */
class ReplayGuard(
    private val maxSenders: Int = 32,
    private val maxFirstContactSkewMicros: Long = 10L * 60L * 1_000_000L,
    private val reorderWindowMicros: Long = 2_000_000L,
    private val historySize: Int = 512,
    private val clockMicros: () -> Long = { System.currentTimeMillis() * 1_000L },
    private val idleResetNanos: Long = 0L,
    private val monotonicNanos: () -> Long = System::nanoTime
) {
    init {
        require(maxSenders > 0 && historySize > 0 && reorderWindowMicros >= 0 && maxFirstContactSkewMicros >= 0)
        require(idleResetNanos >= 0)
    }

    private inner class Window(first: Long) {
        var highest = first
        var lastAcceptedNanos = monotonicNanos()
        /** Every counter at or below this is rejected. */
        var floor = first - reorderWindowMicros - 1
        val history = LongArray(historySize)
        var size = 0
        var next = 0

        fun seen(counter: Long): Boolean {
            for (i in 0 until size) if (history[i] == counter) return true
            return false
        }

        fun record(counter: Long) {
            if (size == historySize) {
                floor = maxOf(floor, history[next])
            } else {
                size++
            }
            history[next] = counter
            next = (next + 1) % historySize
            if (counter > highest) {
                highest = counter
                floor = maxOf(floor, highest - reorderWindowMicros - 1)
            }
        }
    }

    // Access-ordered so the least recently heard sender is evicted first.
    private val windows = LinkedHashMap<Long, Window>(16, 0.75f, true)

    /** Returns null when accepted (and records the counter), or the failure reason. */
    @Synchronized fun check(senderId: Long, authSeq: Long): AuthFailure? {
        val w = windows[senderId]?.takeUnless {
            idleResetNanos > 0 && monotonicNanos() - it.lastAcceptedNanos > idleResetNanos
        }
        if (w == null) {
            val now = clockMicros()
            if (authSeq < now - maxFirstContactSkewMicros || authSeq > now + maxFirstContactSkewMicros) {
                return AuthFailure.STALE
            }
            windows.remove(senderId)
            if (windows.size >= maxSenders) {
                val it = windows.entries.iterator()
                it.next()
                it.remove()
            }
            windows[senderId] = Window(authSeq).also { it.record(authSeq) }
            return null
        }
        if (authSeq <= w.floor || w.seen(authSeq)) return AuthFailure.REPLAY
        w.record(authSeq)
        w.lastAcceptedNanos = monotonicNanos()
        return null
    }

    @Synchronized fun clear() = windows.clear()
}

/**
 * Speaker-side admission of authenticated master packets: a live join challenge, then a
 * lock on the master's authenticated sender id, then the [ReplayGuard].
 *
 * Why a challenge: a speaker with no replay state (app just started, code just entered,
 * new pinned IP) cannot tell a recording from live traffic by counters alone, because
 * every counter inside the first-contact window looks fresh. A LAN device without the
 * code could otherwise replay up to 10 minutes of recorded master traffic (audio,
 * volume, play state, tuning) to it. So until it is locked, a speaker acts on nothing
 * except a TYPE_SYNC_PING whose payload echoes [challenge], a random value it sends in
 * its own sealed announces and replaces on every [reset]. Only a master that holds the
 * key and is running now can seal a ping carrying the current value; recordings carry an
 * older value or none. The replay window then starts at that ping's counter, so recorded
 * packets more than the reorder window (2 s) older are rejected as REPLAY.
 *
 * Ceiling: a counter can also be *above* the live one. A master restarted after its wall
 * clock was stepped back starts below the counters it used before, so after a re-join a
 * recording from before the restart would look newer than live traffic, be accepted and
 * push the window past the live master. So every packet that is not a live challenge
 * echo must also stay within [maxAheadMicros] of the newest live echo's counter, advanced
 * by local monotonic time since then. Live echoes (sealed, current challenge, not
 * replayed) are exempt and move the ceiling, so a forward clock step on the master costs
 * at most one ping period (1.5 s).
 *
 * Only call [admit] for packets that passed [MeshAuth.open] and are master-to-speaker
 * types, so unauthenticated traffic never reaches the lock or the replay state.
 */
class MasterJoinGate(
    private val replayGuard: ReplayGuard = ReplayGuard(),
    private val random: SecureRandom = SecureRandom(),
    private val maxAheadMicros: Long = 2_000_000L,
    private val monotonicMicros: () -> Long = { System.nanoTime() / 1_000L }
) {
    init {
        require(maxAheadMicros >= 0)
    }

    sealed class Admission {
        /** Act on the packet. [newlyLocked]: this packet made the speaker lock onto its sender. */
        data class Accepted(val newlyLocked: Boolean) : Admission()

        /** Drop it. [reason] is null for silent drops (no challenge echo yet, another sender). */
        data class Dropped(val reason: AuthFailure?) : Admission()
    }

    /** The authenticated sender id of the locked master, or null while joining. */
    @Volatile var lockedSenderId: Long? = null
        private set

    @Volatile private var challengeBytes: ByteArray = newChallenge()

    /** Largest (counter - local monotonic µs) of an accepted live challenge echo; null while joining. */
    private var liveOffsetMicros: Long? = null

    /** The value to put in announces: [MeshProtocol.JOIN_CHALLENGE_LENGTH] lower-case hex digits. */
    val challenge: String get() = String(challengeBytes, Charsets.US_ASCII)

    /** Forget the master and all replay state, and pick a new challenge. */
    @Synchronized fun reset() {
        lockedSenderId = null
        challengeBytes = newChallenge()
        liveOffsetMicros = null
        replayGuard.clear()
    }

    @Synchronized fun admit(
        type: Byte,
        senderId: Long,
        authSeq: Long,
        data: ByteArray,
        payloadOffset: Int,
        payloadLength: Int
    ): Admission {
        val locked = lockedSenderId
        val echo = type == MeshProtocol.TYPE_SYNC_PING && echoesChallenge(data, payloadOffset, payloadLength)
        if (locked == null) {
            if (!echo) return Admission.Dropped(null)
        } else if (senderId != locked) {
            return Admission.Dropped(null)
        } else if (!echo) {
            val offset = liveOffsetMicros
            // Newer than live traffic can be: a recording from before a clock step-back.
            if (offset != null && authSeq > offset + monotonicMicros() + maxAheadMicros) {
                return Admission.Dropped(AuthFailure.REPLAY)
            }
        }
        replayGuard.check(senderId, authSeq)?.let { return Admission.Dropped(it) }
        if (echo) {
            val offset = authSeq - monotonicMicros()
            liveOffsetMicros = liveOffsetMicros?.let { maxOf(it, offset) } ?: offset
        }
        if (locked != null) return Admission.Accepted(newlyLocked = false)
        lockedSenderId = senderId
        return Admission.Accepted(newlyLocked = true)
    }

    private fun echoesChallenge(data: ByteArray, offset: Int, length: Int): Boolean {
        val expected = challengeBytes
        if (length != expected.size || offset < 0 || offset > data.size - length) return false
        // Not secret (it travels in announces), so a plain comparison is fine.
        for (i in expected.indices) if (data[offset + i] != expected[i]) return false
        return true
    }

    private fun newChallenge(): ByteArray =
        java.lang.Long.toHexString(random.nextLong())
            .padStart(MeshProtocol.JOIN_CHALLENGE_LENGTH, '0')
            .toByteArray(Charsets.US_ASCII)
}
