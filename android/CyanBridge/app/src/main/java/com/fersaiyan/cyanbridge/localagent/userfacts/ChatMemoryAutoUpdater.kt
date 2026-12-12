package com.fersaiyan.cyanbridge.localagent.userfacts

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.router.BackgroundTextReply
import com.fersaiyan.cyanbridge.localagent.dailyfacts.DailyFactsStorage
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ChatMemoryAutoUpdater {
    private const val TAG = "ChatMemoryAuto"

    data class Applied(
        val addedCandidateUserFacts: Int = 0,
        val addedDailyFacts: Int = 0,
    )

    /**
     * Extracts candidate facts from a normal chat message of [chatId] and stores them locally.
     *
     * - Candidate USER facts -> user_facts_candidates/YYYY-MM-DD.md (for later review)
     * - Candidate DAILY facts -> daily_facts/YYYY-MM-DD.md (draft/unconfirmed)
     *
     * A chat answered on the phone queues the turn ([DeferredChatMemory]: it runs once the model has been idle, so
     * the chat's open conversation is not closed after every reply). A cloud chat extracts at once, throttled.
     */
    suspend fun extractAndStore(
        context: Context,
        chatId: String,
        userMessage: String,
        assistantReply: String,
        date: String = todayString(),
        throttleMs: Long = 25_000L,
    ): Applied {
        try {
            if (!MemoryPrefs.ChatMemory.autoSaveDailyFacts[context] &&
                !MemoryPrefs.ChatMemory.extractUserFactCandidates[context]
            ) {
                return Applied()
            }

            if (BackgroundTextReply.chatUsesLocalModels(context)) {
                ChatMemoryQueue.add(context, chatId, date, userMessage, assistantReply)
                DeferredChatMemory.arm(context)
                return Applied()
            }

            val now = System.currentTimeMillis()
            val last = MemoryPrefs.ChatMemory.lastExtractAtMs[context]
            if (now - last < throttleMs) return Applied()
            MemoryPrefs.ChatMemory.lastExtractAtMs[context] = now

            val extracted = ChatMemoryExtractor.extract(
                context = context,
                turns = listOf(userMessage to assistantReply),
                date = date,
            ).getOrElse {
                Log.w(TAG, "Extraction failed: ${it.message}")
                return Applied()
            }
            return store(context, date, extracted)
        } catch (t: Throwable) {
            Log.w(TAG, "extractAndStore failed: ${t.message}")
            return Applied()
        }
    }

    /** Stores [extracted] for [date] as the Chat memory settings allow. */
    fun store(context: Context, date: String, extracted: ChatMemoryExtractor.Extracted): Applied {
        var addedCand = 0
        var addedDaily = 0

        if (MemoryPrefs.ChatMemory.extractUserFactCandidates[context] && extracted.candidateUserFacts.isNotEmpty()) {
            val before = CandidateUserFactsStorage.load(context, date).size
            CandidateUserFactsStorage.append(context, date, extracted.candidateUserFacts)
            val after = CandidateUserFactsStorage.load(context, date).size
            addedCand = (after - before).coerceAtLeast(0)
        }

        if (MemoryPrefs.ChatMemory.autoSaveDailyFacts[context] && extracted.candidateDailyFacts.isNotEmpty()) {
            val before = DailyFactsStorage.load(context, date).draft.size
            DailyFactsStorage.appendDraft(context, date, extracted.candidateDailyFacts)
            val after = DailyFactsStorage.load(context, date).draft.size
            addedDaily = (after - before).coerceAtLeast(0)
        }

        return Applied(addedCandidateUserFacts = addedCand, addedDailyFacts = addedDaily)
    }

    private fun todayString(nowMs: Long = System.currentTimeMillis()): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
    }
}
