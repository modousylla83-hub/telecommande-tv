package com.chifahi.telecommande

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.text.Normalizer
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var web: WebView
    private val work = Executors.newSingleThreadExecutor()
    private val keys = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val adb by lazy { AdbManager.get(this) }
    private val prefs by lazy { getSharedPreferences("box", Context.MODE_PRIVATE) }

    private var shell: AdbStream? = null
    private var shellOut: OutputStream? = null
    private var lastShot: ByteArray? = null
    private var lastFail = 0L

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0B0E1C")
        window.navigationBarColor = Color.parseColor("#0B0E1C")
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0B0E1C"))
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) work.execute { ensure(false) }
    }

    override fun onDestroy() {
        work.execute { try { shell?.close(); adb.disconnect() } catch (_: Exception) {} }
        work.shutdown(); keys.shutdown()
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.onBack ? onBack() : false") { r ->
            if (r != "true") {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    private fun js(fn: String, json: Any) {
        val code = "window.$fn && $fn($json)"
        runOnUiThread { web.evaluateJavascript(code, null) }
    }

    private fun state(s: String, msg: String = "") =
        js("onState", JSONObject().put("state", s).put("msg", msg)
            .put("ip", prefs.getString("ip", "") ?: ""))

    private fun onWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /** Se connecte à la box si besoin. Toujours appelé dans le fil "work". */
    private fun ensure(silent: Boolean): Boolean = synchronized(lock) { ensureLocked(silent) }

    private fun ensureLocked(silent: Boolean): Boolean {
        if (!onWifi()) { closeShell(); state("away"); return false }
        if (adb.isConnected && shell?.isClosed == false) { if (!silent) state("ok"); return true }
        if (!prefs.getBoolean("paired", false)) { state("pair"); return false }
        if (silent && System.currentTimeMillis() - lastFail < 5000) return false
        state("search")
        closeShell()
        try { adb.disconnect() } catch (_: Exception) {}
        val ip = prefs.getString("ip", "") ?: ""
        val name = prefs.getString("name", "") ?: ""
        val found = Finder.find(this, Finder.CONNECT, 6000) { it.host == ip || it.name == name }
        val pick = found.firstOrNull { it.host == ip || it.name == name }
            ?: found.singleOrNull()
        val tries = mutableListOf<Pair<String, Int>>()
        if (pick != null) tries.add(pick.host to pick.port)
        val oldPort = prefs.getInt("port", 0)
        if (ip.isNotEmpty() && oldPort > 0) tries.add(ip to oldPort)
        if (ip.isNotEmpty()) tries.add(ip to 5555)
        for ((h, p) in tries.distinct()) {
            try {
                if (adb.connect(h, p)) {
                    prefs.edit().putString("ip", h).putInt("port", p)
                        .apply { if (pick != null && pick.host == h) putString("name", pick.name) }.apply()
                    openShell()
                    state("ok")
                    return true
                }
            } catch (e: AdbPairingRequiredException) {
                prefs.edit().putBoolean("paired", false).apply()
                state("pair", "La box demande une nouvelle association.")
                return false
            } catch (_: Exception) {
                try { adb.disconnect() } catch (_: Exception) {}
            }
        }
        lastFail = System.currentTimeMillis()
        state("notfound")
        return false
    }

    private fun openShell() {
        val s = adb.openStream("shell:")
        shell = s
        shellOut = s.openOutputStream()
        Thread { // vide la sortie du shell pour ne pas bloquer
            try { val i = s.openInputStream(); val b = ByteArray(4096); while (i.read(b) >= 0) {} } catch (_: Exception) {}
        }.start()
    }

    private fun closeShell() {
        try { shell?.close() } catch (_: Exception) {}
        shell = null; shellOut = null
    }

    /** Commande rapide, sans réponse. */
    private fun run(cmd: String) {
        keys.execute {
            synchronized(lock) {
                if (!ensureLocked(true)) return@execute
                val line = (cmd + "\n").toByteArray()
                try {
                    shellOut!!.write(line); shellOut!!.flush()
                } catch (_: Exception) {
                    closeShell()
                    if (ensureLocked(true)) try { shellOut!!.write(line); shellOut!!.flush() } catch (_: Exception) {}
                }
            }
        }
    }

    /** Commande avec réponse (octets). */
    private fun exec(cmd: String): ByteArray? {
        if (!ensure(true)) return null
        return try {
            val s = adb.openStream("exec:$cmd")
            val i = s.openInputStream()
            val out = ByteArrayOutputStream()
            val b = ByteArray(65536)
            while (true) { val n = i.read(b); if (n < 0) break; out.write(b, 0, n) }
            try { s.close() } catch (_: Exception) {}
            out.toByteArray()
        } catch (_: Exception) { null }
    }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    inner class Bridge {

        @JavascriptInterface fun connect() { work.execute { ensure(false) } }

        @JavascriptInterface fun pair(code: String, ipIn: String, portIn: String) {
            work.execute {
                if (!onWifi()) { state("away"); return@execute }
                js("onPair", JSONObject().put("step", "Recherche de la box…"))
                var host = ipIn.trim()
                var port = portIn.trim().toIntOrNull() ?: 0
                if (host.isEmpty() || port == 0) {
                    val f = Finder.find(this@MainActivity, Finder.PAIRING, 10000) { host.isEmpty() || it.host == host }
                    val p = f.firstOrNull { host.isEmpty() || it.host == host }
                    if (p == null) {
                        js("onPair", JSONObject().put("ok", false).put("msg",
                            "Box introuvable. Vérifiez que l'écran « Code d'association » est ouvert sur la télé, ou tapez l'adresse IP et le port."))
                        return@execute
                    }
                    host = p.host; port = p.port
                }
                js("onPair", JSONObject().put("step", "Association avec $host…"))
                try {
                    if (adb.pair(host, port, code.trim())) {
                        prefs.edit().putBoolean("paired", true).putString("ip", host).remove("name").remove("port").apply()
                        js("onPair", JSONObject().put("ok", true))
                        Thread.sleep(1500)
                        ensure(false)
                    } else {
                        js("onPair", JSONObject().put("ok", false).put("msg", "Code refusé. Réessayez avec le nouveau code affiché."))
                    }
                } catch (e: Exception) {
                    js("onPair", JSONObject().put("ok", false).put("msg", "Échec : " + (e.message ?: e.javaClass.simpleName)))
                }
            }
        }

        @JavascriptInterface fun key(code: Int) { run("cmd input keyevent $code") }
        @JavascriptInterface fun longKey(code: Int) { run("cmd input keyevent --longpress $code") }
        @JavascriptInterface fun cmd(c: String) { run(c) }

        @JavascriptInterface fun text(t: String) {
            val clean = Normalizer.normalize(t, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
                .replace(Regex("[^\\x20-\\x7E]"), "")
            if (clean.isEmpty()) return
            run("cmd input text " + q(clean.replace(" ", "%s")))
        }

        @JavascriptInterface fun launch(cmp: String) {
            if (cmp.contains('/')) run("am start -n " + q(cmp))
            else run("monkey -p " + q(cmp) + " -c android.intent.category.LEANBACK_LAUNCHER 1 || monkey -p " + q(cmp) + " 1")
        }

        @JavascriptInterface fun apps() {
            work.execute {
                val arr = JSONArray()
                val seen = HashSet<String>()
                val rx = Regex("^\\s*([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)\\s*$")
                for ((cat, tv) in listOf("android.intent.category.LEANBACK_LAUNCHER" to true,
                                         "android.intent.category.LAUNCHER" to false)) {
                    val out = exec("cmd package query-activities --brief -a android.intent.action.MAIN -c $cat")
                        ?.toString(Charsets.UTF_8) ?: continue
                    for (line in out.lines()) {
                        val m = rx.find(line) ?: continue
                        val pkg = m.groupValues[1]
                        if (!seen.add(pkg)) continue
                        arr.put(JSONObject().put("pkg", pkg).put("cmp", "$pkg/${m.groupValues[2]}").put("tv", tv))
                    }
                }
                js("onApps", JSONObject().put("apps", arr))
            }
        }

        @JavascriptInterface fun shot() {
            work.execute {
                val png = exec("screencap -p")
                val bmp = png?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                if (bmp == null) { js("onShot", JSONObject().put("ok", false)); return@execute }
                val w = 1280
                val scaled = if (bmp.width > w) Bitmap.createScaledBitmap(bmp, w, bmp.height * w / bmp.width, true) else bmp
                val o = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, o)
                lastShot = o.toByteArray()
                js("onShot", JSONObject().put("ok", true)
                    .put("b64", Base64.encodeToString(lastShot, Base64.NO_WRAP)))
            }
        }

        @JavascriptInterface fun saveShot(): Boolean {
            val data = lastShot ?: return false
            return try {
                val v = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "TV_" + System.currentTimeMillis() + ".jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Telecommande TV")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return false
                contentResolver.openOutputStream(uri)?.use { it.write(data) }
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface fun forget() {
            work.execute {
                closeShell()
                try { adb.disconnect() } catch (_: Exception) {}
                prefs.edit().clear().apply()
                state("pair")
            }
        }

        @JavascriptInterface fun buzz() {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        }
    }
}
