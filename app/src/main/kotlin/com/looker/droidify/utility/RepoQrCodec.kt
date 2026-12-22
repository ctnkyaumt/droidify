package com.looker.droidify.utility

import com.looker.droidify.github.ExternalForge
import com.looker.droidify.model.Repository
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Locale
import kotlin.io.encoding.Base64

data class DecodedRepoQr(
    val address: String,
    val fingerprint: String = "",
    val authentication: String = "",
    val isExternalForge: Boolean = false,
)

/**
 * Pure-Kotlin codec for encoding and decoding repository QR / share URIs.
 *
 * Supports F-Droid repositories (public and private HTTP Basic Auth, `fdroidrepo://`,
 * `fdroidrepos://`, `fdroid.link/#...`) and external forge repositories (GitHub, GitLab,
 * Codeberg, Gitea/Forgejo).
 */
object RepoQrCodec {

    private const val BASIC_PREFIX = "Basic "
    private const val FDROID_REPOS_SCHEME = "fdroidrepos://"
    private const val FDROID_REPO_SCHEME = "fdroidrepo://"
    private const val UNRESERVED =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
    private const val HEX = "0123456789ABCDEF"

    private val DUPLICATE_PATH_SUFFIXES = listOf("/fdroid/repo", "/repo")

    fun encode(repository: Repository, includeCredentials: Boolean = false): String {
        if (repository.isExternalForge) {
            return Repository.normalizeExternalForgeAddress(repository.address)
                ?: repository.address.trimEnd('/')
        }

        val rawAddress = repository.address.trim().trimEnd('/')
        val fingerprint = cleanFingerprint(repository.fingerprint)
        val uri = parseHttpUri(rawAddress) ?: return appendFingerprint(rawAddress, fingerprint)

        val scheme = uri.scheme.lowercase(Locale.US)
        val host = uri.host.lowercase(Locale.US)
        val portPart = formatPort(scheme, uri.port)
        val pathPart = uri.rawPath.orEmpty().trimEnd('/')
        val userInfoPart = if (includeCredentials) {
            parseBasicAuth(repository.authentication)?.let { (username, password) ->
                "${percentEncode(username)}:${percentEncode(password)}@"
            }.orEmpty()
        } else {
            ""
        }

        val base = "$scheme://$userInfoPart$host$portPart$pathPart"
        val query = uri.rawQuery?.takeIf { it.isNotEmpty() }
        val withQuery = if (query != null) "$base?$query" else base
        val withFingerprint = appendFingerprint(withQuery, fingerprint)
        val fragment = uri.rawFragment?.takeIf { it.isNotEmpty() }
        return if (fragment != null) "$withFingerprint#$fragment" else withFingerprint
    }

    fun decode(raw: String): DecodedRepoQr? = decodeInternal(raw, allowFdroidLink = true)

    private fun decodeInternal(raw: String, allowFdroidLink: Boolean): DecodedRepoQr? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val normalized = when {
            trimmed.startsWith(FDROID_REPOS_SCHEME, ignoreCase = true) ->
                "https://" + trimmed.substring(FDROID_REPOS_SCHEME.length)

            trimmed.startsWith(FDROID_REPO_SCHEME, ignoreCase = true) ->
                "http://" + trimmed.substring(FDROID_REPO_SCHEME.length)

            else -> trimmed
        }.replace(" ", "%20")

        val uri = parseHttpUri(normalized) ?: return null
        val scheme = uri.scheme.lowercase(Locale.US)
        val host = uri.host.lowercase(Locale.US)

        if (allowFdroidLink && (host == "fdroid.link" || host.endsWith(".fdroid.link"))) {
            val rawFragment = uri.rawFragment ?: return null
            if (rawFragment.isBlank()) return null
            val decodedFragment = percentDecode(rawFragment) ?: return null
            return decodeInternal(decodedFragment, allowFdroidLink = false)
        }

        val portPart = formatPort(scheme, uri.port)
        val pathPart = uri.rawPath.orEmpty().trimEnd('/')
        val cleanAddress = "$scheme://$host$portPart$pathPart"

        ExternalForge.parse(cleanAddress)?.let { forge ->
            return DecodedRepoQr(
                address = forge.canonicalUrl,
                fingerprint = "",
                authentication = "",
                isExternalForge = true,
            )
        }

        val fingerprint = extractFingerprint(uri.rawQuery)
        val authentication = extractBasicAuth(uri.rawUserInfo)

        return DecodedRepoQr(
            address = cleanAddress,
            fingerprint = fingerprint,
            authentication = authentication,
            isExternalForge = false,
        )
    }

    fun hasBasicAuth(repository: Repository): Boolean =
        parseBasicAuth(repository.authentication) != null

    fun encodeBasicAuth(username: String, password: String): String =
        BASIC_PREFIX + Base64.encode("$username:$password".encodeToByteArray())

    fun parseBasicAuth(authentication: String): Pair<String, String>? {
        if (!authentication.startsWith(BASIC_PREFIX)) return null
        val encoded = authentication.substring(BASIC_PREFIX.length).trim()
        if (encoded.isEmpty()) return null
        val decoded = try {
            Base64.decode(encoded).toString(Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        val colonIndex = decoded.indexOf(':')
        if (colonIndex <= 0) return null
        val username = decoded.substring(0, colonIndex)
        val password = decoded.substring(colonIndex + 1)
        if (username.isEmpty() || password.isEmpty()) return null
        return username to password
    }

    fun canAutoAdd(decoded: DecodedRepoQr): Boolean {
        val lower = decoded.address.lowercase(Locale.US).trimEnd('/')
        return decoded.isExternalForge ||
            decoded.fingerprint.isNotBlank() ||
            lower.endsWith("/repo") ||
            lower.endsWith("/fdroid/repo") ||
            lower.endsWith("/archive")
    }

    /**
     * Canonical comparison key for duplicate detection across F-Droid repos (stripping trailing `/`
     * and `/fdroid/repo` or `/repo` suffixes while keeping `/archive` distinct) and external forges.
     */
    fun normalizedRepoKey(address: String): String {
        val trimmed = address.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val cleaned = parseHttpUri(trimmed)?.let { uri ->
            val scheme = uri.scheme.lowercase(Locale.US)
            val host = uri.host.lowercase(Locale.US)
            val portPart = formatPort(scheme, uri.port)
            val pathPart = uri.rawPath.orEmpty().trimEnd('/')
            "$scheme://$host$portPart$pathPart"
        } ?: trimmed

        ExternalForge.parse(cleaned)?.let { forge ->
            return forge.canonicalUrl.lowercase(Locale.US)
        }

        val lower = cleaned.lowercase(Locale.US)
        val matchingSuffix = DUPLICATE_PATH_SUFFIXES.firstOrNull { lower.endsWith(it) }
        return if (matchingSuffix != null) {
            lower.substring(0, lower.length - matchingSuffix.length).trimEnd('/')
        } else {
            lower
        }
    }

    private fun parseHttpUri(input: String): URI? {
        val uri = try {
            URI(input)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    private fun formatPort(scheme: String, port: Int): String {
        val isDefault = port == -1 ||
            (scheme == "http" && port == 80) ||
            (scheme == "https" && port == 443)
        return if (isDefault) "" else ":$port"
    }

    private fun extractFingerprint(rawQuery: String?): String {
        if (rawQuery.isNullOrEmpty()) return ""
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eqIndex = pair.indexOf('=')
            if (eqIndex <= 0) continue
            val key = decodeQueryComponent(pair.substring(0, eqIndex)) ?: continue
            if (!key.equals("fingerprint", ignoreCase = true)) continue
            val value = decodeQueryComponent(pair.substring(eqIndex + 1)) ?: continue
            val cleaned = cleanFingerprint(value)
            if (cleaned.isNotEmpty()) return cleaned
        }
        return ""
    }

    private fun extractBasicAuth(rawUserInfo: String?): String {
        if (rawUserInfo.isNullOrEmpty()) return ""
        val colonIndex = rawUserInfo.indexOf(':')
        if (colonIndex <= 0) return ""
        val username = percentDecode(rawUserInfo.substring(0, colonIndex)) ?: return ""
        val password = percentDecode(rawUserInfo.substring(colonIndex + 1)) ?: return ""
        if (username.isEmpty() || password.isEmpty()) return ""
        return encodeBasicAuth(username, password)
    }

    private fun cleanFingerprint(fingerprint: String): String =
        fingerprint.replace(" ", "").replace(":", "").trim().uppercase(Locale.US)

    private fun appendFingerprint(url: String, fingerprint: String): String {
        if (fingerprint.isEmpty()) return url
        val separator = if ('?' in url) '&' else '?'
        return "$url${separator}fingerprint=$fingerprint"
    }

    private fun percentEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return buildString(bytes.size) {
            for (byte in bytes) {
                val b = byte.toInt() and 0xFF
                val c = Char(b)
                if (c in UNRESERVED) {
                    append(c)
                } else {
                    append('%')
                    append(HEX[b shr 4])
                    append(HEX[b and 0xF])
                }
            }
        }
    }

    private fun decodeQueryComponent(encoded: String): String? =
        percentDecode(encoded, plusAsSpace = true)

    private fun percentDecode(encoded: String, plusAsSpace: Boolean = false): String? {
        val out = ByteArrayOutputStream(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val ch = encoded[i]
            when {
                ch == '%' -> {
                    if (i + 2 >= encoded.length) return null
                    val hi = hexDigit(encoded[i + 1])
                    val lo = hexDigit(encoded[i + 2])
                    if (hi < 0 || lo < 0) return null
                    out.write((hi shl 4) or lo)
                    i += 3
                }

                plusAsSpace && ch == '+' -> {
                    out.write(' '.code)
                    i++
                }

                else -> {
                    val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                    out.write(bytes, 0, bytes.size)
                    i++
                }
            }
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }
}