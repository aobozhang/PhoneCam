package com.aobo.phonecam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

class StreamService : Service() {
    private var camera: CameraSource? = null
    private var gl: GlRenderer? = null
    private var encoder: H264Encoder? = null
    private var audio: AudioSource? = null
    private val hub = StreamHub()
    private var server: RtspServer? = null
    private var pipelineRunning = false
    private var onvif: OnvifServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var frontCamera = false
    private var audioRequested = false
    private var streaming = false
    private var videoWidth = 1280
    private var videoHeight = 720
    private var videoFps = 15
    private var videoBitrate = 2_000_000
    private var rotation = 0
    private var mirror = false
    private var useGl = false
    private val handler = Handler(Looper.getMainLooper())

    private val restartRunnable = Runnable {
        if (!streaming) return@Runnable
        stopPipeline()
        if ((getSystemService(POWER_SERVICE) as PowerManager).isInteractive) {
            startPipeline(frontCamera, audioRequested && hasAudioPermission())
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    handler.removeCallbacks(restartRunnable)
                    stopPipeline()
                }
                Intent.ACTION_SCREEN_ON -> if (streaming && !pipelineRunning) {
                    handler.removeCallbacks(restartRunnable)
                    handler.postDelayed(restartRunnable, 300)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()

        val prefs = getSharedPreferences("auth", MODE_PRIVATE)
        Auth.username = prefs.getString("user", "") ?: ""
        Auth.password = prefs.getString("pass", "") ?: ""
        current = this

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneCam:stream").apply { acquire() }
        @Suppress("DEPRECATION")
        screenWakeLock = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "PhoneCam:screen",
        ).apply { acquire() }
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhoneCam:wifi").apply { acquire() }
        multicastLock = wifi.createMulticastLock("PhoneCam:mcast").apply { acquire() }

        onvif = OnvifServer(ONVIF_PORT, RTSP_PORT, { camera }, { audio != null }, { takeSnapshot() }).also { it.start() }
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        streaming = true
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val front = intent?.getBooleanExtra(EXTRA_FRONT, frontCamera) ?: frontCamera
        val wantAudio = intent?.getBooleanExtra(EXTRA_AUDIO, audioRequested) ?: audioRequested
        val reqWidth = intent?.getIntExtra(EXTRA_WIDTH, prefs.getInt("width", videoWidth)) ?: videoWidth
        val reqHeight = intent?.getIntExtra(EXTRA_HEIGHT, prefs.getInt("height", videoHeight)) ?: videoHeight
        val reqFps = intent?.getIntExtra(EXTRA_FPS, prefs.getInt("fps", videoFps)) ?: videoFps
        val reqBitrate = intent?.getIntExtra(EXTRA_BITRATE, prefs.getInt("bitrate", videoBitrate)) ?: videoBitrate
        val reqRotation = ((intent?.getIntExtra(EXTRA_ROTATION, prefs.getInt("rotation", 0)) ?: 0) % 360 + 360) % 360
        val reqMirror = intent?.getBooleanExtra(EXTRA_MIRROR, prefs.getBoolean("mirror", false)) ?: false
        Osd.load(prefs)

        var width = reqWidth
        var height = reqHeight
        var fps = reqFps
        var bitrate = reqBitrate
        var rot = if (reqRotation == 90 || reqRotation == 180 || reqRotation == 270) reqRotation else 0
        val reqGl = Capabilities.needsGl(rot, reqMirror, Osd.hasContent())
        val presets = Capabilities.presets(this, front, rot, reqGl)
        Log.i(TAG, "presets(front=$front): " + presets.joinToString { "${it.width}x${it.height}[${it.fpsOptions.joinToString()}]" })
        val valid = presets.any { it.width == width && it.height == height && fps in it.fpsOptions }
        if (!valid) {
            val fallback = presets.firstOrNull { it.width == 1280 && it.height == 720 } ?: presets.firstOrNull()
            if (fallback != null) {
                width = fallback.width
                height = fallback.height
                fps = fallback.fpsOptions.last()
                bitrate = Capabilities.recommendedBitrate(width, height, fps)
            } else {
                width = 1280
                height = 720
                fps = 15
                bitrate = 2_000_000
            }
            Log.w(TAG, "unsupported config ${reqWidth}x${reqHeight}@${reqFps}, fallback to ${width}x${height}@$fps")
        }
        if (bitrate <= 0) bitrate = Capabilities.recommendedBitrate(width, height, fps)
        bitrate = bitrate.coerceIn(100_000, 50_000_000)

        val audioAllowed = wantAudio && hasAudioPermission()
        if (wantAudio && !audioAllowed) Log.w(TAG, "audio requested but RECORD_AUDIO not granted")

        val out = Capabilities.outputSize(width, height, rot)
        val changed = !pipelineRunning || front != frontCamera || wantAudio != audioRequested ||
            width != videoWidth || height != videoHeight || fps != videoFps || bitrate != videoBitrate ||
            rot != rotation || reqMirror != mirror || reqGl != useGl
        frontCamera = front
        audioRequested = wantAudio
        videoWidth = width
        videoHeight = height
        videoFps = fps
        videoBitrate = bitrate
        rotation = rot
        mirror = reqMirror
        useGl = reqGl
        StreamConfig.width = out.width
        StreamConfig.height = out.height
        StreamConfig.fps = fps
        StreamConfig.bitrate = bitrate
        StreamConfig.rotation = rot
        StreamConfig.mirror = reqMirror

        startForegroundCompat(audioAllowed)
        if (changed) {
            // Coalesce rapid setting changes so the camera HAL never sees back-to-back sessions.
            handler.removeCallbacks(restartRunnable)
            handler.postDelayed(restartRunnable, 300)
        }
        return START_STICKY
    }

    private fun hasAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startPipeline(front: Boolean, withAudio: Boolean) {
        try {
            hub.audioEnabled = withAudio
            val out = Capabilities.outputSize(videoWidth, videoHeight, rotation)
            val enc = H264Encoder(hub, out.width, out.height, videoFps, videoBitrate)
            enc.start()
            encoder = enc
            val cameraInput = if (useGl) {
                val renderer = GlRenderer(
                    enc.inputSurface, videoWidth, videoHeight, out.width, out.height,
                    rotation, mirror, CameraSource.sensorOrientation(this, front),
                )
                renderer.start()
                gl = renderer
                renderer.cameraSurface ?: throw IllegalStateException("GL renderer unavailable")
            } else {
                enc.inputSurface
            }
            camera = CameraSource(this, cameraInput, videoWidth, videoHeight, videoFps, front).also { it.start() }
            if (withAudio) {
                try {
                    audio = AudioSource(hub).also { it.start() }
                } catch (e: Exception) {
                    Log.e(TAG, "audio start failed", e)
                    audio = null
                }
            }
            hub.audioEnabled = audio != null
            if (server == null) server = RtspServer(hub, RTSP_PORT).also { it.start() }
            pipelineRunning = true
            Log.i(TAG, "streaming on port $RTSP_PORT, front=$front, audio=${audio != null}, pipeline=${if (useGl) "gl" else "direct"}, capture=${videoWidth}x$videoHeight out=${out.width}x${out.height} rot=$rotation mirror=$mirror @ $videoFps, ${videoBitrate / 1000}kbps osd=${Osd.hasContent()}")
        } catch (e: Exception) {
            Log.e(TAG, "pipeline start failed", e)
            stopPipeline()
            stopSelf()
        }
    }

    private fun stopPipeline() {
        pipelineRunning = false
        runCatching { audio?.stop() }
        runCatching { camera?.stop() }
        runCatching { gl?.stop() }
        runCatching { encoder?.stop() }
        hub.reset()
        audio = null
        camera = null
        gl = null
        encoder = null
    }

    override fun onDestroy() {
        streaming = false
        if (current === this) current = null
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenReceiver) }
        stopPipeline()
        runCatching { server?.stop() }
        server = null
        runCatching { onvif?.stop() }
        onvif = null
        releaseLock(wakeLock)
        releaseLock(screenWakeLock)
        releaseLock(wifiLock)
        releaseLock(multicastLock)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Fresh JPEG snapshot with current rotation/mirror/OSD applied, for the in-app preview. */
    fun takeSnapshot(rotOverride: Int? = null): ByteArray? {
        val jpeg = camera?.snapshot(2000) ?: return null
        return Snapshot.transform(jpeg, rotOverride ?: rotation, mirror)
    }

    private fun releaseLock(lock: Any?) {
        when (lock) {
            is PowerManager.WakeLock -> runCatching { if (lock.isHeld) lock.release() }
            is WifiManager.WifiLock -> runCatching { if (lock.isHeld) lock.release() }
            is WifiManager.MulticastLock -> runCatching { if (lock.isHeld) lock.release() }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Streaming", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("PhoneCam streaming")
            .setContentText(
                "RTSP :$RTSP_PORT · ${videoWidth}×${videoHeight}@${videoFps}" +
                    if (audioRequested) " + audio" else "",
            )
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat(withMic: Boolean) {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (withMic) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "PhoneCam"
        private const val CHANNEL_ID = "stream"
        private const val NOTIFICATION_ID = 1
        const val EXTRA_FRONT = "front"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_ROTATION = "rotation"
        const val EXTRA_MIRROR = "mirror"
        const val RTSP_PORT = 8554
        const val ONVIF_PORT = 8000

        @Volatile
        private var current: StreamService? = null

        @Volatile
        var previewRotation: Int = -1

        fun snapshotCurrent(): ByteArray? = current?.takeSnapshot(
            if (previewRotation >= 0) previewRotation else null,
        )
    }
}
