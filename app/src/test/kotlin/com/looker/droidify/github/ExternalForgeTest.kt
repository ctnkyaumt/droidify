package com.looker.droidify.github

import com.looker.droidify.model.Repository
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExternalForgeTest {

    @Test
    fun `parses and normalizes github urls and preserves gitHubSlugOf compatibility`() {
        val forge = ExternalForge.parse("https://www.github.com/uazo/cromite.git/")
        assertNotNull(forge)
        assertEquals(ForgeKind.GITHUB, forge.kind)
        assertEquals("https://github.com", forge.baseUrl)
        assertEquals("uazo", forge.owner)
        assertEquals("cromite", forge.repo)
        assertEquals("https://github.com/uazo/cromite", forge.canonicalUrl)
        assertEquals("uazo" to "cromite", Repository.gitHubSlugOf("https://github.com/uazo/cromite/releases"))
        assertEquals(
            "https://github.com/uazo/cromite",
            Repository.normalizeGitHubAddress("https://www.github.com/uazo/cromite.git/"),
        )
        assertEquals(
            "https://github.com/uazo/cromite",
            Repository.normalizeExternalForgeAddress("http://github.com/uazo/cromite/releases/"),
        )
    }

    @Test
    fun `parses gitlab simple, nested group, and self-hosted urls`() {
        val simple = ExternalForge.parse("https://gitlab.com/AuroraOSS/AuroraStore")
        assertNotNull(simple)
        assertEquals(ForgeKind.GITLAB, simple.kind)
        assertEquals("https://gitlab.com", simple.baseUrl)
        assertEquals("AuroraOSS", simple.owner)
        assertEquals("AuroraStore", simple.repo)
        assertEquals("AuroraOSS/AuroraStore", simple.fullPath)

        val nested = ExternalForge.parse("https://gitlab.com/group/subgroup/project/-/releases")
        assertNotNull(nested)
        assertEquals(ForgeKind.GITLAB, nested.kind)
        assertEquals("group/subgroup", nested.owner)
        assertEquals("project", nested.repo)
        assertEquals("https://gitlab.com/group/subgroup/project", nested.canonicalUrl)
        assertEquals("https://gitlab.com/group/subgroup/project/-/releases", nested.releasesWebUrl)
        assertEquals("https://gitlab.com/group/subgroup/project/-/issues", nested.issuesWebUrl)

        val selfHosted = ExternalForge.parse("https://gitlab.example.org/team/sub/app.git/")
        assertNotNull(selfHosted)
        assertEquals(ForgeKind.GITLAB, selfHosted.kind)
        assertEquals("https://gitlab.example.org", selfHosted.baseUrl)
        assertEquals("team/sub", selfHosted.owner)
        assertEquals("app", selfHosted.repo)

        val releasesMarker = ExternalForge.parse("https://salsa.debian.org/debian/app/-/releases")
        assertNotNull(releasesMarker)
        assertEquals(ForgeKind.GITLAB, releasesMarker.kind)
        assertEquals("https://salsa.debian.org", releasesMarker.baseUrl)
        assertEquals("debian", releasesMarker.owner)
        assertEquals("app", releasesMarker.repo)
        assertNull(Repository.gitHubSlugOf("https://gitlab.com/AuroraOSS/AuroraStore"))
    }

    @Test
    fun `parses codeberg and self-hosted gitea or forgejo urls`() {
        val codeberg = ExternalForge.parse("https://www.codeberg.org/Freeyourgadget/Gadgetbridge/releases")
        assertNotNull(codeberg)
        assertEquals(ForgeKind.CODEBERG, codeberg.kind)
        assertEquals("https://codeberg.org", codeberg.baseUrl)
        assertEquals("Freeyourgadget", codeberg.owner)
        assertEquals("Gadgetbridge", codeberg.repo)
        assertEquals("https://codeberg.org/Freeyourgadget/Gadgetbridge", codeberg.canonicalUrl)

        val gitea = ExternalForge.parse("https://gitea.angry.im/PeterCxy/Shelter.git")
        assertNotNull(gitea)
        assertEquals(ForgeKind.GITEA, gitea.kind)
        assertEquals("https://gitea.angry.im", gitea.baseUrl)
        assertEquals("PeterCxy", gitea.owner)
        assertEquals("Shelter", gitea.repo)

        val forgejo = ExternalForge.parse("https://forgejo.example.org/org/app")
        assertNotNull(forgejo)
        assertEquals(ForgeKind.GITEA, forgejo.kind)

        val forgejoNamedRepo = ExternalForge.parse("https://forgejo.example.org/owner/repo")
        assertNotNull(forgejoNamedRepo)
        assertEquals(ForgeKind.GITEA, forgejoNamedRepo.kind)
        assertEquals("owner", forgejoNamedRepo.owner)
        assertEquals("repo", forgejoNamedRepo.repo)

        val gitHost = ExternalForge.parse("https://git.selfprivacy.org/SelfPrivacy/selfprivacy.org.app")
        assertNotNull(gitHost)
        assertEquals(ForgeKind.GITEA, gitHost.kind)

        val gitHostNamedRepo = ExternalForge.parse("https://git.example.org/org/repo")
        assertNotNull(gitHostNamedRepo)
        assertEquals(ForgeKind.GITEA, gitHostNamedRepo.kind)
        assertEquals("org", gitHostNamedRepo.owner)
        assertEquals("repo", gitHostNamedRepo.repo)

        val otherWithReleases = ExternalForge.parse("https://code.example.org/alice/demo/releases")
        assertNotNull(otherWithReleases)
        assertEquals(ForgeKind.GITEA, otherWithReleases.kind)
        assertEquals("https://code.example.org/alice/demo", otherWithReleases.canonicalUrl)

        assertNull(ExternalForge.parse("https://git.example.org/fdroid/repo"))
        assertNull(ExternalForge.parse("https://git.example.org/repo"))
        assertNull(ExternalForge.parse("https://example.org/fdroid/repo"))
        assertNull(ExternalForge.parse("https://example.org/repo"))
        assertNull(ExternalForge.parse("https://example.org/archive"))
        assertNull(ExternalForge.parse("https://example.org/owner/repo"))
        assertNull(ExternalForge.parse("https://github.com/../repo"))
    }

    @Test
    fun `no default repository except cromite is misclassified as external forge`() {
        val classified = Repository.defaultRepositories.filter { it.isExternalForge }
        assertEquals(listOf("https://github.com/uazo/cromite"), classified.map { it.address })
        assertFalse(Repository.isExternalForgeAddress("https://calyxos.gitlab.io/calyx-fdroid-repo/fdroid/repo"))
        assertFalse(Repository.isExternalForgeAddress("https://raw.githubusercontent.com/chrisgch/tca/master/fdroid/repo"))
        assertFalse(Repository.isExternalForgeAddress("https://breezy-weather.github.io/fdroid-repo/fdroid/repo"))
        assertFalse(Repository.isExternalForgeAddress("https://gh.artemchep.com/keyguard-repo-fdroid/repo"))
        assertTrue(Repository.isExternalForgeAddress("https://github.com/uazo/cromite"))
    }

    @Test
    fun `builds expected api and raw urls for all forge kinds`() {
        val gh = ExternalForge(ForgeKind.GITHUB, "https://github.com", "uazo", "cromite")
        assertEquals("https://api.github.com/repos/uazo/cromite/releases?per_page=15", ExternalForgeApi.releasesUrl(gh))
        assertEquals("https://raw.githubusercontent.com/uazo/cromite/main/path/to/icon.png", ExternalForgeApi.rawFileUrl(gh, "main", "path/to/icon.png"))

        val gl = ExternalForge(ForgeKind.GITLAB, "https://gitlab.com", "group/sub", "app")
        assertEquals(
            "https://gitlab.com/api/v4/projects/group%2Fsub%2Fapp/releases?per_page=15",
            ExternalForgeApi.releasesUrl(gl),
        )
        assertEquals(
            "https://gitlab.com/api/v4/projects/group%2Fsub%2Fapp/repository/tree?recursive=true&ref=main&per_page=100&page=1",
            ExternalForgeApi.treeUrl(gl, "main", 1),
        )
        assertEquals(
            "https://gitlab.com/api/v4/projects/group%2Fsub%2Fapp/repository/files/fastlane%2Ficon.png/raw?ref=main",
            ExternalForgeApi.rawFileUrl(gl, "main", "fastlane/icon.png"),
        )

        val cb = ExternalForge(ForgeKind.CODEBERG, "https://codeberg.org", "org", "app")
        assertEquals("https://codeberg.org/api/v1/repos/org/app/releases?limit=15", ExternalForgeApi.releasesUrl(cb))
        assertEquals(
            "https://codeberg.org/api/v1/repos/org/app/raw/res/ic_launcher.xml?ref=main",
            ExternalForgeApi.rawFileUrl(cb, "main", "res/ic_launcher.xml"),
        )
    }

    @Test
    fun `parses gitlab releases from links and markdown uploads with deduplication`() {
        val forge = ExternalForge(ForgeKind.GITLAB, "https://gitlab.com", "group/sub", "app")
        val json = """
            [
              {
                "tag_name": "v2.0.0",
                "name": "Release 2.0",
                "upcoming_release": false,
                "released_at": "2026-10-01T12:00:00Z",
                "description": "Download [ARM64 APK](/uploads/abc123/app-2.0-arm64-v8a.apk) or [Direct](https://gitlab.com/files/app-2.0-universal.apk) and ![badge](/uploads/img.apk)",
                "assets": {
                  "links": [
                    {
                      "name": "Universal APK",
                      "url": "https://gitlab.com/group/sub/app/-/releases/v2.0.0/downloads/app.apk",
                      "direct_asset_url": "https://gitlab.com/files/app-2.0-universal.apk"
                    },
                    {
                      "name": "app-2.0-armeabi-v7a.apk",
                      "url": "/uploads/def456/app-2.0-armeabi-v7a.apk"
                    }
                  ]
                }
              },
              {
                "tag_name": "v2.1.0-rc1",
                "upcoming_release": true,
                "created_at": "2026-10-05T12:00:00Z",
                "assets": { "links": [] }
              }
            ]
        """.trimIndent()

        val releases = ExternalForgeApi.parseReleases(forge, json)

        assertEquals(2, releases.size)
        val stable = releases[0]
        assertEquals("v2.0.0", stable.tagName)
        assertEquals("2026-10-01T12:00:00Z", stable.publishedAt)
        assertFalse(stable.prerelease)
        assertEquals(
            listOf("app-2.0-universal.apk", "app-2.0-armeabi-v7a.apk", "app-2.0-arm64-v8a.apk"),
            stable.assets.map { it.name },
        )
        assertEquals(
            listOf(
                "https://gitlab.com/files/app-2.0-universal.apk",
                "https://gitlab.com/group/sub/app/uploads/def456/app-2.0-armeabi-v7a.apk",
                "https://gitlab.com/group/sub/app/uploads/abc123/app-2.0-arm64-v8a.apk",
            ),
            stable.assets.map { it.downloadUrl },
        )
        assertTrue(releases[1].prerelease)
        assertEquals("2026-10-05T12:00:00Z", releases[1].publishedAt)
    }

    @Test
    fun `parses gitea and codeberg releases and repo info`() {
        val forge = ExternalForge(ForgeKind.CODEBERG, "https://codeberg.org", "Freeyourgadget", "Gadgetbridge")
        val releaseJson = """
            [
              {
                "id": 42,
                "tag_name": "v0.83.0",
                "name": "0.83.0",
                "body": "Bug fixes",
                "draft": false,
                "prerelease": false,
                "published_at": "2026-09-20T08:00:00Z",
                "assets": [
                  {
                    "id": 100,
                    "name": "gadgetbridge-0.83.0.apk",
                    "size": 123456,
                    "browser_download_url": "https://codeberg.org/Freeyourgadget/Gadgetbridge/releases/download/v0.83.0/gadgetbridge-0.83.0.apk",
                    "created_at": "2026-09-20T07:55:00Z"
                  }
                ]
              }
            ]
        """.trimIndent()
        val infoJson = """
            {
              "name": "Gadgetbridge",
              "description": "Free and cloudless gadget companion",
              "html_url": "https://codeberg.org/Freeyourgadget/Gadgetbridge",
              "default_branch": "master",
              "owner": {
                "login": "Freeyourgadget",
                "avatar_url": "https://codeberg.org/avatars/123"
              }
            }
        """.trimIndent()

        val releases = ExternalForgeApi.parseReleases(forge, releaseJson)
        val info = ExternalForgeApi.parseRepoInfo(forge, infoJson)

        assertEquals(1, releases.size)
        assertEquals("2026-09-20T07:55:00Z", releases[0].assets[0].updatedAt)
        assertEquals("master", info.defaultBranch)
        assertEquals("https://codeberg.org/avatars/123", info.avatarUrl)
        assertEquals("Freeyourgadget", info.owner?.login)
    }

    @Test
    fun `resolves gitlab uploads via project id and extracts project id from repo info`() {
        val forge = ExternalForge(ForgeKind.GITLAB, "https://gitlab.com", "AuroraOSS", "AuroraStore")
        val infoJson = """
            {
              "id": 6922885,
              "name": "Aurora Store",
              "description": "An unofficial FOSS client to Google Play",
              "web_url": "https://gitlab.com/AuroraOSS/AuroraStore",
              "path_with_namespace": "AuroraOSS/AuroraStore",
              "default_branch": "master",
              "avatar_url": "https://gitlab.com/uploads/-/system/project/avatar/6922885/ic_launcher.png"
            }
        """.trimIndent()
        val releaseJson = """
            [
              {
                "tag_name": "4.8.6",
                "name": "Aurora Store 4.8.6",
                "upcoming_release": false,
                "released_at": "2026-11-01T10:00:00Z",
                "description": "Download [AuroraStore-4.8.6.apk](/uploads/0123456789abcdef0123456789abcdef/AuroraStore-4.8.6.apk)",
                "assets": {
                  "links": [
                    {
                      "name": "AuroraStore-4.8.6-alt.apk",
                      "url": "uploads/fedcba9876543210fedcba9876543210/AuroraStore-4.8.6-alt.apk"
                    },
                    {
                      "name": "AuroraStore-4.8.6-direct.apk",
                      "url": "https://gitlab.com/AuroraOSS/AuroraStore/-/releases/4.8.6",
                      "direct_asset_url": "/uploads/11112222333344445555666677778888/AuroraStore-4.8.6-direct.apk"
                    }
                  ]
                }
              }
            ]
        """.trimIndent()

        val info = ExternalForgeApi.parseRepoInfo(forge, infoJson)
        assertEquals(6922885L, info.projectId)
        assertEquals("AuroraOSS", info.owner?.login)

        val resolved = ExternalForgeApi.parseReleases(forge, releaseJson, projectId = info.projectId)
        assertEquals(1, resolved.size)
        assertEquals(
            listOf(
                "https://gitlab.com/-/project/6922885/uploads/fedcba9876543210fedcba9876543210/AuroraStore-4.8.6-alt.apk",
                "https://gitlab.com/-/project/6922885/uploads/11112222333344445555666677778888/AuroraStore-4.8.6-direct.apk",
                "https://gitlab.com/-/project/6922885/uploads/0123456789abcdef0123456789abcdef/AuroraStore-4.8.6.apk",
            ),
            resolved[0].assets.map { it.downloadUrl },
        )

        val fallback = ExternalForgeApi.parseReleases(forge, releaseJson, projectId = null)
        assertEquals(
            listOf(
                "https://gitlab.com/AuroraOSS/AuroraStore/uploads/fedcba9876543210fedcba9876543210/AuroraStore-4.8.6-alt.apk",
                "https://gitlab.com/AuroraOSS/AuroraStore/uploads/11112222333344445555666677778888/AuroraStore-4.8.6-direct.apk",
                "https://gitlab.com/AuroraOSS/AuroraStore/uploads/0123456789abcdef0123456789abcdef/AuroraStore-4.8.6.apk",
            ),
            fallback[0].assets.map { it.downloadUrl },
        )
    }
}