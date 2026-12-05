package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds with the NPU runtime AAR: LiteRT 2.x CompiledModel with this phone's vendor dispatch library. */
object LiteRtNpuModelFactory {
    const val AVAILABLE = true

    /**
     * [highPerformance]: on Qualcomm, vote the Hexagon NPU to HIGH_PERFORMANCE for as long as the model is open. At the
     * default vote LiteRT runs the NPU at low clocks: Device Run 2026-12-01, Parakeet encoder on the S24 Ultra 154-205 ms
     * default vs 34 ms high performance per 5 s window, same outputs (S23U 49, S25 32, S26 30 ms). The Kotlin options
     * have no per-inference (auto) vote, so models that stay open while idle should pass false. Other vendors ignore it
     * (MediaTek's turbo mode changed nothing on MT6989).
     */
    fun open(context: Context, modelPath: String, highPerformance: Boolean = true): LiteRtNpuModel {
        val status = LiteRtNpuSupport.status(context)
        val env = Environment.create(
            mapOf(
                Environment.Option.DispatchLibraryDir to LiteRtNpuSupport.dispatchDir(context, status),
            ),
        )
        val options = CompiledModel.Options(Accelerator.NPU).apply {
            if (highPerformance && status.vendor == LiteRtNpuSupport.Vendor.QUALCOMM) {
                qualcommOptions = CompiledModel.QualcommOptions(
                    htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.HIGH_PERFORMANCE,
                )
            }
        }
        val model = try {
            CompiledModel.create(modelPath, options, env)
        } catch (error: Exception) {
            env.close()
            throw error
        }
        return CompiledNpuModel(env, model)
    }
}

private class CompiledNpuModel(
    private val env: Environment,
    private val model: CompiledModel,
) : LiteRtNpuModel {
    private val inputs: List<TensorBuffer> = model.createInputBuffers()
    private val outputs: List<TensorBuffer> = model.createOutputBuffers()

    override fun run(input: ByteBuffer, inputIsFloat: Boolean, outputIsFloat: List<Boolean>): List<ByteBuffer> {
        require(inputs.size == 1) { "Expected one input, model has ${inputs.size}" }
        require(outputIsFloat.size == outputs.size) { "Expected ${outputIsFloat.size} outputs, model has ${outputs.size}" }
        input.rewind()
        if (inputIsFloat) {
            val values = FloatArray(input.remaining() / Float.SIZE_BYTES)
            input.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer().get(values)
            inputs[0].writeFloat(values)
        } else {
            val bytes = ByteArray(input.remaining())
            input.duplicate().get(bytes)
            inputs[0].writeInt8(bytes)
        }
        model.run(inputs, outputs)
        return outputs.mapIndexed { index, output ->
            if (outputIsFloat[index]) {
                val values = output.readFloat()
                ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).also {
                    it.asFloatBuffer().put(values)
                }
            } else {
                ByteBuffer.wrap(output.readInt8()).order(ByteOrder.nativeOrder())
            }
        }
    }

    override fun runTensors(inputs: List<NpuTensor>, outputTypes: List<NpuDType>): List<NpuTensor> {
        require(inputs.size == this.inputs.size) { "Expected ${this.inputs.size} inputs, got ${inputs.size}" }
        require(outputTypes.size == outputs.size) { "Expected ${outputs.size} outputs, got ${outputTypes.size}" }
        inputs.forEachIndexed { index, tensor ->
            when (tensor) {
                is NpuTensor.Floats -> this.inputs[index].writeFloat(tensor.values)
                is NpuTensor.Bytes -> this.inputs[index].writeInt8(tensor.values)
                is NpuTensor.Shorts -> this.inputs[index].writeInt16(tensor.values)
            }
        }
        model.run(this.inputs, outputs)
        return outputs.mapIndexed { index, output ->
            when (outputTypes[index]) {
                NpuDType.FLOAT32 -> NpuTensor.Floats(output.readFloat())
                NpuDType.INT8, NpuDType.UINT8 -> NpuTensor.Bytes(output.readInt8())
                NpuDType.INT16 -> NpuTensor.Shorts(output.readInt16())
            }
        }
    }

    override fun close() {
        inputs.forEach { it.close() }
        outputs.forEach { it.close() }
        model.close()
        env.close()
    }
}
