package com.fersaiyan.cyanbridge.shared.devices

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Bluetooth-name prefixes the vendor apps list as their glasses (HeyCyan / AQC, EyeVue). The website refreshes these
 * from the vendors daily and the app fetches them (see the website's /api/public/glasses-catalog); the built-in lists
 * are the offline fallback. A name match is only a HINT that pre-selects a family in the scan list — the advertised
 * service UUID / company id stays the authoritative check ([BleDeviceClassifier]), so a stale list cannot misroute.
 */
object GlassesNameHints {
    /** EyeVue model-name prefixes seen in the field (names never contain "EyeVue"); the server list extends these. */
    private val BUILTIN_EYEVUE = listOf("S3", "E900", "AG19", "AG66", "CY02", "Q1 ", "S100")

    @kotlin.concurrent.Volatile private var heyCyan: Set<String> = HeyCyanNameHints.BUILTIN.toSet()
    @kotlin.concurrent.Volatile private var eyeVue: Set<String> = BUILTIN_EYEVUE.toSet()

    /** True when [name] starts with any current hint prefix for [family] (case-sensitive, as the vendors match). */
    fun matches(family: DeviceClass, name: String?): Boolean {
        val value = name?.trim().orEmpty()
        if (value.isEmpty()) return false
        val prefixes = when (family) {
            DeviceClass.HEY_CYAN -> heyCyan
            DeviceClass.EYEVUE -> eyeVue
            else -> return false
        }
        return prefixes.any(value::startsWith)
    }

    /**
     * The family a hint prefix points to, or null. Names collide (many EyeVue model names start like a HeyCyan
     * prefix in the far larger HeyCyan list), so a name that matches both families is ambiguous -> null, and the
     * advertised service UUID decides at probe time. Only an unambiguous name hint pre-selects a family.
     */
    fun hintedFamily(name: String?): DeviceClass? {
        val heyCyanHit = matches(DeviceClass.HEY_CYAN, name)
        val eyeVueHit = matches(DeviceClass.EYEVUE, name)
        return when {
            heyCyanHit && !eyeVueHit -> DeviceClass.HEY_CYAN
            eyeVueHit && !heyCyanHit -> DeviceClass.EYEVUE
            else -> null
        }
    }

    /** Replaces the active lists from a fetched catalogue; an absent/empty family keeps its built-in list. */
    fun update(catalog: GlassesCatalog) {
        catalog.namePrefixes(DeviceClass.HEY_CYAN)?.takeIf { it.isNotEmpty() }?.let { heyCyan = it.toSet() }
        catalog.namePrefixes(DeviceClass.EYEVUE)?.takeIf { it.isNotEmpty() }?.let { eyeVue = BUILTIN_EYEVUE.toSet() + it }
    }

    /** Back to the built-in lists (tests, or a catalogue that failed to parse). */
    fun resetToBuiltin() {
        heyCyan = HeyCyanNameHints.BUILTIN.toSet()
        eyeVue = BUILTIN_EYEVUE.toSet()
    }
}

/** A parsed /api/public/glasses-catalog document: a version and per-family name-prefix lists. */
class GlassesCatalog private constructor(
    val version: String?,
    private val families: Map<DeviceClass, List<String>>,
) {
    fun namePrefixes(family: DeviceClass): List<String>? = families[family]

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /** Null when the body is not a catalogue (so the caller keeps the built-in/cached list). */
        fun parse(body: String): GlassesCatalog? {
            val root = runCatching { json.parseToJsonElement(body.trim()) }.getOrNull() as? JsonObject ?: return null
            val familiesObject = root["families"] as? JsonObject ?: return null
            val families = buildMap {
                for ((key, value) in familiesObject) {
                    val family = runCatching { DeviceClass.valueOf(key) }.getOrNull() ?: continue
                    val prefixes = (value as? JsonObject)?.get("namePrefixes") as? JsonArray ?: continue
                    put(family, prefixes.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { p -> p.isNotEmpty() } })
                }
            }
            if (families.isEmpty()) return null
            return GlassesCatalog(root["version"]?.jsonPrimitive?.contentOrNull, families)
        }

    }
}
