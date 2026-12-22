package com.looker.droidify.github

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.graphics.PathParser
import androidx.core.graphics.drawable.toBitmap
import com.looker.droidify.utility.common.SdkCheck
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Composes an Android 8+ `<adaptive-icon>` directly from a repository's source tree
 * (vector drawables, solid `<shape>` layers, `@color/` references, and raster layers)
 * and encodes the result as a square PNG.
 *
 * Only runs on Android 8+, where [AdaptiveIconDrawable] exists and matches what the
 * launcher actually renders (legacy `ic_launcher.png` rasters are frequently stale).
 */
internal class AdaptiveIconComposer(
    private val readFile: suspend (path: String) -> String?,
    private val readBytes: suspend (path: String) -> ByteArray?,
) {

    suspend fun compose(
        treePaths: List<String>,
        declaredIcon: String? = null,
        sizePx: Int = ICON_SIZE_PX,
    ): AdaptiveIconResult {
        if (!SdkCheck.isOreo) return AdaptiveIconResult.Unavailable
        return try {
            composePng(treePaths, declaredIcon, sizePx)?.let(AdaptiveIconResult::Composed)
                ?: AdaptiveIconResult.Unavailable
        } catch (e: UnreadableIconFile) {
            Log.d(TAG, "Could not download ${e.path}; adaptive icon will be retried later")
            AdaptiveIconResult.ReadFailed
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Adaptive icon composition failed", t)
            AdaptiveIconResult.Unavailable
        }
    }

    private suspend fun <T : Any> download(path: String, read: suspend (String) -> T?): T {
        val result = try {
            read(path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return result ?: throw UnreadableIconFile(path)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun composePng(
        treePaths: List<String>,
        declaredIcon: String?,
        sizePx: Int,
    ): ByteArray? {
        val definitionPath = findAdaptiveIconPath(treePaths, declaredIcon) ?: return null
        val definition = withoutXmlComments(download(definitionPath, readFile))
        val layers = parseAdaptiveIcon(definition) ?: return null
        val foregroundRef = layers.foreground ?: return null

        val ownedBitmaps = mutableListOf<Bitmap>()
        var composed: Bitmap? = null
        return try {
            val foreground = resolveLayer(foregroundRef, treePaths, sizePx, ownedBitmaps) ?: return null
            val background = layers.background
                ?.let { resolveLayer(it, treePaths, sizePx, ownedBitmaps) }
                ?: ColorDrawable(Color.TRANSPARENT)
            composed = AdaptiveIconDrawable(background, foreground)
                .toBitmap(width = sizePx, height = sizePx, config = Bitmap.Config.ARGB_8888)
            if (composed.isFullyTransparent()) return null

            val output = ByteArrayOutputStream()
            if (composed.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                output.toByteArray()
            } else {
                null
            }
        } finally {
            composed?.recycle()
            ownedBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private suspend fun resolveLayer(
        reference: String,
        treePaths: List<String>,
        sizePx: Int,
        ownedBitmaps: MutableList<Bitmap>,
    ): Drawable? {
        val name = reference.substringAfterLast('/')
        if (reference.startsWith("@color/")) {
            return resolveColour(name, treePaths)?.let(::ColorDrawable)
        }
        if (reference.startsWith("@android:color/")) {
            return (NAMED_COLORS[name.lowercase(Locale.US)] ?: resolveColour(name, treePaths))
                ?.let(::ColorDrawable)
        }
        rasterPathFor(name, treePaths)?.let { path ->
            val bytes = download(path, readBytes)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { bitmap ->
                ownedBitmaps += bitmap
                return BitmapDrawable(null, bitmap)
            }
        }
        vectorPathFor(name, treePaths)?.let { path ->
            val xml = withoutXmlComments(download(path, readFile))
            solidShapeColour(xml, treePaths)?.let { return ColorDrawable(it) }
            renderVector(xml, sizePx)?.let { bitmap ->
                ownedBitmaps += bitmap
                return BitmapDrawable(null, bitmap)
            }
        }
        return null
    }

    private suspend fun resolveColour(
        name: String,
        treePaths: List<String>,
        depth: Int = 0,
    ): Int? {
        if (depth > MAX_COLOUR_ALIASES) return null
        val colourFiles = treePaths
            .filter { it.contains("/res/values/") && it.endsWith(".xml", ignoreCase = true) }
            .sortedWith(
                compareBy<String> { sourceSetPenalty(it) }
                    .thenBy { if (it.substringAfterLast('/').equals("colors.xml", ignoreCase = true)) 0 else 1 },
            )
            .take(MAX_COLOUR_FILES)
        for (path in colourFiles) {
            val text = withoutXmlComments(download(path, readFile))
            val value = extractColorValue(text, name) ?: continue
            val colour = if (value.startsWith("@color/")) {
                resolveColour(value.removePrefix("@color/"), treePaths, depth + 1)
            } else {
                parseColourLiteral(value)
            }
            if (colour != null) return colour
        }
        return null
    }

    private suspend fun solidShapeColour(xml: String, treePaths: List<String>): Int? {
        val colour = extractSolidShapeColorRef(xml) ?: return null
        return when {
            colour.startsWith("@color/") -> resolveColour(colour.removePrefix("@color/"), treePaths)
            colour.startsWith("@android:color/") -> {
                val name = colour.removePrefix("@android:color/")
                NAMED_COLORS[name.lowercase(Locale.US)] ?: resolveColour(name, treePaths)
            }
            else -> parseColourLiteral(colour)
        }
    }

    private fun rasterPathFor(name: String, treePaths: List<String>): String? = treePaths
        .filter { path ->
            val file = path.substringAfterLast('/')
            val stem = file.substringBeforeLast('.')
            val ext = file.substringAfterLast('.', "").lowercase(Locale.US)
            stem == name && (ext == "png" || ext == "webp")
        }
        .maxWithOrNull(
            compareBy<String> { -sourceSetPenalty(it) }
                .thenBy { densityOf(it) },
        )

    private fun vectorPathFor(name: String, treePaths: List<String>): String? = treePaths
        .filter { it.substringAfterLast('/') == "$name.xml" && "/res/drawable" in it }
        .minByOrNull { sourceSetPenalty(it) }

    private fun densityOf(path: String): Int {
        val dir = path.substringBeforeLast('/', "").substringAfterLast('/').lowercase(Locale.US)
        return when {
            dir.contains("xxxhdpi") -> 6
            dir.contains("xxhdpi") -> 5
            dir.contains("xhdpi") -> 4
            dir.contains("hdpi") -> 3
            dir.contains("mdpi") -> 2
            else -> 0
        }
    }
}

internal sealed interface AdaptiveIconResult {
    class Composed(val pngBytes: ByteArray) : AdaptiveIconResult
    data object Unavailable : AdaptiveIconResult
    data object ReadFailed : AdaptiveIconResult
}

internal data class AdaptiveIconLayers(val background: String?, val foreground: String?)

internal data class VectorPathSpec(
    val pathData: String,
    val fillColor: String,
    val fillAlpha: Float = 1f,
    val evenOdd: Boolean = false,
)

private class UnreadableIconFile(val path: String) : Exception("Could not download $path")

private const val TAG = "AdaptiveIconComposer"
internal const val ICON_SIZE_PX = 384
private const val MAX_COLOUR_FILES = 12
private const val MAX_COLOUR_ALIASES = 4

private val EXCLUDED_SOURCE_SETS = Regex("""(^|/)src/(test|debug|androidTest|beta|nightly)(/|$)""")
private val XML_COMMENT_REGEX = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
private val SOLID_COLOUR_REGEX = Regex("""<solid\b[^>]*android:color\s*=\s*"([^"]+)"""")
private val VECTOR_TAG_REGEX = Regex("""<(/?)(group|path)\b([^>]*)>""")

private val NAMED_COLORS = mapOf(
    "black" to 0xFF000000.toInt(),
    "white" to 0xFFFFFFFF.toInt(),
    "transparent" to 0x00000000,
    "red" to 0xFFFF0000.toInt(),
    "green" to 0xFF00FF00.toInt(),
    "blue" to 0xFF0000FF.toInt(),
    "gray" to 0xFF888888.toInt(),
    "grey" to 0xFF888888.toInt(),
    "darkgray" to 0xFF444444.toInt(),
    "darkgrey" to 0xFF444444.toInt(),
    "lightgray" to 0xFFCCCCCC.toInt(),
    "lightgrey" to 0xFFCCCCCC.toInt(),
    "cyan" to 0xFF00FFFF.toInt(),
    "magenta" to 0xFFFF00FF.toInt(),
    "yellow" to 0xFFFFFF00.toInt(),
    "aqua" to 0xFF00FFFF.toInt(),
    "fuchsia" to 0xFFFF00FF.toInt(),
    "lime" to 0xFF00FF00.toInt(),
    "maroon" to 0xFF800000.toInt(),
    "navy" to 0xFF000080.toInt(),
    "olive" to 0xFF808000.toInt(),
    "purple" to 0xFF800080.toInt(),
    "silver" to 0xFFC0C0C0.toInt(),
    "teal" to 0xFF008080.toInt(),
)

private fun sourceSetPenalty(path: String): Int =
    if (EXCLUDED_SOURCE_SETS.containsMatchIn(path)) 1 else 0

internal fun findAdaptiveIconPath(treePaths: List<String>, declaredIcon: String? = null): String? {
    val declaredFile = declaredIcon?.takeIf { it.isNotBlank() }?.let { "$it.xml" }
    val candidates = treePaths.filter { path ->
        val file = path.substringAfterLast('/')
        val dir = path.substringBeforeLast('/', "").substringAfterLast('/').lowercase(Locale.US)
        val launcherNamed = file == declaredFile ||
            file.startsWith("ic_launcher") ||
            file.startsWith("ic_app") ||
            file == "launcher.xml"
        file.endsWith(".xml", ignoreCase = true) &&
            (dir.startsWith("mipmap") || dir.startsWith("drawable")) &&
            launcherNamed
    }
    if (candidates.isEmpty()) return null
    val hasMain = candidates.any { sourceSetPenalty(it) == 0 }
    val filtered = if (hasMain) candidates.filter { sourceSetPenalty(it) == 0 } else candidates
    return filtered.minWithOrNull(
        compareBy<String> { if (it.substringAfterLast('/') == declaredFile) 0 else 1 }
            .thenBy { if (it.substringAfterLast('/') == "ic_launcher.xml") 0 else 1 }
            .thenBy { if ("anydpi" in it.lowercase(Locale.US)) 0 else 1 }
            .thenBy { it.length },
    )
}

internal fun parseAdaptiveIcon(xml: String): AdaptiveIconLayers? {
    val cleaned = withoutXmlComments(xml)
    if ("<adaptive-icon" !in cleaned) return null
    fun layer(tag: String): String? =
        Regex("""<$tag\b[^>]*android:drawable\s*=\s*"([^"]+)"""").find(cleaned)?.groupValues?.get(1)
    val background = layer("background")
    val foreground = layer("foreground")
    if (background == null && foreground == null) return null
    return AdaptiveIconLayers(background = background, foreground = foreground)
}

internal fun extractColorValue(xml: String, name: String): String? {
    val cleaned = withoutXmlComments(xml)
    val pattern = Regex("""<color\s+name="${Regex.escape(name)}"\s*>\s*([^<\s]+)\s*</color>""")
    return pattern.find(cleaned)?.groupValues?.get(1)
}

internal fun extractSolidShapeColorRef(xml: String): String? {
    val cleaned = withoutXmlComments(xml)
    if ("<shape" !in cleaned || "<gradient" in cleaned || "<stroke" in cleaned) return null
    val kind = cleaned.xmlAttr("android:shape")
    if (kind != null && kind != "rectangle") return null
    return SOLID_COLOUR_REGEX.find(cleaned)?.groupValues?.get(1)
}

internal fun extractVectorPaths(xml: String): List<VectorPathSpec> {
    val cleaned = withoutXmlComments(xml)
    val result = mutableListOf<VectorPathSpec>()
    for (tag in VECTOR_TAG_REGEX.findAll(cleaned)) {
        val closing = tag.groupValues[1] == "/"
        val name = tag.groupValues[2]
        val attributes = tag.groupValues[3]
        if (name == "path" && !closing) {
            val data = attributes.xmlAttr("android:pathData") ?: continue
            val fill = attributes.xmlAttr("android:fillColor") ?: continue
            val alpha = attributes.xmlAttr("android:fillAlpha")?.toFloatOrNull() ?: 1f
            val evenOdd = attributes.xmlAttr("android:fillType").equals("evenOdd", ignoreCase = true)
            result += VectorPathSpec(
                pathData = data,
                fillColor = fill,
                fillAlpha = alpha,
                evenOdd = evenOdd,
            )
        }
    }
    return result
}

internal fun withoutXmlComments(xml: String): String = XML_COMMENT_REGEX.replace(xml, "")

/**
 * Pure-Kotlin color literal parser supporting `#RGB`, `#ARGB`, `#RRGGBB`, `#AARRGGBB`,
 * and standard Android named colors.
 */
internal fun parseColourLiteral(value: String): Int? {
    val text = value.trim()
    if (text.isEmpty()) return null
    if (!text.startsWith("#")) {
        return NAMED_COLORS[text.lowercase(Locale.US)]
    }
    val hex = text.substring(1)
    val expanded = when (hex.length) {
        3 -> buildString(8) {
            append("FF")
            for (c in hex) {
                append(c)
                append(c)
            }
        }
        4 -> buildString(8) {
            for (c in hex) {
                append(c)
                append(c)
            }
        }
        6 -> "FF$hex"
        8 -> hex
        else -> return null
    }
    return try {
        expanded.toLong(16).toInt()
    } catch (_: NumberFormatException) {
        null
    }
}

private fun Bitmap.isFullyTransparent(): Boolean {
    val step = (width / 24).coerceAtLeast(1)
    var x = 0
    while (x < width) {
        var y = 0
        while (y < height) {
            if (Color.alpha(getPixel(x, y)) != 0) return false
            y += step
        }
        x += step
    }
    return true
}

private fun renderVector(xml: String, sizePx: Int): Bitmap? {
    val viewportWidth = xml.xmlAttr("android:viewportWidth")?.toFloatOrNull() ?: return null
    val viewportHeight = xml.xmlAttr("android:viewportHeight")?.toFloatOrNull() ?: return null
    if (viewportWidth <= 0f || viewportHeight <= 0f) return null

    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(sizePx / viewportWidth, sizePx / viewportHeight)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    var depth = 0
    for (tag in VECTOR_TAG_REGEX.findAll(xml)) {
        val closing = tag.groupValues[1] == "/"
        val name = tag.groupValues[2]
        val attributes = tag.groupValues[3]
        when {
            name == "group" && closing -> if (depth > 0) {
                canvas.restore()
                depth--
            }
            name == "group" -> {
                canvas.save()
                depth++
                val pivotX = attributes.xmlAttr("android:pivotX")?.toFloatOrNull() ?: 0f
                val pivotY = attributes.xmlAttr("android:pivotY")?.toFloatOrNull() ?: 0f
                canvas.translate(
                    attributes.xmlAttr("android:translateX")?.toFloatOrNull() ?: 0f,
                    attributes.xmlAttr("android:translateY")?.toFloatOrNull() ?: 0f,
                )
                canvas.rotate(
                    attributes.xmlAttr("android:rotation")?.toFloatOrNull() ?: 0f,
                    pivotX,
                    pivotY,
                )
                canvas.scale(
                    attributes.xmlAttr("android:scaleX")?.toFloatOrNull() ?: 1f,
                    attributes.xmlAttr("android:scaleY")?.toFloatOrNull() ?: 1f,
                    pivotX,
                    pivotY,
                )
            }
            name == "path" && !closing -> {
                val data = attributes.xmlAttr("android:pathData") ?: continue
                val fill = attributes.xmlAttr("android:fillColor") ?: continue
                if (fill.startsWith("@") || fill.startsWith("?")) continue
                val colour = parseColourLiteral(fill) ?: continue
                val alpha = attributes.xmlAttr("android:fillAlpha")?.toFloatOrNull() ?: 1f
                val path = try {
                    PathParser.createPathFromPathData(data)
                } catch (_: Exception) {
                    null
                } ?: continue
                if (attributes.xmlAttr("android:fillType").equals("evenOdd", ignoreCase = true)) {
                    path.fillType = Path.FillType.EVEN_ODD
                }
                paint.color = colour
                paint.alpha = (Color.alpha(colour) * alpha).toInt().coerceIn(0, 255)
                canvas.drawPath(path, paint)
            }
        }
    }
    while (depth > 0) {
        canvas.restore()
        depth--
    }
    return if (bitmap.isFullyTransparent()) {
        bitmap.recycle()
        null
    } else {
        bitmap
    }
}

private fun String.xmlAttr(name: String): String? =
    Regex("""${Regex.escape(name)}\s*=\s*"([^"]*)"""").find(this)?.groupValues?.get(1)