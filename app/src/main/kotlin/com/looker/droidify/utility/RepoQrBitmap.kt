package com.looker.droidify.utility

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Generates sharp dark-on-white QR code bitmaps with a standard 4-module quiet zone
 * so scanners read reliably across light, dark, and AMOLED themes.
 */
object RepoQrBitmap {

    private const val QUIET_ZONE_MODULES = 4

    fun encodeMatrix(content: String): BitMatrix = QRCodeWriter().encode(
        content,
        BarcodeFormat.QR_CODE,
        0,
        0,
        mapOf(
            EncodeHintType.MARGIN to 0,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        ),
    )

    fun generate(content: String, targetSizePx: Int): Bitmap {
        val matrix = encodeMatrix(content)
        val totalWidthModules = matrix.width + 2 * QUIET_ZONE_MODULES
        val totalHeightModules = matrix.height + 2 * QUIET_ZONE_MODULES
        val modulePx = (targetSizePx / maxOf(totalWidthModules, totalHeightModules)).coerceAtLeast(1)
        val widthPx = totalWidthModules * modulePx
        val heightPx = totalHeightModules * modulePx

        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        val paint = Paint().apply {
            color = Color.BLACK
            isAntiAlias = false
            style = Paint.Style.FILL
        }

        for (y in 0 until matrix.height) {
            val top = ((y + QUIET_ZONE_MODULES) * modulePx).toFloat()
            val bottom = top + modulePx
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) {
                    val left = ((x + QUIET_ZONE_MODULES) * modulePx).toFloat()
                    canvas.drawRect(left, top, left + modulePx, bottom, paint)
                }
            }
        }
        return bitmap
    }
}