package com.fersaiyan.cyanbridge.shared.dailyfacts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The review's update parser on model outputs Android's org.json-based parser accepts. */
class DailyFactsReviewProtocolTest {
    @Test
    fun plainJsonUpdate() {
        val update = DailyFactsReviewProtocol.parseUpdate(
            """{"assistant_message":"Thanks!","confirmed_facts":["D1","D2"],"rejected_facts":["D3"],"new_facts":["Went running"],""" +
                """"confirmed_user_facts":[],"rejected_user_facts":["U1"],"new_user_facts_candidates":["Likes tea"]}""",
        )
        assertEquals("Thanks!", update.assistantMessage)
        assertEquals(listOf("D1", "D2"), update.confirmedFacts)
        assertEquals(listOf("D3"), update.rejectedFacts)
        assertEquals(listOf("Went running"), update.newFacts)
        assertEquals(listOf("U1"), update.rejectedUserFacts)
        assertEquals(listOf("Likes tea"), update.newUserFactsCandidates)
    }

    @Test
    fun jsonInsideCodeFenceWithCommentsAndProse() {
        val raw = """
            Sure, here you go:
            ```json
            {
              "assistant_message": "Great, noted.", // friendly reply
              "confirmed_facts": ["D1"],   // IDs only
              "rejected_facts": [],
              "new_facts": []
            }
            ```
        """.trimIndent()
        val update = DailyFactsReviewProtocol.parseUpdate(raw)
        assertEquals("Great, noted.", update.assistantMessage)
        assertEquals(listOf("D1"), update.confirmedFacts)
    }

    @Test
    fun unquotedKeysSingleQuotesAndTrailingCommasAreRepaired() {
        val update = DailyFactsReviewProtocol.parseUpdate(
            "{assistant_message: 'All set', confirmed_facts: ['D2',], rejected_facts: [],}",
        )
        assertEquals("All set", update.assistantMessage)
        assertEquals(listOf("D2"), update.confirmedFacts)
    }

    @Test
    fun smartQuotesAreNormalized() {
        val update = DailyFactsReviewProtocol.parseUpdate("{\u201cassistant_message\u201d: \u201cOk\u201d, \u201cconfirmed_facts\u201d: [\u201cD1\u201d]}")
        assertEquals("Ok", update.assistantMessage)
        assertEquals(listOf("D1"), update.confirmedFacts)
    }

    @Test
    fun lineProtocolBlock() {
        val update = DailyFactsReviewProtocol.parseUpdate(
            """
            Nice! Two more to go.
            <UPDATE>
            CONFIRM_DAILY: D1, 2
            REJECT_DAILY: D3
            ADD_DAILY: Cooked dinner | Called mom
            CONFIRM_USER: U1
            REJECT_USER:
            ADD_USER: Prefers mornings
            </UPDATE>
            """.trimIndent(),
        )
        assertEquals("Nice! Two more to go.", update.assistantMessage)
        assertEquals(listOf("D1", "D2"), update.confirmedFacts)
        assertEquals(listOf("D3"), update.rejectedFacts)
        assertEquals(listOf("Cooked dinner", "Called mom"), update.newFacts)
        assertEquals(listOf("U1"), update.confirmedUserFacts)
        assertEquals(listOf("Prefers mornings"), update.newUserFactsCandidates)
    }

    @Test
    fun brokenJsonFallsBackToTheBestEffortScan() {
        // Unbalanced: no closing brace, so no object can be extracted; the key scan still finds the fields.
        val update = DailyFactsReviewProtocol.parseUpdate(
            "\"assistant_message\": \"Got those\", \"confirmed_facts\": [\"D1\", \"D2\"], \"rejected_facts\": [",
        )
        assertEquals("Got those", update.assistantMessage)
        assertEquals(listOf("D1", "D2"), update.confirmedFacts)
    }

    @Test
    fun missingAssistantMessageWithoutUpdatesFails() {
        assertFailsWith<IllegalArgumentException> { DailyFactsReviewProtocol.parseUpdate("Hello there, how was your day?") }
    }

    @Test
    fun systemMessageListsTheBatches() {
        val message = DailyFactsReviewProtocol.buildSystemMessage(
            state = DailyFactsStorage.State(DAY, draft = listOf("A", "B"), confirmed = listOf("C")),
            userFactsMd = "# User Facts\n\n- Name: Ana\n",
            candidateUserFacts = listOf("Likes tea"),
            dailyFactsBatch = listOf(DailyFactsReviewProtocol.ReviewBatchItem("D1", "A")),
            userFactsBatch = emptyList(),
            outputMode = DailyFactsReviewProtocol.OutputMode.JSON,
        )
        assertTrue("DATE: $DAY" in message)
        assertTrue("- pending_daily_facts_total: 2" in message)
        assertTrue("D1. A" in message)
        assertTrue("CURRENT REVIEW BATCH: USER FACT CANDIDATES\n(none)" in message)
        assertTrue("- Name: Ana" in message)
    }
}

/** Android org.json's lenient reading, which the protocol and the stored thread map rely on. */
class AndroidJsonTest {
    @Test
    fun lenientSyntax() {
        val obj = AndroidJson.parseObject(
            """
            # hash comment
            { name = 'x' ; /* block */ list => [1,,"two"] , flag: TRUE, nothing: null, n: 0x10, octal: 010, big: 3000000000 }
            trailing text is ignored
            """.trimIndent(),
        )
        assertEquals("x", obj.optString("name"))
        val list = obj.optArray("list")!!
        assertEquals(3, list.length)
        assertEquals("1", list.optString(0))
        assertEquals("null", list.optString(1))
        assertEquals("two", list.optString(2))
        assertEquals("", list.optString(9))
        assertEquals("true", obj.optString("flag"))
        assertEquals("null", obj.optString("nothing"))
        assertEquals(16, obj.optInt("n", 0))
        assertEquals(8, obj.optInt("octal", 0))
        assertEquals("3000000000", obj.optString("big"))
        assertEquals("fallback", obj.optString("missing", "fallback"))
    }

    @Test
    fun escapesAndNumbersAsStrings() {
        val obj = AndroidJson.parseObject("{\"a\":\"line\\nnext \\/ \\u00e9\",\"lookback\":\"3\",\"d\":2.5}")
        assertEquals("line\nnext / \u00e9", obj.optString("a"))
        assertEquals(3, obj.optInt("lookback", 1))
        assertEquals(2, obj.optInt("d", 1))
        assertNull(obj.optArray("a"))
    }

    @Test
    fun nonObjectsAreRejected() {
        assertFailsWith<IllegalArgumentException> { AndroidJson.parseObject("[1, 2]") }
        assertFailsWith<IllegalArgumentException> { AndroidJson.parseObject("") }
        assertFailsWith<IllegalArgumentException> { AndroidJson.parseObject("{\"a\": 1,}") }
    }
}
