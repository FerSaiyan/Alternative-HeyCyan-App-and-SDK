package com.fersaiyan.cyanbridge.shared.platform

/**
 * Platform hooks for the shared chat and notes destinations. The iOS host
 * installs them; Android keeps its own Activities and leaves them unset.
 */
object SharedChatHooks {
    /** Thread to open when the chats tab first appears (screenshot harness / deep links). */
    var initialThreadId: String? = null

    /** Returns a JPEG chosen by the user, or null when cancelled. */
    var pickImage: (suspend () -> ByteArray?)? = null

    /** Starts microphone capture; false when permission is denied. */
    var startAudioRecording: (suspend () -> Boolean)? = null

    /** Stops capture and returns the recording encoded as [audioMimeType]. */
    var stopAudioRecording: (suspend () -> ByteArray?)? = null
    var audioMimeType: String = "audio/mp4"

    /** A cloud title for a new chat; a failure (signed out, no plan, offline) titles it with its question. */
    var cloudTitle: (suspend (prompt: String) -> Result<String>)? = null

    var copyText: ((String) -> Unit)? = null
    var shareText: ((String) -> Unit)? = null

    /** The chat provider and its models (badge, "Change model", local-model setup); null: provider "other". */
    var models: SharedChatModels? = null

    /** The local agent memory behind daily review chats and chat memory extraction; null hides daily reviews. */
    var localAgentMemory: com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemory? = null

    /** The native plugins a typed chat can run by tag (as spoken questions do); null: the chat offers none. */
    var plugins: SharedChatPlugins? = null
}

/** The plugins' voice tags in typed chats (iOS: the same runtime as spoken questions; Android: PluginVoiceCommands). */
interface SharedChatPlugins {
    /** The plugins on in Plugins that the selected glasses support. */
    fun offered(): Set<com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoute>

    /** Runs a plugin tag's command and returns what happened, worded for the user; null for a route that is not a plugin's. */
    suspend fun run(
        route: com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute,
        command: com.fersaiyan.cyanbridge.shared.assistant.PluginCommand?,
    ): String?
}

/** A model offered by the chat's "Change model" pickers. */
data class SharedChatModelChoice(val id: String, val label: String)

/**
 * The selected chat provider and its models on hosts that render the shared chats (iOS), as Android's
 * chatModelInfo and ChatThreadDestination's model pickers see them.
 */
interface SharedChatModels {
    fun modelInfo(): com.fersaiyan.cyanbridge.shared.chat.ChatModelInfo

    /** Opens the local / remote model configuration (Android: Local Models). */
    fun openModelSettings()

    fun installedLocalModels(): List<SharedChatModelChoice>
    fun selectedLocalModelId(): String?
    fun selectLocalModel(id: String)

    /** The Pro relay's chat model id ("auto" by default). */
    fun relayModelId(): String
    fun setRelayModel(id: String)

    /** The models the Pro relay offers; empty when they could not be fetched. */
    suspend fun relayModels(): List<SharedChatModelChoice>
}
