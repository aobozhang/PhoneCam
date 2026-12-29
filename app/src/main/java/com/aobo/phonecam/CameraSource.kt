package com.aobo.phonecam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Camera2 repeating capture straight into the encoder input Surface (zero-copy). */
class CameraSource(
    private val context: Context,
    private val surface: Surface,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val preferFront: Boolean = false,
) {
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private val imageReader = Capabilities.snapshotSize(width, height).let {
        ImageReader.newInstance(it.width, it.height, ImageFormat.JPEG, 2)
    }
    private val snapshotLock = java.lang.Object()
    private var lastJpeg: ByteArray? = null
    private var lastJpegTime = 0L

    init {
        imageReader.setOnImageAvailableListener({ reader ->
            val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                synchronized(snapshotLock) {
                    lastJpeg = bytes
                    lastJpegTime = System.currentTimeMillis()
                    snapshotLock.notifyAll()
                }
            } finally {
                image.close()
            }
        }, handler)
    }

    /** Captures a fresh JPEG; falls back to the last one on timeout. */
    fun snapshot(timeoutMs: Long): ByteArray? {
        val requestTime = System.currentTimeMillis()
        handler.post {
            val camera = device ?: return@post
            val s = session ?: return@post
            try {
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                request.addTarget(imageReader.surface)
                request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                request.set(CaptureRequest.JPEG_ORIENTATION, 0)
                s.capture(request.build(), null, handler)
            } catch (e: Exception) {
                Log.e(TAG, "snapshot capture failed", e)
            }
        }
        synchronized(snapshotLock) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (lastJpegTime < requestTime && System.currentTimeMillis() < deadline) {
                snapshotLock.wait((deadline - System.currentTimeMillis()).coerceAtLeast(1))
            }
            return lastJpeg
        }
    }

    @Volatile
    private var running = false
    private var retries = 0
    private val closed = CountDownLatch(1)

    fun start() {
        running = true
        handler.post { open() }
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        if (!running) return
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            // Let the camera HAL finish tearing down the previous session before reopening.
            if (retries == 0) Thread.sleep(300)
            if (!running) return
            var ids = manager.cameraIdList
            var attempts = 0
            while (ids.isEmpty() && attempts < 3 && running) {
                Thread.sleep(400)
                ids = manager.cameraIdList
                attempts++
            }
            if (ids.isEmpty()) {
                Log.e(TAG, "no camera devices")
                return
            }
            val facing = if (preferFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = ids.firstOrNull { cameraId ->
                manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING) == facing
            } ?: ids.first()
            val characteristics = manager.getCameraCharacteristics(id)
            val fpsRange = pickFpsRange(
                characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray(),
                fps,
            )
            val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!running) {
                        camera.close()
                        return
                    }
                    device = camera
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    request.addTarget(surface)
                    request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    request.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    if (fpsRange != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                    if (afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                        request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    }
                    camera.createCaptureSession(
                        listOf(surface, imageReader.surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (!running) {
                                    s.close()
                                    return
                                }
                                session = s
                                retries = 0
                                try {
                                    s.setRepeatingRequest(request.build(), null, handler)
                                    Log.i(TAG, "camera $id streaming, fpsRange=$fpsRange")
                                } catch (e: Exception) {
                                    Log.e(TAG, "setRepeatingRequest failed", e)
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                Log.e(TAG, "capture session configure failed")
                            }
                        },
                        handler,
                    )
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "camera disconnected")
                    camera.close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "camera error $error")
                    camera.close()
                    if (running && retries < 3) {
                        retries++
                        handler.postDelayed({ if (running) open() }, 1000)
                    }
                }
            }, handler)
        } catch (e: Exception) {
            Log.e(TAG, "camera open failed", e)
        }
    }

    private fun pickFpsRange(available: Array<Range<Int>>, target: Int): Range<Int>? {
        return available.firstOrNull { it.lower == target && it.upper == target }
            ?: available.filter { it.lower <= target && it.upper >= target }.maxByOrNull { it.upper }
            ?: available.firstOrNull()
    }

    fun stop() {
        if (!running) return
        running = false
        handler.post {
            runCatching { session?.close() }
            runCatching { device?.close() }
            thread.quitSafely()
            closed.countDown()
        }
        closed.await(1, TimeUnit.SECONDS)
    }

    companion object {
        private const val TAG = "PhoneCam"

        fun sensorOrientation(context: Context, preferFront: Boolean): Int {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val facing = if (preferFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val ids = manager.cameraIdList
            val id = ids.firstOrNull { cameraId ->
                manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING) == facing
            } ?: ids.firstOrNull() ?: return 0
            return manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        }
    }
}
