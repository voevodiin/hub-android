package ru.voevodin.hub

import android.Manifest
import android.app.AlarmManager
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Оболочка Hub: страница хранится в самом приложении (открывается без сети),
 * при каждом запуске с интернетом тихо докачивается свежая копия.
 * Вход по отпечатку / лицу / PIN телефона, локальные напоминания, скачивание файлов.
 */
class MainActivity : AppCompatActivity() {

    private val base = "https://153-76-162-117.sslip.io/"
    private val host = "153-76-162-117.sslip.io"
    private val lockAfterMs = 60_000L

    private lateinit var web: WebView
    private lateinit var cover: FrameLayout
    private lateinit var unlockBtn: Button

    private var locked = true
    private var authBusy = false
    private var bgAt = 0L
    private var fileCb: ValueCallback<Array<Uri>>? = null

    private val pickFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uris = WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data)
        fileCb?.onReceiveValue(uris)
        fileCb = null
    }
    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { askExact() }

    // ---------- создание ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#12201A"))

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#12201A"))
        root.addView(web, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        cover = FrameLayout(this)
        cover.setBackgroundColor(Color.parseColor("#12201A"))
        cover.isClickable = true
        unlockBtn = Button(this)
        unlockBtn.text = "Открыть Hub"
        unlockBtn.visibility = View.GONE
        unlockBtn.setOnClickListener { unlockBtn.visibility = View.GONE; authenticate() }
        cover.addView(unlockBtn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(cover, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setContentView(root)

        setupWeb()
        Reminders.ensureChannel(this)
        Reminders.scheduleAll(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(function(){return window.hubBack?window.hubBack():false})()") { r ->
                    if (r != "true") moveTaskToBack(true)
                }
            }
        })

        loadStart()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            askExact()
        }
    }

    /** Один раз просит разрешение на точные напоминания (Android 12+). */
    private fun askExact() {
        if (Build.VERSION.SDK_INT < 31) return
        val prefs = getSharedPreferences("hub", Context.MODE_PRIVATE)
        if (prefs.getBoolean("askedExact", false)) return
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (am.canScheduleExactAlarms()) return
        prefs.edit().putBoolean("askedExact", true).apply()
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
        } catch (e: Exception) { /* без точных будильников напоминания придут с небольшой задержкой */ }
    }

    private fun setupWeb() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.textZoom = 100
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.userAgentString = s.userAgentString + " HubApp/1.0"

        CookieManager.getInstance().setAcceptCookie(true)
        web.addJavascriptInterface(Bridge(), "HubAndroid")

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url
                if (u.toString().startsWith("hubretry:")) { loadStart(); return true }
                val sch = u.scheme ?: ""
                if ((sch == "http" || sch == "https") && u.host == host) return false
                openExternal(u)
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                runOnUiThread { recreate() }
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = callback
                return try {
                    pickFile.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    fileCb = null
                    false
                }
            }
        }

        web.setDownloadListener { url, ua, cd, mime, _ ->
            try {
                val name = URLUtil.guessFileName(url, cd, mime)
                val req = DownloadManager.Request(Uri.parse(url))
                req.addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                req.addRequestHeader("User-Agent", ua)
                req.setMimeType(mime)
                req.setTitle(name)
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                Toast.makeText(this, "Файл скачивается: $name", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Не удалось скачать файл", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openExternal(u: Uri) {
        try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) { /* нет подходящего приложения */ }
    }

    // ---------- сохранённая копия страницы ----------

    private val shellFile: File get() = File(filesDir, "shell.html")

    private fun valid(s: String) = s.length > 100_000 && s.contains("id=\"main\"")

    private fun cachedShell(): String? {
        val f = shellFile
        if (!f.exists() || f.length() < 100_000) return null
        return try { f.readText().takeIf { valid(it) } } catch (e: Exception) { null }
    }

    private fun fetchShell(): String? {
        return try {
            val c = URL(base + "shell.html").openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 25_000
            c.useCaches = false
            if (c.responseCode != 200) return null
            c.inputStream.bufferedReader().use { it.readText() }.takeIf { valid(it) }
        } catch (e: Exception) { null }
    }

    private fun saveShell(s: String) {
        try {
            val tmp = File(filesDir, "shell.tmp")
            tmp.writeText(s)
            if (!tmp.renameTo(shellFile)) { shellFile.writeText(s); tmp.delete() }
        } catch (e: Exception) { /* не страшно */ }
    }

    /** Открывает сохранённую копию сразу; если её нет (первый запуск), скачивает. */
    private fun loadStart() {
        val cached = cachedShell()
        if (cached != null) {
            showShell(cached)
            thread {
                val fresh = fetchShell() ?: return@thread
                if (fresh != cached) saveShell(fresh) // подхватится при следующем запуске
            }
        } else {
            web.loadDataWithBaseURL(null, "<body style='background:#12201a;color:#e6eee8;font-family:sans-serif;padding:48px 24px'><h3>Загрузка…</h3></body>", "text/html", "utf-8", null)
            thread {
                val fresh = fetchShell()
                runOnUiThread {
                    if (fresh != null) { saveShell(fresh); showShell(fresh) } else showOffline()
                }
            }
        }
    }

    private fun showShell(html: String) {
        val shim = "<script>window.webkit={messageHandlers:{hub:{postMessage:function(m){try{HubAndroid.post(JSON.stringify(m))}catch(e){}}}}};</script>"
        val page = html.replaceFirst("<head>", "<head>$shim")
        web.loadDataWithBaseURL(base, page, "text/html", "utf-8", null)
    }

    private fun showOffline() {
        val html = "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
            "<body style='background:#12201a;color:#e6eee8;font-family:sans-serif;padding:48px 24px'>" +
            "<h2>Первый запуск без сети</h2><p>Нужен интернет один раз, чтобы приложение сохранило страницу. Потом оно будет открываться без сети.</p>" +
            "<p><a href='hubretry:' style='color:#6fcfa0;font-size:22px'>Повторить</a></p></body>"
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    // ---------- сообщения от сайта ----------

    inner class Bridge {
        @JavascriptInterface
        fun post(json: String) {
            try {
                val o = JSONObject(json)
                val notes = o.optJSONArray("notes")
                if (notes != null) Reminders.apply(applicationContext, notes.toString())
            } catch (e: Exception) { /* игнорируем чужой формат */ }
        }
    }

    // ---------- блокировка ----------

    override fun onStart() {
        super.onStart()
        if (bgAt > 0 && System.currentTimeMillis() - bgAt > lockAfterMs) locked = true
    }

    override fun onResume() {
        super.onResume()
        CookieManager.getInstance().flush()
        if (locked) {
            cover.visibility = View.VISIBLE
            if (!authBusy) authenticate()
        } else {
            cover.visibility = View.GONE
        }
    }

    override fun onPause() {
        cover.visibility = View.VISIBLE
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onStop() {
        bgAt = System.currentTimeMillis()
        super.onStop()
    }

    private fun authenticate() {
        val auth = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val ok = try {
            BiometricManager.from(this).canAuthenticate(auth) == BiometricManager.BIOMETRIC_SUCCESS
        } catch (e: Exception) { false }
        if (!ok) { unlock(); return }
        authBusy = true
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    authBusy = false
                    unlock()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    authBusy = false
                    unlockBtn.visibility = View.VISIBLE
                }
            })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Откройте Hub")
            .setAllowedAuthenticators(auth)
            .build()
        prompt.authenticate(info)
    }

    private fun unlock() {
        locked = false
        cover.visibility = View.GONE
        unlockBtn.visibility = View.GONE
    }
}
