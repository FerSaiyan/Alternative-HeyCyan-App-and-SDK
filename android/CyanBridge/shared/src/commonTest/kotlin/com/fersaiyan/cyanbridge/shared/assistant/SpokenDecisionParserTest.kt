package com.fersaiyan.cyanbridge.shared.assistant

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.Test

class SpokenDecisionParserTest {
    @Test fun answerKeepsTheTextAfterTheTagAndDropsATrailingSecondTag() {
        assertEquals(
            SpokenDecision(SpokenRoute.ANSWER, "The socks are blue.", tagged = true),
            SpokenDecisionParser.parse("[answer] The socks are blue.\n[camera]"),
        )
    }

    @Test fun phoneAndSearchKeepTheirOnelinePayload() {
        assertEquals(
            SpokenDecision(SpokenRoute.PHONE, "Open Spotify and play We Are the Champions.", tagged = true),
            SpokenDecisionParser.parse("[phone] Open Spotify and play We Are the Champions.\nOkay, playing it now."),
        )
        assertEquals("rain forecast tomorrow", SpokenDecisionParser.parse(" [Search]  rain forecast tomorrow").payload)
        // Host eval: the model often answers on the same line after the query.
        assertEquals(
            "next public holiday in Brazil",
            SpokenDecisionParser.parse("[search] next public holiday in Brazil [answer] The next public holiday is").payload,
        )
    }

    @Test fun routesWithoutPayload() {
        for (route in listOf(SpokenRoute.CAMERA, SpokenRoute.LIVE, SpokenRoute.IGNORE)) {
            assertEquals(SpokenDecision(route, "", tagged = true), SpokenDecisionParser.parse("[${route.tag}]"))
        }
    }

    @Test fun anUntaggedOrUnknowntagReplyIsAnAnswer() {
        assertEquals(SpokenDecision(SpokenRoute.ANSWER, "It's Friday.", tagged = false), SpokenDecisionParser.parse("It's Friday."))
        assertFalse(SpokenDecisionParser.parse("[maybe] It's Friday.").tagged)
    }

    @Test fun streamingPrefixDetection() {
        assertNull(SpokenDecisionParser.routeOf("[cam"))
        assertFalse(SpokenDecisionParser.isComplete("[cam"))
        assertEquals(SpokenRoute.CAMERA, SpokenDecisionParser.routeOf("[camera"+"]"))
        assertTrue(SpokenDecisionParser.isComplete("[camera]"))
        assertTrue(SpokenDecisionParser.isComplete("[live]"))
        assertFalse(SpokenDecisionParser.isComplete("[phone] Open Spot"))
        assertTrue(SpokenDecisionParser.isComplete("[phone] Open Spotify.\n"))
        assertTrue(SpokenDecisionParser.isComplete("[search] weather today [answer]"))
        assertFalse(SpokenDecisionParser.isComplete("[answer] The capital is Canberra.\n"))
        // An unknown tag or no tag is answered in full.
        assertFalse(SpokenDecisionParser.isComplete("[maybe] It's"))
        assertFalse(SpokenDecisionParser.isComplete("It's Friday."))
    }

    @Test fun cleanRemovesTagsAnywhere() {
        assertEquals("Okay, see you soon.", SpokenDecisionParser.clean("Okay, see you soon.\n[camera]"))
    }

    @Test fun aLateTagWithoutPayloadStillDecides() {
        assertEquals(SpokenRoute.CAMERA, SpokenDecisionParser.parse("] [camera]").route)
        assertEquals(SpokenRoute.IGNORE, SpokenDecisionParser.parse("\"I'll be there in five.\"\n[ignore]").route)
        // A late [answer] or payload tag is not trusted: the whole reply is the answer.
        assertEquals(SpokenDecision(SpokenRoute.ANSWER, "Okay.", tagged = false), SpokenDecisionParser.parse("Okay. [answer]"))
    }

    @Test fun openingGeminiLiveIsTheLiveRoute() {
        assertEquals(SpokenDecision(SpokenRoute.LIVE, "", tagged = true), SpokenDecisionParser.parse("[phone] Open Gemini Live."))
        assertEquals(SpokenRoute.LIVE, SpokenDecisionParser.parse("[phone] Start live mode").route)
        // Without brackets only a reply that is nothing but the request counts.
        for (bare in listOf("live", "Live.", " live]\n", "Gemini Live", "live mode", "start live")) {
            assertEquals(SpokenDecision(SpokenRoute.LIVE, "", tagged = false), SpokenDecisionParser.parse(bare), bare)
        }
        for (answer in listOf("Penguins live in Antarctica.", "Live long and prosper", "They live")) {
            assertEquals(SpokenRoute.ANSWER, SpokenDecisionParser.parse(answer).route, answer)
        }
        assertEquals(SpokenRoute.PHONE, SpokenDecisionParser.parse("[phone] Open Spotify.").route)
    }

    @Test fun withThePhotoAttachedCameraIsAnAnswerAboutIt() {
        // Host eval 2026-11-23: with the photo attached Gemma still often writes [camera], then the answer.
        assertEquals(
            SpokenDecision(SpokenRoute.ANSWER, "The socks are yellow.", tagged = true, askedCamera = true),
            SpokenDecisionParser.parse("[camera]\n[answer] The socks are yellow.", photoAttached = true),
        )
        assertEquals(SpokenDecision(SpokenRoute.ANSWER, "", tagged = true, askedCamera = true), SpokenDecisionParser.parse("[camera]", photoAttached = true))
        assertFalse(SpokenDecisionParser.isComplete("[camera]", photoAttached = true))
        // Without the photo nothing changes, and the other routes are the same with it.
        assertEquals(SpokenRoute.CAMERA, SpokenDecisionParser.parse("[camera]").route)
        assertEquals(SpokenRoute.SEARCH, SpokenDecisionParser.parse("[search] bus 24 route\n", photoAttached = true).route)
        assertTrue(SpokenDecisionParser.isComplete("[ignore]", photoAttached = true))
        assertEquals(SpokenRoute.ANSWER, SpokenDecisionParser.parse("They are yellow. [camera]", photoAttached = true).route)
    }

    @Test fun theSpeakablePrefixOnlyGrowsAsTheReplyStreams() {
        val reply = "[camera]\n[answer] The socks are yellow.\nThey look new. [camera] Anything else?"
        var spoken = ""
        for (end in 1..reply.length) {
            val now = SpokenDecisionParser.speakablePrefix(reply.substring(0, end))
            assertTrue(now.startsWith(spoken), "'$now' does not extend '$spoken'")
            spoken = now
        }
        assertEquals("The socks are yellow.\nThey look new. Anything else?", spoken)
        assertEquals("", SpokenDecisionParser.speakablePrefix("[answ"))
        assertEquals("Twelve", SpokenDecisionParser.speakablePrefix("[answer] Twelve [ca"))
        // S24U GPU: the second tag sometimes loses its "[" ("[camera]\nanswer] …"); a line-start tag word is held back
        // until it is clearly not one, and released when the reply ends.
        val bare = "[camera]\nanswer] As meias são amarelas."
        var said = ""
        for (end in 1..bare.length) {
            val now = SpokenDecisionParser.speakablePrefix(bare.substring(0, end))
            assertTrue(now.startsWith(said), "'$now' does not extend '$said'")
            said = now
        }
        assertEquals("As meias são amarelas.", said)
        assertEquals("As meias são amarelas.", SpokenDecisionParser.parse(bare, photoAttached = true).payload)
        assertEquals("The capital is Canberra.", SpokenDecisionParser.parse("[camera]\nanswer> The capital is Canberra.", photoAttached = true).payload)
        assertEquals("", SpokenDecisionParser.speakablePrefix("[answer] Live"))
        assertEquals("Live", SpokenDecisionParser.speakablePrefix("[answer] Live", complete = true))
        assertEquals("It's [1] of 3", SpokenDecisionParser.speakablePrefix("[answer] It's [1] of 3"))
    }

    @Test
    fun aSearchQueryWithAnAnswerGluedOnIsCutAndLongQueriesAreCapped() {
        // Seen on the relay (2026-12-02): the query and an answer sentence on one line with no break.
        assertEquals(
            "US federal minimum wage 2026",
            SpokenDecisionParser.parse("[search] US federal minimum wage 2026The current US federal minimum wage is $7.25 per hour.").payload,
        )
        assertEquals(
            "Mount Everest height in feet and meters",
            SpokenDecisionParser.parse("[search] Mount Everest height in feet and metersThe height of Mount Everest is 29,031 feet").payload,
        )
        // The relay model on a follow-up turn, as returned (emulator, 2026-12-02).
        assertEquals(
            "current US Secretary of State 2026",
            SpokenDecisionParser.parse(
                "[search] current US Secretary of State 2026Office of the Secretary of State current holder[answer] As of " +
                    "late 2026, the US Secretary of State is Marco Rubio.",
            ).payload,
        )
        assertEquals(
            "Brazil holidays 2026 next national holiday after December 2 2026",
            SpokenDecisionParser.parse(
                "[search] Brazil holidays 2026 next national holiday after December 2 2026[answer] The next national holiday in " +
                    "Brazil is Christmas Day on December 25th.",
            ).payload,
        )
        assertEquals("1Password family plan price", SpokenDecisionParser.parse("[search] 1Password family plan price").payload)
        // Well-formed lines and capitals inside words are kept.
        assertEquals("current US federal minimum wage", SpokenDecisionParser.parse("[search] current US federal minimum wage\n[heard] x").payload)
        assertEquals("iPhone 17 price in Brazil", SpokenDecisionParser.parse("[search] iPhone 17 price in Brazil").payload)
        assertEquals("McDonald's opening hours YouTube", SpokenDecisionParser.parse("[search] McDonald's opening hours YouTube").payload)
        assertEquals("LinkedIn jobs near me today", SpokenDecisionParser.parse("[search] LinkedIn jobs near me today").payload)
        // At most 12 words.
        assertEquals(
            "one two three four five six seven eight nine ten eleven twelve",
            SpokenDecisionParser.parse("[search] one two three four five six seven eight nine ten eleven twelve thirteen fourteen").payload,
        )
        // A phone task keeps its length but loses a glued answer.
        assertEquals("Call mom", SpokenDecisionParser.parse("[phone] Call momThe call is starting now.").payload)
    }

    @Test fun pluginTagsKeepTheirOneLinePayload() {
        assertEquals(SpokenDecision(SpokenRoute.WALK, "start", tagged = true), SpokenDecisionParser.parse("[walk] start\nStarting now."))
        assertEquals(SpokenRoute.TRANSLATE, SpokenDecisionParser.parse("[Translate] stop").route)
        assertEquals("Buy milk", SpokenDecisionParser.parse("[remind] Buy milk. [answer] Done.").payload.trimEnd('.'))
        assertTrue(SpokenDecisionParser.isComplete("[captions] start\n"))
        assertFalse(SpokenDecisionParser.isComplete("[captions] sta"))
        assertTrue(SpokenRoute.NOTES.isPlugin)
        assertFalse(SpokenRoute.PHONE.isPlugin)
    }

    @Test fun pluginTagsNeverReachSpeech() {
        assertEquals("Okay.", SpokenDecisionParser.clean("Okay. [translate]"))
        // The longest tag may still be streaming in: held back until it is complete.
        assertEquals("Sure", SpokenDecisionParser.speakablePrefix("[answer] Sure [translat"))
        assertEquals("Sure", SpokenDecisionParser.speakablePrefix("[answer] Sure\ntranslate"))
    }

    @Test fun pluginCommandsFromPayloads() {
        assertEquals(PluginCommand.Start, PluginCommand.of(SpokenRoute.WALK, "start"))
        assertEquals(PluginCommand.Start, PluginCommand.of(SpokenRoute.CAPTIONS, ""))
        assertEquals(PluginCommand.Stop, PluginCommand.of(SpokenRoute.CAPTIONS, "stop"))
        assertEquals(PluginCommand.Stop, PluginCommand.of(SpokenRoute.TRANSLATE, "Parar"))
        assertEquals(PluginCommand.Summary, PluginCommand.of(SpokenRoute.NOTES, "summary"))
        assertEquals(PluginCommand.Summary, PluginCommand.of(SpokenRoute.NOTES, "resumo"))
        assertEquals(PluginCommand.Task("Call Ana in 1 hour"), PluginCommand.of(SpokenRoute.REMIND, "Call Ana in 1 hour."))
        // Replies seen from the Pro model: the next sentence follows without a space.
        fun commandIn(reply: String) = SpokenDecisionParser.parse(reply).let { PluginCommand.of(it.route, it.payload) }
        listOf(
            "[walk] stopWalking aid stopped. [heard] Stop the walking aid.",
            "[walk] stopStopped the walking aid. [heard] Stop the walking aid.",
            "[translate] stopTranslation stopped. [heard] Stop the translation.",
            "[captions] stopCaptions: off. [heard] Stop the captions.",
            "[notes] stopMeeting notes have been stopped. [heard] Stop the meeting notes.",
            "[translate] pararTradução parada.",
        ).forEach { assertEquals(PluginCommand.Stop, commandIn(it), it) }
        assertEquals(PluginCommand.Summary, commandIn("[notes] summaryMeeting notes summary is ready."))
        assertEquals(PluginCommand.Start, commandIn("[notes] startMeeting notes are on. Say stop to end them."))
        assertEquals(PluginCommand.Start, commandIn("[captions] start [heard] Turn on captions."))
        // A bare "stop" is no task; a task that merely contains "stop" stays a task.
        assertNull(PluginCommand.of(SpokenRoute.REMIND, "stop"))
        assertEquals(PluginCommand.Task("Stop by the bank"), PluginCommand.of(SpokenRoute.REMIND, "Stop by the bank"))
        assertNull(PluginCommand.of(SpokenRoute.REMIND, "  "))
        assertNull(PluginCommand.of(SpokenRoute.PHONE, "start"))
    }
}
