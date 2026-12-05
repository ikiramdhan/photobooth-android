package id.my.rencanakita.photobooth

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.print.pdf.PrintedPdfDocument
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Cetak langsung ke printer WiFi lewat IPP (protokol yang dipakai AirPrint/Mopria, tanpa driver),
 * atau lewat dialog cetak Android sebagai cadangan. Tidak menyentuh USB kamera.
 */
class Printer(private val ctx: Context) {

    private fun ok() = JSONObject().put("ok", true)
    private fun err(msg: String) = JSONObject().put("ok", false).put("error", msg).toString()

    // ---------------------------------------------------------------- pencarian printer

    /** Cari printer IPP di jaringan WiFi yang sama (mDNS _ipp._tcp) selama [ms] milidetik. */
    fun discover(ms: Long = 6000): String {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
        val found = java.util.Collections.synchronizedList(mutableListOf<NsdServiceInfo>())
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceFound(s: NsdServiceInfo) { found.add(s) }
            override fun onServiceLost(s: NsdServiceInfo) {}
        }
        try {
            nsd.discoverServices("_ipp._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            return err("Pencarian printer gagal: " + (e.message ?: e.javaClass.simpleName))
        }
        Thread.sleep(ms)
        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}

        val out = JSONArray()
        val seen = HashSet<String>()
        // NsdManager hanya bisa resolve satu per satu.
        for (s in found.toList().distinctBy { it.serviceName }) {
            val r = resolve(nsd, s) ?: continue
            val host = r.host ?: continue
            val ip = if (host is Inet4Address) host.hostAddress else "[" + host.hostAddress?.substringBefore('%') + "]"
            if (!seen.add(ip + ":" + r.port)) continue
            val attrs = try { r.attributes } catch (_: Exception) { emptyMap<String, ByteArray>() }
            fun txt(k: String) = attrs[k]?.let { String(it, Charsets.UTF_8) } ?: ""
            val rp = txt("rp").ifEmpty { "ipp/print" }
            out.put(
                JSONObject()
                    .put("name", r.serviceName)
                    .put("model", txt("ty"))
                    .put("ip", ip)
                    .put("uri", "ipp://" + ip + ":" + r.port + "/" + rp.trimStart('/')),
            )
        }
        return ok().put("printers", out).toString()
    }

    private fun resolve(nsd: NsdManager, s: NsdServiceInfo): NsdServiceInfo? {
        val latch = CountDownLatch(1)
        var res: NsdServiceInfo? = null
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, e: Int) { latch.countDown() }
                override fun onServiceResolved(si: NsdServiceInfo) { res = si; latch.countDown() }
            })
            latch.await(4, TimeUnit.SECONDS)
        } catch (_: Exception) {}
        return res
    }

    // ---------------------------------------------------------------- status printer

    /** Baca nama, status, tinta, jenis kertas dan format yang didukung. [addr] boleh ipp://… atau alamat IP saja. */
    fun status(addr: String): String {
        val uris = candidates(addr)
        var last = "Printer tidak menjawab"
        for (u in uris) {
            try {
                val (st, a) = getAttributes(u)
                if (st >= 0x0100) { last = "Printer menolak (kode 0x" + Integer.toHexString(st) + ")"; continue }
                val o = ok().put("uri", u)
                o.put("name", a.str("printer-name"))
                o.put("model", a.str("printer-make-and-model"))
                o.put("state", when (a.int("printer-state")) { 3 -> "siap"; 4 -> "sedang mencetak"; 5 -> "berhenti"; else -> "tidak diketahui" })
                o.put("reasons", JSONArray(a.strs("printer-state-reasons").filter { it != "none" }))
                o.put("formats", JSONArray(a.strs("document-format-supported")))
                o.put("mediaTypes", JSONArray(a.strs("media-type-supported")))
                o.put("sources", JSONArray(a.strs("media-source-supported")))
                o.put("borderless", a.ints("media-bottom-margin-supported").contains(0))
                val names = a.strs("marker-names"); val levels = a.ints("marker-levels"); val colors = a.strs("marker-colors")
                val inks = JSONArray()
                for (i in names.indices) inks.put(JSONObject().put("name", names[i]).put("level", levels.getOrElse(i) { -1 }).put("color", colors.getOrElse(i) { "" }))
                o.put("inks", inks)
                return o.toString()
            } catch (e: Exception) {
                last = "Tidak bisa terhubung ke " + u + " (" + (e.message ?: e.javaClass.simpleName) + ")"
            }
        }
        return err(last)
    }

    private fun candidates(addr: String): List<String> {
        val a = addr.trim()
        if (a.startsWith("ipp://") || a.startsWith("http://")) return listOf(a)
        val host = a.removePrefix("//").trimEnd('/')
        val withPort = if (host.contains(':') && !host.startsWith("[")) host else "$host:631"
        return listOf("ipp://$withPort/ipp/print", "ipp://$withPort/ipp", "ipp://$withPort/")
    }

    private fun getAttributes(uri: String): Pair<Int, Attrs> {
        val w = IppWriter(0x000B)
        w.group(0x01)
        w.str(0x47, "attributes-charset", "utf-8")
        w.str(0x48, "attributes-natural-language", "en")
        w.str(0x45, "printer-uri", uri)
        val want = listOf(
            "printer-name", "printer-make-and-model", "printer-state", "printer-state-reasons",
            "document-format-supported", "media-type-supported", "media-source-supported",
            "media-bottom-margin-supported", "marker-names", "marker-levels", "marker-colors",
        )
        want.forEachIndexed { i, k -> w.str(0x44, if (i == 0) "requested-attributes" else "", k) }
        w.end()
        val resp = post(uri, w.bytes(), null, 15000)
        return parse(resp)
    }

    // ---------------------------------------------------------------- cetak lewat IPP

    /**
     * Kirim satu gambar JPEG (sudah berukuran halaman 4×6) ke printer.
     * opt: copies, mediaType (keyword IPP, mis. photographic-semi-gloss), quality (high|normal), borderless, source
     */
    fun print(uri: String, jpeg: ByteArray, opt: JSONObject): String {
        return try {
            val (st0, a) = getAttributes(uri)
            if (st0 >= 0x0100) return err("Printer menolak permintaan (kode 0x" + Integer.toHexString(st0) + ")")
            val formats = a.strs("document-format-supported")
            val (fmt, data) = when {
                formats.isEmpty() || formats.contains("image/jpeg") -> "image/jpeg" to jpeg
                formats.contains("application/pdf") -> "application/pdf" to jpegToPdf(jpeg)
                else -> return err("Printer tidak menerima JPEG/PDF (" + formats.joinToString() + "). Pakai mode dialog cetak Android.")
            }
            val borderless = opt.optBoolean("borderless", true)
            val w = IppWriter(0x0002)
            w.group(0x01)
            w.str(0x47, "attributes-charset", "utf-8")
            w.str(0x48, "attributes-natural-language", "en")
            w.str(0x45, "printer-uri", uri)
            w.str(0x42, "requesting-user-name", "ReBooth")
            w.str(0x42, "job-name", "ReBooth " + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
            w.str(0x49, "document-format", fmt)
            w.group(0x02)
            w.int(0x21, "copies", opt.optInt("copies", 1).coerceIn(1, 20))
            w.int(0x23, "print-quality", if (opt.optString("quality", "high") == "high") 5 else 4)
            w.str(0x44, "print-scaling", if (borderless) "fill" else "fit")
            w.beginCol("media-col")
            w.memberCol("media-size")
            w.memberInt("x-dimension", 10160)
            w.memberInt("y-dimension", 15240)
            w.endCol()
            if (borderless) for (m in listOf("media-top-margin", "media-bottom-margin", "media-left-margin", "media-right-margin")) w.memberInt(m, 0)
            val type = opt.optString("mediaType", "")
            if (type.isNotEmpty()) w.memberStr("media-type", type)
            val src = opt.optString("source", "")
            if (src.isNotEmpty()) w.memberStr("media-source", src)
            w.endCol()
            w.end()
            val resp = post(uri, w.bytes(), data, 120000)
            val (st, r) = parse(resp)
            if (st >= 0x0100) {
                val msg = r.str("status-message")
                return err("Printer menolak pekerjaan cetak (kode 0x" + Integer.toHexString(st) + (if (msg.isNotEmpty()) ": $msg" else "") + ")")
            }
            ok().put("job", r.int("job-id")).put("format", fmt).put("note", if (st > 0) "Sebagian setelan diabaikan printer (kode 0x" + Integer.toHexString(st) + ")" else "").toString()
        } catch (e: Exception) {
            err("Gagal mengirim ke printer: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun jpegToPdf(jpeg: ByteArray): ByteArray {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw IllegalArgumentException("Gambar rusak")
        val doc = android.graphics.pdf.PdfDocument()
        val page = doc.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(288, 432, 1).create())
        drawFill(page.canvas, bmp, RectF(0f, 0f, 288f, 432f))
        doc.finishPage(page)
        val out = ByteArrayOutputStream(); doc.writeTo(out); doc.close(); bmp.recycle()
        return out.toByteArray()
    }

    // ---------------------------------------------------------------- dialog cetak Android (cadangan)

    fun printDialog(act: Activity, jpeg: ByteArray, copies: Int) {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        val pm = act.getSystemService(Context.PRINT_SERVICE) as PrintManager
        val attrs = PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.NA_INDEX_4X6)
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .build()
        pm.print("ReBooth", object : PrintDocumentAdapter() {
            var pa: PrintAttributes? = null
            override fun onLayout(old: PrintAttributes?, new: PrintAttributes, cs: CancellationSignal, cb: LayoutResultCallback, extras: Bundle?) {
                pa = new
                if (cs.isCanceled) { cb.onLayoutCancelled(); return }
                cb.onLayoutFinished(PrintDocumentInfo.Builder("rebooth.pdf").setContentType(PrintDocumentInfo.CONTENT_TYPE_PHOTO).setPageCount(copies.coerceIn(1, 20)).build(), old != new)
            }
            override fun onWrite(pages: Array<out PageRange>, dst: ParcelFileDescriptor, cs: CancellationSignal, cb: WriteResultCallback) {
                val doc = PrintedPdfDocument(act, pa ?: attrs)
                try {
                    for (i in 0 until copies.coerceIn(1, 20)) {
                        val p = doc.startPage(i)
                        val c = p.canvas
                        drawFill(c, bmp, RectF(0f, 0f, c.width.toFloat(), c.height.toFloat()))
                        doc.finishPage(p)
                    }
                    FileOutputStream(dst.fileDescriptor).use { doc.writeTo(it) }
                    cb.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    cb.onWriteFailed(e.message)
                } finally { doc.close() }
            }
        }, attrs)
    }

    /** Gambar menutupi seluruh kotak (diputar bila arah gambar dan kertas berbeda). */
    private fun drawFill(c: Canvas, bmp: Bitmap, box: RectF) {
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        val rotate = (bmp.width > bmp.height) != (box.width() > box.height())
        c.save()
        val bw = if (rotate) bmp.height.toFloat() else bmp.width.toFloat()
        val bh = if (rotate) bmp.width.toFloat() else bmp.height.toFloat()
        val k = maxOf(box.width() / bw, box.height() / bh)
        c.translate(box.centerX(), box.centerY())
        if (rotate) c.rotate(90f)
        c.scale(k, k)
        c.drawBitmap(bmp, -bmp.width / 2f, -bmp.height / 2f, p)
        c.restore()
    }

    // ---------------------------------------------------------------- IPP biner

    private fun post(ippUri: String, body: ByteArray, doc: ByteArray?, readMs: Int): ByteArray {
        val url = URL(ippUri.replaceFirst("ipp://", "http://").let { if (Regex("^http://[^/]+:\\d+").containsMatchIn(it)) it else it.replaceFirst(Regex("^(http://[^/]+)"), "$1:631") })
        val c = url.openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 6000
            c.readTimeout = readMs
            c.doOutput = true
            c.requestMethod = "POST"
            c.setRequestProperty("Content-Type", "application/ipp")
            c.setFixedLengthStreamingMode(body.size + (doc?.size ?: 0))
            c.outputStream.use { o -> o.write(body); if (doc != null) o.write(doc) }
            val code = c.responseCode
            if (code != 200) throw java.io.IOException("HTTP $code")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    private class IppWriter(op: Int) {
        private val b = ByteArrayOutputStream()
        private val o = DataOutputStream(b)
        init { o.writeShort(0x0200); o.writeShort(op); o.writeInt((System.currentTimeMillis() and 0x7fffffff).toInt()) }
        fun group(tag: Int) = o.writeByte(tag)
        private fun raw(tag: Int, name: String, v: ByteArray) {
            val n = name.toByteArray(Charsets.UTF_8)
            o.writeByte(tag); o.writeShort(n.size); o.write(n); o.writeShort(v.size); o.write(v)
        }
        private fun i4(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun str(tag: Int, name: String, v: String) = raw(tag, name, v.toByteArray(Charsets.UTF_8))
        fun int(tag: Int, name: String, v: Int) = raw(tag, name, i4(v))
        fun beginCol(name: String) = raw(0x34, name, ByteArray(0))
        fun endCol() = raw(0x37, "", ByteArray(0))
        private fun member(name: String) = raw(0x4A, "", name.toByteArray(Charsets.UTF_8))
        fun memberInt(name: String, v: Int) { member(name); raw(0x21, "", i4(v)) }
        fun memberStr(name: String, v: String) { member(name); raw(0x44, "", v.toByteArray(Charsets.UTF_8)) }
        fun memberCol(name: String) { member(name); raw(0x34, "", ByteArray(0)) }
        fun end() = o.writeByte(0x03)
        fun bytes(): ByteArray = b.toByteArray()
    }

    private class Attrs : HashMap<String, MutableList<Any>>() {
        fun str(k: String) = this[k]?.firstOrNull()?.toString() ?: ""
        fun strs(k: String) = this[k]?.map { it.toString() } ?: emptyList()
        fun int(k: String) = (this[k]?.firstOrNull() as? Int) ?: -1
        fun ints(k: String) = this[k]?.filterIsInstance<Int>() ?: emptyList()
    }

    /** Baca respons IPP: kode status dan atribut sederhana (koleksi dilewati). */
    private fun parse(r: ByteArray): Pair<Int, Attrs> {
        if (r.size < 8) throw java.io.IOException("Respons printer kosong")
        val status = ((r[2].toInt() and 0xff) shl 8) or (r[3].toInt() and 0xff)
        val a = Attrs()
        var p = 8; var last = ""; var depth = 0
        fun u16(i: Int) = ((r[i].toInt() and 0xff) shl 8) or (r[i + 1].toInt() and 0xff)
        while (p < r.size) {
            val tag = r[p].toInt() and 0xff
            if (tag == 0x03) break
            if (tag < 0x10) { p++; continue }
            if (p + 3 > r.size) break
            val nl = u16(p + 1); val name = String(r, p + 3, nl, Charsets.UTF_8)
            val vlPos = p + 3 + nl; if (vlPos + 2 > r.size) break
            val vl = u16(vlPos); val v0 = vlPos + 2
            p = v0 + vl
            if (tag == 0x34) { if (depth == 0 && name.isNotEmpty()) last = ""; depth++; continue }
            if (tag == 0x37) { depth--; continue }
            if (depth > 0 || tag == 0x4A) continue
            if (name.isNotEmpty()) last = name
            if (last.isEmpty()) continue
            val value: Any = when (tag) {
                0x21, 0x23 -> if (vl == 4) ((r[v0].toInt() and 0xff) shl 24) or ((r[v0 + 1].toInt() and 0xff) shl 16) or ((r[v0 + 2].toInt() and 0xff) shl 8) or (r[v0 + 3].toInt() and 0xff) else 0
                0x22 -> vl > 0 && r[v0].toInt() != 0
                in 0x40..0x4F -> String(r, v0, vl, Charsets.UTF_8)
                0x35, 0x36 -> { val l = u16(v0); val sl = u16(v0 + 2 + l); String(r, v0 + 4 + l, sl, Charsets.UTF_8) }
                else -> continue
            }
            a.getOrPut(last) { mutableListOf() }.add(value)
        }
        return status to a
    }
}
