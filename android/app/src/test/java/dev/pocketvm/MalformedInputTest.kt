package dev.pocketvm

import dev.pocketvm.runtime.vnc.ByteArrayReader
import dev.pocketvm.runtime.vnc.FrameBuffer
import dev.pocketvm.runtime.vnc.Rect
import dev.pocketvm.runtime.vnc.Rfb
import dev.pocketvm.runtime.vnc.RfbDecoders
import dev.pocketvm.runtime.vnc.RfbException
import dev.pocketvm.storage.SnapshotMeta
import dev.pocketvm.storage.SnapshotMetaCodec
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** 畸形样本：每个拒绝点配一个样本（借 iDroid v0.11 畸形输入纪律）。 */
class MalformedInputTest {

    private fun u32(v: Int): ByteArray = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte(),
    )

    @Test
    fun `zrle oversized length rejected before allocation`() {
        val decoders = RfbDecoders()
        val fb = FrameBuffer(64, 64)
        // 声明 1GiB 压缩数据：限幅拒绝，不分配。
        assertThrows(RfbException::class.java) {
            decoders.decode(
                ByteArrayReader(u32(1024 * 1024 * 1024)),
                fb, Rect(0, 0, 64, 64), Rfb.ENCODING_ZRLE,
            )
        }
        decoders.close()
    }

    @Test
    fun `zrle negative length rejected`() {
        val decoders = RfbDecoders()
        assertThrows(RfbException::class.java) {
            decoders.decode(
                ByteArrayReader(u32(-1)),
                FrameBuffer(8, 8), Rect(0, 0, 8, 8), Rfb.ENCODING_ZRLE,
            )
        }
        decoders.close()
    }

    @Test
    fun `oversized rect rejected`() {
        val decoders = RfbDecoders()
        assertThrows(RfbException::class.java) {
            decoders.decode(
                ByteArrayReader(ByteArray(0)),
                FrameBuffer(8, 8), Rect(0, 0, 65535, 8), Rfb.ENCODING_RAW,
            )
        }
        decoders.close()
    }

    private fun meta(
        id: String = "20261220-010203-ab12",
        tag: String = "pvm-20261220-010203-ab12",
        vars: Long = 1024,
        created: Long = 1_700_000_000_000,
    ) = SnapshotMeta(
        id = id, label = "x", createdAtEpochMs = created,
        diskTag = tag, varsBytes = vars, tpmIncluded = false,
    )

    @Test
    fun `snapshot meta path traversal rejected`() {
        assertNull(SnapshotMetaCodec.decode(SnapshotMetaCodec.encode(meta(id = "../evil"))))
        assertNull(SnapshotMetaCodec.decode(SnapshotMetaCodec.encode(meta(tag = "a/b"))))
        assertNull(SnapshotMetaCodec.decode(SnapshotMetaCodec.encode(meta(id = ""))))
    }

    @Test
    fun `snapshot meta negative sizes rejected, valid accepted`() {
        assertNull(SnapshotMetaCodec.decode(SnapshotMetaCodec.encode(meta(vars = -1))))
        assertNull(SnapshotMetaCodec.decode(SnapshotMetaCodec.encode(meta(created = 0))))
        assertNotNull(SnapshotMetaCodec.decode(SnapshotMetaCodec.encode(meta())))
    }
}
