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

    private class Frame(val buf: ByteArray, val off: Int, val len: Int, val usbMs: Long)
    private val latest = java.util.concurrent.atomic.AtomicReference<Frame?>(null)
    private val signal = Object()

    fun start() {
        if (running) return
        running = true
        thread = Thread({ producer() }, "pb-native-usb").also { it.start() }
        Thread({ consumer() }, "pb-native-draw").start()
    }

    fun stop() {
        running = false
        synchronized(signal) { signal.notifyAll() }
    }

    /** Thread USB: terus meminta frame ke kamera dan menaruh yang terbaru (frame lama dibuang bila belum sempat digambar). */
    private fun producer() {
        var n = 0
        var fails = 0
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
                    synchronized(signal) { signal.notifyAll() }
                    break
                }
                sleep(200); continue
            }
            if (o.optBoolean("wait")) { sleep(40); continue }   // jeda 30-50 ms saat kamera belum siap agar endpoint USB tidak di-stall
            fails = 0
            val buf = usb.lastJpeg ?: continue
            latest.set(Frame(buf, usb.lastOff, usb.lastLen, usb.lastUsbMs))
            synchronized(signal) { signal.notifyAll() }
            sleep(5)
        }
        synchronized(signal) { signal.notifyAll() }
    }

    /** Thread gambar: decode frame terbaru (RGB_565, bitmap dipakai ulang) lalu gambar ke TextureView. */
    private fun consumer() {
        val opts = BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = Bitmap.Config.RGB_565 }
        var reuse: Bitmap? = null
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val m = Matrix()
        var frames = 0
        var fpsN = 0
        var fpsT = System.currentTimeMillis()
        var usbSum = 0L; var decSum = 0L; var drawSum = 0L
        var logT = fpsT
        while (running) {
            var f = latest.getAndSet(null)
            if (f == null) {
                synchronized(signal) { if (running && latest.get() == null) try { signal.wait(500) } catch (_: Exception) {} }
                continue
            }
            val t0 = System.currentTimeMillis()
            opts.inBitmap = reuse
            var bmp: Bitmap? = try { BitmapFactory.decodeByteArray(f.buf, f.off, f.len, opts) } catch (_: IllegalArgumentException) { null }
            if (bmp == null) {
                opts.inBitmap = null
                bmp = try { BitmapFactory.decodeByteArray(f.buf, f.off, f.len, opts) } catch (_: Exception) { null }
            }
            if (bmp == null) continue
            reuse = bmp
            val t1 = System.currentTimeMillis()
            draw(bmp, paint, m)
            val t2 = System.currentTimeMillis()
            frames++; fpsN++
            usbSum += f.usbMs; decSum += t1 - t0; drawSum += t2 - t1
            val now = System.currentTimeMillis()
            if (now - fpsT >= 1000) {
                val fps = Math.round(fpsN * 1000.0 / (now - fpsT))
                val u = usbSum / fpsN; val d = decSum / fpsN; val w = drawSum / fpsN
                onEvent("fps", JSONObject().put("fps", fps).put("frames", frames).put("usb", u).put("dec", d).put("draw", w))
                if (now - logT >= 5000) { Ptp.log("native: $fps fps, usb $u ms, decode $d ms, gambar $w ms"); logT = now }
                fpsN = 0; fpsT = now; usbSum = 0; decSum = 0; drawSum = 0
            }
        }
        Ptp.log("live view native selesai (" + frames + " frame digambar)")
    }

    private fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (_: Exception) {} }

    // ---- Kanvas GPU ----
    // TextureView.lockCanvas() menggambar di CPU (sekitar 24 ms per frame di HP pengguna, nyaris habiskan jatah 33 ms).
    // Surface.lockHardwareCanvas() (Android 6+) menggambar dengan GPU. Bila gagal, kembali ke cara lama untuk seterusnya.
    private val drawLock = Any()
    private var surf: android.view.Surface? = null
    private var surfTex: android.graphics.SurfaceTexture? = null
    @Volatile private var hwOk = android.os.Build.VERSION.SDK_INT >= 23
    private var hwLogged = false

    private fun lockC(): android.graphics.Canvas? {
        if (!tv.isAvailable) return null
        if (hwOk) {
            val st = tv.surfaceTexture ?: return null
            if (st !== surfTex) { try { surf?.release() } catch (_: Exception) {}; surf = android.view.Surface(st); surfTex = st }
            try {
                val c = surf!!.lockHardwareCanvas()
                if (!hwLogged) { hwLogged = true; Ptp.log("gambar live view: GPU") }
                return c
            } catch (e: Exception) {
                Ptp.log("gambar GPU gagal (" + (e.message ?: e.javaClass.simpleName) + "), pakai cara biasa")
                hwOk = false
                try { surf?.release() } catch (_: Exception) {}
                surf = null; surfTex = null
            }
        }
        return try { tv.lockCanvas() } catch (_: Exception) { null }
    }

    private fun unlockC(c: android.graphics.Canvas) {
        val s = surf
        try { if (hwOk && s != null) s.unlockCanvasAndPost(c) else tv.unlockCanvasAndPost(c) } catch (_: Exception) {}
    }

    private fun draw(bmp: Bitmap, paint: Paint, m: Matrix) = synchronized(drawLock) {
        val c = lockC() ?: return@synchronized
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
            unlockC(c)
        }
    }

    /** Kosongkan layar (dipakai saat berhenti). */
    fun clear() = synchronized(drawLock) {
        val c = lockC() ?: return@synchronized
        try { c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR) } finally { unlockC(c) }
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
