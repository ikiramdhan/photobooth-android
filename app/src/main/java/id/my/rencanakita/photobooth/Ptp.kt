package id.my.rencanakita.photobooth

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Protokol PTP (Picture Transfer Protocol) paling dasar lewat USB bulk. */
class Ptp(
    private val conn: UsbDeviceConnection,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    private val intfNum: Int = 0,
) {
    class Reply(val code: Int, val data: ByteArray)

    companion object {
        private val ring = java.util.ArrayDeque<String>()
        private val fmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
        /** Catat satu baris ke log USB (300 baris terakhir), untuk dilihat di Diagnosa. */
        fun log(s: String) = synchronized(ring) {
            ring.addLast(fmt.format(java.util.Date()) + " " + s)
            while (ring.size > 300) ring.removeFirst()
        }
        fun dump(): String = synchronized(ring) { ring.joinToString("\n") }
        /** Ukuran baca per bulkTransfer: 16 KB, batas aman buffer USB Android (sesuai panduan). */
        // 16 KB terbukti jalan di HP dan 6D II (tes 15 dtk lolos). 256 KB membuat setiap baca ditolak seketika di HP ini.
        const val CHUNK = 16384
    }

    /** Batas tunggu baca USB (ms). libgphoto2 memakai 20 dtk untuk operasi normal: kamera bisa lambat menjawab (AF, mirror). */
    var readTimeout = 20000
    private var tid = 0
    private var pending = ByteArray(1 shl 18)
    private var pLen = 0

    private fun hex(v: Int) = "0x" + Integer.toHexString(v)

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    // ---- Pengukuran waktu per perintah (untuk tes Diagnosa) ----
    /** Waktu dari perintah terkirim sampai byte balasan pertama tiba (kamera menyiapkan), dan sisa waktu transfernya. */
    var lastWaitMs = 0L; private set
    var lastXferMs = 0L; private set
    private var firstAt = 0L

    // ---- Mode baca antre (UsbRequest), hanya dipakai tes Diagnosa ----
    private var reqQ: java.util.ArrayDeque<android.hardware.usb.UsbRequest>? = null
    private val reqDone = HashSet<android.hardware.usb.UsbRequest>()
    val asyncOn get() = reqQ != null

    /** Pasang n permintaan baca 16 KB sekaligus di endpoint IN agar kamera bisa mengirim tanpa jeda antar-potongan. */
    fun startAsync(n: Int = 4): Boolean {
        if (reqQ != null) return true
        if (android.os.Build.VERSION.SDK_INT < 26) { log("baca antre butuh Android 8+"); return false }
        val q = java.util.ArrayDeque<android.hardware.usb.UsbRequest>()
        for (i in 0 until n) {
            val r = android.hardware.usb.UsbRequest()
            if (!r.initialize(conn, inEp)) { r.close(); break }
            val b = ByteBuffer.allocateDirect(CHUNK)
            r.clientData = b
            if (!r.queue(b)) { r.close(); break }
            q.addLast(r)
        }
        if (q.size < n) {
            log("baca antre gagal dipasang (" + q.size + "/" + n + ")")
            reqQ = q; stopAsync(); return false
        }
        reqQ = q
        log("baca antre aktif: " + n + " x " + CHUNK + " B")
        return true
    }

    /** Lepas semua permintaan antre. Panggil hanya saat kamera tidak sedang mengirim (di antara transaksi). */
    fun stopAsync() {
        val q = reqQ ?: return
        reqQ = null
        for (r in q) try { r.cancel() } catch (_: Exception) {}
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            var left = q.size - reqDone.size
            while (left > 0) {
                val r = try { conn.requestWait(200) } catch (_: Exception) { null } ?: break
                left--
            }
        }
        for (r in q) try { r.close() } catch (_: Exception) {}
        reqDone.clear()
        pLen = 0
    }

    private fun fillAsync(n: Int, q: java.util.ArrayDeque<android.hardware.usb.UsbRequest>) {
        while (pLen < n) {
            val head = q.peekFirst() ?: throw IOException("baca antre kosong")
            while (!reqDone.contains(head)) {
                val r = try { conn.requestWait(readTimeout.toLong()) } catch (e: java.util.concurrent.TimeoutException) { null }
                    ?: throw IOException("USB tidak merespons (timeout antre)")
                reqDone.add(r)
            }
            reqDone.remove(head); q.removeFirst()
            val b = head.clientData as ByteBuffer
            val got = b.position()
            if (got > 0) {
                if (pending.size - pLen < got) pending = pending.copyOf(maxOf(pending.size * 2, pLen + got))
                b.flip(); b.get(pending, pLen, got)
                if (firstAt == 0L) firstAt = System.currentTimeMillis()
                pLen += got
            }
            b.clear()
            if (!head.queue(b)) throw IOException("baca antre gagal dipasang ulang")
            q.addLast(head)
        }
    }

    /** Pastikan minimal n byte sudah ada di buffer. Buffer membesar bertahap, tanpa menyalin ulang tiap paket. */
    private fun fill(n: Int) {
        reqQ?.let { fillAsync(n, it); return }
        while (pLen < n) {
            if (pending.size - pLen < CHUNK) pending = pending.copyOf(maxOf(pending.size * 2, pLen + CHUNK))
            val t0 = System.currentTimeMillis()
            var r = conn.bulkTransfer(inEp, pending, pLen, CHUNK, readTimeout)
            if (r < 0 && System.currentTimeMillis() - t0 < 300) {
                // Gagal seketika = endpoint di-stall kamera. Pulihkan sesuai spesifikasi PTP lalu baca lagi sekali.
                log("baca ditolak seketika (" + (System.currentTimeMillis() - t0) + "ms): stall, dibersihkan")
                clearStall()
                r = conn.bulkTransfer(inEp, pending, pLen, CHUNK, readTimeout)
            }
            if (r < 0) throw IOException("USB tidak merespons (" + (if (System.currentTimeMillis() - t0 < 300) "ditolak" else "timeout") + ")")
            if (r > 0 && firstAt == 0L) firstAt = System.currentTimeMillis()
            pLen += r
        }
    }

    private class Container(val type: Int, val code: Int, val tid: Int, val payload: ByteArray)

    /** Baca satu container PTP utuh sesuai field panjangnya. Byte berlebih disimpan untuk pembacaan berikutnya. */
    private fun nextContainer(): Container {
        fill(12)
        val len = u32(pending, 0)
        if (len < 12) { pLen = 0; throw IOException("Paket PTP tidak valid") }
        fill(len)
        val c = Container(u16(pending, 4), u16(pending, 6), u32(pending, 8), pending.copyOfRange(12, len))
        System.arraycopy(pending, len, pending, 0, pLen - len)
        pLen -= len
        return c
    }

    /** Pulihkan kamera yang macet: reset perangkat PTP dan buka blokir endpoint. Aman dipanggil kapan saja. */
    fun recover(full: Boolean = true) {
        stopAsync()
        pLen = 0
        if (full) try { conn.controlTransfer(0x21, 0x66, 0, intfNum, null, 0, 2000) } catch (_: Exception) {} // Device Reset
        for (ep in arrayOf(inEp, outEp)) {
            try { conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000) } catch (_: Exception) {} // CLEAR_FEATURE(ENDPOINT_HALT)
        }
        try { Thread.sleep(400) } catch (_: Exception) {}
        tid = 0
    }

    /** Pemulihan stall menurut PTP/USB: Get Device Status (0x67) lalu CLEAR_FEATURE(ENDPOINT_HALT) di kedua endpoint bulk. */
    fun clearStall() {
        val st = ByteArray(16)
        val n = try { conn.controlTransfer(0xA1, 0x67, 0, intfNum, st, st.size, 1000) } catch (_: Exception) { -1 }
        if (n >= 4) log("status perangkat: 0x" + Integer.toHexString(u16(st, 2)))
        for (ep in arrayOf(inEp, outEp)) {
            try { conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000) } catch (_: Exception) {}
        }
    }

    /** Buang sisa data lama di buffer (dipakai setelah error). */
    fun reset() { pLen = 0 }

    /** Setelah timeout di tengah transfer: kuras sisa data yang masih dikirim kamera supaya paket berikutnya tidak salah baca. */
    fun drain() {
        stopAsync()
        pLen = 0
        val buf = ByteArray(65536)
        var n = 0
        while (n < 64) {
            val r = try { conn.bulkTransfer(inEp, buf, buf.size, 150) } catch (_: Exception) { -1 }
            if (r <= 0) break
            n++
        }
    }

    /** Kirim satu perintah, lalu baca data (kalau ada) sampai balasan akhir. */
    fun command(code: Int, vararg params: Int): Reply = commandX(code, null, *params)

    /** Seperti command, tetapi bisa mengirim data tambahan (fase data dari host ke kamera). */
    fun commandX(code: Int, payload: ByteArray?, vararg params: Int): Reply {
        val len = 12 + 4 * params.size
        val bb = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(len)
        bb.putShort(1) // jenis: command
        bb.putShort(code.toShort())
        bb.putInt(tid)
        params.forEach { bb.putInt(it) }
        val out = bb.array()
        val t0 = System.currentTimeMillis()
        var w = conn.bulkTransfer(outEp, out, out.size, 3000)
        var tries = 0
        while (w < 0 && tries++ < 3) {
            // Kirim gagal: buka blokir endpoint lalu coba lagi (tanpa Device Reset, yang menutup sesi kamera).
            log("kirim " + hex(code) + " gagal, coba lagi #" + tries)
            clearStall()
            Thread.sleep(150)
            w = conn.bulkTransfer(outEp, out, out.size, 3000)
        }
        if (w < 0) { log("kirim " + hex(code) + " GAGAL total"); throw IOException("Gagal mengirim perintah ke kamera (0x" + code.toString(16) + "). Matikan lalu nyalakan kamera, colok ulang kabel") }
        if (payload != null) {
            val dl = 12 + payload.size
            val db = ByteBuffer.allocate(dl).order(ByteOrder.LITTLE_ENDIAN)
            db.putInt(dl)
            db.putShort(2) // jenis: data
            db.putShort(code.toShort())
            db.putInt(tid)
            db.put(payload)
            val dw = conn.bulkTransfer(outEp, db.array(), dl, 5000)
            if (dw < 0) throw IOException("Gagal mengirim data ke kamera (0x" + code.toString(16) + ")")
            // Spesifikasi PTP/USB: fase data yang panjangnya kelipatan ukuran paket diakhiri paket kosong (ZLP).
            if (dl % outEp.maxPacketSize == 0) conn.bulkTransfer(outEp, ByteArray(0), 0, 1000)
        }
        var first: ByteArray? = null
        var data: java.io.ByteArrayOutputStream? = null
        val myTid = tid
        val tSent = System.currentTimeMillis()
        firstAt = if (pLen > 0) tSent else 0L
        try {
            while (true) {
                val c = nextContainer()
                if (c.tid != myTid) { log("buang paket lama tid=" + c.tid + " (sekarang " + myTid + ")"); continue }
                when (c.type) {
                    2 -> {
                        // Biasanya hanya satu paket data: simpan apa adanya tanpa disalin lagi.
                        if (first == null && data == null) first = c.payload
                        else { if (data == null) { data = java.io.ByteArrayOutputStream(); data!!.write(first!!); first = null }; data!!.write(c.payload) }
                    }
                    3 -> {
                        tid++
                        val body = first ?: data?.toByteArray() ?: ByteArray(0)
                        val tEnd = System.currentTimeMillis()
                        val ms = tEnd - t0
                        val fa = if (firstAt == 0L) tEnd else firstAt
                        lastWaitMs = fa - tSent; lastXferMs = tEnd - fa
                        // Perintah rutin yang berhasil cepat tidak dicatat agar log tidak penuh.
                        val quiet = (code == 0x9116 || code == 0x9153) && (c.code == 0x2001 || c.code == 0xA102) && ms < 1000
                        if (!quiet) log(hex(code) + " -> " + hex(c.code) + " " + body.size + "B " + ms + "ms")
                        return Reply(c.code, body)
                    }
                    else -> {}
                }
            }
        } catch (e: IOException) {
            log(hex(code) + " ERROR setelah " + (System.currentTimeMillis() - t0) + "ms: " + e.message)
            throw e
        }
    }

    // ---- Live view Canon EOS ----
    /** Ubah properti perangkat Canon EOS (0x9110): data = [ukuran, kode properti, nilai]. */
    fun canonSetProp(prop: Int, value: Int): Int {
        val bb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(12); bb.putInt(prop); bb.putInt(value)
        val c = commandX(0x9110, bb.array()).code
        // Catat nilai baru sendiri: kamera (mis. 6D II) tidak selalu mengirim event perubahan, dan tanpa ini
        // aplikasi mengira properti belum berubah lalu mengirim ulang terus (pola yang membuat kamera macet).
        if (c == 0x2001) props[prop] = value
        return c
    }

    /** Hasil mentah satu permintaan 0x9153: kode balasan, JPEG (atau null), dan ringkasan blok untuk diagnosa. */
    class LiveRaw(val code: Int, val jpeg: ByteArray?, val desc: String, val buf: ByteArray? = null, val off: Int = 0, val len: Int = 0)

    /** Satu frame live view dari 0x9153: rantai blok [u32 panjang termasuk header][u32 tipe][isi]; tipe 1/11 (dan 9 mode movie) = JPEG. */
    /** quick = true: tanpa ringkasan dan tanpa menyalin JPEG (buf/off/len menunjuk ke data asli). */
    fun canonLiveFrameRaw(param: Int = 0x00100000, quick: Boolean = false): LiveRaw {
        val r = command(0x9153, param)
        val d = r.data
        val sb = StringBuilder("size=").append(d.size).append(" blok=")
        if (r.code != 0x2001) return LiveRaw(r.code, null, sb.toString())
        var o = 0
        var found: ByteArray? = null
        var fOff = 0; var fLen = 0
        while (o + 8 <= d.size) {
            val len = u32(d, o)
            val type = u32(d, o + 4)
            if (len < 8 || o + len > d.size) { if (!quick) sb.append("[rusak@").append(o).append(']'); break }
            if (!quick) sb.append(type.toString(16)).append(':').append(len).append(' ')
            if (fLen == 0 && (type == 1 || type == 11 || type == 9) && len > 8) {
                fOff = o + 8; fLen = len - 8
                if (quick) return LiveRaw(r.code, null, "", d, fOff, fLen)
                found = d.copyOfRange(fOff, fOff + fLen)
            }
            o += len
        }
        if (found == null) {
            // Cadangan: cari penanda JPEG bila format blok tidak dikenali.
            var s0 = -1
            for (i in 0 until d.size - 3) if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD8.toByte() && d[i + 2] == 0xFF.toByte()) { s0 = i; break }
            if (s0 >= 0) for (i in d.size - 2 downTo s0 + 2) if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD9.toByte()) {
                if (quick) return LiveRaw(r.code, null, "", d, s0, i + 2 - s0)
                found = d.copyOfRange(s0, i + 2); sb.append(" (jpeg@").append(s0).append(')'); break
            }
        }
        return LiveRaw(r.code, found, sb.toString().trim())
    }

    fun canonLiveFrame(param: Int = 0x00100000): Pair<Int, ByteArray?> = canonLiveFrameRaw(param).let { Pair(it.code, it.jpeg) }

    fun openSession(): Int {
        tid = 0
        return command(0x1002, 1).code
    }

    fun closeSession(): Int = command(0x1003).code

    // ---- Ekstensi Canon EOS ----
    class Added(val oid: Int, val format: Int, val name: String)

    /** Nilai properti Canon terakhir (kode properti -> nilai) dan daftar nilai yang diizinkan, dari event 0x9116. */
    val props = HashMap<Int, Int>()
    val avail = HashMap<Int, IntArray>()
    private val addedQueue = ArrayList<Added>()

    /** Baca event Canon (0x9116): catat objek baru ke antrean dan perbarui properti. */
    fun pollEvents(): Int {
        val r = command(0x9116)
        val d = r.data
        var o = 0
        var cnt = 0
        while (o + 8 <= d.size) {
            val sz = u32(d, o)
            val t = u32(d, o + 4)
            if (sz < 8 || o + sz > d.size) break
            when (t) {
                0xC181, 0xC1A7 -> if (o + 40 < d.size) {
                    val nameOff = o + if (t == 0xC181) 32 else 40
                    var e = nameOff
                    while (e < o + sz && d[e].toInt() != 0) e++
                    addedQueue.add(Added(u32(d, o + 8), u16(d, o + 16), String(d, nameOff, maxOf(0, e - nameOff), Charsets.US_ASCII)))
                }
                0xC189 -> if (sz >= 16) props[u32(d, o + 8)] = u32(d, o + 12)          // PropValueChanged
                0xC18A -> if (sz >= 20) {                                               // AvailListChanged
                    val prop = u32(d, o + 8)
                    val n = u32(d, o + 16)
                    if (n in 0..512 && o + 20 + n * 4 <= o + sz) avail[prop] = IntArray(n) { u32(d, o + 20 + it * 4) }
                }
            }
            if (t != 0) cnt++
            o += sz
        }
        return cnt
    }

    /** Kuras event sampai kamera tidak punya event lagi (pola libgphoto2 sebelum tiap frame). */
    fun drainEvents(max: Int = 20): Int {
        var i = 0
        var total = 0
        while (i++ < max) { val n = pollEvents(); total += n; if (n == 0) break }
        return total
    }

    /** Ambil (dan kosongkan) objek baru yang tercatat sejak terakhir dipanggil. */
    fun canonAdded(): List<Added> {
        pollEvents()
        val out = ArrayList(addedQueue)
        addedQueue.clear()
        return out
    }

    class DeviceInfo(
        val manufacturer: String,
        val model: String,
        val deviceVersion: String,
        val serial: String,
        val operations: List<Int>,
    )

    var lastInfo: DeviceInfo? = null

    fun deviceInfo(): DeviceInfo {
        val r = command(0x1001)
        if (r.code != 0x2001) throw IOException("GetDeviceInfo ditolak (kode 0x" + r.code.toString(16) + ")")
        val b = ByteBuffer.wrap(r.data).order(ByteOrder.LITTLE_ENDIAN)
        b.position(2 + 4 + 2) // versi standar, ID ekstensi, versi ekstensi
        readStr(b) // deskripsi ekstensi
        b.position(b.position() + 2) // mode fungsional
        val ops = readArr(b)
        readArr(b) // event
        readArr(b) // properti perangkat
        readArr(b) // format tangkap
        readArr(b) // format gambar
        val man = readStr(b)
        val model = readStr(b)
        val ver = readStr(b)
        val ser = readStr(b)
        return DeviceInfo(man, model, ver, ser, ops).also { lastInfo = it }
    }

    private fun readStr(b: ByteBuffer): String {
        val n = b.get().toInt() and 0xFF
        if (n == 0) return ""
        val sb = StringBuilder()
        for (i in 0 until n) {
            val ch = b.short.toInt() and 0xFFFF
            if (ch != 0) sb.append(ch.toChar())
        }
        return sb.toString()
    }

    private fun readArr(b: ByteBuffer): List<Int> {
        val n = b.int
        if (n < 0 || n > 10000) throw IOException("Data PTP tidak valid")
        val out = ArrayList<Int>(n)
        for (i in 0 until n) out.add(b.short.toInt() and 0xFFFF)
        return out
    }
}
