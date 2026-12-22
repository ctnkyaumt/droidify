package com.looker.droidify.utility.common

import kotlin.test.Test
import kotlin.test.assertEquals

class SdkCheckTest {

    @Test
    fun `sdkLabel returns known Android version names including 20`() {
        assertEquals("4.4", sdkLabel(19))
        assertEquals("4.4W", sdkLabel(20))
        assertEquals("5.0", sdkLabel(21))
        assertEquals("14", sdkLabel(34))
        assertEquals("17", sdkLabel(37))
    }

    @Test
    fun `sdkLabel falls back to raw API level for unknown SDK versions`() {
        assertEquals("0", sdkLabel(0))
        assertEquals("99", sdkLabel(99))
        assertEquals("-1", sdkLabel(-1))
    }
}