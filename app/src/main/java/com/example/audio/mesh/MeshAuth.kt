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
 */
class MeshAuth(key: ByteArray, private val counter: AuthCounter = AuthCounter()) {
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
        ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).putLong(bodySize, counter.next())

        val m = mac.get()!!
        m.update(out, 0, bodySize + MeshProtocol.AUTH_SEQ_SIZE)
        m.doFinal(out, bodySize + MeshProtocol.AUTH_SEQ_SIZE)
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

        val macStart = offset + bodySize + MeshProtocol.AUTH_SEQ_SIZE
        val m = mac.get()!!
        m.update(data, offset, bodySize + MeshProtocol.AUTH_SEQ_SIZE)
        val expected = m.doFinal()
        if (!constantTimeEquals(expected, 0, data, macStart, MeshProtocol.MAC_SIZE)) {
            return OpenResult.Rejected(AuthFailure.BAD_MAC)
        }

        val header = MeshProtocol.Header(
            type = data[offset + 2],
            flags = flags,
            seq = buf.getLong(offset + 4),
            timestampNanos = buf.getLong(offset + 12),
            payloadLength = payloadLength
        )
        return OpenResult.Ok(header, offset + MeshProtocol.HEADER_SIZE, buf.getLong(offset + bodySize))
    }

    override fun toString(): String = "MeshAuth(key=<redacted>)"
}

/**
 * Sliding-window replay filter (64 counters per sender, as in IPsec/DTLS), keyed by
 * sender address. Out-of-order delivery inside the window is fine; duplicates and
 * anything older than the window are rejected. The first packet from a sender must
 * carry a counter within [maxFirstContactSkewMicros] of local wall-clock time, which
 * bounds replay of recordings to a receiver that has just started.
 */
class ReplayGuard(
    private val maxSenders: Int = 32,
    private val maxFirstContactSkewMicros: Long = 10L * 60L * 1_000_000L,
    private val clockMicros: () -> Long = { System.currentTimeMillis() * 1_000L }
) {
    private class Window(var highest: Long, var bitmap: Long)

    // Access-ordered so the least recently heard sender is evicted first.
    private val windows = LinkedHashMap<String, Window>(16, 0.75f, true)

    /** Returns null when accepted (and records the counter), or the failure reason. */
    @Synchronized fun check(sender: String, authSeq: Long): AuthFailure? {
        val w = windows[sender]
        if (w == null) {
            val now = clockMicros()
            if (authSeq < now - maxFirstContactSkewMicros || authSeq > now + maxFirstContactSkewMicros) {
                return AuthFailure.STALE
            }
            if (windows.size >= maxSenders) {
                val it = windows.entries.iterator()
                it.next()
                it.remove()
            }
            windows[sender] = Window(authSeq, 1L)
            return null
        }
        if (authSeq > w.highest) {
            val shift = authSeq - w.highest
            w.bitmap = if (shift >= WINDOW) 1L else (w.bitmap shl shift.toInt()) or 1L
            w.highest = authSeq
            return null
        }
        val behind = w.highest - authSeq
        if (behind >= WINDOW) return AuthFailure.REPLAY
        val bit = 1L shl behind.toInt()
        if (w.bitmap and bit != 0L) return AuthFailure.REPLAY
        w.bitmap = w.bitmap or bit
        return null
    }

    @Synchronized fun clear() = windows.clear()

    companion object {
        const val WINDOW = 64L
    }
}
