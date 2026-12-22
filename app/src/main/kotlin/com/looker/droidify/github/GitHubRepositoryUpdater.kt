package com.looker.droidify.github

import android.content.Context
import android.util.Log
import com.looker.droidify.index.RepositoryUpdater
import com.looker.droidify.index.RepositoryUpdater.ErrorType
import com.looker.droidify.index.RepositoryUpdater.Stage
import com.looker.droidify.index.RepositoryUpdater.UpdateException
import com.looker.droidify.model.Repository
import com.looker.droidify.network.Downloader
import com.looker.droidify.network.NetworkResponse
import com.looker.droidify.network.header.addIfNotBlank
import com.looker.droidify.network.header.inRange
import com.looker.droidify.sync.JsonParser
import com.looker.droidify.utility.common.SdkCheck
import com.looker.droidify.utility.common.cache.Cache
import com.looker.droidify.utility.common.result.Result
import com.looker.droidify.utility.extension.android.Android
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date

/**
 * Syncs an external forge repository (GitHub, GitLab, Codeberg, Gitea/Forgejo; see
 * [Repository.externalForge]) from its releases REST API.
 */
object GitHubRepositoryUpdater {

    private const val TAG = "GitHubRepositoryUpdater"

    private const val PROBE_CACHE_DIR = "github"
    private const val ICON_RETRY_INTERVAL_MILLIS = 7L * 24 * 60 * 60 * 1000 // 7 days
    private const val MAX_ICON_LAYER_BYTES = 2L * 1024 * 1024
    private const val HEAD_TIMEOUT_MILLIS = 10_000

    private val CONTENT_RANGE_TOTAL_REGEX = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

    private val probeCacheSerializer = MapSerializer(String.serializer(), ApkManifest.serializer())
    private val iconCacheSerializer =
        MapSerializer(String.serializer(), GitHubIconCacheEntry.serializer())

    suspend fun update(
        context: Context,
        downloader: Downloader,
        repository: Repository,
        unstable: Boolean,
        callback: (Stage, Long, Long?) -> Unit,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val forge = repository.externalForge
            ?: return@withContext Result.Error(
                UpdateException(ErrorType.VALIDATION, "Not an external forge repository address"),
            )
        try {
            callback(Stage.DOWNLOAD, 0, null)
            // Never send repository credentials to third-party forge APIs
            val releasesResponse = getApi(
                context = context,
                downloader = downloader,
                forge = forge,
                url = ExternalForgeApi.releasesUrl(forge),
                // Sync fully once if the app icons were never resolved for this repository
                entityTag = if (iconCacheFile(context, repository.id).exists()) repository.entityTag else "",
            ) ?: return@withContext Result.Success(false)

            val info: GitHubRepoInfo? = try {
                getApi(context, downloader, forge, ExternalForgeApi.repoInfoUrl(forge), "")
                    ?.let { ExternalForgeApi.parseRepoInfo(forge, it.body) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not get details of ${forge.fullPath}", e)
                null
            }
            val rawReleases = ExternalForgeApi.parseReleases(forge, releasesResponse.body, info?.projectId)
            val repoInfo = GitHubRepoInfo(
                name = info?.name?.ifBlank { null } ?: forge.repo,
                description = info?.description,
                htmlUrl = info?.htmlUrl?.ifBlank { null } ?: forge.canonicalUrl,
                owner = GitHubOwner(info?.owner?.login?.ifBlank { null } ?: forge.owner),
                defaultBranch = info?.defaultBranch?.ifBlank { null } ?: "main",
                avatarUrl = info?.avatarUrl.orEmpty().ifBlank { forge.avatarUrl },
                projectId = info?.projectId,
            )

            val deviceAbis = Android.platforms.toList()
            val candidateAssets = GitHubReleaseMapper.assetsToProbe(rawReleases, deviceAbis)
            val resolvedAssetMap = mutableMapOf<String, GitHubAsset>()
            val cacheFile = probeCacheFile(context, repository.id)
            val cache = readProbeCache(cacheFile)
            val probed = mutableMapOf<String, ApkManifest>()
            var failures = 0
            candidateAssets.forEachIndexed { index, asset ->
                callback(Stage.PROCESS, index.toLong(), candidateAssets.size.toLong())
                val resolvedAsset = if (asset.size > 0L) {
                    asset
                } else {
                    val probedSize = probeContentLength(downloader, asset.downloadUrl) ?: 0L
                    if (probedSize > 0L) asset.copy(size = probedSize) else asset
                }
                resolvedAssetMap[asset.downloadUrl] = resolvedAsset
                val key = resolvedAsset.cacheKey
                val manifest = cache[key] ?: try {
                    if (resolvedAsset.size <= 0L) {
                        throw ApkProbeException("Unknown APK size for ${resolvedAsset.name}")
                    }
                    val reader = HttpRangeReader(context, downloader, resolvedAsset)
                    val parsed = ApkManifestReader.read(reader)
                    val signerSha256 = ApkSigningBlockReader.readSignerHashes(reader).firstOrNull().orEmpty()
                    parsed.copy(signerSha256 = signerSha256)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    Log.w(TAG, "Could not read manifest of ${resolvedAsset.name}", e)
                    null
                }
                if (manifest != null) probed[key] = manifest
            }
            if (candidateAssets.isNotEmpty() && probed.isEmpty()) {
                throw UpdateException(
                    ErrorType.PARSING,
                    "Could not read any APK of ${forge.fullPath}",
                )
            }
            writeProbeCache(cacheFile, probed)

            val releases = if (resolvedAssetMap.isEmpty()) {
                rawReleases
            } else {
                rawReleases.map { release ->
                    release.copy(
                        assets = release.assets.map { asset ->
                            resolvedAssetMap[asset.downloadUrl] ?: asset
                        },
                    )
                }
            }

            // Resolve real app icons: 1. Adaptive icon from tree -> 2. Raster from tree -> 3. APK icon -> avatar fallback
            val treeIconUrl = resolveTreeIcon(
                context = context,
                downloader = downloader,
                repositoryId = repository.id,
                forge = forge,
                defaultBranch = repoInfo.defaultBranch,
            )

            val iconCacheFile = iconCacheFile(context, repository.id)
            val iconCache = readIconCache(iconCacheFile).toMutableMap()
            val resolvedIcons = mutableMapOf<String, String>()
            val byPackage = probed.values.map { it.packageName }.distinct()
            val stable = GitHubReleaseMapper.stableReleases(releases)
            val now = System.currentTimeMillis()

            for (packageName in byPackage) {
                val cacheKey = "${repository.id}_$packageName"
                if (!treeIconUrl.isNullOrBlank()) {
                    resolvedIcons[packageName] = treeIconUrl
                    if (treeIconUrl.startsWith("file://")) {
                        iconCache[cacheKey] = GitHubIconCacheEntry(iconUri = treeIconUrl, timestamp = now)
                    }
                    continue
                }

                val cached = iconCache[cacheKey]

                val shouldResolve = if (cached == null) {
                    true
                } else if (cached.iconUri != "none") {
                    val localPath = cached.iconUri.removePrefix("file://")
                    if (File(localPath).exists()) {
                        resolvedIcons[packageName] = cached.iconUri
                        false
                    } else {
                        true
                    }
                } else {
                    val elapsed = now - cached.timestamp
                    elapsed >= ICON_RETRY_INTERVAL_MILLIS
                }

                if (shouldResolve) {
                    val newestAsset = stable
                        .flatMap { it.assets }
                        .firstOrNull { probed[it.cacheKey]?.packageName == packageName }

                    if (newestAsset != null) {
                        resolveAndStoreApkIcon(
                            context = context,
                            downloader = downloader,
                            repositoryId = repository.id,
                            packageName = packageName,
                            cacheKey = cacheKey,
                            asset = newestAsset,
                            manifest = probed[newestAsset.cacheKey]!!,
                            iconCache = iconCache,
                            resolvedIcons = resolvedIcons,
                        )
                    }
                }
            }
            writeIconCache(context, repository.id, iconCacheFile, iconCache)

            val products = GitHubReleaseMapper.map(
                repositoryId = repository.id,
                repo = repoInfo,
                releases = releases,
                deviceAbis = deviceAbis,
                icons = resolvedIcons,
                forge = forge,
            ) { asset -> probed[asset.cacheKey] }

            callback(Stage.COMMIT, 0, null)
            val changedRepository = repository.update(
                mirrors = emptyList(),
                name = repoInfo.name.replaceFirstChar { it.uppercaseChar() },
                description = repoInfo.description ?: repository.description,
                version = -1,
                lastModified = "",
                // Retry the failed APKs on next sync instead of getting "not modified"
                entityTag = if (failures == 0) releasesResponse.entityTag else "",
                timestamp = products.maxOfOrNull { it.updated } ?: repository.timestamp,
            )
            RepositoryUpdater.commitProducts(context, changedRepository, products, unstable)
            Result.Success(true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            Result.Error(e)
        } catch (e: Exception) {
            Result.Error(
                UpdateException(
                    ErrorType.PARSING,
                    "Error reading ${forge.kind.label} releases of ${forge.fullPath}",
                    e,
                ),
            )
        }
    }

    private suspend fun resolveTreeIcon(
        context: Context,
        downloader: Downloader,
        repositoryId: Long,
        forge: ExternalForge,
        defaultBranch: String,
    ): String? {
        val cacheFile = treeCacheFile(context, repositoryId)
        val cached = readTreeCache(cacheFile)
        val cachedLocalExists = cached?.iconUrl?.let { uri ->
            !uri.startsWith("file://") || File(uri.removePrefix("file://")).exists()
        } ?: false
        val etagToSend = if (cached != null && cachedLocalExists && iconCacheFile(context, repositoryId).exists()) {
            cached.entityTag
        } else {
            ""
        }
        val branch = defaultBranch.ifBlank { "main" }
        return try {
            val treeFetch = fetchTreePaths(context, downloader, forge, branch, etagToSend)
            if (treeFetch == null) {
                return if (cachedLocalExists) cached?.iconUrl else null
            }
            val paths = treeFetch.paths
            val adaptiveResult = if (SdkCheck.isOreo && paths.isNotEmpty()) {
                AdaptiveIconComposer(
                    readFile = { path ->
                        downloadRawBytes(
                            context = context,
                            downloader = downloader,
                            url = ExternalForgeApi.rawFileUrl(forge, branch, path),
                            maxBytes = MAX_ICON_LAYER_BYTES,
                        )?.toString(Charsets.UTF_8)
                    },
                    readBytes = { path ->
                        downloadRawBytes(
                            context = context,
                            downloader = downloader,
                            url = ExternalForgeApi.rawFileUrl(forge, branch, path),
                            maxBytes = MAX_ICON_LAYER_BYTES,
                        )
                    },
                ).compose(paths)
            } else {
                AdaptiveIconResult.Unavailable
            }

            when (adaptiveResult) {
                is AdaptiveIconResult.Composed -> {
                    val uri = saveIconFile(context, repositoryId, "adaptive", "png", adaptiveResult.pngBytes)
                    writeTreeCache(cacheFile, GitHubTreeCache(entityTag = treeFetch.entityTag, iconUrl = uri))
                    uri
                }
                AdaptiveIconResult.ReadFailed -> {
                    val fallbackUrl = GitHubTreeIconResolver.findBestTreeIconPath(paths)?.let {
                        ExternalForgeApi.rawFileUrl(forge, branch, it)
                    }
                    // Clear entityTag so the next sync retries composing the adaptive icon
                    writeTreeCache(cacheFile, GitHubTreeCache(entityTag = "", iconUrl = fallbackUrl))
                    fallbackUrl
                }
                AdaptiveIconResult.Unavailable -> {
                    val chosenPath = GitHubTreeIconResolver.findBestTreeIconPath(paths)
                    val iconUrl = chosenPath?.let { ExternalForgeApi.rawFileUrl(forge, branch, it) }
                    writeTreeCache(cacheFile, GitHubTreeCache(entityTag = treeFetch.entityTag, iconUrl = iconUrl))
                    iconUrl
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not resolve repository tree icon for ${forge.fullPath}", e)
            if (cachedLocalExists) cached?.iconUrl else null
        }
    }

    private class TreeFetchResult(val entityTag: String, val paths: List<String>)

    private suspend fun fetchTreePaths(
        context: Context,
        downloader: Downloader,
        forge: ExternalForge,
        branch: String,
        entityTag: String,
    ): TreeFetchResult? = when (forge.kind) {
        ForgeKind.GITHUB -> {
            val response = getApi(
                context = context,
                downloader = downloader,
                forge = forge,
                url = ExternalForgeApi.treeUrl(forge, branch),
                entityTag = entityTag,
            ) ?: return null
            val treeResponse = JsonParser.decodeFromString(GitHubTreeResponse.serializer(), response.body)
            val paths = treeResponse.tree
                .filter { it.type.isEmpty() || it.type == "blob" }
                .map { it.path }
            TreeFetchResult(entityTag = response.entityTag, paths = paths)
        }
        ForgeKind.GITLAB -> {
            val paths = mutableListOf<String>()
            var firstEtag = ""
            for (page in 1..ExternalForgeApi.GITLAB_TREE_MAX_PAGES) {
                val response = getApi(
                    context = context,
                    downloader = downloader,
                    forge = forge,
                    url = ExternalForgeApi.treeUrl(forge, branch, page),
                    entityTag = if (page == 1) entityTag else "",
                ) ?: if (page == 1) return null else break
                if (page == 1) firstEtag = response.entityTag
                val batch = ExternalForgeApi.parseGitLabTreeEntries(response.body)
                batch.forEach { if (it.type.isEmpty() || it.type == "blob") paths += it.path }
                if (batch.size < ExternalForgeApi.GITLAB_TREE_PER_PAGE) break
            }
            TreeFetchResult(entityTag = firstEtag, paths = paths)
        }
        ForgeKind.CODEBERG, ForgeKind.GITEA -> {
            val paths = mutableListOf<String>()
            var firstEtag = ""
            var listed = 0
            for (page in 1..ExternalForgeApi.GITEA_TREE_MAX_PAGES) {
                val response = getApi(
                    context = context,
                    downloader = downloader,
                    forge = forge,
                    url = ExternalForgeApi.treeUrl(forge, branch, page),
                    entityTag = if (page == 1) entityTag else "",
                ) ?: if (page == 1) return null else break
                if (page == 1) firstEtag = response.entityTag
                val treeResponse = JsonParser.decodeFromString(GitHubTreeResponse.serializer(), response.body)
                treeResponse.tree.forEach { if (it.type.isEmpty() || it.type == "blob") paths += it.path }
                listed += treeResponse.tree.size
                val done = treeResponse.totalCount?.let { listed >= it } ?: !treeResponse.truncated
                if (done || treeResponse.tree.isEmpty()) break
            }
            TreeFetchResult(entityTag = firstEtag, paths = paths)
        }
    }

    private suspend fun resolveAndStoreApkIcon(
        context: Context,
        downloader: Downloader,
        repositoryId: Long,
        packageName: String,
        cacheKey: String,
        asset: GitHubAsset,
        manifest: ApkManifest,
        iconCache: MutableMap<String, GitHubIconCacheEntry>,
        resolvedIcons: MutableMap<String, String>,
    ) {
        val resolved = try {
            if (asset.size <= 0L) {
                null
            } else {
                ApkIconResolver.resolveIcon(
                    reader = HttpRangeReader(context, downloader, asset),
                    iconResId = manifest.iconResId,
                    roundIconResId = manifest.roundIconResId,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not resolve APK icon for ${asset.name}", e)
            null
        }

        val now = System.currentTimeMillis()
        if (resolved != null) {
            val (extension, bytes) = if (resolved.fromAdaptiveForeground) {
                AdaptiveIconCrop.cropToVisibleArea(resolved.bytes) ?: (resolved.extension to resolved.bytes)
            } else {
                resolved.extension to resolved.bytes
            }
            val uri = saveIconFile(context, repositoryId, packageName, extension, bytes)
            iconCache[cacheKey] = GitHubIconCacheEntry(iconUri = uri, timestamp = now)
            resolvedIcons[packageName] = uri
        } else {
            iconCache[cacheKey] = GitHubIconCacheEntry(iconUri = "none", timestamp = now)
        }
    }

    private fun saveIconFile(
        context: Context,
        repositoryId: Long,
        name: String,
        extension: String,
        bytes: ByteArray,
    ): String {
        val iconsDir = File(File(context.filesDir, PROBE_CACHE_DIR), "icons")
        iconsDir.mkdirs()
        val file = File(iconsDir, "${repositoryId}_${name}.$extension")
        file.writeBytes(bytes)
        return "file://${file.absolutePath}"
    }

    private class ApiResponse(val body: String, val entityTag: String)

    /**
     * GET a forge API url, returns `null` when not modified since [entityTag].
     */
    private suspend fun getApi(
        context: Context,
        downloader: Downloader,
        forge: ExternalForge,
        url: String,
        entityTag: String,
    ): ApiResponse? {
        val file = Cache.getTemporaryFile(context)
        try {
            val response = downloader.downloadToFile(
                url = url,
                target = file,
                headers = {
                    if (forge.kind == ForgeKind.GITHUB) {
                        add("Accept", ExternalForgeApi.GITHUB_ACCEPT)
                        add("X-GitHub-Api-Version", ExternalForgeApi.GITHUB_API_VERSION)
                    } else {
                        add("Accept", "application/json")
                    }
                    addIfNotBlank("If-None-Match", entityTag)
                },
            )
            return when (response) {
                is NetworkResponse.Success -> if (response.statusCode == 304) {
                    null
                } else {
                    ApiResponse(file.readText(), response.etag.orEmpty())
                }

                is NetworkResponse.Error.Http -> throw httpException(
                    context = context,
                    downloader = downloader,
                    forge = forge,
                    statusCode = response.statusCode,
                )

                is NetworkResponse.Error.ConnectionTimeout -> throw networkException(forge, response.exception)
                is NetworkResponse.Error.SocketTimeout -> throw networkException(forge, response.exception)
                is NetworkResponse.Error.IO -> throw networkException(forge, response.exception)
                is NetworkResponse.Error.Unknown -> throw networkException(forge, response.exception)
            }
        } finally {
            file.delete()
        }
    }

    private suspend fun downloadRawBytes(
        context: Context,
        downloader: Downloader,
        url: String,
        maxBytes: Long,
    ): ByteArray? {
        val file = Cache.getTemporaryFile(context)
        return try {
            val response = downloader.downloadToFile(url = url, target = file) { read, _ ->
                if (read.value > maxBytes) throw IOException("Icon layer exceeds $maxBytes bytes")
            }
            if (response is NetworkResponse.Success && response.statusCode in 200..299) {
                file.readBytes()
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            file.delete()
        }
    }

    /**
     * Probes the byte size of an asset whose release API omits file size (e.g. GitLab link assets).
     * Tries [Downloader.headCall] first so requests honor the app's proxy settings, then falls back
     * to a direct `HttpURLConnection` HEAD / 1-byte Range probe if needed.
     */
    private suspend fun probeContentLength(downloader: Downloader, url: String): Long? {
        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) {
            return null
        }
        try {
            val response = downloader.headCall(url)
            if (response is NetworkResponse.Success && response.statusCode in 200..299) {
                response.contentLength?.takeIf { it > 0L }?.let { return it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Fall through to HttpURLConnection HEAD / 1-byte Range probe
        }
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as? HttpURLConnection) ?: return null
            connection.requestMethod = "HEAD"
            connection.instanceFollowRedirects = true
            connection.connectTimeout = HEAD_TIMEOUT_MILLIS
            connection.readTimeout = HEAD_TIMEOUT_MILLIS
            connection.setRequestProperty("User-Agent", "Droid-ify")
            val code = connection.responseCode
            val length = connection.contentLengthLong
            if (code in 200..299 && length > 0L) return length
        } catch (_: Exception) {
            // Fall through to 1-byte Range probe
        } finally {
            connection?.disconnect()
        }

        var rangeConnection: HttpURLConnection? = null
        return try {
            rangeConnection = (URL(url).openConnection() as? HttpURLConnection) ?: return null
            rangeConnection.requestMethod = "GET"
            rangeConnection.instanceFollowRedirects = true
            rangeConnection.connectTimeout = HEAD_TIMEOUT_MILLIS
            rangeConnection.readTimeout = HEAD_TIMEOUT_MILLIS
            rangeConnection.setRequestProperty("User-Agent", "Droid-ify")
            rangeConnection.setRequestProperty("Range", "bytes=0-0")
            val code = rangeConnection.responseCode
            if (code == 206) {
                val contentRange = rangeConnection.getHeaderField("Content-Range").orEmpty()
                CONTENT_RANGE_TOTAL_REGEX.find(contentRange)?.groupValues?.get(1)?.toLongOrNull()
                    ?.takeIf { it > 0L }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            rangeConnection?.disconnect()
        }
    }

    private fun networkException(forge: ExternalForge, cause: Exception) =
        UpdateException(ErrorType.NETWORK, "Could not reach ${forge.kind.label}", cause)

    private suspend fun httpException(
        context: Context,
        downloader: Downloader,
        forge: ExternalForge,
        statusCode: Int,
    ): UpdateException {
        val label = forge.kind.label
        val message = when (statusCode) {
            403, 429 -> {
                val reset = if (forge.kind == ForgeKind.GITHUB) {
                    rateLimitReset(context, downloader)
                } else {
                    null
                }
                when {
                    reset == null && statusCode == 429 -> "$label API rate limit exceeded, try again later"
                    reset == null -> "$label denied access (HTTP 403)"
                    else -> "$label API rate limit exceeded, try again after " +
                        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(reset * 1000))
                }
            }

            404 -> "$label repository not found (HTTP 404)"
            else -> "$label API error (HTTP $statusCode)"
        }
        return UpdateException(ErrorType.HTTP, message)
    }

    /**
     * Epoch seconds when the exhausted GitHub API rate limit resets, `null` when not limited.
     * Querying the rate limit does not count against it.
     */
    private suspend fun rateLimitReset(context: Context, downloader: Downloader): Long? {
        val file = Cache.getTemporaryFile(context)
        return try {
            val response = downloader.downloadToFile(
                url = "${ExternalForgeApi.GITHUB_API_URL}/rate_limit",
                target = file,
                headers = { add("Accept", ExternalForgeApi.GITHUB_ACCEPT) },
            )
            if (response !is NetworkResponse.Success) return null
            val rate = JsonParser.parseToJsonElement(file.readText())
                .jsonObject["rate"]?.jsonObject ?: return null
            val remaining = rate["remaining"]?.jsonPrimitive?.longOrNull
            if (remaining != null && remaining > 0) null else rate["reset"]?.jsonPrimitive?.longOrNull
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            file.delete()
        }
    }

    private val GitHubAsset.cacheKey: String
        get() = if (id != 0L) {
            "$id:${updatedAt.orEmpty()}:$size"
        } else {
            "$downloadUrl:${updatedAt.orEmpty()}:$size"
        }

    private fun probeCacheFile(context: Context, repositoryId: Long): File =
        // v2: entries written before 1.1.0 lack the icon resource ids
        // v3: entries include APK Signing Block v2/v3 signer SHA-256 hashes
        File(File(context.filesDir, PROBE_CACHE_DIR), "probe_v3_$repositoryId.json")

    private fun readProbeCache(file: File): Map<String, ApkManifest> = try {
        if (file.exists()) {
            JsonParser.decodeFromString(probeCacheSerializer, file.readText())
        } else {
            emptyMap()
        }
    } catch (e: Exception) {
        Log.w(TAG, "Ignoring unreadable probe cache", e)
        emptyMap()
    }

    // Only keeps the current assets, so the cache does not grow forever
    private fun writeProbeCache(file: File, entries: Map<String, ApkManifest>) {
        try {
            file.parentFile?.mkdirs()
            file.writeText(JsonParser.encodeToString(probeCacheSerializer, entries))
        } catch (e: IOException) {
            Log.w(TAG, "Could not write probe cache", e)
        }
    }

    private fun treeCacheFile(context: Context, repositoryId: Long): File =
        // v2: tree resolution composes adaptive icons on Android 8+ before falling back to rasters
        File(File(context.filesDir, PROBE_CACHE_DIR), "tree_v2_$repositoryId.json")

    private fun readTreeCache(file: File): GitHubTreeCache? = try {
        if (file.exists()) {
            JsonParser.decodeFromString(GitHubTreeCache.serializer(), file.readText())
        } else {
            null
        }
    } catch (e: Exception) {
        Log.w(TAG, "Ignoring unreadable tree cache", e)
        null
    }

    private fun writeTreeCache(file: File, cache: GitHubTreeCache) {
        try {
            file.parentFile?.mkdirs()
            file.writeText(JsonParser.encodeToString(GitHubTreeCache.serializer(), cache))
        } catch (e: IOException) {
            Log.w(TAG, "Could not write tree cache", e)
        }
    }

    private fun iconCacheFile(context: Context, repositoryId: Long): File =
        // v2: 1.1.0 cached "none" for icons it resolved from outdated probe entries
        // v3: adaptive icon foregrounds are cropped to their visible area now
        // v4: adaptive icons are composed directly from repo source trees on Android 8+
        File(File(context.filesDir, PROBE_CACHE_DIR), "icon_v4_$repositoryId.json")

    private fun readIconCache(file: File): Map<String, GitHubIconCacheEntry> = try {
        if (file.exists()) {
            try {
                JsonParser.decodeFromString(iconCacheSerializer, file.readText())
            } catch (_: Exception) {
                val oldSerializer = MapSerializer(String.serializer(), String.serializer())
                val old = JsonParser.decodeFromString(oldSerializer, file.readText())
                old.mapValues { GitHubIconCacheEntry(iconUri = it.value, timestamp = 0L) }
            }
        } else {
            emptyMap()
        }
    } catch (e: Exception) {
        Log.w(TAG, "Ignoring unreadable icon cache", e)
        emptyMap()
    }

    private fun writeIconCache(
        context: Context,
        repositoryId: Long,
        file: File,
        entries: Map<String, GitHubIconCacheEntry>,
    ) {
        try {
            file.parentFile?.mkdirs()
            file.writeText(JsonParser.encodeToString(iconCacheSerializer, entries))
        } catch (e: IOException) {
            Log.w(TAG, "Could not write icon cache", e)
            return
        }
        deleteUnreferencedIcons(context, repositoryId, entries)
    }

    /**
     * Deletes the icon files of the repository which the icon cache does not point to anymore
     * (older formats, other extensions, removed apps). Files are named `<repositoryId>_<name>.<ext>`.
     */
    private fun deleteUnreferencedIcons(
        context: Context,
        repositoryId: Long,
        entries: Map<String, GitHubIconCacheEntry>,
    ) {
        val referenced = entries.values.map { it.iconUri.removePrefix("file://") }.toSet()
        val files = File(File(context.filesDir, PROBE_CACHE_DIR), "icons")
            .listFiles { file -> file.isFile && file.name.startsWith("${repositoryId}_") }
            ?: return
        for (file in files) {
            if (file.absolutePath !in referenced && !file.delete()) {
                Log.w(TAG, "Could not delete unused icon ${file.name}")
            }
        }
    }

    /**
     * Reads parts of a release asset with HTTP range requests.
     */
    private class HttpRangeReader(
        private val context: Context,
        private val downloader: Downloader,
        private val asset: GitHubAsset,
    ) : RangeReader {
        override val size: Long = asset.size

        override suspend fun read(offset: Long, length: Int): ByteArray {
            val file = Cache.getTemporaryFile(context)
            try {
                val response = downloader.downloadToFile(
                    url = asset.downloadUrl,
                    target = file,
                    headers = { inRange(offset, offset + length - 1) },
                ) { read, _ ->
                    // Do not download whole APKs from servers ignoring the range
                    if (read.value > length) throw IOException("Range request not honored")
                }
                if (response !is NetworkResponse.Success || response.statusCode != 206) {
                    throw ApkProbeException("Range request for ${asset.name} failed: $response")
                }
                return file.readBytes()
            } finally {
                file.delete()
            }
        }
    }
}
