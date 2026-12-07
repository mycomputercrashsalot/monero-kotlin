package monero.pq

import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import org.junit.jupiter.api.Tag

/**
 * The runner of the universal test-vector format: the vectors that
 * bin/pq_vectors.py compiles from the official suites, and the differential fixture that the c abi
 * holds too, load from the resources and run against this implementation, every vector a JSON file
 * whose schema docs/pq-conformance.md names. A vector written for any language of the conformance
 * program is the proof of this one too, which is the point of the format: the suite grows by
 * adding files, not by writing tests.
 */
@Tag("unit")
class MoneroPqVectorTest {

    /** the vectors of every algorithm the resources hold, loaded once for the suite */
    private val vectors: List<Vector> by lazy { loadVectors() }

    private class Vector(val algorithm: String, val direction: String, val input: Map<String, String>,
                         val expected: Map<String, String>, val failureMode: String?, val provenance: Map<String, String>)

    @Test
    fun testTheMlKemVectorsOfTheOfficialSuitePass() {
        val kem = vectors.filter { it.algorithm == "ml-kem-768" }
        check(kem.isNotEmpty()) { "the resources hold no ml-kem-768 vectors: run bin/pq_vectors.py" }
        for (vector in kem) {
            // the decapsulation: the suite's private key and ciphertext answer the suite's secret
            val privateKey = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, hex(vector.input.getValue("privateKey")))
            val secret = MLKEMExtractor(privateKey).extractSecret(hex(vector.expected.getValue("ciphertext")))
            assertContentEquals(hex(vector.expected.getValue("sharedSecret")), secret,
                "the decapsulation of ${vector.provenance.getValue("entry")} answers the suite's secret")

            // the encapsulation: the suite's message as the randomness answers the suite's ciphertext
            val publicKey = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, hex(vector.input.getValue("publicKey")))
            val encapsulation = MLKEMGenerator(FixedRandomness(hex(vector.input.getValue("message")))).generateEncapsulated(publicKey)
            assertContentEquals(hex(vector.expected.getValue("ciphertext")), encapsulation.encapsulation,
                "the encapsulation of ${vector.provenance.getValue("entry")} answers the suite's ciphertext")
            assertContentEquals(hex(vector.expected.getValue("sharedSecret")), encapsulation.secret,
                "the encapsulation of ${vector.provenance.getValue("entry")} answers the suite's secret")
        }
    }

    /**
     * The ML-KEM-1024 vectors of the official suite: the same known-answer discipline the 768
     * holds, for the third registry entry's second lattice. The suite's private key and
     * ciphertext answer the suite's secret, and the suite's message as the randomness answers
     * the suite's ciphertext, so a wrong-but-self-consistent implementation cannot pass.
     */
    @Test
    fun testTheMlKem1024VectorsOfTheOfficialSuitePass() {
        val kem = vectors.filter { it.algorithm == "ml-kem-1024" }
        check(kem.isNotEmpty()) { "the resources hold no ml-kem-1024 vectors: run bin/pq_vectors.py" }
        for (vector in kem) {
            val privateKey = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_1024, hex(vector.input.getValue("privateKey")))
            val secret = MLKEMExtractor(privateKey).extractSecret(hex(vector.expected.getValue("ciphertext")))
            assertContentEquals(hex(vector.expected.getValue("sharedSecret")), secret,
                "the 1024 decapsulation of ${vector.provenance.getValue("entry")} answers the suite's secret")

            val publicKey = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_1024, hex(vector.input.getValue("publicKey")))
            val encapsulation = MLKEMGenerator(FixedRandomness(hex(vector.input.getValue("message")))).generateEncapsulated(publicKey)
            assertContentEquals(hex(vector.expected.getValue("ciphertext")), encapsulation.encapsulation,
                "the 1024 encapsulation of ${vector.provenance.getValue("entry")} answers the suite's ciphertext")
            assertContentEquals(hex(vector.expected.getValue("sharedSecret")), encapsulation.secret,
                "the 1024 encapsulation of ${vector.provenance.getValue("entry")} answers the suite's secret")
        }
    }

    @Test
    fun testTheHybridFixtureVectorPasses() {
        val fixture = vectors.filter { it.algorithm == "hybrid-x25519-mlkem768-aes256gcm" && it.failureMode == null }
        check(fixture.isNotEmpty()) { "the resources hold no hybrid fixture vector" }
        for (vector in fixture) {
            val recipient = MoneroPq.MoneroPqKeyPair(
                java.security.KeyFactory.getInstance("XDH")
                    .generatePublic(java.security.spec.X509EncodedKeySpec(hex(vector.input.getValue("x25519PublicKey")))),
                java.security.KeyFactory.getInstance("XDH")
                    .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(hex(vector.input.getValue("x25519PrivateKey")))),
                MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, hex(vector.input.getValue("mlkemPublicKey"))),
                MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, hex(vector.input.getValue("mlkemPrivateKey"))))
            val opened = MoneroPq.decrypt(hex(vector.input.getValue("envelope")), recipient,
                vector.input.getValue("aad").toByteArray(Charsets.US_ASCII))
            assertContentEquals(hex(vector.expected.getValue("plaintext")), opened,
                "the fixture of the c abi opens here byte for byte")
        }
    }

    @Test
    fun testTheNegativeVectorsAnswerTheUniformRejection() {
        val negative = vectors.filter { it.failureMode == "uniform-rejection" }
        check(negative.isNotEmpty()) { "the resources hold no negative vectors" }
        for (vector in negative) {
            val recipient = MoneroPq.MoneroPqKeyPair(
                java.security.KeyFactory.getInstance("XDH")
                    .generatePublic(java.security.spec.X509EncodedKeySpec(hex(vector.input.getValue("x25519PublicKey")))),
                java.security.KeyFactory.getInstance("XDH")
                    .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(hex(vector.input.getValue("x25519PrivateKey")))),
                MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, hex(vector.input.getValue("mlkemPublicKey"))),
                MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, hex(vector.input.getValue("mlkemPrivateKey"))))
            var failed = false
            try {
                MoneroPq.decrypt(hex(vector.input.getValue("envelope")), recipient,
                    vector.input.getValue("aad").toByteArray(Charsets.US_ASCII))
            } catch (t: Throwable) {
                failed = true
            }
            check(failed) { "the tampered envelope of ${vector.provenance["note"] ?: "a negative vector"} opened, which no opener may let pass" }
        }
    }

    /** loads every vector of the resources, one JSON file per vector, the schema the doc names */
    private fun loadVectors(): List<Vector> {
        val loader = java.lang.Thread.currentThread().contextClassLoader ?: MoneroPqVectorTest::class.java.classLoader
        val urls = loader.getResources("pq/vectors")
        val files = mutableListOf<String>()
        while (urls.hasMoreElements()) {
            val url = urls.nextElement()
            val dir = java.io.File(url.toURI())
            dir.walkTopDown().filter { it.isFile && it.extension == "json" }.forEach { files.add(it.absolutePath) }
        }
        check(files.isNotEmpty()) { "no vectors under pq/vectors" }
        return files.sorted().map { path ->
            val node = com.fasterxml.jackson.databind.ObjectMapper().readTree(java.io.File(path))
            fun fields(name: String): Map<String, String> {
                val fields = mutableMapOf<String, String>()
                val container = node.get(name) ?: return fields
                val iterator = container.fields()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    fields[entry.key] = entry.value.asText()
                }
                return fields
            }
            Vector(node.get("algorithm").asText(), node.get("direction").asText(), fields("input"), fields("expected"),
                node.get("failureMode")?.let { if (it.isNull) null else it.asText() }, fields("provenance"))
        }
    }

    /** A randomness whose every draw answers the same fixed bytes, which drives a deterministic encapsulation. */
    private class FixedRandomness(private val bytes: ByteArray) : SecureRandom() {
        override fun nextBytes(output: ByteArray) {
            require(output.size <= bytes.size) { "the fixed randomness answers only the draws of its own length" }
            System.arraycopy(bytes, 0, output, 0, output.size)
        }
    }

    private fun hex(string: String): ByteArray {
        val out = ByteArray(string.length / 2)
        for (i in out.indices) out[i] = ((Character.digit(string[i * 2], 16) shl 4) or Character.digit(string[i * 2 + 1], 16)).toByte()
        return out
    }
}
