package com.fersaiyan.cyanbridge.glasses

/**
 * One notification for the app's glasses-session foreground services (GlassesConnectionService, the per-question
 * AiQuestionForegroundService, GeminiLiveForegroundService): a service that starts while another one is in the
 * foreground posts under that one's notification id instead of its own, so a question during a glasses session
 * updates the glasses notification instead of adding a second one.
 *
 * Android keeps a foreground notification while another foreground service of the app still uses the same id
 * (ActiveServices.cancelForegroundNotificationLocked), so the service that stops last removes it. After a question or
 * Live session ends, the glasses service posts its own text again ([holders] tells whether it still runs).
 */
object SharedForegroundNotification {
    private val holders = linkedMapOf<String, Int>()

    /** The id [service] should post under: the shared one when another service holds it, else [ownId]. */
    @Synchronized fun idFor(service: String, ownId: Int): Int =
        holders.entries.firstOrNull { it.key != service }?.value ?: holders[service] ?: ownId

    /** [service] is in the foreground with notification [id]. */
    @Synchronized fun onForeground(service: String, id: Int) { holders[service] = id }

    /** [service] left the foreground; returns the services still holding the notification. */
    @Synchronized fun onStopped(service: String): Set<String> {
        holders.remove(service)
        return holders.keys.toSet()
    }

    @Synchronized fun holders(): Set<String> = holders.keys.toSet()

    /** Unit tests. */
    @Synchronized internal fun reset() = holders.clear()
}
