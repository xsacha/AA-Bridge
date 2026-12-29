package dev.caraalink.video

import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

internal object XvidNative {
    init {
        System.loadLibrary("xvidenc")
    }

    @JvmStatic
    external fun nativeCreate(width: Int, height: Int, fps: Int, bitRate: Int): Long

    @JvmStatic
    external fun nativeEncodeRgba(
        handle: Long,
        rgba: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        forceKey: Boolean,
        outBuf: ByteArray,
        outFlags: IntArray,
    ): Int

    @JvmStatic
    external fun nativeDestroy(handle: Long)
}

/**
 * Software MPEG-4 Part 2 (Simple Profile @ L5) fallback encoder powered by XviD 1.3.7.
 * Used automatically on phones without a hardware `video/mp4v-es` encoder capable of
 * the car's resolution (e.g., MediaTek/AOSP devices where `c2.android.mpeg4.encoder` is
 * capped at 176x144).
 */
class XvidMpeg4Encoder(
    override val width: Int,
    override val height: Int,
    private val fps: Int,
    private val bitRate: Int,
    private val onFrame: (data: ByteArray, isConfig: Boolean, isKey: Boolean) -> Unit,
    private val log: (String) -> Unit,
) : VideoEncoder {

    private val thread = HandlerThread("XvidMpeg4Encoder", Process.THREAD_PRIORITY_DISPLAY).also { it.start() }
    private val handler = Handler(thread.looper)
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)

    override val inputSurface: Surface
        get() = reader.surface

    private val nativeLock = Any()
    private var handle: Long = 0L

    @Volatile
    private var released = false

    private val keyRequested = AtomicBoolean(true)
    private val encodedFirst = AtomicBoolean(false)
    private var hasLastFrame = false
    private val packedStride = width * 4
    private val lastRgba: ByteBuffer = ByteBuffer.allocateDirect(packedStride * height)
    private val outBuf = ByteArray(maxOf(width * height, 512 * 1024))
    private val outFlags = IntArray(1)
    private val minIntervalMs = 1000L / fps.coerceIn(1, 60)
    private var lastEncodeAtMs = 0L
    private var deferredScheduled = false

    private val deferredEncode = Runnable {
        deferredScheduled = false
        if (released || !hasLastFrame) return@Runnable
        encodeBuffer(lastRgba, packedStride, 4, forceKey = keyRequested.compareAndSet(true, false) || !encodedFirst.get())
    }

    override fun start() {
        synchronized(nativeLock) {
            if (released) return
            handle = XvidNative.nativeCreate(width, height, fps.coerceIn(1, 60), bitRate)
            if (handle == 0L) {
                throw IllegalStateException("XvidNative.nativeCreate failed for ${width}x$height")
            }
        }
        reader.setOnImageAvailableListener({ ir ->
            val img = try {
                ir.acquireLatestImage()
            } catch (_: IllegalStateException) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                handleImage(img)
            } finally {
                img.close()
            }
        }, handler)
        log("encoder started: xvid-sw video/mp4v-es ${width}x$height ${fps}fps ${bitRate}bps")
    }

    private fun handleImage(img: Image) {
        if (released) return
        val plane = img.planes.getOrNull(0) ?: return
        val buf = plane.buffer ?: return
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        copyToLastRgba(buf, rowStride, pixelStride)
        hasLastFrame = true

        val forceKey = keyRequested.compareAndSet(true, false) || !encodedFirst.get()
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastEncodeAtMs
        if (!forceKey && lastEncodeAtMs != 0L && elapsed < minIntervalMs) {
            if (!deferredScheduled) {
                deferredScheduled = true
                handler.postDelayed(deferredEncode, (minIntervalMs - elapsed).coerceAtLeast(1L))
            }
            return
        }
        if (deferredScheduled) {
            handler.removeCallbacks(deferredEncode)
            deferredScheduled = false
        }
        encodeBuffer(lastRgba, packedStride, 4, forceKey)
    }

    private fun copyToLastRgba(src: ByteBuffer, rowStride: Int, pixelStride: Int) {
        val dup = src.duplicate()
        lastRgba.clear()
        if (rowStride == packedStride && pixelStride == 4 && dup.remaining() >= packedStride * height) {
            dup.limit(dup.position() + packedStride * height)
            lastRgba.put(dup)
            lastRgba.flip()
            return
        }
        val rowBytes = ByteArray(packedStride)
        for (row in 0 until height) {
            val rowStart = row * rowStride
            dup.position(rowStart)
            if (pixelStride == 4) {
                dup.get(rowBytes, 0, packedStride)
            } else {
                for (col in 0 until width) {
                    val idx = rowStart + col * pixelStride
                    val dst = col * 4
                    rowBytes[dst] = dup.get(idx)
                    rowBytes[dst + 1] = dup.get(idx + 1)
                    rowBytes[dst + 2] = dup.get(idx + 2)
                    rowBytes[dst + 3] = dup.get(idx + 3)
                }
            }
            lastRgba.put(rowBytes)
        }
        lastRgba.flip()
    }

    private fun encodeBuffer(rgba: ByteBuffer, rowStride: Int, pixelStride: Int, forceKey: Boolean) {
        if (released) return
        val written: Int
        val isKey: Boolean
        synchronized(nativeLock) {
            if (released || handle == 0L) return
            rgba.rewind()
            written = XvidNative.nativeEncodeRgba(handle, rgba, rowStride, pixelStride, forceKey, outBuf, outFlags)
            isKey = outFlags[0] != 0
        }
        if (written < 0) {
            log("xvid encode failed: $written")
            return
        }
        if (written == 0) return
        lastEncodeAtMs = SystemClock.elapsedRealtime()
        encodedFirst.set(true)
        onFrame(outBuf.copyOf(written), false, isKey)
    }

    override fun requestKeyFrame() {
        if (released) return
        keyRequested.set(true)
        handler.post {
            if (released || !hasLastFrame) return@post
            if (keyRequested.compareAndSet(true, false)) {
                if (deferredScheduled) {
                    handler.removeCallbacks(deferredEncode)
                    deferredScheduled = false
                }
                encodeBuffer(lastRgba, packedStride, 4, forceKey = true)
            }
        }
    }

    override fun release() {
        if (released) return
        released = true
        handler.removeCallbacksAndMessages(null)
        runCatching { reader.setOnImageAvailableListener(null, null) }
        synchronized(nativeLock) {
            if (handle != 0L) {
                runCatching { XvidNative.nativeDestroy(handle) }
                handle = 0L
            }
        }
        runCatching { reader.close() }
        thread.quitSafely()
    }
}
