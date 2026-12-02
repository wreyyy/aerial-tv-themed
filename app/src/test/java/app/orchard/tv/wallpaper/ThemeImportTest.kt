package app.orchard.tv.wallpaper

import app.orchard.tv.settings.ClockHours
import app.orchard.tv.settings.Effects
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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

    private fun zip(vararg entries: Pair<String, Long>): File {
        val f = File.createTempFile("theme", ".zip")
        ZipOutputStream(f.outputStream()).use { z ->
            for ((name, size) in entries) {
                z.putNextEntry(ZipEntry(name))
                if (name.endsWith("config.json")) z.write("""{"columns":5}""".toByteArray())
                else {
                    val chunk = ByteArray(1024 * 1024)
                    var left = size
                    while (left > 0) { val n = minOf(left, chunk.size.toLong()).toInt(); z.write(chunk, 0, n); left -= n }
                }
                z.closeEntry()
            }
        }
        return f
    }

    @Test
    fun oversizedPicturesAreSkippedAndNothingLeavesTheFolder() {
        val dir = Files.createTempDirectory("theme").toFile()
        val zip = zip("t/config.json" to 0L, "t/huge.jpg" to 41L * 1024 * 1024, "../../evil.jpg" to 10L, "t/a.jpg" to 10L)
        val (config, pictures) = ThemeImport.read(zip, dir)!!
        assertTrue(config.contains("columns"))
        assertEquals(2, pictures.size)
        assertTrue(pictures.all { it.parentFile == dir && it.length() == 10L })
        assertEquals(2, dir.listFiles()!!.size)
        zip.delete(); dir.deleteRecursively()
    }

    @Test
    fun unpackingStopsAtTheTotalLimit() {
        val dir = Files.createTempDirectory("theme").toFile()
        val big = 39L * 1024 * 1024
        val zip = zip("config.json" to 0L, *Array(8) { "w/$it.jpg" to big })
        val (_, pictures) = ThemeImport.read(zip, dir)!!
        assertEquals(5, pictures.size)
        assertTrue(pictures.sumOf { it.length() } <= 200L * 1024 * 1024)
        zip.delete(); dir.deleteRecursively()
    }

    @Test
    fun configAfterTheTotalLimitIsStillRead() {
        val dir = Files.createTempDirectory("theme").toFile()
        val zip = zip(*Array(8) { "w/$it.jpg" to 39L * 1024 * 1024 }, "config.json" to 0L)
        val (config, pictures) = ThemeImport.read(zip, dir)!!
        assertTrue(config.contains("columns"))
        assertEquals(5, pictures.size)
        assertEquals(5, dir.listFiles()!!.size)
        zip.delete(); dir.deleteRecursively()
    }

    @Test
    fun scanningStopsAtTheScanLimit() {
        val dir = Files.createTempDirectory("theme").toFile()
        val zip = zip("config.json" to 0L, "a.txt" to 10L * 1024 * 1024, "b.jpg" to 10L)
        val (config, pictures) = ThemeImport.read(zip, dir, scanLimit = 5L * 1024 * 1024)!!
        assertTrue(config.contains("columns"))
        assertTrue(pictures.isEmpty())
        assertEquals(0, dir.listFiles()!!.size)
        zip.delete(); dir.deleteRecursively()
    }

    @Test
    fun configPastTheScanLimitIsNotRead() {
        val dir = Files.createTempDirectory("theme").toFile()
        val zip = zip("a.jpg" to 10L, "skip.txt" to 10L * 1024 * 1024, "config.json" to 0L)
        assertNull(ThemeImport.read(zip, dir, scanLimit = 5L * 1024 * 1024))
        zip.delete(); dir.deleteRecursively()
    }
}
