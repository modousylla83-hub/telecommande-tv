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
import java.io.File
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
    private var fixTried = false
    private var jpegOk: Boolean? = null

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
        web.settings.allowFileAccess = true
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        loadUi()
    }

    /** L'écran vient d'Internet (toujours à jour) ; sans Internet, la dernière copie gardée, sinon celle de l'appli. */
    private fun loadUi() {
        Thread {
            val cache = File(filesDir, "ui.html")
            fun get(u: String, accept: String?): String? = try {
                val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 4000; c.readTimeout = 6000
                if (accept != null) c.setRequestProperty("Accept", accept)
                try { if (c.responseCode == 200) c.inputStream.readBytes().toString(Charsets.UTF_8) else null } finally { c.disconnect() }
            } catch (_: Exception) { null }
            val html = fetchUi()
            if (html != null) try { cache.writeText(html) } catch (_: Exception) {}
            val use = html ?: (if (cache.exists()) cache.readText() else null)
            shownUi = use
            lastUiCheck = System.currentTimeMillis()
            runOnUiThread {
                if (use != null) web.loadDataWithBaseURL("file:///android_asset/", use, "text/html", "utf-8", null)
                else web.loadUrl("file:///android_asset/index.html")
            }
            checkUpdate()
        }.start()
    }

    private var shownUi: String? = null
    private var lastUiCheck = 0L

    /** Écran le plus récent : lien de publication (sans retard), sinon API GitHub, sinon raw. */
    private fun fetchUi(): String? {
        fun get(u: String, accept: String?): String? = try {
            val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 4000; c.readTimeout = 8000
            c.useCaches = false
            c.setRequestProperty("Cache-Control", "no-cache")
            if (accept != null) c.setRequestProperty("Accept", accept)
            try { if (c.responseCode == 200) c.inputStream.readBytes().toString(Charsets.UTF_8) else null } finally { c.disconnect() }
        } catch (_: Exception) { null }
        val t = System.currentTimeMillis()
        val r = get("https://github.com/modousylla83-hub/telecommande-tv/releases/download/ecran/index.html?t=$t", null)
            ?: get("https://api.github.com/repos/modousylla83-hub/telecommande-tv/contents/docs/index.html?ref=main", "application/vnd.github.raw")
            ?: get("https://raw.githubusercontent.com/modousylla83-hub/telecommande-tv/main/docs/index.html?t=$t", null)
        return r?.takeIf { it.contains("<html") && it.contains("Android") }
    }

    /** En revenant sur l'appli : si l'écran a changé en ligne, on le recharge. */
    private fun refreshUiIfChanged() {
        if (System.currentTimeMillis() - lastUiCheck < 20000) return
        lastUiCheck = System.currentTimeMillis()
        Thread {
            val html = fetchUi() ?: return@Thread
            if (html == shownUi) return@Thread
            try { File(filesDir, "ui.html").writeText(html) } catch (_: Exception) {}
            shownUi = html
            runOnUiThread { web.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "utf-8", null) }
        }.start()
    }

    /** Nouvelle version de l'appli ? (rare : seulement pour les changements profonds) */
    private fun checkUpdate() {
        try {
            val c = java.net.URL("https://api.github.com/repos/modousylla83-hub/telecommande-tv/releases/latest").openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 4000; c.readTimeout = 6000
            val tag = try { if (c.responseCode == 200) JSONObject(c.inputStream.readBytes().toString(Charsets.UTF_8)).optString("tag_name") else "" } finally { c.disconnect() }
            val mine = packageManager.getPackageInfo(packageName, 0).versionName ?: ""
            fun n(v: String) = v.removePrefix("v").split(".").mapNotNull { it.toIntOrNull() }
            val a = n(tag); val b = n(mine)
            val newer = a.size >= 2 && b.size >= 2 && (a[0] > b[0] || (a[0] == b[0] && a[1] > b[1]))
            Thread.sleep(2500)
            js("onVersion", JSONObject().put("mine", mine).put("latest", tag.removePrefix("v")).put("newer", newer))
        } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) { work.execute { ensure(false) }; if (shownUi != null) refreshUiIfChanged() }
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
        val saved = (prefs.getString("hosts", "") ?: "").split(" ").filter { it.isNotBlank() }
        val name = prefs.getString("name", "") ?: ""
        val found = Finder.find(this, Finder.CONNECT, 6000) { f -> f.name == name || f.hosts.any { it in saved } }
        val pick = found.firstOrNull { f -> f.name == name || f.hosts.any { it in saved } } ?: found.singleOrNull()
        val tries = mutableListOf<Pair<String, Int>>()
        // 1) port fixe 5555 si on l'a déjà mis ; 2) débogage sans fil trouvé ; 3) dernier port connu
        val allHosts = Finder.sortHosts((pick?.hosts ?: emptyList()) + saved)
        if (prefs.getBoolean("fixed", false)) allHosts.forEach { tries.add(it to 5555) }
        pick?.hosts?.forEach { tries.add(it to pick.port) }
        val oldPort = prefs.getInt("port", 0)
        if (oldPort > 0) saved.forEach { tries.add(it to oldPort) }
        for ((h, p) in tries.distinct()) {
            try {
                if (adb.connect(h, p)) {
                    val keep = Finder.sortHosts(listOf(h) + (pick?.hosts ?: emptyList()) + saved).take(6)
                    prefs.edit().putString("hosts", keep.joinToString(" ")).putString("ip", keep.first())
                        .apply { if (p != 5555) putInt("port", p) }
                        .apply { if (pick != null) putString("name", pick.name) }.apply()
                    openShell()
                    state("ok")
                    if (p != 5555 && !fixTried) { fixTried = true; fixPort() }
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

    /** Met la box sur le port fixe 5555 (et, si la box le permet, pour toujours). */
    private fun fixPort() {
        try {
            // si la box a les droits « root », le port reste après un redémarrage
            shellOut?.write("su -c 'setprop persist.adb.tcp.port 5555' >/dev/null 2>&1\n".toByteArray()); shellOut?.flush()
            prefs.edit().putBoolean("fixed", true).apply()
        } catch (_: Exception) {}
        Thread {
            try {
                Thread.sleep(800)
                val s = adb.openStream("tcpip:5555")
                try { s.openInputStream().read(ByteArray(256)) } catch (_: Exception) {}
            } catch (_: Exception) {}
            // la box redémarre son service : on se reconnecte tout seul
            Thread.sleep(2500)
            synchronized(lock) { closeShell(); try { adb.disconnect() } catch (_: Exception) {} }
            lastFail = 0
            work.execute { ensure(false) }
        }.start()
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

    private val metaFile by lazy { File(filesDir, "apps.json") }
    private val imgDir by lazy { File(filesDir, "img").apply { mkdirs() } }

    private fun readMeta(): JSONObject = try { JSONObject(metaFile.readText()) } catch (_: Exception) { JSONObject() }

    private fun sendApps(list: List<Triple<String, String, Boolean>>, meta: JSONObject, busy: Boolean, err: String = "") {
        val arr = JSONArray()
        for ((pkg, cmp, tv) in list) {
            val m = meta.optJSONObject(pkg)
            val o = JSONObject().put("pkg", pkg).put("cmp", cmp).put("tv", tv)
            if (m != null) {
                o.put("label", m.optString("label"))
                val v = m.optLong("t")
                if (m.optBoolean("icon")) o.put("icon", "file://" + File(imgDir, "$pkg.i.webp").path + "?v=$v")
                if (m.optBoolean("banner")) o.put("banner", "file://" + File(imgDir, "$pkg.b.webp").path + "?v=$v")
            }
            arr.put(o)
        }
        js("onApps", JSONObject().put("apps", arr).put("busy", busy).put("err", err))
    }

    /** Liste les applis de la box, puis lit leurs vrais noms, logos et bannières. */
    private fun loadApps(force: Boolean) {
        work.execute {
            val list = mutableListOf<Triple<String, String, Boolean>>()
            val seen = HashSet<String>()
            val rx = Regex("^\\s*([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)\\s*$")
            for ((cat, tv) in listOf("android.intent.category.LEANBACK_LAUNCHER" to true,
                                     "android.intent.category.LAUNCHER" to false)) {
                val out = exec("cmd package query-activities --brief -a android.intent.action.MAIN -c $cat")
                    ?.toString(Charsets.UTF_8) ?: continue
                for (line in out.lines()) {
                    val m = rx.find(line) ?: continue
                    val pkg = m.groupValues[1]
                    if (pkg == packageName || !seen.add(pkg)) continue
                    list.add(Triple(pkg, "$pkg/${m.groupValues[2]}", tv))
                }
            }
            if (list.isEmpty()) { js("onApps", JSONObject().put("apps", JSONArray()).put("busy", false)); return@execute }
            val meta = readMeta()
            val todo = list.filter { force || !meta.has(it.first) }
            sendApps(list, meta, todo.isNotEmpty())
            if (todo.isEmpty()) return@execute
            // envoie l'aide sur la box
            val helper = try { assets.open("boxhelper.apk").readBytes() } catch (_: Exception) { null }
            var okCount = 0
            var firstErr = ""
            val helperOk = helper != null && pushHelper(helper)
            if (!helperOk) firstErr = "envoi de l'aide sur la box échoué"
            for (chunk in if (helperOk) todo.chunked(5) else emptyList()) {
                val args = chunk.joinToString(" ") { q(it.second) }
                val out = exec("CLASSPATH=/data/local/tmp/boxhelper.apk app_process / com.chifahi.boxhelper.Main $args 2>&1")
                    ?.toString(Charsets.UTF_8)
                if (out == null || !out.contains("APP\t")) {
                    val why = (out ?: "pas de réponse").lines().lastOrNull { it.contains("Exception") || it.contains("Error") }
                        ?: (out ?: "pas de réponse").lines().firstOrNull { it.isNotBlank() } ?: "réponse vide"
                    firstErr = why.trim()
                    break
                }
                val now = System.currentTimeMillis()
                for (line in out.lines()) {
                    if (!line.startsWith("APP\t")) continue
                    val f = line.split("\t")
                    if (f.size < 5) continue
                    val pkg = f[1].substringBefore('/')
                    val o = JSONObject().put("label", f[2]).put("t", now)
                    fun save(b64: String, suffix: String): Boolean = try {
                        if (b64.isEmpty()) false
                        else { File(imgDir, "$pkg.$suffix.webp").writeBytes(Base64.decode(b64, Base64.DEFAULT)); true }
                    } catch (_: Exception) { false }
                    o.put("icon", save(f[3], "i")).put("banner", save(f[4], "b"))
                    if (f[2].isNotEmpty() || o.optBoolean("icon") || o.optBoolean("banner")) { meta.put(pkg, o); okCount++ }
                    else if (firstErr.isEmpty()) firstErr = f.getOrNull(5)?.takeIf { it.isNotBlank() } ?: "rien lu pour $pkg"
                }
                metaFile.writeText(meta.toString())
                sendApps(list, meta, true)
            }
            // Secours : logo et nom depuis la fiche Google Play (Internet du téléphone)
            val missing = list.filter { val m = meta.optJSONObject(it.first); m == null || (!m.optBoolean("icon") && !m.optBoolean("banner")) }
            for (app in missing) {
                val web = fromPlay(app.first) ?: continue
                val now = System.currentTimeMillis()
                val o = meta.optJSONObject(app.first) ?: JSONObject()
                if (o.optString("label").isEmpty()) o.put("label", web.first)
                if (web.second != null) {
                    File(imgDir, "${app.first}.i.webp").writeBytes(web.second!!)
                    o.put("icon", true)
                }
                o.put("t", now)
                meta.put(app.first, o)
                okCount++
                metaFile.writeText(meta.toString())
                sendApps(list, meta, true)
            }
            sendApps(list, meta, false, if (okCount == 0 && firstErr.isNotEmpty()) "Logos impossibles : " + firstErr.take(160) else "")
        }
    }

    /** Envoie l'aide sur la box par petits morceaux (la liaison n'accepte pas les longues commandes). */
    private fun pushHelper(bytes: ByteArray): Boolean {
        val dst = "/data/local/tmp/boxhelper.apk"
        val size = exec("stat -c %s $dst 2>/dev/null")?.toString(Charsets.UTF_8)?.trim()?.toLongOrNull()
        val sum = exec("md5sum $dst 2>/dev/null")?.toString(Charsets.UTF_8)?.substringBefore(' ')?.trim()
        val want = java.security.MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
        if (size == bytes.size.toLong() && sum == want) return true
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        exec("rm -f $dst.b64") ?: return false
        for (part in b64.chunked(2000)) {
            exec("echo $part >> $dst.b64") ?: return false
        }
        exec("base64 -d $dst.b64 > $dst && rm -f $dst.b64") ?: return false
        val got = exec("md5sum $dst 2>/dev/null")?.toString(Charsets.UTF_8)?.substringBefore(' ')?.trim()
        return got == want
    }

    /** Nom et logo d'une appli depuis sa fiche Google Play. */
    private fun fromPlay(pkg: String): Pair<String, ByteArray?>? = try {
        fun get(u: String): ByteArray {
            val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 6000; c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            c.setRequestProperty("Accept-Language", "fr-FR,fr")
            return try { if (c.responseCode != 200) throw Exception("HTTP " + c.responseCode); c.inputStream.readBytes() } finally { c.disconnect() }
        }
        val html = get("https://play.google.com/store/apps/details?id=$pkg&hl=fr").toString(Charsets.UTF_8)
        fun meta(prop: String) = Regex("<meta[^>]+property=\"$prop\"[^>]+content=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        val title = (meta("og:title") ?: "").replace(Regex("\\s*[-–]\\s*(Applications|Apps) (sur|on) Google Play.*$"), "")
            .replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"").trim()
        val img = meta("og:image")?.replace("&amp;", "&")?.let { u -> try { get(u.substringBefore('=') + "=s144-rw") } catch (_: Exception) { null } }
        if (title.isEmpty() && img == null) null else Pair(title, img)
    } catch (_: Exception) { null }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    inner class Bridge {

        @JavascriptInterface fun connect() { work.execute { ensure(false) } }

        @JavascriptInterface fun pair(code: String, ipIn: String, portIn: String) {
            work.execute {
                if (!onWifi()) { state("away"); return@execute }
                js("onPair", JSONObject().put("step", "Recherche de la box…"))
                val manual = ipIn.trim()
                val f = Finder.find(this@MainActivity, Finder.PAIRING, 10000) { manual.isEmpty() || manual in it.hosts }
                val p = f.firstOrNull { manual.isEmpty() || manual in it.hosts } ?: f.firstOrNull()
                val hosts = Finder.sortHosts(listOfNotNull(manual.takeIf { it.isNotEmpty() }) + (p?.hosts ?: emptyList()))
                val port = portIn.trim().toIntOrNull() ?: p?.port ?: 0
                if (hosts.isEmpty() || port == 0) {
                    js("onPair", JSONObject().put("ok", false).put("msg",
                        "Box introuvable. Vérifiez que l'écran « Code d'association » est ouvert sur la télé."))
                    return@execute
                }
                var err = "Box injoignable depuis ce Wi-Fi."
                for (host in hosts) {
                    js("onPair", JSONObject().put("step", "Association…"))
                    try {
                        if (adb.pair(host, port, code.trim())) {
                            prefs.edit().putBoolean("paired", true).putBoolean("fixed", false)
                                .putString("hosts", hosts.joinToString(" ")).putString("ip", hosts.first())
                                .remove("name").remove("port").apply()
                            js("onPair", JSONObject().put("ok", true))
                            Thread.sleep(1500)
                            lastFail = 0
                            ensure(false)
                            return@execute
                        } else { err = "Code refusé. Réessayez avec le nouveau code affiché."; break }
                    } catch (e: Exception) {
                        err = if ((e.message ?: "").contains("ENETUNREACH") || (e.message ?: "").contains("EHOSTUNREACH"))
                            "Le téléphone ne voit pas la télé. Mettez les deux sur le même Wi-Fi."
                        else "Échec : " + (e.message ?: e.javaClass.simpleName)
                    }
                }
                js("onPair", JSONObject().put("ok", false).put("msg", err))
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

        /** Recherche dans l'appli ouverte : touche Recherche, texte, Entrée. */
        @JavascriptInterface fun tvSearch(t: String, useKey: Boolean) {
            val clean = Normalizer.normalize(t, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
                .replace(Regex("[^\\x20-\\x7E]"), "").trim()
            if (clean.isEmpty()) return
            val txt = "cmd input text " + q(clean.replace(" ", "%s"))
            // Recherche, texte, fermer le clavier, puis aller sur « Rechercher » (à droite) et appuyer OK
            val press = "sleep 0.5; cmd input keyevent 66; sleep 0.7; cmd input keyevent 22; sleep 0.4; cmd input keyevent 23"
            run(if (useKey) "cmd input keyevent 84; sleep 1; $txt; $press" else "$txt; $press")
        }

        /** Tape un numéro de chaîne (chiffres). */
        @JavascriptInterface fun digits(n: String) {
            val codes = n.filter { it.isDigit() }.map { (it - '0' + 7).toString() }
            if (codes.isNotEmpty()) run("cmd input keyevent " + codes.joinToString(" "))
        }

        /** Appli au premier plan sur la télé + titre en cours (si l'appli le donne). */
        @JavascriptInterface fun now() {
            work.execute {
                val top = exec("dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'")
                    ?.toString(Charsets.UTF_8) ?: return@execute
                val pkg = Regex("\\s([A-Za-z0-9_.]+)/").find(top)?.groupValues?.get(1) ?: ""
                var title = ""
                if (pkg.isNotEmpty()) {
                    val ms = exec("dumpsys media_session")?.toString(Charsets.UTF_8) ?: ""
                    var inPkg = false
                    for (line in ms.lines()) {
                        val l = line.trim()
                        if (l.startsWith("package=")) inPkg = l.removePrefix("package=").trim() == pkg
                        if (inPkg && l.startsWith("metadata:") && l.contains("description=")) {
                            title = l.substringAfter("description=").split(", ").firstOrNull()?.trim() ?: ""
                            if (title == "null") title = ""
                            if (title.isNotEmpty()) break
                        }
                    }
                }
                js("onNow", JSONObject().put("pkg", pkg).put("title", title))
            }
        }

        /** Touche l'écran de la télé à cet endroit (en pixels de la télé). */
        @JavascriptInterface fun tap(x: Int, y: Int) { run("cmd input tap $x $y") }

        /** Lit le numéro et le nom de la chaîne dans le bandeau de l'appli (texte de l'écran, sans image). */
        @JavascriptInterface fun readChan() {
            work.execute {
                val x = exec("uiautomator dump --compressed /data/local/tmp/tvui.xml >/dev/null 2>&1; cat /data/local/tmp/tvui.xml; rm -f /data/local/tmp/tvui.xml")
                    ?.toString(Charsets.UTF_8) ?: ""
                val rx = Regex("^\\s*(\\d{1,6})\\s*-\\s*(\\S.*)$")
                var num = ""; var name = ""
                for (m in Regex("text=\"([^\"]*)\"").findAll(x)) {
                    val t = m.groupValues[1].replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"")
                        .replace("&lt;", "<").replace("&gt;", ">").trim()
                    val c = rx.find(t) ?: continue
                    num = c.groupValues[1]; name = c.groupValues[2].trim(); break
                }
                js("onChan", JSONObject().put("num", num).put("name", name).put("ok", x.contains("<hierarchy"))
                    .put("noChan", x.contains("Aucune cha")))
            }
        }

        /** Ouvre la page de téléchargement de la dernière version. */
        @JavascriptInterface fun update() {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse("https://github.com/modousylla83-hub/telecommande-tv/releases/latest/download/TelecommandeTV.apk")))
        }

        /** Lit les résultats affichés (nom + position) pour les montrer sur le téléphone. */
        @JavascriptInterface fun readList() {
            work.execute {
                val x = exec("uiautomator dump --compressed /data/local/tmp/tvui.xml >/dev/null 2>&1; cat /data/local/tmp/tvui.xml; rm -f /data/local/tmp/tvui.xml")
                    ?.toString(Charsets.UTF_8) ?: ""
                val arr = JSONArray()
                val seen = HashSet<String>()
                val item = Regex("^[A-Za-z0-9-]{2,10}\\|\\s*\\S")
                val bnd = Regex("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"")
                for (node in Regex("<node [^>]*>").findAll(x)) {
                    val tag = node.value
                    val t = Regex("text=\"([^\"]*)\"").find(tag)?.groupValues?.get(1)
                        ?.replace("&amp;", "&")?.replace("&#39;", "'")?.replace("&quot;", "\"")?.trim() ?: continue
                    if (!item.containsMatchIn(t) || !seen.add(t)) continue
                    val b = bnd.find(tag)?.groupValues ?: continue
                    val cx = (b[1].toInt() + b[3].toInt()) / 2; val cy = (b[2].toInt() + b[4].toInt()) / 2
                    arr.put(JSONObject().put("t", t).put("x", cx).put("y", cy))
                    if (arr.length() >= 40) break
                }
                js("onList", JSONObject().put("items", arr).put("ok", x.contains("<hierarchy")))
            }
        }

        /** Dans Vstro : ouvre la liste des chaînes et choisit la catégorie « Tout ». */
        @JavascriptInterface fun selectAll() {
            work.execute {
                fun dump() = exec("uiautomator dump --compressed /data/local/tmp/tvui.xml >/dev/null 2>&1; cat /data/local/tmp/tvui.xml; rm -f /data/local/tmp/tvui.xml")
                    ?.toString(Charsets.UTF_8) ?: ""
                fun find(x: String, label: String): Pair<Int, Int>? {
                    val bnd = Regex("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"")
                    for (node in Regex("<node [^>]*>").findAll(x)) {
                        val t = Regex("text=\"([^\"]*)\"").find(node.value)?.groupValues?.get(1)?.trim() ?: continue
                        if (!t.equals(label, ignoreCase = true)) continue
                        val b = bnd.find(node.value)?.groupValues ?: continue
                        return Pair((b[1].toInt() + b[3].toInt()) / 2, (b[2].toInt() + b[4].toInt()) / 2)
                    }
                    return null
                }
                Thread.sleep(600)
                var x = dump()
                var p = find(x, "Tout")
                if (p == null) { exec("cmd input keyevent 21"); Thread.sleep(1600); x = dump(); p = find(x, "Tout") }
                if (p == null) { exec("cmd input keyevent 21"); Thread.sleep(1300); x = dump(); p = find(x, "Tout") }
                if (p == null) { js("onAll", JSONObject().put("ok", false)); return@execute }
                exec("cmd input tap ${p.first} ${p.second}")
                Thread.sleep(1300)
                if (find(dump(), "Tout") != null) { exec("cmd input keyevent 4"); Thread.sleep(900) }
                js("onAll", JSONObject().put("ok", true))
            }
        }

        @JavascriptInterface fun apps() { loadApps(false) }
        @JavascriptInterface fun refreshApps() { loadApps(true) }

        @JavascriptInterface fun shot() {
            work.execute {
                // JPEG direct si la box sait le faire (plus rapide), sinon PNG
                var raw: ByteArray? = null
                if (jpegOk != false) {
                    raw = exec("screencap -j 2>/dev/null")
                    jpegOk = raw != null && raw.size > 3 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte()
                    if (jpegOk != true) raw = null
                }
                if (raw == null) raw = exec("screencap -p")
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                val bmp = raw?.let { BitmapFactory.decodeByteArray(it, 0, it.size, opts) }
                if (bmp == null) { js("onShot", JSONObject().put("ok", false)); return@execute }
                val w = 720
                val scaled = if (bmp.width > w) Bitmap.createScaledBitmap(bmp, w, bmp.height * w / bmp.width, true) else bmp
                val o = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 70, o)
                lastShot = o.toByteArray()
                js("onShot", JSONObject().put("ok", true).put("w", bmp.width * 2).put("h", bmp.height * 2)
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
