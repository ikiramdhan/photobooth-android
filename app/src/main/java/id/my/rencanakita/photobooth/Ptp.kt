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

    /** Batas tunggu baca USB (ms). Live view memakai nilai lebih pendek supaya gagalnya cepat dan jelas. */
    var readTimeout = 8000
    private var tid = 0
    private var pending = ByteArray(1 shl 18)
    private var pLen = 0

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    /** Pastikan minimal n byte sudah ada di buffer. Buffer membesar bertahap, tanpa menyalin ulang tiap paket. */
    private fun fill(n: Int) {
        while (pLen < n) {
            if (pending.size - pLen < 65536) pending = pending.copyOf(maxOf(pending.size * 2, pLen + 65536))
            val r = conn.bulkTransfer(inEp, pending, pLen, 65536, readTimeout)
            if (r < 0) throw IOException("USB tidak merespons (timeout)")
            pLen += r
        }
    }

    private fun nextContainer(): Triple<Int, Int, ByteArray> {
        fill(12)
        val len = u32(pending, 0)
        if (len < 12) throw IOException("Paket PTP tidak valid")
        fill(len)
        val type = u16(pending, 4)
        val code = u16(pending, 6)
        val payload = pending.copyOfRange(12, len)
        System.arraycopy(pending, len, pending, 0, pLen - len)
        pLen -= len
        return Triple(type, code, payload)
    }

    /** Pulihkan kamera yang macet: reset perangkat PTP dan buka blokir endpoint. Aman dipanggil kapan saja. */
    fun recover(full: Boolean = true) {
        pLen = 0
        if (full) try { conn.controlTransfer(0x21, 0x66, 0, intfNum, null, 0, 2000) } catch (_: Exception) {} // Device Reset
        for (ep in arrayOf(inEp, outEp)) {
            try { conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000) } catch (_: Exception) {} // CLEAR_FEATURE(ENDPOINT_HALT)
        }
        try { Thread.sleep(400) } catch (_: Exception) {}
        tid = 0
    }

    /** Buang sisa data lama di buffer (dipakai setelah error). */
    fun reset() { pLen = 0 }

    /** Setelah timeout di tengah transfer: kuras sisa data yang masih dikirim kamera supaya paket berikutnya tidak salah baca. */
    fun drain() {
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
        var w = conn.bulkTransfer(outEp, out, out.size, 3000)
        if (w < 0) { recover(true); w = conn.bulkTransfer(outEp, out, out.size, 3000) }
        if (w < 0) throw IOException("Gagal mengirim perintah ke kamera (0x" + code.toString(16) + "). Matikan lalu nyalakan kamera, colok ulang kabel")
        if (payload != null) {
            val dl = 12 + payload.size
            val db = ByteBuffer.allocate(dl).order(ByteOrder.LITTLE_ENDIAN)
            db.putInt(dl)
            db.putShort(2) // jenis: data
            db.putShort(code.toShort())
            db.putInt(tid)
            db.put(payload)
            val dw = conn.bulkTransfer(outEp, db.array(), dl, 3000)
            if (dw < 0) throw IOException("Gagal mengirim data ke kamera (0x" + code.toString(16) + ")")
        }
        val data = java.io.ByteArrayOutputStream()
        while (true) {
            val (type, c, pl) = nextContainer()
            when (type) {
                2 -> data.write(pl)
                3 -> { tid++; return Reply(c, data.toByteArray()) }
                else -> {}
            }
        }
    }

    // ---- Live view Canon EOS ----
    /** Ubah properti perangkat Canon EOS (0x9110): data = [ukuran, kode properti, nilai]. */
    fun canonSetProp(prop: Int, value: Int): Int {
        val bb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(12); bb.putInt(prop); bb.putInt(value)
        return commandX(0x9110, bb.array()).code
    }

    /** Satu frame live view (JPEG) dari 0x9153. Pasangan (kode balasan, JPEG atau null bila belum siap). */
    fun canonLiveFrame(): Pair<Int, ByteArray?> {
        val r = command(0x9153, 0x00200000)
        if (r.code != 0x2001) return Pair(r.code, null)
        val d = r.data
        var s = -1
        for (i in 0 until d.size - 3) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD8.toByte() && d[i + 2] == 0xFF.toByte()) { s = i; break }
        }
        if (s < 0) return Pair(r.code, null)
        var e = -1
        for (i in d.size - 2 downTo s + 2) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD9.toByte()) { e = i + 2; break }
        }
        if (e < 0) return Pair(r.code, null)
        return Pair(r.code, d.copyOfRange(s, e))
    }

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
    fun pollEvents() {
        val r = command(0x9116)
        val d = r.data
        var o = 0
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
            o += sz
        }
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
        return DeviceInfo(man, model, ver, ser, ops)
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
