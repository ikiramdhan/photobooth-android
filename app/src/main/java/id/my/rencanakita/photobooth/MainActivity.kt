package id.my.rencanakita.photobooth

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

class MainActivity : Activity() {
    companion object {
        const val HOST = "photo.rencanakita.my.id"
        const val START_URL = "https://photo.rencanakita.my.id/booth.php"
        const val DIAG_URL = "file:///android_asset/diag.html"
    }

    private lateinit var web: WebView
    private lateinit var usb: UsbCamera
    private lateinit var liveView: android.view.TextureView
    private lateinit var nativeLive: NativeLive
    private val printer by lazy { Printer(this) }
    private var resumeNative = false
    @Volatile private var remoteOn = false

    /** Jembatan JavaScript. Hanya dipakai oleh halaman dari situs sendiri dan halaman diagnosa. */
    inner class Bridge {
        @JavascriptInterface
        fun list(): String = usb.listJson()

        @JavascriptInterface
        fun request(id: Int) {
            runOnUiThread { usb.requestPermission(id) }
        }

        @JavascriptInterface
        fun info(id: Int, reqId: String) {
            Thread {
                val json = usb.info(id)
                runOnUiThread {
                    web.evaluateJavascript(
                        "window.onPBInfo && window.onPBInfo(" + org.json.JSONObject.quote(reqId) + "," + json + ")",
                        null,
                    )
                }
            }.start()
        }

        /** Jepret dengan Canon USB. Hasil dikirim ke window.onPBCapture(reqId, json); foto ada di /__pbcam/last.jpg. */
        @JavascriptInterface
        fun capture(reqId: String) {
            Thread {
                val json = usb.capture(java.io.File(cacheDir, "pbcam"))
                runOnUiThread {
                    web.evaluateJavascript(
                        "window.onPBCapture && window.onPBCapture(" + org.json.JSONObject.quote(reqId) + "," + json + ")",
                        null,
                    )
                }
            }.start()
        }

        /** Autofokus duluan saat hitung mundur (tanpa jawaban ke JS; hasilnya ada di log USB). */
        @JavascriptInterface
        fun preFocus() { Thread { try { usb.preFocus() } catch (_: Exception) {} }.start() }

        /** Live view Canon: hasil dikirim ke window.onPBLive(reqId, json); frame terbaru ada di /__pbcam/live.jpg. */
        @JavascriptInterface
        fun liveStart(reqId: String) = liveCall(reqId) { usb.liveStart() }

        @JavascriptInterface
        fun liveFrame(reqId: String) = liveCall(reqId) { usb.liveFrame(java.io.File(cacheDir, "pbcam")) }

        @JavascriptInterface
        fun liveStop(reqId: String) = liveCall(reqId) { usb.liveStop() }

        private fun liveCall(reqId: String, work: () -> String) {
            Thread {
                val json = work()
                runOnUiThread {
                    web.evaluateJavascript(
                        "window.onPBLive && window.onPBLive(" + org.json.JSONObject.quote(reqId) + "," + json + ")",
                        null,
                    )
                }
            }.start()
        }

        /** Setelan eksposur Canon: hasil ke window.onPBLive(reqId, json). */
        @JavascriptInterface
        fun props(reqId: String) = liveCall(reqId) { usb.props() }

        @JavascriptInterface
        fun setProp(reqId: String, key: String, value: Int) = liveCall(reqId) { usb.setProp(key, value) }

        /** Pemicu dari tombol rana kamera. */
        @JavascriptInterface
        fun shotArm(reqId: String) = liveCall(reqId) { usb.shotArm() }

        @JavascriptInterface
        fun shotPoll(reqId: String) = liveCall(reqId) { usb.shotPoll(java.io.File(cacheDir, "pbcam")) }

        /** Bila aktif, tombol volume (remote Bluetooth biasanya mengirim Volume Naik) diteruskan ke halaman sebagai event 'pb-remote'. */
        @JavascriptInterface
        fun setRemote(on: Boolean) { remoteOn = on }

        /** Tes live view untuk Diagnosa: hasil ke window.onPBLive(reqId, json). */
        /** Log USB terakhir (untuk dikirim saat ada masalah). */
        @JavascriptInterface
        fun usbLog(): String = usb.logText()

        @JavascriptInterface
        fun liveTest(reqId: String) = liveCall(reqId) { usb.liveTest(java.io.File(cacheDir, "pbcam")) }

        /**
         * Live view native: {on, x, y, w, h (piksel layar), rot, mirror, filter, bg}.
         * Dipanggil halaman saat layar kamera tampil, berubah ukuran, atau filter diganti.
         */
        @JavascriptInterface
        fun nativeLive(json: String) {
            val o = try { org.json.JSONObject(json) } catch (_: Exception) { return }
            runOnUiThread {
                if (!o.optBoolean("on")) {
                    nativeLive.stop(); resumeNative = false
                    setNativeVisible(false)
                    return@runOnUiThread
                }
                val x = o.optDouble("x", 0.0).toFloat(); val y = o.optDouble("y", 0.0).toFloat()
                nativeLive.rect = android.graphics.RectF(x, y, x + o.optDouble("w", 0.0).toFloat(), y + o.optDouble("h", 0.0).toFloat())
                nativeLive.rot = o.optInt("rot", 0)
                nativeLive.mirror = o.optBoolean("mirror", false)
                nativeLive.filter = NativeLive.filterFor(o.optString("filter", "none"))
                try { nativeLive.bg = Color.parseColor(o.optString("bg", "#05070b")) } catch (_: Exception) {}
                setNativeVisible(o.optBoolean("show", true))
                nativeLive.start()
            }
        }

        /** Nomor urut frame terakhir yang ditulis ke /__pbcam/live.jpg. */
        @JavascriptInterface
        fun liveSeq(): Int = usb.liveSeq

        // ------------------------------------------------ printer (WiFi IPP / dialog Android)

        /** Cari printer di WiFi: hasil ke window.onPBPrint(reqId, json). */
        @JavascriptInterface
        fun printerFind(reqId: String) = printCall(reqId) { printer.discover() }

        /** Status printer (nama, siap/tidak, tinta, jenis kertas). addr: ipp://… atau alamat IP. */
        @JavascriptInterface
        fun printerStatus(reqId: String, addr: String) = printCall(reqId) { printer.status(addr) }

        /** Cetak gambar JPEG (data URL / base64) langsung ke printer. opt: {copies, mediaType, quality, borderless, source}. */
        @JavascriptInterface
        fun printerPrint(reqId: String, uri: String, image: String, opt: String) = printCall(reqId) {
            val bytes = decodeImage(image)
            if (bytes == null) org.json.JSONObject().put("ok", false).put("error", "Gambar cetak kosong").toString()
            else printer.print(uri, bytes, try { org.json.JSONObject(opt) } catch (_: Exception) { org.json.JSONObject() })
        }

        /** Cadangan: buka dialog cetak Android (Mopria / Epson Print Enabler). */
        @JavascriptInterface
        fun printerDialog(image: String, copies: Int) {
            val bytes = decodeImage(image) ?: return
            runOnUiThread { try { printer.printDialog(this@MainActivity, bytes, copies) } catch (_: Exception) {} }
        }

        /** Semua perangkat USB beserta antarmukanya (Diagnosa printer USB). */
        @JavascriptInterface
        fun usbDevices(): String = usb.allDevicesJson()

        private fun decodeImage(s: String): ByteArray? = try {
            android.util.Base64.decode(s.substringAfter("base64,", s), android.util.Base64.DEFAULT).takeIf { it.isNotEmpty() }
        } catch (_: Exception) { null }

        private fun printCall(reqId: String, work: () -> String) {
            Thread {
                val json = try { work() } catch (e: Exception) { org.json.JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName).toString() }
                runOnUiThread {
                    web.evaluateJavascript(
                        "window.onPBPrint && window.onPBPrint(" + org.json.JSONObject.quote(reqId) + "," + json + ")",
                        null,
                    )
                }
            }.start()
        }

        @JavascriptInterface
        fun version(): String = "0.9.1"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        usb = UsbCamera(this) { notifyUsb() }

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#e9eef5"))
        // Live view Canon digambar langsung di TextureView di belakang WebView (WebView dibuat tembus pandang saat aktif).
        liveView = android.view.TextureView(this)
        liveView.isOpaque = false
        val root = android.widget.FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#05070b"))
        root.addView(liveView, android.widget.FrameLayout.LayoutParams(-1, -1))
        root.addView(web, android.widget.FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        nativeLive = NativeLive(liveView, usb, java.io.File(cacheDir, "pbcam")) { type, data ->
            runOnUiThread {
                if (type == "dead") setNativeVisible(false)
                web.evaluateJavascript("window.dispatchEvent(new CustomEvent('pb-native',{detail:" + data.put("type", type).toString() + "}))", null)
            }
        }

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.userAgentString = s.userAgentString + " PhotoboothApp/0.1"
        web.addJavascriptInterface(Bridge(), "PBCamera")

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                handleUrl(view, request.url)

            @Deprecated("Untuk Android lama")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                handleUrl(view, Uri.parse(url))

            /** Sajikan foto kamera dari berkas lokal sebagai https://HOST/__pbcam/last.jpg (satu origin dengan booth). */
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                val u = request.url
                if (u.scheme == "https" && u.host == HOST && (u.path == "/__pbcam/last.jpg" || u.path == "/__pbcam/live.jpg")) {
                    val f = java.io.File(cacheDir, "pbcam/" + u.path!!.substringAfterLast('/'))
                    if (f.isFile) {
                        val r = android.webkit.WebResourceResponse("image/jpeg", null, java.io.FileInputStream(f))
                        r.responseHeaders = mapOf("Cache-Control" to "no-store")
                        return r
                    }
                    return android.webkit.WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showError(view)
            }

            @Deprecated("Untuk Android lama")
            override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
                if (failingUrl == START_URL || failingUrl == null) showError(view)
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val ok = request.origin.host == HOST
                runOnUiThread { if (ok) request.grant(request.resources) else request.deny() }
            }
        }

        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }

        web.loadUrl(START_URL)
        handleIntent(intent)
    }

    private fun handleUrl(view: WebView, u: Uri): Boolean {
        if (u.scheme == "pbapp") {
            view.loadUrl(if (u.host == "diag") DIAG_URL else START_URL)
            return true
        }
        if (u.scheme == "file" || (u.scheme == "https" && u.host == HOST)) return false
        try {
            startActivity(Intent(Intent.ACTION_VIEW, u))
        } catch (_: Exception) {}
        return true
    }

    private fun showError(view: WebView) {
        val html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'>" +
            "<meta http-equiv='refresh' content='5;url=" + START_URL + "'></head>" +
            "<body style='font-family:sans-serif;background:#e9eef5;color:#0f1420;text-align:center;padding:12vh 24px'>" +
            "<h2>Tidak bisa terhubung</h2><p>Periksa internet tablet. Mencoba lagi otomatis tiap 5 detik.</p>" +
            "<p><a href='pbapp://diag'>Diagnosa kamera USB</a></p></body></html>"
        view.loadDataWithBaseURL(START_URL, html, "text/html", "utf-8", null)
    }

    private fun notifyUsb() {
        runOnUiThread {
            web.evaluateJavascript("window.dispatchEvent(new Event('pb-usb'))", null)
        }
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) notifyUsb()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        usb.start()
        if (resumeNative) {
            resumeNative = false
            Thread { usb.liveStart(); runOnUiThread { nativeLive.start() } }.start()
        }
    }

    private fun setNativeVisible(on: Boolean) {
        web.setBackgroundColor(if (on) Color.TRANSPARENT else Color.parseColor("#e9eef5"))
        if (!on) nativeLive.clear()
    }

    override fun onStop() {
        if (nativeLive.running) { resumeNative = true; nativeLive.stop() }
        // Ke latar belakang: matikan live view saja; koneksi USB tetap (membuka ulang koneksi sering gagal di perintah pertama).
        usb.pause()
        super.onStop()
    }

    override fun onDestroy() {
        usb.stop()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val k = event.keyCode
        val isRemoteKey = k == android.view.KeyEvent.KEYCODE_VOLUME_UP || k == android.view.KeyEvent.KEYCODE_VOLUME_DOWN ||
            k == android.view.KeyEvent.KEYCODE_CAMERA || k == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        if (remoteOn && isRemoteKey) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                web.evaluateJavascript("window.dispatchEvent(new Event('pb-remote'))", null)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
