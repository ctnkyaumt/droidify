package com.looker.droidify.github

import com.looker.droidify.network.Downloader
import com.looker.droidify.network.NetworkResponse
import com.looker.droidify.sync.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URI

/**
 * Code-hosting platform whose releases can be synced directly as a repository
 * instead of an F-Droid index.
 */
enum class ForgeKind(val label: String) {
    GITHUB("GitHub"),
    GITLAB("GitLab"),
    CODEBERG("Codeberg"),
    GITEA("Gitea"),
}

/**
 * Parsed reference to an external forge repository.
 *
 * For GitLab projects in nested groups (e.g. `https://gitlab.com/group/subgroup/app`),
 * [owner] holds the full namespace (`group/subgroup`).
 */
data class ExternalForge(
    val kind: ForgeKind,
    val baseUrl: String,
    val owner: String,
    val repo: String,
) {
    val fullPath: String get() = "$owner/$repo"

    val host: String
        get() = try {
            URI(baseUrl).host?.lowercase().orEmpty()
        } catch (_: Exception) {
            ""
        }

    val canonicalUrl: String get() = "$baseUrl/$owner/$repo"

    /**
     * Address persisted in `Repository.address` so [parse] continues to recognize a probed
     * self-hosted forge on arbitrary hostnames during subsequent syncs.
     */
    val storableAddress: String
        get() = if (parse(canonicalUrl) != null) canonicalUrl else releasesWebUrl

    val releasesWebUrl: String
        get() = if (kind == ForgeKind.GITLAB) "$canonicalUrl/-/releases" else "$canonicalUrl/releases"

    val issuesWebUrl: String
        get() = if (kind == ForgeKind.GITLAB) "$canonicalUrl/-/issues" else "$canonicalUrl/issues"

    val avatarUrl: String
        get() = if (kind == ForgeKind.GITHUB && owner.isNotBlank()) "https://github.com/$owner.png" else ""

    companion object {
        private const val GITHUB_HOST = "github.com"
        private const val GITLAB_HOST = "gitlab.com"
        private const val CODEBERG_HOST = "codeberg.org"

        private val SEGMENT_REGEX = Regex("[A-Za-z0-9_.-]+")

        /**
         * Parses a well-known external forge repository URL into an [ExternalForge],
         * or returns `null` if the address is not recognized or looks like an F-Droid index repo.
         */
        fun parse(address: String): ExternalForge? {
            val uri = try {
                URI(address.trim())
            } catch (_: Exception) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host?.lowercase() ?: return null
            if (isExcludedHost(host)) return null

            val rawPath = uri.path.orEmpty().trimEnd('/')
            if (rawPath.isEmpty()) return null
            if (isFdroidPath(rawPath)) return null

            val authority = formatAuthority(scheme, host, uri.port)
            val hasGitLabMarker = rawPath.contains("/-/releases") || rawPath.contains("/-/")
            val hasReleasesSuffix = rawPath.endsWith("/releases")

            val kind = when {
                host == GITHUB_HOST || host == "www.$GITHUB_HOST" -> ForgeKind.GITHUB
                host == GITLAB_HOST || host == "www.$GITLAB_HOST" -> ForgeKind.GITLAB
                host.startsWith("gitlab.") -> ForgeKind.GITLAB
                hasGitLabMarker -> ForgeKind.GITLAB
                host == CODEBERG_HOST || host == "www.$CODEBERG_HOST" -> ForgeKind.CODEBERG
                host.startsWith("gitea.") || host.startsWith("forgejo.") || host.startsWith("git.") -> {
                    if (endsWithRepoOrArchive(rawPath)) return null
                    ForgeKind.GITEA
                }
                hasReleasesSuffix && !host.startsWith("fdroid.") -> {
                    if (endsWithRepoOrArchive(rawPath.removeSuffix("/releases"))) return null
                    ForgeKind.GITEA
                }
                else -> return null
            }

            val baseUrl = when {
                kind == ForgeKind.GITHUB -> "https://$GITHUB_HOST"
                kind == ForgeKind.GITLAB && (host == GITLAB_HOST || host == "www.$GITLAB_HOST") ->
                    "https://$GITLAB_HOST"
                kind == ForgeKind.CODEBERG -> "https://$CODEBERG_HOST"
                else -> "$scheme://$authority"
            }

            return parsePathForKind(kind, baseUrl, rawPath)
        }

        internal fun parsePathForKind(kind: ForgeKind, baseUrl: String, rawPath: String): ExternalForge? {
            val cleaned = if (kind == ForgeKind.GITLAB) {
                rawPath
                    .substringBefore("/-/")
                    .trimEnd('/')
                    .removeSuffix("/releases")
                    .trimEnd('/')
                    .removeSuffix(".git")
                    .trim('/')
            } else {
                rawPath
                    .trimEnd('/')
                    .removeSuffix("/releases")
                    .trimEnd('/')
                    .removeSuffix(".git")
                    .trim('/')
            }
            if (cleaned.isEmpty()) return null
            val segments = cleaned.split('/')
            if (kind == ForgeKind.GITLAB) {
                if (segments.size < 2) return null
            } else {
                if (segments.size != 2) return null
            }
            if (segments.any { !isValidSegment(it) }) return null
            val owner = if (kind == ForgeKind.GITLAB) {
                segments.dropLast(1).joinToString("/")
            } else {
                segments[0]
            }
            val repo = if (kind == ForgeKind.GITLAB) segments.last() else segments[1]
            return ExternalForge(kind = kind, baseUrl = baseUrl, owner = owner, repo = repo)
        }

        internal fun formatAuthority(scheme: String, host: String, port: Int): String {
            val isDefaultPort = port == -1 ||
                (scheme == "https" && port == 443) ||
                (scheme == "http" && port == 80)
            return if (isDefaultPort) host else "$host:$port"
        }

        internal fun isExcludedHost(host: String): Boolean =
            host == "f-droid.org" ||
                host.endsWith(".f-droid.org") ||
                host == "gitlab.io" ||
                host.endsWith(".gitlab.io") ||
                host == "github.io" ||
                host.endsWith(".github.io") ||
                host == "codeberg.page" ||
                host.endsWith(".codeberg.page") ||
                host == "raw.githubusercontent.com" ||
                host == "api.github.com"

        internal fun isFdroidPath(rawPath: String): Boolean {
            val lower = rawPath.lowercase().trimEnd('/')
            return lower.endsWith("/fdroid/repo") ||
                lower.endsWith("/fdroid/archive") ||
                lower.contains("/fdroid/repo/") ||
                lower.contains("/fdroid/archive/") ||
                lower == "/repo" ||
                lower == "/archive"
        }

        private fun endsWithRepoOrArchive(rawPath: String): Boolean {
            val lower = rawPath.lowercase().trimEnd('/')
            return lower.endsWith("/repo") || lower.endsWith("/archive")
        }

        private fun isValidSegment(segment: String): Boolean =
            segment.isNotEmpty() &&
                segment != "." &&
                segment != ".." &&
                SEGMENT_REGEX.matches(segment)
    }
}

@Serializable
private data class GitLabProbeProject(
    @SerialName("path_with_namespace")
    val pathWithNamespace: String = "",
)

/**
 * Probes an unknown self-hosted URL to determine whether it runs Gitea/Forgejo (`/api/v1/version`)
 * or GitLab (`/api/v4/projects/{path}`). Never throws except on coroutine cancellation.
 */
suspend fun probeSelfHostedForge(
    downloader: Downloader,
    url: String,
    tempDir: File? = null,
): ExternalForge? {
    ExternalForge.parse(url)?.let { return it }
    val uri = try {
        URI(url.trim())
    } catch (_: Exception) {
        return null
    }
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "https" && scheme != "http") return null
    val host = uri.host?.lowercase() ?: return null
    if (ExternalForge.isExcludedHost(host)) return null
    val rawPath = uri.path.orEmpty().trimEnd('/')
    if (rawPath.isEmpty() || ExternalForge.isFdroidPath(rawPath)) return null

    val baseUrl = "$scheme://${ExternalForge.formatAuthority(scheme, host, uri.port)}"

    val giteaCandidate = ExternalForge.parsePathForKind(ForgeKind.GITEA, baseUrl, rawPath)
    if (giteaCandidate != null) {
        val versionBody = downloadProbeText(downloader, "$baseUrl/api/v1/version", tempDir)
        if (versionBody != null && isGiteaVersionJson(versionBody)) {
            return giteaCandidate
        }
    }

    val gitlabCandidate = ExternalForge.parsePathForKind(ForgeKind.GITLAB, baseUrl, rawPath)
    if (gitlabCandidate != null) {
        val encoded = gitlabProjectPath(gitlabCandidate.owner, gitlabCandidate.repo)
        val projectBody = downloadProbeText(downloader, "$baseUrl/api/v4/projects/$encoded", tempDir)
        if (projectBody != null) {
            val project = try {
                JsonParser.decodeFromString(GitLabProbeProject.serializer(), projectBody)
            } catch (_: Exception) {
                null
            }
            val full = project?.pathWithNamespace?.takeIf { it.isNotBlank() }
            if (full != null) {
                val parsed = ExternalForge.parsePathForKind(ForgeKind.GITLAB, baseUrl, "/$full")
                if (parsed != null) return parsed
            }
        }
    }
    return null
}

private fun isGiteaVersionJson(body: String): Boolean = try {
    val obj = JsonParser.parseToJsonElement(body).jsonObject
    !obj["version"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
} catch (_: Exception) {
    false
}

private suspend fun downloadProbeText(
    downloader: Downloader,
    url: String,
    tempDir: File?,
): String? {
    val file = try {
        File.createTempFile("forge_probe_", ".tmp", tempDir)
    } catch (_: Exception) {
        return null
    }
    return try {
        val response = downloader.downloadToFile(
            url = url,
            target = file,
            headers = { add("Accept", "application/json") },
        ) { read, _ ->
            if (read.value > 256L * 1024L) throw java.io.IOException("Probe response too large")
        }
        if (response is NetworkResponse.Success && response.statusCode in 200..299) {
            file.readText()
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
 * Encodes a single URL path segment according to RFC 3986, escaping `.` and `..` as well
 * so user-supplied names cannot traverse out of the intended API endpoint.
 */
internal fun String.urlPathSegment(): String {
    if (this == "." || this == "..") return replace(".", "%2E")
    val bytes = toByteArray(Charsets.UTF_8)
    return buildString(bytes.size) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            val char = Char(value)
            if (char in UNRESERVED) {
                append(char)
            } else {
                append('%')
                append(HEX[value shr 4])
                append(HEX[value and 0xF])
            }
        }
    }
}

internal fun forgeRepoPath(owner: String, repo: String): String =
    "${owner.urlPathSegment()}/${repo.urlPathSegment()}"

internal fun gitlabProjectPath(owner: String, repo: String): String =
    "$owner/$repo".urlPathSegment()

internal fun encodeFilePath(path: String): String =
    path.split('/').joinToString("/") { it.urlPathSegment() }

private const val UNRESERVED =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

private const val HEX = "0123456789ABCDEF"