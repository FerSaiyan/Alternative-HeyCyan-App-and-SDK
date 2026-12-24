package com.fersaiyan.cyanbridge.hil

import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidLiveVideoCapture
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidTestHooks
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidVideoMode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Glasses video for local vision must not keep a file handle per frame: past 1024 open ones LibVLC cannot open a stream
 * any more, and a Walking Aid session lasts 15 minutes. The plain tests use only Android's own classes, so a failure
 * there is the device's (the API 37 emulator, 2026-12-22), not this app's.
 */
@RunWith(AndroidJUnit4::class)
class GlassesVideoHandlesTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @After fun tearDown() = WalkingAidTestHooks.reset()

    @Test fun plainImageReaderKeepsNoHandlePerFrame() = plain("plain software", gpu = false)

    @Test fun plainImageReaderWithGpuDrawingKeepsNoHandlePerFrame() = plain("plain gpu", gpu = true)

    private fun plain(name: String, gpu: Boolean) {
        val thread = HandlerThread("handles").apply { start() }
        val reader = ImageReader.newInstance(640, 480, if (gpu) PixelFormat.RGBA_8888 else PixelFormat.RGBX_8888, 3)
        val seen = AtomicInteger()
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.use { it.planes[0].buffer.get(0); seen.incrementAndGet() } }, Handler(thread.looper))
        val before = syncHandles()
        repeat(FRAMES) {
            val canvas = if (gpu) reader.surface.lockHardwareCanvas() else reader.surface.lockCanvas(null)
            canvas.drawColor(if (it % 2 == 0) Color.RED else Color.BLUE)
            reader.surface.unlockCanvasAndPost(canvas)
            SystemClock.sleep(10)
        }
        report(name, before, seen.get())
        reader.close(); thread.quitSafely()
    }

    @Test fun glassesVideoKeepsNoHandlePerFrame() = runBlocking {
        val clip = File(context.cacheDir, "handles.mp4")
        instrumentation.context.assets.open("walkingaid/eyevue-scenes.mp4").use { i -> clip.outputStream().use { i.copyTo(it) } }
        WalkingAidTestHooks.videoPath = clip.absolutePath
        val frames = AtomicInteger()
        var picture: Pair<Int, Int>? = null
        val startedAt = SystemClock.elapsedRealtime()
        val before = syncHandles()
        while (frames.get() < 60) {
            val had = frames.get()
            withTimeoutOrNull(30_000) {
                runCatching { WalkingAidLiveVideoCapture(context, LiveVideoUser.WALKING_AID).collect(WalkingAidVideoMode.EYEVUE_VIDEO) {
                        val bitmap = it.bitmap
                        if (frames.incrementAndGet() == 20) picture = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2) to spread(bitmap)
                        bitmap.recycle()
                    } }
            }
            assertTrue("the clip gave no frames", frames.get() > had)
        }
        Log.i("GlassesVideoHandles", "centre pixel ${Integer.toHexString(picture!!.first)} brightness spread ${picture!!.second}, ${frames.get()} frames in ${SystemClock.elapsedRealtime() - startedAt} ms")
        assertTrue("the picture is blank", picture!!.second > 60)
        report("glasses", before, frames.get())
    }

    /** Brightest minus darkest of a grid of pixels. */
    private fun spread(bitmap: android.graphics.Bitmap): Int {
        val levels = (1..15).flatMap { x -> (1..15).map { y -> Color.green(bitmap.getPixel(bitmap.width * x / 16, bitmap.height * y / 16)) } }
        return levels.max() - levels.min()
    }

    private fun report(name: String, before: Int, frames: Int) {
        val now = syncHandles()
        Log.i("GlassesVideoHandles", "$name ${Build.MANUFACTURER} ${Build.MODEL} API ${Build.VERSION.SDK_INT}: frames=$frames sync handles $before -> $now")
        assertTrue("$name: ${now - before} handles kept after $frames frames", now - before < frames / 4)
    }

    private fun syncHandles(): Int = File("/proc/self/fd").listFiles().orEmpty()
        .count { runCatching { Os.readlink(it.path) }.getOrDefault("").contains("sync_file") }

    private companion object { const val FRAMES = 300 }
}
