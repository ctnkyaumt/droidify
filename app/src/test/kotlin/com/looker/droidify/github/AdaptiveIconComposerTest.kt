package com.looker.droidify.github

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AdaptiveIconComposerTest {

    @Test
    fun `findAdaptiveIconPath prefers declared icon, ic_launcher, anydpi, and main source set`() {
        val paths = listOf(
            "app/src/debug/res/mipmap-anydpi-v26/ic_launcher.xml",
            "app/src/main/res/mipmap-v26/ic_launcher.xml",
            "app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml",
            "app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml",
            "app/src/main/res/drawable-v26/custom_icon.xml",
        )

        assertEquals(
            "app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml",
            findAdaptiveIconPath(paths),
        )
        assertEquals(
            "app/src/main/res/drawable-v26/custom_icon.xml",
            findAdaptiveIconPath(paths, declaredIcon = "custom_icon"),
        )
    }

    @Test
    fun `findAdaptiveIconPath finds drawable-only adaptive icon and ignores non-xml`() {
        val paths = listOf(
            "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png",
            "app/core/src/main/res/drawable-v26/ic_launcher.xml",
        )

        assertEquals(
            "app/core/src/main/res/drawable-v26/ic_launcher.xml",
            findAdaptiveIconPath(paths),
        )
        assertNull(findAdaptiveIconPath(listOf("app/src/main/res/mipmap-xxxhdpi/ic_launcher.png")))
    }

    @Test
    fun `parseAdaptiveIcon strips xml comments and extracts background and foreground`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!-- <background android:drawable="@color/wrong"/> -->
            <adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
                <background android:drawable="@color/ic_launcher_background" />
                <foreground android:drawable="@drawable/ic_launcher_foreground" />
            </adaptive-icon>
        """.trimIndent()

        val layers = parseAdaptiveIcon(xml)

        assertNotNull(layers)
        assertEquals("@color/ic_launcher_background", layers.background)
        assertEquals("@drawable/ic_launcher_foreground", layers.foreground)
    }

    @Test
    fun `extractSolidShapeColorRef accepts flat rectangle shapes and rejects gradients or strokes`() {
        val flat = """
            <shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
                <solid android:color="@color/bg_teal" />
            </shape>
        """.trimIndent()
        val gradient = """
            <shape xmlns:android="http://schemas.android.com/apk/res/android">
                <solid android:color="#ff0000" />
                <gradient android:startColor="#000" android:endColor="#fff" />
            </shape>
        """.trimIndent()
        val stroked = """
            <shape xmlns:android="http://schemas.android.com/apk/res/android">
                <solid android:color="#00ff00" />
                <stroke android:width="2dp" android:color="#000000" />
            </shape>
        """.trimIndent()

        assertEquals("@color/bg_teal", extractSolidShapeColorRef(flat))
        assertNull(extractSolidShapeColorRef(gradient))
        assertNull(extractSolidShapeColorRef(stroked))
    }

    @Test
    fun `extractColorValue and parseColourLiteral resolve color references and short hex forms`() {
        val colorsXml = """
            <resources>
                <!-- <color name="ic_launcher_background">#000000</color> -->
                <color name="ic_launcher_background">@color/brand_teal</color>
                <color name="brand_teal">#0f8</color>
            </resources>
        """.trimIndent()

        assertEquals("@color/brand_teal", extractColorValue(colorsXml, "ic_launcher_background"))
        assertEquals("#0f8", extractColorValue(colorsXml, "brand_teal"))
        assertEquals(0xFF00FF88.toInt(), parseColourLiteral("#0f8"))
        assertEquals(0x88FF8800.toInt(), parseColourLiteral("#8f80"))
        assertEquals(0xFF123456.toInt(), parseColourLiteral("#123456"))
        assertEquals(0x80123456.toInt(), parseColourLiteral("#80123456"))
        assertEquals(0xFFFFFFFF.toInt(), parseColourLiteral("white"))
        assertNull(parseColourLiteral("#12"))
    }

    @Test
    fun `extractVectorPaths extracts pathData, fillColor, fillAlpha, and fillType`() {
        val vectorXml = """
            <vector xmlns:android="http://schemas.android.com/apk/res/android"
                android:width="108dp"
                android:height="108dp"
                android:viewportWidth="108"
                android:viewportHeight="108">
                <group android:scaleX="0.8" android:scaleY="0.8">
                    <path
                        android:pathData="M10,10 L90,10 L90,90 Z"
                        android:fillColor="#fff"
                        android:fillAlpha="0.5"
                        android:fillType="evenOdd" />
                    <path
                        android:pathData="M0,0 L1,1"
                        android:strokeColor="#000" />
                </group>
            </vector>
        """.trimIndent()

        val paths = extractVectorPaths(vectorXml)

        assertEquals(
            listOf(
                VectorPathSpec(
                    pathData = "M10,10 L90,10 L90,90 Z",
                    fillColor = "#fff",
                    fillAlpha = 0.5f,
                    evenOdd = true,
                ),
            ),
            paths,
        )
    }
}