package monero.pq

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.security.GeneralSecurityException
import org.junit.jupiter.api.Tag

/**
 * The lws channel's own tests: the flag's refusal, the handshake's derivation agreeing on
 * both sides, the confirm label, the replay window's three answers, the rekey cadence's
 * counter and its refusal, the sequence binding, the injection that cannot advance the
 * floor, the concurrent seals that take unique sequences, the registry's order of the poured
 * secrets, the epoch that separates the sessions, and the rekey that restarts the sequence. The channel is behind its flag; the tests raise it,
 * run, and lower it again -- the honest way to test a feature that ships dark.
 */
@Tag("unit")
class MoneroPqLwsChannelTest {

    private val payload = "the request the channel carries".toByteArray()
    private val binding = MoneroPqLwsChannel.channelBinding(
        ByteArray(32) { it.toByte() }, "the-lws-server".toByteArray())

    @Test
    fun theFlagGovernsEveryEntry() {
        val wasEnabled = MoneroPqLwsChannel.enabled
        MoneroPqLwsChannel.enabled = false
        try {
            // the family's uniform failure class: the flag's refusal matches every
            // other entry point's
            assertFailsWith<GeneralSecurityException> {
                MoneroPqLwsChannel.deriveChannelSessionKey(ByteArray(32), ByteArray(32), binding)
            }
        } finally {
            MoneroPqLwsChannel.enabled = wasEnabled
        }
    }

    @Test
    fun theHandshakeDerivationAgreesOnBothSides() {
        MoneroPqLwsChannel.enabled = true
        try {
            // the two secrets both sides hold after the exchange: the same bytes, the same key
            val classical = ByteArray(32) { (it * 7).toByte() }
            val pq = ByteArray(32) { (it * 11).toByte() }
            val clientKey = MoneroPqLwsChannel.deriveChannelSessionKey(classical, pq, binding)
            val serverKey = MoneroPqLwsChannel.deriveChannelSessionKey(classical, pq, binding)
            assertContentEquals(clientKey, serverKey)

            // the confirm label: both sides derive the same proof from the same key
            assertContentEquals(
                MoneroPqLwsChannel.confirmMessage(clientKey),
                MoneroPqLwsChannel.confirmMessage(serverKey))

            // a different binding derives a different key: the channel's salt holds
            val otherBinding = MoneroPqLwsChannel.channelBinding(
                ByteArray(32) { (it + 1).toByte() }, "the-lws-server".toByteArray())
            val otherKey = MoneroPqLwsChannel.deriveChannelSessionKey(classical, pq, otherBinding)
            assertFalse(clientKey.contentEquals(otherKey))
        } finally {
            MoneroPqLwsChannel.enabled = false
        }
    }

    @Test
    fun theReplayWindowAnswersThreeWays() {
        val window = MoneroPqLwsChannel.ReplayWindow()
        assertTrue(window.accept(100), "the first sequence establishes the floor")
        assertTrue(window.accept(101), "a sequence above advances the floor")
        assertFalse(window.accept(100), "the accepted floor's replay is the replay")
        assertTrue(window.accept(99), "an unseen reorder inside the window is accepted")
        assertFalse(window.accept(99), "and its repeat is the replay too")
        assertFalse(window.accept(20), "a sequence below the window is the recorded session's replay")
        assertTrue(window.accept(500), "a jump far above advances past everything")
        assertFalse(window.accept(101), "the old window is gone: the floor never slides back")
    }

    @Test
    fun theSessionBindsTheSequenceIntoTheTag() {
        MoneroPqLwsChannel.enabled = true
        try {
            val key = MoneroPqLwsChannel.deriveChannelSessionKey(ByteArray(32), ByteArray(32), binding)
            val client = MoneroPqLwsChannel.Session(key)
            val server = MoneroPqLwsChannel.Session(key)
            val window = MoneroPqLwsChannel.ReplayWindow()

            val first = client.seal(payload, binding)
            val opened = server.open(first, binding, window)
            assertContentEquals(payload, opened)

            // the replay: the same bytes again carry the same sequence, the window refuses
            assertFailsWith<GeneralSecurityException> {
                server.open(first, binding, window)
            }

            // the next message carries the next sequence and opens
            val second = client.seal("the second request".toByteArray(), binding)
            assertContentEquals("the second request".toByteArray(), server.open(second, binding, window))

            // a tampered sequence field fails the tag, not just the window
            val tampered = first.copyOf()
            tampered[0] = (tampered[0].toInt() xor 0x01).toByte()
            assertFailsWith<GeneralSecurityException> {
                server.open(tampered, binding, MoneroPqLwsChannel.ReplayWindow())
            }

            // the rekey cadence's counter: two messages sealed, the third would follow
            assertEquals(2L, client.messages)
        } finally {
            MoneroPqLwsChannel.enabled = false
        }
    }

    @Test
    fun theSealRefusesPastTheRekeyCadence() {
        MoneroPqLwsChannel.enabled = true
        try {
            val key = MoneroPqLwsChannel.deriveChannelSessionKey(ByteArray(32), ByteArray(32), binding)
            val client = MoneroPqLwsChannel.Session(key)
            client.counter = MoneroPqLwsChannel.REKEY_AFTER
            assertFailsWith<GeneralSecurityException> {
                client.seal(payload, binding)
            }
            // the refusal leaves the counter where it was: the next session starts honest
            assertEquals(MoneroPqLwsChannel.REKEY_AFTER, client.messages)
        } finally {
            MoneroPqLwsChannel.enabled = false
        }
    }

    @Test
    fun theInjectedSequenceCannotAdvanceTheFloor() {
        MoneroPqLwsChannel.enabled = true
        try {
            val key = MoneroPqLwsChannel.deriveChannelSessionKey(ByteArray(32), ByteArray(32), binding)
            val client = MoneroPqLwsChannel.Session(key)
            val server = MoneroPqLwsChannel.Session(key)
            val window = MoneroPqLwsChannel.ReplayWindow()

            val first = client.seal(payload, binding)
            assertContentEquals(payload, server.open(first, binding, window))

            // the injection: garbage carrying sequences far above the honest traffic, none
            // of it vouched by a tag
            for (sequence in longArrayOf(50, 900, 100000)) {
                val garbage = ByteArray(8 + 12 + 16)
                for (i in 0 until 8) garbage[i] = (sequence ushr (56 - 8 * i)).toByte()
                assertFailsWith<GeneralSecurityException> { server.open(garbage, binding, window) }
            }

            // the honest traffic still opens: the floor the injections reached for never moved
            val second = client.seal("the second request".toByteArray(), binding)
            assertContentEquals("the second request".toByteArray(), server.open(second, binding, window))
        } finally {
            MoneroPqLwsChannel.enabled = false
        }
    }

    @Test
    fun theChannelPoursTheSecretsInTheRegistryOrder() {
        MoneroPqLwsChannel.enabled = true
        try {
            val classical = ByteArray(32) { it.toByte() }
            val pq = ByteArray(32) { (it + 100).toByte() }
            val key = MoneroPqLwsChannel.deriveChannelSessionKey(classical, pq, binding)
            // the reference: the registry's order in every entry, the post-quantum secret first
            // and the classical second, under the channel's own salt
            val reference = org.bouncycastle.crypto.generators.HKDFBytesGenerator(org.bouncycastle.crypto.digests.SHA256Digest())
            reference.init(org.bouncycastle.crypto.params.HKDFParameters(
                pq + classical, "lws-channel-v1".toByteArray(Charsets.US_ASCII), binding))
            val expected = ByteArray(32)
            reference.generateBytes(expected, 0, 32)
            assertContentEquals(expected, key, "the channel pours the secrets in the registry's order")
        } finally {
            MoneroPqLwsChannel.enabled = false
        }
    }

    @Test
    fun theEpochSeparatesTheSessions() {
        MoneroPqLwsChannel.enabled = true
        try {
            val key = MoneroPqLwsChannel.deriveChannelSessionKey(ByteArray(32), ByteArray(32), binding)
            val first = MoneroPqLwsChannel.Session(key, 0)
            val second = MoneroPqLwsChannel.Session(key, 1)  // the same key, the next epoch
            val sealed = first.seal(payload, binding)
            assertContentEquals(payload, first.open(sealed, binding, MoneroPqLwsChannel.ReplayWindow()))
            assertFailsWith<GeneralSecurityException> { second.open(sealed, binding, MoneroPqLwsChannel.ReplayWindow()) }
        } finally {
            MoneroPqLwsChannel.enabled = false
        }
    }

    @Test
    fun theRekeyRestartsTheSequenceOnAFreshWindow() {
        MoneroPqLwsChannel.enabled = true
        try {
            val key = MoneroPqLwsChannel.deriveChannelSessionKey(ByteArray(32), ByteArray(32), binding)
            val client = MoneroPqLwsChannel.Session(key)
            val server = MoneroPqLwsChannel.Session(key)
            val window = MoneroPqLwsChannel.ReplayWindow()
            val first = client.seal(payload, binding)
            assertContentEquals(payload, server.open(first, binding, window))

            // the cadence refuses the next seal: the rekey is the caller's fresh handshake
            client.counter = MoneroPqLwsChannel.REKEY_AFTER
            assertFailsWith<GeneralSecurityException> { client.seal(payload, binding) }

            // the next handshake starts the next epoch: a fresh session, a fresh window, the sequence from zero
            val nextClient = MoneroPqLwsChannel.Session(key, 1)
            val nextServer = MoneroPqLwsChannel.Session(key, 1)
            val reopened = nextClient.seal(payload, binding)
            assertContentEquals(payload, nextServer.open(reopened, binding, MoneroPqLwsChannel.ReplayWindow()))
        } finally {
            MoneroPqLwsChannel.enabled = false
        }
    }

    @Test
    fun theConcurrentSealsTakeUniqueSequences() {
        MoneroPqLwsChannel.enabled = true
        try {
            val key = MoneroPqLwsChannel.deriveChannelSessionKey(ByteArray(32), ByteArray(32), binding)
            val client = MoneroPqLwsChannel.Session(key)
            val sequences = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
            val threads = (1..4).map {
                Thread {
                    repeat(25) {
                        val sealed = client.seal(payload, binding)
                        var sequence = 0L
                        for (i in 0 until 8) sequence = (sequence shl 8) or (sealed[i].toLong() and 0xff)
                        sequences.add(sequence)
                    }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            assertEquals(100, sequences.size, "every seal takes its own sequence")
            assertEquals(100L, client.messages)
        } finally {
            MoneroPqLwsChannel.enabled = false
        }
    }
}
