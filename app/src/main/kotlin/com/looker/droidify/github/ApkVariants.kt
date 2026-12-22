package com.looker.droidify.github

/**
 * APK variant analysis extracted from release asset filenames.
 */
object ApkVariants {

    data class ParsedName(
        val abi: String?,
        val words: List<String>,
        val details: List<String>,
    )

    data class Variant(
        val asset: GitHubAsset,
        val abi: String?,
        val words: List<String>,
        val compatible: Boolean,
        val isDevelopment: Boolean = false,
    )

    private const val APK_EXTENSION = ".apk"

    /**
     * Processor spellings recognized in release filenames, ordered longest first so
     * `arm64-v8a` matches before `arm64` and `arm`.
     */
    private val ABI_SPELLINGS = listOf(
        "arm64-v8a" to "arm64-v8a",
        "arm64_v8a" to "arm64-v8a",
        "armeabi-v7a" to "armeabi-v7a",
        "armeabi_v7a" to "armeabi-v7a",
        "x86_64" to "x86_64",
        "aarch64" to "arm64-v8a",
        "arm64" to "arm64-v8a",
        "armv7" to "armeabi-v7a",
        "arm32" to "armeabi-v7a",
        "armhf" to "armeabi-v7a",
        "armeabi" to "armeabi-v7a",
        "arm" to "armeabi-v7a",
        "x86-64" to "x86_64",
        "amd64" to "x86_64",
        "x64" to "x86_64",
        "i686" to "x86",
        "i386" to "x86",
        "x86" to "x86",
    )

    private val UNIVERSAL_WORDS = setOf("universal", "noarch")
    private val DEV_BUILD_TOKENS = setOf("debug", "unsigned")
    private val KNOWN_FLAVOR_TOKENS = setOf(
        "foss",
        "play",
        "fdroid",
        "libre",
        "standard",
        "freenet",
        "github",
        "tv",
        "androidtv",
        "debug",
        "unsigned",
    )

    private val VERSION_WORD = Regex("""v?\d+""")
    private val BUILD_ID = Regex("""g?(?=[0-9a-f]*\d)(?=[0-9a-f]*[a-f])[0-9a-f]{6,}""")
    private val NAME_TOKEN = Regex("""[^-_. +]+""")

    fun parseName(fileName: String): ParsedName {
        var rest = removeApkExtension(fileName).lowercase()
        var abi: String? = null
        for ((spelling, normalized) in ABI_SPELLINGS) {
            val at = tokenIndex(rest, spelling)
            if (at < 0) continue
            abi = normalized
            rest = rest.removeRange(at, at + spelling.length)
            break
        }
        val tokens = NAME_TOKEN.findAll(rest).toList()
        val words = tokens.map { it.value }
            .filter { !VERSION_WORD.matches(it) && !BUILD_ID.matches(it) && it !in UNIVERSAL_WORDS }
        val details = mutableListOf<String>()
        tokens.forEachIndexed { index, token ->
            val previous = tokens.getOrNull(index - 1)
            val joined = previous != null &&
                previous.value !in UNIVERSAL_WORDS &&
                token.value.all(Char::isDigit) &&
                token.range.first == previous.range.last + 2 &&
                rest[previous.range.last + 1] in "-_"
            if (joined) {
                details[details.lastIndex] = rest.substring(previous!!.range.first, token.range.last + 1)
            } else if (token.value !in UNIVERSAL_WORDS) {
                details += token.value
            }
        }
        return ParsedName(abi = abi, words = words, details = details)
    }

    /**
     * Normalized Android ABI encoded in [fileName], or `null` for universal/arch-agnostic APKs.
     */
    fun abiOf(fileName: String): String? = parseName(fileName).abi

    fun isUniversal(fileName: String): Boolean = abiOf(fileName) == null

    fun isCompatible(fileName: String, deviceAbis: Collection<String>): Boolean {
        val abi = abiOf(fileName)
        return abi == null || abi in deviceAbis
    }

    fun isDevelopmentBuild(fileName: String): Boolean {
        val lower = removeApkExtension(fileName).lowercase()
        return DEV_BUILD_TOKENS.any { tokenIndex(lower, it) >= 0 }
    }

    fun extractFlavorTokens(fileName: String): List<String> =
        parseName(fileName).words.filter { it in KNOWN_FLAVOR_TOKENS }.distinct()

    fun stripAbiAndBuildIds(fileName: String): String {
        var rest = removeApkExtension(fileName)
        val lower = rest.lowercase()
        for ((spelling, _) in ABI_SPELLINGS) {
            val at = tokenIndex(lower, spelling)
            if (at >= 0) {
                rest = rest.removeRange(at, at + spelling.length)
                break
            }
        }
        var result = rest
        for (word in UNIVERSAL_WORDS) {
            val idx = tokenIndex(result.lowercase(), word)
            if (idx >= 0) {
                result = result.removeRange(idx, idx + word.length)
            }
        }
        return NAME_TOKEN.findAll(result)
            .map { it.value }
            .filterNot { BUILD_ID.matches(it.lowercase()) }
            .joinToString(" ")
    }

    /**
     * Analyzes APK assets in [assets], computing distinguishing flavor/build words
     * (including numeric suffixes like `android-5` vs `android-7` when needed).
     */
    fun analyze(assets: List<GitHubAsset>, deviceAbis: Collection<String>): List<Variant> {
        val apks = assets.filter { it.name.endsWith(APK_EXTENSION, ignoreCase = true) }
        if (apks.isEmpty()) return emptyList()
        val parsed = apks.map { it to parseName(it.name) }
        val shared = parsed.map { (_, name) -> name.words.toSet() }.sharedByAll()
        val variants = parsed.map { (asset, name) ->
            Variant(
                asset = asset,
                abi = name.abi,
                words = name.words.filter { it !in shared }.distinct(),
                compatible = name.abi == null || name.abi in deviceAbis,
                isDevelopment = isDevelopmentBuild(asset.name),
            )
        }
        val details = parsed.associate { (asset, name) -> asset to name.details }
        return variants.groupBy { it.abi to it.words }.values.flatMap { alike ->
            if (alike.size < 2) return@flatMap alike
            val sharedDetails = alike.map { details.getValue(it.asset).toSet() }.sharedByAll()
            alike.map { variant ->
                val extra = details.getValue(variant.asset)
                    .filter { it !in sharedDetails && it !in variant.words }
                variant.copy(words = variant.words + extra.distinct())
            }
        }.sortedBy { variant -> apks.indexOf(variant.asset) }
    }

    /**
     * Comparator key ordering compatible APKs within a release:
     * preferred device ABI first (universal last), release builds before debug/unsigned,
     * and assets carrying the release tag ahead of untagged siblings.
     */
    fun sortKey(
        fileName: String,
        abi: String?,
        deviceAbis: List<String>,
        releaseTag: String = "",
    ): Long {
        val abiRank = abi?.let { deviceAbis.indexOf(it).takeIf { idx -> idx >= 0 } } ?: deviceAbis.size
        val devPenalty = if (isDevelopmentBuild(fileName)) 1 else 0
        val cleanTag = releaseTag.trimStart('v', 'V')
        val tagPenalty = if (cleanTag.isNotBlank() && fileName.contains(cleanTag, ignoreCase = true)) 0 else 1
        return abiRank * 100L + devPenalty * 10L + tagPenalty
    }

    private fun List<Set<String>>.sharedByAll(): Set<String> =
        reduceOrNull { common, words -> common intersect words }.orEmpty()

    private fun removeApkExtension(fileName: String): String =
        if (fileName.endsWith(APK_EXTENSION, ignoreCase = true)) {
            fileName.dropLast(APK_EXTENSION.length)
        } else {
            fileName
        }

    private fun tokenIndex(text: String, token: String): Int {
        var from = 0
        while (true) {
            val at = text.indexOf(token, from)
            if (at < 0) return -1
            val before = text.getOrNull(at - 1)
            val after = text.getOrNull(at + token.length)
            if ((before == null || !before.isLetterOrDigit()) &&
                (after == null || !after.isLetterOrDigit())
            ) {
                return at
            }
            from = at + 1
        }
    }
}