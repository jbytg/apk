package org.dpdns.jbnet.tv

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray

/**
 * Shows the JB TV website. Live channels are handed to PlayerActivity (ExoPlayer) together with the
 * channel list, so next / previous channel, quality, PiP and swipe gestures work like on the website.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)

        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
            builtInZoomControls = false
            textZoom = 100
            userAgentString = "$userAgentString JBTVApp/2"
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host ?: return false
                if (host == HOST || host.endsWith(".$HOST")) return false
                // links to other sites open in the phone's browser
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (e: Exception) {
                }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showOffline()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customCallback = callback
                (window.decorView as ViewGroup).addView(
                    view,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                web.visibility = View.GONE
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                WindowInsetsControllerCompat(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }

            override fun onHideCustomView() {
                hideCustomView()
            }
        }

        // files the site offers for download open in the phone's browser / download manager
        web.setDownloadListener { url, _, _, _, _ ->
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
            }
        }

        web.addJavascriptInterface(Bridge(), "JBNative")
        Catalog.ensure(this) // channel list for the player's suggestions, loaded in the background
        if (savedInstanceState != null) web.restoreState(savedInstanceState) else web.loadUrl(startUrl(intent))

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> hideCustomView()
                    web.canGoBack() -> web.goBack()
                    else -> finish()
                }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    /** A link to the website (shared or tapped elsewhere) opens inside the app. */
    private fun startUrl(i: Intent?): String {
        val d = i?.data
        val host = d?.host
        if (d != null && host != null && (host == HOST || host.endsWith(".$HOST"))) return d.toString()
        return START_URL
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.data != null) web.loadUrl(startUrl(intent))
    }

    private fun showOffline() {
        val html = """
            <html><head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
            <body style="margin:0;background:#0f0f0f;color:#fff;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;text-align:center">
            <div style="padding:24px"><div style="font-size:48px">📡</div>
            <h2 style="margin:12px 0 4px">You're offline</h2>
            <p style="color:#9ca3af;margin:0 0 20px">Check your connection and try again.</p>
            <button onclick="JBNative.reload()" style="background:#dc2626;color:#fff;border:0;border-radius:999px;padding:12px 28px;font-size:16px;font-weight:bold">Try again</button>
            </div></body></html>
        """.trimIndent()
        web.loadDataWithBaseURL(START_URL, html, "text/html", "UTF-8", null)
    }

    private fun hideCustomView() {
        val view = customView ?: return
        (window.decorView as ViewGroup).removeView(view)
        customView = null
        customCallback?.onCustomViewHidden()
        customCallback = null
        web.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun enterPip(): Boolean {
        if (Build.VERSION.SDK_INT < 26 || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
        return try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun onPause() {
        // keep radio / movie audio going when the app is minimised or in picture-in-picture
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!isInPictureInPictureMode && !am.isMusicActive) web.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    /** Functions the website can call: JBNative.xxx(...) */
    inner class Bridge {
        /** Single stream (kept for older versions of the website). */
        @JavascriptInterface
        fun play(url: String, title: String) {
            runOnUiThread {
                startActivity(
                    Intent(this@MainActivity, PlayerActivity::class.java)
                        .putExtra("url", url)
                        .putExtra("title", title)
                )
            }
        }

        /** Channel list as JSON [{"u": url, "n": name}, ...] and the position to start at. */
        @JavascriptInterface
        fun playList(json: String, index: Int) {
            try {
                val arr = JSONArray(json)
                val urls = ArrayList<String>()
                val names = ArrayList<String>()
                val logos = ArrayList<String>()
                val cats = ArrayList<String>()
                for (i in 0 until minOf(arr.length(), 600)) {
                    val o = arr.getJSONObject(i)
                    val u = o.optString("u")
                    if (u.isNotBlank()) {
                        urls.add(u)
                        names.add(o.optString("n"))
                        logos.add(o.optString("l"))
                        cats.add(o.optString("c"))
                    }
                }
                if (urls.isEmpty()) return
                runOnUiThread {
                    startActivity(
                        Intent(this@MainActivity, PlayerActivity::class.java)
                            .putExtra("urls", urls.toTypedArray())
                            .putExtra("names", names.toTypedArray())
                            .putExtra("logos", logos.toTypedArray())
                            .putExtra("cats", cats.toTypedArray())
                            .putExtra("index", index.coerceIn(0, urls.size - 1))
                    )
                }
            } catch (e: Exception) {
            }
        }

        /** Android share sheet (the Web Share API is not available inside a WebView). */
        @JavascriptInterface
        fun share(title: String, text: String, url: String) {
            runOnUiThread {
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, title)
                    .putExtra(Intent.EXTRA_TEXT, if (text.isBlank()) url else "$text\n$url")
                startActivity(Intent.createChooser(send, title))
            }
        }

        /** Picture-in-picture for movies that play inside the web page. */
        @JavascriptInterface
        fun pip() {
            runOnUiThread { enterPip() }
        }

        @JavascriptInterface
        fun reload() {
            runOnUiThread { web.loadUrl(START_URL) }
        }

        @JavascriptInterface
        fun version(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Exception) { "" }
    }

    companion object {
        const val START_URL = "https://tv.jbnet.dpdns.org/"
        const val HOST = "jbnet.dpdns.org"
    }
}
