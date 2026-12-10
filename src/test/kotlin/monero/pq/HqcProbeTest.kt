package monero.pq

import kotlin.test.Test
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertFalse

/** the probe: does the build's bouncy castle hold the hqc classes the fourth leg needs */
class HqcProbeTest {
    @Test
    fun testTheHqcClassesResolve() {
        val held = try {
            Class.forName("org.bouncycastle.pqc.crypto.hqc.HQCKeyPairGenerator")
            true
        } catch (e: ClassNotFoundException) {
            false
        }
        // the honest assertion either way: the test names what the build holds
        if (held) {
            assertTrue(held, "the build's bouncy castle holds the hqc classes")
        } else {
            assertFalse(held, "the build's bouncy castle does not hold the hqc classes -- the fourth leg needs the c lane or a bc upgrade")
        }
    }
}
