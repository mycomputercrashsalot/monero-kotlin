package monero.pq

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The lws channel, the application-layer hybrid between the wallet and the light-wallet
 * server: the handshake's ephemerals, the session key under the channel's own salt, the
 * replay window, the rekey cadence, and the confirm label -- the spec draft in the threat
 * model made runnable. The channel's job is that a recorded session is worth nothing when
 * the harvest-now recordings of today meet the quantum computers of later: TLS carries the
 * transport, this carries the payload.
 *
 * The implementation sits behind [enabled]: the flag is the honest state of a client-side
 * feature whose server proposal goes to the upstream only through review. A false flag
 * answers the uniform refusal at every entry point, so no caller reaches the channel by
 * accident.
 *
 * The channel does not replace the server's identity story -- TLS holds that; this hardens
 * the payload against the future.
 */
object MoneroPqLwsChannel {

    /** The feature flag: the channel's client side is experimental until the server
     * proposal lands upstream. Every entry point refuses while this is false. */
    @JvmField
    @Volatile var enabled: Boolean = false

    /** The channel's salt domain, so no envelope key and no channel key can be confused. */
    private const val CHANNEL_SALT = "lws-channel-v1"

    /** The confirm label both sides derive for the first encrypted message. */
    private const val CONFIRM_LABEL = "lws-channel-v1-confirm"

    /** The replay window's size: the reordering allowance below the accepted floor. */
    const val WINDOW: Long = 64

    /** The rekey cadence: the message count that forces the rekey. */
    const val REKEY_AFTER: Long = 1L shl 20

    /** The channel's uniform failure: every rejection answers this one message. */
    const val REFUSAL: String = "the channel did not open"

    /**
     * The channel's binding, derived never traveled: both sides hash the view key and the
     * server's name into the associated data at the handshake, so the binding never crosses
     * the wire as a separable field. The hash is of the wallet's private view key -- the
     * light-wallet model hands the server the view key at registration, so the pair derives
     * the binding and no one else can; it is the channel's authentication anchor, and a
     * hash of the public view key would bind the session to nothing the wallet holds.
     */
    fun channelBinding(viewKeyHash: ByteArray, serverName: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(CHANNEL_SALT.length)
        out.write(CHANNEL_SALT.toByteArray(Charsets.US_ASCII))
        out.write((viewKeyHash.size ushr 24) and 0xff)
        out.write((viewKeyHash.size ushr 16) and 0xff)
        out.write((viewKeyHash.size ushr 8) and 0xff)
        out.write(viewKeyHash.size and 0xff)
        out.write(viewKeyHash)
        out.write((serverName.size ushr 24) and 0xff)
        out.write((serverName.size ushr 16) and 0xff)
        out.write((serverName.size ushr 8) and 0xff)
        out.write(serverName.size and 0xff)
        out.write(serverName)
        return out.toByteArray()
    }

    /**
     * The confirm message both sides derive from the session key: the fixed label hashed
     * with the key, so each side proves it holds the same key before any request travels.
     */
    fun confirmMessage(sessionKey: ByteArray): ByteArray {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(CONFIRM_LABEL.toByteArray(Charsets.US_ASCII))
        digest.update(sessionKey)
        return digest.digest()
    }

    /**
     * The replay window: the monotonic floor and the seen-set below it. A sequence above
     * the window advances the floor, a sequence inside is checked and recorded, a sequence
     * below is a replay. The floor never slides backward.
     */
    class ReplayWindow {
        private var floor: Long = -1
        private val seen = mutableSetOf<Long>()

        /** The tentative verdict, no state moved: a sequence above the floor would advance
         *  it, a sequence inside the window is checked against the record, a sequence below
         *  the window is a replay. The open path asks this before it trusts the tag, so an
         *  injected sequence cannot advance the floor on its own. */
        @Synchronized
        fun check(sequence: Long): Boolean {
            if (sequence < 0) return false
            if (floor == -1L) return true
            if (sequence > floor) return true
            if (sequence > floor - WINDOW) return sequence != floor && sequence !in seen
            return false
        }

        /** Commits the sequence the authenticated tag vouched for: the floor advances, the
         *  record holds what the window has seen. The floor never slides back. */
        @Synchronized
        fun commit(sequence: Long) {
            if (sequence < 0) return
            if (floor == -1L) {
                floor = sequence
                return
            }
            if (sequence > floor) {
                seen.add(floor)  // the old floor is now a below-the-floor replay target
                floor = sequence
                // the window slides: everything below the new window's floor is forgotten
                seen.removeAll(seen.filter { it <= floor - WINDOW }.toSet())
                return
            }
            if (sequence > floor - WINDOW) seen.add(sequence)
        }

        /** Checks and commits in one step, the standalone answer. */
        @Synchronized
        fun accept(sequence: Long): Boolean {
            if (!check(sequence)) return false
            commit(sequence)
            return true
        }
    }

    /**
     * One side of the channel's session: the session key, the epoch, the sequence counter,
     * and the seal and open that bind the epoch and the sequence into the associated data --
     * GCM catches modification, never repetition, so the sequence binding is the replay
     * defense the server's window enforces. The epoch is the channel's handshake count, both
     * sides counting the handshakes, so a rekey starts the next epoch: a fresh session, a
     * fresh window, and the sequence from zero. The window belongs to one epoch -- a floor
     * held across epochs would refuse every post-rekey message.
     */
    class Session(private val sessionKey: ByteArray, internal val epoch: Long = 0) {
        @Volatile internal var counter: Long = 0

        /** The messages sealed so far: the rekey cadence's counter. */
        val messages: Long get() = counter

        /** Seals one request under the session key with the sequence bound in. The seal
         *  refuses once the counter reaches REKEY_AFTER: the cadence is the caller's rekey,
         *  the refusal is the channel's memory of it. */
        @Synchronized
        fun seal(plaintext: ByteArray, binding: ByteArray): ByteArray {
            if (!enabled) throw GeneralSecurityException(REFUSAL)
            if (counter >= REKEY_AFTER) throw GeneralSecurityException("the session sealed its rekey cadence; rekey before the next message")
            val sequence = counter++
            val nonce = ByteArray(12)
            java.security.SecureRandom().nextBytes(nonce)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(binding)
            // the epoch rides in the associated data before the sequence: both sides count the
            // channel's handshakes, so no message crosses epochs even if a key ever repeated
            cipher.updateAAD(byteArrayOf(
                (epoch ushr 56).toByte(), (epoch ushr 48).toByte(), (epoch ushr 40).toByte(), (epoch ushr 32).toByte(),
                (epoch ushr 24).toByte(), (epoch ushr 16).toByte(), (epoch ushr 8).toByte(), epoch.toByte()))
            cipher.updateAAD(byteArrayOf(
                (sequence ushr 56).toByte(), (sequence ushr 48).toByte(), (sequence ushr 40).toByte(), (sequence ushr 32).toByte(),
                (sequence ushr 24).toByte(), (sequence ushr 16).toByte(), (sequence ushr 8).toByte(), sequence.toByte()))
            val sealed = cipher.doFinal(plaintext)
            val out = java.io.ByteArrayOutputStream()
            out.write((sequence ushr 56).toInt() and 0xff)
            out.write((sequence ushr 48).toInt() and 0xff)
            out.write((sequence ushr 40).toInt() and 0xff)
            out.write((sequence ushr 32).toInt() and 0xff)
            out.write((sequence ushr 24).toInt() and 0xff)
            out.write((sequence ushr 16).toInt() and 0xff)
            out.write((sequence ushr 8).toInt() and 0xff)
            out.write((sequence).toInt() and 0xff)
            out.write(nonce)
            out.write(sealed)
            return out.toByteArray()
        }

        /** Opens one request the other side sealed, checking the sequence against the
         *  window -- the replay defense this side enforces. */
        fun open(message: ByteArray, binding: ByteArray, window: ReplayWindow): ByteArray {
            if (!enabled) throw GeneralSecurityException(REFUSAL)
            if (message.size < 8 + 12 + 16) throw GeneralSecurityException(REFUSAL)
            var sequence = 0L
            for (i in 0 until 8) sequence = (sequence shl 8) or (message[i].toLong() and 0xff)
            // the tentative check refuses the recorded replays without moving the window;
            // the state commits only after the tag vouches for the message, so injection
            // cannot advance the floor past honest traffic
            if (!window.check(sequence)) throw GeneralSecurityException(REFUSAL)
            val nonce = message.copyOfRange(8, 8 + 12)
            val sealed = message.copyOfRange(8 + 12, message.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(binding)
            cipher.updateAAD(byteArrayOf(
                (epoch ushr 56).toByte(), (epoch ushr 48).toByte(), (epoch ushr 40).toByte(), (epoch ushr 32).toByte(),
                (epoch ushr 24).toByte(), (epoch ushr 16).toByte(), (epoch ushr 8).toByte(), epoch.toByte()))
            cipher.updateAAD(message.copyOfRange(0, 8))
            val plaintext = cipher.doFinal(sealed)
            window.commit(sequence)
            return plaintext
        }
    }

    /**
     * The handshake's derivation, both sides running the same shape: the ML-KEM-768 shared
     * secret and the X25519 shared secret poured into the HKDF in the registry's order --
     * the post-quantum first, the classical second, as every envelope entry pours them --
     * under the channel's own salt, the binding as the info. The ephemerals are the
     * caller's -- the client sends its publics, the server answers its halves and its
     * ciphertext, both sides reach this function with the two secrets.
     */
    fun deriveChannelSessionKey(classicalSecret: ByteArray, pqSecret: ByteArray, binding: ByteArray): ByteArray {
        if (!enabled) throw GeneralSecurityException(REFUSAL)
        // the same HKDF the registry's entries use -- the Bouncy Castle generator, the
        // extract-then-expand shape the spec names -- under the channel's own salt. the
        // self-review's finding: an earlier draft held a homebrew construction here, and
        // the spec's promise is the real KDF, not an approximation of it
        // the registry's order in every entry: the post-quantum secret first, the classical second
        val ikm = pqSecret + classicalSecret
        try {
            val generator = org.bouncycastle.crypto.generators.HKDFBytesGenerator(org.bouncycastle.crypto.digests.SHA256Digest())
            generator.init(org.bouncycastle.crypto.params.HKDFParameters(
                ikm, CHANNEL_SALT.toByteArray(Charsets.US_ASCII), binding))
            val sessionKey = ByteArray(32)
            generator.generateBytes(sessionKey, 0, 32)
            return sessionKey
        } finally {
            ikm.fill(0)
        }
    }
}
