package app.orchard.tv.wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.settings.ClockHours
import app.orchard.tv.settings.Effects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Imports a CleanYourTV theme (github.com/Gathin23/cleanyourtv, themes/<name>/): a folder with a
 * config.json and a wallpaper.jpg or a wallpapers/ collection, sent from the phone as one zip.
 * Only the look is taken over, and only where Aerial has a setting that means the same; keys about
 * the launcher's behaviour (inputs, keys, dock packages) are skipped. Nothing is downloaded.
 */
object ThemeImport {
    private const val TAG = "AerialTheme"
    private const val MAX_PICTURES = 30
    private const val MAX_ENTRY = 40L * 1024 * 1024
    private val PICTURE = Regex("""\.(jpe?g|png|webp)$""", RegexOption.IGNORE_CASE)

    /** What a theme's config.json asks of Aerial; null where it says nothing Aerial can use. */
    data class Plan(
        val columns: Int? = null,
        val oneRow: Boolean? = null,
        val plate: Boolean? = null,
        val clockHours: ClockHours? = null,
        val allNames: Boolean? = null,
        val effects: Effects? = null,
        val photoMinutes: Int? = null,
        val wallpaper: Boolean = true,
        val background: Int? = null,
        val dim: Int = 0,
        val skipped: List<String> = emptyList(),
    )

    private val USED = setOf(
        "columns", "single_row", "rows_below_dock", "dock_row", "dock_glass", "dock_band", "clock_format",
        "always_show_names", "advanced_effects", "reduced_motion", "animations", "wallpaper",
        "wallpaper_rotation_minutes", "wallpaper_order", "wallpaper_dim", "background_color",
    )

    fun parse(json: JSONObject): Plan {
        fun bool(key: String): Boolean? = if (json.has(key)) json.optBoolean(key) else null
        fun int(key: String): Int? = if (json.has(key)) json.optInt(key) else null
        val columns = int("columns")?.coerceIn(AerialSettings.HOME_COLUMNS.first, AerialSettings.HOME_COLUMNS.last)
        val oneRow = bool("single_row")?.takeIf { it } ?: int("rows_below_dock")?.let { it == 0 } ?: bool("single_row")
        val plate = bool("dock_glass") ?: bool("dock_band")
        val clock = when (json.optString("clock_format", "")) {
            "12" -> ClockHours.H12
            "24" -> ClockHours.H24
            "system" -> ClockHours.System
            else -> null
        }
        val effects = when {
            bool("reduced_motion") == true || bool("animations") == false -> Effects.Lite
            bool("advanced_effects") == true -> Effects.Full
            bool("advanced_effects") == false -> Effects.Lite
            else -> null
        }
        // CleanYourTV takes any number of minutes; Aerial offers a day, an hour, 15, 5 and 1.
        val minutes = int("wallpaper_rotation_minutes")?.takeIf { it > 0 }?.let { m ->
            AerialSettings.PHOTO_MINUTES.minByOrNull { kotlin.math.abs(it - m) }
        }
        val background = json.optString("background_color", "").takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) }
            ?.let { Color.parseColor(it) }
        val skipped = json.keys().asSequence().filter { it !in USED }.sorted().toList()
        return Plan(
            columns = columns, oneRow = oneRow, plate = plate, clockHours = clock,
            allNames = bool("always_show_names"), effects = effects, photoMinutes = minutes,
            wallpaper = bool("wallpaper") ?: true, background = background,
            dim = (int("wallpaper_dim") ?: 0).coerceIn(0, 90), skipped = skipped,
        )
    }

    data class Result(val pictures: Int, val applied: List<String>, val skipped: List<String>)

    /** Reads the zip, stores its pictures as My Photos and applies the plan. Null when it is not a theme. */
    suspend fun import(zip: File): Result? {
        val (config, pictures) = withContext(Dispatchers.IO) { read(zip) } ?: return null
        val plan = runCatching { parse(JSONObject(config)) }.getOrElse { Log.w(TAG, "config.json", it); return null }
        val ids = mutableListOf<String>()
        val sources = if (plan.wallpaper) pictures else emptyList()
        for (bytes in sources) {
            val prepared = withContext(Dispatchers.Default) { prepare(bytes, plan.dim) } ?: continue
            Wallpapers.addPhoto(ByteArrayInputStream(prepared))?.let(ids::add)
        }
        // A theme with no picture is its background colour alone (minimal, onyx).
        if (ids.isEmpty() && plan.background != null) {
            val solid = withContext(Dispatchers.Default) { solid(plan.background) }
            Wallpapers.addPhoto(ByteArrayInputStream(solid))?.let(ids::add)
        }
        val applied = mutableListOf<String>()
        when {
            ids.size > 1 -> { Wallpapers.select(Wallpapers.ROTATE_PHOTOS); applied += "wallpapers" }
            ids.size == 1 -> { Wallpapers.select(ids.first()); applied += "wallpaper" }
        }
        plan.photoMinutes?.let { AerialSettings.choosePhotoMinutes(it); applied += "wallpaper_rotation_minutes" }
        plan.columns?.let { AerialSettings.chooseHomeColumns(it); applied += "columns" }
        plan.oneRow?.let { AerialSettings.chooseOneRowHome(it); applied += "rows" }
        plan.plate?.let { AerialSettings.chooseHomePlate(it); applied += "dock" }
        plan.clockHours?.let { AerialSettings.chooseClockHours(it); applied += "clock_format" }
        plan.allNames?.let { AerialSettings.chooseShowAllNames(it); applied += "always_show_names" }
        plan.effects?.let { AerialSettings.chooseEffects(it); applied += "effects" }
        Log.i(TAG, "imported ${ids.size} pictures, applied $applied, skipped ${plan.skipped}")
        return Result(ids.size, applied, plan.skipped)
    }

    /** config.json and the theme's pictures, wherever the folder sits in the zip. */
    private fun read(zip: File): Pair<String, List<ByteArray>>? {
        var config: String? = null
        val pictures = sortedMapOf<String, ByteArray>()
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.replace('\\', '/')
                val base = name.substringAfterLast('/')
                if (e.isDirectory || name.contains("__MACOSX") || base.startsWith(".")) continue
                val wanted = base == "config.json" ||
                    (PICTURE.containsMatchIn(base) && !base.startsWith("screenshot") && pictures.size < MAX_PICTURES)
                if (!wanted) continue
                val bytes = readLimited(z) ?: continue
                if (base == "config.json") { if (config == null) config = String(bytes) } else pictures[name] = bytes
            }
        }
        return config?.let { it to pictures.values.toList() }
    }

    private fun readLimited(z: ZipInputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = z.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_ENTRY) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** The picture with the theme's dimming baked in, as a JPEG; the original bytes when no dimming. */
    private fun prepare(bytes: ByteArray, dim: Int): ByteArray? {
        if (dim <= 0) return bytes
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2560) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        Canvas(bmp).drawColor(Color.argb(dim * 255 / 100, 0, 0, 0))
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it); bmp.recycle() }.toByteArray()
    }

    private fun solid(color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.RGB_565)
        bmp.eraseColor(color)
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it); bmp.recycle() }.toByteArray()
    }
}
