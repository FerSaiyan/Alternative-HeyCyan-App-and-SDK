package com.fersaiyan.cyanbridge.localmodels.session

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A queued background job's local requests ([com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority.LOW]
 * made in this coroutine): any user request, a chat message as well as a glasses question, stops it at once, and it
 * gives up ([LocalGenerationPreemptedException]) instead of running again right after, so its caller requeues it. The
 * engine closes the stopped turn's conversation before the user's request takes the engine.
 */
object YieldToUserRequests : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<YieldToUserRequests>

    override fun toString(): String = "YieldToUserRequests"
}
