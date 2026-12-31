package com.fersaiyan.cyanbridge.shared.display

import com.fersaiyan.cyanbridge.bridge.core.BridgeError
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One feature's place on the glasses, from [GlassesDisplay.open] until [close]. */
interface DisplaySession {
    /** Shows [content] instead of what this session showed before. Does not wait for the glasses. */
    fun update(content: DisplayContent, stayMs: Long? = null)

    /** As [update], and tells whether the glasses took it. Succeeds too when something more important is shown. */
    suspend fun show(content: DisplayContent, stayMs: Long? = null): Result<Unit>

    /** Shows nothing until the next [update]. */
    fun clear()

    fun close()
}

/**
 * Decides what the connected glasses show. Features no longer write to the glasses: a lasting one [open]s a session
 * and updates it, a single message goes through [show]. The content with the highest [DisplayPriority] is on the
 * glasses, the newest of equals; when it is over, what it covered comes back. Long texts turn their own pages at a
 * reading pace, and [onInput] lets the wearer turn them, close what is shown and answer a choice.
 */
class GlassesDisplay(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    /** How long a page stays, in percent of the usual reading time. */
    private val readingTimePercent: () -> Int = { 100 },
    /** The display of the connected glasses; null while there is none. */
    private val renderer: () -> DisplayRenderer?,
) {
    private class Layer(val name: String, val priority: DisplayPriority, val oneShot: Boolean, val order: Long, val onInput: ((DisplayInput) -> Boolean)?) {
        var content: DisplayContent? = null
        var version = 0L
        var page = 0
        var selected = 0
        var stayMs: Long? = null
        var updatedAt = 0L

        /** When the page on the glasses got there; null while another one is. */
        var pageShownAt: Long? = null
        var hidden = false
        var answer: CompletableDeferred<Result<Unit>>? = null
    }

    private data class Key(val layer: Layer, val version: Long, val page: Int, val selected: Int, val renderer: DisplayRenderer)

    private val lock = SynchronizedObject()
    private val layers = mutableListOf<Layer>()
    private var nextOrder = 0L
    private var shown: Key? = null

    /** The renderer whose glasses show something of ours, so that it is cleared once. */
    private var drawnOn: DisplayRenderer? = null
    private var lastSentAt: Long? = null
    private var running = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val sending = Mutex()

    private val _screen = MutableStateFlow<DisplayScreen?>(null)

    /** What is on the glasses now, for a preview on the phone. */
    val screen: StateFlow<DisplayScreen?> = _screen.asStateFlow()

    /** The display's text size, or null without a connected display. */
    val profile: DisplayProfile? get() = renderer()?.profile

    /** A place for a feature that keeps showing something. [onInput] gets the wearer's input first; true: it used it. */
    fun open(name: String, priority: DisplayPriority = DisplayPriority.ACTIVITY, onInput: ((DisplayInput) -> Boolean)? = null): DisplaySession {
        val layer = synchronized(lock) { Layer(name, priority, oneShot = false, nextOrder++, onInput).also { layers += it } }
        return object : DisplaySession {
            override fun update(content: DisplayContent, stayMs: Long?) {
                put(layer, content, stayMs, answer = null)
            }

            override suspend fun show(content: DisplayContent, stayMs: Long?): Result<Unit> {
                val answer = CompletableDeferred<Result<Unit>>()
                return if (put(layer, content, stayMs, answer)) answer.await() else Result.failure(BridgeError.NotConnected())
            }

            override fun clear() {
                synchronized(lock) { layer.empty() }
                wakeUp()
            }

            override fun close() {
                synchronized(lock) {
                    layer.empty()
                    layers -= layer
                }
                wakeUp()
            }
        }
    }

    /**
     * Shows [content] once: for [stayMs], or without it until it is read, and a little longer when nothing waits behind
     * it. A new message under the same [name] takes the place of the last one.
     */
    suspend fun show(name: String, content: DisplayContent, priority: DisplayPriority, stayMs: Long? = null): Result<Unit> {
        val target = renderer()
        if (target?.profile == null) return Result.failure(BridgeError.NotConnected())
        if (target.handling(content) == DisplayHandling.OVERLAY) {
            return sending.withLock { attempt { target.show(DisplayScreen(content, DisplayScreens.text(content))) } }
        }
        val answer = CompletableDeferred<Result<Unit>>()
        val layer = synchronized(lock) {
            layers.filter { it.oneShot && it.name == name }.forEach { it.empty() }
            layers.removeAll { it.oneShot && it.name == name }
            Layer(name, priority, oneShot = true, nextOrder++, onInput = null).also { layers += it }
        }
        put(layer, content, stayMs, answer)
        return answer.await()
    }

    /** Takes the message shown under [name] away, if it is still there. */
    fun cancel(name: String) {
        synchronized(lock) {
            layers.filter { it.oneShot && it.name == name }.forEach { it.empty() }
            layers.removeAll { it.oneShot && it.name == name }
        }
        wakeUp()
    }

    /** Empties the glasses: messages end, and sessions hide until the wearer brings them back ([DisplayInput.Dismiss]). */
    fun clearAll() {
        synchronized(lock) {
            layers.filter { it.oneShot }.forEach { it.empty() }
            layers.removeAll { it.oneShot }
            layers.forEach { it.hidden = true }
            // Also when nothing of ours is on them: the wearer asked for an empty display.
            drawnOn = renderer()
        }
        wakeUp()
    }

    /** Draws again: other glasses are connected, or the same ones came back with an empty screen. */
    fun refresh() {
        synchronized(lock) {
            shown = null
            drawnOn = null
        }
        wakeUp()
    }

    /** Applies [input] to what is shown. False when it means nothing now, [DisplayInput.Ask] above all: that is the caller's. */
    fun onInput(input: DisplayInput): Boolean {
        val top = synchronized(lock) { top() }
        val meant = if (input == DisplayInput.Select && top != null) synchronized(lock) { top.choice() } ?: input else input
        if (top?.onInput?.invoke(meant) == true) return true
        val used = synchronized(lock) {
            when (meant) {
                DisplayInput.Next -> top?.turn(1) ?: false
                DisplayInput.Back -> top?.turn(-1) ?: false
                // A tap also turns the page: most of these glasses have no better input for it.
                DisplayInput.Select -> top?.turn(1) ?: false
                DisplayInput.Dismiss -> dismiss(top)
                DisplayInput.Ask, is DisplayInput.Choose -> false
            }
        }
        if (used) wakeUp()
        return used
    }

    private fun Layer.choice(): DisplayInput? =
        (content as? DisplayContent.Choice)?.options?.getOrNull(selected)?.let { DisplayInput.Choose(it.id) }

    private fun Layer.turn(step: Int): Boolean {
        val target = renderer() ?: return false
        val current = content ?: return false
        if (current is DisplayContent.Choice) {
            val next = (selected + step).coerceIn(0, (current.options.size - 1).coerceAtLeast(0))
            return (next != selected).also { selected = next }
        }
        val next = page + step
        if (next < 0 || next >= pagesOf(this, target).size) return false
        page = next
        return true
    }

    /** Closes a message; hides a session, which the same input brings back once nothing else is shown. */
    private fun dismiss(top: Layer?): Boolean {
        if (top == null) {
            val hidden = layers.filter { it.hidden }
            hidden.forEach { it.hidden = false }
            return hidden.isNotEmpty()
        }
        if (top.oneShot) {
            top.empty()
            layers -= top
        } else {
            top.hidden = true
        }
        return true
    }

    private fun put(layer: Layer, content: DisplayContent, stayMs: Long?, answer: CompletableDeferred<Result<Unit>>?): Boolean {
        synchronized(lock) {
            if (layer !in layers) return false
            layer.answer?.complete(Result.success(Unit))
            layer.answer = answer
            if (layer.content != content) {
                layer.version++
                layer.page = 0
                layer.selected = 0
                layer.pageShownAt = null
            }
            layer.content = content
            layer.stayMs = stayMs
            layer.updatedAt = nowMs()
        }
        wakeUp()
        return true
    }

    private fun Layer.empty() {
        content = null
        pageShownAt = null
        answer?.complete(Result.success(Unit))
        answer = null
    }

    private fun top(): Layer? =
        layers.filter { it.content != null && !it.hidden }.maxWithOrNull(compareBy<Layer> { it.priority }.thenBy { it.order })

    /** The loop runs only while there is something to show or to clear. */
    private fun wakeUp() {
        val start = synchronized(lock) {
            if (running) wake.trySend(Unit)
            !running.also { running = true }
        }
        if (start) scope.launch { run() }
    }

    private suspend fun run() {
        while (true) {
            val waitMs = try {
                step()
            } catch (error: Throwable) {
                synchronized(lock) { running = false }
                throw error
            }
            if (waitMs != null) {
                if (waitMs > 0) withTimeoutOrNull(waitMs) { wake.receive() }
                continue
            }
            // Nothing is due: stop when nothing is left, or wait for the next change.
            val done = synchronized(lock) {
                val idle = layers.none { it.content != null } && drawnOn == null && wake.tryReceive().isFailure
                if (idle) running = false
                idle
            }
            if (done) return
            wake.receive()
        }
    }

    private sealed interface Work {
        class Wait(val ms: Long?) : Work
        class Clear(val target: DisplayRenderer) : Work
        class Show(val target: DisplayRenderer, val key: Key, val screen: DisplayScreen) : Work
    }

    /** Does what is due now; returns how long until something else is, or null when that depends on the features. */
    private suspend fun step(): Long? = when (val work = synchronized(lock) { nextWork() }) {
        is Work.Wait -> work.ms
        is Work.Clear -> {
            sending.withLock { attempt { work.target.clear() } }.onFailure { PlatformLogger.w(TAG, "Not cleared: ${it.message}") }
            synchronized(lock) { lastSentAt = nowMs() }
            _screen.value = null
            0L
        }
        is Work.Show -> {
            val result = sending.withLock { attempt { work.target.show(work.screen) } }
            result.onFailure { PlatformLogger.w(TAG, "${work.key.layer.name} not shown: ${it.message}") }
            synchronized(lock) {
                val layer = work.key.layer
                lastSentAt = nowMs()
                // Also after a failure, so that the same screen is not sent over and over.
                shown = work.key
                drawnOn = work.target
                if (layer.version == work.key.version) {
                    layers.forEach { if (it !== layer) it.pageShownAt = null }
                    layer.pageShownAt = nowMs()
                    layer.answer?.complete(result)
                    layer.answer = null
                    if (result.isFailure && layer.oneShot) {
                        layer.empty()
                        layers -= layer
                    }
                }
            }
            if (result.isSuccess) _screen.value = work.screen
            0L
        }
    }

    private fun nextWork(): Work {
        val now = nowMs()
        val target = renderer()?.takeIf { it.profile != null }
        if (target == null) {
            layers.forEach {
                it.answer?.complete(Result.failure(BridgeError.NotConnected()))
                it.answer = null
            }
            layers.removeAll { it.oneShot }
            shown = null
            drawnOn = null
            _screen.value = null
            return Work.Wait(null)
        }
        expire(now, target)
        val top = top()
        // Covered content is where it should be.
        layers.forEach { if (it !== top) it.answer?.complete(Result.success(Unit)).also { _ -> it.answer = null } }
        val pages = top?.let { pagesOf(it, target) }.orEmpty()
        if (top == null || pages.isEmpty()) {
            top?.answer?.complete(Result.success(Unit))
            top?.answer = null
            shown = null
            val drawn = drawnOn ?: return Work.Wait(null)
            drawnOn = null
            return Work.Clear(drawn)
        }
        top.page = top.page.coerceIn(0, pages.size - 1)
        val key = Key(top, top.version, top.page, top.selected, target)
        if (key == shown) {
            top.answer?.complete(Result.success(Unit))
            top.answer = null
            return Work.Wait(dueIn(top, target, pages, now))
        }
        val quiet = lastSentAt?.let { it + (target.profile?.minUpdateMs ?: 0L) - now } ?: 0L
        if (quiet > 0) return Work.Wait(quiet)
        return Work.Show(target, key, DisplayScreen(top.content!!, pages[top.page], top.page, pages.size, top.selected))
    }

    /** Turns the page or ends the content on the glasses when its time is over, and ends covered ones past their own time. */
    private fun expire(now: Long, target: DisplayRenderer) {
        layers.toList().forEach { layer ->
            if (layer.content == null) return@forEach
            val pages = pagesOf(layer, target)
            val wait = dueIn(layer, target, pages, now) ?: return@forEach
            if (wait > 0) return@forEach
            if (layer.turnsPages(pages)) {
                layer.page++
                layer.pageShownAt = null
            } else {
                layer.empty()
                if (layer.oneShot) layers -= layer
            }
        }
    }

    private fun Layer.turnsPages(pages: List<String>) = page + 1 < pages.size && pageShownAt != null

    /** How long until [layer] turns its page or is over; null when it stays. */
    private fun dueIn(layer: Layer, target: DisplayRenderer, pages: List<String>, now: Long): Long? {
        val shownAt = layer.pageShownAt
        val stayMs = layer.stayMs
        val text = pages.getOrNull(layer.page).orEmpty()
        val paged = layer.content?.let(target::handling) == DisplayHandling.PAGES
        val reading = (if (paged) DisplayText.dwellMs(text) else DisplayText.readingMs(text)) * readingTimePercent() / 100
        if (shownAt != null && layer.page + 1 < pages.size) return shownAt + reading - now
        if (stayMs != null) {
            // Its time starts when it is seen; one that never is ends all the same.
            return if (shownAt != null) shownAt + maxOf(stayMs, if (layer.oneShot) reading else 0L) - now
            else layer.updatedAt + stayMs + COVERED_MS - now
        }
        if (!layer.oneShot || shownAt == null) return null
        val waiting = layers.any { it !== layer && it.content != null && !it.hidden }
        return shownAt + reading + (if (waiting) 0L else LINGER_MS) - now
    }

    private fun pagesOf(layer: Layer, target: DisplayRenderer): List<String> {
        val content = layer.content ?: return emptyList()
        val profile = target.profile ?: return emptyList()
        if (target.handling(content) == DisplayHandling.PAGES) return DisplayScreens.pages(content, profile, layer.selected)
        return listOfNotNull(DisplayScreens.text(content, layer.selected).takeIf { it.isNotBlank() })
    }

    private suspend fun attempt(block: suspend () -> Unit): Result<Unit> = try {
        block()
        Result.success(Unit)
    } catch (error: Throwable) {
        // The glasses' own timeouts are cancellations too, and must not end the loop.
        currentCoroutineContext().ensureActive()
        Result.failure(error)
    }

    companion object {
        private const val TAG = "GlassesDisplay"

        /** How long a phone notification or a reminder stays. */
        const val ALERT_MS = 10_000L

        /** A message that is read stays this long when nothing waits behind it: glancing back should still find it. */
        const val LINGER_MS = 30_000L

        /** Extra time a covered message has to come up before it is out of date. */
        private const val COVERED_MS = 60_000L
    }
}
