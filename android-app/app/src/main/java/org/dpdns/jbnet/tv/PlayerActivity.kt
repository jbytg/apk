package org.dpdns.jbnet.tv

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen native player (ExoPlayer) with the same controls as the JB TV website:
 *  - big play/pause in the centre with previous / next channel on its left and right
 *  - quality menu (Auto follows the network speed, Data saver, or lock a quality) with automatic
 *    fallback to Auto when a locked quality keeps buffering; hidden for low-quality channels
 *  - audio track menu, aspect ratio (fit / zoom / stretch), mute, picture-in-picture
 *  - swipe the left half up/down for brightness, the right half up/down for volume
 *  - auto reconnect, error screen with Retry / Next channel
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private class Q(val group: Tracks.Group, val index: Int, val h: Int, val br: Int, val byRate: Boolean) {
        val key: String get() = if (byRate || h == 0) "b$br" else "h$h"
    }

    private class AT(val group: Tracks.Group, val index: Int, val label: String, val selected: Boolean)

    private class Row(val label: String, val sub: String?, val selected: Boolean, val onClick: (() -> Unit)?)

    private val ui = Handler(Looper.getMainLooper())
    private var exo: ExoPlayer? = null
    private lateinit var sp: SharedPreferences
    private lateinit var am: AudioManager

    private var urls: List<String> = emptyList()
    private var names: List<String> = emptyList()
    private var index = 0

    // views
    private lateinit var root: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var ctl: FrameLayout
    private lateinit var titleTv: TextView
    private lateinit var playBtn: ImageButton
    private lateinit var prevBtn: ImageButton
    private lateinit var nextBtn: ImageButton
    private lateinit var muteBtn: ImageButton
    private lateinit var qualPill: TextView
    private lateinit var audioPill: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var hud: TextView
    private lateinit var panelScroll: ScrollView
    private lateinit var panelList: LinearLayout
    private lateinit var errorBox: LinearLayout
    private lateinit var errorMsg: TextView

    // state
    private var muted = false
    private var resizeIndex = 0
    private var retries = 0
    private var wasReady = false
    private var qualityApplied = false
    private var autoFallback = false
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

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }

        buildUi()
        setContentView(root)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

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

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (panelScroll.visibility == View.VISIBLE) panelScroll.visibility = View.GONE else finish()
            }
        })

        startChannel(index)
        showControls()
        if (urls.size > 1) showHud("Swipe left ↕ brightness · right ↕ volume")
        ui.postDelayed(tick, 2000)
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
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = rounded(Color.argb(150, 0, 0, 0), 20)
        setPadding(dp(14), 0, dp(14), 0)
        minHeight = dp(40)
        setOnClickListener { onClick() }
    }

    private fun gap(w: Int = 8): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(w), 1) }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        spinner = ProgressBar(this).apply { visibility = View.GONE }
        root.addView(spinner, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))

        // ---- controls overlay
        ctl = FrameLayout(this)

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(170, 0, 0, 0), Color.TRANSPARENT)
            )
            setPadding(0, 0, 0, dp(16))
        }
        top.addView(iconBtn(R.drawable.ic_back, 44, 10, "Back") { finish() })
        titleTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(12), 0)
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
        ctl.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // centre: previous | play/pause | next
        val centre = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        prevBtn = iconBtn(R.drawable.ic_prev, 48, 12, "Previous channel") { switchChannel(-1) }
        playBtn = iconBtn(R.drawable.ic_pause, 68, 16, "Play or pause") { togglePlay() }
        nextBtn = iconBtn(R.drawable.ic_next, 48, 12, "Next channel") { switchChannel(1) }
        centre.addView(prevBtn)
        centre.addView(gap(24))
        centre.addView(playBtn)
        centre.addView(gap(24))
        centre.addView(nextBtn)
        if (urls.size < 2) {
            prevBtn.visibility = View.GONE
            nextBtn.visibility = View.GONE
        }
        ctl.addView(centre, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // bottom: sound / picture on the left, quality / audio / PiP on the right
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(170, 0, 0, 0), Color.TRANSPARENT)
            )
            setPadding(0, dp(16), 0, 0)
        }
        muteBtn = iconBtn(R.drawable.ic_volume, 44, 10, "Mute") { toggleMute() }
        bottom.addView(muteBtn)
        bottom.addView(gap())
        bottom.addView(iconBtn(R.drawable.ic_aspect, 44, 10, "Aspect ratio") { cycleAspect() })
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        audioPill = pill("Audio") { openAudioPanel() }.apply { visibility = View.GONE }
        bottom.addView(audioPill, LinearLayout.LayoutParams(-2, dp(40)))
        bottom.addView(gap())
        qualPill = pill("Auto") { openQualityPanel() }.apply { visibility = View.GONE }
        bottom.addView(qualPill, LinearLayout.LayoutParams(-2, dp(40)))
        bottom.addView(gap())
        bottom.addView(iconBtn(R.drawable.ic_pip, 44, 10, "Picture in picture") { enterPip() })
        ctl.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.addView(ctl, FrameLayout.LayoutParams(-1, -1))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            ctl.setPadding(i.left + dp(12), i.top + dp(8), i.right + dp(12), i.bottom + dp(8))
            insets
        }

        // ---- HUD (brightness / volume / messages)
        hud = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(Color.argb(190, 0, 0, 0), 18)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
        }
        val hudLp = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        hudLp.topMargin = dp(28)
        root.addView(hud, hudLp)

        // ---- quality / audio panel
        panelList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panelScroll = ScrollView(this).apply {
            background = rounded(Color.argb(235, 24, 24, 24), 14)
            visibility = View.GONE
            addView(panelList)
        }
        val panelLp = FrameLayout.LayoutParams(dp(270), dp(260), Gravity.BOTTOM or Gravity.END)
        panelLp.bottomMargin = dp(72)
        panelLp.marginEnd = dp(24)
        root.addView(panelScroll, panelLp)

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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(32), 0, dp(32), dp(16))
        }
        errorBox.addView(errorMsg)
        val errRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        errRow.addView(pill("Retry") { retry() }, LinearLayout.LayoutParams(-2, dp(44)))
        if (urls.size > 1) {
            errRow.addView(gap(12))
            errRow.addView(pill("Next channel") { switchChannel(1) }, LinearLayout.LayoutParams(-2, dp(44)))
        }
        errorBox.addView(errRow)
        root.addView(errorBox, FrameLayout.LayoutParams(-1, -1))

        root.setOnTouchListener { _, ev ->
            handleTouch(ev)
            true
        }
    }

    // ------------------------------------------------------------------ controls

    private fun showControls() {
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
        hud.text = text
        hud.visibility = View.VISIBLE
        ui.removeCallbacks(hideHud)
        ui.postDelayed(hideHud, 1100)
    }

    // ------------------------------------------------------------------ gestures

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
                leftSide = ev.x < root.width / 2f
                startBrightness = currentBrightness()
                val maxV = max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                startVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxV
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (gesture == 0 && (abs(dy) > dp(14) || abs(dx) > dp(14))) {
                    gesture = if (abs(dy) > abs(dx)) 1 else 2
                    if (gesture == 1) panelScroll.visibility = View.GONE
                }
                if (gesture == 1) {
                    val frac = -dy / (root.height * 0.8f)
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
        titleTv.text = names.getOrNull(i) ?: ""
        errorBox.visibility = View.GONE
        panelScroll.visibility = View.GONE
        val e = exo ?: return
        e.setMediaItem(MediaItem.fromUri(urls[i]))
        e.prepare()
        e.playWhenReady = true
        updatePlayIcon()
        updateQualityUi()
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
        val lp = panelScroll.layoutParams
        lp.height = min(dp(rows.size * 46 + 60), (resources.displayMetrics.heightPixels * 0.62f).toInt())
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

    private fun enterPip(): Boolean {
        if (Build.VERSION.SDK_INT < 26 || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            showHud("Picture-in-picture is not available")
            return false
        }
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
        return try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(ratio).build())
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (exo?.isPlaying == true) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            ui.removeCallbacks(hideCtl)
            ctl.visibility = View.GONE
            panelScroll.visibility = View.GONE
            hud.visibility = View.GONE
        } else {
            showControls()
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onStop() {
        super.onStop()
        exo?.pause()
        if (isInPictureInPictureMode) {
            // the picture-in-picture window was closed
            finish()
        } else {
            updatePlayIcon()
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        exo?.removeListener(listener)
        exo?.release()
        exo = null
        super.onDestroy()
    }
}
