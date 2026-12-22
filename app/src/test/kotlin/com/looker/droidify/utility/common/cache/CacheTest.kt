package com.looker.droidify.utility.common.cache

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.looker.droidify.utility.common.extension.contentUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

@RunWith(RobolectricTestRunner::class)
class CacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun file(dir: File, name: String, bytes: Int, modified: Long) = File(dir, name).apply {
        writeBytes(ByteArray(bytes))
        setLastModified(modified)
    }

    @Test
    fun `resolveInDir rejects empty dot dotdot and path separators`() {
        val dir = tempFolder.newFolder("cache")
        val invalidNames = listOf("", ".", "..", "../secret", "a/b", "a\\b", "/abs")
        for (name in invalidNames) {
            assertThrows(IllegalArgumentException::class.java) {
                Cache.resolveInDir(dir, name)
            }
        }
        val valid = Cache.resolveInDir(dir, "app_123.apk")
        assertEquals(File(dir, "app_123.apk"), valid)
    }

    @Test
    fun `getReleaseFile and getIndexFile reject path traversal`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val invalidNames = listOf("", ".", "..", "../escape", "sub/file", "sub\\file")
        for (name in invalidNames) {
            assertThrows(IllegalArgumentException::class.java) {
                Cache.getReleaseFile(context, name)
            }
            assertThrows(IllegalArgumentException::class.java) {
                Cache.getIndexFile(context, name)
            }
        }

        val releaseFile = Cache.getReleaseFile(context, "app.apk")
        assertEquals("releases", releaseFile.parentFile?.name)
        val indexFile = Cache.getIndexFile(context, "repo_1_index-v2.json")
        assertEquals("index", indexFile.parentFile?.name)
    }

    @Test
    fun `trimToSize removes oldest files first until within cap`() {
        val dir = tempFolder.newFolder("trim")
        file(dir, "old", 400, modified = 1_000)
        file(dir, "middle", 400, modified = 2_000)
        file(dir, "new", 400, modified = 3_000)

        Cache.trimToSize(dir, maxBytes = 800)

        assertEquals(setOf("middle", "new"), dir.list().orEmpty().toSet())
    }

    @Test
    fun `trimToSize leaves directory untouched when already under cap`() {
        val dir = tempFolder.newFolder("under_cap")
        file(dir, "a", 100, modified = 1_000)
        file(dir, "b", 100, modified = 2_000)

        Cache.trimToSize(dir, maxBytes = 1_000)

        assertEquals(2, dir.list().orEmpty().size)
    }

    @Test
    fun `trimToSize keeps newest file even if it alone exceeds cap`() {
        val dir = tempFolder.newFolder("newest")
        file(dir, "old", 100, modified = 1_000)
        file(dir, "huge", 5_000, modified = 2_000)

        Cache.trimToSize(dir, maxBytes = 1_000)

        assertEquals(listOf("huge"), dir.list().orEmpty().toList())
    }

    @Test
    fun `trimToSize counts and deletes nested files`() {
        val dir = tempFolder.newFolder("nested_root")
        val nested = File(dir, "nested").apply { mkdirs() }
        file(nested, "old", 600, modified = 1_000)
        file(dir, "new", 600, modified = 2_000)

        Cache.trimToSize(dir, maxBytes = 700)

        assertFalse(File(nested, "old").exists())
        assertTrue(File(dir, "new").exists())
    }

    @Test
    fun `cleanup preserves index dir and enforces size cap and unknown age`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val indexFile = Cache.getIndexFile(context, "repo_1_index-v2.json").apply {
            writeBytes(ByteArray(256))
            setLastModified(1_000L)
        }
        val oldRelease = Cache.getReleaseFile(context, "old.apk").apply {
            writeBytes(ByteArray(500))
            setLastModified(1_000L)
        }
        val newRelease = Cache.getReleaseFile(context, "new.apk").apply {
            writeBytes(ByteArray(500))
            setLastModified(System.currentTimeMillis())
        }
        val oldUnknown = File(context.cacheDir, "stale_temp").apply {
            writeBytes(ByteArray(64))
            setLastModified(System.currentTimeMillis() - 2.hours.inWholeMilliseconds)
        }
        val freshUnknown = File(context.cacheDir, "active_temp").apply {
            writeBytes(ByteArray(64))
            setLastModified(System.currentTimeMillis())
        }

        Cache.cleanup(
            context,
            Cache.Limit("index", Duration.INFINITE, 1024L),
            Cache.Limit("releases", Duration.INFINITE, 600L),
        )

        assertTrue(indexFile.exists())
        assertFalse(oldRelease.exists())
        assertTrue(newRelease.exists())
        assertFalse(oldUnknown.exists())
        assertTrue(freshUnknown.exists())
    }

    @Test
    fun `provider rejects traversal uri and accepts release contentUri`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val provider = Robolectric.setupContentProvider(Cache.Provider::class.java)
        val releaseFile = Cache.getReleaseFile(context, "sample.apk").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }

        val validUri = releaseFile.contentUri(context)
        assertEquals("application/vnd.android.package-archive", provider.getType(validUri))

        val traversalUri = Uri.Builder()
            .scheme("content")
            .authority(Cache.Provider.AUTHORITY)
            .path("/releases/../index/repo_1")
            .build()
        assertThrows(SecurityException::class.java) {
            provider.getType(traversalUri)
        }
    }
}