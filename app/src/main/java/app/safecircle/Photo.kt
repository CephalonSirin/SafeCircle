package app.safecircle

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.File

// ---- Rules (Android-free, unit-tested) ----

/*
 * Profile pictures (M13). Shared with everyone paired, over the internet only (never a text): a 96 x 96 JPEG, sealed
 * like any message (type Q, body "j=<base64url jpeg>") at its own fixed size, in relay box p (r/<room>/p/<dir>/x),
 * overwritten on every change and deleted when the picture is removed or the person is. The message time is when
 * the picture was picked, so the same picture put back after a restart is not "new".
 */
object Photo {
    const val PLAIN = 6146 // sealed: nonce 12 + 6146 + tag 16 = 6174 bytes = 8232 base64 chars. The database rules check that length.
    const val SIZE = 96 // px, square
    const val MAX_BYTES = 4500 // the JPEG: its base64 (6000 chars) plus "Q <id> <time> j=" fits PLAIN
    const val MAX_SIDE = 256 // a received picture bigger than this is refused before it's decoded
    private const val FUTURE_S = 10 * 60L

    fun body(jpeg: ByteArray): String {
        require(jpeg.size <= MAX_BYTES)
        return "j=" + b64(jpeg)
    }

    /** A genuine picture newer than the one kept ([kept] = its time, 0 = none), as JPEG bytes; else null. */
    fun accept(m: Message?, kept: Long, nowS: Long): ByteArray? {
        if (m == null || m.type != 'Q' || m.time <= kept || m.time > nowS + FUTURE_S) return null
        val j = fields(m.body)?.takeIf { it.size == 1 }?.get("j") ?: return null
        val bytes = runCatching { b64d(j) }.getOrNull() ?: return null
        return bytes.takeIf { it.size in 4..MAX_BYTES && jpeg(it) }
    }

    fun jpeg(b: ByteArray) = b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    /** What a received picture may measure before anyone decodes it. */
    fun sideOk(w: Int, h: Int) = w in 1..MAX_SIDE && h in 1..MAX_SIDE

    /** The centred square of a [w] x [h] picture: left, top, side. */
    fun square(w: Int, h: Int): IntArray {
        val s = minOf(w, h)
        return intArrayOf((w - s) / 2, (h - s) / 2, s)
    }

    /** Decode in steps of two while the shorter side stays at least [target], so a 50 MP photo never fills memory. */
    fun sample(w: Int, h: Int, target: Int = SIZE * 2): Int {
        var n = 1
        while (minOf(w, h) / (n * 2) >= target) n *= 2
        return n
    }
}

// ---- Android glue ----

/** The picture at [uri], its shorter side about [target] px or less than twice that ([Photo.sample]). Null if it isn't one. */
internal fun decodeSampled(c: Context, uri: Uri, target: Int): Bitmap? {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    c.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
    val opts = BitmapFactory.Options().apply { inSampleSize = Photo.sample(o.outWidth, o.outHeight, target) }
    return c.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
}

/** Picture files: own one in photos/me.jpg, each person's in photos/<id>.jpg ("main" for the first person). */
object Photos {
    private val cache = LruCache<String, Bitmap>(24) // decoded pictures and map pins, by file, change time and size

    private fun dir(c: Context) = File(c.filesDir, "photos")
    fun mine(c: Context) = File(dir(c), "me.jpg")
    fun of(c: Context, id: String) = File(dir(c), "${id.ifEmpty { "main" }}.jpg")

    /**
     * The picked picture, small: decoded sampled (software, so nothing odd ends up in GPU memory), centre square,
     * 96 x 96, JPEG at the best quality under [Photo.MAX_BYTES]. Re-encoding drops every bit of EXIF, GPS included.
     */
    fun make(c: Context, uri: Uri): ByteArray? = runCatching {
        val big = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                d.setTargetSampleSize(Photo.sample(info.size.width, info.size.height))
            }
        } else { // ponytail: Android 8-9 ignore the camera's rotation tag; ImageDecoder (9+) applies it
            decodeSampled(c, uri, Photo.SIZE * 2) ?: return null
        }
        val (x, y, s) = Photo.square(big.width, big.height).let { Triple(it[0], it[1], it[2]) }
        val small = Bitmap.createScaledBitmap(Bitmap.createBitmap(big, x, y, s, s), Photo.SIZE, Photo.SIZE, true)
        (90 downTo 30 step 10).firstNotNullOfOrNull { q ->
            ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray().takeIf { it.size <= Photo.MAX_BYTES }
        }
    }.getOrNull()

    /** Sets (or with null removes) this phone's picture and tells everyone paired. */
    fun setMine(c: Context, jpeg: ByteArray?) {
        if (jpeg == null) mine(c).delete() else write(mine(c), jpeg)
        c.prefs().edit(commit = true) { if (jpeg == null) remove("photoAt") else putLong("photoAt", Messages.now()) }
        RelayLink.sendPhoto(c)
    }

    /** The sealed body of this phone's picture with its time, or null when there is none. */
    fun outgoing(c: Context): Pair<String, Long>? {
        val at = c.prefs().getLong("photoAt", 0)
        val f = mine(c)
        if (at == 0L || !f.exists()) return null
        return runCatching { Photo.body(f.readBytes()) to at }.getOrNull()
    }

    /** Pictures arriving, and removals, one at a time in order: a quick set-then-remove never ends with the stale one. */
    val queue = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)

    /** What arrived in [person]'s box p: [m] opened with their key (null if it didn't open), [gone] = the node was deleted. */
    fun received(c: Context, person: String, m: Message?, gone: Boolean) {
        val p = People.get(c.prefs(), person)
        if (!Pairing.isConfirmed(p)) return
        if (gone) {
            of(c, person).delete()
            p.edit { remove("partnerPhoto") }
            return
        }
        val bytes = Photo.accept(m, p.getLong("partnerPhoto", 0), Messages.now()) ?: return
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (!Photo.sideOk(o.outWidth, o.outHeight)) return // checked before decoding anything
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return // and it must really be a picture
        write(of(c, person), bytes)
        p.edit { putLong("partnerPhoto", m!!.time) } // Home redraws
    }

    fun forget(c: Context, person: String) {
        of(c, person).delete()
    }

    /** Everything, for Reset. */
    fun wipe(c: Context) {
        dir(c).deleteRecursively()
        cache.evictAll()
    }

    private fun write(f: File, bytes: ByteArray) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        tmp.renameTo(f) // whole picture or the old one, never half
    }

    // [rev] = the picture's time from prefs (photoAt / partnerPhoto), so a new picture is never mistaken for the old one.
    private fun key(f: File, rev: Long, px: Int) = "${f.path}:$rev:$px"

    /** The picture in [f] (null if none), decoded once and kept. Bounds are checked first, as for a received one. */
    fun load(f: File?, rev: Long): Bitmap? {
        if (f == null || !f.exists()) return null
        val k = key(f, rev, 0)
        cache.get(k)?.let { return it }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (!Photo.sideOk(o.outWidth, o.outHeight)) return null
        return BitmapFactory.decodeFile(f.path)?.also { cache.put(k, it) }
    }

    /** Only from the cache: what [load] would give without touching the disk, for a first frame. */
    fun cached(f: File?, rev: Long): Bitmap? = f?.let { cache.get(key(it, rev, 0)) }

    /** The picture as a round map pin [px] across (the status ring is drawn by the map around it). */
    fun pin(f: File?, rev: Long, px: Int): Bitmap? {
        val src = load(f, rev) ?: return null
        val k = key(f!!, rev, px)
        cache.get(k)?.let { return it }
        val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val scale = px.toFloat() / src.width
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(Matrix().apply { setScale(scale, scale) }) }
        }
        android.graphics.Canvas(out).drawCircle(px / 2f, px / 2f, px / 2f, paint)
        cache.put(k, out)
        return out
    }
}
