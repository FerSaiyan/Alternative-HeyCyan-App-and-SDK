package com.fersaiyan.cyanbridge.localagent.userfacts

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local model chat turns waiting for memory extraction ([DeferredChatMemory]), kept in the chat memory preferences so a
 * killed app keeps them. One batch per chat and day; the oldest turns and batches go first when it is full.
 */
object ChatMemoryQueue {
    /** Turns kept per batch: one extraction request must fit a small local context. */
    const val MAX_TURNS_PER_BATCH = 4
    private const val MAX_BATCHES = 12
    private const val MAX_USER_CHARS = 800
    private const val MAX_REPLY_CHARS = 400

    data class Turn(val user: String, val reply: String)

    data class Batch(val chatId: String, val date: String, val turns: List<Turn>) {
        val key: String get() = "$chatId|$date"
    }

    @Synchronized
    fun load(context: Context): List<Batch> = runCatching {
        val array = JSONArray(MemoryPrefs.ChatMemory.deferredQueueJson[context])
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            val turns = o.getJSONArray("turns")
            Batch(
                chatId = o.getString("chat"),
                date = o.getString("date"),
                turns = (0 until turns.length()).map { j ->
                    turns.getJSONObject(j).let { Turn(it.getString("u"), it.getString("a")) }
                },
            )
        }
    }.getOrDefault(emptyList())

    fun isEmpty(context: Context): Boolean = load(context).isEmpty()

    @Synchronized
    fun add(context: Context, chatId: String, date: String, user: String, reply: String) {
        val turn = Turn(user.trim().take(MAX_USER_CHARS), reply.trim().take(MAX_REPLY_CHARS))
        if (turn.user.isEmpty()) return
        val batches = load(context).toMutableList()
        val index = batches.indexOfFirst { it.chatId == chatId && it.date == date }
        val batch = if (index >= 0) batches.removeAt(index) else Batch(chatId, date, emptyList())
        // The batch moves to the end (newest); the oldest batches go when the queue is full.
        batches += batch.copy(turns = (batch.turns + turn).takeLast(MAX_TURNS_PER_BATCH))
        save(context, batches.takeLast(MAX_BATCHES))
    }

    /** Drops [done]'s turns; turns added to its chat while it ran stay queued. */
    @Synchronized
    fun remove(context: Context, done: Batch) {
        val batches = load(context).mapNotNull { batch ->
            if (batch.key != done.key) return@mapNotNull batch
            batch.copy(turns = batch.turns.filterNot { it in done.turns }).takeIf { it.turns.isNotEmpty() }
        }
        save(context, batches)
    }

    private fun save(context: Context, batches: List<Batch>) {
        val array = JSONArray()
        batches.forEach { batch ->
            array.put(
                JSONObject()
                    .put("chat", batch.chatId)
                    .put("date", batch.date)
                    .put("turns", JSONArray().apply { batch.turns.forEach { put(JSONObject().put("u", it.user).put("a", it.reply)) } }),
            )
        }
        MemoryPrefs.ChatMemory.deferredQueueJson[context] = array.toString()
    }
}
