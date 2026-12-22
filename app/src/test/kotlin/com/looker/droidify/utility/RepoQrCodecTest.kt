package com.looker.droidify.utility

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.looker.droidify.model.Repository
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RepoQrCodecTest {

    private fun repo(
        address: String,
        fingerprint: String = "",
        authentication: String = "",
    ): Repository = Repository.defaultRepository(
        address = address,
        name = "Test",
        description = "",
        enabled = true,
        fingerprint = fingerprint,
        authentication = authentication,
    )

    @Test
    fun `encodes and decodes public fdroid repo with and without fingerprint`() {
        val fp = "43238d512c1e5eb2d6569f4a3afbf5523418b82e0a3ed1552770abb9a9c9ccab"
        val withFp = repo("https://f-droid.org/repo/", fingerprint = fp)
        val encodedWithFp = RepoQrCodec.encode(withFp)
        assertEquals("https://f-droid.org/repo?fingerprint=${fp.uppercase()}", encodedWithFp)

        val decodedWithFp = RepoQrCodec.decode(encodedWithFp)
        assertNotNull(decodedWithFp)
        assertEquals("https://f-droid.org/repo", decodedWithFp.address)
        assertEquals(fp.uppercase(), decodedWithFp.fingerprint)
        assertEquals("", decodedWithFp.authentication)
        assertFalse(decodedWithFp.isExternalForge)

        val withoutFp = repo("https://apt.izzysoft.de/fdroid/repo/")
        val encodedWithoutFp = RepoQrCodec.encode(withoutFp)
        assertEquals("https://apt.izzysoft.de/fdroid/repo", encodedWithoutFp)

        val decodedWithoutFp = RepoQrCodec.decode(encodedWithoutFp)
        assertNotNull(decodedWithoutFp)
        assertEquals("https://apt.izzysoft.de/fdroid/repo", decodedWithoutFp.address)
        assertEquals("", decodedWithoutFp.fingerprint)
        assertEquals("", decodedWithoutFp.authentication)
        assertFalse(decodedWithoutFp.isExternalForge)
    }

    @Test
    fun `encodes and round-trips private fdroid credentials with special characters`() {
        val username = "alice@team"
        val password = "p@ss/w+rd%1: ok!"
        val auth = RepoQrCodec.encodeBasicAuth(username, password)
        val fp = "AABBCCDD"
        val privateRepo = repo(
            address = "https://repo.example.org/fdroid/repo/",
            fingerprint = fp,
            authentication = auth,
        )

        assertTrue(RepoQrCodec.hasBasicAuth(privateRepo))
        val withoutCreds = RepoQrCodec.encode(privateRepo, includeCredentials = false)
        assertEquals("https://repo.example.org/fdroid/repo?fingerprint=AABBCCDD", withoutCreds)
        assertEquals("", RepoQrCodec.decode(withoutCreds)?.authentication)

        val withCreds = RepoQrCodec.encode(privateRepo, includeCredentials = true)
        assertTrue(withCreds.contains("alice%40team:p%40ss%2Fw%2Brd%251%3A%20ok%21@"))
        assertTrue(withCreds.endsWith("/fdroid/repo?fingerprint=AABBCCDD"))

        val decoded = RepoQrCodec.decode(withCreds)
        assertNotNull(decoded)
        assertEquals("https://repo.example.org/fdroid/repo", decoded.address)
        assertEquals("AABBCCDD", decoded.fingerprint)
        assertEquals(auth, decoded.authentication)
        assertEquals(username to password, RepoQrCodec.parseBasicAuth(decoded.authentication))
        assertFalse(decoded.isExternalForge)
    }

    @Test
    fun `decodes fdroidrepos, fdroidrepo, fdroid link wrapper, and formatted fingerprints`() {
        val https = RepoQrCodec.decode("fdroidrepos://example.org/fdroid/repo?FINGERPRINT=ab%20cd:ef")
        assertNotNull(https)
        assertEquals("https://example.org/fdroid/repo", https.address)
        assertEquals("ABCDEF", https.fingerprint)

        val http = RepoQrCodec.decode("fdroidrepo://local.example.org:8080/repo?fingerprint=12+34+56")
        assertNotNull(http)
        assertEquals("http://local.example.org:8080/repo", http.address)
        assertEquals("123456", http.fingerprint)

        val wrapped = "https://fdroid.link/#fdroidrepos%3A%2F%2Falice%3As%2Becret%40repo.example.org%2Ffdroid%2Frepo%3Ffingerprint%3DDEAD%20BEEF"
        val decodedWrapped = RepoQrCodec.decode(wrapped)
        assertNotNull(decodedWrapped)
        assertEquals("https://repo.example.org/fdroid/repo", decodedWrapped.address)
        assertEquals("DEADBEEF", decodedWrapped.fingerprint)
        assertEquals("alice" to "s+ecret", RepoQrCodec.parseBasicAuth(decodedWrapped.authentication))

        val rawPlusInFragment = "https://fdroid.link/#fdroidrepos://alice:a+b@repo.example.org/repo?fingerprint=1122"
        val decodedRawPlus = RepoQrCodec.decode(rawPlusInFragment)
        assertNotNull(decodedRawPlus)
        assertEquals("alice" to "a+b", RepoQrCodec.parseBasicAuth(decodedRawPlus.authentication))
    }

    @Test
    fun `encodes and decodes external forges without fingerprint or credentials`() {
        val cases = listOf(
            "https://github.com/owner/repo" to "https://github.com/owner/repo",
            "https://github.com/owner/repo/releases" to "https://github.com/owner/repo",
            "https://github.com/owner/repo.git" to "https://github.com/owner/repo",
            "https://gitlab.com/a/b/c/-/releases" to "https://gitlab.com/a/b/c",
            "https://codeberg.org/owner/repo" to "https://codeberg.org/owner/repo",
            "https://forgejo.example.org/owner/repo" to "https://forgejo.example.org/owner/repo",
        )
        val auth = RepoQrCodec.encodeBasicAuth("user", "secret")
        for ((input, expected) in cases) {
            val encoded = RepoQrCodec.encode(
                repo(input, fingerprint = "DEADBEEF", authentication = auth),
                includeCredentials = true,
            )
            assertEquals(expected, encoded, "encode($input)")

            val decoded = RepoQrCodec.decode(input)
            assertNotNull(decoded, "decode($input)")
            assertEquals(expected, decoded.address, "decode($input).address")
            assertEquals("", decoded.fingerprint, "decode($input).fingerprint")
            assertEquals("", decoded.authentication, "decode($input).authentication")
            assertTrue(decoded.isExternalForge, "decode($input).isExternalForge")
        }

        val withCredsAndQuery = RepoQrCodec.decode("https://user:pw@github.com/owner/repo?fingerprint=ABCD")
        assertNotNull(withCredsAndQuery)
        assertEquals("https://github.com/owner/repo", withCredsAndQuery.address)
        assertEquals("", withCredsAndQuery.fingerprint)
        assertEquals("", withCredsAndQuery.authentication)
        assertTrue(withCredsAndQuery.isExternalForge)
    }

    @Test
    fun `rejects invalid inputs`() {
        val invalid = listOf(
            "",
            "   ",
            "plain text",
            "WIFI:T:WPA;S:Home;P:secret;;",
            "javascript:alert(1)",
            "https://",
            "https:///repo",
            "ftp://example.org/repo",
            "https://fdroid.link/#not-a-url",
            "https://fdroid.link/#",
        )
        for (input in invalid) {
            assertNull(RepoQrCodec.decode(input), "Expected null for: $input")
        }
        assertNull(RepoQrCodec.parseBasicAuth(""))
        assertNull(RepoQrCodec.parseBasicAuth("Bearer token"))
        assertNull(RepoQrCodec.parseBasicAuth("Basic !!!invalid!!!"))
        assertNull(RepoQrCodec.parseBasicAuth(RepoQrCodec.encodeBasicAuth("", "pw")))
        assertNull(RepoQrCodec.parseBasicAuth(RepoQrCodec.encodeBasicAuth("user", "")))
    }

    @Test
    fun `canAutoAdd and normalizedRepoKey handle forges, fdroid paths, and ambiguous hosts`() {
        assertTrue(RepoQrCodec.canAutoAdd(RepoQrCodec.decode("https://github.com/owner/repo")!!))
        assertTrue(RepoQrCodec.canAutoAdd(RepoQrCodec.decode("https://example.org/custom?fingerprint=ABCD")!!))
        assertTrue(RepoQrCodec.canAutoAdd(RepoQrCodec.decode("https://example.org/repo")!!))
        assertTrue(RepoQrCodec.canAutoAdd(RepoQrCodec.decode("https://example.org/fdroid/repo")!!))
        assertTrue(RepoQrCodec.canAutoAdd(RepoQrCodec.decode("https://example.org/archive")!!))
        assertFalse(RepoQrCodec.canAutoAdd(RepoQrCodec.decode("https://my-forge.example.org/user/app")!!))

        assertEquals(
            RepoQrCodec.normalizedRepoKey("https://f-droid.org/repo/"),
            RepoQrCodec.normalizedRepoKey("https://f-droid.org/fdroid/repo"),
        )
        assertEquals(
            RepoQrCodec.normalizedRepoKey("https://code.example.org/alice/demo"),
            RepoQrCodec.normalizedRepoKey("https://code.example.org/alice/demo/releases"),
        )
        assertEquals(
            RepoQrCodec.normalizedRepoKey("https://github.com/Uazo/Cromite"),
            RepoQrCodec.normalizedRepoKey("https://www.github.com/uazo/cromite.git/"),
        )
        assertFalse(
            RepoQrCodec.normalizedRepoKey("https://f-droid.org/repo") ==
                RepoQrCodec.normalizedRepoKey("https://f-droid.org/archive"),
        )
    }

    @Test
    fun `zxing encodes sample repo uri into non-empty qr matrix`() {
        val uri = "https://f-droid.org/repo?fingerprint=43238D512C1E5EB2D6569F4A3AFBF5523418B82E0A3ED1552770ABB9A9C9CCAB"
        val matrix = QRCodeWriter().encode(
            uri,
            BarcodeFormat.QR_CODE,
            0,
            0,
            mapOf(
                EncodeHintType.MARGIN to 0,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            ),
        )
        assertTrue(matrix.width > 0)
        assertEquals(matrix.width, matrix.height)
    }
}