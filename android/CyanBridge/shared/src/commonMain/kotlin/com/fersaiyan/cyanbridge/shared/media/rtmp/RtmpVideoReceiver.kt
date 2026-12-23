package com.fersaiyan.cyanbridge.shared.media.rtmp

import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264ParameterSets
import com.fersaiyan.cyanbridge.shared.media.video.IncomingLiveVideo
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One TCP connection to the phone. */
interface IncomingConnection {
    /** The next bytes; null when the other side closed. Fails when the connection broke. */
    suspend fun read(): ByteArray?
    suspend fun write(bytes: ByteArray)
    fun close()
}

/** A listening TCP port on the phone. */
interface IncomingServer {
    suspend fun accept(): IncomingConnection
    fun close()
}

/**
 * The phone's end of glasses that publish their video over RTMP (Mentra Live; Android MentraRtmpIngest): one publisher
 * with the session's stream key, its H.264 as decodable pictures. Other connections, such as the glasses' reachability
 * probe, never disturb the publisher, and a new publisher with the key replaces the old one, which is what the glasses do
 * when they reconnect. It must run ([start]) before the glasses are told to publish: they wait for its answers.
 *
 * [scope] must not run two tasks at once.
 */
class RtmpVideoReceiver(
    private val server: IncomingServer,
    private val streamKey: String,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) : IncomingLiveVideo {
    private val jobs = Job(scope.coroutineContext[Job])
    private val pictures = Channel<H264AccessUnit>(MAX_WAITING_PICTURES)
    private var publisher: IncomingConnection? = null
    private var config: AvcDecoderConfig? = null
    private var waitingForKeyframe = true

    /** A codec the glasses sent that cannot be shown (for example HEVC). */
    private var unsupported: String? = null
    private var published = false

    fun start() {
        scope.launch(jobs) {
            while (isActive) {
                val connection = try {
                    server.accept()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    log("The stream receiver does not accept connections any more: ${error.message}")
                    pictures.close(error)
                    return@launch
                }
                scope.launch(jobs) { serve(connection) }
            }
        }
    }

    fun close() {
        jobs.cancelChildren()
        jobs.cancel()
        server.close()
        pictures.cancel()
    }

    override suspend fun play(onPicture: (H264AccessUnit) -> Unit): Nothing {
        var limitMs = FIRST_PICTURE_TIMEOUT_MS
        while (true) {
            val picture = withTimeoutOrNull(limitMs) { pictures.receive() }
                ?: throw IllegalStateException(
                    when {
                        limitMs == STALL_TIMEOUT_MS -> "the glasses' video stopped arriving"
                        unsupported != null -> "the glasses sent $unsupported"
                        published -> "no H.264 keyframe arrived"
                        else -> "the glasses never connected to this phone"
                    },
                )
            limitMs = STALL_TIMEOUT_MS
            onPicture(picture)
        }
    }

    private suspend fun serve(connection: IncomingConnection) {
        val session = RtmpPublishSession(streamKey, nowMs = clock)
        var accepted = false
        // A probe or a stranger may keep its connection open and silent.
        val idle = scope.launch(jobs) {
            delay(PUBLISH_TIMEOUT_MS)
            if (!accepted) connection.close()
        }
        try {
            while (true) {
                val data = connection.read() ?: break
                val output = session.receive(data)
                if (output.reply.isNotEmpty()) connection.write(output.reply)
                for (event in output.events) {
                    when (event) {
                        is RtmpPublishEvent.PublishStarted -> {
                            accepted = true
                            takeOver(connection)
                        }
                        is RtmpPublishEvent.Video -> if (publisher === connection) onVideo(event)
                        is RtmpPublishEvent.Rejected -> log("Refused a publisher: ${event.reason}")
                        RtmpPublishEvent.Unpublished -> log("The glasses stopped publishing")
                        is RtmpPublishEvent.Connected, is RtmpPublishEvent.Metadata, is RtmpPublishEvent.Audio -> Unit
                    }
                }
                if (output.shouldClose) break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (accepted) log("The publisher dropped: ${error.message}")
        } finally {
            idle.cancel()
            connection.close()
            if (publisher === connection) publisher = null
        }
    }

    private fun takeOver(connection: IncomingConnection) {
        log("The glasses publish${if (published) " again" else ""}")
        published = true
        publisher?.takeIf { it !== connection }?.close()
        publisher = connection
        // Decoding must start again at a keyframe.
        waitingForKeyframe = true
    }

    private fun onVideo(event: RtmpPublishEvent.Video) {
        val packet = try {
            FlvVideoTag.parse(event.payload)
        } catch (error: RtmpProtocolException) {
            return log("Dropped a malformed picture: ${error.message}")
        }
        when (packet) {
            is FlvVideoPacket.AvcSequenceHeader -> config = packet.config
            FlvVideoPacket.EndOfSequence -> waitingForKeyframe = true
            is FlvVideoPacket.Unsupported -> if (unsupported == null && packet.description.contains("codec")) {
                unsupported = packet.description
                log("The glasses stream ${packet.description}, which cannot be shown")
            }
            is FlvVideoPacket.AvcFrame -> frame(event.timestamp, packet)
        }
    }

    private fun frame(timestampMs: Long, packet: FlvVideoPacket.AvcFrame) {
        val config = config ?: return
        val units = try {
            AvcNal.splitAvcc(packet.data, config.nalLengthSize)
        } catch (error: RtmpProtocolException) {
            waitingForKeyframe = true
            return log("Dropped a malformed picture: ${error.message}")
        }
        if (units.isEmpty()) return
        val keyframe = packet.keyframe || units.any { AvcNal.type(it) == AvcNal.TYPE_IDR }
        if (waitingForKeyframe && !keyframe) return
        val picture = H264AccessUnit(units, timestampMs * RTP_TICKS_PER_MS, keyframe, H264ParameterSets(config.sps.first(), config.pps))
        // Nobody plays yet, or the decoder fell behind: go on with the newest keyframe instead of growing late.
        waitingForKeyframe = false
        if (pictures.trySend(picture).isSuccess) return
        while (pictures.tryReceive().isSuccess) Unit
        waitingForKeyframe = !keyframe
        if (keyframe) pictures.trySend(picture)
    }

    private companion object {
        /** Eight seconds at the 15 pictures a second the app asks for. */
        const val MAX_WAITING_PICTURES = 120
        const val FIRST_PICTURE_TIMEOUT_MS = 20_000L
        const val STALL_TIMEOUT_MS = 10_000L
        const val PUBLISH_TIMEOUT_MS = 15_000L
        const val RTP_TICKS_PER_MS = 90L
    }
}
