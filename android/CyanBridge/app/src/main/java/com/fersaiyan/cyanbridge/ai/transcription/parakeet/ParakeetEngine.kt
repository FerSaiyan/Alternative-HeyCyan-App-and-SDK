package com.fersaiyan.cyanbridge.ai.transcription.parakeet

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.transcription.diarization.SpeakerDiarization
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModel
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModelFactory
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType
import com.fersaiyan.cyanbridge.localmodels.engine.NpuTensor
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.sqrt

/**
 * Parakeet-TDT v3 speech-to-text on the phone: 5 s windows every 2.56 s ([ParakeetDecoding.windows]) through
 * [ParakeetMel], the encoder ([ParakeetModels.Plan]: NPU or CPU build) and the split TDT decoder on the CPU, merged
 * word by word. Not thread-safe; one transcription at a time.
 */
internal class ParakeetEngine private constructor(
    private val encoder: EncoderRunner,
    private val decoder: CpuSplitDecoder,
    private val vocab: List<String>,
    val kind: ParakeetModels.Encoder,
) : AutoCloseable {

    internal interface EncoderRunner : AutoCloseable {
        /** [mel] [128 * 500] -> encoder states [1024 * 63] (dim-major). */
        fun run(mel: FloatArray): FloatArray
    }

    /** Time spent in the encoder and in the decoder since this engine was opened (ns). */
    var encoderNanos = 0L
        private set
    var decoderNanos = 0L
        private set

    /** Transcribes mono 16 kHz [samples]; [onWindow] gets (done, total) after each window. */
    fun transcribe(samples: FloatArray, cancelled: () -> Boolean = { false }, onWindow: (Int, Int) -> Unit = { _, _ -> }): String =
        ParakeetDecoding.detokenize(transcribeKept(samples, cancelled, onWindow), vocab)

    /** Like [transcribe], word by word, each with the time its first token was emitted (80 ms resolution). */
    fun transcribeWords(
        samples: FloatArray,
        cancelled: () -> Boolean = { false },
        onWindow: (Int, Int) -> Unit = { _, _ -> },
    ): List<SpeakerDiarization.TimedWord> =
        transcribeKept(samples, cancelled, onWindow).mapNotNull { word ->
            ParakeetDecoding.detokenize(listOf(word), vocab).takeIf { it.isNotBlank() }
                ?.let { SpeakerDiarization.TimedWord(word.frame * FRAME_SECONDS, it) }
        }

    private fun transcribeKept(samples: FloatArray, cancelled: () -> Boolean, onWindow: (Int, Int) -> Unit): List<ParakeetDecoding.Kept> {
        val windows = ParakeetDecoding.windows(samples.size)
        val kept = ArrayList<ParakeetDecoding.Kept>()
        val buffer = FloatArray(ParakeetMel.WINDOW_SAMPLES)
        windows.forEachIndexed { k, window ->
            if (cancelled()) throw CancellationException("Parakeet transcription cancelled")
            buffer.fill(0f)
            val n = minOf(ParakeetMel.WINDOW_SAMPLES, samples.size - window.start)
            if (n > 0) System.arraycopy(samples, window.start, buffer, 0, n)
            val t0 = System.nanoTime()
            val states = encoder.run(ParakeetMel.window(buffer))
            val t1 = System.nanoTime()
            val tokens = ParakeetDecoding.greedy(states, decoder)
            encoderNanos += t1 - t0
            decoderNanos += System.nanoTime() - t1
            ParakeetDecoding.mergeWords(tokens, vocab, k, window, kept)
            onWindow(k + 1, windows.size)
        }
        return kept
    }

    override fun close() {
        runCatching { encoder.close() }
        runCatching { decoder.close() }
    }

    companion object {
        private const val TAG = "ParakeetEngine"
        private const val VOCAB_ASSET = "parakeet/parakeet_tdt_v3_vocab.txt"
        private const val CPU_THREADS = 4
        /** One encoder frame: 8x subsampling of 10 ms mel frames. */
        const val FRAME_SECONDS = 0.08

        fun loadVocab(context: Context): List<String> =
            context.assets.open(VOCAB_ASSET).bufferedReader(Charsets.UTF_8).use { r -> r.readText().split('\n').dropLastWhile { it.isEmpty() } }
                .also { check(it.size == 8192) { "Parakeet vocabulary has ${it.size} pieces, expected 8192" } }

        /**
         * Opens the installed files of [plan]. An NPU encoder that cannot be opened, or whose first output is not finite
         * or is flat, is marked broken ([ParakeetModels.markBroken]) and this throws; the next transcription uses the CPU.
         */
        fun open(context: Context, plan: ParakeetModels.Plan): ParakeetEngine {
            val vocab = loadVocab(context)
            val encoderFile = ParakeetModels.file(context, plan.encoderFile)
            val decoder = CpuSplitDecoder(ParakeetModels.file(context, ParakeetModels.DECODER))
            val npu = plan.encoder == ParakeetModels.Encoder.NPU
            // An NPU open that kills the process (low-memory killer) cannot be caught: the mark survives and the next
            // plan picks the CPU.
            if (npu) ParakeetModels.markOpening(context, ParakeetModels.Encoder.NPU)
            val encoder = try {
                when (plan.encoder) {
                    ParakeetModels.Encoder.NPU -> NpuEncoder(LiteRtNpuModelFactory.open(context, encoderFile.path))
                    ParakeetModels.Encoder.CPU -> CpuEncoder(encoderFile)
                }.also { probe(it) }
            } catch (t: Throwable) {
                decoder.close()
                if (npu) ParakeetModels.markBroken(context, plan.encoder)
                throw t
            } finally {
                if (npu) ParakeetModels.markOpening(context, null)
            }
            Log.i(TAG, "Parakeet ready: ${plan.encoder} encoder ${encoderFile.name}")
            return ParakeetEngine(encoder, decoder, vocab, plan.encoder)
        }

        /** One silent window must give finite, non-constant encoder states. */
        private fun probe(encoder: EncoderRunner) {
            val out = encoder.run(ParakeetMel.window(FloatArray(ParakeetMel.WINDOW_SAMPLES)))
            check(out.size == ParakeetDecoding.ENC_DIM * ParakeetDecoding.ENC_FRAMES) { "encoder gave ${out.size} values" }
            var sum = 0.0; var sq = 0.0
            for (v in out) {
                check(v.isFinite()) { "encoder output is not finite" }
                sum += v; sq += v * v
            }
            val mean = sum / out.size
            check(sqrt(sq / out.size - mean * mean) > 1e-4) { "encoder output is flat" }
        }
    }

    private class NpuEncoder(private val model: LiteRtNpuModel) : EncoderRunner {
        override fun run(mel: FloatArray): FloatArray =
            (model.runTensors(listOf(NpuTensor.Floats(mel)), listOf(NpuDType.FLOAT32)).single() as NpuTensor.Floats).values

        override fun close() = model.close()
    }

    /** CPU build (int8 weights) on XNNPACK. */
    private class CpuEncoder(file: File) : EncoderRunner {
        private val env = Environment.create()
        private val model = CompiledModel.create(
            file.path,
            CompiledModel.Options(Accelerator.CPU).apply { cpuOptions = CompiledModel.CpuOptions(numThreads = CPU_THREADS) },
            env,
        )
        private val inputs: List<TensorBuffer> = model.createInputBuffers()
        private val outputs: List<TensorBuffer> = model.createOutputBuffers()

        override fun run(mel: FloatArray): FloatArray {
            inputs[0].writeFloat(mel)
            model.run(inputs, outputs)
            return outputs[0].readFloat()
        }

        override fun close() {
            (inputs + outputs).forEach { it.close() }
            model.close()
            env.close()
        }
    }

    /**
     * The split TDT decoder on the CPU, one file with three signatures sharing the weights: enc_proj (encoder [1,1024,63]
     * -> enc [1,63,640], once per window), pred (token, h, c -> pred [1,640], h_out, c_out, per emitted token) and joint
     * (enc_t [1,640], pred -> logits [1,8198], per decoded frame).
     */
    private class CpuSplitDecoder(file: File) : ParakeetDecoding.TdtDecoder, AutoCloseable {
        private val env = Environment.create()
        private val model = CompiledModel.create(
            file.path,
            CompiledModel.Options(Accelerator.CPU).apply { cpuOptions = CompiledModel.CpuOptions(numThreads = 2) },
            env,
        )
        private fun inputs(sig: String, vararg names: String) = names.associateWith { model.createInputBuffer(it, sig) }
        private fun outputs(sig: String, vararg names: String) = names.associateWith { model.createOutputBuffer(it, sig) }
        private val encIn = inputs(ENC, "encoder")
        private val encOut = outputs(ENC, "enc")
        private val predIn = inputs(PRED, "token", "h", "c")
        private val predOut = outputs(PRED, "pred", "h_out", "c_out")
        private val jointIn = inputs(JOINT, "enc_t", "pred")
        private val jointOut = outputs(JOINT, "logits")
        private val token = IntArray(1)
        private val frame = FloatArray(ParakeetDecoding.PRED)
        private var enc = FloatArray(0)
        private var writtenPred: FloatArray? = null // a blank keeps the prediction: written once, reused per frame

        override fun start(encoder: FloatArray) {
            encIn.getValue("encoder").writeFloat(encoder)
            model.run(encIn, encOut, ENC)
            enc = encOut.getValue("enc").readFloat()
        }

        override fun predict(token: Int, h: FloatArray, c: FloatArray): ParakeetDecoding.Prediction {
            this.token[0] = token
            predIn.getValue("token").writeInt(this.token)
            predIn.getValue("h").writeFloat(h)
            predIn.getValue("c").writeFloat(c)
            model.run(predIn, predOut, PRED)
            return ParakeetDecoding.Prediction(
                predOut.getValue("pred").readFloat(), predOut.getValue("h_out").readFloat(), predOut.getValue("c_out").readFloat(),
            )
        }

        override fun joint(frame: Int, pred: FloatArray): FloatArray {
            System.arraycopy(enc, frame * ParakeetDecoding.PRED, this.frame, 0, ParakeetDecoding.PRED)
            jointIn.getValue("enc_t").writeFloat(this.frame)
            if (writtenPred !== pred) {
                jointIn.getValue("pred").writeFloat(pred)
                writtenPred = pred
            }
            model.run(jointIn, jointOut, JOINT)
            return jointOut.getValue("logits").readFloat()
        }

        override fun close() {
            (encIn.values + encOut.values + predIn.values + predOut.values + jointIn.values + jointOut.values).forEach { it.close() }
            model.close()
            env.close()
        }

        private companion object {
            const val ENC = "enc_proj"
            const val PRED = "pred"
            const val JOINT = "joint"
        }
    }
}
