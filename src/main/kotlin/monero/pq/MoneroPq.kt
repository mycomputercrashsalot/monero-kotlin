package monero.pq

import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.NamedParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters

/**
 * A hybrid post-quantum envelope for the bytes an application encrypts at rest: a wallet export, a
 * note, a payment request. The sender encapsulates a shared secret with the recipient's ML-KEM-768
 * key of FIPS 203 and agrees a second one over X25519 with a key pair that lives only for the
 * envelope; the two secrets are poured into one HKDF-SHA256 derivation, so the envelope keeps its
 * confidentiality while either the classical or the post-quantum assumption holds, and falls only
 * when both fall. The session key that the derivation yields seals the payload with AES-256-GCM,
 * whose tag answers any tampering of the payload, of the associated data, or of the envelope's own
 * public parts.
 *
 * The envelope carries a version byte, the ephemeral X25519 public key, the ML-KEM ciphertext, the
 * GCM nonce, and the sealed payload, in that order, every length a four-byte big-endian prefix. A
 * recipient that holds the hybrid private key opens it with [decrypt]; nothing else can.
 */
object MoneroPq {

    /** The version of the envelope format that this object writes, which a reader rejects if it differs. */
    private const val VERSION: Int = 1

    /** The salt of the hybrid derivation, which binds the derivation to this envelope format alone. */
    private const val DERIVATION_SALT: String = "MoneroPq-Hybrid-Envelope-v1"

    /** The length in bytes of the GCM nonce that every envelope carries. */
    private const val NONCE_LENGTH: Int = 12

    /** The length in bytes of the ML-KEM-768 ciphertext that every envelope carries. */
    private const val MLKEM_CIPHERTEXT_LENGTH: Int = 1088

    /** The length in bytes of the X.509 encoding of the X25519 public key that every envelope carries. */
    private const val X25519_PUBLIC_LENGTH: Int = 44

    /** The length in bytes of the session key that the hybrid derivation yields. */
    private const val SESSION_KEY_LENGTH: Int = 32

    private val randomness: SecureRandom = SecureRandom()

    /**
     * A key pair of the hybrid scheme: an X25519 key pair of the jdk and an ML-KEM-768 key pair of
     * Bouncy Castle, whose halves [encrypt] and [decrypt] use. The X25519 half travels through the
     * standard `XDH` interfaces, so no library owns the classical secret but the platform itself.
     */
    class MoneroPqKeyPair(
        val x25519Public: PublicKey,
        val x25519Private: PrivateKey,
        val mlkem768Public: MLKEMPublicKeyParameters,
        val mlkem768Private: MLKEMPrivateKeyParameters
    )

    /**
     * Generates a hybrid key pair for a recipient. The pair holds the X25519 and the ML-KEM-768
     * halves together; a sender needs only the two public halves.
     */
    fun generateKeyPair(): MoneroPqKeyPair {
        val x25519 = KeyPairGenerator.getInstance("XDH")
        x25519.initialize(NamedParameterSpec.X25519)
        val x25519Pair = x25519.generateKeyPair()

        val mlkem = MLKEMKeyPairGenerator()
        mlkem.init(MLKEMKeyGenerationParameters(randomness, MLKEMParameters.ml_kem_768))
        val mlkemPair = mlkem.generateKeyPair()

        return MoneroPqKeyPair(
            x25519Pair.public,
            x25519Pair.private,
            mlkemPair.public as MLKEMPublicKeyParameters,
            mlkemPair.private as MLKEMPrivateKeyParameters
        )
    }

    /**
     * Seals `plaintext` to the recipient that the two public halves name, binding the associated
     * data of `aad` into the authentication: a reader that supplies different associated data, or
     * none, fails. The returned bytes are the envelope, which [decrypt] opens.
     */
    fun encrypt(plaintext: ByteArray, recipient: MoneroPqKeyPair, aad: ByteArray = ByteArray(0)): ByteArray {
        // the post-quantum half: the encapsulation to the recipient's ML-KEM-768 public key
        val encapsulation = MLKEMGenerator(randomness).generateEncapsulated(recipient.mlkem768Public)
        val pqSecret = encapsulation.secret

        // the classical half: an ephemeral X25519 whose public key the envelope carries
        val ephemeral = KeyPairGenerator.getInstance("XDH")
        ephemeral.initialize(NamedParameterSpec.X25519)
        val ephemeralPair = ephemeral.generateKeyPair()
        val agreement = KeyAgreement.getInstance("XDH")
        agreement.init(ephemeralPair.private)
        agreement.doPhase(recipient.x25519Public, true)
        val classicalSecret = agreement.generateSecret()

        // the hybrid derivation: both secrets poured into one HKDF, which survives the fall of either
        val sessionKey = deriveSessionKey(pqSecret, classicalSecret, aad)

        // the seal: AES-256-GCM over the payload, the associated data, and the envelope's public parts
        val nonce = ByteArray(NONCE_LENGTH)
        randomness.nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, nonce))
        // the secrets of the derivation never outlive the envelope: both shared secrets and the
        // session key are wiped before the answer returns, the most that a garbage collected
        // runtime can promise, which the threat model doc names
        val x25519PublicBytes = ephemeralPair.public.encoded
        val mlkemCiphertext = encapsulation.encapsulation
        cipher.updateAAD(aad)
        cipher.updateAAD(x25519PublicBytes)
        cipher.updateAAD(mlkemCiphertext)
        val sealed = cipher.doFinal(plaintext)

        // the envelope: version, the ephemeral public key, the ML-KEM ciphertext, the nonce, the seal
        val out = java.io.ByteArrayOutputStream()
        out.write(VERSION)
        writeLengthPrefixed(out, x25519PublicBytes)
        writeLengthPrefixed(out, mlkemCiphertext)
        writeLengthPrefixed(out, nonce)
        writeLengthPrefixed(out, sealed)
        val envelope = out.toByteArray()
        pqSecret.fill(0)
        classicalSecret.fill(0)
        sessionKey.fill(0)
        return envelope
    }

    /**
     * The one failure that every rejection of the envelope answers, whatever check fell: the
     * version, the lengths, the authentication, the key. The message names nothing, since a
     * reader that answers differently for different failures is an oracle for the one who crafts
     * the envelopes.
     */
    private fun failUniform(): Nothing = throw GeneralSecurityException("the envelope did not open")

    /**
     * Opens an envelope that [encrypt] sealed, with the recipient's hybrid private key. Every
     * failure answers [GeneralSecurityException] with the same message: a tampered payload,
     * different associated data, another recipient's key, a malformed length, and a version this
     * object does not write are indistinguishable, because the authentication reveals nothing of
     * which check fell.
     */
    fun decrypt(envelope: ByteArray, recipient: MoneroPqKeyPair, aad: ByteArray = ByteArray(0)): ByteArray {
        try {
            return decryptUniform(envelope, recipient, aad)
        } catch (t: Exception) {
            // the subclasses of the failure -- the AEADBadTagException, the InvalidKeyException,
            // the InvalidKeySpecException that the providers throw -- answer the same one
            // failure as the lengths and the version: an observer who tells them apart holds
            // an oracle, and the type of the exception is the message
            failUniform()
        }
    }

    private fun decryptUniform(envelope: ByteArray, recipient: MoneroPqKeyPair, aad: ByteArray): ByteArray {
        val input = java.io.ByteArrayInputStream(envelope)
        if (input.read() != VERSION) failUniform()

        val x25519PublicBytes = readLengthPrefixed(input)
        val mlkemCiphertext = readLengthPrefixed(input)
        val nonce = readLengthPrefixed(input)
        val sealed = readLengthPrefixed(input)
        if (x25519PublicBytes.size != X25519_PUBLIC_LENGTH) failUniform()
        if (mlkemCiphertext.size != MLKEM_CIPHERTEXT_LENGTH) failUniform()
        if (nonce.size != NONCE_LENGTH) failUniform()
        if (input.available() != 0) failUniform()

        // the post-quantum half: the decapsulation with the recipient's ML-KEM-768 private key
        val pqSecret = MLKEMExtractor(recipient.mlkem768Private).extractSecret(mlkemCiphertext)

        // the classical half: the agreement between the recipient's private key and the ephemeral
        val factory = java.security.KeyFactory.getInstance("XDH")
        val ephemeralPublic = factory.generatePublic(java.security.spec.X509EncodedKeySpec(x25519PublicBytes))
        val agreement = KeyAgreement.getInstance("XDH")
        agreement.init(recipient.x25519Private)
        agreement.doPhase(ephemeralPublic, true)
        val classicalSecret = agreement.generateSecret()

        // the same derivation, the same seal: the wipes answer the failure too, not only the
        // return, since the tag that a crafted envelope breaks is the common path of an attack
        try {
            val sessionKey = deriveSessionKey(pqSecret, classicalSecret, aad)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad)
                cipher.updateAAD(x25519PublicBytes)
                cipher.updateAAD(mlkemCiphertext)
                return cipher.doFinal(sealed)
            } finally {
                sessionKey.fill(0)
            }
        } finally {
            pqSecret.fill(0)
            classicalSecret.fill(0)
        }
    }

    /**
     * Derives the session key from both secrets: the concatenation of the ML-KEM shared secret and
     * the X25519 shared secret, extracted and expanded by HKDF-SHA256 under the salt that names
     * this envelope format. The concatenation is the combiner that keeps the envelope confidential
     * while either assumption holds, since an attacker needs both secrets to rebuild the key.
     */
    private fun deriveSessionKey(pqSecret: ByteArray, classicalSecret: ByteArray, aad: ByteArray): ByteArray {
        val both = pqSecret + classicalSecret
        try {
            val generator = HKDFBytesGenerator(SHA256Digest())
            generator.init(HKDFParameters(both, DERIVATION_SALT.toByteArray(Charsets.US_ASCII), aad))
            val sessionKey = ByteArray(SESSION_KEY_LENGTH)
            generator.generateBytes(sessionKey, 0, SESSION_KEY_LENGTH)
            return sessionKey
        } finally {
            // the concatenation is a copy of both secrets, which the caller's wipe of the halves
            // never reaches: it is wiped here, on the failure too
            both.fill(0)
        }
    }

    private fun writeLengthPrefixed(out: java.io.ByteArrayOutputStream, bytes: ByteArray) {
        out.write((bytes.size ushr 24) and 0xff)
        out.write((bytes.size ushr 16) and 0xff)
        out.write((bytes.size ushr 8) and 0xff)
        out.write(bytes.size and 0xff)
        out.write(bytes)
    }

    private fun readLengthPrefixed(input: java.io.ByteArrayInputStream): ByteArray {
        var length = 0L
        for (shift in intArrayOf(24, 16, 8, 0)) {
            val b = input.read()
            if (b < 0) failUniform()
            length = length or (b.toLong() shl shift)
        }
        // the length names more bytes than the envelope holds: no allocation answers it, since a
        // crafted prefix of a few bytes would otherwise ask for two gigabytes of a five byte file
        if (length < 0 || length > input.available().toLong()) failUniform()
        val fieldLength = length.toInt()
        val bytes = ByteArray(fieldLength)
        var read = 0
        while (read < fieldLength) {
            val n = input.read(bytes, read, fieldLength - read)
            if (n < 0) failUniform()
            read += n
        }
        return bytes
    }
}
