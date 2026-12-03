package id.my.rencanakita.photobooth

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.view.TextureView
import org.json.JSONObject

/**
 * Live view Canon digambar langsung oleh Android (seperti aplikasi native): ambil frame lewat USB,
 * decode dengan BitmapFactory (bitmap dipakai ulang), lalu gambar ke TextureView di belakang WebView.
 * Halaman web dibuat tembus pandang di area kamera, jadi hitung mundur dan tombol tetap tampil di atasnya.
 * Tiap 3 frame juga ditulis ke live.jpg agar halaman tetap punya gambar untuk GIF dan cadangan.
 */
class NativeLive(
    private val tv: TextureView,
    private val usb: UsbCamera,
    private val dir: java.io.File,
    private val onEvent: (String, JSONObject) -> Unit,
) {
    @Volatile var running = false
        private set
    @Volatile var rect = RectF()
    @Volatile var rot = 0
    @Volatile var mirror = false
    @Volatile var bg = Color.BLACK
    @Volatile var filter: ColorMatrixColorFilter? = null
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "pb-native-live").also { it.start() }
    }

    fun stop() {
        running = false
    }

    private fun loop() {
        val opts = BitmapFactory.Options().apply { inMutable = true }
        var reuse: Bitmap? = null
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val m = Matrix()
        var n = 0
        var fails = 0
        var frames = 0
        var fpsN = 0
        var fpsT = System.currentTimeMillis()
        Ptp.log("live view native mulai")
        while (running) {
            val js = try { usb.liveFrame(dir, n % 3 == 0) } catch (e: Exception) { JSONObject().put("ok", false).put("error", e.message).toString() }
            n++
            val o = try { JSONObject(js) } catch (_: Exception) { JSONObject() }
            if (!o.optBoolean("ok")) {
                fails++
                if (fails >= 8) {
                    running = false
                    Ptp.log("live view native berhenti: " + o.optString("error"))
                    onEvent("dead", JSONObject().put("error", o.optString("error", "frame gagal")))
                    break
                }
                sleep(200); continue
            }
            if (o.optBoolean("wait")) { sleep(15); continue }
            fails = 0
            val jpeg = usb.lastJpeg ?: continue
            opts.inBitmap = reuse
            var bmp: Bitmap? = try { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) } catch (_: IllegalArgumentException) { null }
            if (bmp == null) {
                opts.inBitmap = null
                bmp = try { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) } catch (_: Exception) { null }
            }
            if (bmp == null) continue
            reuse = bmp
            draw(bmp, paint, m)
            frames++; fpsN++
            val now = System.currentTimeMillis()
            if (now - fpsT >= 1000) {
                onEvent("fps", JSONObject().put("fps", Math.round(fpsN * 1000.0 / (now - fpsT))).put("frames", frames))
                fpsN = 0; fpsT = now
            }
            sleep(10)
        }
        Ptp.log("live view native selesai (" + frames + " frame)")
    }

    private fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (_: Exception) {} }

    private fun draw(bmp: Bitmap, paint: Paint, m: Matrix) {
        if (!tv.isAvailable) return
        val c = try { tv.lockCanvas() } catch (_: Exception) { null } ?: return
        try {
            c.drawColor(bg, PorterDuff.Mode.SRC)
            val r = rect
            if (r.width() > 2 && r.height() > 2) {
                val bw = bmp.width.toFloat()
                val bh = bmp.height.toFloat()
                val swap = rot == 90 || rot == 270
                val iw = if (swap) bh else bw
                val ih = if (swap) bw else bh
                val sc = minOf(r.width() / iw, r.height() / ih)
                m.reset()
                m.postTranslate(-bw / 2f, -bh / 2f)
                m.postRotate(rot.toFloat())
                if (mirror) m.postScale(-1f, 1f)
                m.postScale(sc, sc)
                m.postTranslate(r.centerX(), r.centerY())
                c.save()
                c.clipRect(r)
                paint.colorFilter = filter
                c.drawBitmap(bmp, m, paint)
                c.restore()
            }
        } finally {
            try { tv.unlockCanvasAndPost(c) } catch (_: Exception) {}
        }
    }

    /** Kosongkan layar (dipakai saat berhenti). */
    fun clear() {
        if (!tv.isAvailable) return
        val c = try { tv.lockCanvas() } catch (_: Exception) { null } ?: return
        try { c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR) } finally { try { tv.unlockCanvasAndPost(c) } catch (_: Exception) {} }
    }

    companion object {
        /** Padanan kasar filter CSS halaman (Normal, B&W, Warm, ...) dalam ColorMatrix. */
        fun filterFor(id: String): ColorMatrixColorFilter? {
            fun sat(s: Float) = ColorMatrix().apply { setSaturation(s) }
            fun scale(b: Float) = ColorMatrix().apply { setScale(b, b, b, 1f) }
            fun contrast(c: Float): ColorMatrix {
                val t = 128f * (1f - c)
                return ColorMatrix(floatArrayOf(c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f))
            }
            fun sepia(a: Float): ColorMatrix {
                val s = floatArrayOf(.393f, .769f, .189f, .349f, .686f, .168f, .272f, .534f, .131f)
                val id = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
                val v = FloatArray(9) { id[it] * (1 - a) + s[it] * a }
                return ColorMatrix(floatArrayOf(v[0], v[1], v[2], 0f, 0f, v[3], v[4], v[5], 0f, 0f, v[6], v[7], v[8], 0f, 0f, 0f, 0f, 0f, 1f, 0f))
            }
            fun chain(vararg ms: ColorMatrix): ColorMatrixColorFilter {
                val out = ColorMatrix()
                for (x in ms) out.postConcat(x)
                return ColorMatrixColorFilter(out)
            }
            return when (id) {
                "bw" -> chain(sat(0f), contrast(1.1f))
                "warm" -> chain(sepia(.22f), sat(1.2f), scale(1.04f))
                "cool" -> chain(sat(.85f), ColorMatrix().apply { setScale(.95f, 1f, 1.08f, 1f) }, scale(1.06f), contrast(1.02f))
                "vintage" -> chain(sepia(.45f), contrast(.9f), scale(1.06f), sat(.8f))
                "vivid" -> chain(sat(1.4f), contrast(1.1f))
                "soft" -> chain(scale(1.1f), contrast(.88f), sat(.95f))
                "noir" -> chain(sat(0f), contrast(1.5f), scale(.92f))
                "fade" -> chain(contrast(.8f), scale(1.12f), sat(.7f))
                else -> null
            }
        }
    }
}
