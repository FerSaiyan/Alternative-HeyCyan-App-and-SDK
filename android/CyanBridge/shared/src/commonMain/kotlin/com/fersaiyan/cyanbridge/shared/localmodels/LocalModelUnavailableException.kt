package com.fersaiyan.cyanbridge.shared.localmodels

/**
 * The request cannot run on the installed local models: none is installed, or none can take the attached photo or
 * recording. This is a setup step for the user, not a runtime failure, so screens show [message] with a way to
 * Configure Local Models and do not offer to send logs (log_mwv3s7x5, 2.5.1).
 */
class LocalModelUnavailableException(message: String) : IllegalStateException(message) {
    companion object {
        /** This exception, or the first one in [error]'s cause chain (routers may wrap it). */
        fun findIn(error: Throwable?): LocalModelUnavailableException? {
            var current = error
            var depth = 0
            while (current != null && depth < 8) {
                if (current is LocalModelUnavailableException) return current
                current = current.cause
                depth++
            }
            return null
        }
    }
}
