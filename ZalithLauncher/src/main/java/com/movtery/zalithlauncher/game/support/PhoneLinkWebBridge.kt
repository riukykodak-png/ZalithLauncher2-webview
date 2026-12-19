/*
 * Zalith Launcher 2
 * Copyright (C) 2025-2026 MovTery <movtery228@qq.com> and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/gpl-3.0.txt>.
 */

package com.movtery.zalithlauncher.game.support.phonelink

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.movtery.zalithlauncher.utils.logging.Logger
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Lets the PhoneLink mod use the Android WebView as its built-in browser.
 *
 * The game JVM cannot load Chromium (JCEF) on Android, and it cannot call android.webkit either.
 * This bridge runs inside the game process, hosts the WebViews, captures their pixels and sends
 * them to the mod over a loopback socket. Touches and commands come back the same way.
 *
 * Wire format (big-endian). Strings are an int length (-1 = null) followed by UTF-8 bytes.
 *  mod -> launcher:  1 OPEN(id,url,referrer,w,h)  2 NAV(id,url,referrer)  3 SCRIPT(id,js)
 *                    4 TOUCH(id,action:u8,x,y)    5 CMD(id,op:u8,a,b,d:double,s)
 *  launcher -> mod: 20 FRAME(id,w,h,w*h ARGB ints)  21 STATE(id,url,title,address,error,flags:u8)
 *                   22 REPORT(id,text)
 *  flags: 1 = loading, 2 = can go back, 4 = can go forward
 *  CMD ops: 0 back, 1 forward, 2 reload, 3 stop, 4 close, 5 hidden(a), 6 focus(a), 7 resize(a=w,b=h),
 *           8 zoom(d = CEF zoom level), 9 preload(s)
 *
 * The socket only listens on 127.0.0.1 and the first thing a client must send is a random per-launch
 * token, which is handed to the game as -Dphonelink.webbridge=127.0.0.1:PORT:TOKEN.
 */
object PhoneLinkWebBridge {
    private const val TAG = "PhoneLinkWebBridge"
    private const val MAX_STRING = 8 * 1024 * 1024
    private const val MAX_SIDE = 4096
    private const val FRAME_INTERVAL_MS = 66L

    private val ui = Handler(Looper.getMainLooper())
    private val token: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PhoneLinkWebBridge-writer").apply { isDaemon = true }
    }
    private val pages = ConcurrentHashMap<Int, HostedPage>()

    @Volatile private var port = 0
    @Volatile private var server: ServerSocket? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var activityRef: WeakReference<Activity>? = null

    /** Called by the game activity so WebViews have a window to live in. */
    fun attach(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    fun detach(activity: Activity) {
        if (activityRef?.get() !== activity) return
        activityRef = null
        ui.post { closeAllPages() }
    }

    /** The JVM argument that tells the mod where the bridge is, or null if it could not start. */
    @Synchronized
    fun jvmArgument(): String? {
        return try {
            ensureStarted()
            "-Dphonelink.webbridge=127.0.0.1:$port:$token"
        } catch (t: Throwable) {
            Logger.error(TAG, "Could not start the web bridge", t)
            null
        }
    }

    private fun ensureStarted() {
        if (server != null) return
        val s = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        server = s
        port = s.localPort
        Thread({ acceptLoop(s) }, "PhoneLinkWebBridge-accept").apply { isDaemon = true }.start()
        Logger.info(TAG, "Listening on 127.0.0.1:$port")
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = try {
                s.accept()
            } catch (e: IOException) {
                break
            }
            try {
                serve(client)
            } catch (t: Throwable) {
                Logger.warning(TAG, "Connection ended: ${t.message}", t)
            } finally {
                out = null
                runCatching { client.close() }
                ui.post { closeAllPages() }
            }
        }
    }

    private fun serve(client: Socket) {
        client.tcpNoDelay = true
        client.soTimeout = 5000
        val din = DataInputStream(BufferedInputStream(client.getInputStream(), 1 shl 16))
        val supplied = din.readStr() ?: ""
        if (!MessageDigest.isEqual(supplied.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))) {
            Logger.warning(TAG, "Rejected a connection with a bad token")
            return
        }
        val dout = DataOutputStream(BufferedOutputStream(client.getOutputStream(), 1 shl 16))
        dout.writeByte(1)
        dout.flush()
        client.soTimeout = 0
        out = dout
        Logger.info(TAG, "PhoneLink connected")
        while (true) {
            val type = din.read()
            if (type < 0) break
            handle(type, din)
        }
    }

    private fun handle(type: Int, din: DataInputStream) {
        when (type) {
            1 -> {
                val id = din.readInt()
                val url = din.readStr() ?: ""
                val ref = din.readStr()
                val w = din.readInt().coerceIn(1, MAX_SIDE)
                val h = din.readInt().coerceIn(1, MAX_SIDE)
                ui.post { openPage(id, url, ref, w, h) }
            }
            2 -> {
                val id = din.readInt()
                val url = din.readStr() ?: ""
                val ref = din.readStr()
                ui.post { pages[id]?.navigate(url, ref) }
            }
            3 -> {
                val id = din.readInt()
                val js = din.readStr() ?: ""
                ui.post { pages[id]?.script(js) }
            }
            4 -> {
                val id = din.readInt()
                val action = din.readUnsignedByte()
                val x = din.readInt()
                val y = din.readInt()
                ui.post { pages[id]?.touch(action, x, y) }
            }
            5 -> {
                val id = din.readInt()
                val op = din.readUnsignedByte()
                val a = din.readInt()
                val b = din.readInt()
                val d = din.readDouble()
                val s = din.readStr()
                ui.post { pages[id]?.command(op, a, b, d, s) }
            }
            else -> throw IOException("Unknown message type $type")
        }
    }

    private fun openPage(id: Int, url: String, ref: String?, w: Int, h: Int) {
        val activity = activityRef?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            send { o ->
                o.writeByte(21); o.writeInt(id)
                o.writeStr(url); o.writeStr(""); o.writeStr(url)
                o.writeStr("The game window is not ready for a web page"); o.writeByte(0)
            }
            return
        }
        pages.remove(id)?.destroy()
        val page = HostedPage(id, w, h)
        pages[id] = page
        try {
            page.start(activity, url, ref)
        } catch (t: Throwable) {
            Logger.error(TAG, "Could not create a WebView", t)
            pages.remove(id)
            page.destroy()
            send { o ->
                o.writeByte(21); o.writeInt(id)
                o.writeStr(url); o.writeStr(""); o.writeStr(url)
                o.writeStr("Could not create a WebView: ${t.message}"); o.writeByte(0)
            }
        }
    }

    private fun closeAllPages() {
        val all = pages.values.toList()
        pages.clear()
        all.forEach { it.destroy() }
    }

    /** Queue a write; the writer thread keeps messages in order and off the UI thread. */
    private fun send(block: (DataOutputStream) -> Unit) {
        writer.execute {
            val o = out ?: return@execute
            try {
                synchronized(o) {
                    block(o)
                    o.flush()
                }
            } catch (e: IOException) {
                Logger.warning(TAG, "Write failed: ${e.message}")
            }
        }
    }

    private fun DataInputStream.readStr(): String? {
        val n = readInt()
        if (n < 0) return null
        if (n > MAX_STRING) throw IOException("String too long: $n")
        val b = ByteArray(n)
        readFully(b)
        return String(b, Charsets.UTF_8)
    }

    private fun DataOutputStream.writeStr(s: String?) {
        if (s == null) {
            writeInt(-1)
            return
        }
        val b = s.toByteArray(Charsets.UTF_8)
        writeInt(b.size)
        write(b)
    }

    /** One WebView. Every method here runs on the UI thread. */
    private class HostedPage(val id: Int, var w: Int, var h: Int) {
        private var webView: WebView? = null
        private var scale = 1f
        private var loading = false
        private var error: String? = null
        private var preload: String? = null
        private var hidden = false
        private var force = true
        private var lastHash = 0
        private var bitmap: Bitmap? = null
        private var downTime = 0L
        private val framePending = AtomicInteger(0)

        private val tick = object : Runnable {
            override fun run() {
                if (webView == null) return
                try {
                    capture()
                } catch (t: Throwable) {
                    Logger.warning(TAG, "Frame capture failed: ${t.message}", t)
                }
                ui.postDelayed(this, FRAME_INTERVAL_MS)
            }
        }

        @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
        fun start(activity: Activity, url: String, ref: String?) {
            scale = activity.resources.displayMetrics.density
            val wv = WebView(activity)
            webView = wv

            // Software layer so that draw(Canvas) below gives us real pixels.
            wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            // Never take focus: the game and its on-screen controls must keep it.
            wv.isFocusable = false
            wv.isFocusableInTouchMode = false
            wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            wv.setBackgroundColor(Color.WHITE)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(false)
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                allowFileAccess = false
                allowContentAccess = false
            }
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
            }
            wv.webViewClient = client
            wv.webChromeClient = chrome

            val lp = FrameLayout.LayoutParams(px(w), px(h))
            activity.addContentView(wv, lp)
            // Kept off-screen: we draw it ourselves, the user must not see it over the game.
            wv.translationX = -(px(w) + 4000f)

            navigate(url, ref)
            ui.postDelayed(tick, FRAME_INTERVAL_MS)
        }

        private fun px(v: Int): Int = (v * scale).roundToInt().coerceAtLeast(1)

        fun navigate(url: String, ref: String?) {
            val wv = webView ?: return
            error = null
            loading = true
            force = true
            if (ref.isNullOrBlank()) wv.loadUrl(url) else wv.loadUrl(url, mapOf("Referer" to ref))
            pushState()
        }

        fun script(js: String) {
            webView?.evaluateJavascript(js, null)
        }

        fun touch(action: Int, x: Int, y: Int) {
            val fx = x * scale
            val fy = y * scale
            when (action) {
                0 -> {
                    dispatch(MotionEvent.ACTION_DOWN, fx, fy)
                    ui.postDelayed({ dispatch(MotionEvent.ACTION_UP, fx, fy) }, 40)
                }
                1 -> dispatch(MotionEvent.ACTION_DOWN, fx, fy)
                2 -> dispatch(MotionEvent.ACTION_MOVE, fx, fy)
                3 -> dispatch(MotionEvent.ACTION_UP, fx, fy)
            }
            force = true
        }

        private fun dispatch(act: Int, x: Float, y: Float) {
            val wv = webView ?: return
            val now = SystemClock.uptimeMillis()
            if (act == MotionEvent.ACTION_DOWN) downTime = now
            val ev = MotionEvent.obtain(downTime, now, act, x, y, 0)
            ev.source = InputDevice.SOURCE_TOUCHSCREEN
            wv.dispatchTouchEvent(ev)
            ev.recycle()
        }

        fun command(op: Int, a: Int, b: Int, d: Double, s: String?) {
            val wv = webView ?: return
            when (op) {
                0 -> if (wv.canGoBack()) wv.goBack()
                1 -> if (wv.canGoForward()) wv.goForward()
                2 -> {
                    error = null
                    loading = true
                    wv.reload()
                }
                3 -> {
                    wv.stopLoading()
                    loading = false
                }
                4 -> {
                    pages.remove(id)
                    destroy()
                    return
                }
                5 -> {
                    hidden = a != 0
                    if (!hidden) force = true
                }
                6 -> Unit // focus: the WebView never takes focus from the game
                7 -> {
                    w = a.coerceIn(1, MAX_SIDE)
                    h = b.coerceIn(1, MAX_SIDE)
                    bitmap = null
                    wv.layoutParams = FrameLayout.LayoutParams(px(w), px(h))
                    wv.translationX = -(px(w) + 4000f)
                    force = true
                }
                8 -> {
                    val factor = 1.2.pow(d)
                    wv.evaluateJavascript("document.documentElement.style.zoom='$factor'", null)
                    force = true
                }
                9 -> preload = s?.takeIf { it.isNotEmpty() }
            }
            pushState()
        }

        fun destroy() {
            ui.removeCallbacks(tick)
            val wv = webView ?: return
            webView = null
            runCatching {
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.destroy()
            }
            bitmap = null
        }

        private fun pushState() {
            val wv = webView ?: return
            val url = wv.url ?: ""
            val title = wv.title ?: ""
            val flags = (if (loading) 1 else 0) or
                (if (wv.canGoBack()) 2 else 0) or
                (if (wv.canGoForward()) 4 else 0)
            val err = error
            send { o ->
                o.writeByte(21); o.writeInt(id)
                o.writeStr(url); o.writeStr(title); o.writeStr(url)
                o.writeStr(err); o.writeByte(flags)
            }
        }

        private fun capture() {
            val wv = webView ?: return
            if (hidden || wv.width <= 0 || wv.height <= 0) return
            if (framePending.get() > 0) return // the writer is still busy with the last one

            val bmp = bitmap ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            canvas.save()
            canvas.scale(w.toFloat() / wv.width, h.toFloat() / wv.height)
            wv.draw(canvas)
            canvas.restore()

            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            for (i in pixels.indices) pixels[i] = pixels[i] or 0xFF000000.toInt()

            val hash = pixels.contentHashCode()
            if (!force && hash == lastHash) return
            lastHash = hash
            force = false

            val fw = w
            val fh = h
            framePending.incrementAndGet()
            send { o ->
                try {
                    o.writeByte(20); o.writeInt(id); o.writeInt(fw); o.writeInt(fh)
                    val bb = ByteBuffer.allocate(pixels.size * 4)
                    bb.asIntBuffer().put(pixels)
                    o.write(bb.array())
                } finally {
                    framePending.decrementAndGet()
                }
            }
        }

        private val client = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                loading = true
                error = null
                preload?.let { view.evaluateJavascript(it, null) }
                pushState()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                loading = false
                force = true
                pushState()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                pushState()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, err: WebResourceError) {
                if (!request.isForMainFrame) return
                loading = false
                error = "${err.description} (${err.errorCode})"
                pushState()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                // Stay inside http(s); never hand intent:// or market:// links to the system.
                return scheme != "http" && scheme != "https" && scheme != "about" &&
                    scheme != "data" && scheme != "javascript"
            }
        }

        private val chrome = object : WebChromeClient() {
            override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                val msg = cm.message() ?: return false
                if (!msg.startsWith("phonelink:")) return false
                val text = msg.substring(10)
                send { o ->
                    o.writeByte(22); o.writeInt(id); o.writeStr(text)
                }
                return true
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                pushState()
            }

            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                result.confirm()
                return true
            }

            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                result.confirm()
                return true
            }

            override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                result.confirm()
                return true
            }

            override fun onJsPrompt(
                view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult
            ): Boolean {
                result.confirm(defaultValue ?: "")
                return true
            }
        }
    }
}
