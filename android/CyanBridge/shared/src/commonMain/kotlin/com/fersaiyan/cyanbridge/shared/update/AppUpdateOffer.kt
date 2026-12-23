package com.fersaiyan.cyanbridge.shared.update

import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyFirmwareRules
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** When the app offers an update; the user can always say later. */
object AppUpdateOffer {
    /**
     * Only a strictly newer release is offered: a build ahead of the published one (before its release, debug builds)
     * must not be told to "update" to an older one. Numeric parts only ("2.5.0-debug" is 2.5.0); nothing is offered
     * when either version is unreadable, or for the release the user already postponed.
     */
    fun shouldOffer(latestVersion: String, currentVersion: String, remindedVersion: String?): Boolean {
        if (latestVersion.isBlank() || latestVersion == remindedVersion) return false
        val latest = numericVersion(latestVersion) ?: return false
        val current = numericVersion(currentVersion) ?: return false
        return FamilyFirmwareRules.compareVersions(latest, current) > 0
    }

    private fun numericVersion(version: String): String? = Regex("""^\d+(\.\d+)*""").find(version.trim())?.value

    data class StoreRelease(val version: String, val url: String)

    /** Apple's answer to `itunes.apple.com/lookup`; null when the app is not sold in that country. */
    fun parseAppStoreLookup(json: String): StoreRelease? = runCatching {
        val app = Json.parseToJsonElement(json).jsonObject.getValue("results").jsonArray.first().jsonObject
        StoreRelease(app.getValue("version").jsonPrimitive.content, app.getValue("trackViewUrl").jsonPrimitive.content)
    }.getOrNull()?.takeIf { it.url.startsWith("https://apps.apple.com/") }
}
