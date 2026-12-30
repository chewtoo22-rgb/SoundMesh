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
    private val senderA = 0x1111_2222_3333_4444L
    private fun auth(k: ByteArray = key, start: Long = now, sender: Long = senderA) =
        MeshAuth(k, sender, AuthCounter { start })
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
        assertEquals(senderA, opened.senderId)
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
        val a = MeshAuth(key, senderA, AuthCounter { clock })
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

    private val m = 7L

    @Test fun replayedPacketIsRejected() {
        val g = guard()
        val sealed = auth().seal(MeshProtocol.createConfigPacket("BALANCED", "ALL_STEREO"))
        val opened = ok(auth().open(sealed))
        assertNull(g.check(opened.senderId, opened.authSeq))
        assertEquals(AuthFailure.REPLAY, g.check(opened.senderId, opened.authSeq))
    }

    @Test fun reorderingAcrossMillisecondsIsAcceptedButNotDuplicates() {
        // Real counters are wall-clock microseconds, so packets sealed a few ms apart differ
        // by thousands. Unicast control overtaking multicast audio must not drop the audio.
        val g = guard()
        assertNull(g.check(m, now + 250_000)) // a ping sealed 250 ms later arrives first
        assertNull(g.check(m, now + 11_000)) // audio sealed earlier, held for DTIM
        assertNull(g.check(m, now + 22_000))
        assertEquals(AuthFailure.REPLAY, g.check(m, now + 11_000))
        assertEquals(AuthFailure.REPLAY, g.check(m, now + 250_000))
        assertNull(g.check(m, now + 250_001))
    }

    @Test fun packetsOlderThanTheReorderWindowAreRejected() {
        val g = ReplayGuard(reorderWindowMicros = 2_000_000L, clockMicros = { now })
        assertNull(g.check(m, now))
        assertNull(g.check(m, now + 3_000_000)) // jump ahead 3 s
        assertEquals(AuthFailure.REPLAY, g.check(m, now + 1_000_000 - 1)) // 2 s + 1 us behind
        assertNull(g.check(m, now + 1_000_000)) // exactly 2 s behind
        assertEquals(AuthFailure.REPLAY, g.check(m, now)) // first counter, now outside
    }

    @Test fun evictedHistoryRaisesTheFloorSoNothingIsAcceptedTwice() {
        val g = ReplayGuard(historySize = 4, clockMicros = { now })
        val accepted = listOf(now + 50, now + 10, now + 40, now + 20, now + 30, now + 60)
        accepted.forEach { assertNull(g.check(m, it)) }
        // History holds only the last 4; the evicted 50 and 10 are at or below the floor.
        accepted.forEach { assertEquals("counter $it", AuthFailure.REPLAY, g.check(m, it)) }
        // The floor is now 50: a never-seen counter below it is refused, one above it is fine.
        assertEquals(AuthFailure.REPLAY, g.check(m, now + 45))
        assertNull(g.check(m, now + 55))
    }

    @Test fun sendersHaveIndependentWindows() {
        val g = guard()
        assertNull(g.check(1L, now))
        assertNull(g.check(2L, now))
        assertEquals(AuthFailure.REPLAY, g.check(1L, now))
    }

    @Test fun staleFirstContactIsRejected() {
        val g = guard()
        val tenMinutes = 10L * 60 * 1_000_000
        assertEquals(AuthFailure.STALE, g.check(m, now - tenMinutes - 1))
        assertEquals(AuthFailure.STALE, g.check(m, now + tenMinutes + 1))
        assertEquals(AuthFailure.STALE, g.check(m, 0L))
        assertEquals(AuthFailure.STALE, g.check(m, Long.MIN_VALUE))
        assertEquals(AuthFailure.STALE, g.check(m, Long.MAX_VALUE))
        assertNull(g.check(m, now - tenMinutes))
        // Once a window exists, freshness is enforced by the window, not the wall clock.
        assertNull(g.check(m, now - tenMinutes + 1))
        assertEquals(AuthFailure.REPLAY, g.check(m, Long.MIN_VALUE))
    }

    @Test fun idleSenderIsForgottenSoACounterThatWentBackwardsCanRejoin() {
        // A sender restarted after its wall clock was stepped back: its new counters sit
        // below the floor. With idle reset (master side) it gets back in once it has had
        // no accepted packet for the idle period; until then it is still refused.
        var mono = 0L
        val g = ReplayGuard(clockMicros = { now }, idleResetNanos = 30_000_000_000L, monotonicNanos = { mono })
        assertNull(g.check(m, now))
        assertNull(g.check(m, now + 5_000_000))
        mono = 20_000_000_000L
        assertEquals(AuthFailure.REPLAY, g.check(m, now - 3_000_000)) // regressed, not idle yet
        mono = 30_000_000_000L // exactly 30 s after the last *accepted* packet: not yet
        assertEquals(AuthFailure.REPLAY, g.check(m, now - 3_000_000)) // REPLAYs don't refresh it
        mono = 30_000_000_001L
        assertEquals(AuthFailure.STALE, g.check(m, now - 11L * 60 * 1_000_000)) // still needs freshness
        assertNull(g.check(m, now - 3_000_000))
        assertEquals(AuthFailure.REPLAY, g.check(m, now - 3_000_000))
        assertNull(g.check(m, now - 2_999_000))
    }

    @Test fun idleResetIsOffByDefault() {
        var mono = 0L
        val g = ReplayGuard(clockMicros = { now }, monotonicNanos = { mono })
        assertNull(g.check(m, now))
        mono = Long.MAX_VALUE / 2
        assertEquals(AuthFailure.REPLAY, g.check(m, now))
    }

    @Test fun senderTableIsBoundedAndEvictsLeastRecent() {
        val g = ReplayGuard(maxSenders = 2, clockMicros = { now })
        assertNull(g.check(1L, now))
        assertNull(g.check(2L, now))
        assertNull(g.check(1L, now + 1)) // 1 is now most recent
        assertNull(g.check(3L, now)) // evicts 2
        assertEquals(AuthFailure.REPLAY, g.check(1L, now + 1))
        assertNull(g.check(2L, now)) // 2's history was evicted; first contact again
    }

    @Test fun endToEndReplayOfCapturedTrafficIsDropped() {
        val sender = auth()
        val receiverAuth = auth()
        val g = guard()
        val captured = (1..5).map { sender.seal(MeshProtocol.createAudioPacket(it.toLong(), 0L, ByteArray(16), 0, 16)) }
        captured.forEach { p -> ok(receiverAuth.open(p)).let { assertNull(g.check(it.senderId, it.authSeq)) } }
        captured.forEach { p ->
            ok(receiverAuth.open(p)).let { assertEquals(AuthFailure.REPLAY, g.check(it.senderId, it.authSeq)) }
        }
    }

    @Test fun senderIdIsAuthenticatedSoAReplayCannotPoseAsANewSender() {
        // An unpaired device that re-sends a captured packet from its own IP used to get
        // a fresh replay window (keyed by IP). The sender id is under the MAC, so changing
        // it to dodge the replay window breaks the MAC instead.
        val sealed = auth().seal(MeshProtocol.createIdentifyChirpPacket())
        val idOffset = sealed.size - MeshProtocol.AUTH_TRAILER_SIZE
        val forged = sealed.copyOf().also { ByteBuffer.wrap(it).putLong(idOffset, 0x5555L) }
        assertEquals(AuthFailure.BAD_MAC, reason(auth().open(forged)))
        assertEquals(senderA, MeshAuth.claimedSenderId(sealed, 0, sealed.size))
        assertEquals(0x5555L, MeshAuth.claimedSenderId(forged, 0, forged.size))
        assertNull(MeshAuth.claimedSenderId(sealed, 0, sealed.size - 1))
        assertNull(MeshAuth.claimedSenderId(sealed, 4, sealed.size))
        assertNull(MeshAuth.claimedSenderId(MeshProtocol.createIdentifyChirpPacket(), 0, 22))
    }

    @Test fun sharedCounterNeverRepeatsAcrossInstances() {
        val counter = AuthCounter { now }
        val a = MeshAuth(key, senderA, counter)
        val b = MeshAuth(PairingCode.deriveKey("ZZZZZZZZZZZZ"), senderA, counter)
        val p = MeshProtocol.createIdentifyChirpPacket()
        val seqs = listOf(ok(a.open(a.seal(p))).authSeq, ok(b.open(b.seal(p))).authSeq, ok(a.open(a.seal(p))).authSeq)
        assertEquals(seqs.size, seqs.toSet().size)
    }

    @Test fun distinctKeysProduceDistinctMacs() {
        val p = MeshProtocol.createIdentifyChirpPacket()
        val a = auth().seal(p)
        val b = auth(PairingCode.deriveKey("ZZZZZZZZZZZZ")).seal(p)
        assertNotEquals(a.toList().takeLast(32), b.toList().takeLast(32))
    }

    // --- Join challenge (speaker side) --------------------------------------------

    private fun admit(gate: MasterJoinGate, receiver: MeshAuth, sealed: ByteArray): MasterJoinGate.Admission {
        val o = ok(receiver.open(sealed))
        return gate.admit(o.header.type, o.senderId, o.authSeq, sealed, o.payloadOffset, o.header.payloadLength)
    }

    private val silentDrop = MasterJoinGate.Admission.Dropped(null)

    @Test fun challengeIsSixteenLowerCaseHexDigitsAndRidesInAnnounces() {
        val gate = MasterJoinGate(ReplayGuard(clockMicros = { now }))
        assertTrue(MeshProtocol.isJoinChallenge(gate.challenge))
        assertTrue(MeshProtocol.isJoinChallenge("0123456789abcdef"))
        assertFalse(MeshProtocol.isJoinChallenge("0123456789ABCDEF"))
        assertFalse(MeshProtocol.isJoinChallenge("0123456789abcdeg"))
        assertFalse(MeshProtocol.isJoinChallenge(gate.challenge.drop(1)))
        assertFalse(MeshProtocol.isJoinChallenge(""))
        val announce = MeshProtocol.createAnnouncePacket("abcd1234", "Odd|Name", 80, joinChallenge = gate.challenge)
        val fields = String(announce, MeshProtocol.HEADER_SIZE, announce.size - MeshProtocol.HEADER_SIZE, Charsets.UTF_8).split("|")
        assertEquals(gate.challenge, fields.last())
    }

    @Test fun freshSpeakerIgnoresRecordedMasterTrafficWithoutALiveChallengeEcho() {
        // Tester finding: a speaker with empty replay state accepted 10 minutes of recorded
        // master packets. Now nothing is acted on before a ping that echoes its challenge.
        var clock = now - 5 * 60 * 1_000_000L // recorded 5 minutes ago
        val master = MeshAuth(key, senderA, AuthCounter { clock })
        val recorded = listOf(
            MeshProtocol.createAudioPacket(1L, 0L, ByteArray(16), 0, 16),
            MeshProtocol.createConfigPacket("BALANCED", "ALL_STEREO"),
            MeshProtocol.createBeaconPacket("Master", "10.0.0.2", true),
            MeshProtocol.createSyncPingPacket(1L, ""),
            MeshProtocol.createSyncPingPacket(2L, "0123456789abcdef") // an older speaker run's challenge
        ).map { master.seal(it) }
        val gate = MasterJoinGate(ReplayGuard(clockMicros = { now }))
        val speaker = auth()
        recorded.forEach { assertEquals(silentDrop, admit(gate, speaker, it)) }
        assertNull(gate.lockedSenderId)

        // The live master echoes the current challenge: lock, and the window starts here.
        clock = now
        val livePing = master.seal(MeshProtocol.createSyncPingPacket(3L, gate.challenge))
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = true), admit(gate, speaker, livePing))
        assertEquals(senderA, gate.lockedSenderId)
        assertEquals(MasterJoinGate.Admission.Dropped(AuthFailure.REPLAY), admit(gate, speaker, livePing))
        // Every recording is now far below the window.
        recorded.forEach { assertEquals(MasterJoinGate.Admission.Dropped(AuthFailure.REPLAY), admit(gate, speaker, it)) }
        clock = now + 5_000
        val live = master.seal(MeshProtocol.createAudioPacket(2L, 0L, ByteArray(16), 0, 16))
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = false), admit(gate, speaker, live))
    }

    @Test fun lockedSpeakerDropsOtherPairedSendersAndResetNeedsANewEcho() {
        val gate = MasterJoinGate(ReplayGuard(clockMicros = { now }))
        val master = auth()
        val other = auth(sender = 0x7777L, start = now + 10)
        val firstChallenge = gate.challenge
        val ping = master.seal(MeshProtocol.createSyncPingPacket(1L, firstChallenge))
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = true), admit(gate, auth(), ping))
        // Another device holding the key cannot take over a locked speaker.
        val otherPing = other.seal(MeshProtocol.createSyncPingPacket(1L, firstChallenge))
        assertEquals(silentDrop, admit(gate, auth(), otherPing))
        assertEquals(senderA, gate.lockedSenderId)

        gate.reset() // code changed or a new master IP pinned
        assertNull(gate.lockedSenderId)
        assertNotEquals(firstChallenge, gate.challenge)
        // A ping answering the old challenge (e.g. replayed) no longer gets in.
        val lateOldEcho = auth(start = now + 20).seal(MeshProtocol.createSyncPingPacket(2L, firstChallenge))
        assertEquals(silentDrop, admit(gate, auth(), lateOldEcho))
        val newEcho = other.seal(MeshProtocol.createSyncPingPacket(3L, gate.challenge))
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = true), admit(gate, auth(), newEcho))
        assertEquals(0x7777L, gate.lockedSenderId)
    }

    @Test fun challengeEchoMustMatchExactly() {
        val gate = MasterJoinGate(ReplayGuard(clockMicros = { now }))
        val master = auth()
        listOf(gate.challenge.uppercase(), gate.challenge + "0", gate.challenge.drop(1), " " + gate.challenge.drop(1))
            .filter { it != gate.challenge }
            .forEach { assertEquals(it, silentDrop, admit(gate, auth(), master.seal(MeshProtocol.createSyncPingPacket(1L, it)))) }
        // Right value in a non-ping type does not count either.
        val chirpLike = master.seal(MeshProtocol.packetWithUtf8Payload(MeshProtocol.TYPE_IDENTIFY_CHIRP, gate.challenge))
        assertEquals(silentDrop, admit(gate, auth(), chirpLike))
        assertNull(gate.lockedSenderId)
    }

    @Test fun staleChallengeEchoIsReportedForClockSkew() {
        // A live master whose wall clock is 11 minutes off still fails with STALE (UI hint).
        val gate = MasterJoinGate(ReplayGuard(clockMicros = { now }))
        val skewed = auth(start = now + 11 * 60 * 1_000_000L)
        val ping = skewed.seal(MeshProtocol.createSyncPingPacket(1L, gate.challenge))
        assertEquals(MasterJoinGate.Admission.Dropped(AuthFailure.STALE), admit(gate, auth(), ping))
        assertNull(gate.lockedSenderId)
    }

    @Test fun recordingFromBeforeAClockStepBackIsRefusedAfterReJoin() {
        // The master restarts with its wall clock 60 s behind and the speaker re-joins after
        // its 8 s timeout. Recordings of the old run carry counters above the live master's.
        var mono = 0L
        val gate = MasterJoinGate(ReplayGuard(clockMicros = { now }), monotonicMicros = { mono })
        var clock = now
        val oldRun = MeshAuth(key, senderA, AuthCounter { clock })
        val speaker = auth()
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = true),
            admit(gate, speaker, oldRun.seal(MeshProtocol.createSyncPingPacket(1L, gate.challenge))))
        val recorded = (1..30).map { i ->
            clock = now + i * 1_000_000L
            mono = i * 1_000_000L
            oldRun.seal(MeshProtocol.createConfigPacket("BASS_BOOST", "ALL_STEREO"))
        }
        recorded.forEach { assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = false), admit(gate, speaker, it)) }

        mono += 40_000_000L
        gate.reset() // 8 s master timeout
        var liveClock = now - 20_000_000L // restarted 40 s later, clock 60 s behind
        val newRun = MeshAuth(key, senderA, AuthCounter { liveClock })
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = true),
            admit(gate, speaker, newRun.seal(MeshProtocol.createSyncPingPacket(1L, gate.challenge))))
        recorded.forEach { assertEquals(MasterJoinGate.Admission.Dropped(AuthFailure.REPLAY), admit(gate, speaker, it)) }
        liveClock += 10_000
        mono += 10_000
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = false),
            admit(gate, speaker, newRun.seal(MeshProtocol.createAudioPacket(2L, 0L, ByteArray(16), 0, 16))))
    }

    @Test fun ceilingFollowsMonotonicTimeAndLiveEchoes() {
        var mono = 0L
        val gate = MasterJoinGate(ReplayGuard(clockMicros = { now }), monotonicMicros = { mono })
        var clock = now
        val master = MeshAuth(key, senderA, AuthCounter { clock })
        val speaker = auth()
        fun audio() = admit(gate, speaker, master.seal(MeshProtocol.createAudioPacket(1L, 0L, ByteArray(16), 0, 16)))
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = true),
            admit(gate, speaker, master.seal(MeshProtocol.createSyncPingPacket(1L, gate.challenge))))
        clock = now + 1_900_000 // up to 2 s ahead is fine (delivery jitter)
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = false), audio())
        clock = now + 2_500_000
        assertEquals(MasterJoinGate.Admission.Dropped(AuthFailure.REPLAY), audio())
        mono = 1_000_000 // a second later locally, that counter is plausible
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = false), audio())
        // The master's clock steps forward 60 s: other packets wait for the next live echo.
        clock = now + 61_000_000
        assertEquals(MasterJoinGate.Admission.Dropped(AuthFailure.REPLAY), audio())
        // A ping that does not echo the current challenge does not move the ceiling.
        assertEquals(MasterJoinGate.Admission.Dropped(AuthFailure.REPLAY),
            admit(gate, speaker, master.seal(MeshProtocol.createSyncPingPacket(2L, "0123456789abcdef"))))
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = false),
            admit(gate, speaker, master.seal(MeshProtocol.createSyncPingPacket(3L, gate.challenge))))
        assertEquals(MasterJoinGate.Admission.Accepted(newlyLocked = false), audio())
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
