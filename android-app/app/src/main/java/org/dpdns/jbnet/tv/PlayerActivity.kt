package org.dpdns.jbnet.tv

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.LruCache
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Native player (ExoPlayer) that behaves like the website's watch page:
 *  - opens as a normal portrait page: video on top, channel name and the channel list below
 *  - a fullscreen button (icon only; it turns into "exit fullscreen") rotates to landscape and back
 *  - Back = picture-in-picture (keeps playing in a floating window with previous / play-pause / next
 *    and the system close button); tapping the window brings the portrait page back
 *  - pressing Home while playing also starts picture-in-picture
 *  - big play/pause with previous / next channel beside it, quality menu (Auto follows the network
 *    speed, Data saver, lock a quality, auto fallback), audio tracks, aspect ratio, mute
 *  - in fullscreen: swipe left half up/down = brightness, right half up/down = volume
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private class Q(val group: Tracks.Group, val index: Int, val h: Int, val br: Int, val byRate: Boolean) {
        val key: String get() = if (byRate || h == 0) "b$br" else "h$h"
    }

    private class AT(val group: Tracks.Group, val index: Int, val label: String, val selected: Boolean)

    private class Sug(val url: String, val name: String, val logo: String, val cats: String)

    private class Row(val label: String, val sub: String?, val selected: Boolean, val onClick: (() -> Unit)?)

    private val ui = Handler(Looper.getMainLooper())
    private var exo: ExoPlayer? = null
    private lateinit var sp: SharedPreferences
    private lateinit var am: AudioManager

    private var urls: List<String> = emptyList()
    private var names: List<String> = emptyList()
    private var logos: List<String> = emptyList()
    private var cats: List<String> = emptyList()
    private var suggestions: List<Sug> = emptyList()
    private var index = 0

    // views
    private lateinit var root: FrameLayout
    private lateinit var videoFrame: FrameLayout
    private lateinit var infoPanel: LinearLayout
    private lateinit var channelList: ListView
    private lateinit var infoTitle: TextView
    private lateinit var infoMeta: TextView
    private lateinit var sugLabel: TextView
    private lateinit var errNext: TextView
    private lateinit var playerView: PlayerView
    private lateinit var ctl: FrameLayout
    private lateinit var titleTv: TextView
    private lateinit var playBtn: ImageButton
    private lateinit var prevBtn: ImageButton
    private lateinit var nextBtn: ImageButton
    private lateinit var muteBtn: ImageButton
    private lateinit var fsBtn: ImageButton
    private lateinit var qualPill: TextView
    private lateinit var audioPill: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var hud: TextView
    private lateinit var panelScroll: ScrollView
    private lateinit var panelList: LinearLayout
    private lateinit var errorBox: LinearLayout
    private lateinit var errorMsg: TextView
    private val adapter = SuggestAdapter()
    private val imgCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val imgPool = Executors.newFixedThreadPool(3)

    // state
    private var isFs = false
    private var inPip = false
    private var muted = false
    private var resizeIndex = 0
    private var retries = 0
    private var wasReady = false
    private var qualityApplied = false
    private var autoFallback = false
    private var swipeHinted = false
    private val stalls = ArrayList<Long>()

    // gesture state
    private var downX = 0f
    private var downY = 0f
    private var gesture = 0 // 0 = undecided, 1 = vertical swipe, 2 = something else
    private var leftSide = false
    private var startBrightness = 0.5f
    private var startVolume = 0f

    private val hideCtl = Runnable { hideControls() }
    private val hideHud = Runnable { hud.visibility = View.GONE }
    private val tick = object : Runnable {
        override fun run() {
            updateQualityUi()
            ui.postDelayed(this, 2000)
        }
    }

    /** Buttons of the picture-in-picture window (previous / play-pause / next). */
    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, i: Intent?) {
            when (i?.getIntExtra("a", 0)) {
                1 -> switchChannel(-1)
                2 -> togglePlay()
                3 -> switchChannel(1)
            }
            refreshPip()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sp = getSharedPreferences("jbtv", Context.MODE_PRIVATE)
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val list = intent.getStringArrayExtra("urls")
        val nm = intent.getStringArrayExtra("names")
        if (list != null && list.isNotEmpty()) {
            urls = list.toList()
            val n = nm?.toList() ?: emptyList()
            names = urls.indices.map { n.getOrNull(it) ?: "" }
            index = intent.getIntExtra("index", 0).coerceIn(0, urls.size - 1)
        } else {
            val one = intent.getStringExtra("url")
            if (one.isNullOrBlank()) {
                finish()
                return
            }
            urls = listOf(one)
            names = listOf(intent.getStringExtra("title") ?: "")
        }
        val lg = intent.getStringArrayExtra("logos")?.toList() ?: emptyList()
        val ct = intent.getStringArrayExtra("cats")?.toList() ?: emptyList()
        logos = urls.indices.map { lg.getOrNull(it) ?: "" }
        cats = urls.indices.map { ct.getOrNull(it) ?: "" }

        // only one player at a time: a new channel replaces a player that is still in picture-in-picture
        current?.let { if (it !== this) it.finish() }
        current = this

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        buildUi()
        setContentView(root)
        updateLayout()

        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(15000)

        val player = ExoPlayer.Builder(this)
            .setBandwidthMeter(DefaultBandwidthMeter.getSingletonInstance(this))
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .build()
        exo = player
        playerView.player = player
        player.addListener(listener)

        ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(ACTION_PIP), ContextCompat.RECEIVER_NOT_EXPORTED)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                goBack()
            }
        })

        updateNav()
        startChannel(index)
        showControls()
        ui.postDelayed(tick, 2000)
        Catalog.ensure(this) { runOnUiThread { onCatalogReady() } }
    }

    /** Back: close a menu, leave fullscreen, otherwise keep playing in picture-in-picture (or stop if that is not possible). */
    private fun goBack() {
        when {
            panelScroll.visibility == View.VISIBLE -> panelScroll.visibility = View.GONE
            isFs -> setFullscreen(false)
            enterPip(true) -> {} // playing or paused: keep the video in the floating window
            else -> finish()
        }
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
    }

    private fun iconBtn(res: Int, sizeDp: Int, padDp: Int, desc: String, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(res)
            background = circle(Color.argb(150, 0, 0, 0))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp))
            contentDescription = desc
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            setOnClickListener {
                onClick()
                showControls()
            }
        }

    private fun pill(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = rounded(Color.argb(150, 0, 0, 0), 20)
        setPadding(dp(10), 0, dp(10), 0)
        minHeight = dp(38)
        setOnClickListener { onClick() }
    }

    private fun gap(w: Int = 6): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(w), 1) }

    private class Holder(val img: ImageView, val ph: TextView, val name: TextView, val meta: TextView)

    private fun loadLogo(url: String, into: ImageView, ph: TextView) {
        into.tag = url
        into.setImageBitmap(null)
        ph.visibility = View.VISIBLE
        if (!url.startsWith("http")) return
        val hit = imgCache.get(url)
        if (hit != null) {
            into.setImageBitmap(hit)
            ph.visibility = View.GONE
            return
        }
        imgPool.execute {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.instanceFollowRedirects = true
                c.setRequestProperty("User-Agent", "Mozilla/5.0")
                val bytes = c.inputStream.use { it.readBytes() }
                if (bytes.size > 3_000_000) return@execute
                val o = BitmapFactory.Options()
                o.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                var sample = 1
                while (o.outWidth / sample > 480) sample *= 2
                val o2 = BitmapFactory.Options()
                o2.inSampleSize = sample
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2) ?: return@execute
                imgCache.put(url, bmp)
                runOnUiThread {
                    if (into.tag == url) {
                        into.setImageBitmap(bmp)
                        ph.visibility = View.GONE
                    }
                }
            } catch (e: Exception) {
            }
        }
    }

    /** YouTube-style suggestion rows: logo on the left, name and categories on the right. */
    private inner class SuggestAdapter : BaseAdapter() {
        override fun getCount(): Int = suggestions.size
        override fun getItem(position: Int): Any = suggestions[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row: View
            val h: Holder
            if (convertView == null) {
                val r = LinearLayout(this@PlayerActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                }
                val thumb = FrameLayout(this@PlayerActivity).apply { background = rounded(Color.parseColor("#1F1F1F"), 10) }
                val img = ImageView(this@PlayerActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                val ph = TextView(this@PlayerActivity).apply {
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#6B7280"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                thumb.addView(img, FrameLayout.LayoutParams(-1, -1))
                thumb.addView(ph, FrameLayout.LayoutParams(-1, -1))
                r.addView(thumb, LinearLayout.LayoutParams(dp(128), dp(72)))
                val col = LinearLayout(this@PlayerActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(2), 0, 0)
                }
                val nm = TextView(this@PlayerActivity).apply {
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val mt = TextView(this@PlayerActivity).apply {
                    setTextColor(Color.parseColor("#9CA3AF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }
                col.addView(nm)
                col.addView(mt)
                r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                h = Holder(img, ph, nm, mt)
                r.tag = h
                row = r
            } else {
                row = convertView
                h = convertView.tag as Holder
            }
            val sg = suggestions[position]
            val n = sg.name
            h.name.text = if (n.isBlank()) "Channel" else n
            h.ph.text = (if (n.isBlank()) "TV" else n.trim().take(2).uppercase(Locale.ROOT))
            h.meta.text = if (sg.cats.isBlank()) "LIVE" else "LIVE · ${sg.cats}"
            loadLogo(sg.logo, h.img, h.ph)
            return row
        }
    }

    private fun catsOf(i: Int): List<String> =
        (cats.getOrNull(i) ?: "").split("·").map { it.trim() }.filter { it.isNotEmpty() }

    /** Same category first (like the website), taken from the full channel list; then the next channels of the list. */
    private fun buildSuggestions() {
        val curUrl = urls[index]
        val mine = (Catalog.byUrl(curUrl)?.cats ?: catsOf(index)).toSet()
        val out = ArrayList<Sug>()
        val seen = HashSet<String>()
        seen.add(curUrl)
        if (mine.isNotEmpty()) {
            for (e in Catalog.related(mine, 120)) {
                if (out.size >= 40) break
                if (seen.add(e.url)) out.add(Sug(e.url, e.name, e.logo, e.cats.joinToString(" · ")))
            }
        }
        var k = 1
        while (out.size < 15 && k < urls.size) {
            val i = (index + k) % urls.size
            if (seen.add(urls[i])) out.add(Sug(urls[i], names[i], logos[i], cats[i]))
            k++
        }
        suggestions = out
        sugLabel.text = when {
            out.isNotEmpty() -> "Suggested channels"
            Catalog.ready -> ""
            else -> "Loading suggestions…"
        }
    }

    private fun updateNav() {
        val many = urls.size > 1
        prevBtn.visibility = if (many) View.VISIBLE else View.GONE
        nextBtn.visibility = if (many) View.VISIBLE else View.GONE
        errNext.visibility = if (many) View.VISIBLE else View.GONE
    }

    private fun playSuggestion(s: Sug) {
        var i = urls.indexOf(s.url)
        if (i < 0) {
            urls = urls + s.url
            names = names + s.name
            logos = logos + s.logo
            cats = cats + s.cats
            i = urls.size - 1
            updateNav()
        }
        startChannel(i)
    }

    /** The channel list has arrived: fill in logos / categories and, if the website sent a single channel, make previous / next work. */
    private fun onCatalogReady() {
        if (isDestroyed || isFinishing) return
        if (urls.size == 1) {
            val e = Catalog.byUrl(urls[0])
            val mine = (e?.cats ?: catsOf(0)).toSet()
            val extra = Catalog.related(mine, 60).filter { it.url != urls[0] }
            if (extra.isNotEmpty()) {
                urls = listOf(urls[0]) + extra.map { it.url }
                names = listOf(names[0]) + extra.map { it.name }
                logos = listOf(logos[0]) + extra.map { it.logo }
                cats = listOf(cats[0]) + extra.map { it.cats.joinToString(" · ") }
            }
        }
        val nl = ArrayList<String>()
        val nc = ArrayList<String>()
        for (i in urls.indices) {
            val e = Catalog.byUrl(urls[i])
            nl.add(if (logos[i].isBlank()) (e?.logo ?: "") else logos[i])
            nc.add(if (cats[i].isBlank()) (e?.cats?.joinToString(" · ") ?: "") else cats[i])
        }
        logos = nl
        cats = nc
        updateNav()
        val c = cats.getOrNull(index) ?: ""
        infoMeta.text = if (c.isBlank()) "LIVE" else "LIVE · $c"
        buildSuggestions()
        adapter.notifyDataSetChanged()
        refreshPip()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0F0F0F")) }
        val main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(main, FrameLayout.LayoutParams(-1, -1))

        // ---- video area (16:9 on top in portrait, the whole screen in fullscreen / picture-in-picture)
        videoFrame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        main.addView(videoFrame, LinearLayout.LayoutParams(-1, dp(220)))

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        videoFrame.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        spinner = ProgressBar(this).apply { visibility = View.GONE }
        videoFrame.addView(spinner, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))

        // ---- controls overlay
        ctl = FrameLayout(this).apply { setPadding(dp(8), dp(4), dp(8), dp(4)) }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(iconBtn(R.drawable.ic_back, 40, 9, "Minimise") { goBack() })
        titleTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            setPadding(dp(10), 0, dp(10), 0)
        }
        top.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val live = TextView(this).apply {
            text = "LIVE"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(Color.parseColor("#DC2626"), 6)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        top.addView(live)
        top.addView(gap())
        top.addView(iconBtn(R.drawable.ic_close, 40, 10, "Close player") { finish() })
        ctl.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // centre: previous | play/pause | next
        val centre = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        prevBtn = iconBtn(R.drawable.ic_prev, 46, 11, "Previous channel") { switchChannel(-1) }
        playBtn = iconBtn(R.drawable.ic_pause, 62, 14, "Play or pause") { togglePlay() }
        nextBtn = iconBtn(R.drawable.ic_next, 46, 11, "Next channel") { switchChannel(1) }
        centre.addView(prevBtn)
        centre.addView(gap(22))
        centre.addView(playBtn)
        centre.addView(gap(22))
        centre.addView(nextBtn)
        ctl.addView(centre, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // bottom: sound / picture on the left; audio / quality / PiP / fullscreen on the right
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        muteBtn = iconBtn(R.drawable.ic_volume, 40, 9, "Mute") { toggleMute() }
        bottom.addView(muteBtn)
        bottom.addView(gap(4))
        bottom.addView(iconBtn(R.drawable.ic_aspect, 40, 9, "Aspect ratio") { cycleAspect() })
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        audioPill = pill("Audio") { openAudioPanel() }.apply { visibility = View.GONE }
        bottom.addView(audioPill, LinearLayout.LayoutParams(-2, dp(38)))
        bottom.addView(gap(4))
        qualPill = pill("Auto") { openQualityPanel() }.apply { visibility = View.GONE }
        bottom.addView(qualPill, LinearLayout.LayoutParams(-2, dp(38)))
        bottom.addView(gap(4))
        bottom.addView(iconBtn(R.drawable.ic_pip, 40, 9, "Picture in picture") { enterPip(false) })
        bottom.addView(gap(4))
        fsBtn = iconBtn(R.drawable.ic_fullscreen, 40, 9, "Fullscreen") { setFullscreen(!isFs) }
        bottom.addView(fsBtn)
        ctl.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        videoFrame.addView(ctl, FrameLayout.LayoutParams(-1, -1))

        // ---- HUD (brightness / volume / messages)
        hud = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(Color.argb(190, 0, 0, 0), 18)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            visibility = View.GONE
        }
        val hudLp = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        hudLp.topMargin = dp(24)
        videoFrame.addView(hud, hudLp)

        // ---- error box
        errorBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(200, 0, 0, 0))
            visibility = View.GONE
            isClickable = true
        }
        errorMsg = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), dp(12))
        }
        errorBox.addView(errorMsg)
        val errRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        errRow.addView(pill("Retry") { retry() }, LinearLayout.LayoutParams(-2, dp(40)))
        errRow.addView(gap(10))
        errNext = pill("Next channel") { switchChannel(1) }
        errRow.addView(errNext, LinearLayout.LayoutParams(-2, dp(40)))
        errorBox.addView(errRow)
        videoFrame.addView(errorBox, FrameLayout.LayoutParams(-1, -1))

        videoFrame.setOnTouchListener { _, ev ->
            handleTouch(ev)
            true
        }

        // ---- info panel under the video: channel name + channel list
        infoPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        infoTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(16), dp(14), dp(16), dp(2))
        }
        infoPanel.addView(infoTitle)
        infoMeta = TextView(this).apply {
            text = "LIVE"
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16), 0, dp(16), dp(10))
        }
        infoPanel.addView(infoMeta)
        sugLabel = TextView(this).apply {
            text = "Suggested channels"
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(16), dp(6), dp(16), dp(4))
        }
        infoPanel.addView(sugLabel)
        channelList = ListView(this).apply {
            divider = null
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            this.adapter = this@PlayerActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> suggestions.getOrNull(pos)?.let { playSuggestion(it) } }
        }
        infoPanel.addView(channelList, LinearLayout.LayoutParams(-1, 0, 1f))
        main.addView(infoPanel, LinearLayout.LayoutParams(-1, 0, 1f))

        // ---- quality / audio panel (floats above everything)
        panelList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panelScroll = ScrollView(this).apply {
            background = rounded(Color.argb(240, 24, 24, 24), 14)
            visibility = View.GONE
            addView(panelList)
        }
        root.addView(panelScroll, FrameLayout.LayoutParams(dp(270), dp(260), Gravity.BOTTOM or Gravity.END))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }
    }

    /** Portrait: 16:9 video + info. Fullscreen or picture-in-picture: the video fills the screen. */
    private fun updateLayout() {
        val full = isFs || inPip
        val lp = videoFrame.layoutParams as LinearLayout.LayoutParams
        if (full) {
            lp.height = 0
            lp.weight = 1f
        } else {
            lp.height = (resources.displayMetrics.widthPixels * 9f / 16f).toInt()
            lp.weight = 0f
        }
        videoFrame.layoutParams = lp
        infoPanel.visibility = if (full) View.GONE else View.VISIBLE
        fsBtn.setImageResource(if (isFs) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        fsBtn.contentDescription = if (isFs) "Exit fullscreen" else "Fullscreen"
    }

    private fun setFullscreen(fs: Boolean) {
        isFs = fs
        panelScroll.visibility = View.GONE
        requestedOrientation = if (fs) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val c = WindowInsetsControllerCompat(window, window.decorView)
        if (fs) {
            c.hide(WindowInsetsCompat.Type.systemBars())
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
        updateLayout()
        showControls()
        if (fs && !swipeHinted) {
            swipeHinted = true
            showHud("Swipe left ↕ brightness · right ↕ volume")
        }
        refreshPip()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        root.post { updateLayout() }
    }

    // ------------------------------------------------------------------ controls

    private fun showControls() {
        if (inPip) return
        ui.removeCallbacks(hideCtl)
        ctl.animate().cancel()
        ctl.alpha = 1f
        ctl.visibility = View.VISIBLE
        if (exo?.playWhenReady == true && panelScroll.visibility != View.VISIBLE) ui.postDelayed(hideCtl, 3500)
    }

    private fun hideControls() {
        panelScroll.visibility = View.GONE
        ctl.animate().alpha(0f).setDuration(200).withEndAction { ctl.visibility = View.GONE }
    }

    private fun onTap() {
        if (panelScroll.visibility == View.VISIBLE) {
            panelScroll.visibility = View.GONE
            return
        }
        if (ctl.visibility == View.VISIBLE && ctl.alpha > 0.5f) hideControls() else showControls()
    }

    private fun togglePlay() {
        val e = exo ?: return
        if (e.playWhenReady) {
            e.pause()
        } else {
            if (e.playbackState == Player.STATE_IDLE) e.prepare()
            e.play()
        }
        updatePlayIcon()
        refreshPip()
    }

    private fun updatePlayIcon() {
        val on = exo?.playWhenReady == true
        playBtn.setImageResource(if (on) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun toggleMute() {
        muted = !muted
        exo?.volume = if (muted) 0f else 1f
        muteBtn.setImageResource(if (muted) R.drawable.ic_mute else R.drawable.ic_volume)
        showHud(if (muted) "Muted" else "Sound on")
    }

    private fun cycleAspect() {
        val modes = intArrayOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        )
        val labels = arrayOf("Fit", "Zoom (crop)", "Stretch")
        resizeIndex = (resizeIndex + 1) % modes.size
        playerView.resizeMode = modes[resizeIndex]
        showHud(labels[resizeIndex])
    }

    private fun showHud(text: String) {
        if (inPip) return
        hud.text = text
        hud.visibility = View.VISIBLE
        ui.removeCallbacks(hideHud)
        ui.postDelayed(hideHud, 1100)
    }

    // ------------------------------------------------------------------ gestures (swipes only in fullscreen)

    private fun currentBrightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0f) return b
        return try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
        } catch (e: Exception) {
            0.5f
        }
    }

    private fun handleTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                gesture = 0
                leftSide = ev.x < videoFrame.width / 2f
                startBrightness = currentBrightness()
                val maxV = max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                startVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxV
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (gesture == 0 && (abs(dy) > dp(14) || abs(dx) > dp(14))) {
                    gesture = if (isFs && abs(dy) > abs(dx)) 1 else 2
                    if (gesture == 1) panelScroll.visibility = View.GONE
                }
                if (gesture == 1) {
                    val frac = -dy / (max(1, videoFrame.height) * 0.8f)
                    if (leftSide) setBrightness(startBrightness + frac) else setVolume(startVolume + frac)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (gesture == 0) onTap()
                gesture = 0
            }
            MotionEvent.ACTION_CANCEL -> gesture = 0
        }
    }

    private fun setBrightness(v: Float) {
        val b = min(1f, max(0.02f, v))
        val lp = window.attributes
        lp.screenBrightness = b
        window.attributes = lp
        showHud("Brightness ${(b * 100).roundToInt()}%")
    }

    private fun setVolume(v: Float) {
        val maxV = max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        val f = min(1f, max(0f, v))
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (f * maxV).roundToInt(), 0)
        if (muted) {
            muted = false
            exo?.volume = 1f
            muteBtn.setImageResource(R.drawable.ic_volume)
        }
        showHud("Volume ${(f * 100).roundToInt()}%")
    }

    // ------------------------------------------------------------------ channels

    private fun startChannel(i: Int) {
        index = i
        retries = 0
        wasReady = false
        qualityApplied = false
        autoFallback = false
        stalls.clear()
        val name = names.getOrNull(i) ?: ""
        titleTv.text = name
        infoTitle.text = if (name.isBlank()) "Channel ${i + 1}" else name
        var c = cats.getOrNull(i) ?: ""
        if (c.isBlank()) c = Catalog.byUrl(urls[i])?.cats?.joinToString(" · ") ?: ""
        infoMeta.text = if (c.isBlank()) "LIVE" else "LIVE · $c"
        buildSuggestions()
        adapter.notifyDataSetChanged()
        channelList.setSelection(0)
        errorBox.visibility = View.GONE
        panelScroll.visibility = View.GONE
        val e = exo ?: return
        e.setMediaItem(MediaItem.fromUri(urls[i]))
        e.prepare()
        e.playWhenReady = true
        updatePlayIcon()
        updateQualityUi()
        refreshPip()
    }

    private fun switchChannel(dir: Int) {
        if (urls.size < 2) return
        val n = urls.size
        val i = (index + dir + n) % n
        startChannel(i)
        val name = names.getOrNull(i) ?: ""
        showHud(if (name.length > 28) name.substring(0, 27) + "…" else name)
        showControls()
    }

    private fun retry() {
        retries = 0
        errorBox.visibility = View.GONE
        exo?.prepare()
        exo?.playWhenReady = true
        updatePlayIcon()
    }

    // ------------------------------------------------------------------ player events

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val e = exo ?: return
            when (playbackState) {
                Player.STATE_READY -> {
                    wasReady = true
                    retries = 0
                    spinner.visibility = View.GONE
                    errorBox.visibility = View.GONE
                }
                Player.STATE_BUFFERING -> {
                    spinner.visibility = View.VISIBLE
                    if (wasReady && e.playWhenReady) noteStall()
                    wasReady = false
                }
                else -> spinner.visibility = View.GONE
            }
            updatePlayIcon()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            updatePlayIcon()
            if (playWhenReady) showControls() else ui.removeCallbacks(hideCtl)
            refreshPip()
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!qualityApplied && qualityLevels().isNotEmpty()) {
                qualityApplied = true
                applyQuality()
            }
            updateQualityUi()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            updateQualityUi()
            refreshPip()
        }

        override fun onPlayerError(error: PlaybackException) {
            val e = exo ?: return
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                e.seekToDefaultPosition()
                e.prepare()
                return
            }
            if (retries < 2) {
                retries++
                showHud("Reconnecting…")
                ui.postDelayed({ exo?.prepare() }, 1500L * retries)
                return
            }
            spinner.visibility = View.GONE
            errorMsg.text = "Can't play this channel (${error.errorCodeName}).\nIt may be offline or limited to another country."
            errorBox.visibility = View.VISIBLE
            showControls()
        }
    }

    // ------------------------------------------------------------------ quality

    private fun effectivePref(): String = if (autoFallback) "auto" else (sp.getString("qual", "auto") ?: "auto")

    private fun qualityLevels(): List<Q> {
        val e = exo ?: return emptyList()
        val raw = ArrayList<Q>()
        for (g in e.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                raw.add(Q(g, i, if (f.height > 0) f.height else 0, if (f.bitrate > 0) f.bitrate else 0, false))
            }
        }
        if (raw.isEmpty()) return emptyList()
        val heights = raw.map { it.h }.toSet()
        val byRate = heights.size < 2 && raw.size > 1
        val map = LinkedHashMap<String, Q>()
        for (q in raw) {
            val item = if (byRate) Q(q.group, q.index, q.h, q.br, true) else q
            val key = if (byRate || q.h == 0) "b${q.br}" else "h${q.h}"
            val old = map[key]
            if (old == null || item.br > old.br) map[key] = item
        }
        return map.values.sortedWith(compareByDescending<Q> { it.h }.thenByDescending { it.br })
    }

    private fun currentHeight(): Int {
        val e = exo ?: return 0
        val f = e.videoFormat
        if (f != null && f.height > 0) return f.height
        return e.videoSize.height
    }

    /** Low quality = the best picture the channel offers is under 480p; those channels get no quality menu. */
    private fun isLow(levels: List<Q>): Boolean {
        val bestH = max(levels.maxOfOrNull { it.h } ?: 0, currentHeight())
        val bestBr = levels.maxOfOrNull { it.br } ?: 0
        return when {
            bestH > 0 -> bestH < 480
            bestBr > 0 -> bestBr < 800_000
            else -> true // size not known yet: stay hidden
        }
    }

    private fun qLabel(q: Q): String {
        val mbps = String.format(Locale.US, "%.1f Mbps", q.br / 1e6)
        return when {
            q.h > 0 && q.byRate -> "${q.h}p · $mbps"
            q.h > 0 -> "${q.h}p"
            else -> mbps
        }
    }

    private fun applyQuality() {
        val e = exo ?: return
        val pref = effectivePref()
        val levels = qualityLevels()
        val b = e.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
        if (levels.size >= 2) {
            if (pref == "save") {
                b.setMaxVideoSize(Int.MAX_VALUE, 480)
            } else if (pref != "auto") {
                val want = if (pref.startsWith("h")) (pref.substring(1).toIntOrNull() ?: 0) else 0
                val pick = levels.firstOrNull { it.key == pref }
                    ?: levels.firstOrNull { it.h in 1 until want }
                    ?: levels.last()
                b.setOverrideForType(TrackSelectionOverride(pick.group.mediaTrackGroup, pick.index))
            }
        }
        e.trackSelectionParameters = b.build()
    }

    /** 3 buffering stalls within 40 s on a locked quality = the connection can't keep up, so go back to Auto. */
    private fun noteStall() {
        val now = System.currentTimeMillis()
        stalls.removeAll { now - it > 40_000 }
        stalls.add(now)
        if (stalls.size >= 3 && !autoFallback && effectivePref() != "auto" && qualityLevels().size > 1) {
            autoFallback = true
            stalls.clear()
            applyQuality()
            updateQualityUi()
            showHud("Slow connection – switched to Auto")
        }
    }

    private fun updateQualityUi() {
        if (exo == null) return
        val lv = qualityLevels()
        val h = currentHeight()
        val pref = effectivePref()
        qualPill.visibility = if (isLow(lv)) View.GONE else View.VISIBLE
        qualPill.text = when {
            lv.size < 2 -> if (h > 0) "${h}p" else "HD"
            pref == "save" -> "Saver"
            pref == "auto" -> if (h > 0) "Auto · ${h}p" else "Auto"
            else -> if (h > 0) "${h}p" else "Auto"
        }
        audioPill.visibility = if (audioTracks().size >= 2) View.VISIBLE else View.GONE
    }

    private fun audioTracks(): List<AT> {
        val e = exo ?: return emptyList()
        val out = ArrayList<AT>()
        for (g in e.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                val lang = f.language
                var name: String? = f.label
                if (name.isNullOrBlank() && !lang.isNullOrBlank() && lang != "und") {
                    name = Locale.forLanguageTag(lang).displayLanguage
                }
                out.add(AT(g, i, if (name.isNullOrBlank()) "Track ${out.size + 1}" else name, g.isTrackSelected(i)))
            }
        }
        return out
    }

    // ------------------------------------------------------------------ panels

    private fun openPanel(title: String, rows: List<Row>) {
        panelList.removeAllViews()
        panelList.addView(TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(16), dp(12), dp(16), dp(4))
        })
        for (r in rows) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
            }
            item.addView(TextView(this).apply {
                text = (if (r.selected) "✓  " else "") + r.label
                setTextColor(if (r.selected) Color.parseColor("#F87171") else Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                if (r.selected) typeface = Typeface.DEFAULT_BOLD
            })
            val sub = r.sub
            if (sub != null) {
                item.addView(TextView(this).apply {
                    text = sub
                    setTextColor(Color.parseColor("#9CA3AF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                })
            }
            val click = r.onClick
            if (click != null) {
                item.setOnClickListener {
                    click()
                    panelScroll.visibility = View.GONE
                    showControls()
                }
            }
            panelList.addView(item)
        }
        // portrait: a sheet across the bottom; fullscreen: a card on the right side
        val lp = panelScroll.layoutParams as FrameLayout.LayoutParams
        lp.height = min(dp(rows.size * 46 + 60), (resources.displayMetrics.heightPixels * 0.6f).toInt())
        if (isFs) {
            lp.width = dp(270)
            lp.gravity = Gravity.BOTTOM or Gravity.END
            lp.bottomMargin = dp(64)
            lp.marginEnd = dp(24)
        } else {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.BOTTOM
            lp.bottomMargin = dp(8)
            lp.marginEnd = dp(8)
            lp.marginStart = dp(8)
        }
        panelScroll.layoutParams = lp
        panelScroll.scrollTo(0, 0)
        panelScroll.visibility = View.VISIBLE
        ui.removeCallbacks(hideCtl)
    }

    private fun openQualityPanel() {
        if (panelScroll.visibility == View.VISIBLE) {
            panelScroll.visibility = View.GONE
            return
        }
        val levels = qualityLevels()
        val est = DefaultBandwidthMeter.getSingletonInstance(this).bitrateEstimate
        val net = if (est > 0) "Connection ≈ ${String.format(Locale.US, "%.1f", est / 1e6)} Mbps" else "Measuring connection…"
        val pref = effectivePref()
        val rows = ArrayList<Row>()
        if (levels.size < 2) {
            val h = currentHeight()
            val br = levels.firstOrNull()?.br ?: 0
            val label = if (h > 0) "${h}p" + (if (br > 0) " · " + String.format(Locale.US, "%.1f Mbps", br / 1e6) else "") else "HD"
            val slow = est > 0 && br > 0 && br * 1.1 > est
            rows.add(Row(label, "This channel offers only one quality." + (if (slow) " Your connection is slower than this stream, so it may buffer." else ""), true, null))
        } else {
            if (autoFallback) rows.add(Row("Auto is on for this channel", "Your choice kept buffering, so Auto took over.", false, null))
            rows.add(Row("Auto (follows your network speed)", null, pref == "auto") { setQuality("auto") })
            rows.add(Row("Data saver (max 480p)", null, pref == "save") { setQuality("save") })
            for (q in levels) {
                val tooFast = est > 0 && q.br > 0 && q.br * 1.15 > est
                rows.add(Row(qLabel(q), if (tooFast) "needs a faster connection" else null, pref == q.key) { setQuality(q.key) })
            }
        }
        openPanel(net, rows)
    }

    private fun setQuality(pref: String) {
        sp.edit().putString("qual", pref).apply()
        autoFallback = false
        stalls.clear()
        applyQuality()
        updateQualityUi()
        showHud(if (pref == "auto") "Auto quality" else if (pref == "save") "Data saver" else "Quality locked")
    }

    private fun openAudioPanel() {
        if (panelScroll.visibility == View.VISIBLE) {
            panelScroll.visibility = View.GONE
            return
        }
        val rows = audioTracks().map { t ->
            Row(t.label, null, t.selected) {
                val e = exo
                if (e != null) {
                    e.trackSelectionParameters = e.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(t.group.mediaTrackGroup, t.index))
                        .build()
                }
            }
        }
        openPanel("Audio", rows)
    }

    // ------------------------------------------------------------------ picture in picture

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipAction(icon: Int, title: String, code: Int): RemoteAction {
        val pi = PendingIntent.getBroadcast(
            this,
            code,
            Intent(ACTION_PIP).setPackage(packageName).putExtra("a", code),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return RemoteAction(Icon.createWithResource(this, icon), title, title, pi)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipParams(): PictureInPictureParams {
        val vs = exo?.videoSize
        var w = 16
        var h = 9
        if (vs != null && vs.width > 0 && vs.height > 0) {
            w = vs.width
            h = vs.height
        }
        val r = w.toFloat() / h
        val ratio = when {
            r > 2.39f -> Rational(239, 100)
            r < 0.42f -> Rational(42, 100)
            else -> Rational(w, h)
        }
        val playing = exo?.playWhenReady == true
        val actions = ArrayList<RemoteAction>()
        if (urls.size > 1) actions.add(pipAction(R.drawable.ic_prev, "Previous channel", 1))
        actions.add(pipAction(if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play", 2))
        if (urls.size > 1) actions.add(pipAction(R.drawable.ic_next, "Next channel", 3))
        val b = PictureInPictureParams.Builder().setAspectRatio(ratio).setActions(actions)
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(playing)
        return b.build()
    }

    /** Keeps the picture-in-picture buttons (play/pause icon) and the auto-enter flag up to date. */
    private fun refreshPip() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            setPictureInPictureParams(pipParams())
        } catch (e: Exception) {
        }
    }

    private fun enterPip(quiet: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 26 || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            if (!quiet) showHud("Picture-in-picture is not available")
            return false
        }
        if (inPip) return true
        return try {
            enterPictureInPictureMode(pipParams())
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Home button while playing: keep playing in the floating window. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (exo?.playWhenReady == true && !isFinishing) enterPip(true)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            ui.removeCallbacks(hideCtl)
            ctl.visibility = View.GONE
            panelScroll.visibility = View.GONE
            hud.visibility = View.GONE
            updateLayout()
        } else if (lifecycle.currentState == Lifecycle.State.CREATED) {
            // the floating window was closed with its X button
            exo?.pause()
            finish()
        } else {
            // tapped the floating window (or opened the app): same video continues on the portrait page
            setFullscreen(false)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /** If the app is stopped while in the floating window, either it was closed (X) or the app is coming back. */
    private val closeCheck = Runnable {
        if (!isFinishing && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            exo?.pause()
            finish()
        }
    }

    override fun onStart() {
        super.onStart()
        ui.removeCallbacks(closeCheck)
    }

    override fun onStop() {
        super.onStop()
        if (isInPictureInPictureMode) {
            ui.postDelayed(closeCheck, 600) // do not pause: opening the app expands this same video
        } else {
            exo?.pause()
            updatePlayIcon()
        }
    }

    override fun onDestroy() {
        if (current === this) current = null
        ui.removeCallbacksAndMessages(null)
        imgPool.shutdownNow()
        try {
            unregisterReceiver(pipReceiver)
        } catch (e: Exception) {
        }
        exo?.removeListener(listener)
        exo?.release()
        exo = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_PIP = "org.dpdns.jbnet.tv.PIP_ACTION"
        private var current: PlayerActivity? = null
    }
}
