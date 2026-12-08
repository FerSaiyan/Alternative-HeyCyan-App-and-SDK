package com.fersaiyan.cyanbridge.localmodels.session

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The caller's own id for the local requests made in this coroutine (LocalModelsProvider.streamChat and the turns under
 * it). [LocalChatSessionManager.cancelTaggedGeneration] stops a generation only when its tag matches, so a plugin paused
 * for a glasses question (plugins/PluginTurns) stops its own turn and never another caller's.
 */
class LocalRequestTag(val tag: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LocalRequestTag>

    override fun toString(): String = "LocalRequestTag($tag)"
}
