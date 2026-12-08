package com.fersaiyan.cyanbridge.shared.glasses.guide

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Replies of `GET /api/glasses/guide` as the server sends them, and how the app reads them. */
class GlassesControlsGuideParseTest {
    private fun reply(
        match: String = "exact",
        confidence: String = "verified",
        extraTop: String = "",
        gestureVariant: String? = "\"text_free\"",
    ) = """
        {
          "ok": true,
          "manifest_version": "2026-12-05.3",
          "resolved": { "layout": "0x16", "model": "A02W93", "match": "$match", "confidence": "$confidence", "future": 1 },
          "locale": "pt-BR",
          "controls": [
            { "id": "upper", "label": "Botão de cima", "where": "em cima da haste direita" },
            { "id": "touch", "label": "Área de toque", "where": "na parte de fora da haste direita" },
            { "label": "no id: dropped" }
          ],
          "modes": [
            { "id": "normal", "label": "Uso normal", "gestures": ["upper_click_photo", "missing_gesture", "lower_click_ai"] },
            { "id": "music", "label": "Com música", "gestures": ["touch_double_play"] },
            { "id": "empty", "label": "Nada", "gestures": ["missing_gesture"] }
          ],
          "gestures": {
            "upper_click_photo": {
              "control": "upper", "gesture": "click", "action": "photo",
              "caption": "Tirar uma foto",
              "gesture_label": "Botão de cima: aperte uma vez",
              "spoken": "Botão de cima: aperte uma vez para tirar uma foto.",
              "practice_event": null,
              "asset_variant": ${gestureVariant ?: "null"},
              "assets": {
                "mp4": "https://example.com/guide/v1/w_ai_3/any/upper_click_photo.599615fa222b.mp4",
                "webp": "https://example.com/a.webp", "gif": "https://example.com/a.gif",
                "still": "https://example.com/guide/v1/w_ai_3/any/upper_click_photo.6c2296c935aa.png",
                "avif": "https://example.com/ignored.avif"
              },
              "new_field": { "nested": true }
            },
            "lower_click_ai": {
              "control": "lower", "gesture": "click", "action": "ai",
              "caption": "Falar com a IA", "gesture_label": "Botão de baixo: aperte uma vez", "spoken": "",
              "practice_event": 99, "asset_variant": "captioned", "assets": null
            },
            "touch_double_play": {
              "control": "touch", "gesture": "tap2", "action": "play",
              "caption": "Tocar ou pausar", "gesture_label": "Toque duas vezes",
              "spoken": "Área de toque: toque duas vezes para tocar ou pausar.",
              "practice_event": 7, "asset_variant": "something_new"
            },
            "blank": { "caption": "", "gesture_label": "", "spoken": "" }
          },
          "warnings": ["text_locale_fallback"]
          $extraTop
        }
    """.trimIndent()

    @Test
    fun aFullReplyParsesAndIgnoresUnknownFields() {
        val guide = assertNotNull(parseGlassesControlsGuide(reply()))
        assertEquals("2026-12-05.3", guide.manifestVersion)
        assertEquals(GuideResolved("0x16", "A02W93", GuideMatch.EXACT, GuideConfidence.VERIFIED), guide.resolved)
        assertEquals("pt-BR", guide.locale)
        assertEquals(listOf("upper", "touch"), guide.controls.map { it.id })
        // Only gestures the map has; empty modes disappear; blank gestures are dropped.
        assertEquals(listOf("normal", "music"), guide.modes.map { it.id })
        assertEquals(listOf("upper_click_photo", "lower_click_ai"), guide.modes[0].gestureIds)
        assertEquals(setOf("upper_click_photo", "lower_click_ai", "touch_double_play"), guide.gestures.keys)
        assertEquals(listOf("text_locale_fallback"), guide.warnings)

        val photo = guide.gestures.getValue("upper_click_photo")
        assertEquals("Botão de cima: aperte uma vez para tirar uma foto.", photo.accessibilityText)
        assertEquals("https://example.com/guide/v1/w_ai_3/any/upper_click_photo.599615fa222b.mp4", photo.assets.mp4)
        assertEquals("https://example.com/guide/v1/w_ai_3/any/upper_click_photo.6c2296c935aa.png", photo.assets.still)
        assertNull(photo.practiceEvent)
        assertTrue(photo.hasAssets)

        val ai = guide.gestures.getValue("lower_click_ai")
        assertNull(ai.practiceEvent, "ids outside 1..8 are ignored")
        assertFalse(ai.hasAssets)
        // No spoken sentence: the caption and gesture line stand in for it.
        assertEquals("Falar com a IA. Botão de baixo: aperte uma vez", ai.accessibilityText)
        assertEquals(7, guide.gestures.getValue("touch_double_play").practiceEvent)
    }

    @Test
    fun assetVariantIsPerGesture() {
        val guide = assertNotNull(parseGlassesControlsGuide(reply()))
        assertEquals(GuideAssetVariant.TEXT_FREE, guide.variantOf(guide.gestures.getValue("upper_click_photo")))
        assertEquals(GuideAssetVariant.CAPTIONED, guide.variantOf(guide.gestures.getValue("lower_click_ai")))
        // A variant this app does not know gets the caption drawn by the app.
        assertEquals(GuideAssetVariant.TEXT_FREE, guide.variantOf(guide.gestures.getValue("touch_double_play")))
    }

    @Test
    fun aMissingPerGestureVariantFallsBackToTheReplyThenCaptioned() {
        val plain = assertNotNull(parseGlassesControlsGuide(reply(gestureVariant = null)))
        assertEquals(GuideAssetVariant.CAPTIONED, plain.variantOf(plain.gestures.getValue("upper_click_photo")))
        val topLevel = assertNotNull(
            parseGlassesControlsGuide(reply(gestureVariant = null, extraTop = """, "asset_variant": "text_free"""")),
        )
        assertEquals(GuideAssetVariant.TEXT_FREE, topLevel.variantOf(topLevel.gestures.getValue("upper_click_photo")))
    }

    @Test
    fun everyMatchKindIsRead() {
        val expected = mapOf(
            "exact" to GuideMatch.EXACT,
            "model_nearest" to GuideMatch.MODEL_NEAREST,
            "layout" to GuideMatch.LAYOUT,
            "family" to GuideMatch.FAMILY,
            "none" to GuideMatch.NONE,
            "EXACT" to GuideMatch.EXACT,
            "brand_new_kind" to GuideMatch.UNKNOWN,
        )
        for ((wire, match) in expected) {
            val guide = assertNotNull(parseGlassesControlsGuide(reply(match = wire, confidence = "inferred")), wire)
            assertEquals(match, guide.resolved.match, wire)
        }
        assertTrue(GuideMatch.EXACT.isSpecific && GuideMatch.MODEL_NEAREST.isSpecific && GuideMatch.LAYOUT.isSpecific)
        assertFalse(GuideMatch.FAMILY.isSpecific || GuideMatch.NONE.isSpecific || GuideMatch.UNKNOWN.isSpecific)
    }

    @Test
    fun inferredMapsSayTheyMayDifferVerifiedOnesDoNot() {
        val verified = assertNotNull(parseGlassesControlsGuide(reply(match = "model_nearest", confidence = "verified")))
        assertFalse(verified.mayDiffer)
        assertTrue(verified.isWalkthroughReady)
        val inferred = assertNotNull(parseGlassesControlsGuide(reply(match = "layout", confidence = "inferred")))
        assertTrue(inferred.mayDiffer)
        assertTrue(inferred.isWalkthroughReady)
        val family = assertNotNull(parseGlassesControlsGuide(reply(match = "family", confidence = "inferred")))
        assertTrue(family.mayDiffer)
    }

    @Test
    fun matchNoneIsTheTextOnlyBasicsCard() {
        val body = """
            {"ok":true,"manifest_version":"2026-12-05.3",
             "resolved":{"layout":null,"model":null,"match":"none","confidence":"inferred"},
             "locale":"en","controls":[],
             "modes":[{"id":"basics","label":"Basics","gestures":["basics"]}],
             "gestures":{"basics":{"control":null,"gesture":null,"action":"basics","caption":"Your glasses",
               "gesture_label":"","spoken":"Most glasses take a photo with one press of the main button.",
               "practice_event":null,"asset_variant":null,"assets":null}},
             "warnings":["unknown_glasses"]}
        """.trimIndent()
        val guide = assertNotNull(parseGlassesControlsGuide(body))
        assertEquals(GuideMatch.NONE, guide.resolved.match)
        assertNull(guide.resolved.layout)
        assertTrue(guide.isUnknownGlasses)
        assertFalse(guide.mayDiffer, "the basics card has its own note")
        assertFalse(guide.isWalkthroughReady, "no walkthrough for unknown glasses")
        val basics = guide.gestures.getValue("basics")
        assertEquals("", basics.control)
        assertNull(basics.assetVariant)
        assertFalse(basics.hasAssets)
        assertEquals("Most glasses take a photo with one press of the main button.", basics.accessibilityText)
        assertEquals(emptyList(), GuideEssentials.pick(guide))
    }

    @Test
    fun unusableRepliesAreRefused() {
        assertNull(parseGlassesControlsGuide(""))
        assertNull(parseGlassesControlsGuide("<html>"))
        assertNull(parseGlassesControlsGuide("""{"ok":false,"error":"x"}"""))
        assertNull(parseGlassesControlsGuide("""{"ok":true}"""), "no resolved block")
        val empty = assertNotNull(parseGlassesControlsGuide("""{"resolved":{"match":"family"}}"""))
        assertFalse(empty.hasGestures)
        assertFalse(empty.isWalkthroughReady)
    }

    @Test
    fun theResolvedLayoutIsNormalized() {
        val body = """{"ok":true,"resolved":{"layout":"0x9","match":"layout","confidence":"inferred"}}"""
        assertEquals("0x09", parseGlassesControlsGuide(body)?.resolved?.layout)
    }
}
