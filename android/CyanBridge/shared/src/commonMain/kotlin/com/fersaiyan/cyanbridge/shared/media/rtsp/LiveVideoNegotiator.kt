package com.fersaiyan.cyanbridge.shared.media.rtsp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the glasses said when they were asked for a video profile. */
sealed interface LiveVideoAnswer {
    /** They have the control. [before]: what they streamed until now; [now]: what they stream from here on. */
    data class Streaming(val before: LiveVideoProfile, val now: LiveVideoProfile) : LiveVideoAnswer

    /** They answered, but have no such control (stock firmware). */
    data object Unsupported : LiveVideoAnswer

    /** No connection or no usable answer in time. */
    data object NoAnswer : LiveVideoAnswer
}

/**
 * Asks HeyCyan glasses for a [LiveVideoProfile] on a short connection of its own, before the stream is opened
 * (Android: GlassesRtspRelay.negotiateVideo). Whatever goes wrong, the stream can be opened afterwards as it is.
 *
 * The glasses set up their encoder anew between a SET_PARAMETER and its reply. A stop, or the end of the time, waits for
 * that reply ([SET_REPLY_LIMIT_MS] at most) before the connection closes and live mode is ended: glasses that were stopped
 * around that moment seem to have left their camera on (2026-12-23).
 */
internal class LiveVideoNegotiator(
    private val openSocket: () -> RtspSocket,
    private val log: (String) -> Unit = {},
) {
    suspend fun ask(url: String, wanted: LiveVideoProfile): LiveVideoAnswer {
        val socket = openSocket()
        var answer: LiveVideoAnswer = LiveVideoAnswer.NoAnswer
        try {
            withTimeoutOrNull(TOTAL_LIMIT_MS) { Conversation(socket).run(RtspEndpoint.parse(url), wanted) { answer = it } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log("live video control failed (${error.message}); opening the stream as it is")
        } finally {
            socket.close()
        }
        return answer
    }

    private inner class Conversation(private val socket: RtspSocket) : RtspStreamParser.Listener {
        private val parser = RtspStreamParser()
        private val replies = ArrayDeque<RtspMessage>()
        private var cseq = 0

        override fun onMessage(message: RtspMessage) {
            if (message.firstLine.startsWith("RTSP/")) replies += message
        }

        override fun onInterleaved(channel: Int, payload: ByteArray) = Unit

        /** [onAnswer] hears every step, so what is known when the time is up still counts. */
        suspend fun run(endpoint: RtspEndpoint, wanted: LiveVideoProfile, onAnswer: (LiveVideoAnswer) -> Unit) {
            val first = withTimeoutOrNull(ANSWER_LIMIT_MS) {
                socket.connect(endpoint.host, endpoint.port)
                exchange("GET_PARAMETER")
            }
            if (first == null) {
                log("the glasses did not answer the live video control")
                return
            }
            val before = LiveVideoControl.parseProfile(first.body)
            if (before == null) {
                log("glasses have no live video control")
                return onAnswer(LiveVideoAnswer.Unsupported)
            }
            onAnswer(LiveVideoAnswer.Streaming(before, before))
            if (wanted.sameStreamAs(before)) return
            var reply = change(before, wanted, onAnswer)
            // 503: live mode is on but the camera encoder has not started yet. The total limit ends this.
            while (reply.status == 503) {
                delay(ENCODER_RETRY_MS)
                reply = change(before, wanted, onAnswer)
            }
            val now = LiveVideoControl.parseProfile(exchange("GET_PARAMETER").body) ?: return
            log("live video ${wanted.encode()} -> ${reply.firstLine}; glasses stream ${now.encode()}")
            onAnswer(LiveVideoAnswer.Streaming(before, now))
        }

        /** SET_PARAMETER up to its reply, also when the caller was stopped meanwhile. */
        private suspend fun change(before: LiveVideoProfile, wanted: LiveVideoProfile, onAnswer: (LiveVideoAnswer) -> Unit): RtspMessage =
            withContext(NonCancellable) {
                val reply = withTimeoutOrNull(SET_REPLY_LIMIT_MS) { exchange("SET_PARAMETER", LiveVideoControl.requestBody(wanted)) }
                    ?: throw RtspException("no reply to SET_PARAMETER within $SET_REPLY_LIMIT_MS ms")
                // A 200 counts even when the time ends before the glasses confirm.
                if (reply.isOk) onAnswer(LiveVideoAnswer.Streaming(before, wanted))
                reply
            }

        private suspend fun exchange(method: String, body: ByteArray = byteArrayOf()): RtspMessage {
            val number = ++cseq
            val headers = listOf(
                "$method * RTSP/1.0", "CSeq: $number", "User-Agent: CyanBridge",
                "Content-Type: ${LiveVideoControl.CONTENT_TYPE}", "Content-Length: ${body.size}",
            )
            socket.write(RtspMessage(headers, body).bytes())
            while (true) {
                val next = replies.removeFirstOrNull()
                if (next == null) {
                    parser.feed(socket.read() ?: throw RtspException("the glasses closed the connection"), this)
                } else {
                    val answered = next.header("CSeq")?.trim()?.toIntOrNull()
                    if (answered == null || answered == number) return next
                }
            }
        }

        private val RtspMessage.status: Int? get() = firstLine.split(' ').getOrNull(1)?.toIntOrNull()
    }

    companion object {
        const val ANSWER_LIMIT_MS = 1_500L
        const val TOTAL_LIMIT_MS = 4_000L

        /** How long a stop can wait for the glasses' encoder. */
        const val SET_REPLY_LIMIT_MS = 3_000L
        private const val ENCODER_RETRY_MS = 300L
    }
}
