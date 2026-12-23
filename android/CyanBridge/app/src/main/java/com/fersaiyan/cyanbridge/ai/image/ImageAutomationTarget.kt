package com.fersaiyan.cyanbridge.ai.image

/**
 * The app selected for a voice request is not necessarily safe to automate for image requests.
 * Keep the image target and its profile contract explicit so UI selectors cannot drift to a
 * different assistant selected by Android.
 */
enum class ImageAutomationTarget(
    val wireName: String,
    val label: String,
    val packageNames: List<String>,
    val requiredProfileVersion: String?,
    val imageAutomationSupported: Boolean,
    /** Apps that take a shared photo, preferred first. */
    val sharePackageNames: List<String> = packageNames,
) {
    GEMINI(
        wireName = "gemini",
        label = "Gemini",
        packageNames = listOf(
            ExternalImageAutomationIntents.GEMINI_PACKAGE,
            ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE,
        ),
        requiredProfileVersion = TaskerImageProfileCompatibility.GEMINI_PROFILE_VERSION,
        imageAutomationSupported = true,
        // Gemini is the Google app's assistant, but a photo shared to the Google app opens in Lens.
        sharePackageNames = listOf(
            ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE,
            ExternalImageAutomationIntents.GEMINI_PACKAGE,
        ),
    ),
    CHATGPT(
        wireName = "chatgpt",
        label = "ChatGPT",
        packageNames = listOf(ExternalImageAutomationIntents.CHATGPT_PACKAGE),
        requiredProfileVersion = TaskerImageProfileCompatibility.CHATGPT_PROFILE_VERSION,
        imageAutomationSupported = true,
    ),
    NONE(
        wireName = "none",
        label = "Voice only",
        packageNames = emptyList(),
        requiredProfileVersion = null,
        imageAutomationSupported = false,
    ),
    ;

    /** False for the Google app, whose photo share opens Google Lens instead of Gemini. */
    fun sharedPhotoReachesAssistant(sharePackage: String?): Boolean =
        sharePackage != null && !(this == GEMINI && sharePackage == ExternalImageAutomationIntents.GEMINI_PACKAGE)

    companion object {
        fun forDefaultAssistant(defaultAssistantPackage: String?): ImageAutomationTarget = when {
            defaultAssistantPackage in GEMINI.packageNames -> GEMINI
            defaultAssistantPackage in CHATGPT.packageNames -> CHATGPT
            else -> NONE
        }
    }
}

/**
 * The bundled Tasker profiles. Every version has its own profile name and its own event action: an older profile left in
 * Tasker no longer receives CyanBridge's events and cannot answer them twice. Their tasks have no name: Tasker can
 * overwrite a profile, but fails the import half way when a task's name exists, which leaves the profile broken. When a
 * profile changes, change its version, name and action together (asset + project file).
 */
object TaskerImageProfileCompatibility {
    const val GEMINI_PROFILE_VERSION = "gemini-v4"
    const val CHATGPT_PROFILE_VERSION = "chatgpt-v2"

    /** The same screens as chatgpt-v2 (which only got its own names and event), so it may stay. */
    private const val CHATGPT_FIRST_VERSION = "chatgpt-v1"

    fun supports(target: ImageAutomationTarget, importedTarget: String?, importedVersion: String?): Boolean {
        return target.imageAutomationSupported &&
            importedTarget == target.wireName &&
            (importedVersion == target.requiredProfileVersion ||
                (target == ImageAutomationTarget.CHATGPT && importedVersion == CHATGPT_FIRST_VERSION))
    }

    /** Suffix of the event action that the current profile of [target] listens to. */
    fun eventSuffix(target: ImageAutomationTarget): String? = target.requiredProfileVersion?.uppercase()?.replace('-', '_')

    /** The current profile reports whether the photo question was sent; older ones stay silent. */
    fun reportsPhotoQuestions(target: ImageAutomationTarget, importedVersion: String?): Boolean =
        target.requiredProfileVersion != null && importedVersion == target.requiredProfileVersion

    /** Name of the current profile in Tasker ("CyanBridge Gemini v4"). */
    fun profileName(target: ImageAutomationTarget): String =
        "CyanBridge ${target.label} ${target.requiredProfileVersion?.substringAfterLast('-').orEmpty()}".trim()
}
