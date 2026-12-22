package com.looker.droidify.github

import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.Locale

/**
 * Reads signer certificate SHA-256 digests from an APK Signing Block (Signature Scheme v2/v3)
 * using [RangeReader], without downloading the whole APK.
 *
 * Returns an empty list for v1-only, unsigned, malformed, or unreadable APKs; never throws
 * except on coroutine cancellation.
 */
object ApkSigningBlockReader {

    private const val FOOTER_SIZE = 24
    private const val MAX_BLOCK_BYTES = 8L * 1024 * 1024

    private val SIG_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
    internal const val ID_V2 = 0x7109871aL
    internal const val ID_V3 = 0xf05368c0L

    /**
     * Lowercase SHA-256 hex digests of every signer certificate declared in the APK's
     * v2 (`0x7109871a`) and v3 (`0xf05368c0`) signing block records, deduplicated in order.
     */
    suspend fun readSignerHashes(reader: RangeReader): List<String> = try {
        val location = ApkManifestReader.locateCentralDirectory(reader)
        readSignerHashes(reader, location)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    internal suspend fun readSignerHashes(
        reader: RangeReader,
        location: ApkManifestReader.CentralDirectoryLocation,
    ): List<String> = try {
        val cdOffset = location.offset
        if (cdOffset < FOOTER_SIZE) return emptyList()

        val footerOffset = cdOffset - FOOTER_SIZE
        val footer = readWindow(reader, location, footerOffset, FOOTER_SIZE) ?: return emptyList()
        if (!footer.copyOfRange(8, FOOTER_SIZE).contentEquals(SIG_BLOCK_MAGIC)) {
            return emptyList()
        }

        // Bound blockSize before any arithmetic so a malformed uint64 cannot wrap past Long.MAX_VALUE.
        val blockSize = u64(footer, 0L)
        if (blockSize < 25L || blockSize > MAX_BLOCK_BYTES) return emptyList()

        val pairsLen = blockSize - FOOTER_SIZE
        val blockStart = cdOffset - blockSize - 8L
        if (blockStart < 0L) return emptyList()

        val blockHeadLen = (blockSize - 16L).toInt()
        val blockHead = readWindow(reader, location, blockStart, blockHeadLen) ?: return emptyList()
        val leadingSize = u64(blockHead, 0L)
        if (leadingSize != blockSize) return emptyList()

        val pairsBytes = blockHead.copyOfRange(8, 8 + pairsLen.toInt())
        val digest = MessageDigest.getInstance("SHA-256")
        val hashes = LinkedHashSet<String>()
        forEachIdValuePair(pairsBytes) { id, value ->
            if (id == ID_V2 || id == ID_V3) {
                parseSignerCertificates(value).forEach { cert ->
                    digest.reset()
                    hashes += digest.digest(cert).toLowerHex()
                }
            }
        }
        hashes.toList()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private suspend fun readWindow(
        reader: RangeReader,
        location: ApkManifestReader.CentralDirectoryLocation,
        offset: Long,
        length: Int,
    ): ByteArray? {
        if (offset < 0L || length < 0 || offset + length > reader.size) return null
        val tailEnd = location.tailOffset + location.tail.size
        if (offset >= location.tailOffset && offset + length <= tailEnd) {
            val start = (offset - location.tailOffset).toInt()
            return location.tail.copyOfRange(start, start + length)
        }
        val bytes = reader.read(offset, length)
        return if (bytes.size == length) bytes else null
    }

    private fun forEachIdValuePair(pairs: ByteArray, action: (id: Long, value: ByteArray) -> Unit) {
        var pos = 0L
        val end = pairs.size.toLong()
        while (pos + 12L <= end) {
            val pairLen = u64(pairs, pos)
            if (pairLen < 4L || pairLen > end || pos + 8L + pairLen > end) return
            val id = u32(pairs, pos + 8L)
            val value = pairs.copyOfRange((pos + 12L).toInt(), (pos + 8L + pairLen).toInt())
            action(id, value)
            pos += 8L + pairLen
        }
    }

    private fun parseSignerCertificates(blockValue: ByteArray): List<ByteArray> {
        if (blockValue.size < 4) return emptyList()
        val signersLen = u32(blockValue, 0L)
        if (4L + signersLen > blockValue.size) return emptyList()
        val signers = blockValue.copyOfRange(4, (4L + signersLen).toInt())
        val certs = mutableListOf<ByteArray>()
        forEachLengthPrefixed(signers) { signer ->
            if (signer.size >= 4) {
                val signedDataLen = u32(signer, 0L)
                if (4L + signedDataLen <= signer.size) {
                    val signedData = signer.copyOfRange(4, (4L + signedDataLen).toInt())
                    certs += parseCertificatesFromSignedData(signedData)
                }
            }
        }
        return certs
    }

    private fun parseCertificatesFromSignedData(signedData: ByteArray): List<ByteArray> {
        if (signedData.size < 4) return emptyList()
        val digestsLen = u32(signedData, 0L)
        val certsSeqStart = 4L + digestsLen
        if (certsSeqStart + 4L > signedData.size) return emptyList()
        val certsSeqLen = u32(signedData, certsSeqStart)
        val certsStart = certsSeqStart + 4L
        if (certsStart + certsSeqLen > signedData.size) return emptyList()
        val certs = mutableListOf<ByteArray>()
        val certsRange = signedData.copyOfRange(certsStart.toInt(), (certsStart + certsSeqLen).toInt())
        forEachLengthPrefixed(certsRange) { certs += it }
        return certs
    }

    private fun forEachLengthPrefixed(bytes: ByteArray, action: (ByteArray) -> Unit) {
        var pos = 0L
        val end = bytes.size.toLong()
        while (pos + 4L <= end) {
            val len = u32(bytes, pos)
            if (pos + 4L + len > end) return
            action(bytes.copyOfRange((pos + 4L).toInt(), (pos + 4L + len).toInt()))
            pos += 4L + len
        }
    }

    private fun u32(bytes: ByteArray, offset: Long): Long {
        val i = offset.toInt()
        return (bytes[i].toLong() and 0xFFL) or
            ((bytes[i + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[i + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[i + 3].toLong() and 0xFFL) shl 24)
    }

    private fun u64(bytes: ByteArray, offset: Long): Long {
        val i = offset.toInt()
        var value = 0L
        for (k in 0 until 8) {
            value = value or ((bytes[i + k].toLong() and 0xFFL) shl (8 * k))
        }
        return value
    }

    private fun ByteArray.toLowerHex(): String =
        joinToString(separator = "") { "%02x".format(Locale.US, it.toInt() and 0xFF) }
}