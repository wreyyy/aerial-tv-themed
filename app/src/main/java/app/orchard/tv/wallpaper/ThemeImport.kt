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
import java.io.InputStream
import java.io.OutputStream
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
    // Unpacked, all pictures together: a zip that inflates past this (a zip bomb) stops there.
    private const val MAX_TOTAL = 200L * 1024 * 1024
    // Inflated bytes read from the whole zip, skipped entries included (ZipInputStream inflates an entry it skips), so a zip bomb stops here.
    private const val MAX_SCAN = 400L * 1024 * 1024
    private const val MAX_CONFIG = 1L * 1024 * 1024
    private val PICTURE = Regex("""\.(jpe?g|png|webp)$""", RegexOption.IGNORE_CASE)

    private class Budget(private val input: InputStream, private var left: Long) : InputStream() {
        var spent = false; private set
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) { spent = true; return -1 }
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
    }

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
        // The pictures are unpacked to files one by one, never all held in memory at once.
        val dir = File(zip.parentFile, "theme-${System.nanoTime()}")
        try {
            return import(zip, dir)
        } finally {
            withContext(Dispatchers.IO) { dir.deleteRecursively() }
        }
    }

    private suspend fun import(zip: File, dir: File): Result? {
        val (config, pictures) = withContext(Dispatchers.IO) { dir.mkdirs(); read(zip, dir) } ?: return null
        val plan = runCatching { parse(JSONObject(config)) }.getOrElse { Log.w(TAG, "config.json", it); return null }
        val ids = mutableListOf<String>()
        val sources = if (plan.wallpaper) pictures else emptyList()
        for (file in sources) {
            val prepared = withContext(Dispatchers.Default) { prepare(file, plan.dim) } ?: continue
            prepared.use { Wallpapers.addPhoto(it) }?.let(ids::add)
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

    /** config.json and the theme's pictures (unpacked into [dir]), wherever the folder sits in the zip. */
    internal fun read(zip: File, dir: File, scanLimit: Long = MAX_SCAN): Pair<String, List<File>>? {
        var config: String? = null
        val pictures = sortedMapOf<String, File>()
        var left = MAX_TOTAL
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            val src = Budget(z, scanLimit)
            val drain = ByteArray(64 * 1024)
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                val name = e.name.replace('\\', '/')
                val base = name.substringAfterLast('/')
                var pictureForEntry: Pair<String, File>? = null
                var configForEntry = false
                if (!name.contains("__MACOSX") && !base.startsWith(".")) {
                    if (base == "config.json") {
                        if (config == null) {
                            val out = ByteArrayOutputStream()
                            if (copyLimited(src, out, MAX_CONFIG) >= 0) {
                                config = out.toString("UTF-8")
                                configForEntry = true
                            }
                        }
                    } else if (
                        PICTURE.containsMatchIn(base) && !base.startsWith("screenshot") &&
                        pictures.size < MAX_PICTURES && left > 0 && name !in pictures
                    ) {
                        // Named by its place in the zip, never by its path: nothing is written outside [dir].
                        val file = File(dir, "${pictures.size}.bin")
                        val n = file.outputStream().use { copyLimited(src, it, minOf(MAX_ENTRY, left)) }
                        if (n < 0) {
                            file.delete()
                            if (left < MAX_ENTRY) left = 0
                        } else {
                            left -= n
                            pictures[name] = file
                            pictureForEntry = name to file
                        }
                    }
                }
                while (src.read(drain) >= 0) {}
                if (src.spent) {
                    pictureForEntry?.let { (pictureName, file) ->
                        file.delete()
                        pictures.remove(pictureName)
                    }
                    if (configForEntry) config = null
                    break
                }
            }
        }
        return config?.let { it to pictures.values.toList() }
    }

    /** Bytes copied, or -1 when the entry is longer than [limit]. */
    private fun copyLimited(input: InputStream, out: OutputStream, limit: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) return total
            total += n
            if (total > limit) return -1
            out.write(buf, 0, n)
        }
    }

    /** The picture with the theme's dimming baked in, as a JPEG; the original file when no dimming. */
    private fun prepare(file: File, dim: Int): InputStream? {
        if (dim <= 0) return file.inputStream()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2560) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true }
        val bmp = BitmapFactory.decodeFile(file.path, opts) ?: return null
        Canvas(bmp).drawColor(Color.argb(dim * 255 / 100, 0, 0, 0))
        val jpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it); bmp.recycle() }.toByteArray()
        return ByteArrayInputStream(jpeg)
    }

    private fun solid(color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.RGB_565)
        bmp.eraseColor(color)
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it); bmp.recycle() }.toByteArray()
    }
}
