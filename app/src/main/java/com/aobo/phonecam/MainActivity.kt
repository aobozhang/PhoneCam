package com.aobo.phonecam

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var content: LinearLayout
    private lateinit var homeTab: View
    private lateinit var previewTab: View
    private lateinit var settingsTab: View
    private lateinit var settingsHub: View
    private lateinit var pageEncoding: View
    private lateinit var pageOsd: View
    private lateinit var pageAudio: View
    private lateinit var pageNetwork: View
    private lateinit var pageDevice: View
    private lateinit var pageHardware: View
    private lateinit var pageAbout: View
    private lateinit var tabHome: TextView
    private lateinit var tabPreview: TextView
    private lateinit var tabSettings: TextView
    private lateinit var statusPill: TextView
    private lateinit var streamSwitch: Switch
    private lateinit var homeState: TextView
    private lateinit var homeSpec: TextView
    private lateinit var urlRtsp: TextView
    private lateinit var urlOnvif: TextView
    private lateinit var urlSnapshot: TextView
    private lateinit var authState: TextView
    private lateinit var segRear: TextView
    private lateinit var segFront: TextView
    private lateinit var audioSwitch: Switch
    private lateinit var previewMirrorSwitch: Switch
    private lateinit var encodingMirrorSwitch: Switch
    private lateinit var osdEnabledSwitch: Switch
    private lateinit var osdClockSwitch: Switch
    private lateinit var osdTextField: EditText
    private lateinit var clockFormatRow: LinearLayout
    private lateinit var clockPosRow: LinearLayout
    private lateinit var textPosRow: LinearLayout
    private lateinit var sizeRow: LinearLayout
    private lateinit var previewRotationRow: LinearLayout
    private lateinit var encodingRotationRow: LinearLayout
    private lateinit var previewFrame: FrameLayout
    private lateinit var previewImage: ImageView
    private lateinit var previewPlaceholder: TextView
    private lateinit var hardwareReport: TextView
    private lateinit var aboutReport: TextView
    private lateinit var hubSummaryEncoding: TextView
    private lateinit var hubSummaryOsd: TextView
    private lateinit var hubSummaryAudio: TextView
    private lateinit var hubSummaryNetwork: TextView
    private lateinit var hubSummaryDevice: TextView
    private lateinit var hubSummaryHardware: TextView
    private lateinit var hubSummaryAbout: TextView
    private lateinit var userField: EditText
    private lateinit var passField: EditText
    private lateinit var saveBtn: Button
    private lateinit var noticeText: TextView
    private lateinit var resRow: LinearLayout
    private lateinit var fpsRow: LinearLayout
    private lateinit var specUnavailable: TextView
    private lateinit var specSummary: TextView
    private lateinit var specHint: TextView

    private var front = false
    private var audio = false
    private var streaming = false
    private var videoWidth = 1280
    private var videoHeight = 720
    private var videoFps = 15
    private var videoBitrate = 2_000_000
    private var rotation = 0
    private var mirror = false
    private var autoRotate = true
    private var deviceRotationDeg = 0
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == 0) syncDisplayRotation()
        }
    }
    private var osdEnabled = false
    private var osdClock = true
    private var osdClockFormat = 1
    private var osdClockPos = 1
    private var osdText = ""
    private var osdTextPos = 2
    private var osdSize = 1
    private var presets: List<VideoPreset> = emptyList()
    private var selectedTab = TAB_HOME
    private var settingsPage = PAGE_HUB
    private var syncingUi = false
    private var resumed = false
    private var appliedGl = true

    private val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val dimRunnable = Runnable { setBrightness(0.01f) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val osdHandler = Handler(Looper.getMainLooper())
    private val osdCommitRunnable = Runnable { saveOsd() }

    private var previewThread: HandlerThread? = null
    private var previewHandler: Handler? = null
    private var previewPolling = false
    private var previewGen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        bindViews()
        capContentWidth()

        val authPrefs = getSharedPreferences("auth", MODE_PRIVATE)
        Auth.username = authPrefs.getString("user", "") ?: ""
        Auth.password = authPrefs.getString("pass", "") ?: ""
        userField.setText(Auth.username)
        passField.setText(Auth.password)

        setupListeners()

        if (savedInstanceState != null) {
            front = savedInstanceState.getBoolean("front", false)
            audio = savedInstanceState.getBoolean("audio", false)
            settingsPage = savedInstanceState.getInt("settingsPage", PAGE_HUB)
        } else {
            front = settings.getBoolean("front", false)
            audio = settings.getBoolean("audio", false)
            settingsPage = PAGE_HUB
        }
        rotation = normalizeRotation(settings.getInt("rotation", 0))
        mirror = settings.getBoolean("mirror", false)
        autoRotate = settings.getBoolean("autoRotate", true)
        loadOsdPrefs()
        appliedGl = needsGl()
        osdTextField.setText(osdText)

        restoreSpec()
        if (savedInstanceState == null && intent != null) applyExtras(intent)

        syncControls()
        updateStatus()
        selectTab(savedInstanceState?.getInt("tab", TAB_HOME) ?: TAB_HOME)
        openSettingsPage(settingsPage)
        resetDim()
        beginStart()
    }

    private fun bindViews() {
        content = findViewById(R.id.content)
        homeTab = findViewById(R.id.homeTab)
        previewTab = findViewById(R.id.previewTab)
        settingsTab = findViewById(R.id.settingsTab)
        settingsHub = findViewById(R.id.settingsHub)
        pageEncoding = findViewById(R.id.pageEncoding)
        pageOsd = findViewById(R.id.pageOsd)
        pageAudio = findViewById(R.id.pageAudio)
        pageNetwork = findViewById(R.id.pageNetwork)
        pageDevice = findViewById(R.id.pageDevice)
        pageHardware = findViewById(R.id.pageHardware)
        pageAbout = findViewById(R.id.pageAbout)
        tabHome = findViewById(R.id.tabHome)
        tabPreview = findViewById(R.id.tabPreview)
        tabSettings = findViewById(R.id.tabSettings)
        statusPill = findViewById(R.id.statusPill)
        streamSwitch = findViewById(R.id.streamSwitch)
        homeState = findViewById(R.id.homeState)
        homeSpec = findViewById(R.id.homeSpec)
        urlRtsp = findViewById(R.id.urlRtsp)
        urlOnvif = findViewById(R.id.urlOnvif)
        urlSnapshot = findViewById(R.id.urlSnapshot)
        authState = findViewById(R.id.authState)
        segRear = findViewById(R.id.segRear)
        segFront = findViewById(R.id.segFront)
        audioSwitch = findViewById(R.id.audioSwitch)
        previewMirrorSwitch = findViewById(R.id.previewMirrorSwitch)
        encodingMirrorSwitch = findViewById(R.id.encodingMirrorSwitch)
        osdEnabledSwitch = findViewById(R.id.osdEnabledSwitch)
        osdClockSwitch = findViewById(R.id.osdClockSwitch)
        osdTextField = findViewById(R.id.osdTextField)
        clockFormatRow = findViewById(R.id.clockFormatRow)
        clockPosRow = findViewById(R.id.clockPosRow)
        textPosRow = findViewById(R.id.textPosRow)
        sizeRow = findViewById(R.id.sizeRow)
        previewRotationRow = findViewById(R.id.previewRotationRow)
        encodingRotationRow = findViewById(R.id.encodingRotationRow)
        previewFrame = findViewById(R.id.previewFrame)
        previewImage = findViewById(R.id.previewImage)
        previewPlaceholder = findViewById(R.id.previewPlaceholder)
        hardwareReport = findViewById(R.id.hardwareReport)
        aboutReport = findViewById(R.id.aboutReport)
        hubSummaryEncoding = findViewById(R.id.hubSummaryEncoding)
        hubSummaryOsd = findViewById(R.id.hubSummaryOsd)
        hubSummaryAudio = findViewById(R.id.hubSummaryAudio)
        hubSummaryNetwork = findViewById(R.id.hubSummaryNetwork)
        hubSummaryDevice = findViewById(R.id.hubSummaryDevice)
        hubSummaryHardware = findViewById(R.id.hubSummaryHardware)
        hubSummaryAbout = findViewById(R.id.hubSummaryAbout)
        userField = findViewById(R.id.userField)
        passField = findViewById(R.id.passField)
        saveBtn = findViewById(R.id.saveBtn)
        noticeText = findViewById(R.id.noticeText)
        resRow = findViewById(R.id.resRow)
        fpsRow = findViewById(R.id.fpsRow)
        specUnavailable = findViewById(R.id.specUnavailable)
        specSummary = findViewById(R.id.specSummary)
        specHint = findViewById(R.id.specHint)

        listOf(
            streamSwitch, audioSwitch, previewMirrorSwitch, encodingMirrorSwitch,
            osdEnabledSwitch, osdClockSwitch
        ).forEach { styleSwitch(it) }
        streamSwitch.scaleX = 1.35f
        streamSwitch.scaleY = 1.35f
    }

    private fun styleSwitch(s: Switch) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            s.thumbTintList = getColorStateList(R.color.switch_thumb)
            s.trackTintList = getColorStateList(R.color.switch_track)
        }
    }

    private fun setupListeners() {
        segRear.setOnClickListener { selectCamera(false) }
        segFront.setOnClickListener { selectCamera(true) }
        audioSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingUi) return@setOnCheckedChangeListener
            audio = checked
            persistSettings()
            syncControls()
            if (streaming) beginStart()
        }
        previewMirrorSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingUi) return@setOnCheckedChangeListener
            setMirror(checked)
        }
        encodingMirrorSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingUi) return@setOnCheckedChangeListener
            setMirror(checked)
        }
        osdEnabledSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingUi) return@setOnCheckedChangeListener
            osdEnabled = checked
            saveOsd()
        }
        osdClockSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingUi) return@setOnCheckedChangeListener
            osdClock = checked
            saveOsd()
        }
        streamSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingUi) return@setOnCheckedChangeListener
            if (checked) beginStart() else stopStreaming()
        }
        tabHome.setOnClickListener { selectTab(TAB_HOME) }
        tabPreview.setOnClickListener { selectTab(TAB_PREVIEW) }
        tabSettings.setOnClickListener { selectTab(TAB_SETTINGS) }
        saveBtn.setOnClickListener { saveAuth() }

        val rotations = listOf("自动", "0°", "90°", "180°", "270°")
        val pickRotation: (Int) -> Unit = { index ->
            if (index == 0) {
                setAutoRotate(true)
            } else {
                setAutoRotate(false)
                setRotation((index - 1) * 90)
            }
        }
        fillChips(previewRotationRow, rotations, pickRotation)
        fillChips(encodingRotationRow, rotations, pickRotation)
        fillChips(clockFormatRow, listOf("HH:mm:ss", "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss")) {
            osdClockFormat = it
            saveOsd()
        }
        val positions = listOf("左上", "右上", "左下", "右下")
        fillChips(clockPosRow, positions) {
            osdClockPos = it
            saveOsd()
        }
        fillChips(textPosRow, positions) {
            osdTextPos = it
            saveOsd()
        }
        fillChips(sizeRow, listOf("小", "中", "大")) {
            osdSize = it
            saveOsd()
        }
        osdTextField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString() ?: ""
                if (text == osdText) return
                osdText = text
                osdHandler.removeCallbacks(osdCommitRunnable)
                osdHandler.postDelayed(osdCommitRunnable, 400)
            }
        })
        osdTextField.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveOsd() }

        findViewById<View>(R.id.hubRowEncoding).setOnClickListener { openSettingsPage(PAGE_ENCODING) }
        findViewById<View>(R.id.hubRowOsd).setOnClickListener { openSettingsPage(PAGE_OSD) }
        findViewById<View>(R.id.hubRowAudio).setOnClickListener { openSettingsPage(PAGE_AUDIO) }
        findViewById<View>(R.id.hubRowNetwork).setOnClickListener { openSettingsPage(PAGE_NETWORK) }
        findViewById<View>(R.id.hubRowDevice).setOnClickListener { openSettingsPage(PAGE_DEVICE) }
        findViewById<View>(R.id.hubRowHardware).setOnClickListener { openSettingsPage(PAGE_HARDWARE) }
        findViewById<View>(R.id.hubRowAbout).setOnClickListener { openSettingsPage(PAGE_ABOUT) }
        listOf(
            R.id.backEncoding, R.id.backOsd, R.id.backAudio, R.id.backNetwork,
            R.id.backDevice, R.id.backHardware, R.id.backAbout
        ).forEach { id -> findViewById<View>(id).setOnClickListener { openSettingsPage(PAGE_HUB) } }
    }

    private fun selectTab(tab: Int) {
        selectedTab = tab
        homeTab.visibility = if (tab == TAB_HOME) View.VISIBLE else View.GONE
        previewTab.visibility = if (tab == TAB_PREVIEW) View.VISIBLE else View.GONE
        settingsTab.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        tabHome.isSelected = tab == TAB_HOME
        tabPreview.isSelected = tab == TAB_PREVIEW
        tabSettings.isSelected = tab == TAB_SETTINGS
        if (tab == TAB_SETTINGS && settingsPage == PAGE_HUB) syncHub()
        if (tab == TAB_PREVIEW) updatePreviewAspect()
        refreshPreviewLoop()
    }

    private fun openSettingsPage(page: Int) {
        settingsPage = page
        settingsHub.visibility = if (page == PAGE_HUB) View.VISIBLE else View.GONE
        pageEncoding.visibility = if (page == PAGE_ENCODING) View.VISIBLE else View.GONE
        pageOsd.visibility = if (page == PAGE_OSD) View.VISIBLE else View.GONE
        pageAudio.visibility = if (page == PAGE_AUDIO) View.VISIBLE else View.GONE
        pageNetwork.visibility = if (page == PAGE_NETWORK) View.VISIBLE else View.GONE
        pageDevice.visibility = if (page == PAGE_DEVICE) View.VISIBLE else View.GONE
        pageHardware.visibility = if (page == PAGE_HARDWARE) View.VISIBLE else View.GONE
        pageAbout.visibility = if (page == PAGE_ABOUT) View.VISIBLE else View.GONE
        when (page) {
            PAGE_HUB -> syncHub()
            PAGE_HARDWARE -> hardwareReport.text = buildHardwareReport()
            PAGE_ABOUT -> aboutReport.text = buildAboutReport()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selectedTab == TAB_SETTINGS && settingsPage != PAGE_HUB) {
            openSettingsPage(PAGE_HUB)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun normalizeRotation(value: Int): Int {
        val r = ((value % 360) + 360) % 360
        return if (r == 90 || r == 180 || r == 270) r else 0
    }

    private fun capContentWidth() {
        val maxWidth = (720 * resources.displayMetrics.density).toInt()
        val width = minOf(resources.displayMetrics.widthPixels, maxWidth)
        content.layoutParams = (content.layoutParams as FrameLayout.LayoutParams).apply {
            this.width = width
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }
    }

    private fun applyExtras(intent: Intent) {
        if (intent.hasExtra(StreamService.EXTRA_FRONT)) {
            front = intent.getBooleanExtra(StreamService.EXTRA_FRONT, front)
        }
        if (intent.hasExtra(StreamService.EXTRA_AUDIO)) {
            audio = intent.getBooleanExtra(StreamService.EXTRA_AUDIO, audio)
        }
        if (intent.hasExtra(StreamService.EXTRA_ROTATION)) {
            autoRotate = false
            rotation = normalizeRotation(intent.getIntExtra(StreamService.EXTRA_ROTATION, rotation))
        }
        if (intent.hasExtra(StreamService.EXTRA_MIRROR)) {
            mirror = intent.getBooleanExtra(StreamService.EXTRA_MIRROR, mirror)
        }
        val reqW = if (intent.hasExtra(StreamService.EXTRA_WIDTH)) {
            intent.getIntExtra(StreamService.EXTRA_WIDTH, videoWidth)
        } else videoWidth
        val reqH = if (intent.hasExtra(StreamService.EXTRA_HEIGHT)) {
            intent.getIntExtra(StreamService.EXTRA_HEIGHT, videoHeight)
        } else videoHeight
        val reqFps = if (intent.hasExtra(StreamService.EXTRA_FPS)) {
            intent.getIntExtra(StreamService.EXTRA_FPS, videoFps)
        } else videoFps
        appliedGl = needsGl()
        presets = Capabilities.presets(this, front, rotation, appliedGl)
        reconcileSpec(reqW, reqH, reqFps)
        persistSettings()
        Osd.load(settings)
        syncControls()
        restartPreview()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyExtras(intent)
        beginStart()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("front", front)
        outState.putBoolean("audio", audio)
        outState.putInt("tab", selectedTab)
        outState.putInt("settingsPage", settingsPage)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        syncDisplayRotation()
        applyAutoRotation()
        updateStatus()
        syncControls()
        refreshPreviewLoop()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.unregisterDisplayListener(displayListener)
        saveOsd()
        refreshPreviewLoop()
    }

    override fun onDestroy() {
        previewPolling = false
        previewGen++
        previewHandler?.removeCallbacksAndMessages(null)
        previewThread?.quitSafely()
        previewThread = null
        previewHandler = null
        mainHandler.removeCallbacksAndMessages(null)
        osdHandler.removeCallbacks(osdCommitRunnable)
        window.decorView.removeCallbacks(dimRunnable)
        super.onDestroy()
    }

    private fun needsGl(): Boolean =
        Capabilities.needsGl(rotation, mirror, osdEnabled && (osdClock || osdText.isNotBlank()))

    private fun selectCamera(isFront: Boolean) {
        if (front == isFront) return
        front = isFront
        if (autoRotate) rotation = autoTarget()
        StreamService.previewRotation = autoTarget()
        appliedGl = needsGl()
        presets = Capabilities.presets(this, front, rotation, appliedGl)
        reconcileSpec(videoWidth, videoHeight, videoFps)
        if (streaming) beginStart()
    }

    private fun setRotation(deg: Int) {
        val r = normalizeRotation(deg)
        if (rotation == r) return
        rotation = r
        appliedGl = needsGl()
        presets = Capabilities.presets(this, front, rotation, appliedGl)
        reconcileSpec(videoWidth, videoHeight, videoFps)
        persistSettings()
        if (streaming) beginStart()
        restartPreview()
        syncControls()
    }

    private fun syncDisplayRotation() {
        val deg = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        if (deg != deviceRotationDeg) {
            deviceRotationDeg = deg
            applyAutoRotation()
        }
        StreamService.previewRotation = autoTarget()
    }

    private fun autoTarget(): Int {
        val intrinsic = CameraSource.sensorOrientation(this, front)
        return ((intrinsic - deviceRotationDeg) % 360 + 360) % 360
    }

    private fun applyAutoRotation() {
        if (!autoRotate) return
        setRotation(autoTarget())
    }

    private fun setAutoRotate(enabled: Boolean) {
        if (autoRotate == enabled) return
        autoRotate = enabled
        persistSettings()
        if (enabled) applyAutoRotation()
        syncControls()
    }

    private fun setMirror(value: Boolean) {
        if (mirror == value) return
        mirror = value
        appliedGl = needsGl()
        presets = Capabilities.presets(this, front, rotation, appliedGl)
        reconcileSpec(videoWidth, videoHeight, videoFps)
        persistSettings()
        syncControls()
        if (streaming) beginStart()
        restartPreview()
    }

    private fun restoreSpec() {
        presets = Capabilities.presets(this, front, rotation, appliedGl)
        val savedW = settings.getInt("width", 0)
        val savedH = settings.getInt("height", 0)
        val savedFps = settings.getInt("fps", 0)
        val savedBitrate = settings.getInt("bitrate", 0)
        if (presets.isEmpty()) {
            applySpec(1280, 720, 15, restart = false)
            return
        }
        val matched = presets.firstOrNull {
            it.width == savedW && it.height == savedH && it.fpsOptions.contains(savedFps)
        }
        if (matched != null) {
            videoWidth = matched.width
            videoHeight = matched.height
            videoFps = savedFps
            videoBitrate = if (savedBitrate > 0) {
                savedBitrate
            } else {
                Capabilities.recommendedBitrate(matched.width, matched.height, savedFps)
            }
        } else {
            val default720 = presets.firstOrNull { it.width == 1280 && it.height == 720 }
            val preset = default720 ?: presets.first()
            val fps = if (default720 != null) {
                default720.fpsOptions.minOrNull() ?: 15
            } else {
                preset.fpsOptions.lastOrNull() ?: 15
            }
            videoWidth = preset.width
            videoHeight = preset.height
            videoFps = fps
            videoBitrate = Capabilities.recommendedBitrate(preset.width, preset.height, fps)
        }
        persistSettings()
        syncSpecUi()
    }

    private fun reconcileSpec(reqW: Int, reqH: Int, reqFps: Int) {
        if (presets.isEmpty()) {
            applySpec(1280, 720, 15, restart = false)
            return
        }
        val preset = presets.firstOrNull { it.width == reqW && it.height == reqH }
            ?: presets.filter { it.height <= reqH }.maxByOrNull { it.height }
            ?: presets.first()
        applySpec(preset.width, preset.height, pickFps(preset, reqFps), restart = false)
    }

    private fun pickFps(preset: VideoPreset, wanted: Int): Int {
        if (preset.fpsOptions.contains(wanted)) return wanted
        return preset.fpsOptions.filter { it <= wanted }.maxOrNull()
            ?: preset.fpsOptions.firstOrNull() ?: 15
    }

    private fun applySpec(width: Int, height: Int, fps: Int, restart: Boolean = true) {
        val changed = width != videoWidth || height != videoHeight || fps != videoFps
        videoWidth = width
        videoHeight = height
        videoFps = fps
        videoBitrate = Capabilities.recommendedBitrate(width, height, fps)
        persistSettings()
        syncSpecUi()
        if (changed && restart && streaming) beginStart()
    }

    private fun syncSpecUi() {
        val list = presets
        val empty = list.isEmpty()
        specUnavailable.visibility = if (empty) View.VISIBLE else View.GONE
        resRow.visibility = if (empty) View.GONE else View.VISIBLE
        fpsRow.visibility = if (empty) View.GONE else View.VISIBLE
        resRow.removeAllViews()
        fpsRow.removeAllViews()
        if (!empty) {
            list.take(5).forEach { preset ->
                val chip = makeChip(preset.label)
                chip.isSelected = preset.width == videoWidth && preset.height == videoHeight
                chip.setOnClickListener { applySpec(preset.width, preset.height, pickFps(preset, videoFps)) }
                resRow.addView(chip)
            }
            val current = list.firstOrNull { it.width == videoWidth && it.height == videoHeight } ?: list.first()
            current.fpsOptions.forEach { fps ->
                val chip = makeChip(fps.toString())
                chip.isSelected = fps == videoFps
                chip.setOnClickListener { applySpec(videoWidth, videoHeight, fps) }
                fpsRow.addView(chip)
            }
        }
        val out = Capabilities.outputSize(videoWidth, videoHeight, rotation)
        val mbps = String.format(Locale.US, "%.1f", videoBitrate / 1_000_000.0)
        val pipe = if (needsGl()) "OpenGL" else "直连零拷贝"
        specSummary.text = "H.264 · 输出 ${out.width}×${out.height} · ${videoFps}fps · $mbps Mbps · $pipe"
        val unavailable4k = !empty && needsGl() && list.none { it.label == "4K" }
        specHint.visibility = if (unavailable4k) View.VISIBLE else View.GONE
        if (unavailable4k) {
            specHint.text = "OpenGL 管线（旋转/镜像/叠加层）下最高 1080p；关闭后可 4K 直连零拷贝。当前可用：" +
                list.joinToString(" / ") { it.label }
        }
        homeSpec.text = "${out.width}×${out.height} · ${videoFps}fps" +
            if (rotation != 0) " · 旋转${rotation}°" else ""
        syncControls()
        updatePreviewAspect()
    }

    private fun makeChip(label: String): TextView {
        val chip = layoutInflater.inflate(R.layout.item_segment, null, false) as TextView
        chip.text = label
        return chip
    }

    private fun fillChips(row: LinearLayout, labels: List<String>, onPick: (Int) -> Unit) {
        row.removeAllViews()
        labels.forEachIndexed { index, label ->
            val chip = makeChip(label)
            chip.tag = index
            chip.setOnClickListener { onPick(index) }
            row.addView(chip)
        }
    }

    private fun selectChip(row: LinearLayout, index: Int) {
        for (i in 0 until row.childCount) {
            row.getChildAt(i).isSelected = row.getChildAt(i).tag == index
        }
    }

    private fun loadOsdPrefs() {
        osdEnabled = settings.getBoolean("osdEnabled", false)
        osdClock = settings.getBoolean("osdClock", true)
        osdClockFormat = settings.getInt("osdClockFormat", 1).coerceIn(0, 2)
        osdClockPos = settings.getInt("osdClockPos", 1).coerceIn(0, 3)
        osdText = settings.getString("osdText", "") ?: ""
        osdTextPos = settings.getInt("osdTextPos", 2).coerceIn(0, 3)
        osdSize = settings.getInt("osdSize", 1).coerceIn(0, 2)
        Osd.load(settings)
    }

    private fun saveOsd() {
        osdHandler.removeCallbacks(osdCommitRunnable)
        persistSettings()
        Osd.load(settings)
        val newGl = needsGl()
        if (newGl != appliedGl) {
            appliedGl = newGl
            presets = Capabilities.presets(this, front, rotation, newGl)
            reconcileSpec(videoWidth, videoHeight, videoFps)
            if (streaming) beginStart()
        }
        syncControls()
    }

    private fun persistSettings() {
        settings.edit()
            .putBoolean("front", front)
            .putBoolean("audio", audio)
            .putInt("width", videoWidth)
            .putInt("height", videoHeight)
            .putInt("fps", videoFps)
            .putInt("bitrate", videoBitrate)
            .putInt("rotation", rotation)
            .putBoolean("mirror", mirror)
            .putBoolean("autoRotate", autoRotate)
            .putBoolean("osdEnabled", osdEnabled)
            .putBoolean("osdClock", osdClock)
            .putInt("osdClockFormat", osdClockFormat)
            .putInt("osdClockPos", osdClockPos)
            .putString("osdText", osdText)
            .putInt("osdTextPos", osdTextPos)
            .putInt("osdSize", osdSize)
            .apply()
    }

    private fun granted(permission: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasCameraPermission() = granted(Manifest.permission.CAMERA)

    private fun hasAudioPermission() = granted(Manifest.permission.RECORD_AUDIO)

    private fun beginStart() {
        val cameraOk = hasCameraPermission()
        val audioOk = !audio || hasAudioPermission()
        if (!cameraOk || !audioOk) {
            val needed = mutableListOf<String>()
            if (!cameraOk) needed += Manifest.permission.CAMERA
            if (!audioOk) needed += Manifest.permission.RECORD_AUDIO
            notice(if (!cameraOk) "正在请求相机权限…" else "正在请求麦克风权限…")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                requestPermissions(needed.toTypedArray(), REQUEST_PERMISSIONS)
            }
            return
        }
        notice("")
        startStreaming(front, audio)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        if (!hasCameraPermission()) {
            notice("未授予相机权限，无法开始推流")
            syncControls()
            return
        }
        if (audio && !hasAudioPermission()) {
            audio = false
            persistSettings()
            syncControls()
            notice("未授予麦克风权限，已关闭音频并继续推流")
            startStreaming(front, false)
            return
        }
        notice("")
        startStreaming(front, audio)
    }

    private fun startStreaming(front: Boolean, audio: Boolean) {
        persistSettings()
        val intent = Intent(this, StreamService::class.java)
            .putExtra(StreamService.EXTRA_FRONT, front)
            .putExtra(StreamService.EXTRA_AUDIO, audio)
            .putExtra(StreamService.EXTRA_WIDTH, videoWidth)
            .putExtra(StreamService.EXTRA_HEIGHT, videoHeight)
            .putExtra(StreamService.EXTRA_FPS, videoFps)
            .putExtra(StreamService.EXTRA_BITRATE, videoBitrate)
            .putExtra(StreamService.EXTRA_ROTATION, rotation)
            .putExtra(StreamService.EXTRA_MIRROR, mirror)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        streaming = true
        syncControls()
        updateStatus()
        refreshPreviewLoop()
    }

    private fun stopStreaming() {
        stopService(Intent(this, StreamService::class.java))
        streaming = false
        notice("")
        syncControls()
        updateStatus()
        refreshPreviewLoop()
    }

    private fun saveAuth() {
        val user = userField.text.toString().trim()
        val pass = passField.text.toString()
        getSharedPreferences("auth", MODE_PRIVATE).edit()
            .putString("user", user)
            .putString("pass", pass)
            .apply()
        Auth.username = user
        Auth.password = pass
        updateStatus()
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
    }

    private fun updateStatus() {
        val ip = Net.localIpv4() ?: "<no-wifi>"
        urlRtsp.text = "rtsp://$ip:${StreamService.RTSP_PORT}/stream1"
        urlOnvif.text = "http://$ip:${StreamService.ONVIF_PORT}/onvif/device_service"
        urlSnapshot.text = "http://$ip:${StreamService.ONVIF_PORT}/snapshot.jpg"
        if (Auth.enabled) {
            authState.text = "已启用 · ${Auth.username}"
            authState.setTextColor(Color.parseColor("#2EE6A6"))
        } else {
            authState.text = "未启用"
            authState.setTextColor(Color.parseColor("#8A97A8"))
        }
        syncHub()
    }

    private fun syncControls() {
        syncingUi = true
        if (streaming) {
            statusPill.text = "● LIVE"
            statusPill.setBackgroundResource(R.drawable.bg_pill_live)
            statusPill.setTextColor(Color.parseColor("#2EE6A6"))
            homeState.text = "推流中"
            homeState.setTextColor(Color.parseColor("#2EE6A6"))
        } else {
            statusPill.text = "IDLE"
            statusPill.setBackgroundResource(R.drawable.bg_pill_idle)
            statusPill.setTextColor(Color.parseColor("#8A97A8"))
            homeState.text = "已停止"
            homeState.setTextColor(Color.parseColor("#8A97A8"))
        }
        streamSwitch.isChecked = streaming
        segRear.isSelected = !front
        segFront.isSelected = front
        if (audioSwitch.isChecked != audio) audioSwitch.isChecked = audio
        if (previewMirrorSwitch.isChecked != mirror) previewMirrorSwitch.isChecked = mirror
        if (encodingMirrorSwitch.isChecked != mirror) encodingMirrorSwitch.isChecked = mirror
        if (osdEnabledSwitch.isChecked != osdEnabled) osdEnabledSwitch.isChecked = osdEnabled
        if (osdClockSwitch.isChecked != osdClock) osdClockSwitch.isChecked = osdClock
        val rotationIndex = if (autoRotate) 0 else rotation / 90 + 1
        selectChip(previewRotationRow, rotationIndex)
        selectChip(encodingRotationRow, rotationIndex)
        selectChip(clockFormatRow, osdClockFormat)
        selectChip(clockPosRow, osdClockPos)
        selectChip(textPosRow, osdTextPos)
        selectChip(sizeRow, osdSize)
        if (!osdTextField.hasFocus() && osdTextField.text.toString() != osdText) {
            osdTextField.setText(osdText)
        }
        syncingUi = false
        syncHub()
    }

    private fun syncHub() {
        val preset = presets.firstOrNull { it.width == videoWidth && it.height == videoHeight }
        val label = preset?.label ?: "${videoWidth}×${videoHeight}"
        hubSummaryEncoding.text = "$label · ${videoFps}fps · 旋转${rotation}°"
        val osdParts = mutableListOf<String>()
        if (osdClock) osdParts += "墙钟"
        if (osdText.isNotBlank()) osdParts += "文字水印"
        hubSummaryOsd.text = if (!osdEnabled) "关" else osdParts.joinToString(" · ").ifEmpty { "开" }
        hubSummaryAudio.text = if (audio) "开" else "关"
        hubSummaryNetwork.text = if (Auth.enabled) "已启用 · ${Auth.username}" else "未启用"
        hubSummaryDevice.text = "常亮 + 变暗"
        hubSummaryHardware.text = "检测报告"
        hubSummaryAbout.text = Build.MODEL
    }

    private fun buildHardwareReport(): String {
        val out = Capabilities.outputSize(videoWidth, videoHeight, rotation)
        val sb = StringBuilder()
        sb.append("当前摄像头：").append(if (front) "前置" else "后置").append('\n')
        sb.append("输出管线：").append(if (needsGl()) "OpenGL（旋转/镜像/OSD）" else "直连零拷贝（Camera→编码器）").append('\n')
        sb.append("输出方向：").append(rotation).append("° · 镜像：").append(if (mirror) "开" else "关").append('\n')
        sb.append("当前输出：").append(out.width).append('×').append(out.height)
            .append(" · ").append(videoFps).append("fps\n")
        sb.append("当前码率：").append(String.format(Locale.US, "%.1f Mbps", videoBitrate / 1_000_000.0)).append('\n')
        sb.append("码率建议：").append(
            String.format(Locale.US, "%.1f Mbps", Capabilities.recommendedBitrate(videoWidth, videoHeight, videoFps) / 1_000_000.0)
        ).append('\n')
        sb.append("\n可用分辨率：\n")
        if (presets.isEmpty()) {
            sb.append("不可用\n")
        } else {
            presets.forEach { p ->
                val effective = Capabilities.outputSize(p.width, p.height, rotation)
                sb.append("· ").append(p.label)
                    .append(" · 采集 ").append(p.width).append('×').append(p.height)
                    .append(" · 帧率 ").append(p.fpsOptions.joinToString("/")).append("fps")
                    .append(" · 输出 ").append(effective.width).append('×').append(effective.height)
                    .append('\n')
            }
        }
        sb.append("\n设备：").append(Build.MODEL).append('\n')
        sb.append("Android：").append(Build.VERSION.RELEASE)
        return sb.toString()
    }

    private fun buildAboutReport(): String {
        val version = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        } catch (e: Exception) {
            "1.0"
        }
        val appName = try {
            packageManager.getApplicationLabel(applicationInfo).toString()
        } catch (e: Exception) {
            "PhoneCam"
        }
        return "应用：$appName\n版本：$version\n设备：${Build.MODEL}\nAndroid：${Build.VERSION.RELEASE}"
    }

    private fun previewActive(): Boolean = selectedTab == TAB_PREVIEW && streaming && resumed

    private fun refreshPreviewLoop() {
        val active = previewActive()
        if (active && !previewPolling) {
            previewPolling = true
            previewGen++
            ensurePreviewThread()
            previewPlaceholder.text = "加载中…"
            previewPlaceholder.visibility = View.VISIBLE
            previewHandler?.post { pollPreview(previewGen) }
        } else if (!active && previewPolling) {
            previewPolling = false
            previewGen++
            previewHandler?.removeCallbacksAndMessages(null)
        }
        if (!streaming) {
            previewImage.setImageDrawable(null)
            previewPlaceholder.text = "推流已停止"
            previewPlaceholder.visibility = View.VISIBLE
        }
        if (active) updatePreviewAspect()
    }

    private fun restartPreview() {
        if (!previewPolling) return
        previewGen++
        previewHandler?.removeCallbacksAndMessages(null)
        previewPlaceholder.text = "加载中…"
        previewPlaceholder.visibility = View.VISIBLE
        val gen = previewGen
        previewHandler?.post { pollPreview(gen) }
    }

    private fun ensurePreviewThread() {
        if (previewThread == null) {
            val thread = HandlerThread("preview")
            thread.start()
            previewThread = thread
            previewHandler = Handler(thread.looper)
        }
    }

    private fun pollPreview(gen: Int) {
        if (gen != previewGen) return
        val jpeg = StreamService.snapshotCurrent()
        val bitmap = jpeg?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        mainHandler.post {
            if (gen != previewGen || !previewActive()) return@post
            if (bitmap != null) {
                previewImage.setImageBitmap(bitmap)
                previewPlaceholder.visibility = View.GONE
            } else {
                previewPlaceholder.text = "加载中…"
                previewPlaceholder.visibility = View.VISIBLE
            }
            previewHandler?.removeCallbacksAndMessages(null)
            previewHandler?.postDelayed({ pollPreview(gen) }, 1000)
        }
    }

    private fun updatePreviewAspect() {
        val out = Capabilities.outputSize(videoWidth, videoHeight, autoTarget())
        previewFrame.post {
            val width = previewFrame.width
            if (width > 0 && out.width > 0) {
                val fullHeight = width * out.height / out.width
                val maxHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt()
                val height = minOf(fullHeight, maxHeight)
                val lp = previewFrame.layoutParams
                if (lp.height != height) {
                    lp.height = height
                    previewFrame.layoutParams = lp
                }
            }
        }
    }

    private fun notice(message: String) {
        noticeText.text = message
        noticeText.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        if (message.isNotEmpty() && selectedTab != TAB_HOME) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setBrightness(value: Float) {
        window.attributes = window.attributes.apply { screenBrightness = value }
    }

    private fun resetDim() {
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        window.decorView.removeCallbacks(dimRunnable)
        window.decorView.postDelayed(dimRunnable, 10_000)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        resetDim()
        return super.dispatchTouchEvent(ev)
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 1
        const val TAB_HOME = 0
        const val TAB_PREVIEW = 1
        const val TAB_SETTINGS = 2
        const val PAGE_HUB = -1
        const val PAGE_ENCODING = 0
        const val PAGE_OSD = 1
        const val PAGE_AUDIO = 2
        const val PAGE_NETWORK = 3
        const val PAGE_DEVICE = 4
        const val PAGE_HARDWARE = 5
        const val PAGE_ABOUT = 6
    }
}
