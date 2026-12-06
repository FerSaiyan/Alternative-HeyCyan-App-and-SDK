package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Glasses photos for Live where taking a photo is a command and the image arrives later through
 * the app's photo callback: HeyCyan on iOS requests a QCSDK AI photo (`VendorGlassesMode.AI_PHOTO`)
 * and receives it in `onAiImage` → `IosHeyCyanHost.onPhoto`, which must hand it to [offerPhoto].
 *
 * Mirrors the iOS camera-button fallback (IosHeyCyanGlasses.askAboutCameraButtonPhoto): up to three
 * requests 1.5 s apart while the glasses report busy, then up to [deliveryTimeoutMs] for the photo.
 * Each accepted request makes the glasses' shutter sound and takes about 4 s.
 *
 * A photo that arrives with no capture waiting is not consumed here ([offerPhoto] returns false);
 * Live then treats it as a photo the user took with the glasses' button (Android
 * GeminiLiveImageButtonRouter: owned captures never become manual inputs, and vice versa).
 */
class LiveGlassesPhotoSource(
    private val requestAiPhoto: suspend () -> Boolean,
    /** A HeyCyan AI photo arrives over BLE in 182-byte notifies; a late one is still useful (the opening photo is sent whenever it comes). */
    private val deliveryTimeoutMs: Long = 20_000L,
    private val busyRetryMs: Long = 1_500L,
    private val requestAttempts: Int = 3,
) : LiveImageSource {
    private val lock = SynchronizedObject()
    private var waiter: CompletableDeferred<ByteArray>? = null

    override suspend fun capture(reason: String): ByteArray? {
        val delivery = CompletableDeferred<ByteArray>()
        synchronized(lock) { waiter = delivery }
        try {
            var accepted = false
            for (attempt in 1..requestAttempts) {
                if (requestAiPhoto()) {
                    accepted = true
                    break
                }
                PlatformLogger.w(TAG, "Live $reason photo: glasses rejected the AI photo (attempt $attempt)")
                if (attempt < requestAttempts) delay(busyRetryMs)
            }
            if (!accepted) return null
            return withTimeoutOrNull(deliveryTimeoutMs) { delivery.await() }.also {
                if (it == null) PlatformLogger.w(TAG, "Live $reason photo accepted but not delivered within $deliveryTimeoutMs ms")
            }
        } finally {
            synchronized(lock) { if (waiter === delivery) waiter = null }
        }
    }

    /** A photo from the glasses: true when a [capture] was waiting for it (and now has it). */
    fun offerPhoto(jpeg: ByteArray): Boolean {
        val pending = synchronized(lock) { waiter?.also { waiter = null } } ?: return false
        return pending.complete(jpeg)
    }

    /** True while a capture waits for its photo. */
    val isWaiting: Boolean get() = synchronized(lock) { waiter != null }

    private companion object {
        const val TAG = "GeminiLive"
    }
}
