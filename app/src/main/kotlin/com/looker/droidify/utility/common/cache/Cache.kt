package com.looker.droidify.utility.common.cache

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import com.looker.droidify.BuildConfig
import com.looker.droidify.utility.common.extension.contentUri
import com.looker.droidify.utility.common.sdkAbove
import java.io.File
import java.util.UUID
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object Cache {

    private const val RELEASE_DIR = "releases"
    private const val PARTIAL_DIR = "partial"
    private const val IMAGES_DIR = "images"
    private const val INDEX_DIR = "index"
    private const val TEMP_DIR = "temporary"

    private const val INDEX_MAX_BYTES = 1L shl 30
    private const val RELEASE_MAX_BYTES = 1L shl 30
    private const val PARTIAL_MAX_BYTES = 1L shl 29
    private const val TEMP_MAX_BYTES = 1L shl 28

    /** A file of the cache that belongs to no directory above is left alone until it is this old. */
    private val UNKNOWN_MIN_AGE = 1.hours

    private fun ensureCacheDir(context: Context, name: String): File {
        val dir = File(context.cacheDir, name)
        if (!dir.isDirectory) {
            dir.mkdirs()
            if (!dir.isDirectory) throw RuntimeException("Failed to create cache dir: ${dir.path}")
        }
        return dir
    }

    internal fun resolveInDir(dir: File, name: String): File {
        require(
            name.isNotEmpty() &&
                name != "." &&
                name != ".." &&
                !name.contains('/') &&
                !name.contains('\\'),
        ) { "Invalid cache file name: $name" }
        return File(dir, name)
    }

    private fun applyOrMode(file: File, mode: Int) {
        // Only take first 12 significant digits
        val oldMode = Os.stat(file.path).st_mode and 0b111111111111
        // Merge old permission and new permission
        val newMode = oldMode or mode
        if (newMode != oldMode) {
            Os.chmod(file.path, newMode)
        }
    }

    fun getEmptySpace(context: Context): Long {
        val dir = context.cacheDir
        return min(dir.usableSpace, dir.freeSpace)
    }

    fun getImagesDir(context: Context): File {
        return ensureCacheDir(context, IMAGES_DIR)
    }

    fun getIndexFile(context: Context, indexName: String): File {
        return resolveInDir(ensureCacheDir(context, INDEX_DIR), indexName)
    }

    fun getPartialReleaseFile(context: Context, cacheFileName: String): File {
        return resolveInDir(ensureCacheDir(context, PARTIAL_DIR), cacheFileName)
    }

    fun getReleaseFile(context: Context, cacheFileName: String): File {
        return resolveInDir(ensureCacheDir(context, RELEASE_DIR), cacheFileName).apply {
            sdkAbove(Build.VERSION_CODES.N) {
                try {
                    // Make readable for package installer
                    val cacheDir = context.cacheDir.parentFile?.parentFile
                    if (cacheDir != null) {
                        generateSequence(this) { it.parentFile }.takeWhile { it != null && it != cacheDir }.forEach {
                            when {
                                it.isDirectory -> applyOrMode(it, 0b001001001)
                                it.isFile -> applyOrMode(it, 0b100100100)
                            }
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    fun getReleaseUri(context: Context, cacheFileName: String): Uri =
        getReleaseFile(context, cacheFileName).contentUri(context)

    fun getTemporaryFile(context: Context): File {
        return File(ensureCacheDir(context, TEMP_DIR), UUID.randomUUID().toString())
    }

    internal class Limit(
        val name: String,
        val maxAge: Duration,
        val maxBytes: Long = Long.MAX_VALUE,
    )

    suspend fun cleanup(context: Context) = withContext(Dispatchers.IO) {
        cleanupSync(context)
    }

    internal fun cleanupSync(context: Context) {
        cleanup(
            context,
            Limit(IMAGES_DIR, 7.days),
            Limit(INDEX_DIR, Duration.INFINITE, INDEX_MAX_BYTES),
            Limit(PARTIAL_DIR, 1.days, PARTIAL_MAX_BYTES),
            Limit(RELEASE_DIR, 1.days, RELEASE_MAX_BYTES),
            Limit(TEMP_DIR, 1.hours, TEMP_MAX_BYTES),
        )
    }

    internal fun cleanup(context: Context, vararg limits: Limit) {
        val knownNames = limits.asSequence().map { it.name }.toSet()
        val now = System.currentTimeMillis()
        val files = context.cacheDir.listFiles().orEmpty()
        files.asSequence()
            .filter { it.name !in knownNames && now - it.lastModified() > UNKNOWN_MIN_AGE.inWholeMilliseconds }
            .forEach {
                if (it.isDirectory) {
                    cleanupDir(it, Duration.ZERO)
                    it.delete()
                } else {
                    it.delete()
                }
            }
        limits.forEach { limit ->
            val file = File(context.cacheDir, limit.name)
            if (file.exists()) {
                if (file.isDirectory) {
                    cleanupDir(file, limit.maxAge)
                    trimToSize(file, limit.maxBytes)
                } else {
                    file.delete()
                }
            }
        }
    }

    /**
     * Deletes the oldest files under [dir], by last change, until what is left fits in [maxBytes].
     * The newest file always stays: it is the one being worked on, an APK about to be installed.
     */
    internal fun trimToSize(dir: File, maxBytes: Long) {
        val files = dir.walkTopDown().filter { it.isFile }.sortedBy { it.lastModified() }.toList()
        var total = files.sumOf { it.length() }
        for (file in files.dropLast(1)) {
            if (total <= maxBytes) return
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    private fun cleanupDir(dir: File, duration: Duration) {
        if (!duration.isFinite()) return
        dir.listFiles()?.forEach {
            val older = duration <= Duration.ZERO || run {
                val olderThan = System.currentTimeMillis() / 1000L - duration.inWholeSeconds
                try {
                    val stat = Os.lstat(it.path)
                    stat.st_atime < olderThan
                } catch (e: Exception) {
                    false
                }
            }
            if (older) {
                if (it.isDirectory) {
                    cleanupDir(it, duration)
                    if (it.isDirectory) {
                        it.delete()
                    }
                } else {
                    it.delete()
                }
            }
        }
    }

    class Provider : ContentProvider() {
        companion object {
            const val AUTHORITY = "${BuildConfig.APPLICATION_ID}.provider.cache"
            private val defaultColumns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        }

        private fun getFileAndTypeForUri(uri: Uri): Pair<File, String> {
            if (uri.pathSegments?.firstOrNull() != RELEASE_DIR) throw SecurityException()
            val cacheDir = context?.cacheDir ?: throw SecurityException()
            val path = uri.path ?: throw SecurityException()
            val file = runCatching { File(cacheDir, path).canonicalFile }.getOrNull()
                ?: throw SecurityException()
            val releasesDir = runCatching { File(cacheDir, RELEASE_DIR).canonicalFile }.getOrNull()
                ?: throw SecurityException()
            if (file.parentFile != releasesDir) throw SecurityException()
            return Pair(file, "application/vnd.android.package-archive")
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val file = getFileAndTypeForUri(uri).first
            val columns = (projection ?: defaultColumns).mapNotNull {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> Pair(it, file.name)
                    OpenableColumns.SIZE -> Pair(it, file.length())
                    else -> null
                }
            }.unzip()
            return MatrixCursor(columns.first.toTypedArray()).apply {
                addRow(
                    columns.second.toTypedArray(),
                )
            }
        }

        override fun getType(uri: Uri): String = getFileAndTypeForUri(uri).second

        private val unsupported: Nothing
            get() = throw UnsupportedOperationException()

        override fun insert(uri: Uri, contentValues: ContentValues?): Uri = unsupported
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            unsupported

        override fun update(
            uri: Uri,
            contentValues: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = unsupported

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val openMode = when (mode) {
                "r" -> ParcelFileDescriptor.MODE_READ_ONLY
                "w", "wt" ->
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE

                "wa" ->
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_APPEND

                "rw" -> ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
                "rwt" ->
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE

                else -> throw IllegalArgumentException()
            }
            val file = getFileAndTypeForUri(uri).first
            return ParcelFileDescriptor.open(file, openMode)
        }
    }
}
