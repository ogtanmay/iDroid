// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Foreground Android endpoint for guest Camera2 capture streams.
 * Reuses the preview stream on iDroid Air low-RAM profiles (including 2 GB RAM) to avoid HAL LMK spikes.
 */
class CameraLink(
    private val activity: Activity,
    private val onRequestPermission: (() -> Unit)? = null
) : Closeable {

    private class Client(
        val socket: LocalSocket,
        val front: Boolean,
        val wide: Boolean
    )

    private val thread = HandlerThread("camera-frames").apply { start() }
    private val handler = Handler(thread.looper)
    private val socketThread = HandlerThread("camera-socket").apply { start() }
    private val sender = Handler(socketThread.looper)
    private val path = File(activity.filesDir, "camera.sock")
    private val bound: LocalSocket
    private val listener: LocalServerSocket

    @Volatile
    private var current: Client? = null

    @Volatile
    private var closed = false
    private var activeClient: Client? = null
    private var camera: CameraDevice? = null
    private var reader: ImageReader? = null
    private var stillReader: ImageReader? = null
    private var session: CameraCaptureSession? = null
    private var cameraRotation: Int? = null
    private var zoomRatio: Float? = null
    private var previewShot = false
    private var copyRotation = 0

    init {
        path.delete()
        bound = LocalSocket(LocalSocket.SOCKET_STREAM)
        bound.bind(LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM))
        listener = LocalServerSocket(bound.fileDescriptor)
        Thread(::serve, "camera-link").start()
    }

    private fun serve() {
        while (!closed) {
            try {
                val peer = listener.accept()
                if (closed) {
                    try { peer.close() } catch (_: IOException) {}
                    break
                }
                Thread({ handleClient(peer) }, "camera-peer").start()
            } catch (e: IOException) {
                if (!closed) Log.w(TAG, "Capture listener closed", e)
            }
        }
    }

    private fun handleClient(peer: LocalSocket) {
        var client: Client? = null
        try {
            peer.use { socket ->
                if (socket.peerCredentials.uid != android.os.Process.myUid()) return
                socket.soTimeout = 5000
                val mode = socket.inputStream.read()
                if (mode !in 5..7) return
                socket.soTimeout = 0
                client = Client(socket, mode == 7, mode == 6)
                var previous: Client?
                synchronized(this) {
                    if (closed) return
                    previous = current
                    current = client
                }
                if (previous != null) disconnect(previous!!.socket)
                val active = client!!
                activity.runOnUiThread {
                    if (closed || current !== active) return@runOnUiThread
                    if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        handler.post { open(active) }
                    } else if (onRequestPermission != null) {
                        onRequestPermission.invoke()
                    } else {
                        activity.requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST)
                    }
                }
                while (socket.inputStream.read() == 1) {
                    handler.post { captureStill(active) }
                }
            }
        } catch (e: IOException) {
            if (!closed) Log.w(TAG, "Capture connection closed", e)
        } finally {
            client?.let { finishing ->
                val wasCurrent = synchronized(this) {
                    val same = current === finishing
                    if (same) current = null
                    same
                }
                if (wasCurrent) handler.post { releaseCameraIf(finishing) }
            }
        }
    }

    fun permissionResult(allowed: Boolean) {
        val client = current ?: return
        if (allowed) handler.post { open(client) }
        else disconnect(client.socket)
    }

    @SuppressLint("MissingPermission")
    private fun open(client: Client) {
        if (closed || current !== client) return
        releaseCamera()
        activeClient = client
        val manager = activity.getSystemService(CameraManager::class.java) ?: run {
            disconnect(client.socket)
            return
        }
        try {
            val facing = if (client.front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            for (id in manager.cameraIdList) {
                val info = manager.getCameraCharacteristics(id)
                if (info.get(CameraCharacteristics.LENS_FACING) != facing) continue
                val sizes = yuvSizes(info) ?: continue
                if (stillSize(activity, info, sizes) == null) continue
                val zoom = if (client.wide) widestZoom(info) else null
                if (client.wide && zoom == null) continue
                val mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION)
                val degrees = if (mount == null) 0 else (mount + 270) % 360
                val rotation = scalerRotation(info, degrees)
                val softwareRotation = if (rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) 0 else degrees
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (current !== client || closed) {
                            device.close()
                            return
                        }
                        camera = device
                        cameraRotation = rotation
                        zoomRatio = zoom
                        copyRotation = softwareRotation
                        startPreview(client, sizes, info)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        if (camera === device) releaseCamera() else device.close()
                        disconnect(client.socket)
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        if (camera === device) releaseCamera() else device.close()
                        disconnect(client.socket)
                    }
                }, handler)
                return
            }
        } catch (e: CameraAccessException) {
            Log.w(TAG, "Cannot open requested camera", e)
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot open requested camera", e)
        }
        disconnect(client.socket)
    }

    private fun request(template: Int, target: Surface): CaptureRequest {
        val cam = camera ?: throw IllegalStateException("Camera closed")
        val builder = cam.createCaptureRequest(template)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null) {
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
        }
        builder.addTarget(target)
        return builder.build()
    }

    private fun startPreview(client: Client, sizes: Array<Size>, info: CameraCharacteristics) {
        try {
            val out = client.socket.outputStream
            val still = stillSize(activity, info, sizes)
            var preview = previewSize(activity, sizes)
            if (preview == null) preview = still
            if (preview == null || still == null) {
                disconnect(client.socket)
                return
            }
            previewShot = false
            reader = makeReader(client, out, preview, 0)
            if (still != preview) {
                stillReader = makeReader(client, out, still, 1)
            }
            try {
                configureSession(client)
            } catch (_: IllegalArgumentException) {
                retryPreviewOnly(client)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Preview configuration failed", e)
            disconnect(client.socket)
        }
    }

    @Suppress("DEPRECATION")
    private fun configureSession(client: Client) {
        val cam = camera ?: return
        val r = reader ?: return
        val targets = mutableListOf(r.surface)
        stillReader?.let { targets += it.surface }
        val preview = request(CameraDevice.TEMPLATE_PREVIEW, r.surface)
        cam.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (current !== client || closed) {
                    configured.close()
                    return
                }
                session = configured
                try {
                    val still = stillReader ?: r
                    val swap = copyRotation == 90 || copyRotation == 270
                    val dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                    for (src in arrayOf(r, still)) {
                        dimensions.putInt(if (swap) src.height else src.width)
                        dimensions.putInt(if (swap) src.width else src.height)
                    }
                    client.socket.outputStream.write(dimensions.array())
                    configured.setRepeatingRequest(preview, null, handler)
                } catch (_: Exception) {
                    disconnect(client.socket)
                }
            }

            override fun onConfigureFailed(failed: CameraCaptureSession) {
                if (current !== client || closed) return
                try {
                    retryPreviewOnly(client)
                } catch (_: Exception) {
                    disconnect(client.socket)
                }
            }
        }, handler)
    }

    private fun retryPreviewOnly(client: Client) {
        val sr = stillReader ?: run {
            disconnect(client.socket)
            return
        }
        sr.close()
        stillReader = null
        configureSession(client)
    }

    private fun makeReader(client: Client, out: OutputStream, size: Size, tag: Int): ImageReader {
        val width = size.width
        val height = size.height
        val payload = 1 + Long.SIZE_BYTES
        val frame = ByteArray(payload + width * height * 3 / 2)
        val yuv = CameraYuv(width, height, copyRotation)
        frame[0] = tag.toByte()
        val header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        val maxImages = if (tag == 1) 2 else 3
        val images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages)
        images.setOnImageAvailableListener(object : ImageReader.OnImageAvailableListener {
            private var sending = false

            override fun onImageAvailable(source: ImageReader) {
                if (current !== client || (source !== reader && source !== stillReader)) return
                if (sending && tag == 1) return
                val img: Image? = if (tag == 1) source.acquireNextImage() else source.acquireLatestImage()
                img.use { image ->
                    if (image == null || sending) return
                    header.putLong(1, image.timestamp)
                    val planes = image.planes
                    val y = planes[0]
                    val u = planes[1]
                    val v = planes[2]
                    yuv.copy(
                        frame, payload,
                        y.buffer, y.rowStride, y.pixelStride,
                        u.buffer, u.rowStride, u.pixelStride,
                        v.buffer, v.rowStride, v.pixelStride
                    )
                    if (tag == 0) {
                        frame[0] = if (previewShot) 1 else 0
                        previewShot = false
                    }
                }
                sending = true
                sender.post {
                    try {
                        out.write(frame)
                    } catch (_: IOException) {
                        disconnect(client.socket)
                    }
                    handler.post {
                        sending = false
                        if (tag == 1) onImageAvailable(source)
                    }
                }
            }
        }, handler)
        return images
    }

    private fun captureStill(client: Client) {
        val s = session
        if (current !== client || s == null) return
        val sr = stillReader ?: run {
            previewShot = true
            return
        }
        try {
            val shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, sr.surface)
            s.capture(shot, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    disconnect(client.socket)
                }
            }, handler)
        } catch (_: Exception) {
            disconnect(client.socket)
        }
    }

    private fun releaseCameraIf(owner: Client) {
        if (activeClient === owner) releaseCamera()
    }

    private fun releaseCamera() {
        activeClient = null
        session?.close()
        session = null
        camera?.close()
        camera = null
        reader?.close()
        reader = null
        stillReader?.close()
        stillReader = null
    }

    override fun close() {
        var peer: Client?
        synchronized(this) {
            closed = true
            peer = current
            current = null
        }
        peer?.let { disconnect(it.socket) }
        try { listener.close() } catch (_: IOException) {}
        try { bound.close() } catch (_: IOException) {}
        path.delete()
        if (Thread.currentThread() === thread) {
            releaseCamera()
        } else {
            val released = CountDownLatch(1)
            if (handler.post {
                    try {
                        releaseCamera()
                    } finally {
                        released.countDown()
                    }
                }
            ) {
                try {
                    released.await(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        thread.quitSafely()
        socketThread.quitSafely()
    }

    companion object {
        private const val TAG = "iDroidCamera"
        const val REQUEST = 71
        const val ULTRA_WIDE = "Back Ultra Wide Camera"

        private fun yuvSizes(info: CameraCharacteristics): Array<Size>? {
            val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            return map?.getOutputSizes(ImageFormat.YUV_420_888)
        }

        private fun previewSize(context: Context, sizes: Array<Size>): Size? {
            var w = 0
            var h = 0
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                val mode = display.mode
                w = mode.physicalWidth
                h = mode.physicalHeight
            }
            if (w <= 0 || h <= 0) {
                val metrics: DisplayMetrics = context.resources.displayMetrics
                w = metrics.widthPixels
                h = metrics.heightPixels
            }
            if (w <= 0 || h <= 0) {
                w = 1920
                h = 1080
            }
            return selectSize(sizes, minOf(1920, maxOf(w, h)), minOf(1080, minOf(w, h)))
        }

        private fun constrainedMemory(context: Context): Boolean {
            if (AirProfile.current(context).cameraLowMemReuse) return true
            val am = context.getSystemService(ActivityManager::class.java) ?: return false
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            return info.totalMem > 0 && info.totalMem <= 9L * 1024L * 1024L * 1024L
        }

        private fun stillSize(context: Context, info: CameraCharacteristics, sizes: Array<Size>): Size? {
            if (constrainedMemory(context)) {
                previewSize(context, sizes)?.let { return it }
                return selectSmallestSize(sizes, 4096, 3072)
            }
            val caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            if (caps != null && caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)) {
                return selectSize(sizes, 4096, 3072)
            }
            return previewSize(context, sizes)
        }

        fun selectSmallestSize(sizes: Array<Size>, maxLongSide: Int, maxShortSide: Int): Size? {
            var best: Size? = null
            var bestArea = Long.MAX_VALUE
            for (size in sizes) {
                val w = size.width
                val h = size.height
                val longSide = maxOf(w, h).toLong()
                val shortSide = minOf(w, h).toLong()
                if (((w or h) and 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue
                val area = w.toLong() * h
                if (area < bestArea) {
                    best = size
                    bestArea = area
                }
            }
            return best
        }

        fun selectSize(sizes: Array<Size>, maxLongSide: Int, maxShortSide: Int): Size? {
            var best: Size? = null
            var bestUsable = 0L
            var bestArea = Long.MAX_VALUE
            for (size in sizes) {
                val w = size.width
                val h = size.height
                val area = w.toLong() * h
                val longSide = maxOf(w, h).toLong()
                val shortSide = minOf(w, h).toLong()
                if (((w or h) and 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue
                val usable = minOf(longSide, shortSide * 4 / 3) * minOf(shortSide, longSide * 3 / 4)
                if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                    best = size
                    bestUsable = usable
                    bestArea = area
                }
            }
            return best
        }

        fun widestZoom(info: CameraCharacteristics): Float? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            val range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return null
            val lower = range.lower ?: return null
            return if (lower >= 0.95f) null else lower
        }

        @Throws(CameraAccessException::class, JSONException::class)
        fun capabilities(context: Context, noUltraWide: Boolean = false): JSONObject {
            val manager = context.getSystemService(CameraManager::class.java)
            val lenses = JSONObject()
            if (manager == null) return lenses
            for (id in manager.cameraIdList) {
                val info = manager.getCameraCharacteristics(id)
                val facing = info.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing != CameraCharacteristics.LENS_FACING_FRONT && facing != CameraCharacteristics.LENS_FACING_BACK) continue
                val name = if (facing == CameraCharacteristics.LENS_FACING_FRONT) "Front Camera" else "Back Camera"
                if (lenses.has(name)) continue
                val sizes = yuvSizes(info) ?: continue
                val still = stillSize(context, info, sizes) ?: continue
                val lens = JSONObject().apply {
                    put("width", still.width)
                    put("height", still.height)
                    val focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                    val physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    val pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    if (physical != null && pixels != null && pixels.width > 0) {
                        put("PixelSize", 1000.0 * physical.width / pixels.width)
                    }
                    if (focal != null && focal.isNotEmpty()) put("FocalLength", focal[0])
                    if (apertures != null && apertures.isNotEmpty()) put("LensFNumber", apertures[0])
                    info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)?.let { focus ->
                        put("hasAutoFocus", focus > 0f)
                    }
                }
                lenses.put(name, lens)
                val zoom = if (facing == CameraCharacteristics.LENS_FACING_BACK && !noUltraWide) widestZoom(info) else null
                if (zoom != null && !lenses.has(ULTRA_WIDE)) {
                    val focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val wide = JSONObject().apply {
                        put("width", still.width)
                        put("height", still.height)
                        if (focal != null && focal.isNotEmpty()) put("FocalLength", focal[0] * zoom)
                        widestPhysical(manager, info)?.let { ultra ->
                            val uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                            val uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                            val uPixels = ultra.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                            val uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                            if (uPhysical != null && uPixels != null && uPixels.width > 0) {
                                put("PixelSize", 1000.0 * uPhysical.width / uPixels.width)
                            }
                            if (uApertures != null && uApertures.isNotEmpty()) put("LensFNumber", uApertures[0])
                            if (uFocus != null) put("hasAutoFocus", uFocus > 0f)
                        }
                    }
                    lenses.put(ULTRA_WIDE, wide)
                }
            }
            return lenses
        }

        private fun widestPhysical(manager: CameraManager, logical: CameraCharacteristics): CameraCharacteristics? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
            val own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            var best = if (own != null && own.isNotEmpty()) own[0] else Float.MAX_VALUE
            var widest: CameraCharacteristics? = null
            for (id in logical.physicalCameraIds) {
                try {
                    val c = manager.getCameraCharacteristics(id)
                    val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    if (f != null && f.isNotEmpty() && f[0] < best) {
                        best = f[0]
                        widest = c
                    }
                } catch (_: Exception) {
                }
            }
            return widest
        }

        private fun scalerRotation(info: CameraCharacteristics, degrees: Int): Int? {
            if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
            val modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES) ?: return null
            val wanted = when (degrees) {
                90 -> CaptureRequest.SCALER_ROTATE_AND_CROP_90
                180 -> CaptureRequest.SCALER_ROTATE_AND_CROP_180
                else -> CaptureRequest.SCALER_ROTATE_AND_CROP_270
            }
            return if (modes.contains(wanted)) wanted else CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
        }

        private fun disconnect(peer: LocalSocket) {
            try { peer.shutdownInput() } catch (_: IOException) {}
            try { peer.shutdownOutput() } catch (_: IOException) {}
        }
    }
}
