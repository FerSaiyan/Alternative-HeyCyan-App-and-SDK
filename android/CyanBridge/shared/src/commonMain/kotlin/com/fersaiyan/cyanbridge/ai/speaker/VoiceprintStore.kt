package com.fersaiyan.cyanbridge.ai.speaker

/**
 * The few file operations [VoiceprintStore] needs, relative to the voiceprint directory ("pending/phrase-0.pcm").
 * The platform keeps that directory private, out of backups and off any sync.
 */
interface VoiceprintFiles {
    fun read(path: String): ByteArray?

    /** Writes [bytes] to a temporary file and renames it over [path] (parent directories are created). */
    fun writeAtomically(path: String, bytes: ByteArray)

    fun exists(path: String): Boolean

    fun delete(path: String)

    /** Moves [from] over [to]; false when it could not. */
    fun rename(from: String, to: String): Boolean

    /** File names directly inside [dir] ("" is the voiceprint directory itself). */
    fun list(dir: String): List<String>

    /** Removes [dir] and everything in it ("" removes the whole voiceprint directory). */
    fun deleteTree(dir: String)
}

/**
 * The wearer's voice profile on platforms that use the common engine (iOS): the same layout and semantics as
 * Android's VoiceEnrollmentStore. It is biometric data: the platform keeps [files] out of backups, it is never
 * synced, sent to a model provider or logged, and [deleteAll] removes every trace.
 *
 * The enrollment phrases are kept as raw 16 kHz PCM16 (little-endian) so a template can be rebuilt for another model
 * (int8 CPU vs GPU) without asking the user to enroll again. Templates use Android's binary layout (big-endian,
 * DataOutputStream), so the two stay interchangeable.
 */
class VoiceprintStore(private val files: VoiceprintFiles) {
    private fun phrase(dir: String, index: Int) = if (dir.isEmpty()) "phrase-$index.pcm" else "$dir/phrase-$index.pcm"

    /** Phrases recorded during an enrollment are pending until [complete]; an abandoned re-enrollment keeps the old profile. */
    fun savePendingPhrase(index: Int, pcm: ShortArray) = files.writeAtomically(phrase(PENDING, index), encodePcm(pcm))

    fun loadPendingPhrase(index: Int): ShortArray? = files.read(phrase(PENDING, index))?.let(::decodePcm)

    fun discardPending() = files.deleteTree(PENDING)

    fun loadPhrase(index: Int): ShortArray? = files.read(phrase("", index))?.let(::decodePcm)

    fun loadPhrases(count: Int): List<ShortArray>? = (0 until count).map { loadPhrase(it) ?: return null }

    /** Commits the pending phrases. Templates built from an earlier enrollment are discarded. */
    fun complete(info: EnrollmentInfo) {
        require((0 until info.phraseCount).all { files.exists(phrase(PENDING, it)) }) { "Missing pending phrases" }
        files.delete(INFO)
        files.list("").filter { it.startsWith("template-") || it.startsWith("phrase-") }.forEach(files::delete)
        for (i in 0 until info.phraseCount) {
            check(files.rename(phrase(PENDING, i), phrase("", i))) { "Could not commit phrase $i" }
        }
        files.deleteTree(PENDING)
        val text = buildString {
            appendLine("version=1")
            appendLine("languageTag=${info.languageTag}")
            appendLine("inputRoute=${info.inputRoute}")
            appendLine("phraseCount=${info.phraseCount}")
            appendLine("consentAtMs=${info.consentAtMs}")
            appendLine("completedAtMs=${info.completedAtMs}")
        }
        files.writeAtomically(INFO, text.encodeToByteArray())
    }

    fun info(): EnrollmentInfo? {
        val text = files.read(INFO)?.decodeToString() ?: return null
        val props = text.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("#") && '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        return runCatching {
            EnrollmentInfo(
                languageTag = props["languageTag"].orEmpty(),
                inputRoute = props["inputRoute"].orEmpty(),
                phraseCount = props.getValue("phraseCount").toInt(),
                consentAtMs = props.getValue("consentAtMs").toLong(),
                completedAtMs = props.getValue("completedAtMs").toLong(),
            )
        }.getOrNull()?.takeIf { info -> (0 until info.phraseCount).all { files.exists(phrase("", it)) } }
    }

    fun isEnrolled(): Boolean = info() != null

    fun saveTemplate(template: SpeakerTemplate) = files.writeAtomically(templatePath(template.modelId), encodeTemplate(template))

    fun loadTemplate(modelId: String): SpeakerTemplate? {
        val bytes = files.read(templatePath(modelId)) ?: return null
        return runCatching { decodeTemplate(bytes) }.getOrNull()?.takeIf { it.modelId == modelId }
    }

    /** Deletes the phrases, templates and observation log. */
    fun deleteAll() = files.deleteTree("")

    /** Appends one numbers-only row to the private calibration log, keeping the newest [limit] rows. */
    fun appendObservation(row: String, limit: Int = OBSERVATION_LOG_LIMIT) {
        runCatching {
            val lines = files.read(OBSERVATIONS)?.decodeToString()?.lines()
                ?.filter { it.isNotBlank() && !it.startsWith("timeMs,") }?.takeLast(limit - 1).orEmpty()
            files.writeAtomically(OBSERVATIONS, (listOf(OBSERVATION_HEADER) + lines + row).joinToString("\n", postfix = "\n").encodeToByteArray())
        }
    }

    private fun templatePath(modelId: String): String {
        require(modelId.matches(Regex("[A-Za-z0-9._-]+"))) { "Invalid model id" }
        return "template-$modelId.bin"
    }

    companion object {
        const val PENDING = "pending"
        const val INFO = "enrollment.properties"
        const val OBSERVATIONS = "observations.csv"
        const val OBSERVATION_HEADER = "timeMs,flow,model,score,max,windows,speechMs,verdict"
        const val OBSERVATION_LOG_LIMIT = 500
        private const val TEMPLATE_FORMAT = 1

        fun encodePcm(pcm: ShortArray): ByteArray {
            val out = ByteArray(pcm.size * 2)
            pcm.forEachIndexed { i, s ->
                out[2 * i] = (s.toInt() and 0xFF).toByte()
                out[2 * i + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
            }
            return out
        }

        fun decodePcm(bytes: ByteArray): ShortArray = ShortArray(bytes.size / 2) { i ->
            ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
        }

        /** Android's VoiceEnrollmentStore layout: DataOutputStream (big-endian), model id as writeUTF (ASCII here). */
        fun encodeTemplate(t: SpeakerTemplate): ByteArray {
            val out = BigEndianWriter()
            out.int(TEMPLATE_FORMAT)
            val id = t.modelId.encodeToByteArray()
            out.short(id.size)
            out.bytes(id)
            out.int(t.windows)
            out.int(t.minLeaveOneOut.toRawBits())
            out.long(t.createdAtMs)
            out.int(t.vector.size)
            t.vector.forEach { out.int(it.toRawBits()) }
            return out.toByteArray()
        }

        fun decodeTemplate(bytes: ByteArray): SpeakerTemplate {
            val input = BigEndianReader(bytes)
            check(input.int() == TEMPLATE_FORMAT) { "Unknown template format" }
            val id = input.bytes(input.unsignedShort()).decodeToString()
            val windows = input.int()
            val minLeaveOneOut = Float.fromBits(input.int())
            val createdAtMs = input.long()
            val vector = FloatArray(input.int()) { Float.fromBits(input.int()) }
            return SpeakerTemplate(id, vector, windows, minLeaveOneOut, createdAtMs)
        }
    }
}

private class BigEndianWriter {
    private val buffer = ArrayList<Byte>()
    fun int(v: Int) = repeat(4) { buffer += (v shr (24 - 8 * it)).toByte() }
    fun short(v: Int) = repeat(2) { buffer += (v shr (8 - 8 * it)).toByte() }
    fun long(v: Long) = repeat(8) { buffer += (v shr (56 - 8 * it)).toByte() }
    fun bytes(b: ByteArray) = b.forEach { buffer += it }
    fun toByteArray() = buffer.toByteArray()
}

private class BigEndianReader(private val data: ByteArray) {
    private var pos = 0
    private fun u8(): Int {
        check(pos < data.size) { "Truncated template" }
        return data[pos++].toInt() and 0xFF
    }
    fun int(): Int = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
    fun unsignedShort(): Int = (u8() shl 8) or u8()
    fun long(): Long = (int().toLong() shl 32) or (int().toLong() and 0xFFFFFFFFL)
    fun bytes(n: Int): ByteArray {
        check(pos + n <= data.size) { "Truncated template" }
        return data.copyOfRange(pos, pos + n).also { pos += n }
    }
}
