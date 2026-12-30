package com.example.audio.mesh

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MeshAuthTest {
    private val now = 1_767_000_000_000_000L // fixed wall clock, microseconds
    private val key = PairingCode.deriveKey("K7QF2MXD9RTA")
    private fun auth(k: ByteArray = key, start: Long = now) = MeshAuth(k, AuthCounter { start })
    private fun guard() = ReplayGuard(clockMicros = { now })

    private fun ok(result: OpenResult): OpenResult.Ok {
        if (result !is OpenResult.Ok) fail("expected Ok, got $result")
        return result as OpenResult.Ok
    }

    private fun reason(result: OpenResult) = (result as OpenResult.Rejected).reason

    // --- Pairing code -------------------------------------------------------------

    @Test fun generatedCodesAreCanonicalAndDistinct() {
        val random = SecureRandom()
        val codes = (1..200).map { PairingCode.generate(random) }
        codes.forEach {
            assertEquals(PairingCode.LENGTH, it.length)
            assertEquals(it, PairingCode.normalize(it))
        }
        assertEquals(codes.size, codes.toSet().size)
    }

    @Test fun normalizeAcceptsTypingVariantsAndRejectsJunk() {
        assertEquals("K7QF2MXD9RT0", PairingCode.normalize("k7qf-2mxd-9rto"))
        assertEquals("K7QF2MXD9R11", PairingCode.normalize(" K7QF 2MXD 9RlI "))
        assertEquals("K7QF-2MXD-9RTA", PairingCode.format("K7QF2MXD9RTA"))
        assertNull(PairingCode.normalize("K7QF2MXD9RT")) // too short
        assertNull(PairingCode.normalize("K7QF2MXD9RTAA")) // too long
        assertNull(PairingCode.normalize("K7QF2MXD9RTU")) // U is not in the alphabet
        assertNull(PairingCode.normalize("K7QF2MXD9RT!"))
    }

    @Test fun keyDerivationIsDeterministicAndCaseInsensitive() {
        assertArrayEquals(key, PairingCode.deriveKey("k7qf-2mxd-9rta"))
        assertFalse(key.contentEquals(PairingCode.deriveKey("K7QF2MXD9RTB")))
        assertEquals(32, key.size)
    }

    @Test fun pbkdf2MatchesRfc7914Vector() {
        // RFC 7914 section 11: PBKDF2-HMAC-SHA256, P="passwd", S="salt", c=1, dkLen=64.
        val expected = (
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc" +
                "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783"
            ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected, pbkdf2HmacSha256("passwd".toByteArray(), "salt".toByteArray(), 1, 64))
    }

    @Test fun pbkdf2MatchesJdkImplementation() {
        val jdk = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec("K7QF2MXD9RTA".toCharArray(), "SoundMesh/pairing/v2".toByteArray(), 10_000, 256))
            .encoded
        assertArrayEquals(jdk, key)
    }

    // --- Seal / open ----------------------------------------------------------------

    @Test fun sealedControlPacketVerifiesAndKeepsHeaderAndPayload() {
        val plain = MeshProtocol.createConfigPacket("BALANCED", "SURROUND_5_1")
        val sealed = auth().seal(plain)

        assertEquals(plain.size + MeshProtocol.AUTH_TRAILER_SIZE, sealed.size)
        assertEquals(2, MeshProtocol.protocolVersion(sealed[MeshProtocol.FLAGS_OFFSET]))
        assertEquals(0x21, sealed[MeshProtocol.FLAGS_OFFSET].toInt())

        val opened = ok(auth().open(sealed))
        assertEquals(MeshProtocol.TYPE_CONFIG_UPDATE, opened.header.type)
        assertEquals(now, opened.authSeq)
        val payload = String(sealed, opened.payloadOffset, opened.header.payloadLength, Charsets.UTF_8)
        assertEquals("BALANCED|SURROUND_5_1", payload)
    }

    @Test fun sealedAudioPacketVerifiesAtNonZeroOffset() {
        val pcm = ByteArray(MeshProtocol.AUDIO_PAYLOAD_SIZE) { (it * 7).toByte() }
        val sealed = auth().seal(MeshProtocol.createAudioPacket(9L, 123_456L, pcm, 0, pcm.size))
        assertTrue(sealed.size <= MeshProtocol.MAX_PACKET_SIZE)

        // Simulate a DatagramPacket whose data starts inside a larger receive buffer.
        val buffer = ByteArray(5 + sealed.size + 50)
        sealed.copyInto(buffer, 5)
        val opened = ok(auth().open(buffer, 5, sealed.size))
        assertEquals(9L, opened.header.seq)
        assertEquals(123_456L, opened.header.timestampNanos)
        assertEquals(5 + MeshProtocol.HEADER_SIZE, opened.payloadOffset)
        assertArrayEquals(pcm, buffer.copyOfRange(opened.payloadOffset, opened.payloadOffset + pcm.size))
    }

    @Test fun everyBuilderCanBeSealed() {
        val a = auth()
        listOf(
            MeshProtocol.createBeaconPacket("M", "10.0.0.2", true),
            MeshProtocol.createAutoSyncPacket(1L, 40),
            MeshProtocol.createAnnouncePacket("abcd1234", "Pixel", 80),
            MeshProtocol.createSyncPongPacket("abcd1234", 1L, 2L, 3L, 4L),
            MeshProtocol.createIdentifyChirpPacket(),
            MeshProtocol.packetWithUtf8Payload(MeshProtocol.TYPE_SYNC_PING, "", seq = 1L),
            MeshProtocol.packetWithUtf8Payload(MeshProtocol.TYPE_STREAM_SESSION, "session-uuid"),
        ).forEach { ok(a.open(a.seal(it))) }
    }

    @Test fun counterIncreasesPerPacketAndFollowsWallClock() {
        var clock = now
        val a = MeshAuth(key, AuthCounter { clock })
        val p = MeshProtocol.createIdentifyChirpPacket()
        val s1 = ok(a.open(a.seal(p))).authSeq
        val s2 = ok(a.open(a.seal(p))).authSeq
        assertEquals(s1 + 1, s2)
        clock = now + 5_000_000
        assertEquals(now + 5_000_000, ok(a.open(a.seal(p))).authSeq)
        clock = now - 60_000_000 // wall clock moved back: counter must not
        assertEquals(now + 5_000_001, ok(a.open(a.seal(p))).authSeq)
    }

    @Test fun sealRejectsAlreadySealedOrNonSoundMeshInput() {
        val sealed = auth().seal(MeshProtocol.createIdentifyChirpPacket())
        assertThrows { auth().seal(sealed) }
        assertThrows { auth().seal(byteArrayOf(1, 2, 3)) }
        assertThrows { MeshAuth(ByteArray(16)) }
    }

    // --- Rejections ---------------------------------------------------------------

    @Test fun wrongKeyIsRejected() {
        val sealed = auth().seal(MeshProtocol.createConfigPacket("ULTRA_LOW", "ALL_STEREO"))
        val other = auth(PairingCode.deriveKey("ZZZZZZZZZZZZ"))
        assertEquals(AuthFailure.BAD_MAC, reason(other.open(sealed)))
    }

    @Test fun anyModifiedByteIsRejected() {
        val sealed = auth().seal(MeshProtocol.createSpeakerTuningPacket(
            "abcd1234", "LEFT_ONLY", "ALL_PARTY", "ALL_STEREO", true, "FLAT",
            0f, 0f, 0f, 0f, 0f, 0, 0.9f, false
        ))
        for (i in sealed.indices) {
            val tampered = sealed.copyOf()
            tampered[i] = (tampered[i].toInt() xor 0x01).toByte()
            val result = auth().open(tampered)
            assertTrue("byte $i accepted after tampering", result is OpenResult.Rejected)
        }
    }

    @Test fun truncatedAndPaddedPacketsAreRejected() {
        val sealed = auth().seal(MeshProtocol.createConfigPacket("BALANCED", "ALL_STEREO"))
        for (len in 0 until sealed.size) {
            val result = auth().open(sealed, 0, len)
            assertTrue("length $len accepted", result is OpenResult.Rejected)
        }
        val padded = sealed.copyOf(sealed.size + 1)
        assertEquals(AuthFailure.MALFORMED, reason(auth().open(padded)))
        // Out-of-range slice arguments never throw.
        assertEquals(AuthFailure.MALFORMED, reason(auth().open(sealed, -1, 10)))
        assertEquals(AuthFailure.MALFORMED, reason(auth().open(sealed, 4, sealed.size)))
    }

    @Test fun oversizedOrNegativeLookingPayloadLengthIsRejected() {
        val sealed = auth().seal(MeshProtocol.createConfigPacket("BALANCED", "ALL_STEREO"))
        val forged = sealed.copyOf()
        ByteBuffer.wrap(forged).putShort(20, 0xFFFF.toShort()) // 65535, or -1 as a signed short
        assertEquals(AuthFailure.MALFORMED, reason(auth().open(forged)))
    }

    @Test fun legacyAndUnsignedPacketsAreRejectedAsUnauthenticated() {
        // Exactly what SoundMesh 1.1 puts on the wire.
        val legacyAudio = MeshProtocol.createAudioPacket(1L, 2L, ByteArray(2048), 0, 2048)
        assertEquals(AuthFailure.UNAUTHENTICATED, reason(auth().open(legacyAudio)))
        assertEquals(AuthFailure.UNAUTHENTICATED, reason(auth().open(MeshProtocol.createIdentifyChirpPacket())))

        // v2 version nibble without the authenticated bit.
        val sealed = auth().seal(MeshProtocol.createConfigPacket("BALANCED", "ALL_STEREO"))
        val noAuthBit = sealed.copyOf().also { it[MeshProtocol.FLAGS_OFFSET] = 0x20 }
        assertEquals(AuthFailure.UNAUTHENTICATED, reason(auth().open(noAuthBit)))

        val future = sealed.copyOf().also { it[MeshProtocol.FLAGS_OFFSET] = 0x31 }
        assertEquals(AuthFailure.UNSUPPORTED_VERSION, reason(auth().open(future)))
    }

    @Test fun keyIsNeverPrinted() {
        val text = auth().toString()
        assertFalse(text.contains(key.joinToString("") { "%02x".format(it) }))
        assertTrue(text.contains("redacted"))
    }

    @Test fun constantTimeEqualsComparesWholeRange() {
        val a = byteArrayOf(1, 2, 3, 4)
        assertTrue(constantTimeEquals(a, 0, byteArrayOf(9, 1, 2, 3, 4), 1, 4))
        assertFalse(constantTimeEquals(a, 0, byteArrayOf(1, 2, 3, 5), 0, 4))
        assertFalse(constantTimeEquals(a, 0, byteArrayOf(0, 2, 3, 4), 0, 4))
    }

    // --- Replay -------------------------------------------------------------------

    @Test fun replayedPacketIsRejected() {
        val g = guard()
        val sealed = auth().seal(MeshProtocol.createConfigPacket("BALANCED", "ALL_STEREO"))
        val seq = ok(auth().open(sealed)).authSeq
        assertNull(g.check("10.0.0.2", seq))
        assertEquals(AuthFailure.REPLAY, g.check("10.0.0.2", seq))
    }

    @Test fun windowAllowsReorderingButNotDuplicatesOrOldCounters() {
        val g = guard()
        assertNull(g.check("m", now + 100))
        assertNull(g.check("m", now + 98)) // late but inside the window
        assertNull(g.check("m", now + 99))
        assertEquals(AuthFailure.REPLAY, g.check("m", now + 98))
        assertNull(g.check("m", now + 101))
        assertNull(g.check("m", now + 101 - 63)) // oldest slot still in the window
        assertEquals(AuthFailure.REPLAY, g.check("m", now + 101 - 64)) // just outside
        assertNull(g.check("m", now + 1_000)) // big jump clears the bitmap
        assertEquals(AuthFailure.REPLAY, g.check("m", now + 101))
        assertEquals(AuthFailure.REPLAY, g.check("m", now + 1_000))
    }

    @Test fun sendersHaveIndependentWindows() {
        val g = guard()
        assertNull(g.check("10.0.0.2", now))
        assertNull(g.check("10.0.0.3", now))
        assertEquals(AuthFailure.REPLAY, g.check("10.0.0.2", now))
    }

    @Test fun staleFirstContactIsRejected() {
        val g = guard()
        val tenMinutes = 10L * 60 * 1_000_000
        assertEquals(AuthFailure.STALE, g.check("a", now - tenMinutes - 1))
        assertEquals(AuthFailure.STALE, g.check("a", now + tenMinutes + 1))
        assertEquals(AuthFailure.STALE, g.check("a", 0L))
        assertNull(g.check("a", now - tenMinutes))
        // Once a window exists, freshness is enforced by the window, not the wall clock.
        assertNull(g.check("a", now - tenMinutes + 1))
    }

    @Test fun senderTableIsBoundedAndEvictsLeastRecent() {
        val g = ReplayGuard(maxSenders = 2, clockMicros = { now })
        assertNull(g.check("a", now))
        assertNull(g.check("b", now))
        assertNull(g.check("a", now + 1)) // a is now most recent
        assertNull(g.check("c", now)) // evicts b
        assertEquals(AuthFailure.REPLAY, g.check("a", now + 1))
        assertNull(g.check("b", now)) // b's history was evicted; first contact again
    }

    @Test fun endToEndReplayOfCapturedTrafficIsDropped() {
        val sender = auth()
        val receiverAuth = auth()
        val g = guard()
        val captured = (1..5).map { sender.seal(MeshProtocol.createAudioPacket(it.toLong(), 0L, ByteArray(16), 0, 16)) }
        captured.forEach { p -> assertNull(g.check("m", ok(receiverAuth.open(p)).authSeq)) }
        captured.forEach { p -> assertEquals(AuthFailure.REPLAY, g.check("m", ok(receiverAuth.open(p)).authSeq)) }
    }

    @Test fun distinctKeysProduceDistinctMacs() {
        val p = MeshProtocol.createIdentifyChirpPacket()
        val a = auth().seal(p)
        val b = auth(PairingCode.deriveKey("ZZZZZZZZZZZZ")).seal(p)
        assertNotEquals(a.toList().takeLast(32), b.toList().takeLast(32))
    }

    private fun assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("expected IllegalArgumentException")
    }
}
