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
            if (i.action == UsbManager.ACTION_USB_DEVICE_DETACHED) { Ptp.log("kabel dicabut"); liveOn = false; Thread { closeSess() }.start() }
            if (i.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) Ptp.log("kabel dicolok")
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

    /** Aplikasi ke latar belakang: matikan live view (hemat baterai), koneksi USB tetap dipegang. */
    fun pause() {
        Thread { synchronized(lock) { try { liveStopLocked() } catch (_: Exception) {} } }.start()
    }

    /** Log USB terakhir untuk Diagnosa. */
    fun logText(): String = Ptp.dump()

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

    /** Semua perangkat USB beserta antarmukanya (untuk Diagnosa: cek printer USB dan dukungan IPP-over-USB). Hanya membaca daftar, tanpa membuka koneksi. */
    fun allDevicesJson(): String {
        val arr = JSONArray()
        mgr.deviceList.values.forEach { d ->
            val ifs = JSONArray()
            for (i in 0 until d.interfaceCount) {
                val f = d.getInterface(i)
                ifs.put(JSONObject().put("cls", f.interfaceClass).put("sub", f.interfaceSubclass).put("proto", f.interfaceProtocol))
            }
            val printer = (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_PRINTER }
            val ippUsb = (0 until d.interfaceCount).any { val f = d.getInterface(it); f.interfaceClass == UsbConstants.USB_CLASS_PRINTER && f.interfaceSubclass == 1 && f.interfaceProtocol == 4 }
            arr.put(
                JSONObject()
                    .put("name", nameOf(d))
                    .put("vid", String.format("%04x", d.vendorId))
                    .put("pid", String.format("%04x", d.productId))
                    .put("printer", printer)
                    .put("ippUsb", ippUsb)
                    .put("interfaces", ifs),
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

    /** Info kamera lewat sesi bersama (tanpa membuka koneksi USB kedua yang bisa menutup sesi aplikasi). */
    fun info(@Suppress("UNUSED_PARAMETER") id: Int): String = synchronized(lock) {
        try {
            val s = ensureSessLocked()
            val p = s.ptp
            val di = p.lastInfo ?: p.deviceInfo()
            try { p.drainEvents() } catch (_: Exception) {}
            val ops = JSONArray()
            di.operations.forEach { ops.put(String.format("%04x", it)) }
            val pk = JSONArray()
            p.props.keys.sorted().forEach { pk.put(String.format("%04x", it)) }
            JSONObject()
                .put("ok", true)
                .put("manufacturer", di.manufacturer)
                .put("model", di.model)
                .put("version", di.deviceVersion)
                .put("serial", di.serial)
                .put("sessionOk", true)
                .put("liveOn", liveOn)
                .put("initiateViewfinder9151", di.operations.contains(0x9151))
                .put("getViewFinderData9153", di.operations.contains(0x9153))
                .put("keepDeviceOn911D", di.operations.contains(0x911D))
                .put("evfOutput_D1B0", p.props[0xD1B0]?.let { String.format("%x", it) } ?: "belum dilaporkan")
                .put("evfMode_D1B1", p.props[0xD1B1]?.let { String.format("%x", it) } ?: "belum dilaporkan")
                .put("prop_D1B3", p.props[0xD1B3]?.let { String.format("%x", it) } ?: "belum dilaporkan")
                .put("expoSim_D1B7", p.props[0xD1B7]?.let { String.format("%x", it) } ?: "belum dilaporkan")
                .put("expoSim_D1B7_pilihan", p.avail[0xD1B7]?.joinToString(",") { Integer.toHexString(it) } ?: "-")
                .put("afMethod_D1BA", p.props[0xD1BA]?.let { String.format("%x", it) } ?: "belum dilaporkan")
                .put("afMethod_D1BA_pilihan", p.avail[0xD1BA]?.joinToString(",") { Integer.toHexString(it) } ?: "-")
                .put("simpanKe_D11C", p.props[0xD11C]?.let { String.format("%x", it) } ?: "belum dilaporkan")
                .put("simpanKe_D11C_pilihan", p.avail[0xD11C]?.joinToString(",") { Integer.toHexString(it) } ?: "-")
                .put("reportedProps", pk)
                .put("operations", ops)
                .toString()
        } catch (e: Exception) {
            recoverInPlaceLocked()
            err(e.message ?: e.javaClass.simpleName)
        }
    }

    // ================= Rana Canon dan ambil foto =================
    private val lock = Any()
    private class Sess(val id: Int, val conn: android.hardware.usb.UsbDeviceConnection, val intf: android.hardware.usb.UsbInterface, val ptp: Ptp)
    private var sess: Sess? = null
    @Volatile private var liveOn = false
    private var lastEvt = 0L
    private var liveErr = ""
    private var liveFails = 0
    private var liveFrames = 0
    private var liveWaits = 0
    private var lastKeep = 0L
    private var liveParam = 0x00200000
    private var frameCount = 0
    private var lastHeal = 0L
    @Volatile private var lastFrameAt = 0L
    private var stopAt = 0L

    private fun closeSess() = synchronized(lock) { closeSessLocked() }

    private fun closeSessLocked() {
        val s = sess ?: return
        sess = null
        if (liveOn) {
            liveOn = false
            try { s.ptp.canonSetProp(0xD1B0, 0) } catch (_: Exception) {}
        }
        // Tanpa CloseSession: beberapa bodi EOS baru bermasalah setelahnya; OpenSession berikutnya menerima 0x201E.
        try { s.ptp.command(0x9114, 0) } catch (_: Exception) {}
        try { s.conn.releaseInterface(s.intf) } catch (_: Exception) {}
        try { s.conn.close() } catch (_: Exception) {}
    }

    // Catatan: Canon EOS tidak memakai jalur interrupt untuk event (event diambil lewat 0x9116).
    // Thread pembaca interrupt dengan bulkTransfer 1000 ms dulu membuat frame live view tertahan sampai 1 detik
    // (array dikunci JNI selama menunggu sehingga GC dan transfer lain ikut tertahan), jadi sengaja tidak dipakai.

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
            ptp.drain()
            ptp.recover(false)
            try { ptp.deviceInfo() } catch (_: Exception) { ptp.reset() } // sama seperti Baca info: kamera Canon senang dibangunkan dulu
            Ptp.log("buka koneksi USB ke kamera")
            var code = -1
            var lastErr: Exception? = null
            for (attempt in 0 until 4) {
                code = try { ptp.openSession() } catch (e: Exception) { lastErr = e; -1 }
                if (code == 0x2001 || code == 0x201E) break
                // Koneksi baru kadang belum siap menerima perintah pertama: kuras, buka blokir, tunggu, ulangi.
                Ptp.log("OpenSession percobaan " + (attempt + 1) + " gagal (" + (if (code == -1) lastErr?.message else Integer.toHexString(code)) + ")")
                ptp.drain(); ptp.recover(false); Thread.sleep(600L * (attempt + 1))
            }
            if (code == -1) throw lastErr ?: java.io.IOException("Sesi kamera tidak bisa dibuka")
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
    /**
     * Autofokus duluan saat hitung mundur, supaya saat jepret fokus sudah siap dan rana tidak telat.
     * Perintah DoAf 0x9154, sama dengan "autofocusdrive" di libgphoto2. Hanya saat live view nyala.
     * Kalau gagal tidak apa-apa: jepret tetap menekan setengah (AF) seperti biasa.
     */
    fun preFocus(): String = synchronized(lock) {
        val s = sess
        if (s == null || !liveOn) return@synchronized err("live view mati")
        try {
            val t = System.currentTimeMillis()
            val r = s.ptp.command(0x9154)
            Ptp.log("fokus duluan: 0x" + Integer.toHexString(r.code) + " (" + (System.currentTimeMillis() - t) + " ms)")
            JSONObject().put("ok", r.code == 0x2001).put("code", r.code).toString()
        } catch (e: Exception) {
            Ptp.log("fokus duluan gagal: " + e.message)
            err(e.message ?: "gagal")
        }
    }

    fun capture(dir: java.io.File): String = synchronized(lock) {
        // Seperti libgphoto2: rana ditekan dengan live view tetap menyala (mematikan-menyalakan EVF tiap foto membebani kamera).
        Ptp.log("jepret (live view " + (if (liveOn) "nyala" else "mati") + ")")
        var r = captureInner(dir)
        if (r.contains("\"ok\":false") && r.contains("timeout")) {
            // Sesi sudah dibuang oleh captureInner; buka ulang dan coba sekali lagi.
            try { Thread.sleep(800) } catch (_: Exception) {}
            r = captureInner(dir)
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
            // Urutan rana sesuai panduan: tekan setengah (AF) -> 250 ms -> tekan penuh -> 100 ms -> lepas penuh -> lepas setengah.
            var r: Ptp.Reply
            try {
                val tHalf = System.currentTimeMillis()
                val half = ptp.command(0x9128, 1, 0)
                // tekan setengah baru dijawab setelah AF selesai (lihat libgphoto2), jadi lamanya = waktu fokus
                Ptp.log("AF saat jepret " + (System.currentTimeMillis() - tHalf) + " ms (0x" + Integer.toHexString(half.code) + ")")
                Thread.sleep(250)
                r = ptp.command(0x9128, 2, 0)
                Thread.sleep(100)
                try { ptp.command(0x9129, 2) } catch (_: Exception) {}
                try { ptp.command(0x9129, 1) } catch (_: Exception) {}
                if (half.code != 0x2001 && r.code == 0x2001) Ptp.log("tekan setengah dijawab 0x" + Integer.toHexString(half.code))
            } finally { ptp.readTimeout = 20000 }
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
            // Setelah jepret kamera mengirim beberapa event susulan (cermin, sisa jepretan, keluaran EVF): kuras sampai kosong,
            // lalu pastikan keluaran EVF ke PC masih menyala agar live view langsung lanjut.
            try { ptp.drainEvents() } catch (_: Exception) {}
            if (liveOn) { val o = ptp.props[0xD1B0]; if (o != null && o and 2 == 0) try { setPropRetry(ptp, 0xD1B0, 2) } catch (_: Exception) {} }
            dir.mkdirs()
            java.io.File(dir, "last.jpg").writeBytes(obj.data)
            JSONObject().put("ok", true).put("bytes", obj.data.size).put("name", got.name).put("timing", marks.toString().trim()).toString()
        } catch (e: Exception) {
            Ptp.log("jepret gagal (" + step + "): " + e.message)
            recoverInPlaceLocked()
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

    /**
     * Pulihkan kamera tanpa menutup koneksi USB: kuras pipa, buka blokir endpoint, OpenSession lagi (0x201E = masih terbuka),
     * mode remote dan event. Membuka ulang koneksi justru sering gagal di perintah pertama, jadi itu jalan terakhir.
     */
    private fun recoverInPlaceLocked(): Boolean {
        val s = sess ?: return false
        val p = s.ptp
        val wasLive = liveOn
        Ptp.log("pemulihan di tempat (live " + wasLive + ")")
        return try {
            p.drain(); p.recover(false)
            val code = p.openSession()
            if (code != 0x2001 && code != 0x201E) throw java.io.IOException("OpenSession " + Integer.toHexString(code))
            p.command(0x9114, 1)
            try { p.command(0x9115, 1) } catch (_: Exception) {}
            p.props.remove(0xD1B0)
            liveOn = false
            if (wasLive) liveStartLocked()
            Ptp.log("pemulihan di tempat berhasil")
            true
        } catch (e: Exception) {
            Ptp.log("pemulihan di tempat gagal: " + e.message + ", koneksi dibuka ulang")
            dropSessLocked()
            try { Thread.sleep(800) } catch (_: Exception) {}
            try { if (wasLive) liveStartLocked() else ensureSessLocked(); true } catch (e2: Exception) { Ptp.log("buka ulang gagal: " + e2.message); false }
        }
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

    /** Kirim KeepDeviceOn (0x911D) tiap ~10 dtk supaya kamera tidak mati sendiri (pola libgphoto2). */
    private fun keepAliveLocked(p: Ptp) {
        val now = System.currentTimeMillis()
        if (now - lastKeep < 10000) return
        lastKeep = now
        if (p.lastInfo?.operations?.contains(0x911D) == false) return
        try { p.command(0x911D) } catch (_: Exception) { p.drain() }
    }

    /** Set properti dengan ulang singkat bila kamera sibuk (0x2019). */
    private fun setPropRetry(p: Ptp, prop: Int, v: Int): Int {
        var r = p.canonSetProp(prop, v)
        var i = 0
        while (r == 0x2019 && i++ < 10) { Thread.sleep(50); p.drainEvents(); r = p.canonSetProp(prop, v) }
        return r
    }

    /**
     * Nyalakan live view seperti libgphoto2: kuras event sampai kamera melaporkan 0xD1B0, lalu EVF mode = 1
     * dan keluaran EVF = PC hanya bila belum. Tanpa InitiateViewfinder (0x9151).
     */
    private fun liveStartLocked(retried: Boolean = false) {
        val s = ensureSessLocked()
        val p = s.ptp
        val log = StringBuilder()
        liveStep(log, "events") { p.drainEvents(); 0x2001 }
        var waitN = 0
        while (!p.props.containsKey(0xD1B0) && waitN < 10) { Thread.sleep(50); try { p.drainEvents() } catch (_: Exception) { p.drain() }; waitN++ }
        log.append("D1B0=").append(p.props[0xD1B0]?.toString(16) ?: "-").append(' ')
        // Properti mode EVF: libgphoto2 memakai 0xD1B1; beberapa aplikasi Android memakai 0xD1B3. Pakai yang dilaporkan kamera.
        val modeProp = if (p.props.containsKey(0xD1B1)) 0xD1B1 else if (p.props.containsKey(0xD1B3)) 0xD1B3 else 0
        if (modeProp != 0 && p.props[modeProp] != 1) liveStep(log, "mode" + modeProp.toString(16)) { setPropRetry(p, modeProp, 1) }
        // Panduan: SaveTo (0xD11C) = 3 (kartu + host) sebelum live view, hanya bila nilai itu ada di daftar pilihan kamera.
        val saveTo = p.props[0xD11C]
        val saveAvail = p.avail[0xD11C]
        if (saveTo != null && saveTo != 3 && (saveAvail == null || saveAvail.contains(3))) liveStep(log, "saveTo3") { setPropRetry(p, 0xD11C, 3) }
        val cur = p.props[0xD1B0] ?: 0
        val r = if (cur and 2 != 0) 0x2001 else liveStep(log, "evfOut") { setPropRetry(p, 0xD1B0, 2) }
        if ((r == 0x2003 || r == 0x2002 || r == -1) && !retried) {
            // Sesi atau stream rusak: pulihkan di tempat lalu ulangi sekali.
            Ptp.log("live view start gagal (" + log.toString().trim() + "), dipulihkan")
            liveOn = false
            val p2 = sess?.ptp
            if (p2 != null) {
                try { p2.drain(); p2.recover(false); p2.openSession(); p2.command(0x9114, 1); p2.command(0x9115, 1); p2.props.remove(0xD1B0) } catch (_: Exception) { dropSessLocked() }
            }
            return liveStartLocked(true)
        }
        if (r != 0x2001) {
            throw java.io.IOException("Kamera menolak live view. Rincian: " + log.toString().trim() + ". Pastikan Wi-Fi kamera Disable, LV func. setting Enable, bukan mode video, tanpa menu terbuka.")
        }
        // AF method live view (0xD1BA, LvAfSystem di libgphoto2): 2 = deteksi wajah+pelacakan, berat untuk DIGIC 7.
        // Ganti ke 1 (Live / FlexiZone-Single) bila kamera mengizinkan. Exposure simulation (0xD1B7) hanya dicatat.
        val af = p.props[0xD1BA]
        val afAvail = p.avail[0xD1BA]
        if (af == 2 && (afAvail == null || afAvail.contains(1))) liveStep(log, "afLive") { setPropRetry(p, 0xD1BA, 1) }
        log.append("AF=").append(p.props[0xD1BA]?.toString(16) ?: "-").append(" expoSim=").append(p.props[0xD1B7]?.toString(16) ?: "-").append(' ')
        try { p.drainEvents() } catch (_: Exception) {}
        Ptp.log("live view nyala: " + log.toString().trim())
        liveOn = true
        lastFrameAt = System.currentTimeMillis()
        lastEvt = System.currentTimeMillis()
        liveErr = ""; liveFails = 0; liveFrames = 0; liveWaits = 0
    }

    private fun liveStopLocked() {
        val s = sess
        if (s != null && liveOn) {
            Ptp.log("live view dimatikan")
            try { s.ptp.canonSetProp(0xD1B0, 0) } catch (_: Exception) {}
            try { s.ptp.drainEvents() } catch (_: Exception) {}
        }
        liveOn = false
    }

    fun liveStart(): String = synchronized(lock) {
        try {
            stopAt = 0
            if (!liveOn) liveStartLocked()
            lastFrameAt = System.currentTimeMillis()
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            Ptp.log("live view gagal: " + e.message)
            err("(live view) " + (e.message ?: e.javaClass.simpleName))
        }
    }

    /**
     * Ambil satu frame live view ke dir/live.jpg. Sebelum tiap percobaan event dikuras; 0xA102/0x2019 diulang
     * dengan jeda try*5 ms sampai 3 dtk (pola libgphoto2). {ok, wait:true} bila kamera belum mengirim gambar.
     */
    /** Frame JPEG terakhir (untuk gambar langsung oleh Android) dan nomor urut berkas live.jpg terakhir yang ditulis. */
    @Volatile var lastJpeg: ByteArray? = null
    @Volatile var lastOff = 0
    @Volatile var lastLen = 0
    @Volatile var lastUsbMs = 0L
    @Volatile var liveSeq = 0

    fun liveFrame(dir: java.io.File, write: Boolean = true): String = synchronized(lock) {
        try {
            if (!liveOn || sess == null) {
                return@synchronized err("Live view belum aktif" + if (liveErr.isNotEmpty()) ". Penyebab: $liveErr" else "")
            }
            val p = sess!!.ptp
            lastFrameAt = System.currentTimeMillis()
            // Pulihkan sendiri hanya bila kamera melaporkan keluaran EVF ke PC mati, paling sering tiap 5 dtk.
            val out = p.props[0xD1B0]
            if (out != null && out and 2 == 0 && System.currentTimeMillis() - lastHeal > 5000) { lastHeal = System.currentTimeMillis(); setPropRetry(p, 0xD1B0, 2) }
            // Satu permintaan 0x9153 per panggilan; satu GetEvent tiap 3 frame / 150 ms agar antrean event kamera
            // tidak menahan 0x9153 (bukan dikuras berulang sebelum tiap frame, yang dulu membuat kamera macet).
            frameCount++
            val now = System.currentTimeMillis()
            if (frameCount >= 3 || now - lastEvt > 150) {
                frameCount = 0; lastEvt = now
                try { p.pollEvents() } catch (e: java.io.IOException) { throw e }
            }
            val tUsb = System.currentTimeMillis()
            val fr = p.canonLiveFrameRaw(liveParam, quick = true)
            lastUsbMs = System.currentTimeMillis() - tUsb
            val code: Int = fr.code
            val jpeg: ByteArray? = fr.buf
            if (jpeg == null) {
                liveErr = "kamera belum mengirim gambar (kode 0x" + code.toString(16) + ")"
                if (code == 0x2003 || code == 0x2002) {
                    Ptp.log("frame: sesi tertutup (" + Integer.toHexString(code) + ")")
                    recoverInPlaceLocked()
                    return@synchronized JSONObject().put("ok", true).put("wait", true).put("note", "sesi dibuka ulang").toString()
                }
                if (code == 0x2001 || code == 0xA102 || code == 0x2019) {
                    // 3 dtk tanpa gambar (mis. kamera menampilkan review foto): alihkan keluaran EVF ke layar kamera lalu ke PC lagi.
                    liveWaits++
                    return@synchronized JSONObject().put("ok", true).put("wait", true).put("note", liveErr).toString()
                }
                return@synchronized err("Live view ditolak (0x" + code.toString(16) + ")")
            }
            lastJpeg = jpeg; lastOff = fr.off; lastLen = fr.len
            if (write) {
                dir.mkdirs()
                val tmp = java.io.File(dir, "live.tmp")
                java.io.FileOutputStream(tmp).use { it.write(jpeg, fr.off, fr.len) }
                tmp.renameTo(java.io.File(dir, "live.jpg"))
                liveSeq++
            }
            liveFails = 0; liveWaits = 0; liveFrames++
            JSONObject().put("ok", true).put("bytes", fr.len).toString()
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            liveErr = "frame ke-" + (liveFrames + 1) + ": " + msg
            liveFails++
            // Timeout atau stream bergeser: kuras, lalu pulihkan di tempat (tanpa membuka ulang koneksi).
            Ptp.log("frame gagal: $msg")
            try { sess?.ptp?.drain() } catch (_: Exception) {}
            if (liveFails >= 2) { liveFails = 0; recoverInPlaceLocked() }
            err("(frame live view) $msg")
        }
    }

    /**
     * Halaman berhenti meminta frame. Live view tidak langsung dimatikan (mematikan-menyalakan EVF berulang membebani kamera);
     * dimatikan otomatis bila 20 dtk tidak ada permintaan frame.
     */
    fun liveStop(): String {
        synchronized(lock) { stopAt = System.currentTimeMillis() }
        Thread {
            try { Thread.sleep(20500) } catch (_: Exception) {}
            synchronized(lock) {
                if (stopAt != 0L && liveOn && System.currentTimeMillis() - lastFrameAt >= 20000) { try { liveStopLocked() } catch (_: Exception) {} }
            }
        }.start()
        return JSONObject().put("ok", true).toString()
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
            // Saat live view jalan, nilai setelan sudah ikut diperbarui tiap beberapa frame (GetEvent).
            // Jangan kirim perintah tambahan: menguras event tiap 2,5 dtk membuat frame tersendat.
            if (!liveOn) s.ptp.drainEvents()
            propsJsonLocked(s.ptp)
        } catch (e: Exception) {
            if (!liveOn) recoverInPlaceLocked()
            err("(setelan kamera) " + (e.message ?: e.javaClass.simpleName))
        }
    }

    fun setProp(key: String, value: Int): String = synchronized(lock) {
        try {
            val code = PROP_KEYS[key] ?: return@synchronized err("Setelan tidak dikenal: $key")
            val s = ensureSessLocked()
            var r = s.ptp.canonSetProp(code, value)
            if (r == 0x2003 || r == 0x2002) { recoverInPlaceLocked(); val s2 = ensureSessLocked(); r = s2.ptp.canonSetProp(code, value) }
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

    // ================= Tes live view (Diagnosa) =================
    /** Nyalakan live view, coba 0x9153 dengan dua parameter, catat tiap jawaban kamera. Parameter yang berhasil dipakai seterusnya. */
    fun liveTest(dir: java.io.File): String = synchronized(lock) {
        val steps = JSONArray()
        val out = JSONObject().put("ok", false)
        try {
            val s = ensureSessLocked()
            val p = s.ptp
            val di = p.lastInfo
            out.put("model", di?.model ?: "-").put("op9151", di?.operations?.contains(0x9151)).put("op9153", di?.operations?.contains(0x9153))
            try { p.drainEvents() } catch (_: Exception) {}
            fun hx(k: Int) = p.props[k]?.let { Integer.toHexString(it) } ?: "-"
            out.put("sebelum", "D1B0=${hx(0xD1B0)} D1B1=${hx(0xD1B1)} D1B3=${hx(0xD1B3)} D11C=${hx(0xD11C)} mode=${hx(0xD105)}")
            val wasLive = liveOn
            if (!liveOn) {
                try { liveStartLocked(); steps.put("liveStart: ok") } catch (e: Exception) { steps.put("liveStart: " + e.message) }
            }
            out.put("sesudahStart", "D1B0=${hx(0xD1B0)} D1B1=${hx(0xD1B1)} D1B3=${hx(0xD1B3)}")
            var okParam = 0
            for (param in intArrayOf(0x00200000, 0x00100000)) {
                for (i in 0 until 10) {
                    val t0 = System.currentTimeMillis()
                    val line = try {
                        val ev = p.drainEvents()
                        val r = p.canonLiveFrameRaw(param)
                        if (r.jpeg != null) { dir.mkdirs(); java.io.File(dir, "live.jpg").writeBytes(r.jpeg); okParam = param }
                        "p=" + Integer.toHexString(param) + " #" + i + " ev=" + ev + " kode=" + Integer.toHexString(r.code) + " " + r.desc + (if (r.jpeg != null) " JPEG " + r.jpeg.size + "B" else "")
                    } catch (e: Exception) {
                        p.drain()
                        "p=" + Integer.toHexString(param) + " #" + i + " error: " + e.message
                    }
                    steps.put(line + " (" + (System.currentTimeMillis() - t0) + "ms)")
                    if (okParam != 0) break
                    Thread.sleep(300)
                }
                if (okParam != 0) break
            }
            // Ukur kecepatan beberapa cara (masing-masing 5 dtk, tanpa jeda antar-frame, GetEvent tiap 3 frame seperti booth).
            // Hasil hanya dilaporkan; jalur booth tidak diubah oleh tes ini.
            if (okParam != 0) {
                val hasil = JSONArray()
                fun bench(label: String, ms: Long = 5000) {
                    var okN = 0; var waitN = 0; var maxMs = 0L; var sumWait = 0L; var sumXfer = 0L; var sumBytes = 0L; var dims = ""
                    var err = ""
                    val tStart = System.currentTimeMillis()
                    var i = 0
                    while (System.currentTimeMillis() - tStart < ms) {
                        i++
                        val t0 = System.currentTimeMillis()
                        try {
                            if (i % 3 == 0) p.pollEvents()
                            val r = p.canonLiveFrameRaw(okParam, quick = true)
                            val dt = System.currentTimeMillis() - t0
                            if (dt > maxMs) maxMs = dt
                            if (r.buf != null) {
                                okN++; sumWait += p.lastWaitMs; sumXfer += p.lastXferMs; sumBytes += r.len
                                if (dims.isEmpty()) dims = jpegDims(r.buf, r.off, r.len)
                            } else {
                                waitN++
                                if (r.code != 0xA102 && r.code != 0x2019 && r.code != 0x2001) { err = "kode " + Integer.toHexString(r.code); break }
                                Thread.sleep(40)
                            }
                        } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName; break }
                    }
                    val dur = System.currentTimeMillis() - tStart
                    val o = JSONObject().put("cara", label)
                        .put("fps", String.format(java.util.Locale.US, "%.1f", okN * 1000.0 / maxOf(1L, dur)))
                        .put("frame", okN).put("belumSiap", waitN).put("maksMs", maxMs)
                    if (okN > 0) o.put("rataTungguKameraMs", sumWait / okN).put("rataTransferMs", sumXfer / okN)
                        .put("rataUkuranKB", sumBytes / okN / 1024).put("resolusi", dims)
                    if (err.isNotEmpty()) o.put("error", err)
                    hasil.put(o)
                    Ptp.log("tes " + label + ": " + o.toString())
                }
                // A. Cara baca sekarang (per potongan 16 KB, bergantian).
                bench("A baca biasa 16KB")
                // B. Baca antre: 4 permintaan 16 KB dipasang sekaligus.
                if (p.startAsync(4)) {
                    try { bench("B baca antre 4x16KB") } finally { p.stopAsync() }
                    try { p.drainEvents() } catch (_: Exception) {}
                } else hasil.put(JSONObject().put("cara", "B baca antre").put("error", "tidak bisa dipasang di HP ini"))
                out.put("hasil", hasil)
            }
            // Pastikan keluaran live view ke PC tetap menyala setelah tes (versi 0.8.7 sempat meninggalkannya di Medium).
            p.props[0xD1B0]?.let { if (it and 0xe != 2) try { setPropRetry(p, 0xD1B0, 2) } catch (_: Exception) {} }
            if (okParam != 0) liveParam = okParam
            if (!wasLive) liveStopLocked()
            out.put("ok", okParam != 0).put("paramDipakai", Integer.toHexString(liveParam))
        } catch (e: Exception) {
            steps.put("gagal: " + (e.message ?: e.javaClass.simpleName))
            recoverInPlaceLocked()
        }
        return@synchronized out.put("langkah", steps).toString()
    }

    /** Lebar x tinggi JPEG dari penanda SOF (untuk melihat ketajaman tiap ukuran live view). */
    private fun jpegDims(b: ByteArray, off: Int, len: Int): String {
        var i = off + 2
        val end = off + len
        while (i + 9 < end) {
            if (b[i] != 0xFF.toByte()) { i++; continue }
            val m = b[i + 1].toInt() and 0xFF
            if (m == 0xD8 || m == 0x01 || m in 0xD0..0xD7) { i += 2; continue }
            val segLen = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
            if (m in 0xC0..0xC3) {
                val h = ((b[i + 5].toInt() and 0xFF) shl 8) or (b[i + 6].toInt() and 0xFF)
                val w = ((b[i + 7].toInt() and 0xFF) shl 8) or (b[i + 8].toInt() and 0xFF)
                return "${w}x${h}"
            }
            i += 2 + segLen
        }
        return "?"
    }
}
