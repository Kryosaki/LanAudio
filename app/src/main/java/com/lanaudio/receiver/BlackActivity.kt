package com.lanaudio.receiver

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lanaudio.R
import com.lanaudio.protocol.LanAudioProtocol
import com.lanaudio.ui.Accent
import com.lanaudio.ui.ArtColors
import com.lanaudio.ui.LevelMeterView
import com.lanaudio.update.Updater
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TV screen. Black, with a now-playing overlay and visualizer that fade out after a while,
 * and a settings card. Volume/power keys are left to the system.
 */
class BlackActivity : ComponentActivity() {

    private lateinit var overlay: View
    private lateinit var visualizer: VisualizerView
    private lateinit var artView: ImageView
    private lateinit var artPlaceholder: View
    private lateinit var titleText: TextView
    private lateinit var artistText: TextView
    private lateinit var levelLine: LevelMeterView
    private lateinit var statusDot: View
    private lateinit var footerText: TextView
    private lateinit var controls: List<ImageView>
    private lateinit var controlsRow: View
    // 0 screen off, 1 prev, 2 play/pause, 3 next, 4 settings
    private var focusedControl = 2
    private lateinit var timeRow: View
    private lateinit var elapsedText: TextView
    private lateinit var durationText: TextView
    private lateinit var hintText: TextView
    private lateinit var settingsCard: View
    private lateinit var settingsRows: LinearLayout
    private lateinit var settingsStats: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val fadeOut = Runnable { setOverlayVisible(false) }
    private val drift = object : Runnable {
        override fun run() {
            // Shift things a little now and then in always-on mode (burn-in).
            val d = resources.displayMetrics.density
            overlay.animate()
                .translationX(Random.nextInt(-14, 15) * d)
                .translationY(Random.nextInt(-10, 11) * d)
                .setDuration(4_000).start()
            handler.postDelayed(this, 120_000)
        }
    }

    private var lastClient: String? = "init"
    private var lastVolumeAt = -1L
    private var volumeShowUntil = 0L
    private var accent = 0
    private var artFor: Bitmap? = null
    private var artGradient: IntArray? = null
    private var lastTrackKey = ""
    private var settingsOpen = false
    /** User turned the screen off; stay dark until a key is pressed. */
    private var userDark = false
    private var lastPairingCode: String? = null
    private var focusedRow = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_black)
        overlay = findViewById(R.id.overlay)
        visualizer = findViewById(R.id.visualizer)
        artView = findViewById(R.id.artView)
        artPlaceholder = findViewById(R.id.artPlaceholder)
        titleText = findViewById(R.id.titleText)
        artistText = findViewById(R.id.artistText)
        levelLine = findViewById(R.id.levelLine)
        statusDot = findViewById(R.id.statusDot)
        footerText = findViewById(R.id.footerText)
        timeRow = findViewById(R.id.timeRow)
        controlsRow = findViewById(R.id.controlsRow)
        controls = listOf(
            findViewById(R.id.ctlHide), findViewById(R.id.ctlPrev), findViewById(R.id.ctlPlay),
            findViewById(R.id.ctlNext), findViewById(R.id.ctlSettings),
        )
        elapsedText = findViewById(R.id.elapsedText)
        durationText = findViewById(R.id.durationText)
        hintText = findViewById(R.id.hintText)
        settingsCard = findViewById(R.id.settingsCard)
        settingsRows = findViewById(R.id.settingsRows)
        settingsStats = findViewById(R.id.settingsStats)

        findViewById<View>(R.id.artFrame).clipToOutline = true
        levelLine.segments = 1
        accent = baseAccent()
        levelLine.litColor = accent
        levelLine.offColor = 0xFF15191E.toInt()

        hideSystemBars()
        applyKeepScreenOn()
        setVisualizerMode(ReceiverPrefs.visualizer(this))
        ReceiverService.start(this)
        lifecycleScope.launch {
            val notes = Updater.whatsNew(this@BlackActivity) ?: return@launch
            AlertDialog.Builder(this@BlackActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("What's new in ${Updater.currentVersion}")
                .setMessage(notes)
                .setPositiveButton("OK", null)
                .show()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ReceiverState.status.collect { s ->
                    if (s.art !== artFor) updateColors(s.art)
                    if (s.styleVersion != styleVersion) {
                        styleVersion = s.styleVersion
                        refreshColors()
                    }
                    if (lastVolumeAt >= 0 && s.volumeChangedAt != lastVolumeAt) {
                        volumeShowUntil = SystemClock.elapsedRealtime() + 2_500
                        if (!userDark) flash()
                    }
                    lastVolumeAt = s.volumeChangedAt
                    render(s)
                    if (s.pairingCode != lastPairingCode) {
                        lastPairingCode = s.pairingCode
                        // A phone asking to pair always lights the screen.
                        if (s.pairingCode != null) userDark = false
                        if (!userDark) flash()
                    }
                    val trackKey = "${s.title}|${s.artist}"
                    if (s.client != lastClient) {
                        lastClient = s.client
                        if (!userDark) flash()
                    } else if (trackKey != lastTrackKey && s.title.isNotBlank() &&
                        !userDark && ReceiverPrefs.showOnNewSong(this@BlackActivity)
                    ) {
                        flash()
                    }
                    lastTrackKey = trackKey
                    if (settingsOpen) renderSettingsStats(s)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Updater.state.collect {
                    renderHint()
                    if (settingsOpen) renderSettings()
                    // Say why, so a failed update isn't a mystery on a TV.
                    if (it is Updater.State.Failed && settingsOpen) {
                        Toast.makeText(this@BlackActivity, it.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { Updater.check(this@BlackActivity) }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(500)
                    if (overlay.alpha > 0f) render(ReceiverState.status.value)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        updateAnalyzer()
    }

    override fun onStop() {
        SpectrumAnalyzer.enabled = false
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // Back = quit (stop listening). Home just backgrounds us.
        if (isFinishing) ReceiverService.stop(this)
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_TV_POWER,
            KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            -> return super.onKeyDown(keyCode, event)
        }

        userDark = false

        val command = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE ->
                LanAudioProtocol.CMD_PLAY_PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> LanAudioProtocol.CMD_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> LanAudioProtocol.CMD_PREVIOUS
            else -> 0
        }
        if (command != 0) {
            if (event.repeatCount == 0) ReceiverService.sendCommand(command)
            if (!settingsOpen) flash()
            return true
        }

        if (settingsOpen) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> moveFocus(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> moveFocus(+1)
                KeyEvent.KEYCODE_DPAD_LEFT -> changeValue(-1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> changeValue(+1)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> pressOk()
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> closeSettings()
            }
            return true
        }

        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            openSettings()
            return true
        }
        // First press only wakes the screen.
        if (overlay.alpha < 0.5f) {
            flash()
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> moveControlFocus(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> moveControlFocus(+1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                val wasScreenOff = focusedControl == 0
                activateControl()
                if (wasScreenOff) return true
            }
        }
        flash()
        return true
    }

    private fun availableControls(): List<Int> =
        if (ReceiverState.status.value.client != null) listOf(0, 1, 2, 3, 4) else listOf(0, 4)

    private fun screenOff() {
        userDark = true
        handler.removeCallbacks(fadeOut)
        setOverlayVisible(false)
        focusedControl = 2
    }

    private fun moveControlFocus(delta: Int) {
        val avail = availableControls()
        val i = avail.indexOf(focusedControl).let { if (it < 0) 0 else it }
        focusedControl = avail[(i + delta).coerceIn(0, avail.size - 1)]
        renderControls(ReceiverState.status.value)
    }

    private fun activateControl() {
        if (focusedControl !in availableControls()) focusedControl = availableControls().first()
        when (focusedControl) {
            0 -> screenOff()
            1 -> ReceiverService.sendCommand(LanAudioProtocol.CMD_PREVIOUS)
            2 -> ReceiverService.sendCommand(LanAudioProtocol.CMD_PLAY_PAUSE)
            3 -> ReceiverService.sendCommand(LanAudioProtocol.CMD_NEXT)
            4 -> openSettings()
        }
    }

    private fun renderControls(s: ReceiverState.Status) {
        val connected = s.client != null
        val avail = availableControls()
        if (focusedControl !in avail) focusedControl = if (connected) 2 else 4
        controls.forEachIndexed { i, v ->
            v.visibility = if (i in avail) View.VISIBLE else View.GONE
            val focused = i == focusedControl
            if (focused) v.setBackgroundResource(R.drawable.bg_tv_ctl_focus) else v.background = null
            v.imageTintList = ColorStateList.valueOf(getColor(if (focused) R.color.tv_title else R.color.tv_detail))
        }
        controls[2].setImageResource(if (s.playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun flash() {
        handler.removeCallbacks(fadeOut)
        setOverlayVisible(true)
        val secs = ReceiverPrefs.showInfoSec(this)
        val pairing = ReceiverState.status.value.pairingCode != null
        if (secs > 0 && !settingsOpen && !pairing) handler.postDelayed(fadeOut, secs * 1000L)
    }

    private fun setOverlayVisible(visible: Boolean) {
        val a = if (visible) 1f else 0f
        overlay.animate().alpha(a).setDuration(if (visible) 250 else 1_200).start()
        hintText.animate().alpha(if (visible && !settingsOpen) 1f else 0f).setDuration(400).start()
        val showViz = visible && visualizer.mode != VisualizerView.MODE_OFF &&
            ReceiverState.status.value.client != null
        visualizer.animate().alpha(if (showViz) 1f else 0f).setDuration(if (visible) 400 else 1_200).start()

        handler.removeCallbacks(drift)
        if (visible && ReceiverPrefs.showInfoSec(this) == 0) handler.postDelayed(drift, 120_000)
        else overlay.animate().translationX(0f).translationY(0f)
        updateAnalyzer(visible)
    }

    private fun updateAnalyzer(visible: Boolean = overlay.alpha > 0f) {
        SpectrumAnalyzer.enabled = visible && visualizer.mode != VisualizerView.MODE_OFF
    }

    private fun render(s: ReceiverState.Status) {
        val address = "${s.localIp ?: "?"}:${s.port}"
        val connected = s.client != null
        val dot: Int
        when {
            s.pairingCode != null && !connected -> {
                dot = R.color.tv_wait
                titleText.text = "Pairing code  ${s.pairingCode}"
                val phone = s.pairingPhone?.takeIf { it.isNotBlank() } ?: "your phone"
                artistText.text = "Enter this code on $phone"
                footerText.text = "You only need to do this once per phone"
            }
            s.error != null -> {
                dot = R.color.tv_bad
                titleText.text = "Something went wrong"
                artistText.text = s.error
                footerText.text = "TV address $address"
            }
            !connected -> {
                dot = R.color.tv_wait
                titleText.text = if (s.listening) "Waiting for your phone" else "Starting…"
                artistText.text = "Open LAN Audio on your phone and pick this TV"
                footerText.text = "TV address $address"
            }
            else -> {
                dot = 0
                val source = s.source.ifBlank { s.client ?: "your phone" }
                if (s.title.isNotBlank()) {
                    titleText.text = s.title
                    artistText.text = s.artist
                } else {
                    titleText.text = source
                    artistText.text = "Playing"
                }
                val fmt = when {
                    s.sampleRate <= 0 -> "Connecting…"
                    s.compressed -> "Compressed ${s.sampleRate / 1000} kHz"
                    else -> "Lossless ${s.sampleRate / 1000} kHz"
                }
                footerText.text = if (SystemClock.elapsedRealtime() < volumeShowUntil) {
                    "Volume ${s.volume}%"
                } else "$source  ·  $fmt"
            }
        }
        val versionNote = s.versionNote
        val dotColor = if (versionNote != null) getColor(R.color.tv_bad) else if (dot == 0) accent else getColor(dot)
        if (versionNote != null) footerText.text = versionNote
        if (s.pairingCode != null && connected) {
            footerText.text = "Pairing code ${s.pairingCode} for ${s.pairingPhone?.ifBlank { null } ?: "another phone"}"
        }
        artistText.visibility = if (artistText.text.isNullOrBlank()) View.GONE else View.VISIBLE
        statusDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        if (connected && s.art != null) {
            artView.setImageBitmap(s.art)
            artView.visibility = View.VISIBLE
            artPlaceholder.visibility = View.GONE
        } else {
            artView.setImageDrawable(null)
            artView.visibility = View.GONE
            artPlaceholder.visibility = View.VISIBLE
        }

        levelLine.visibility = if (connected) View.VISIBLE else View.INVISIBLE
        renderControls(s)
        if (connected && s.durationMs > 0) {
            timeRow.visibility = View.VISIBLE
            elapsedText.text = formatTime(s.positionNow())
            durationText.text = formatTime(s.durationMs)
        } else {
            timeRow.visibility = View.INVISIBLE
        }
        levelLine.litColor = accent
        when {
            connected && SystemClock.elapsedRealtime() < volumeShowUntil -> {
                levelLine.anchorStart = true
                levelLine.setProgress(s.volume / 100f)
            }
            connected && s.durationMs > 0 -> {
                levelLine.anchorStart = true
                levelLine.setProgress(s.positionNow().toFloat() / s.durationMs)
            }
            else -> {
                levelLine.anchorStart = false
                levelLine.setLevel(if (connected) s.level else 0f)
            }
        }

        if (!connected && visualizer.alpha > 0f) visualizer.animate().alpha(0f).setDuration(600).start()
        if (connected && overlay.alpha > 0.5f && visualizer.mode != VisualizerView.MODE_OFF &&
            visualizer.alpha == 0f
        ) visualizer.animate().alpha(1f).setDuration(400).start()
    }

    private data class Row(val label: String, val options: List<String>, val selected: Int)

    private companion object {
        const val ROW_COUNT = 10
    }

    private fun rows(): List<Row> {
        val secs = ReceiverPrefs.showInfoSec(this)
        val target = ReceiverService.activePlayer?.targetMs ?: ReceiverPrefs.targetMs(this)
        val buffer = if (ReceiverPrefs.autoBuffer(this)) "◀  Auto ($target ms)  ▶" else "◀  $target ms  ▶"
        return listOf(
            Row("Show info", listOf("5 s", "15 s", "30 s", "1 min", "Always"),
                ReceiverPrefs.SHOW_INFO_CHOICES.indexOf(secs).coerceAtLeast(0)),
            Row("New song", listOf("Stay dark", "Show info"), if (ReceiverPrefs.showOnNewSong(this)) 1 else 0),
            Row("Visualizer", listOf("Off", "Wave", "Spectrum"), ReceiverPrefs.visualizer(this)),
            Row("Colours", listOf("Rainbow", "Album art", "Accent"), ReceiverPrefs.visualizerColors(this)),
            Row("Brightness", listOf("Normal", "Dim"), if (ReceiverPrefs.dimColors(this)) 1 else 0),
            Row("Keep screen on", listOf("On", "Off"), if (ReceiverPrefs.keepScreenOn(this)) 0 else 1),
            Row("Start with TV", listOf("On", "Off"), if (ReceiverPrefs.startOnBoot(this)) 0 else 1),
            Row("Latency buffer", listOf(buffer), 0),
            Row("Paired phones", listOf(pairedLabel()), 0),
            Row("Updates", listOf(updateLabel()), 0),
        )
    }

    private fun openSettings() {
        settingsOpen = true
        handler.removeCallbacks(fadeOut)
        setOverlayVisible(true)
        overlay.animate().alpha(0.15f).setDuration(250).start()
        settingsCard.alpha = 0f
        settingsCard.visibility = View.VISIBLE
        settingsCard.animate().alpha(1f).setDuration(200).start()
        renderSettings()
        renderSettingsStats(ReceiverState.status.value)
    }

    private fun closeSettings() {
        settingsOpen = false
        settingsCard.animate().alpha(0f).setDuration(200).withEndAction {
            settingsCard.visibility = View.GONE
        }.start()
        flash()
    }

    // OK runs the action rows and steps through the choices, wrapping around at the end.
    private fun pressOk() {
        when (focusedRow) {
            7 -> Unit // the buffer has too many steps to cycle; use left/right
            8, 9 -> changeValue(+1)
            else -> {
                val row = rows()[focusedRow]
                changeValue(if (row.selected >= row.options.size - 1) -(row.options.size - 1) else +1)
            }
        }
    }

    private fun moveFocus(delta: Int) {
        forgetArmed = false
        focusedRow = (focusedRow + delta).coerceIn(0, ROW_COUNT - 1)
        renderSettings()
    }

    private fun changeValue(delta: Int) {
        when (focusedRow) {
            0 -> {
                val choices = ReceiverPrefs.SHOW_INFO_CHOICES
                val i = (choices.indexOf(ReceiverPrefs.showInfoSec(this)).coerceAtLeast(0) + delta)
                    .coerceIn(0, choices.size - 1)
                ReceiverPrefs.setShowInfoSec(this, choices[i])
            }
            1 -> ReceiverPrefs.setShowOnNewSong(this, delta > 0)
            2 -> {
                val v = (ReceiverPrefs.visualizer(this) + delta).coerceIn(0, 2)
                ReceiverPrefs.setVisualizer(this, v)
                setVisualizerMode(v)
                setOverlayVisible(true)
            }
            3 -> {
                ReceiverPrefs.setVisualizerColors(this, (ReceiverPrefs.visualizerColors(this) + delta).coerceIn(0, 2))
                refreshColors()
            }
            4 -> {
                ReceiverPrefs.setDimColors(this, delta > 0)
                refreshColors()
            }
            5 -> {
                ReceiverPrefs.setKeepScreenOn(this, delta < 0)
                applyKeepScreenOn()
            }
            6 -> ReceiverPrefs.setStartOnBoot(this, delta < 0)
            7 -> changeBuffer(delta)
            8 -> if (delta > 0) {
                if (forgetArmed) {
                    ReceiverPrefs.forgetPairedPhones(this)
                    forgetArmed = false
                } else if (ReceiverPrefs.pairedPhones(this).isNotEmpty()) {
                    forgetArmed = true
                }
            }
            9 -> if (delta > 0) lifecycleScope.launch {
                when (Updater.state.value) {
                    is Updater.State.Available -> Updater.downloadAndInstall(this@BlackActivity)
                    is Updater.State.Downloading, Updater.State.Installing, Updater.State.Checking -> Unit
                    else -> Updater.check(this@BlackActivity, force = true)
                }
            }
        }
        renderSettings()
    }

    private fun renderSettings() {
        settingsRows.removeAllViews()
        val d = resources.displayMetrics.density
        rows().forEachIndexed { index, row ->
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((12 * d).toInt(), (9 * d).toInt(), (12 * d).toInt(), (9 * d).toInt())
                if (index == focusedRow) setBackgroundResource(R.drawable.bg_tv_row_focus)
            }
            line.addView(TextView(this).apply {
                text = row.label
                setTextColor(getColor(if (index == focusedRow) R.color.tv_title else R.color.tv_artist))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.options.forEachIndexed { i, label ->
                val on = i == row.selected && row.options.size > 1
                line.addView(TextView(this).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding((10 * d).toInt(), (5 * d).toInt(), (10 * d).toInt(), (5 * d).toInt())
                    setBackgroundResource(R.drawable.bg_pill)
                    backgroundTintList = ColorStateList.valueOf(
                        if (on) pillColor else getColor(R.color.tv_chip)
                    )
                    setTextColor(if (on) Accent.on(pillColor) else getColor(R.color.tv_chip_text))
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = (6 * d).toInt() })
            }
            settingsRows.addView(line)
        }
    }

    // Auto, then 40-400 ms in 20 ms steps. Left from 40 goes back to Auto.
    private fun changeBuffer(delta: Int) {
        val player = ReceiverService.activePlayer
        val auto = ReceiverPrefs.autoBuffer(this)
        val current = player?.targetMs ?: ReceiverPrefs.targetMs(this)
        when {
            auto && delta > 0 -> {
                val v = ((current + 19) / 20 * 20).coerceIn(40, 400)
                ReceiverPrefs.setAutoBuffer(this, false)
                ReceiverPrefs.setTargetMs(this, v)
                player?.autoTarget = false
                player?.targetMs = v
            }
            auto -> Unit
            delta < 0 && current <= 40 -> {
                ReceiverPrefs.setAutoBuffer(this, true)
                player?.autoTarget = true
            }
            else -> {
                val v = (current + delta * 20).coerceIn(40, 400)
                ReceiverPrefs.setTargetMs(this, v)
                player?.targetMs = v
            }
        }
        ReceiverState.update { it.copy(targetMs = player?.targetMs ?: ReceiverPrefs.targetMs(this)) }
    }

    private var forgetArmed = false

    private fun pairedLabel(): String {
        val n = ReceiverPrefs.pairedPhones(this).size
        return when {
            forgetArmed -> "Press again to forget all"
            n == 0 -> "None"
            else -> "$n · Forget"
        }
    }

    private fun updateLabel(): String = when (val u = Updater.state.value) {
        Updater.State.Idle, Updater.State.UpToDate -> "${Updater.currentVersion} · Check now"
        Updater.State.Checking -> "Checking…"
        is Updater.State.Available -> "Install ${u.version}"
        is Updater.State.Downloading -> "Downloading ${u.percent}%"
        Updater.State.Installing -> "Installing…"
        is Updater.State.Failed -> "Failed · Retry"
    }

    private fun renderHint() {
        val u = Updater.state.value
        hintText.text = if (u is Updater.State.Available) {
            "Update ${u.version} available · open ⚙"
        } else "◀ ▶ choose   ·   OK select"
    }

    private fun renderSettingsStats(s: ReceiverState.Status) {
        val drift = if (s.driftPpm >= 0) "+${s.driftPpm}" else "${s.driftPpm}"
        settingsStats.text = "TV ${s.localIp ?: "?"}  ·  buffer ${s.bufferedMs} ms  ·  " +
            "drift $drift ppm  ·  ${s.underruns} dropouts"
    }

    private fun updateColors(art: Bitmap?) {
        artFor = art
        lifecycleScope.launch {
            val (acc, grad) = if (art == null) null to null else withContext(Dispatchers.Default) {
                ArtColors.accent(art) to ArtColors.gradient(art)
            }
            if (artFor !== art) return@launch
            artAccent = acc
            artGradient = grad
            refreshColors()
        }
    }

    private var artAccent: Int? = null
    private var styleVersion = -1

    private fun dimmed(c: Int) = if (ReceiverPrefs.dimColors(this)) Accent.dim(c, 0.4f) else c

    /** The phone's accent, or the album's colour when the visualizer follows the album art. */
    private fun baseAccent(): Int {
        val art = artAccent.takeIf { ReceiverPrefs.visualizerColors(this) == 1 }
        return dimmed(art ?: ReceiverPrefs.accent(this))
    }

    private val pillColor get() = dimmed(ReceiverPrefs.accent(this))

    private fun refreshColors() {
        accent = baseAccent()
        levelLine.litColor = accent
        applyVisualizerColors()
        render(ReceiverState.status.value)
    }

    private fun setVisualizerMode(mode: Int) {
        visualizer.mode = mode
        visualizer.visibility = if (mode == VisualizerView.MODE_OFF) View.GONE else View.VISIBLE
    }

    private fun applyVisualizerColors() {
        val colors = when (ReceiverPrefs.visualizerColors(this)) {
            1 -> artGradient ?: VisualizerView.RAINBOW
            2 -> Accent.shades(ReceiverPrefs.accent(this))
            else -> VisualizerView.RAINBOW
        }
        visualizer.colors = colors.map { dimmed(it) }.toIntArray()
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun applyKeepScreenOn() {
        if (ReceiverPrefs.keepScreenOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
