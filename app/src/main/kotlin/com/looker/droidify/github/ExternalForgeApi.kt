package com.looker.droidify.github

import com.looker.droidify.sync.JsonParser
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.net.URLDecoder

/**
 * URL builders and payload normalizers for GitHub, GitLab, Codeberg, and Gitea/Forgejo
 * releases, repository info, recursive file trees, and raw files.
 */
object ExternalForgeApi {

    const val RELEASES_PER_PAGE = 15
    const val GITHUB_API_URL = "https://api.github.com"
    const val GITHUB_ACCEPT = "application/vnd.github+json"
    const val GITHUB_API_VERSION = "2022-11-28"
    const val GITLAB_TREE_PER_PAGE = 100
    const val GITLAB_TREE_MAX_PAGES = 25
    const val GITEA_TREE_PER_PAGE = 1000
    const val GITEA_TREE_MAX_PAGES = 10

    private const val APK_EXTENSION = ".apk"
    private val MARKDOWN_LINK_REGEX = Regex("""\[([^\]]*)]\(([^)\s]+)(?:\s+"[^"]*")?\)""")

    fun releasesUrl(forge: ExternalForge, perPage: Int = RELEASES_PER_PAGE): String = when (forge.kind) {
        ForgeKind.GITHUB ->
            "$GITHUB_API_URL/repos/${forgeRepoPath(forge.owner, forge.repo)}/releases?per_page=$perPage"
        ForgeKind.GITLAB ->
            "${forge.baseUrl}/api/v4/projects/${gitlabProjectPath(forge.owner, forge.repo)}/releases?per_page=$perPage"
        ForgeKind.CODEBERG, ForgeKind.GITEA ->
            "${forge.baseUrl}/api/v1/repos/${forgeRepoPath(forge.owner, forge.repo)}/releases?limit=$perPage"
    }

    fun repoInfoUrl(forge: ExternalForge): String = when (forge.kind) {
        ForgeKind.GITHUB ->
            "$GITHUB_API_URL/repos/${forgeRepoPath(forge.owner, forge.repo)}"
        ForgeKind.GITLAB ->
            "${forge.baseUrl}/api/v4/projects/${gitlabProjectPath(forge.owner, forge.repo)}"
        ForgeKind.CODEBERG, ForgeKind.GITEA ->
            "${forge.baseUrl}/api/v1/repos/${forgeRepoPath(forge.owner, forge.repo)}"
    }

    fun treeUrl(forge: ExternalForge, branch: String, page: Int = 1): String {
        val ref = branch.ifBlank { "main" }
        return when (forge.kind) {
            ForgeKind.GITHUB ->
                "$GITHUB_API_URL/repos/${forgeRepoPath(forge.owner, forge.repo)}/git/trees/${encodeFilePath(ref)}?recursive=1"
            ForgeKind.GITLAB ->
                "${forge.baseUrl}/api/v4/projects/${gitlabProjectPath(forge.owner, forge.repo)}/repository/tree" +
                    "?recursive=true&ref=${ref.urlPathSegment()}&per_page=$GITLAB_TREE_PER_PAGE&page=$page"
            ForgeKind.CODEBERG, ForgeKind.GITEA ->
                "${forge.baseUrl}/api/v1/repos/${forgeRepoPath(forge.owner, forge.repo)}/git/trees/${encodeFilePath(ref)}" +
                    "?recursive=true&per_page=$GITEA_TREE_PER_PAGE&page=$page"
        }
    }

    fun rawFileUrl(forge: ExternalForge, branch: String, path: String): String {
        val ref = branch.ifBlank { "main" }
        val cleanPath = path.trimStart('/')
        return when (forge.kind) {
            ForgeKind.GITHUB ->
                "https://raw.githubusercontent.com/${forgeRepoPath(forge.owner, forge.repo)}/${encodeFilePath(ref)}/${encodeFilePath(cleanPath)}"
            ForgeKind.GITLAB ->
                "${forge.baseUrl}/api/v4/projects/${gitlabProjectPath(forge.owner, forge.repo)}" +
                    "/repository/files/${cleanPath.urlPathSegment()}/raw?ref=${ref.urlPathSegment()}"
            ForgeKind.CODEBERG, ForgeKind.GITEA ->
                "${forge.baseUrl}/api/v1/repos/${forgeRepoPath(forge.owner, forge.repo)}/raw/${encodeFilePath(cleanPath)}?ref=${ref.urlPathSegment()}"
        }
    }

    fun parseReleases(forge: ExternalForge, json: String, projectId: Long? = null): List<GitHubRelease> = when (forge.kind) {
        ForgeKind.GITHUB -> GitHubReleaseMapper.parseReleases(json)
        ForgeKind.CODEBERG, ForgeKind.GITEA -> parseGiteaReleases(json)
        ForgeKind.GITLAB -> parseGitLabReleases(forge, json, projectId)
    }

    fun parseRepoInfo(forge: ExternalForge, json: String): GitHubRepoInfo = when (forge.kind) {
        ForgeKind.GITHUB -> {
            val raw = JsonParser.decodeFromString(GitHubRepoInfoDto.serializer(), json)
            GitHubRepoInfo(
                name = raw.name.ifBlank { forge.repo },
                description = raw.description,
                htmlUrl = raw.htmlUrl.ifBlank { forge.canonicalUrl },
                owner = GitHubOwner(raw.owner?.login?.ifBlank { null } ?: forge.owner),
                defaultBranch = raw.defaultBranch.ifBlank { "main" },
                avatarUrl = raw.owner?.avatarUrl.orEmpty().ifBlank { forge.avatarUrl },
            )
        }
        ForgeKind.CODEBERG, ForgeKind.GITEA -> {
            val raw = JsonParser.decodeFromString(GiteaRepoDto.serializer(), json)
            GitHubRepoInfo(
                name = raw.name.ifBlank { forge.repo },
                description = raw.description,
                htmlUrl = raw.htmlUrl.ifBlank { forge.canonicalUrl },
                owner = GitHubOwner(raw.owner?.login?.ifBlank { null } ?: forge.owner),
                defaultBranch = raw.defaultBranch?.ifBlank { null } ?: "main",
                avatarUrl = raw.owner?.avatarUrl.orEmpty(),
            )
        }
        ForgeKind.GITLAB -> {
            val raw = JsonParser.decodeFromString(GitLabProjectDto.serializer(), json)
            val ownerName = raw.pathWithNamespace.substringBeforeLast('/', "").ifBlank { forge.owner }
            GitHubRepoInfo(
                name = raw.name.ifBlank { forge.repo },
                description = raw.description,
                htmlUrl = raw.webUrl.ifBlank { forge.canonicalUrl },
                owner = GitHubOwner(ownerName),
                defaultBranch = raw.defaultBranch?.ifBlank { null } ?: "main",
                avatarUrl = raw.avatarUrl.orEmpty(),
                projectId = raw.id,
            )
        }
    }

    fun parseGiteaReleases(json: String): List<GitHubRelease> =
        JsonParser.decodeFromString(ListSerializer(GitHubRelease.serializer()), json)
            .map { release ->
                release.copy(
                    assets = release.assets.map { asset ->
                        if (asset.updatedAt.isNullOrBlank() && !asset.createdAt.isNullOrBlank()) {
                            asset.copy(updatedAt = asset.createdAt)
                        } else {
                            asset
                        }
                    },
                )
            }

    fun parseGitLabReleases(forge: ExternalForge, json: String, projectId: Long? = null): List<GitHubRelease> {
        val dtos = JsonParser.decodeFromString(ListSerializer(GitLabReleaseDto.serializer()), json)
        return dtos.map { dto ->
            val assets = mutableListOf<GitHubAsset>()
            val seenUrls = HashSet<String>()

            fun addLink(rawLabel: String, rawUrl: String) {
                val resolvedUrl = resolveGitLabAssetUrl(rawUrl, forge, projectId) ?: return
                if (!seenUrls.add(resolvedUrl)) return
                val name = resolveAssetFileName(rawLabel, resolvedUrl)
                assets += GitHubAsset(
                    id = 0L,
                    name = name,
                    size = 0L,
                    downloadUrl = resolvedUrl,
                    digest = null,
                    updatedAt = null,
                )
            }

            for (link in dto.assets.links) {
                val preferredUrl = link.directAssetUrl?.takeIf { it.isNotBlank() } ?: link.url
                addLink(link.name, preferredUrl)
            }

            val description = dto.description.orEmpty()
            for (match in MARKDOWN_LINK_REGEX.findAll(description)) {
                val startIndex = match.range.first
                if (startIndex > 0 && description[startIndex - 1] == '!') continue
                val label = match.groupValues[1]
                val target = match.groupValues[2]
                val resolvedUrl = resolveGitLabAssetUrl(target, forge, projectId) ?: continue
                if (!urlPathEndsWithApk(resolvedUrl)) continue
                addLink(label, target)
            }

            GitHubRelease(
                id = 0L,
                tagName = dto.tagName,
                name = dto.name,
                body = dto.description,
                draft = false,
                prerelease = dto.upcomingRelease,
                publishedAt = dto.releasedAt?.takeIf { it.isNotBlank() } ?: dto.createdAt,
                assets = assets,
            )
        }
    }

    fun parseGitLabTreeEntries(json: String): List<GitLabTreeEntryDto> =
        JsonParser.decodeFromString(ListSerializer(GitLabTreeEntryDto.serializer()), json)

    internal fun resolveGitLabAssetUrl(
        rawUrl: String,
        forge: ExternalForge,
        projectId: Long? = null,
    ): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            trimmed.startsWith("/uploads/") || trimmed.startsWith("uploads/") -> {
                val relativePath = trimmed.trimStart('/')
                if (projectId != null) {
                    "${forge.baseUrl}/-/project/$projectId/$relativePath"
                } else {
                    "${forge.canonicalUrl}/$relativePath"
                }
            }
            trimmed.startsWith("/") -> "${forge.baseUrl}$trimmed"
            else -> "${forge.canonicalUrl}/$trimmed"
        }
    }

    private fun urlPathEndsWithApk(url: String): Boolean {
        val withoutQuery = url.substringBefore('#').substringBefore('?')
        return withoutQuery.endsWith(APK_EXTENSION, ignoreCase = true)
    }

    private fun resolveAssetFileName(label: String, resolvedUrl: String): String {
        val trimmedLabel = label.trim()
        if (trimmedLabel.endsWith(APK_EXTENSION, ignoreCase = true)) {
            return trimmedLabel
        }
        val pathLast = resolvedUrl
            .substringBefore('#')
            .substringBefore('?')
            .substringAfterLast('/')
        val decoded = try {
            URLDecoder.decode(pathLast, "UTF-8")
        } catch (_: Exception) {
            pathLast
        }
        return if (decoded.endsWith(APK_EXTENSION, ignoreCase = true)) decoded else trimmedLabel
    }

    @Serializable
    private data class GitHubRepoInfoDto(
        val name: String = "",
        val description: String? = null,
        @SerialName("html_url")
        val htmlUrl: String = "",
        val owner: GitHubOwnerDto? = null,
        @SerialName("default_branch")
        val defaultBranch: String = "main",
    )

    @Serializable
    private data class GitHubOwnerDto(
        val login: String = "",
        @SerialName("avatar_url")
        val avatarUrl: String? = null,
    )

    @Serializable
    private data class GiteaRepoDto(
        val name: String = "",
        val description: String? = null,
        @SerialName("html_url")
        val htmlUrl: String = "",
        @SerialName("default_branch")
        val defaultBranch: String? = null,
        val owner: GitHubOwnerDto? = null,
    )

    @Serializable
    private data class GitLabReleaseDto(
        @SerialName("tag_name")
        val tagName: String = "",
        val name: String? = null,
        val description: String? = null,
        @SerialName("upcoming_release")
        val upcomingRelease: Boolean = false,
        @SerialName("released_at")
        val releasedAt: String? = null,
        @SerialName("created_at")
        val createdAt: String? = null,
        val assets: GitLabAssetsDto = GitLabAssetsDto(),
    )

    @Serializable
    private data class GitLabAssetsDto(
        val links: List<GitLabLinkDto> = emptyList(),
    )

    @Serializable
    private data class GitLabLinkDto(
        val name: String = "",
        val url: String = "",
        @SerialName("direct_asset_url")
        val directAssetUrl: String? = null,
    )

    @Serializable
    private data class GitLabProjectDto(
        val id: Long? = null,
        val name: String = "",
        val description: String? = null,
        @SerialName("web_url")
        val webUrl: String = "",
        @SerialName("path_with_namespace")
        val pathWithNamespace: String = "",
        @SerialName("default_branch")
        val defaultBranch: String? = null,
        @SerialName("avatar_url")
        val avatarUrl: String? = null,
    )

    @Serializable
    data class GitLabTreeEntryDto(
        val path: String = "",
        val type: String = "",
    )
}