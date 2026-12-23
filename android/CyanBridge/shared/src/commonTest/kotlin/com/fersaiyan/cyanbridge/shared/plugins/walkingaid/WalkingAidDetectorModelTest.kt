package com.fersaiyan.cyanbridge.shared.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.WalkingAidYolox
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.YoloxDecoder
import com.fersaiyan.cyanbridge.shared.litert.LiteRtAccelerator
import com.fersaiyan.cyanbridge.shared.litert.LiteRtGpuPrecision
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelRunner
import com.fersaiyan.cyanbridge.shared.litert.LiteRtSession
import kotlin.test.Test
import kotlin.test.assertEquals

class WalkingAidDetectorModelTest {
    private class FakeRunner(val gpuOutput: (FloatArray) -> FloatArray, override val gpuAvailable: Boolean = true) : LiteRtModelRunner {
        val open = mutableListOf<LiteRtAccelerator>()

        override fun open(path: String, accelerator: LiteRtAccelerator, precision: LiteRtGpuPrecision?, cacheDir: String?): LiteRtSession {
            open += accelerator
            return object : LiteRtSession {
                override val accelerator = accelerator
                override fun run(input: FloatArray): List<FloatArray> {
                    val right = FloatArray(8) { input[it * 97] + 0.1f }
                    return listOf(if (accelerator == LiteRtAccelerator.GPU) gpuOutput(right) else right)
                }
                override fun close() {
                    open -= accelerator
                }
            }
        }
    }

    @Test
    fun aGpuIsOnlyUsedWhenItAgreesWithTheCpu() {
        fun chosen(runner: FakeRunner, allowed: Boolean = true): LiteRtAccelerator {
            val session = WalkingAidDetectorModel.open(runner, "model", null, allowed)
            assertEquals(listOf(session.accelerator), runner.open, "only the chosen one stays open")
            return session.accelerator
        }
        assertEquals(LiteRtAccelerator.GPU, chosen(FakeRunner({ it })))
        assertEquals(LiteRtAccelerator.CPU, chosen(FakeRunner({ FloatArray(it.size) })), "all zeros: nothing would ever be detected")
        assertEquals(LiteRtAccelerator.CPU, chosen(FakeRunner({ FloatArray(it.size) { Float.NaN } })))
        assertEquals(LiteRtAccelerator.CPU, chosen(FakeRunner({ error("Metal is not available") })))
        assertEquals(LiteRtAccelerator.CPU, chosen(FakeRunner({ it }), allowed = false))
        assertEquals(LiteRtAccelerator.CPU, chosen(FakeRunner({ it }, gpuAvailable = false)))
    }

    @Test
    fun framesAreLetterboxedTopLeftOnGrey() {
        val (input, box) = WalkingAidYolox.input(IntArray(640 * 480) { 0xFF00FF00.toInt() }, 640, 480)
        assertEquals(YoloxDecoder.Letterbox(416, 312), box)
        fun pixel(x: Int, y: Int) = input.copyOfRange((y * 416 + x) * 3, (y * 416 + x) * 3 + 3).toList()
        assertEquals(listOf(0f, 1f, 0f), pixel(0, 0))
        assertEquals(listOf(0f, 1f, 0f), pixel(415, 311))
        assertEquals(List(3) { 114 / 255f }, pixel(0, 312))
    }
}
