package com.wizard.wmb.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassMaterialFallbackTest {

    @Test
    fun `fallback tokens are translucent and request blur`() {
        for (tokens in listOf(LightGlassBarTokens, DarkGlassBarTokens)) {
            assertTrue(tokens.fallbackColor.alpha in 0.5f..0.8f)
            assertTrue(tokens.fallbackBlurRadius.value > 0f)
        }
    }

    @Test
    fun `light fallback is lighter than dark fallback`() {
        assertTrue(LightGlassBarTokens.fallbackColor.red > DarkGlassBarTokens.fallbackColor.red)
        assertTrue(LightGlassBarTokens.fallbackColor.blue > DarkGlassBarTokens.fallbackColor.blue)
    }
}
