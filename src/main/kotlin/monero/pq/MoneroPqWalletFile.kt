package monero.pq

/**
 * The wallet file v2: the seed and the keys under the hybrid envelope, the registry entry a
 * field of the format so a future suite is a value, not a migration.
 *
 * The format, in the order the bytes land:
 *
 * - the magic, the four bytes `4d 50 51 57` ("MPQW")
 * - the version, one byte, `0x02`
 * - the registry entry, one byte, the envelope suite that carries the seed: `0x01` the first
 *   entry (X25519 + ML-KEM-768), `0x02` the second (the authenticated envelope), `0x03` the
 *   third (the three-way combiner)
 * - the envelope, four bytes of big-endian length then the envelope's bytes, sealed to the
 *   wallet owner's recipient key under the entry the registry byte names
 * - inside the envelope, the payload as the length-prefixed fields the envelopes already use:
 *   the seed, the spend secret key, the view secret key, each four bytes of length then the
 *   bytes
 *
 * The reader dispatches on the registry byte and never on a guess. A file of another version
 * answers the one uniform error, indistinguishable from every other refusal -- the caller
 * learns only that the file did not open, never which check refused it. The v1 wallet file
 * (the monero-project's own format) is not this format; a v1 reader handed this file refuses
 * it on the magic, and this reader handed a v1 file refuses it on the magic the same way.
 *
 * The writer does not exist yet, by the work order's rule: the reader and the migration are
 * written and tested on a fixture wallet first. The fixture's bytes are assembled in the tests
 * from this specification, so the reader is judged against the format and not against a
 * writer that could share its own mistakes.
 */
object MoneroPqWalletFile {

    /** The magic that opens every wallet file of this format, "MPQW". The caller holds a
     * fresh copy each read: a shared array would be one careless assignment away from a
     * reader that no longer opens any honest file. */
    val MAGIC: ByteArray
        get() = byteArrayOf(0x4d, 0x50, 0x51, 0x57)

    /** The version byte of the wallet file v2, the only version this reader opens. */
    const val VERSION: Int = 0x02

    /** The registry entries the wallet file v2 carries. */
    const val FIRST_ENTRY: Int = 0x01
    const val SECOND_ENTRY: Int = 0x02
    const val THIRD_ENTRY: Int = 0x03

    /** The seed length the format's payload names for a Monero wallet. */
    const val SEED_LENGTH: Int = 32

    /** The secret key length the format's payload names for a Monero wallet's halves. */
    const val SECRET_KEY_LENGTH: Int = 32

    /**
     * The contents of a wallet file v2, opened: the seed the wallet grows from and the two
     * secret keys it derives. The caller holds them; the reader does not keep a copy.
     */
    class MoneroPqWalletContents(
        val seed: ByteArray,
        val spendSecretKey: ByteArray,
        val viewSecretKey: ByteArray,
    )

    /**
     * Opens a wallet file v2. The registry byte names the envelope suite; the reader
     * dispatches on it and opens the envelope with the owner's key pair. Every failure
     * answers one uniform rejection: a file of another version, a tampered envelope, another
     * owner's key, and a payload that does not hold the three fields the format names are
     * indistinguishable to the caller who does not hold the key.
     *
     * The second entry's envelope names its sender: pass the expected sender's public halves
     * when the registry byte is the second entry, and the envelope that names another sender
     * does not open. The caller who passes none gets the first or third entry's anonymous
     * open; the caller who holds the sender's keys holds the authenticated one.
     */
    fun openWalletFileV2(
        file: ByteArray,
        owner: MoneroPq.MoneroPqKeyPair,
        expectedSender: MoneroPq.MoneroPqSigningKeyPair? = null,
    ): MoneroPqWalletContents {
        openWalletFileV2Uniform(file, owner, expectedSender)?.let { return it }
        throw java.security.GeneralSecurityException("the wallet file did not open")
    }

    /**
     * Opens a wallet file v2 whose registry byte names the third entry: the three-way
     * combiner needs the owner's triple key pair, which this overload holds.
     */
    fun openWalletFileV2(
        file: ByteArray,
        owner: MoneroPq.MoneroPqTripleKeyPair,
    ): MoneroPqWalletContents {
        openWalletFileV2Uniform(file, owner, null)?.let { return it }
        throw java.security.GeneralSecurityException("the wallet file did not open")
    }

    /**
     * The uniform reader behind the opens: null for every rejection, so no failure path
     * carries a distinguishable cause. The third entry's key pair arrives as the owner; the
     * registry byte's dispatch recognizes it.
     */
    private fun openWalletFileV2Uniform(
        file: ByteArray,
        owner: Any,
        expectedSender: MoneroPq.MoneroPqSigningKeyPair?,
    ): MoneroPqWalletContents? {


        // the magic and the version: a file of another format or version answers the uniform
        // rejection, the version named as the reason in the message the caller sees
        if (file.size < MAGIC.size + 2) return null
        if (!MAGIC.contentEquals(file.copyOfRange(0, MAGIC.size))) return null
        if (file[MAGIC.size].toInt() and 0xff != VERSION) return null

        val entry = file[MAGIC.size + 1].toInt() and 0xff
        if (entry !in FIRST_ENTRY..THIRD_ENTRY) return null
        // the sender the caller expects is a promise about which entry this file is: a file
        // that is not the second entry cannot honor it, and a reader that silently ignored
        // the promise would hand the caller an envelope the caller never vouched for
        if (entry != SECOND_ENTRY && expectedSender != null) return null

        // the envelope's length prefix, then the envelope itself
        val lengthOffset = MAGIC.size + 2
        if (file.size < lengthOffset + 4) return null
        val envelopeLength = ((file[lengthOffset].toInt() and 0xff) shl 24) or
            ((file[lengthOffset + 1].toInt() and 0xff) shl 16) or
            ((file[lengthOffset + 2].toInt() and 0xff) shl 8) or
            (file[lengthOffset + 3].toInt() and 0xff)
        // the subtraction form: the addition of a length near the integer maximum would wrap
        // negative and slip past the guard, the hazard the envelope layer's own reader names
        if (envelopeLength < 0 || envelopeLength > file.size - (lengthOffset + 4)) return null
        val envelope = file.copyOfRange(lengthOffset + 4, lengthOffset + 4 + envelopeLength)
        if (file.size != lengthOffset + 4 + envelopeLength) return null

        // the dispatch on the registry byte: the entry names the suite, never a guess
        val payload = when (entry) {
            FIRST_ENTRY -> {
                val keyPair = owner as? MoneroPq.MoneroPqKeyPair ?: return null
                try {
                    MoneroPq.decrypt(envelope, keyPair)
                } catch (expected: Exception) {
                    return null
                }
            }
            SECOND_ENTRY -> {
                val sender = expectedSender ?: return null
                val keyPair = owner as? MoneroPq.MoneroPqKeyPair ?: return null
                try {
                    MoneroPq.openAuthenticated(envelope, keyPair, sender)
                } catch (expected: Exception) {
                    return null
                }
            }
            THIRD_ENTRY -> {
                val triple = owner as? MoneroPq.MoneroPqTripleKeyPair ?: return null
                try {
                    MoneroPq.decryptTriple(envelope, triple)
                } catch (expected: Exception) {
                    return null
                }
            }
            else -> return null
        }

        // the payload: the three length-prefixed fields the format names
        val seed = readField(payload, 0) ?: return null
        if (seed.second.size != SEED_LENGTH) return null
        val spend = readField(payload, seed.first) ?: return null
        if (spend.second.size != SECRET_KEY_LENGTH) return null
        val view = readField(payload, spend.first) ?: return null
        if (view.second.size != SECRET_KEY_LENGTH) return null
        if (view.first != payload.size) return null

        return MoneroPqWalletContents(seed.second, spend.second, view.second)
    }

    /**
     * Reads one length-prefixed field at the offset, answering the offset past it and the
     * bytes, or null when the payload ends early or the field runs past it.
     */
    private fun readField(payload: ByteArray, offset: Int): Pair<Int, ByteArray>? {
        if (offset < 0 || payload.size < offset + 4) return null
        val length = ((payload[offset].toInt() and 0xff) shl 24) or
            ((payload[offset + 1].toInt() and 0xff) shl 16) or
            ((payload[offset + 2].toInt() and 0xff) shl 8) or
            (payload[offset + 3].toInt() and 0xff)
        if (length < 0 || length > payload.size - (offset + 4)) return null
        return Pair(offset + 4 + length, payload.copyOfRange(offset + 4, offset + 4 + length))
    }
}
