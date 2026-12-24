package com.fersaiyan.cyanbridge.devices.eyevue

import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList

/** Everyone who records from the glasses' one microphone stream now: a question can run next to a meeting recording. */
internal class EyevueMicListeners(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private class Entry(val receive: (ByteArray) -> Unit, val background: Boolean)

    private val entries = CopyOnWriteArrayList<Entry>()

    /** The glasses answer our own start (0x57) with the frame that also announces their wake word. */
    @Volatile private var lastStartAt = 0L

    val isEmpty: Boolean get() = entries.isEmpty()

    /** [background]: a recording during which the wake word still works. */
    fun add(listener: (ByteArray) -> Unit, background: Boolean) {
        entries += Entry(listener, background)
    }

    fun remove(listener: (ByteArray) -> Unit) {
        entries.removeAll { it.receive === listener }
    }

    fun clear() = entries.clear()

    operator fun contains(listener: (ByteArray) -> Unit): Boolean = entries.any { it.receive === listener }

    fun onStartSent() {
        lastStartAt = now()
    }

    fun receive(payload: ByteArray) = entries.forEach { it.receive(payload) }

    /** A voice-stream announcement is the wake word, unless it answers our own start or the user is already being heard. */
    fun isWakeWord(): Boolean = entries.isEmpty() || entries.all { it.background } && now() - lastStartAt > OWN_START_ANSWER_MS

    private companion object {
        const val OWN_START_ANSWER_MS = 1_000L
    }
}
