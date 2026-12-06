package com.fersaiyan.cyanbridge.shared.live

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Function tools Gemini Live may call, ported from Android's `GeminiLiveTools`
 * (app/.../ai/live/GeminiLiveTools.kt). The relay declares them in the setup it constrains into the
 * session (website `lib/gemini-live.ts` GEMINI_LIVE_TOOL_DECLARATIONS); the app only names the ones
 * it handles (`tools=` query / body field). [declarations] mirrors the relay for setups the client
 * builds itself.
 *
 * iOS requests only [END_SESSION]: there is no Local Agent to hand a [PHONE_TASK] to. A phone_task
 * call that still arrives (a server-provided setup) is answered "unavailable" and Live continues,
 * as Android does when the Local Agent is not set up.
 */
object LiveTools {
    const val END_SESSION = "end_session"
    const val PHONE_TASK = "phone_task"
    const val PHONE_TASK_ARG = "task"

    /** Query parameter / body field carrying the requested tool names. */
    const val REQUEST_FIELD = "tools"

    fun declarations(names: List<String>): JsonArray? {
        val functions = buildJsonArray {
            if (END_SESSION in names) addJsonObject {
                put("name", END_SESSION)
                put(
                    "description",
                    "End this Live conversation. Call it only when the user clearly asks to stop or end the conversation, " +
                        "or says goodbye to end it. Never call it for questions that only mention stopping or arriving. " +
                        "Say a short goodbye before calling it.",
                )
            }
            if (PHONE_TASK in names) addJsonObject {
                put("name", PHONE_TASK)
                put(
                    "description",
                    "Ask the user's phone agent to operate the phone or an app for them (open an app, play music, send a message, " +
                        "set an alarm). Use it only when the user asks you to do something on their phone, not for questions about " +
                        "how to do it. The agent asks the user to confirm calls, messages, email and alarms.",
                )
                putJsonObject("parameters") {
                    put("type", "OBJECT")
                    putJsonObject("properties") {
                        putJsonObject(PHONE_TASK_ARG) {
                            put("type", "STRING")
                            put("description", "The task in the user's words, complete enough to act on.")
                        }
                    }
                    putJsonArray("required") { add(PHONE_TASK_ARG) }
                }
            }
        }
        return if (functions.isEmpty()) null else buildJsonArray { addJsonObject { put("functionDeclarations", functions) } }
    }

    /** Android GeminiLiveForegroundService.onToolCall answers. */
    fun endingResponse(): JsonObject = buildJsonObject { put("result", "ending") }

    fun unavailableResponse(message: String): JsonObject = buildJsonObject {
        put("result", "unavailable")
        put("message", message)
    }

    fun errorResponse(message: String): JsonObject = buildJsonObject {
        put("result", "error")
        put("message", message)
    }
}
