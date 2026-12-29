package com.fersaiyan.cyanbridge.devices.metarayban

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.GlassesUpdate
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssueAction
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationPath
import com.fersaiyan.cyanbridge.shared.glasses.MetaSetupChoice
import com.fersaiyan.cyanbridge.shared.glasses.PrefsMetaRegistrationStore
import com.fersaiyan.cyanbridge.shared.glasses.metaInviteMode
import com.fersaiyan.cyanbridge.shared.glasses.resolveMetaPairingIssue
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.types.DeviceSessionError
import com.meta.wearable.dat.core.types.LinkState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.mockdevice.MockDeviceKit
import com.meta.wearable.dat.mockdevice.api.GlassesModel
import com.meta.wearable.dat.mockdevice.api.MockDeviceKitConfig
import com.meta.wearable.dat.mockdevice.api.MockGlasses
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the production manager through Meta's actual MockDeviceKit (DAT 1.1.0), not the UI bypass. */
@RunWith(AndroidJUnit4::class)
class MetaDatSdkMockTest {
    private companion object { const val TAG = "MetaDatSdkMockTest" }
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(*MetaDatPermissions.required())
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val manager get() = MetaRaybanManager.getInstance(context)
    private val kit get() = MockDeviceKit.getInstance(context)

    private val store = PrefsMetaRegistrationStore()
    private var savedChoice = MetaSetupChoice.NONE
    private var savedPath = MetaRegistrationPath.UNKNOWN
    private var savedAgeConfirmed = false

    @Before fun saveRegistrationPrefs() {
        savedChoice = store.choice
        savedPath = store.path
        savedAgeConfirmed = store.ageConfirmed
        store.ageConfirmed = true
    }

    @After fun tearDown() {
        reset()
        store.choice = savedChoice
        store.path = savedPath
        store.ageConfirmed = savedAgeConfirmed
    }

    private fun reset() = InstrumentationRegistry.getInstrumentation().runOnMainSync {
        manager.destroy()
        if (kit.isEnabled) kit.disable()
    }

    /** One scenario on a fresh manager and MockDeviceKit; a failure carries the manager's diagnostics. */
    private fun scenario(label: String, timeoutMs: Long = 60_000, block: suspend () -> Unit) {
        try {
            runBlocking { withTimeout(timeoutMs) { block() } }
        } catch (error: Throwable) {
            var snapshot = ""
            InstrumentationRegistry.getInstrumentation().runOnMainSync { snapshot = manager.diagnosticsSnapshot() }
            throw AssertionError("[$label] $error\n$snapshot", error)
        } finally {
            reset()
        }
    }

    /**
     * Each setup choice against Meta AI's answers, which MockDeviceKit can play: Register fails without a reason (so no
     * claim about an invite, only the offer to request one), then a retry registers; and the path Meta AI reports (isDevMode) is recorded.
     */
    @Test fun setupChoicesRecoverFromARefusedRegistrationAndRecordMetaAisPath() {
        listOf(
            SetupRow(MetaSetupChoice.EMAIL_INVITE, devMode = false, MetaAccessState.FAILED, MetaPairingIssueAction.OPEN_PAIRING,
                "cyanbridgelabs.com/beta", MetaRegistrationPath.RELEASE_CHANNEL),
            SetupRow(MetaSetupChoice.DEVELOPER_MODE, devMode = true, MetaAccessState.FAILED, MetaPairingIssueAction.OPEN_PAIRING,
                "Developer Mode is on", MetaRegistrationPath.DEVELOPER_MODE),
        ).forEach { row ->
            scenario(row.choice.name) { refusedThenRegistered(row) }
            // DAT clears isDevMode when Register starts and the mock's Meta AI returns none, so a mock Register always
            // reads as the release channel. The path is checked on an existing registration instead.
            scenario("${row.choice} path") {
                store.path = MetaRegistrationPath.UNKNOWN
                withContext(Dispatchers.Main) {
                    kit.enable(MockDeviceKitConfig(initiallyRegistered = true, initialPermissionsGranted = false, isDevMode = row.devMode))
                    pairReadyGlasses()
                    manager.initialize()
                }
                manager.registrationPath.first { it != MetaRegistrationPath.UNKNOWN }
                assertEquals(row.path, manager.registrationPath.value)
            }
        }
    }

    private data class SetupRow(
        val choice: MetaSetupChoice,
        val devMode: Boolean,
        val refusedAccess: MetaAccessState,
        val refusedAction: MetaPairingIssueAction,
        val refusedHint: String,
        val path: MetaRegistrationPath,
    )

    private suspend fun refusedThenRegistered(row: SetupRow) = with(row) {
        store.choice = choice
        store.path = MetaRegistrationPath.UNKNOWN
        withContext(Dispatchers.Main) {
            kit.enable(MockDeviceKitConfig(initiallyRegistered = false, initialPermissionsGranted = false))
            kit.setRegistrationResult(false)
            pairReadyGlasses()
            // Emulators have neither Meta AI nor Bluetooth bonds; the setup screen would see both on a phone.
            manager.setSimulatedEnvironment(MetaRaybanManager.SimulatedEnvironment(metaAiInstalled = true, bondedMetaGlasses = 1))
            manager.initialize()
            manager.onSetupChoiceChanged()
        }
        assertNotEquals(RegistrationState.REGISTERED, manager.registrationState.value)
        // No Register yet, so no invite verdict: DAT derives UNAVAILABLE/AVAILABLE from bonds alone.
        assertNotEquals(MetaAccessState.NEEDS_META_INVITE, manager.metaAccessState.value)

        register { manager.lastError.first { it?.startsWith("registration:") == true } }
        val access = manager.metaAccessState.value
        assertEquals(refusedAccess, access)
        val guidance = withContext(Dispatchers.Main) { manager.registrationGuidance() }.orEmpty()
        assertTrue(guidance, guidance.contains(refusedHint))
        // The dialog MetaPairingScreen shows for it.
        val inviteNeeded = access == MetaAccessState.NEEDS_META_INVITE
        val issue = resolveMetaPairingIssue(manager.isMetaAiInstalled(), manager.lastError.value, guidance, inviteNeeded,
            metaInviteMode(choice, manager.registrationPath.value, inviteNeeded), registered = false)!!
        assertEquals(refusedAction, issue.action)
        assertEquals(choice == MetaSetupChoice.EMAIL_INVITE, MetaPairingIssueAction.REQUEST_ACCESS in issue.secondaryActions + issue.action)

        withContext(Dispatchers.Main) { kit.setRegistrationResult(true) }
        register { manager.registrationState.first { it == RegistrationState.REGISTERED } }
        assertEquals(MetaAccessState.READY, manager.metaAccessState.value)
        assertNull(manager.lastError.value)
        assertTrue("DAT link should connect after registration", manager.awaitCameraReady())
    }

    /** Starts registration from an activity, as the setup screen does, and waits for [until] while it is open. */
    private suspend fun register(until: suspend () -> Unit) {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { manager.startRegistration(it) }
            until()
        }
    }

    /**
     * Registered glasses: a live preview that survives DAT 1.1.0's non-blocking session warning and the glasses being
     * taken off and put back on, a photo from it, a one-shot photo for the assistant, and release on power-off.
     */
    @Test fun registeredPreviewSurvivesWarningsAndPausesThenCapturesAndReleases() {
        // DAT 0.8.0 deadlocked (analytics lock vs registration lock); the app keeps DAT analytics opted out.
        val metaData = context.packageManager
            .getApplicationInfo(context.packageName, android.content.pm.PackageManager.GET_META_DATA).metaData
        assertTrue("DAT analytics must stay opted out", metaData?.getBoolean("com.meta.wearable.mwdat.ANALYTICS_OPT_OUT") == true)
        scenario("preview") {
            // Both native stacks must load in one process with the packaged shared STL.
            // A UI-only DAT mock would miss a LibVLC/fbjni symbol collision here.
            withContext(Dispatchers.Main) { org.videolan.libvlc.LibVLC(context).release() }
            val glasses = withContext(Dispatchers.Main) {
                kit.enable(MockDeviceKitConfig(initiallyRegistered = true, initialPermissionsGranted = false))
                pairReadyGlasses().also { manager.initialize() }
            }
            assertFalse("Must use the production DAT path", manager.isDebugMockEnabled())
            assertTrue("DAT link should connect", manager.awaitCameraReady())
            assertEquals(RegistrationState.REGISTERED, manager.registrationState.value)
            assertTrue("Granted camera must be reported", checkCamera())
            feedCamera(glasses)

            val streaming = CompletableDeferred<Unit>()
            val firstFrame = CompletableDeferred<Bitmap>()
            withContext(Dispatchers.Main) {
                val fail = { error: String -> streaming.completeExceptionally(AssertionError(error)); Unit }
                manager.startSession(
                    onSuccess = {
                        manager.startStreaming(
                            onFrame = { if (!firstFrame.isCompleted) firstFrame.complete(it) },
                            onSuccess = { streaming.complete(Unit) },
                            onError = fail,
                        )
                    },
                    onError = fail,
                )
            }
            streaming.await()
            // MockDeviceKit encodes its feed with MediaCodec; swiftshader AVDs may deliver no frame, so it is logged.
            Log.i(TAG, "first frame: ${withTimeoutOrNull(5_000) { firstFrame.await() }?.let { "${it.width}x${it.height}" }}")

            emitSessionError(DeviceSessionError.DWA_OUT_OF_STU_RANGE)
            // Taken off and put back on: DAT 1.1.0 pauses the stream (HINGE_CLOSED) instead of ending it.
            withContext(Dispatchers.Main) { glasses.doff() }
            delay(1_500)
            withContext(Dispatchers.Main) { glasses.don() }
            manager.streamState.first { it == MetaRaybanManager.StreamState.STREAMING }
            assertEquals(MetaRaybanManager.DeviceSessionState.STARTED, manager.deviceSessionState.value)
            assertNull(manager.lastError.value)

            val photo = CompletableDeferred<MetaRaybanManager.CapturedPhoto>()
            withContext(Dispatchers.Main) {
                manager.capturePhoto({ photo.complete(it) }, { photo.completeExceptionally(AssertionError(it)) })
            }
            assertDecodes(photo.await())
            withContext(Dispatchers.Main) { manager.stopSession() }
            manager.deviceSessionState.first { it == MetaRaybanManager.DeviceSessionState.IDLE }

            assertDecodes(manager.capturePhotoOnce())
            assertFalse(manager.isStreaming.value)
            manager.deviceSessionState.first { it == MetaRaybanManager.DeviceSessionState.IDLE }
            assertNull(manager.lastError.value)

            withContext(Dispatchers.Main) { glasses.powerOff() }
            manager.selectedDeviceLinkState.first { it != LinkState.CONNECTED }
            assertFalse("A discovered powered-off device must not be camera ready", manager.isCameraReady())
            assertFalse("Reconnect must refresh camera authorization", manager.cameraPermissionGranted.value)
        }
    }

    /** Glasses that need an update in Meta AI: the session fails, and the dialog offers Meta AI's update page. */
    @Test fun glassesUpdateRequirementsFailTheSessionAndOfferTheUpdate() {
        GlassesUpdate.entries.forEach { update -> scenario(update.name, timeoutMs = 30_000) { sessionNeedsUpdate(update) } }
    }

    private suspend fun sessionNeedsUpdate(update: GlassesUpdate) {
        withContext(Dispatchers.Main) {
            kit.enable(MockDeviceKitConfig(initiallyRegistered = true, initialPermissionsGranted = true))
            pairReadyGlasses { glasses ->
                // The firmware requirement must be set before power-on; the glasses app one applies at session start.
                when (update) {
                    GlassesUpdate.FIRMWARE -> glasses.services.setFirmwareUpdateRequirementEnabled(true)
                    GlassesUpdate.GLASSES_APP -> glasses.services.setDATAppUpdateRequirementEnabled(true)
                }
            }
            manager.initialize()
        }
        assertTrue("DAT link should connect", manager.awaitCameraReady())
        if (update == GlassesUpdate.FIRMWARE) {
            withTimeout(10_000) {
                while (!manager.diagnosticsSnapshot().contains("selectedDeviceCompatibility=DEVICE_UPDATE_REQUIRED")) delay(100)
            }
        }
        val failure = CompletableDeferred<String>()
        withContext(Dispatchers.Main) {
            manager.startSession({ failure.completeExceptionally(AssertionError("session started")) }, { failure.complete(it) })
        }
        Log.i(TAG, "[$update] session error: ${failure.await()}")
        manager.deviceSessionState.first { it == MetaRaybanManager.DeviceSessionState.IDLE }
        withContext(Dispatchers.Main) { } // let the session's last callbacks run
        // DAT stops the session before it says why: the reason must win over "the session stopped".
        assertTrue(manager.lastError.value, manager.lastError.value.orEmpty().contains("UPDATE_REQUIRED"))
        assertEquals(update, manager.pendingGlassesUpdate)
        val issue = resolveMetaPairingIssue(true, manager.lastError.value, null, registered = true)!!
        assertEquals(manager.lastError.value, MetaPairingIssueAction.UPDATE_GLASSES, issue.action)
    }

    /** A temporary error ends the session: a new one opens by itself, and the caller only hears about the success. */
    @Test fun aTemporarySessionErrorIsRetriedWithANewSession() = scenario("retry") {
        withContext(Dispatchers.Main) {
            kit.enable(MockDeviceKitConfig(initiallyRegistered = true, initialPermissionsGranted = true))
            pairReadyGlasses()
            manager.initialize()
        }
        assertTrue("DAT link should connect", manager.awaitCameraReady())
        val answers = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main) {
            manager.startSession({ answers += "started"; started.complete(Unit) }, { answers += it })
            // The session is opening: it fails before it starts.
            val opening = currentSession()
            emitError(opening, DeviceSessionError.UNEXPECTED_ERROR)
            opening.stop()
        }
        started.await()
        assertEquals(listOf("started"), answers)
        assertEquals(MetaRaybanManager.DeviceSessionState.STARTED, manager.deviceSessionState.value)
        assertNull(manager.lastError.value)
    }

    /** Pairs Ray-Ban Meta glasses that are powered on, unfolded and worn; [beforePowerOn] configures them first. */
    private fun pairReadyGlasses(beforePowerOn: (MockGlasses) -> Unit = {}): MockGlasses {
        val glasses = kit.pairGlasses(GlassesModel.RAYBAN_META).fold(
            onSuccess = { it }, onFailure = { error, _ -> throw AssertionError(error.description) },
        )
        beforePowerOn(glasses)
        glasses.powerOn()
        glasses.unfold()
        glasses.don()
        return glasses
    }

    private fun currentSession(): DeviceSession =
        MetaRaybanManager::class.java.getDeclaredField("session").apply { isAccessible = true }.get(manager) as DeviceSession

    private suspend fun emitError(session: DeviceSession, error: DeviceSessionError) {
        @Suppress("UNCHECKED_CAST")
        val errors = DeviceSession::class.java.getDeclaredField("_errors").apply { isAccessible = true }.get(session) as MutableSharedFlow<DeviceSessionError>
        errors.emit(error)
    }

    /** DeviceSession is final, so a warning is emitted into the live session's own error flow. */
    private suspend fun emitSessionError(error: DeviceSessionError) {
        emitError(currentSession(), error)
        withContext(Dispatchers.Main) { }
        assertEquals(MetaRaybanManager.DeviceSessionState.STARTED, manager.deviceSessionState.value)
        assertEquals(MetaRaybanManager.StreamState.STREAMING, manager.streamState.value)
        assertNull(manager.lastError.value)
    }

    /** Denied first (MockDeviceKit's initial state), then granted through the mock's permission store. */
    private suspend fun checkCamera(): Boolean {
        val denied = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            manager.checkCameraPermission({ denied.complete(false) }, { denied.complete(true) }, { denied.completeExceptionally(AssertionError(it)) })
        }
        assertTrue("Denied camera must request Meta authorization", denied.await())
        kit.permissions.set(Permission.CAMERA, PermissionStatus.Granted)
        val granted = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            manager.checkCameraPermission({ granted.complete(true) }, { granted.complete(false) }, { granted.completeExceptionally(AssertionError(it)) })
        }
        return granted.await()
    }

    private fun feedCamera(glasses: MockGlasses) {
        val video = File(context.cacheDir, "meta-sdk-camera-feed.mp4")
        InstrumentationRegistry.getInstrumentation().context.assets.open("meta/camera-feed.mp4").use { input ->
            video.outputStream().use { input.copyTo(it) }
        }
        val image = File(context.cacheDir, "meta-sdk-captured.jpg")
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.CYAN)
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        glasses.services.camera.setCameraFeed(Uri.fromFile(video))
        glasses.services.camera.setCapturedImage(Uri.fromFile(image))
    }

    private fun assertDecodes(photo: MetaRaybanManager.CapturedPhoto) {
        assertNotNull(BitmapFactory.decodeByteArray(photo.bytes, 0, photo.bytes.size)?.also { it.recycle() })
    }
}
