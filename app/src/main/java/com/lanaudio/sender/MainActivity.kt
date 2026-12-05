package com.lanaudio.sender

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.lanaudio.AppLogs
import com.lanaudio.R
import com.lanaudio.protocol.LanAudioProtocol
import com.lanaudio.ui.Accent
import com.lanaudio.ui.ArtColors
import com.lanaudio.ui.LevelMeterView
import com.lanaudio.update.Updater
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var banner: TextView
    private lateinit var artView: ImageView
    private lateinit var artPlaceholder: View
    private lateinit var allowSongInfo: TextView
    private lateinit var titleText: TextView
    private lateinit var artistText: TextView
    private lateinit var levelMeter: LevelMeterView
    private lateinit var playButton: ImageButton
    private lateinit var tvName: TextView
    private lateinit var toggleButton: MaterialButton
    private lateinit var captureHint: View
    private lateinit var discovery: ReceiverDiscovery

    private lateinit var timeRow: View
    private lateinit var elapsedText: TextView
    private lateinit var durationText: TextView

    private var receivers: List<DiscoveredReceiver> = emptyList()
    private var sheet: SheetViews? = null

    private var accent = 0
    private var accentFor: Bitmap? = null

    private class SheetViews(
        val dialog: BottomSheetDialog,
        val list: LinearLayout,
        val empty: View,
        val manualToggle: TextView,
        val manualSection: View,
        val hostInput: TextInputEditText,
        val portInput: TextInputEditText,
        val muteSwitch: MaterialSwitch,
        val songInfoSummary: TextView,
        val batterySummary: TextView,
        val volumeSlider: Slider,
        val volumeValue: TextView,
        val volumeKeysSwitch: MaterialSwitch,
        val sleepChips: ChipGroup,
        val sleepSummary: TextView,
        val autoStopChips: ChipGroup,
        val macInput: TextInputEditText,
        val updateSummary: TextView,
        val muteGroup: View,
        val songInfoIcon: ImageView,
        val batteryIcon: ImageView,
        val wakeSection: View,
        val wakeChevron: ImageView,
    )

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                requestProjection()
            } else {
                toast("Audio-capture permission is required to capture app audio.")
            }
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                ContextCompat.startForegroundService(
                    this,
                    CaptureService.startIntent(
                        this, result.resultCode, data,
                        prefs.getString(KEY_HOST, "").orEmpty(),
                        prefs.getInt(KEY_PORT, LanAudioProtocol.DEFAULT_PORT),
                        // With the volume buttons on the TV, the phone is always kept silent.
                        prefs.getBoolean(KEY_MUTE, true) || SenderPrefs.volumeKeysToTv(this),
                    )
                )
            } else {
                toast("Capture was not allowed.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Edge-to-edge (targetSdk 35)
        val content = findViewById<View>(R.id.content)
        val padTop = content.paddingTop
        val padBottom = content.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            content.updatePadding(top = padTop + bars.top, bottom = padBottom + bars.bottom)
            insets
        }

        prefs = getSharedPreferences("sender", MODE_PRIVATE)
        findViewById<LevelMeterView>(R.id.levelMeter).apply {
            segments = 1
            litColor = SenderPrefs.accent(this@MainActivity)
            offColor = 0xFF15191E.toInt()
        }
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        banner = findViewById(R.id.banner)
        artView = findViewById(R.id.artView)
        artPlaceholder = findViewById(R.id.artPlaceholder)
        allowSongInfo = findViewById(R.id.allowSongInfo)
        titleText = findViewById(R.id.titleText)
        artistText = findViewById(R.id.artistText)
        levelMeter = findViewById(R.id.levelMeter)
        playButton = findViewById(R.id.playButton)
        tvName = findViewById(R.id.tvName)
        toggleButton = findViewById(R.id.toggleButton)
        captureHint = findViewById(R.id.captureHint)
        timeRow = findViewById(R.id.timeRow)
        elapsedText = findViewById(R.id.elapsedText)
        durationText = findViewById(R.id.durationText)
        accent = SenderPrefs.accent(this)
        levelMeter.anchorStart = false

        setUpSeeking()
        findViewById<View>(R.id.prevButton).setOnClickListener { NowPlayingTracker.previous() }
        findViewById<View>(R.id.nextButton).setOnClickListener { NowPlayingTracker.next() }
        playButton.setOnClickListener { NowPlayingTracker.playPause() }
        findViewById<View>(R.id.settingsButton).setOnClickListener { openSheet() }
        findViewById<View>(R.id.tvBar).setOnClickListener { openSheet() }
        allowSongInfo.setOnClickListener { openNotificationAccess() }
        toggleButton.setOnClickListener {
            if (SenderState.status.value.running) {
                startService(CaptureService.commandIntent(this, CaptureService.ACTION_STOP))
            } else {
                beginStart()
            }
        }

        discovery = ReceiverDiscovery(this) {
            receivers = it
            autoSelectSingleReceiver()
            renderSheet()
            renderTvBar(SenderState.status.value)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SenderState.status.collect { render(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                NowPlayingTracker.track.combine(NowPlayingTracker.accessGranted) { t, ok -> t to ok }
                    .collect { (t, ok) ->
                        renderTrack(t, ok)
                        updateAccent(t.art)
                        WidgetUpdater.update(this@MainActivity)
                    }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    renderProgress()
                    renderSleepStatus(SenderState.status.value)
                    sheet?.let { renderSleepSummary(it) }
                    delay(500)
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Updater.state.collect {
                    renderUpdate()
                    render(SenderState.status.value)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { Updater.check(this@MainActivity) }
        }
        lifecycleScope.launch {
            val notes = Updater.whatsNew(this@MainActivity) ?: return@launch
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("What's new in ${Updater.currentVersion}")
                .setMessage(notes)
                .setPositiveButton("OK", null)
                .show()
        }
        banner.setOnClickListener {
            if (Updater.state.value is Updater.State.Available) onUpdateTapped()
        }

        handleAutostart(intent)
    }

    private var checkedForMismatch = false
    private var pairDialog: AlertDialog? = null
    private var pairInputLayout: TextInputLayout? = null

    /** Shown while the TV is waiting for its pairing code. */
    private fun renderPairing(s: SenderState.Status) {
        val needed = s.running && s.connected && s.pairingNeeded
        if (!needed) {
            pairDialog?.dismiss()
            pairDialog = null
            return
        }
        if (pairDialog == null) {
            val layout = TextInputLayout(this).apply {
                hint = "4-digit code"
                setPadding(64, 24, 64, 0)
            }
            val input = TextInputEditText(layout.context).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(android.text.InputFilter.LengthFilter(4))
            }
            layout.addView(input)
            pairInputLayout = layout
            pairDialog = MaterialAlertDialogBuilder(this)
                .setTitle("Pair with your TV")
                .setMessage(
                    "Enter the code shown on the TV. If you don't see one, open LAN Audio on the TV. " +
                        "You only need to do this once."
                )
                .setView(layout)
                .setCancelable(false)
                .setPositiveButton("Pair", null)
                .setNegativeButton("Cancel") { _, _ ->
                    pairDialog = null
                    startService(CaptureService.commandIntent(this, CaptureService.ACTION_STOP))
                }
                .create().also { d ->
                    d.setOnShowListener {
                        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            val code = input.text?.toString()?.trim().orEmpty()
                            if (code.length != 4) {
                                layout.error = "Enter all 4 digits"
                            } else {
                                layout.error = null
                                startService(
                                    CaptureService.commandIntent(this, CaptureService.ACTION_PAIR)
                                        .putExtra(CaptureService.EXTRA_CODE, code)
                                )
                            }
                        }
                    }
                    d.show()
                }
        }
        pairInputLayout?.error = s.pairingError
    }

    private fun onUpdateTapped() {
        lifecycleScope.launch {
            when (Updater.state.value) {
                is Updater.State.Available -> Updater.downloadAndInstall(this@MainActivity)
                is Updater.State.Downloading, Updater.State.Installing, Updater.State.Checking -> Unit
                else -> Updater.check(this@MainActivity, force = true)
            }
        }
    }

    private fun renderUpdate() {
        val v = sheet ?: return
        v.updateSummary.text = when (val u = Updater.state.value) {
            Updater.State.Idle -> "Version ${Updater.currentVersion} · Tap to check"
            Updater.State.UpToDate -> "Version ${Updater.currentVersion} · Up to date"
            Updater.State.Checking -> "Checking…"
            is Updater.State.Available -> "Version ${u.version} available · Tap to install"
            is Updater.State.Downloading -> "Downloading ${u.version}… ${u.percent}%"
            Updater.State.Installing -> "Installing…"
            is Updater.State.Failed -> u.message
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutostart(intent)
    }

    /** From the QS tile / widget. */
    private fun handleAutostart(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) != true) return
        intent.removeExtra(EXTRA_AUTOSTART)
        if (!SenderState.status.value.running) beginStart()
    }

    override fun onStart() {
        super.onStart()
        discovery.start()
        NowPlayingTracker.acquire(this)
    }

    override fun onResume() {
        super.onResume()
        NowPlayingTracker.refresh(this) // in case notification access was just granted
        renderSheet()
    }

    override fun onStop() {
        discovery.stop()
        NowPlayingTracker.release()
        super.onStop()
    }

    private fun beginStart() {
        val host = prefs.getString(KEY_HOST, "").orEmpty()
        if (host.isEmpty()) {
            toast("Choose your TV first.")
            openSheet()
            return
        }
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filterNot { hasPermission(it) }

        if (needed.isEmpty()) requestProjection() else permissionLauncher.launch(needed.toTypedArray())
    }

    private fun requestProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Skip the "single app" option on 14+, we want the whole device's audio.
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(intent)
    }

    private fun selectReceiver(host: String, port: Int, name: String?) {
        prefs.edit()
            .putString(KEY_HOST, host)
            .putInt(KEY_PORT, port)
            .putString(KEY_NAME, name)
            .apply()
        renderSheet()
        renderTvBar(SenderState.status.value)
    }

    private fun autoSelectSingleReceiver() {
        if (prefs.getString(KEY_HOST, "").isNullOrEmpty() && receivers.size == 1) {
            val r = receivers.first()
            selectReceiver(r.host, r.port, r.name)
        } else {
            val host = prefs.getString(KEY_HOST, "")
            receivers.firstOrNull { it.host == host }?.let {
                if (prefs.getString(KEY_NAME, null) != it.name) prefs.edit().putString(KEY_NAME, it.name).apply()
            }
        }
    }

    private fun render(s: SenderState.Status) {
        val (fg, label) = when {
            s.running && s.connected -> 0 to R.string.status_live
            s.running -> R.color.warn to R.string.status_connecting
            s.error -> R.color.bad to R.string.status_error
            else -> R.color.idle to R.string.status_ready
        }
        statusDot.backgroundTintList = ColorStateList.valueOf(if (fg == 0) accent else getColor(fg))
        statusText.setText(label)
        renderSleepStatus(s)
        renderPairing(s)

        if (s.versionNote != null && !checkedForMismatch) {
            checkedForMismatch = true
            lifecycleScope.launch { Updater.check(this@MainActivity, force = true) }
        }
        val update = Updater.state.value as? Updater.State.Available
        val bannerText = when {
            s.versionNote != null -> s.versionNote
            s.captureBlocked -> getString(R.string.capture_blocked)
            s.error && !s.running -> s.message
            s.running && !s.connected -> s.message
            update != null -> "LAN Audio ${update.version} is available. Tap to install."
            else -> null
        }
        banner.visibility = if (bannerText != null) View.VISIBLE else View.GONE
        banner.text = bannerText
        val warnOnly = (s.running && !s.connected && !s.captureBlocked) || s.versionNote != null ||
            (bannerText != null && update != null && bannerText.startsWith("LAN Audio"))
        banner.setBackgroundColor(getColor(if (warnOnly) R.color.warn_container else R.color.bad_container))
        banner.setTextColor(getColor(if (warnOnly) R.color.warn else R.color.bad))

        if (NowPlayingTracker.track.value.durationMs <= 0) {
            levelMeter.anchorStart = false
            levelMeter.setLevel(if (s.running && s.connected) s.level else 0f)
        }

        toggleButton.setText(if (s.running) R.string.stop else R.string.start)
        toggleButton.setTextColor(if (s.running) getColor(R.color.text_dim) else accent)
        captureHint.visibility = if (s.running) View.GONE else View.VISIBLE

        renderTvBar(s)
        sheet?.let { v ->
            if (s.tvVolume >= 0 && !v.volumeSlider.isPressed && v.volumeSlider.value.toInt() != s.tvVolume) {
                v.volumeSlider.value = s.tvVolume.toFloat()
                v.volumeValue.text = "${s.tvVolume}%"
            }
        }
    }

    private fun renderTvBar(s: SenderState.Status) {
        val host = prefs.getString(KEY_HOST, "").orEmpty()
        if (host.isEmpty()) {
            tvName.setText(R.string.choose_tv)
            return
        }
        val name = prefs.getString(KEY_NAME, null)?.removePrefix("LAN Audio – ") ?: host
        tvName.text = when {
            s.running && s.connected -> "$name  ·  Lossless 48 kHz"
            s.running -> "$name  ·  connecting…"
            else -> "$name  ·  tap to change"
        }
    }

    private fun renderTrack(t: NowPlayingTracker.Track, accessGranted: Boolean) {
        if (t.art != null) {
            artView.setImageBitmap(t.art)
            artView.visibility = View.VISIBLE
            artPlaceholder.visibility = View.GONE
        } else {
            artView.setImageDrawable(null)
            artView.visibility = View.GONE
            artPlaceholder.visibility = View.VISIBLE
        }
        allowSongInfo.visibility = if (accessGranted) View.GONE else View.VISIBLE
        when {
            t.hasInfo -> {
                titleText.text = t.title
                artistText.text = t.artist.orEmpty()
            }
            !accessGranted -> {
                titleText.setText(R.string.song_info_off)
                artistText.setText(R.string.nothing_playing_sub)
            }
            else -> {
                titleText.setText(R.string.nothing_playing)
                artistText.setText(R.string.nothing_playing_sub)
            }
        }
        playButton.setImageResource(if (t.playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun openSheet() {
        if (sheet != null) return
        val dialog = BottomSheetDialog(this)
        val v = LayoutInflater.from(this).inflate(R.layout.sheet_tv, null)
        dialog.setContentView(v)
        val views = SheetViews(
            dialog = dialog,
            list = v.findViewById(R.id.discoveredList),
            empty = v.findViewById(R.id.discoveryEmpty),
            manualToggle = v.findViewById(R.id.manualToggle),
            manualSection = v.findViewById(R.id.manualSection),
            hostInput = v.findViewById(R.id.hostInput),
            portInput = v.findViewById(R.id.portInput),
            muteSwitch = v.findViewById(R.id.muteSwitch),
            songInfoSummary = v.findViewById(R.id.songInfoSummary),
            batterySummary = v.findViewById(R.id.batterySummary),
            volumeSlider = v.findViewById(R.id.tvVolumeSlider),
            volumeValue = v.findViewById(R.id.tvVolumeValue),
            volumeKeysSwitch = v.findViewById(R.id.volumeKeysSwitch),
            sleepChips = v.findViewById(R.id.sleepChips),
            sleepSummary = v.findViewById(R.id.sleepSummary),
            autoStopChips = v.findViewById(R.id.autoStopChips),
            macInput = v.findViewById(R.id.macInput),
            updateSummary = v.findViewById(R.id.updateSummary),
            muteGroup = v.findViewById(R.id.muteGroup),
            songInfoIcon = v.findViewById(R.id.songInfoIcon),
            batteryIcon = v.findViewById(R.id.batteryIcon),
            wakeSection = v.findViewById(R.id.wakeSection),
            wakeChevron = v.findViewById(R.id.wakeChevron),
        )
        sheet = views

        v.findViewById<View>(R.id.updateRow).setOnClickListener { onUpdateTapped() }
        bindColours(v)
        tintSettings(v)
        renderUpdate()

        views.macInput.setText(SenderPrefs.tvMac(this))
        v.findViewById<View>(R.id.wakeRow).setOnClickListener {
            val open = views.wakeSection.visibility != View.VISIBLE
            views.wakeSection.visibility = if (open) View.VISIBLE else View.GONE
            views.wakeChevron.animate().rotation(if (open) 90f else 0f).setDuration(150).start()
        }
        v.findViewById<View>(R.id.wakeButton).setOnClickListener {
            val mac = views.macInput.text?.toString()?.trim().orEmpty()
            if (!WakeOnLan.isValidMac(mac)) {
                toast("Enter the TV's MAC address, like AA:BB:CC:DD:EE:FF.")
                return@setOnClickListener
            }
            SenderPrefs.setTvMac(this, mac)
            WakeOnLan.send(mac, prefs.getString(KEY_HOST, null))
            toast("Wake-up sent. If the TV supports it, it should turn on in a few seconds.")
        }

        val vol = SenderPrefs.tvVolume(this)
        views.volumeSlider.value = vol.toFloat()
        views.volumeValue.text = "$vol%"
        views.volumeSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val pct = value.toInt()
            views.volumeValue.text = "$pct%"
            SenderPrefs.setTvVolume(this, pct)
            if (SenderState.status.value.running) {
                startService(CaptureService.valueIntent(this, CaptureService.ACTION_SET_VOLUME, pct))
            }
        }
        views.volumeKeysSwitch.isChecked = SenderPrefs.volumeKeysToTv(this)
        views.muteGroup.visibility = if (views.volumeKeysSwitch.isChecked) View.GONE else View.VISIBLE
        views.volumeKeysSwitch.setOnCheckedChangeListener { _, checked ->
            SenderPrefs.setVolumeKeysToTv(this, checked)
            views.muteGroup.visibility = if (checked) View.GONE else View.VISIBLE
            if (SenderState.status.value.running) toast("Takes effect the next time you start streaming.")
        }
        v.findViewById<View>(R.id.volumeKeysRow).setOnClickListener { views.volumeKeysSwitch.toggle() }

        val s0 = SenderState.status.value
        views.sleepChips.check(
            when {
                !s0.running -> when (SenderPrefs.pendingSleep(this)) {
                    30 -> R.id.sleep30; 60 -> R.id.sleep60; 90 -> R.id.sleep90; -1 -> R.id.sleepEnd
                    else -> R.id.sleepOff
                }
                s0.sleepEndOfSong -> R.id.sleepEnd
                s0.sleepAt > 0 -> sleepChipFor(s0.sleepAt)
                else -> R.id.sleepOff
            }
        )
        views.sleepChips.setOnCheckedStateChangeListener { _, ids ->
            val minutes = when (ids.firstOrNull()) {
                R.id.sleep30 -> 30
                R.id.sleep60 -> 60
                R.id.sleep90 -> 90
                R.id.sleepEnd -> -1
                else -> 0
            }
            if (SenderState.status.value.running) {
                startService(CaptureService.valueIntent(this, CaptureService.ACTION_SLEEP, minutes))
            } else {
                // Not streaming yet: remember it, and the timer starts with the stream.
                SenderPrefs.setPendingSleep(this, minutes)
                renderSleepSummary(views)
            }
        }

        views.autoStopChips.check(
            when (SenderPrefs.autoStopMin(this)) { 0 -> R.id.autoOff; 30 -> R.id.auto30; else -> R.id.auto10 }
        )
        views.autoStopChips.setOnCheckedStateChangeListener { _, ids ->
            SenderPrefs.setAutoStopMin(
                this, when (ids.firstOrNull()) { R.id.autoOff -> 0; R.id.auto30 -> 30; else -> 10 }
            )
        }

        val qualityChips = v.findViewById<ChipGroup>(R.id.qualityChips)
        qualityChips.check(if (SenderPrefs.compressed(this)) R.id.qualityCompressed else R.id.qualityLossless)
        qualityChips.setOnCheckedStateChangeListener { _, ids ->
            SenderPrefs.setCompressed(this, ids.firstOrNull() == R.id.qualityCompressed)
        }
        v.findViewById<View>(R.id.logsRow).setOnClickListener { shareLogs() }

        views.hostInput.setText(prefs.getString(KEY_HOST, ""))
        views.portInput.setText(prefs.getInt(KEY_PORT, LanAudioProtocol.DEFAULT_PORT).toString())
        views.muteSwitch.isChecked = prefs.getBoolean(KEY_MUTE, true)
        views.muteSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_MUTE, checked).apply()
        }
        v.findViewById<View>(R.id.muteRow).setOnClickListener {
            if (views.muteSwitch.isEnabled) views.muteSwitch.toggle()
        }
        v.findViewById<View>(R.id.songInfoRow).setOnClickListener { openNotificationAccess() }
        v.findViewById<View>(R.id.batteryRow).setOnClickListener { openBatterySettings() }
        views.manualToggle.setOnClickListener {
            setManualVisible(views, views.manualSection.visibility != View.VISIBLE)
        }
        dialog.setOnDismissListener {
            saveManualEntry(views)
            val mac = views.macInput.text?.toString()?.trim().orEmpty()
            if (mac.isEmpty() || WakeOnLan.isValidMac(mac)) SenderPrefs.setTvMac(this, mac)
            sheet = null
            renderTvBar(SenderState.status.value)
        }
        renderSheet()
        dialog.show()
    }

    private fun saveManualEntry(v: SheetViews) {
        if (v.manualSection.visibility != View.VISIBLE) return
        val host = v.hostInput.text?.toString()?.trim().orEmpty()
        val port = v.portInput.text?.toString()?.trim()?.toIntOrNull() ?: return
        if (host.isEmpty() || port !in 1..65535) return
        if (host != prefs.getString(KEY_HOST, "") || port != prefs.getInt(KEY_PORT, 0)) {
            selectReceiver(host, port, receivers.firstOrNull { it.host == host }?.name)
        }
    }

    private fun renderSheet() {
        val v = sheet ?: return
        val running = SenderState.status.value.running
        val host = prefs.getString(KEY_HOST, "")
        val port = prefs.getInt(KEY_PORT, LanAudioProtocol.DEFAULT_PORT)

        v.list.removeAllViews()
        v.empty.visibility = if (receivers.isEmpty()) View.VISIBLE else View.GONE
        val inflater = LayoutInflater.from(this)
        for (r in receivers) {
            val card = inflater.inflate(R.layout.item_receiver, v.list, false) as MaterialCardView
            card.findViewById<TextView>(R.id.receiverName).text = r.name.removePrefix("LAN Audio – ")
            card.findViewById<TextView>(R.id.receiverAddress).text = "${r.host}:${r.port}"
            card.isChecked = r.host == host && r.port == port
            card.isEnabled = !running
            card.setOnClickListener {
                if (SenderState.status.value.running) return@setOnClickListener
                v.hostInput.setText(r.host)
                v.portInput.setText(r.port.toString())
                selectReceiver(r.host, r.port, r.name)
            }
            v.list.addView(card)
        }
        tintSettings(v.list)
        if (receivers.isEmpty() && !host.isNullOrEmpty()) setManualVisible(v, true)
        v.hostInput.isEnabled = !running
        v.portInput.isEnabled = !running
        v.muteSwitch.isEnabled = !running
        renderSleepSummary(v)

        val songOk = NowPlayingTracker.hasAccess(this)
        v.songInfoSummary.setText(if (songOk) R.string.song_info_on else R.string.song_info_needed)
        v.songInfoSummary.setTextColor(getColor(if (songOk) R.color.ok else R.color.warn))
        setRowIcon(v.songInfoIcon, songOk)

        val battOk = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        v.batterySummary.setText(if (battOk) R.string.battery_ok else R.string.battery_needed)
        v.batterySummary.setTextColor(getColor(if (battOk) R.color.ok else R.color.warn))
        setRowIcon(v.batteryIcon, battOk)
    }

    /** A check once something is allowed, otherwise a chevron to go and allow it. */
    private fun setRowIcon(icon: ImageView, ok: Boolean) {
        icon.setImageResource(if (ok) R.drawable.ic_check else R.drawable.ic_chevron_right)
        icon.imageTintList = ColorStateList.valueOf(getColor(if (ok) R.color.ok else R.color.text_dim))
    }

    private fun setManualVisible(v: SheetViews, visible: Boolean) {
        v.manualSection.visibility = if (visible) View.VISIBLE else View.GONE
        v.manualToggle.setText(if (visible) R.string.manual_hide else R.string.manual_show)
    }

    private var seekingFraction = -1f

    @SuppressLint("ClickableViewAccessibility")
    private fun setUpSeeking() {
        findViewById<View>(R.id.seekArea).setOnTouchListener { v, e ->
            val dur = NowPlayingTracker.track.value.durationMs
            if (dur <= 0) return@setOnTouchListener false
            val f = (e.x / v.width).coerceIn(0f, 1f)
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE -> {
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    seekingFraction = f
                    renderProgress()
                }
                android.view.MotionEvent.ACTION_UP -> {
                    seekingFraction = -1f
                    NowPlayingTracker.seekTo((f * dur).toLong())
                    v.performClick()
                }
                android.view.MotionEvent.ACTION_CANCEL -> seekingFraction = -1f
            }
            true
        }
    }

    private fun renderProgress() {
        val t = NowPlayingTracker.track.value
        if (t.durationMs <= 0) {
            timeRow.visibility = View.INVISIBLE
            return
        }
        val pos = if (seekingFraction >= 0f) (seekingFraction * t.durationMs).toLong() else t.positionNow()
        timeRow.visibility = View.VISIBLE
        elapsedText.text = formatTime(pos)
        durationText.text = formatTime(t.durationMs)
        levelMeter.anchorStart = true
        levelMeter.litColor = accent
        levelMeter.setProgress(pos.toFloat() / t.durationMs)
    }

    private fun renderSleepStatus(s: SenderState.Status) {
        val base = getString(
            when {
                s.running && s.connected && s.pairingNeeded -> R.string.status_pairing
                s.running && s.connected -> R.string.status_live
                s.running -> R.string.status_connecting
                s.error -> R.string.status_error
                else -> R.string.status_ready
            }
        )
        val left = sleepLeftText(s)
        statusText.text = if (left != null) "$base  ·  sleep $left" else base
    }

    private fun renderSleepSummary(v: SheetViews) {
        val s = SenderState.status.value
        v.sleepSummary.text = when {
            !s.running -> if (SenderPrefs.pendingSleep(this) != 0) "Starts with streaming" else "Off"
            else -> sleepLeftText(s)?.let { "Stops in $it" } ?: "Off"
        }
    }

    private fun sleepLeftText(s: SenderState.Status): String? = when {
        !s.running -> null
        s.sleepEndOfSong -> "end of song"
        s.sleepAt > 0 -> {
            val ms = (s.sleepAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            val min = (ms + 59_999) / 60_000
            "$min min"
        }
        else -> null
    }

    private fun sleepChipFor(at: Long): Int {
        val min = (at - SystemClock.elapsedRealtime()) / 60_000
        return when {
            min > 60 -> R.id.sleep90
            min > 30 -> R.id.sleep60
            else -> R.id.sleep30
        }
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun updateAccent(art: Bitmap?, force: Boolean = false) {
        if (art === accentFor && !force) return
        accentFor = art
        val fromArt = art != null && SenderPrefs.albumAccent(this)
        lifecycleScope.launch {
            val c = if (!fromArt) null else withContext(Dispatchers.Default) { ArtColors.accent(art!!) }
            if (accentFor !== art) return@launch
            accent = c ?: SenderPrefs.accent(this@MainActivity)
            levelMeter.litColor = accent
            levelMeter.invalidate()
            render(SenderState.status.value)
        }
    }

    private fun openNotificationAccess() {
        toast(getString(R.string.allow_song_info_hint))
        val list = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        val intent = if (Build.VERSION.SDK_INT >= 30) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                android.content.ComponentName(this, NowPlayingListener::class.java).flattenToString(),
            )
        } else list
        runCatching { startActivity(intent) }
            .onFailure { runCatching { startActivity(list) } }
    }

    @SuppressLint("BatteryLife") // not on the Play Store
    private fun openBatterySettings() {
        val pm = getSystemService(PowerManager::class.java)
        val intent = if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }
        runCatching { startActivity(intent) }
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        const val EXTRA_AUTOSTART = "autostart"

        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_NAME = "name"
        private const val KEY_MUTE = "silence_phone"
    }

    private var sharingLogs = false

    private fun shareLogs() {
        if (sharingLogs) return
        sharingLogs = true
        Toast.makeText(this, "Collecting logs…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val tv = CaptureService.fetchTvLogs()
                val file = withContext(Dispatchers.IO) {
                    val phone = AppLogs.read("Phone (${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE})")
                    val dir = File(cacheDir, "logs").apply { mkdirs() }
                    File(dir, "lanaudio-logs.txt").apply {
                        writeText(phone + "\n" + (tv ?: "===== TV: not connected, or its app is too old =====\n"))
                    }
                }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, "LAN Audio logs")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(send, "Share logs"))
            } finally {
                sharingLogs = false
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun bindColours(root: View) {
        val value = root.findViewById<TextView>(R.id.accentValue)
        val row = root.findViewById<LinearLayout>(R.id.accentSwatches)
        val hexLayout = root.findViewById<TextInputLayout>(R.id.accentHexLayout)
        val hex = root.findViewById<TextInputEditText>(R.id.accentHex)
        val albumSwitch = root.findViewById<MaterialSwitch>(R.id.albumAccentSwitch)

        fun showSwatches() {
            val current = SenderPrefs.accent(this)
            value.text = Accent.hex(current)
            row.removeAllViews()
            for (c in Accent.PRESETS) {
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(c)
                        if (c == current) setStroke(dp(3), getColor(R.color.text))
                    }
                    contentDescription = Accent.hex(c)
                    setOnClickListener {
                        hex.setText("")
                        applyAccent(c, root)
                        showSwatches()
                    }
                }
                val cell = FrameLayout(this)
                cell.addView(dot, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
                row.addView(cell, LinearLayout.LayoutParams(0, dp(40), 1f))
            }
        }
        showSwatches()

        hex.doAfterTextChanged { text ->
            val s = text?.toString().orEmpty()
            if (s.isBlank()) { hexLayout.error = null; return@doAfterTextChanged }
            val c = Accent.parse(s)
            when {
                c != null -> {
                    hexLayout.error = null
                    applyAccent(c, root)
                    showSwatches()
                }
                s.removePrefix("#").length >= 6 -> hexLayout.error = "Use six hex digits, like #00FFFF"
                else -> hexLayout.error = null
            }
        }

        albumSwitch.isChecked = SenderPrefs.albumAccent(this)
        albumSwitch.setOnCheckedChangeListener { _, checked ->
            SenderPrefs.setAlbumAccent(this, checked)
            updateAccent(accentFor, force = true)
        }
        root.findViewById<View>(R.id.albumAccentRow).setOnClickListener { albumSwitch.toggle() }
    }

    private fun applyAccent(color: Int, sheetRoot: View) {
        if (color == SenderPrefs.accent(this)) return
        SenderPrefs.setAccent(this, color)
        tintSettings(sheetRoot)
        updateAccent(accentFor, force = true)
        WidgetUpdater.update(this)
        if (SenderState.status.value.running) {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STYLE))
        }
    }

    /** Settings are drawn in the user's accent, so re-colour them in code whenever it changes. */
    private fun tintSettings(root: View) {
        val a = SenderPrefs.accent(this)
        val outline = getColor(R.color.outline)
        val idle = getColor(R.color.idle)
        fun walk(v: View) {
            when (v) {
                is Chip -> {
                    v.chipBackgroundColor = Accent.pillBackground(a, getColor(R.color.pill))
                    v.setTextColor(Accent.pillText(a, getColor(R.color.pill_label), idle))
                }
                is MaterialSwitch -> {
                    v.trackTintList = Accent.checked(a, outline)
                    v.thumbTintList = Accent.checked(Accent.on(a), idle)
                }
                is Slider -> {
                    v.trackActiveTintList = ColorStateList.valueOf(a)
                    v.thumbTintList = ColorStateList.valueOf(a)
                    v.haloTintList = ColorStateList.valueOf(Accent.container(a))
                }
                is CircularProgressIndicator -> v.setIndicatorColor(a)
                is MaterialButton -> v.setTextColor(a)
                is MaterialCardView -> {
                    v.setStrokeColor(Accent.checked(a, outline))
                    v.checkedIconTint = ColorStateList.valueOf(a)
                }
                is TextInputLayout -> {
                    v.boxStrokeColor = a
                    v.hintTextColor = ColorStateList.valueOf(a)
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        root.findViewById<TextView>(R.id.manualToggle)?.setTextColor(a)
        root.findViewById<LinearLayout>(R.id.discoveredList)?.let { list ->
            for (i in 0 until list.childCount) {
                list.getChildAt(i).findViewById<ImageView>(R.id.receiverIcon)?.imageTintList = ColorStateList.valueOf(a)
            }
        }
    }
}
