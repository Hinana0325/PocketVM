package dev.pocketvm

import dev.pocketvm.runtime.AccelerationVerdict
import dev.pocketvm.runtime.ProbeIdentity
import dev.pocketvm.runtime.ProbeVerdictCache
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeVerdictCacheTest {

    private val id = ProbeIdentity("SM8650", "fp-1", "6.1.0")

    @Test
    fun `negative verdict round trips with same identity`() {
        val text = ProbeVerdictCache.encode(id, AccelerationVerdict.PRESENT_BUT_DENIED)!!
        assertEquals(
            AccelerationVerdict.PRESENT_BUT_DENIED,
            ProbeVerdictCache.decode(text, id),
        )
    }

    @Test
    fun `identity change invalidates cache`() {
        val text = ProbeVerdictCache.encode(id, AccelerationVerdict.ABSENT)!!
        assertNull(ProbeVerdictCache.decode(text, id.copy(buildFingerprint = "fp-2")))
        assertNull(ProbeVerdictCache.decode(text, id.copy(kernelRelease = "6.6.0")))
        assertNull(ProbeVerdictCache.decode(text, id.copy(soc = "MT6989")))
    }

    @Test
    fun `available is never cached and rejected on read`() {
        assertNull(ProbeVerdictCache.encode(id, AccelerationVerdict.AVAILABLE))
        assertNull(ProbeVerdictCache.decode(id.encode() + "\nAVAILABLE\n", id))
    }

    @Test
    fun `malformed cache content is rejected`() {
        assertNull(ProbeVerdictCache.decode("", id))
        assertNull(ProbeVerdictCache.decode("garbage", id))
        assertNull(ProbeVerdictCache.decode(id.encode() + "\nNOPE\n", id))
        assertNull(ProbeVerdictCache.decode(id.encode() + "\nABSENT\nextra\n", id))
    }

    @Test
    fun `file write read clear`() {
        val file = File.createTempFile("probe-cache", ".txt")
        try {
            assertTrue(ProbeVerdictCache.write(file, id, AccelerationVerdict.ABSENT))
            assertEquals(AccelerationVerdict.ABSENT, ProbeVerdictCache.read(file, id))
            assertFalse(ProbeVerdictCache.write(file, id, AccelerationVerdict.AVAILABLE))
            ProbeVerdictCache.clear(file)
            assertNull(ProbeVerdictCache.read(file, id))
        } finally {
            file.delete()
        }
    }
}
