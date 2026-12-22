package com.looker.droidify.github

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApkVariantsTest {

    private val arm64Device = listOf("arm64-v8a", "armeabi-v7a", "armeabi")

    @Test
    fun `detects abi spellings accurately without false positives inside words`() {
        assertEquals("arm64-v8a", ApkVariants.abiOf("arm64_ChromePublic.apk"))
        assertEquals("arm64-v8a", ApkVariants.abiOf("app-aarch64-release.apk"))
        assertEquals("arm64-v8a", ApkVariants.abiOf("app-arm64_v8a.apk"))
        assertEquals("armeabi-v7a", ApkVariants.abiOf("app-armv7.apk"))
        assertEquals("armeabi-v7a", ApkVariants.abiOf("app-armhf.apk"))
        assertEquals("armeabi-v7a", ApkVariants.abiOf("arm_ChromePublic.apk"))
        assertEquals("x86_64", ApkVariants.abiOf("app-amd64.apk"))
        assertEquals("x86_64", ApkVariants.abiOf("x64_ChromePublic.apk"))
        assertEquals("x86", ApkVariants.abiOf("app-i686.apk"))
        assertEquals("x86", ApkVariants.abiOf("app-i386.apk"))
        assertNull(ApkVariants.abiOf("app-universal.apk"))
        assertNull(ApkVariants.abiOf("app-noarch.apk"))
        assertNull(ApkVariants.abiOf("farm-helper-1.2.apk"))
        assertNull(ApkVariants.abiOf("alarm-clock-v2.0.apk"))
    }

    @Test
    fun `extracts flavor tokens and identifies development builds`() {
        assertEquals(listOf("foss", "tv"), ApkVariants.extractFlavorTokens("App-1.0.0-foss-tv-arm64-v8a.apk"))
        assertEquals(listOf("play"), ApkVariants.extractFlavorTokens("App-2.0-play.apk"))
        assertEquals(listOf("fdroid", "libre"), ApkVariants.extractFlavorTokens("app-fdroid-libre.apk"))
        assertTrue(ApkVariants.isDevelopmentBuild("app-debug.apk"))
        assertTrue(ApkVariants.isDevelopmentBuild("app-unsigned-arm64.apk"))
        assertFalse(ApkVariants.isDevelopmentBuild("debugger-1.0.apk"))
        assertFalse(ApkVariants.isDevelopmentBuild("Magisk-v30.7.apk"))
    }

    @Test
    fun `strips build ids and abis while preserving app variant name`() {
        assertEquals("ChromePublic", ApkVariants.stripAbiAndBuildIds("arm64_ChromePublic.apk"))
        assertEquals("App", ApkVariants.stripAbiAndBuildIds("App-818d75bb-universal.apk"))
        assertEquals("KOReader", ApkVariants.stripAbiAndBuildIds("KOReader-g21cc368-arm64-v8a.apk"))
    }

    @Test
    fun `analyzes variants and disambiguates numeric suffixes`() {
        val assets = listOf(
            GitHubAsset(id = 1, name = "termux-app_v0.118.0_arm64-v8a-android-5.apk"),
            GitHubAsset(id = 2, name = "termux-app_v0.118.0_arm64-v8a-android-7.apk"),
            GitHubAsset(id = 3, name = "termux-app_v0.118.0_x86_64-android-7.apk"),
        )

        val variants = ApkVariants.analyze(assets, arm64Device)

        assertEquals(3, variants.size)
        assertTrue(variants[0].compatible)
        assertTrue(variants[1].compatible)
        assertFalse(variants[2].compatible)
        assertEquals(listOf("android-5"), variants[0].words)
        assertEquals(listOf("android-7"), variants[1].words)
        assertEquals(emptyList(), variants[2].words)
    }

    @Test
    fun `sortKey ranks primary abi over universal and release over debug`() {
        val arm64 = ApkVariants.sortKey("Magisk-v30.7-arm64-v8a.apk", "arm64-v8a", arm64Device, "v30.7")
        val armv7 = ApkVariants.sortKey("Magisk-v30.7-armeabi-v7a.apk", "armeabi-v7a", arm64Device, "v30.7")
        val universalRelease = ApkVariants.sortKey("Magisk-v30.7.apk", null, arm64Device, "v30.7")
        val universalDebug = ApkVariants.sortKey("app-debug.apk", null, arm64Device, "v30.7")

        assertTrue(arm64 < armv7)
        assertTrue(armv7 < universalRelease)
        assertTrue(universalRelease < universalDebug)
    }
}