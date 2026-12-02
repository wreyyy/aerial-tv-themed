package app.orchard.tv.wallpaper

import app.orchard.tv.settings.ClockHours
import app.orchard.tv.settings.Effects
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ThemeImportTest {
    @Test
    fun glassThemeMapsItsLook() {
        val plan = ThemeImport.parse(JSONObject("""
            {"dock_apps":["com.netflix.ninja"],"background_color":"#090C14","wallpaper":true,
             "dock_glass":true,"advanced_effects":true,"columns":8,"rows_below_dock":0,
             "clock_format":"24","wallpaper_rotation_minutes":20,"wallpaper_dim":30}
        """))
        assertEquals(6, plan.columns)
        assertEquals(true, plan.oneRow)
        assertEquals(true, plan.plate)
        assertEquals(ClockHours.H24, plan.clockHours)
        assertEquals(Effects.Full, plan.effects)
        assertEquals(15, plan.photoMinutes)
        assertEquals(30, plan.dim)
        assertEquals(0xFF090C14.toInt(), plan.background)
        assertTrue("dock_apps" in plan.skipped)
    }

    @Test
    fun emptyConfigChangesNothing() {
        val plan = ThemeImport.parse(JSONObject("{}"))
        assertNull(plan.columns)
        assertNull(plan.oneRow)
        assertNull(plan.effects)
        assertNull(plan.background)
        assertEquals(0, plan.dim)
    }

    @Test
    fun explicitSingleRowFalseCanBeOverriddenByRowsBelowDock() {
        assertEquals(false, ThemeImport.parse(JSONObject("""{"single_row":false}""")).oneRow)
        assertEquals(
            true,
            ThemeImport.parse(JSONObject("""{"single_row":false,"rows_below_dock":0}""")).oneRow,
        )
    }

    @Test
    fun reducedMotionWinsOverEffects() {
        val plan = ThemeImport.parse(JSONObject("""{"advanced_effects":true,"reduced_motion":true,"columns":3}"""))
        assertEquals(Effects.Lite, plan.effects)
        assertEquals(4, plan.columns)
    }
}
