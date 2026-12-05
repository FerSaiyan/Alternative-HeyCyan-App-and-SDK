package com.fersaiyan.cyanbridge.devices.metarayban

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.types.StreamError
import com.meta.wearable.dat.camera.types.StreamState as DatStreamState
import com.meta.wearable.dat.display.Display
import com.meta.wearable.dat.display.types.DisplayState
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the real manager observers with controlled DAT flows, without glasses. */
@RunWith(AndroidJUnit4::class)
class MetaDatLifecycleTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val manager get() = MetaRaybanManager.getInstance(ApplicationProvider.getApplicationContext())
    private val states = MutableStateFlow(DatStreamState.STOPPED)
    private var streamStops = 0

    @After
    fun tearDown() {
        instrumentation.runOnMainSync { manager.destroy() }
    }

    @Test
    fun streamIgnoresInitialStoppedButClosesAfterStreaming() {
        val stream = fakeStream()
        instrumentation.runOnMainSync {
            manager.setField("stream", stream)
            manager.observeStream(stream) {}
            assertEquals(0, streamStops)
            states.value = DatStreamState.STARTING
            states.value = DatStreamState.STREAMING
            assertTrue(manager.isStreaming.value)
            states.value = DatStreamState.STOPPED
            assertEquals(1, streamStops)
            assertFalse(manager.isStreaming.value)
        }
    }

    /**
     * DAT 1.1.0 reports glasses that pause the stream (folded or taken off, hot, low battery, power limit) as stream
     * errors, and a pause may resume; only a terminal error such as a camera permission denial closes the camera.
     */
    @Test
    fun pausesAndRecoverableErrorsKeepTheCameraButPermissionDenialClosesIt() {
        val errors = MutableSharedFlow<StreamError>(extraBufferCapacity = 1)
        val stream = fakeStream(errors)
        var cameraStops = 0
        val camera = proxy<Camera> { name -> if (name == "stop") cameraStops++; if (name == "getStream") stream else null }
        val failures = mutableListOf<String>()
        instrumentation.runOnMainSync {
            manager.setField("camera", camera)
            manager.setField("stream", stream)
            manager.observeStream(stream) { failures += it }
            states.value = DatStreamState.STREAMING
        }
        listOf(
            StreamError.STREAM_ERROR, StreamError.HINGE_CLOSED, StreamError.THERMAL_HOT, StreamError.BATTERY_LOW,
            StreamError.PEAK_POWER_LIMIT,
        ).forEach { error ->
            instrumentation.runOnMainSync { errors.tryEmit(error) }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync { assertEquals("$error", listOf(0, 0, 0), listOf(streamStops, cameraStops, failures.size)) }
        }
        instrumentation.runOnMainSync {
            states.value = DatStreamState.PAUSED
            assertFalse(manager.isStreaming.value)
            states.value = DatStreamState.STREAMING
            assertTrue("A paused stream resumes", manager.isStreaming.value)
            errors.tryEmit(StreamError.PERMISSIONS_DENIED)
        }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            assertFalse(manager.isStreaming.value)
            assertEquals(listOf(1, 1, 1), listOf(streamStops, cameraStops, failures.size))
        }
    }

    @Test
    fun closedBeforeCameraReadyCompletesWithAnErrorRatherThanHanging() {
        var failure: String? = null
        val stream = fakeStream()
        instrumentation.runOnMainSync {
            manager.setField("stream", stream)
            manager.setField("streamStartedHandler", { throw AssertionError("Closed camera must not report success") })
            manager.observeStream(stream) { failure = it }
            states.value = DatStreamState.STARTING
            states.value = DatStreamState.CLOSED
            assertTrue(failure.orEmpty().contains("closed before becoming ready"))
        }
    }

    @Test
    fun displayIgnoresInitialStoppedButClosesAfterStarting() {
        val displayStates = MutableStateFlow(DisplayState.STOPPED)
        var stopCalls = 0
        val display = proxy<Display> { name -> if (name == "stop") stopCalls++; if (name == "getState") displayStates else null }
        instrumentation.runOnMainSync {
            manager.setField("display", display)
            MetaRaybanManager::class.java.getDeclaredMethod("observeDisplay", Display::class.java)
                .apply { isAccessible = true }.invoke(manager, display)
            assertEquals(0, stopCalls)
            displayStates.value = DisplayState.STARTING
            displayStates.value = DisplayState.STARTED
            assertTrue(manager.isDisplayActive.value)
            displayStates.value = DisplayState.STOPPED
            assertEquals(1, stopCalls)
            assertFalse(manager.isDisplayActive.value)
        }
    }

    private fun fakeStream(errors: Flow<StreamError> = emptyFlow()): Stream = proxy { name ->
        when (name) {
            "getState" -> states
            "getErrorStream" -> errors
            "getVideoStream", "getAudioStream" -> emptyFlow<Any>()
            "stop" -> { streamStops++; null }
            else -> null
        }
    }

    private inline fun <reified T> proxy(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T

    private fun MetaRaybanManager.setField(name: String, value: Any) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun MetaRaybanManager.observeStream(stream: Stream, onError: (String) -> Unit) {
        javaClass.getDeclaredMethod("observeStream", Stream::class.java, Function1::class.java)
            .apply { isAccessible = true }.invoke(this, stream, onError)
    }
}
