package id.my.rencanakita.photobooth

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** Mendeteksi kamera USB (khususnya Canon) dan membaca info dasarnya lewat PTP. */
class UsbCamera(private val ctx: Context, private val onChange: () -> Unit) {
    companion object {
        const val CANON_VID = 0x04A9
        private const val ACTION_PERMISSION = "id.my.rencanakita.photobooth.USB_PERMISSION"
    }

    private val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == UsbManager.ACTION_USB_DEVICE_DETACHED) Thread { closeSess() }.start()
            onChange()
        }
    }

    fun start() {
        if (registered) return
        val f = IntentFilter()
        f.addAction(ACTION_PERMISSION)
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, f)
        }
        registered = true
    }

    fun stop() {
        Thread { closeSess() }.start()
        if (!registered) return
        try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
        registered = false
    }

    private fun isStillImage(d: UsbDevice): Boolean {
        for (i in 0 until d.interfaceCount) {
            if (d.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) return true
        }
        return false
    }

    private fun find(id: Int): UsbDevice? = mgr.deviceList.values.firstOrNull { it.deviceId == id }

    private fun nameOf(d: UsbDevice): String {
        val n = try { d.productName } catch (_: Exception) { null }
        return n ?: String.format("USB %04x:%04x", d.vendorId, d.productId)
    }

    fun listJson(): String {
        val arr = JSONArray()
        mgr.deviceList.values.forEach { d ->
            val canon = d.vendorId == CANON_VID
            val ptp = isStillImage(d)
            if (!canon && !ptp) return@forEach
            arr.put(
                JSONObject()
                    .put("id", d.deviceId)
                    .put("name", nameOf(d))
                    .put("vid", String.format("%04x", d.vendorId))
                    .put("pid", String.format("%04x", d.productId))
                    .put("canon", canon)
                    .put("ptp", ptp)
                    .put("permitted", mgr.hasPermission(d)),
            )
        }
        return arr.toString()
    }

    fun requestPermission(id: Int) {
        val d = find(id) ?: return
        val intent = Intent(ACTION_PERMISSION).setPackage(ctx.packageName)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        mgr.requestPermission(d, PendingIntent.getBroadcast(ctx, 0, intent, flags))
    }

    private fun err(msg: String) = JSONObject().put("ok", false).put("error", msg).toString()

    /** Membuka koneksi PTP, membaca info kamera, lalu menutup lagi. Panggil dari thread latar. */
    fun info(id: Int): String = synchronized(lock) { closeSessLocked(); infoLocked(id) }

    private fun infoLocked(id: Int): String {
        val d = find(id) ?: return err("Perangkat tidak ditemukan. Colok ulang kabelnya.")
        if (!mgr.hasPermission(d)) return err("Izin USB belum diberikan. Tekan Izinkan dulu.")
        val conn = mgr.openDevice(d) ?: return err("Tidak bisa membuka perangkat USB.")
        var claimed: android.hardware.usb.UsbInterface? = null
        try {
            var intf: android.hardware.usb.UsbInterface? = null
            for (i in 0 until d.interfaceCount) {
                val x = d.getInterface(i)
                if (x.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) { intf = x; break }
            }
            if (intf == null) return err("Tidak ada antarmuka foto (PTP) pada perangkat ini.")
            if (!conn.claimInterface(intf, true)) return err("Gagal mengambil antarmuka USB.")
            claimed = intf
            var inEp: android.hardware.usb.UsbEndpoint? = null
            var outEp: android.hardware.usb.UsbEndpoint? = null
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                }
            }
            if (inEp == null || outEp == null) return err("Endpoint USB tidak lengkap.")
            val ptp = Ptp(conn, inEp, outEp, intf.id)
            ptp.recover(false)
            val di = ptp.deviceInfo()
            val sess = ptp.openSession()
            val sessionOk = sess == 0x2001 || sess == 0x201E
            if (sessionOk) try { ptp.closeSession() } catch (_: Exception) {}
            val ops = JSONArray()
            di.operations.forEach { ops.put(String.format("%04x", it)) }
            return JSONObject()
                .put("ok", true)
                .put("manufacturer", di.manufacturer)
                .put("model", di.model)
                .put("version", di.deviceVersion)
                .put("serial", di.serial)
                .put("sessionCode", String.format("%04x", sess))
                .put("sessionOk", sessionOk)
                .put("initiateCapture", di.operations.contains(0x100E))
                .put("canonRemote", di.operations.contains(0x9114))
                .put("operations", ops)
                .toString()
        } catch (e: Exception) {
            return err(e.message ?: e.javaClass.simpleName)
        } finally {
            try { if (claimed != null) conn.releaseInterface(claimed) } catch (_: Exception) {}
            conn.close()
        }
    }

    // ================= Rana Canon dan ambil foto =================
    private val lock = Any()
    private class Sess(val id: Int, val conn: android.hardware.usb.UsbDeviceConnection, val intf: android.hardware.usb.UsbInterface, val ptp: Ptp)
    private var sess: Sess? = null
    private var liveOn = false
    private var lastEvt = 0L
    private var liveErr = ""
    private var liveFails = 0
    private var liveFrames = 0
    private var liveWaits = 0

    private fun closeSess() = synchronized(lock) { closeSessLocked() }

    private fun closeSessLocked() {
        val s = sess ?: return
        sess = null
        if (liveOn) {
            liveOn = false
            try { s.ptp.canonSetProp(0xD1B0, 0) } catch (_: Exception) {}
            try { s.ptp.command(0x9152) } catch (_: Exception) {}
        }
        try { s.ptp.command(0x9114, 0) } catch (_: Exception) {}
        try { s.ptp.closeSession() } catch (_: Exception) {}
        try { s.conn.releaseInterface(s.intf) } catch (_: Exception) {}
        try { s.conn.close() } catch (_: Exception) {}
    }

    /** Kamera Canon pertama yang terhubung (atau null). */
    fun firstCanon(): UsbDevice? = mgr.deviceList.values.firstOrNull { it.vendorId == CANON_VID && isStillImage(it) }

    private fun openSess(d: UsbDevice): Sess {
        val conn = mgr.openDevice(d) ?: throw java.io.IOException("Tidak bisa membuka perangkat USB.")
        var recoverTarget: Ptp? = null
        var claimedIntf: android.hardware.usb.UsbInterface? = null
        try {
            var intf: android.hardware.usb.UsbInterface? = null
            for (i in 0 until d.interfaceCount) {
                val x = d.getInterface(i)
                if (x.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) { intf = x; break }
            }
            if (intf == null) throw java.io.IOException("Tidak ada antarmuka foto (PTP) pada kamera.")
            if (!conn.claimInterface(intf, true)) throw java.io.IOException("Gagal mengambil antarmuka USB.")
            claimedIntf = intf
            var inEp: android.hardware.usb.UsbEndpoint? = null
            var outEp: android.hardware.usb.UsbEndpoint? = null
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                }
            }
            if (inEp == null || outEp == null) throw java.io.IOException("Endpoint USB tidak lengkap.")
            val ptp = Ptp(conn, inEp, outEp, intf.id)
            recoverTarget = ptp
            ptp.recover(false)
            try { ptp.deviceInfo() } catch (_: Exception) { ptp.reset() } // sama seperti Baca info: kamera Canon senang dibangunkan dulu
            var code = try { ptp.openSession() } catch (_: Exception) { -1 }
            if (code == -1) {
                ptp.reset(); Thread.sleep(500)
                try { ptp.closeSession() } catch (_: Exception) {}
                ptp.reset()
                code = ptp.openSession()
            }
            if (code != 0x2001 && code != 0x201E) throw java.io.IOException("Sesi kamera ditolak (0x" + code.toString(16) + ")")
            // Mode remote Canon: kamera menerima perintah rana dan mengirim event file baru.
            val rm = ptp.command(0x9114, 1)
            if (rm.code != 0x2001) throw java.io.IOException("Kamera menolak mode remote (0x" + rm.code.toString(16) + "). Pastikan kamera menyala dan bukan di mode video.")
            try { ptp.command(0x9115, 1) } catch (_: Exception) {}
            try { ptp.canonAdded() } catch (_: Exception) {}
            return Sess(d.deviceId, conn, intf, ptp)
        } catch (e: Exception) {
            try { recoverTarget?.recover(false) } catch (_: Exception) {}
            try { claimedIntf?.let { conn.releaseInterface(it) } } catch (_: Exception) {}
            try { conn.close() } catch (_: Exception) {}
            throw e
        }
    }

    /**
     * Jepret dengan kamera Canon, tunggu file JPEG baru, unduh, dan simpan ke dir/last.jpg.
     * Panggil dari thread latar. Mengembalikan JSON {ok, bytes, name} atau {ok:false, error}.
     */
    fun capture(dir: java.io.File): String = synchronized(lock) {
        // Live view dimatikan dulu supaya rana normal, lalu dinyalakan lagi setelah foto tiba.
        val wasLive = liveOn
        if (wasLive) liveStopLocked()
        var r = captureInner(dir)
        if (r.contains("\"ok\":false") && r.contains("timeout")) {
            // Sesi sudah dibuang oleh captureInner; buka ulang dan coba sekali lagi.
            try { Thread.sleep(800) } catch (_: Exception) {}
            r = captureInner(dir)
        }
        if (wasLive) {
            try { liveStartLocked() } catch (_: Exception) {}
        }
        r
    }

    private fun captureInner(dir: java.io.File): String = synchronized(lock) {
        var step = "membuka sesi"
        val t0 = System.currentTimeMillis()
        val marks = StringBuilder()
        fun mark(n: String) { marks.append(n).append('=').append(System.currentTimeMillis() - t0).append("ms ") }
        try {
            val d = firstCanon() ?: return@synchronized err("Kamera Canon tidak terdeteksi. Cek kabel OTG.")
            if (!mgr.hasPermission(d)) return@synchronized err("Izin USB belum diberikan.")
            var s = sess
            if (s == null || s.id != d.deviceId) { closeSessLocked(); s = openSess(d); sess = s }
            val ptp = s.ptp
            mark("sesi")
            step = "membaca event"
            try { ptp.canonAdded() } catch (_: Exception) {} // buang event lama
            step = "menekan rana"
            // Canon baru menjawab setelah autofokus selesai; di ruangan gelap AF bisa lama, jadi batas tunggunya panjang.
            ptp.readTimeout = 20000
            var r: Ptp.Reply
            try {
                r = ptp.command(0x9128, 3, 0)
                if (r.code != 0x2001) {
                    try { ptp.command(0x9129, 3) } catch (_: Exception) {}
                    Thread.sleep(500)
                    r = ptp.command(0x9128, 3, 0)
                }
                try { ptp.command(0x9129, 3) } catch (_: Exception) {}
            } finally { ptp.readTimeout = 8000 }
            mark("rana")
            if (r.code != 0x2001) return@synchronized err("Kamera tidak bisa menjepret (kode 0x" + r.code.toString(16) + "). Fokus gagal atau kamera sibuk.")
            step = "menunggu foto"
            val deadline = System.currentTimeMillis() + 15000
            var got: Ptp.Added? = null
            var sawOther = false
            while (got == null && System.currentTimeMillis() < deadline) {
                for (a in ptp.canonAdded()) {
                    if (a.format == 0x3801 || a.name.uppercase().endsWith(".JPG")) { got = a; break } else sawOther = true
                }
                if (got == null) Thread.sleep(50)
            }
            if (got == null) {
                return@synchronized err(
                    if (sawOther) "Kamera hanya menyimpan RAW. Ubah kualitas gambar ke JPEG atau RAW+JPEG."
                    else "Foto dari kamera tidak datang. Pastikan kartu memori terpasang dan kualitas gambar JPEG.",
                )
            }
            mark("foto-siap")
            step = "mengunduh foto"
            val obj = ptp.command(0x1009, got.oid)
            if (obj.code != 0x2001 || obj.data.isEmpty()) return@synchronized err("Gagal mengunduh foto dari kamera (0x" + obj.code.toString(16) + ").")
            mark("unduh")
            try { ptp.command(0x9117, got.oid) } catch (_: Exception) {}
            mark("hapus")
            dir.mkdirs()
            java.io.File(dir, "last.jpg").writeBytes(obj.data)
            JSONObject().put("ok", true).put("bytes", obj.data.size).put("name", got.name).put("timing", marks.toString().trim()).toString()
        } catch (e: Exception) {
            val s0 = sess
            sess = null
            if (s0 != null) {
                try { s0.ptp.recover(false) } catch (_: Exception) {}
                try { s0.conn.releaseInterface(s0.intf) } catch (_: Exception) {}
                try { s0.conn.close() } catch (_: Exception) {}
            }
            err("(" + step + ") " + (e.message ?: e.javaClass.simpleName))
        }
    }

    // ================= Live view =================
    private fun ensureSessLocked(): Sess {
        val d = firstCanon() ?: throw java.io.IOException("Kamera Canon tidak terdeteksi. Cek kabel OTG.")
        if (!mgr.hasPermission(d)) throw java.io.IOException("Izin USB belum diberikan.")
        var s = sess
        if (s == null || s.id != d.deviceId) { closeSessLocked(); s = openSess(d); sess = s }
        return s
    }

    private fun dropSessLocked() {
        val s0 = sess
        sess = null
        liveOn = false
        if (s0 != null) {
            try { s0.ptp.recover(false) } catch (_: Exception) {}
            try { s0.conn.releaseInterface(s0.intf) } catch (_: Exception) {}
            try { s0.conn.close() } catch (_: Exception) {}
        }
    }

    /** Jalankan satu langkah live view dan catat hasilnya (kode balasan atau pesan error) untuk diagnosa. */
    private fun liveStep(log: StringBuilder, name: String, f: () -> Int): Int {
        val t0 = System.currentTimeMillis()
        return try {
            val c = f()
            log.append(name).append('=').append(c.toString(16)).append(' ')
            c
        } catch (e: Exception) {
            log.append(name).append(": ").append(e.message ?: e.javaClass.simpleName).append(" (").append(System.currentTimeMillis() - t0).append("ms) ")
            -1
        }
    }

    /** Nyalakan live view (keluaran EVF ke PC). Melempar error bila kamera menolak. */
    private fun liveStartLocked() {
        val s = ensureSessLocked()
        val p = s.ptp
        val log = StringBuilder()
        p.readTimeout = 3500
        try {
            liveStep(log, "events0") { p.pollEvents(); 0x2001 }
            liveStep(log, "9151") { p.command(0x9151).code }                   // InitiateViewfinder (badan lama; yang baru boleh menolak)
            liveStep(log, "evfMode") { p.canonSetProp(0xD1B1, 1) }             // EVF mode: nyala
            val r = liveStep(log, "evfOut") { p.canonSetProp(0xD1B0, 2) }      // EVF keluar ke PC
            liveStep(log, "events1") { p.pollEvents(); 0x2001 }
            if (r == 0x2003 || r == 0x2002) {
                // Sesi lama sudah mati di kamera: buang dan mulai dari awal sekali lagi.
                p.readTimeout = 8000
                dropSessLocked()
                val s2 = ensureSessLocked()
                val r2 = liveStep(log, "evfOut2") { s2.ptp.canonSetProp(0xD1B1, 1); s2.ptp.canonSetProp(0xD1B0, 2) }
                if (r2 == 0x2001) { liveOn = true; lastEvt = System.currentTimeMillis(); liveErr = ""; liveFails = 0; liveFrames = 0; liveWaits = 0; return }
            }
            if (r != 0x2001) {
                p.reset()
                throw java.io.IOException("Kamera menolak live view. Rincian: " + log.toString().trim() + ". Pastikan kamera menyala, bukan mode video, tanpa menu terbuka.")
            }
            liveOn = true
            lastEvt = System.currentTimeMillis()
            liveErr = ""; liveFails = 0; liveFrames = 0; liveWaits = 0
        } finally {
            p.readTimeout = 8000
        }
    }

    private fun liveStopLocked() {
        val s = sess
        if (s != null && liveOn) {
            try { s.ptp.canonSetProp(0xD1B0, 0) } catch (_: Exception) {}
            try { s.ptp.command(0x9152) } catch (_: Exception) {}
        }
        liveOn = false
    }

    fun liveStart(): String = synchronized(lock) {
        try {
            if (!liveOn) liveStartLocked()
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            dropSessLocked()
            err("(live view) " + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** Ambil satu frame live view dan simpan ke dir/live.jpg. {ok, wait?:true} bila kamera belum siap. */
    fun liveFrame(dir: java.io.File): String = synchronized(lock) {
        try {
            if (!liveOn || sess == null) {
                return@synchronized err("Live view belum aktif" + if (liveErr.isNotEmpty()) ". Penyebab: $liveErr" else "")
            }
            val p = sess!!.ptp
            p.readTimeout = if (liveFrames == 0) 9000 else 4000   // frame pertama butuh waktu: cermin kamera naik dulu
            val (code, jpeg) = try {
                val now = System.currentTimeMillis()
                if (now - lastEvt > 700) { lastEvt = now; try { p.pollEvents() } catch (_: Exception) { p.reset() } } // kuras event supaya kamera tidak macet
                p.canonLiveFrame()
            } finally { p.readTimeout = 8000 }
            if (jpeg == null) {
                liveErr = "kamera belum mengirim gambar (kode 0x" + code.toString(16) + ")"
                if (code == 0x2001 || code == 0xA102 || code == 0x2019) {
                    // Terlalu lama tanpa gambar: minta ulang keluaran EVF ke PC (kamera kadang mematikannya sendiri).
                    if (++liveWaits > 40) { liveWaits = 0; try { p.canonSetProp(0xD1B0, 2) } catch (_: Exception) { p.drain() } }
                    return@synchronized JSONObject().put("ok", true).put("wait", true).put("note", liveErr).toString()
                }
                if (code == 0x2003 || code == 0x2002) {
                    // Sesi ditutup kamera (mis. setelah tidur atau diputus): buka sesi baru dan nyalakan live view lagi.
                    dropSessLocked()
                    liveStartLocked()
                    return@synchronized JSONObject().put("ok", true).put("wait", true).put("note", "sesi dibuka ulang").toString()
                }
                return@synchronized err("Live view ditolak (0x" + code.toString(16) + ")")
            }
            dir.mkdirs()
            val tmp = java.io.File(dir, "live.tmp")
            tmp.writeBytes(jpeg)
            tmp.renameTo(java.io.File(dir, "live.jpg"))
            liveFails = 0; liveWaits = 0; liveFrames++
            JSONObject().put("ok", true).put("bytes", jpeg.size).toString()
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            liveErr = "frame ke-" + (liveFrames + 1) + ": " + msg
            liveFails++
            try { sess?.ptp?.drain() } catch (_: Exception) {}
            if (liveFails >= 3) dropSessLocked()   // baru dibuang setelah gagal 3x berturut-turut
            err("(frame live view) $msg")
        }
    }

    fun liveStop(): String = synchronized(lock) {
        try { liveStopLocked() } catch (_: Exception) {}
        JSONObject().put("ok", true).toString()
    }

    // ================= Setelan eksposur dan pemicu dari kamera =================
    private val PROP_KEYS = linkedMapOf("av" to 0xD101, "tv" to 0xD102, "iso" to 0xD103, "wb" to 0xD109, "mode" to 0xD105)

    private fun propsJsonLocked(p: Ptp): String {
        val o = JSONObject().put("ok", true).put("live", liveOn)
        val av = JSONObject()
        for ((k, code) in PROP_KEYS) {
            p.props[code]?.let { o.put(k, it) }
            p.avail[code]?.let { arr -> val ja = JSONArray(); arr.forEach { ja.put(it) }; av.put(k, ja) }
        }
        return o.put("avail", av).toString()
    }

    /** Nilai ISO, aperture, shutter, WB sekarang plus pilihan yang diizinkan kamera. */
    fun props(): String = synchronized(lock) {
        try {
            val s = ensureSessLocked()
            s.ptp.readTimeout = 4000
            try { s.ptp.pollEvents() } finally { s.ptp.readTimeout = 8000 }
            propsJsonLocked(s.ptp)
        } catch (e: Exception) {
            if (!liveOn) dropSessLocked()
            err("(setelan kamera) " + (e.message ?: e.javaClass.simpleName))
        }
    }

    fun setProp(key: String, value: Int): String = synchronized(lock) {
        try {
            val code = PROP_KEYS[key] ?: return@synchronized err("Setelan tidak dikenal: $key")
            val s = ensureSessLocked()
            var r = s.ptp.canonSetProp(code, value)
            if (r == 0x2003 || r == 0x2002) { val wasLive = liveOn; dropSessLocked(); val s2 = ensureSessLocked(); r = s2.ptp.canonSetProp(code, value); if (wasLive) try { liveStartLocked() } catch (_: Exception) {} }
            if (r != 0x2001) return@synchronized err("Kamera menolak mengubah setelan (0x" + r.toString(16) + "). Untuk aperture dan shutter, putar dial kamera ke M.")
            val sx = sess ?: s
            try { Thread.sleep(120); sx.ptp.pollEvents() } catch (_: Exception) {}
            propsJsonLocked(sx.ptp)
        } catch (e: Exception) {
            err("(ubah setelan) " + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** Siapkan pemicu dari tombol kamera: buang objek lama yang belum diambil. */
    fun shotArm(): String = synchronized(lock) {
        try {
            val s = ensureSessLocked()
            s.ptp.canonAdded()
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) { err("(siapkan pemicu) " + (e.message ?: e.javaClass.simpleName)) }
    }

    /** Cek sekali apakah tamu sudah menekan rana kamera. Bila ada JPEG baru: unduh ke dir/last.jpg, {ok, got:true}. */
    fun shotPoll(dir: java.io.File): String = synchronized(lock) {
        try {
            val s = ensureSessLocked()
            val p = s.ptp
            val got = p.canonAdded().firstOrNull { it.format == 0x3801 || it.name.uppercase().endsWith(".JPG") }
                ?: return@synchronized JSONObject().put("ok", true).put("got", false).toString()
            val obj = p.command(0x1009, got.oid)
            if (obj.code != 0x2001 || obj.data.isEmpty()) return@synchronized err("Gagal mengunduh foto dari kamera (0x" + obj.code.toString(16) + ").")
            try { p.command(0x9117, got.oid) } catch (_: Exception) {}
            dir.mkdirs()
            java.io.File(dir, "last.jpg").writeBytes(obj.data)
            JSONObject().put("ok", true).put("got", true).put("bytes", obj.data.size).toString()
        } catch (e: Exception) {
            try { sess?.ptp?.drain() } catch (_: Exception) {}
            err("(menunggu rana kamera) " + (e.message ?: e.javaClass.simpleName))
        }
    }
}
