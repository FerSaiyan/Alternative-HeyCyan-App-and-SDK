package com.fersaiyan.cyanbridge.glasses.offlineauth.server

/**
 * Deployment configuration for the HeyCyan server-ticket auth path.
 *
 * The current vendor app (1.0.182+) no longer ships a fixed bootstrap signing key. It calls
 * `encryption/getGlassesKey` with the account/guest token (that endpoint is exempt from the v2
 * signature), receives a short-lived per-session `keyId` + 43-character signing key, and signs every
 * subsequent request with that credential. [accountToken] is the only credential required to start
 * the chain; the signing key is fetched at runtime and never baked into the build.
 *
 * The path stays inert unless [isProvisioned]. Values are injected at build time (local.properties /
 * Gradle properties / CI secrets), so a clean open-source build keeps the feature off.
 */
data class HeyCyanServerAuthConfig(
    /** AI base URL including the trailing path segment, e.g. the region-appropriate signing host. */
    val baseUrl: String,
    /** The app-identity label sent as `app` in the key request, e.g. "CyanBridge". */
    val appId: String,
    /** Account or guest token used to bootstrap `getGlassesKey`. */
    val accountToken: String,
    /** Alternate (non-CN) region base URL, selected for non-CN accounts when non-empty. */
    val altBaseUrl: String = "",
) {
    /** True once the base URL, app id and bootstrap token are supplied. */
    val isProvisioned: Boolean
        get() = baseUrl.isNotBlank() && appId.isNotBlank() && accountToken.isNotBlank()

    /** Resolves the base URL for a given account region flag (true = non-CN/global). */
    fun baseUrlFor(global: Boolean): String =
        if (global && altBaseUrl.isNotBlank()) altBaseUrl else baseUrl

    companion object {
        /** Empty, un-provisioned config: the server-ticket path stays inert. */
        val DISABLED = HeyCyanServerAuthConfig(baseUrl = "", appId = "", accountToken = "")
    }
}
