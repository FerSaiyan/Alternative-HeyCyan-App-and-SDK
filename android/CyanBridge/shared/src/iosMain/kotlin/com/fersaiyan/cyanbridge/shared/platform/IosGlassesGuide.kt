package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.UIKitView
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateState
import com.fersaiyan.cyanbridge.shared.ai.DEFAULT_RELAY_URL
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideCacheMeta
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideCachePolicy
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideFetchDecision
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideLoopPass
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideRequestKey
import com.fersaiyan.cyanbridge.shared.glasses.guide.WalkthroughDecision
import com.fersaiyan.cyanbridge.shared.glasses.guide.WalkthroughPolicy
import com.fersaiyan.cyanbridge.shared.glasses.guide.WalkthroughSignals
import com.fersaiyan.cyanbridge.shared.glasses.guide.parseGlassesControlsGuide
import com.fersaiyan.cyanbridge.shared.glasses.guide.tuneBudsControlsGuide
import com.fersaiyan.cyanbridge.shared.glasses.guide.withWakePhrase
import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.ui.glasses.GlassesGuideMedia
import com.fersaiyan.cyanbridge.shared.ui.onboarding.isOnboardingCompleted
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.jetbrains.compose.resources.getString
import org.jetbrains.skia.Image as SkiaImage
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.AVPlayerLooper
import platform.AVFoundation.AVQueuePlayer
import platform.AVFoundation.muted
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled
import platform.UIKit.UIView

/**
 * The glasses controls guide on iOS (Android: glasses/guide/GlassesControlsGuideService, GlassesGuideRepository and
 * ui/guide/GlassesControlsDestination). After each connection it refreshes the cached guide and offers the
 * short walkthrough once per pair of glasses; Settings ▸ Glasses controls and the dashboard's "What does this button
 * do?" open the screen ([IosGlassesGuideHost] in MainViewController draws it).
 */
internal object IosGlassesGuide {
    private const val TAG = "GlassesGuide"
    private const val POLL_MS = 2_000L
    private const val VERSIONS_WAIT_MS = 6_000L

    /** The connected glasses' identifier, else the last ones (iOS never exposes a MAC address). */
    var currentIdentifier: () -> String? = { null }

    /** The selected glasses' family. */
    var family: () -> DeviceClass = { DeviceClass.UNKNOWN }

    /** True while glasses with a guide are connected. */
    var isConnected: () -> Boolean = { false }

    /** Hardware (model) and firmware versions the connection read, or null before that. */
    var bleVersions: () -> Pair<String, String>? = { null }

    /** The firmware update offer goes first. */
    var firmwareOfferActive: () -> Boolean = { false }

    /** A media sync or another long glasses job is running: the offer waits. */
    var glassesBusy: () -> Boolean = { false }

    /** Other popups and screens the offer must not cover (the local models screen, the Live tip). */
    var otherPopupShowing: () -> Boolean = { false }

    var isOpen by mutableStateOf(false)
        private set
    var media by mutableStateOf<GlassesGuideMedia?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var inTour by mutableStateOf(false)
        private set
    var tourIndex by mutableIntStateOf(0)
        private set
    var speakingId by mutableStateOf<String?>(null)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val refreshLock = Mutex()
    private var generation = 0L
    private var connectionJob: Job? = null
    /** Closes the walkthrough offer while it is shown. */
    private var offerHandle: (() -> Unit)? = null
    private var speechJob: Job? = null

    private val repository by lazy { IosGlassesGuideRepository(PlatformFilePaths.dataDirectory() + "/" + IosGlassesGuideRepository.DIR) }

    // ── Connection (Android GlassesControlsGuideService) ──

    /** Called once per connection of glasses with a guide, after the connect-time reads. */
    fun onConnected() {
        val token = ++generation
        connectionJob?.cancel()
        connectionJob = scope.launch {
            val id = currentIdentifier() ?: return@launch
            val cached = refreshConnected(id)
            if (cached == null) {
                PlatformLogger.i(TAG, "no controls guide for these glasses on this connection")
                return@launch
            }
            offerWalkthrough(token, id, guideReady = cached.guide.isWalkthroughReady)
        }
    }

    fun onDisconnected() {
        generation++
        connectionJob?.cancel()
        connectionJob = null
        // Closed by the disconnect, not by the person: the offer stays due for the next connection.
        val handle = offerHandle
        offerHandle = null
        handle?.invoke()
    }

    /** The guide to show for [id]: refreshed while connected, else the cached one. */
    private suspend fun refreshConnected(id: String): GlassesGuideMedia? = refreshLock.withLock {
        builtIn(id)?.let { return@withLock it }
        if (!isConnected()) return@withLock withContext(Dispatchers.Default) { repository.load(id) }?.withWakePhrase()
        val versions = awaitBleVersions() ?: run {
            PlatformLogger.i(TAG, "no device info; showing the cached guide")
            return@withLock withContext(Dispatchers.Default) { repository.load(id) }?.withWakePhrase()
        }
        // Null when these glasses did not answer the capability query: the server then matches model and firmware.
        val layoutId = HeyCyanGateState.layoutId.takeIf { family() == DeviceClass.HEY_CYAN }
        val request = GuideRequestKey.of(layoutId = layoutId, hardware = versions.first, firmware = versions.second, locale = platformLanguageTag())
        // Files and loop downloads off the main thread.
        withContext(Dispatchers.Default) { repository.refresh(id, request) }?.withWakePhrase()
    }

    private suspend fun GlassesGuideMedia.withWakePhrase() = copy(guide = guide.withWakePhrase())

    /** TuneBuds: their guide comes with the app. */
    private suspend fun builtIn(id: String): GlassesGuideMedia? =
        if (family() == DeviceClass.TUNEBUDS) {
            GlassesGuideMedia(tuneBudsControlsGuide(IosTuneBudsAdvert.projectId(id), platformLanguageTag()))
        } else {
            null
        }

    private suspend fun awaitBleVersions(): Pair<String, String>? {
        var waited = 0L
        while (waited < VERSIONS_WAIT_MS) {
            bleVersions()?.let { return it }
            delay(500)
            waited += 500
        }
        return bleVersions()
    }

    private suspend fun offerWalkthrough(token: Long, id: String, guideReady: Boolean) {
        val offered = AppPrefs.DeviceProfile.controlsGuideOffered[WalkthroughPolicy.offerKey(id)]
        while (token == generation && isConnected()) {
            if (isOpen) {
                // The person opened the guide already: nothing to offer for these glasses.
                offered.set(true)
                return
            }
            val decision = WalkthroughPolicy.decide(
                WalkthroughSignals(
                    alreadyOffered = offered.get(),
                    guideReady = guideReady,
                    onboardingCompleted = isOnboardingCompleted(AppPrefs.Main.store(), AppPrefs.IosOnboarding.store()),
                    onboardingOnScreen = false,
                    firmwareOfferActive = firmwareOfferActive(),
                    otherPopupShowing = AppDialogs.isShowing || otherPopupShowing(),
                    appInForeground = !IosBackgroundExecution.isInBackground,
                    glassesBusy = glassesBusy(),
                ),
            )
            when (decision) {
                WalkthroughDecision.SKIP -> return
                WalkthroughDecision.WAIT -> delay(POLL_MS)
                WalkthroughDecision.OFFER -> {
                    showOffer(id)
                    return
                }
            }
        }
    }

    private suspend fun showOffer(id: String) {
        val offered = AppPrefs.DeviceProfile.controlsGuideOffered[WalkthroughPolicy.offerKey(id)]
        val title = getString(Res.string.controls_guide_offer_title)
        val body = getString(Res.string.controls_guide_offer_body)
        val start = getString(Res.string.controls_guide_offer_start)
        val notNow = getString(Res.string.controls_guide_not_now)
        // Answered either way (or dismissed), it is not offered again for these glasses.
        var handle: (() -> Unit)? = null
        handle = AppDialogs.alert(
            title = title,
            message = body,
            confirm = AppDialogAction(start) { open(tour = true) },
            dismiss = AppDialogAction(notNow),
            onDismiss = {
                if (offerHandle === handle) {
                    offered.set(true)
                    offerHandle = null
                }
            },
        )
        offerHandle = handle
    }

    // ── Screen (Android GlassesControlsDestination) ──

    /** Opens the screen; [tour]: the short tour of the daily gestures first. */
    fun open(tour: Boolean) {
        inTour = tour
        tourIndex = 0
        isOpen = true
        val id = currentIdentifier()
        if (id == null) {
            media = null
            loading = false
            return
        }
        loading = true
        scope.launch {
            media = builtIn(id) ?: withContext(Dispatchers.Default) { repository.load(id) }?.withWakePhrase()
            if (isConnected()) refreshConnected(id)?.let { media = it }
            loading = false
        }
    }

    fun close() {
        stopSpeech()
        isOpen = false
    }

    fun showTourStep(index: Int) {
        tourIndex = index
    }

    fun seeAll() {
        stopSpeech()
        inTour = false
    }

    /** "Read aloud": speaks [text] (again to stop); through the glasses when they play audio, as Android's TTS. */
    fun toggleSpeech(id: String, text: String) {
        if (speakingId == id) {
            stopSpeech()
            return
        }
        speechJob?.cancel()
        IosChatPlatform.stopSpeaking()
        speakingId = id
        speechJob = scope.launch {
            try {
                IosChatPlatform.speak(text)
            } finally {
                IosRecordingGuard.releaseAudio()
                if (speakingId == id) speakingId = null
            }
        }
    }

    private fun stopSpeech() {
        speakingId = null
        speechJob?.cancel()
        speechJob = null
        IosChatPlatform.stopSpeaking()
    }

    /** iOS "Reduce Motion": loops show their still picture. */
    val systemReducedMotion: Boolean get() = UIAccessibilityIsReduceMotionEnabled()
}

/** One guide reply from the server. */
internal sealed interface IosGuideHttpResult {
    data class Ok(val body: String, val etag: String?) : IosGuideHttpResult
    data object NotModified : IosGuideHttpResult
    data class Failed(val reason: String) : IosGuideHttpResult
}

/**
 * The guide of each pair of glasses kept for offline use (Android GlassesGuideRepository): the server reply plus its
 * MP4 loops and PNG stills, one folder per pair. [refresh] asks the server only when [GuideCachePolicy] says so.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosGlassesGuideRepository(
    private val root: String,
    private val http: PlatformHttpClient = PlatformHttpClient(),
    private val baseUrl: String = DEFAULT_RELAY_URL,
    private val now: () -> Long = ::platformCurrentTimeMillis,
) {
    private val files = NSFileManager.defaultManager

    fun load(id: String): GlassesGuideMedia? {
        val dir = dirFor(id)
        readMeta(dir) ?: return null
        val body = IosMediaPlatform.readFile("$dir/$GUIDE_FILE")?.decodeToString() ?: return null
        val guide = parseGlassesControlsGuide(body) ?: return null
        val assets = "$dir/$ASSETS_DIR"
        val videos = LinkedHashMap<String, String>()
        val stills = LinkedHashMap<String, String>()
        for (gesture in guide.gestures.values) {
            gesture.assets.mp4?.let { "$assets/${assetFileName(it, "mp4")}" }?.takeIf(files::fileExistsAtPath)?.let { videos[gesture.id] = it }
            gesture.assets.still?.let { "$assets/${assetFileName(it, "png")}" }?.takeIf(files::fileExistsAtPath)?.let { stills[gesture.id] = it }
        }
        return GlassesGuideMedia(guide, videos, stills)
    }

    suspend fun refresh(id: String, request: GuideRequestKey): GlassesGuideMedia? {
        val dir = dirFor(id)
        val hasGuide = files.fileExistsAtPath("$dir/$GUIDE_FILE")
        val cachedMeta = readMeta(dir)?.takeIf { hasGuide }
        val effective = GuideCachePolicy.withKnownLayout(request, cachedMeta)
        when (val decision = GuideCachePolicy.decide(cachedMeta, effective, now())) {
            GuideFetchDecision.UseCache -> Unit
            is GuideFetchDecision.Revalidate, GuideFetchDecision.Fetch -> {
                val etag = (decision as? GuideFetchDecision.Revalidate)?.etag
                when (val reply = fetchGuide(effective, etag)) {
                    is IosGuideHttpResult.Ok -> if (parseGlassesControlsGuide(reply.body) == null) {
                        PlatformLogger.w(TAG, "guide reply is not a usable guide; keeping the cache")
                    } else {
                        files.createDirectoryAtPath(dir, true, null, null)
                        IosMediaPlatform.writeFile("$dir/$GUIDE_FILE", reply.body.encodeToByteArray())
                        writeMeta(dir, GuideCacheMeta(effective, reply.etag, now()), assetsCheckedAtMs = 0L)
                    }
                    IosGuideHttpResult.NotModified -> if (cachedMeta != null && etag != null) {
                        writeMeta(dir, cachedMeta.copy(checkedAtMs = now()), readAssetsCheckedAt(dir))
                    }
                    is IosGuideHttpResult.Failed -> PlatformLogger.i(TAG, "guide request failed (${reply.reason}); using the cache")
                }
            }
        }
        val current = load(id) ?: return null
        downloadMissingAssets(dir, current)
        return load(id)
    }

    private suspend fun fetchGuide(request: GuideRequestKey, etag: String?): IosGuideHttpResult {
        val base = baseUrl.trimEnd('/')
        if (!base.startsWith("https://", ignoreCase = true)) return IosGuideHttpResult.Failed("relay is not HTTPS")
        val query = request.queryParameters().joinToString("&") { (name, value) -> "$name=${encodeQuery(value)}" }
        val headers = buildMap {
            put("Accept", "application/json")
            if (!etag.isNullOrBlank()) put("If-None-Match", etag)
        }
        val response = runCatching { http.get("$base/api/glasses/guide?$query", headers) }
            .getOrElse { return IosGuideHttpResult.Failed(it::class.simpleName ?: "error") }
        return when (response.statusCode) {
            304 -> IosGuideHttpResult.NotModified
            200 -> if (response.body.length > MAX_GUIDE_CHARS) {
                IosGuideHttpResult.Failed("too large")
            } else {
                val tag = response.headers.entries.firstOrNull { it.key.equals("ETag", ignoreCase = true) }?.value?.firstOrNull()
                IosGuideHttpResult.Ok(response.body, tag?.trim()?.takeIf { it.isNotEmpty() })
            }
            else -> IosGuideHttpResult.Failed("HTTP ${response.statusCode}")
        }
    }

    /** Fetches loops the cache lacks, at most once a day per missing file; files no longer used are removed. */
    private suspend fun downloadMissingAssets(dir: String, cached: GlassesGuideMedia) {
        val assetsDir = "$dir/$ASSETS_DIR"
        val wanted = LinkedHashMap<String, String>()
        for (gesture in cached.guide.gestures.values) {
            gesture.assets.mp4?.let { wanted[assetFileName(it, "mp4")] = it }
            gesture.assets.still?.let { wanted[assetFileName(it, "png")] = it }
        }
        files.contentsOfDirectoryAtPath(assetsDir, null)?.mapNotNull { it as? String }?.forEach { name ->
            if (name !in wanted) files.removeItemAtPath("$assetsDir/$name", null)
        }
        val missing = wanted.filterKeys { !files.fileExistsAtPath("$assetsDir/$it") }
        if (missing.isEmpty()) return
        val lastTry = readAssetsCheckedAt(dir)
        val nowMs = now()
        if (lastTry in 1..nowMs && nowMs - lastTry < ASSET_RETRY_MS) return
        files.createDirectoryAtPath(assetsDir, true, null, null)
        var saved = 0
        val pass = GuideLoopPass()
        for ((name, url) in missing) {
            val result = if (isAllowedAssetUrl(url)) download(url, "$assetsDir/$name") else false
            if (result == true) saved++
            if (!pass.goOn(result)) break
        }
        if (saved < missing.size) PlatformLogger.i(TAG, "guide loops: $saved of ${missing.size} downloaded")
        val meta = readMeta(dir) ?: return
        writeMeta(dir, meta, assetsCheckedAtMs = nowMs)
    }

    /** False when the server refused or the file is unusable, null without an answer. */
    private suspend fun download(url: String, target: String): Boolean? {
        val part = "$target.part"
        return try {
            val response = http.download(url, part, emptyMap(), null)
            val size = response.downloadedFileSize ?: 0L
            response.statusCode == 200 && size in 1..MAX_ASSET_BYTES && files.moveItemAtPath(part, target, null)
        } catch (cancelled: CancellationException) {
            // The glasses disconnected: the pass is not over, so the next connection goes on with it.
            throw cancelled
        } catch (error: Exception) {
            PlatformLogger.i(TAG, "loop download failed: ${error::class.simpleName}")
            null
        } finally {
            files.removeItemAtPath(part, null)
        }
    }

    private fun dirFor(id: String) = "$root/${macKey(id)}"

    private fun readMetaJson(dir: String) =
        IosMediaPlatform.readFile("$dir/$META_FILE")?.decodeToString()?.let { runCatching { parseJsonObject(it) }.getOrNull() }

    private fun readMeta(dir: String): GuideCacheMeta? {
        val json = readMetaJson(dir) ?: return null
        fun text(key: String) = runCatching { json[key]?.jsonPrimitive?.content }.getOrNull().orEmpty()
        val key = GuideRequestKey(
            layout = text("layout").takeIf { it.isNotEmpty() },
            hardware = text("hw"),
            firmware = text("fw"),
            locale = text("locale"),
        )
        val checkedAt = runCatching { json["checked_at"]?.jsonPrimitive?.longOrNull }.getOrNull() ?: 0L
        return GuideCacheMeta(key, text("etag").takeIf { it.isNotEmpty() }, checkedAt)
    }

    private fun readAssetsCheckedAt(dir: String): Long =
        readMetaJson(dir)?.let { json -> runCatching { json["assets_checked_at"]?.jsonPrimitive?.longOrNull }.getOrNull() } ?: 0L

    private fun writeMeta(dir: String, meta: GuideCacheMeta, assetsCheckedAtMs: Long) {
        files.createDirectoryAtPath(dir, true, null, null)
        val json = buildJsonObject {
            put("layout", meta.key.layout.orEmpty())
            put("hw", meta.key.hardware)
            put("fw", meta.key.firmware)
            put("locale", meta.key.locale)
            put("etag", meta.etag.orEmpty())
            put("checked_at", meta.checkedAtMs)
            put("assets_checked_at", assetsCheckedAtMs)
        }
        IosMediaPlatform.writeFile("$dir/$META_FILE", json.toString().encodeToByteArray())
    }

    companion object {
        private const val TAG = "GlassesGuide"
        const val DIR = "glasses_guide"
        private const val GUIDE_FILE = "guide.json"
        private const val META_FILE = "meta.json"
        private const val ASSETS_DIR = "assets"
        const val ASSET_RETRY_MS = 24L * 60L * 60L * 1000L
        private const val MAX_GUIDE_CHARS = 512 * 1024
        private const val MAX_ASSET_BYTES = 4L * 1024L * 1024L

        fun macKey(id: String): String =
            id.trim().uppercase().replace(':', '_').replace(Regex("[^A-Z0-9_]"), "_").ifEmpty { "unknown" }

        /**
         * A local file name for an asset URL: the URL's own (content-hashed) file name when it is plain and has the
         * expected extension, else a hash of the URL. Nothing from the URL can leave the folder.
         */
        fun assetFileName(url: String, extension: String): String {
            val last = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            if (last.matches(Regex("[A-Za-z0-9._-]{1,120}")) && last.endsWith(".$extension", ignoreCase = true) && !last.startsWith(".")) {
                return last
            }
            // FNV-1a 64: a stable name for URLs without a usable file name.
            var hash = 0xcbf29ce484222325uL
            url.encodeToByteArray().forEach { byte ->
                hash = hash xor byte.toUByte().toULong()
                hash *= 0x100000001b3uL
            }
            return hash.toString(16).padStart(16, '0') + "." + extension
        }

        fun isAllowedAssetUrl(url: String): Boolean {
            if (!url.startsWith("https://", ignoreCase = true)) return false
            val host = url.substringAfter("://").substringBefore('/').substringBefore('?')
            return host.isNotBlank()
        }

        private fun encodeQuery(value: String): String = buildString {
            value.encodeToByteArray().forEach { byte ->
                val c = byte.toInt().toChar()
                if (c.isLetterOrDigit() && byte >= 0 || c in "-._~") append(c)
                else append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
            }
        }
    }
}

/** One guide loop on iOS (Android GuideLoop): the muted looping MP4 while [play], otherwise the PNG still. */
@Composable
internal fun IosGuideLoop(video: String?, still: String?, play: Boolean, modifier: Modifier) {
    if (play && video != null) {
        LoopingVideo(video, modifier)
    } else if (still != null) {
        val bitmap by produceState<ImageBitmap?>(initialValue = null, still) {
            value = withContext(Dispatchers.Default) {
                IosMediaPlatform.readFile(still)?.let { bytes -> runCatching { SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull() }
            }
        }
        bitmap?.let { Image(bitmap = it, contentDescription = null, modifier = modifier, contentScale = ContentScale.Fit) }
    }
}

@OptIn(ExperimentalForeignApi::class)
@Composable
private fun LoopingVideo(path: String, modifier: Modifier) {
    // A new player view per file: the factory runs once, so the tour's next card would keep playing the first loop.
    key(path) {
        UIKitView(
            factory = { GuideLoopView(path) },
            modifier = modifier,
            onRelease = { it.release() },
        )
    }
}

/** AVPlayerLayer in a plain view; silent (muted) and looping. */
@OptIn(ExperimentalForeignApi::class)
private class GuideLoopView(path: String) : UIView(frame = CGRectZero.readValue()) {
    private val player = AVQueuePlayer()
    private val looper = AVPlayerLooper.playerLooperWithPlayer(player, templateItem = AVPlayerItem(uRL = NSURL.fileURLWithPath(path)))
    private val playerLayer = AVPlayerLayer.playerLayerWithPlayer(player)

    init {
        player.muted = true
        playerLayer.videoGravity = AVLayerVideoGravityResizeAspect
        layer.addSublayer(playerLayer)
        player.play()
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        playerLayer.setFrame(bounds)
    }

    fun release() {
        player.pause()
        looper.disableLooping()
        player.removeAllItems()
        playerLayer.removeFromSuperlayer()
    }
}
