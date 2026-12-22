package com.looker.droidify.github

import com.looker.droidify.assets
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApkSigningBlockReaderTest {

    private class InMemoryRangeReader(private val bytes: ByteArray) : RangeReader {
        override val size: Long = bytes.size.toLong()

        override suspend fun read(offset: Long, length: Int): ByteArray =
            bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun lengthPrefixed(payload: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    private fun schemeBlock(vararg certs: ByteArray): ByteArray {
        val digests = lengthPrefixed(ByteArray(0))
        val certList = ByteArrayOutputStream().apply {
            certs.forEach { write(lengthPrefixed(it)) }
        }.toByteArray()
        val signedData = lengthPrefixed(digests + lengthPrefixed(certList))
        val signer = lengthPrefixed(signedData + lengthPrefixed(ByteArray(0)) + lengthPrefixed(ByteArray(0)))
        return lengthPrefixed(signer)
    }

    private fun buildSyntheticApk(pairs: List<Pair<Long, ByteArray>>, leadingSizeOverride: Long? = null): ByteArray {
        val payload = ByteArray(128) { 0x41 }
        val pairsOut = ByteArrayOutputStream()
        for ((id, value) in pairs) {
            val pairLen = 4L + value.size
            val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            header.putLong(pairLen)
            header.putInt(id.toInt())
            pairsOut.write(header.array())
            pairsOut.write(value)
        }
        val pairsBytes = pairsOut.toByteArray()
        val sigBlock = if (pairs.isNotEmpty()) {
            val blockSize = pairsBytes.size.toLong() + 24L
            val leading = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(leadingSizeOverride ?: blockSize).array()
            val footer = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(blockSize)
                .put("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
                .array()
            leading + pairsBytes + footer
        } else {
            ByteArray(0)
        }
        val cdOffset = payload.size + sigBlock.size
        val cd = ByteArray(0)
        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x06054b50)
            putShort(0)
            putShort(0)
            putShort(0)
            putShort(0)
            putInt(cd.size)
            putInt(cdOffset)
            putShort(0)
        }.array()
        return payload + sigBlock + cd + eocd
    }

    @Test
    fun `reads sha256 digest from synthetic v2 signing block`() = runTest {
        val fakeCert = byteArrayOf(0x30, 0x05, 0x01, 0x02, 0x03, 0x04, 0x05)
        val apk = buildSyntheticApk(listOf(ApkSigningBlockReader.ID_V2 to schemeBlock(fakeCert)))

        val hashes = ApkSigningBlockReader.readSignerHashes(InMemoryRangeReader(apk))

        assertEquals(listOf(sha256Hex(fakeCert)), hashes)
    }

    @Test
    fun `reads sha256 digest from synthetic v3 signing block`() = runTest {
        val fakeCert = byteArrayOf(0x30, 0x06, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f)
        val apk = buildSyntheticApk(listOf(ApkSigningBlockReader.ID_V3 to schemeBlock(fakeCert)))

        val hashes = ApkSigningBlockReader.readSignerHashes(InMemoryRangeReader(apk))

        assertEquals(listOf(sha256Hex(fakeCert)), hashes)
    }

    @Test
    fun `deduplicates identical signer across v2 and v3 and preserves distinct signers`() = runTest {
        val certV2 = byteArrayOf(1, 2, 3, 4)
        val certV3 = byteArrayOf(5, 6, 7, 8)
        val apk = buildSyntheticApk(
            listOf(
                0x42726577L to ByteArray(16),
                ApkSigningBlockReader.ID_V2 to schemeBlock(certV2),
                ApkSigningBlockReader.ID_V3 to schemeBlock(certV2, certV3),
            ),
        )

        val hashes = ApkSigningBlockReader.readSignerHashes(InMemoryRangeReader(apk))

        assertEquals(listOf(sha256Hex(certV2), sha256Hex(certV3)), hashes)
    }

    @Test
    fun `returns empty list for v1-only zip without signing block`() = runTest {
        val apk = buildSyntheticApk(emptyList())

        val hashes = ApkSigningBlockReader.readSignerHashes(InMemoryRangeReader(apk))

        assertTrue(hashes.isEmpty())
    }

    @Test
    fun `returns empty list when leading size does not match footer`() = runTest {
        val fakeCert = byteArrayOf(1, 2, 3)
        val apk = buildSyntheticApk(
            pairs = listOf(ApkSigningBlockReader.ID_V2 to schemeBlock(fakeCert)),
            leadingSizeOverride = 999L,
        )

        val hashes = ApkSigningBlockReader.readSignerHashes(InMemoryRangeReader(apk))

        assertTrue(hashes.isEmpty())
    }

    @Test
    fun `returns empty list for non-zip garbage without throwing`() = runTest {
        val hashes = ApkSigningBlockReader.readSignerHashes(InMemoryRangeReader(ByteArray(256) { 9 }))

        assertTrue(hashes.isEmpty())
    }

    @Test
    fun `reads real signer hash from tuner_158 apk fixture`() = runTest {
        val apk = assets("github/tuner_158.apk")!!.readBytes()

        val hashes = ApkSigningBlockReader.readSignerHashes(InMemoryRangeReader(apk))

        // Verified independently via keytool -printcert on META-INF/16542A4A.RSA
        assertEquals(
            listOf("f551947f71f12769fe27db76d39f919ab3e93477cfee4a0aac80d0fd9e606f22"),
            hashes,
        )
    }
}