package com.fersaiyan.cyanbridge.shared.voiceprofile

import com.fersaiyan.cyanbridge.shared.platform.IosMediaPlatform
import com.fersaiyan.cyanbridge.shared.platform.SharedVoiceModelState
import com.fersaiyan.cyanbridge.shared.platform.SharedVoiceProfileSettings
import com.fersaiyan.cyanbridge.shared.platform.SharedVoiceProfileState
import platform.Foundation.NSByteCountFormatter
import platform.Foundation.NSByteCountFormatterCountStyleFile
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterMediumStyle
import platform.Foundation.NSDateFormatterNoStyle
import platform.Foundation.dateWithTimeIntervalSince1970

/** Settings ▸ Voice profile for the shared Settings screen (Android: SettingsDestination's voice profile part). */
internal object IosVoiceProfileSettings : SharedVoiceProfileSettings {
    override val revision: Int get() = IosVoiceProfile.revision

    override fun state(): SharedVoiceProfileState {
        val info = IosVoiceProfile.engine.store.info()
        val model = IosVoiceProfile.modelStatus()
        val modelState = when {
            model.installed -> SharedVoiceModelState.INSTALLED
            model.downloading -> SharedVoiceModelState.DOWNLOADING
            else -> SharedVoiceModelState.MISSING
        }
        return SharedVoiceProfileState(
            enrolled = info != null,
            enrolledOn = info?.let { formatDate(it.completedAtMs) },
            modelName = model.name,
            model = modelState,
            filterEnabled = IosVoiceProfile.answerOnlyMyVoice(),
            downloadSize = NSByteCountFormatter.stringFromByteCount(model.downloadBytes, NSByteCountFormatterCountStyleFile).takeIf { info != null && modelState == SharedVoiceModelState.MISSING },
        )
    }

    override fun openEnrollment() = IosVoiceEnrollment.open()

    override fun setFilterEnabled(enabled: Boolean) = IosVoiceProfile.setAnswerOnlyMyVoice(enabled)

    override suspend fun delete(title: String, message: String, confirm: String, cancel: String): Boolean {
        if (!IosMediaPlatform.confirm(title = title, message = message, confirmTitle = confirm, cancelTitle = cancel)) return false
        IosVoiceProfile.delete()
        return true
    }

    override fun downloadModel() = IosVoiceProfile.downloadModel()

    private fun formatDate(millis: Long): String {
        val formatter = NSDateFormatter()
        formatter.dateStyle = NSDateFormatterMediumStyle
        formatter.timeStyle = NSDateFormatterNoStyle
        return formatter.stringFromDate(NSDate.dateWithTimeIntervalSince1970(millis / 1000.0))
    }
}
