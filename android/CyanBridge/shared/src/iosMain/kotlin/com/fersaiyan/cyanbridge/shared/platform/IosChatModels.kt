package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.billing.ProModelCatalog
import com.fersaiyan.cyanbridge.shared.chat.ChatModelInfo
import com.fersaiyan.cyanbridge.shared.chat.ChatProviderKind
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsAction

/**
 * The chat provider and models on iOS, as Android's chatModelInfo reads them, with the same routing as
 * IosRoutedChatAiService: Pro (signed in, active) → the relay and its chosen model; otherwise the Local provider —
 * a remote server when one is set up, else the selected on-device model (none: "Local model: none installed").
 */
internal object IosChatModels : SharedChatModels {
    override fun modelInfo(): ChatModelInfo = when {
        IosProRouting.isActive -> ChatModelInfo(ChatProviderKind.RELAY, IosProSettingsStore.requestsModel)
        IosRemoteModelSettings.isActive -> ChatModelInfo(ChatProviderKind.REMOTE_OPENAI, IosRemoteModelSettings.model)
        else -> ChatModelInfo(
            ChatProviderKind.LOCAL,
            IosLocalModels.selectedModelFile?.let { file -> installedLocalModels().firstOrNull { it.id == file }?.label ?: file },
        )
    }

    override fun openModelSettings() = IosLocalModels.open()

    override fun installedLocalModels(): List<SharedChatModelChoice> =
        IosLocalModels.installedModelChoices().map { (file, label) -> SharedChatModelChoice(file, label) }

    override fun selectedLocalModelId(): String? = IosLocalModels.selectedModelFile

    override fun selectLocalModel(id: String) = IosLocalModels.handle(LocalModelsAction.SelectInstalledModel(id))

    override fun relayModelId(): String = IosProSettingsStore.requestsModel

    override fun setRelayModel(id: String) {
        IosProSettingsStore.requestsModel = id
    }

    override suspend fun relayModels(): List<SharedChatModelChoice> =
        IosProAccountPlatform.client.fetchModelCatalog()
            .getOrNull()
            ?.let(ProModelCatalog::models)
            ?.map { SharedChatModelChoice(it.id, it.label) }
            .orEmpty()
}
