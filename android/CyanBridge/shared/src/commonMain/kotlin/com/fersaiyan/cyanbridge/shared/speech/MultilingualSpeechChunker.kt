package com.fersaiyan.cyanbridge.shared.speech

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Incrementally turns model output into speech-sized phrases. It is deliberately locale-neutral:
 * boundaries come from Unicode punctuation and surrounding text rather than an abbreviation list.
 *
 * Both apps speak answers through it (Android: StreamingSpeechSessionManager; iOS: IosStreamingSpeech), with
 * [StreamingTextNormalizer] applied to every chunk. Lengths are counted in code points.
 */
class MultilingualSpeechChunker(
    private val config: SpeechChunkingConfig = SpeechChunkingConfig(),
    /** Runs the idle flush and the sentence-end confirmation timers. */
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    private val onChunkReady: (sessionId: Long, text: String) -> Unit,
) {
    data class Metrics(
        var acceptedCandidateBoundaries: Int = 0,
        var rejectedCandidateBoundaries: Int = 0,
        var timeoutFlushes: Int = 0,
    )

    private data class Boundary(
        val punctuationIndex: Int,
        val endIndex: Int,
        val punctuation: Char,
    )

    private val lock = SynchronizedObject()
    private val buffer = StringBuilder()
    private val accumulatedCallbackText = StringBuilder()
    val metrics = Metrics()

    private var firstChunk = true
    private var activeSessionId = 0L
    private var bufferVersion = 0L
    private var candidateJob: Job? = null
    private var candidateEndIndex = -1
    private var idleJob: Job? = null

    fun startSession(sessionId: Long) {
        synchronized(lock) {
            resetInternal()
            activeSessionId = sessionId
        }
    }

    /**
     * Accepts either a delta or a cumulative callback. LiteRT and remote backends have historically
     * differed here, so only a previously unseen suffix is appended when possible.
     */
    fun append(rawInput: String, sessionId: Long = activeSessionId) {
        synchronized(lock) {
            if (sessionId != activeSessionId || rawInput.isEmpty()) return
            val delta = extractNewTextDelta(rawInput)
            if (delta.isEmpty()) return

            buffer.append(delta)
            bufferVersion++
            ensureIdleTimer()
            evaluateBuffer(forceFlush = false)
        }
    }

    fun finish(sessionId: Long = activeSessionId) {
        synchronized(lock) {
            if (sessionId != activeSessionId) return
            cancelTimers()
            flushRemaining()
        }
    }

    fun reset() {
        synchronized(lock) {
            resetInternal()
            activeSessionId = 0L
        }
    }

    private fun extractNewTextDelta(input: String): String {
        val previous = accumulatedCallbackText.toString()
        return when {
            previous.isEmpty() -> input.also { accumulatedCallbackText.append(it) }
            input == previous || previous.startsWith(input) -> ""
            input.startsWith(previous) -> input.substring(previous.length).also { accumulatedCallbackText.append(it) }
            else -> input.also { accumulatedCallbackText.append(it) }
        }
    }

    private fun resetInternal() {
        cancelTimers()
        buffer.clear()
        accumulatedCallbackText.clear()
        firstChunk = true
        bufferVersion++
        candidateEndIndex = -1
        metrics.acceptedCandidateBoundaries = 0
        metrics.rejectedCandidateBoundaries = 0
        metrics.timeoutFlushes = 0
    }

    private fun cancelTimers() {
        candidateJob?.cancel()
        candidateJob = null
        idleJob?.cancel()
        idleJob = null
    }

    /** One idle worker per active session, rather than one coroutine per model fragment. */
    private fun ensureIdleTimer() {
        if (idleJob?.isActive == true) return
        val sessionId = activeSessionId
        var observedVersion = bufferVersion
        idleJob = scope.launch {
            while (true) {
                delay(if (firstChunk) config.firstChunkIdleFlushMs else config.normalChunkIdleFlushMs)
                synchronized(lock) {
                    if (sessionId != activeSessionId) return@launch
                    if (observedVersion == bufferVersion) {
                        if (buffer.isNotEmpty()) {
                            metrics.timeoutFlushes++
                            evaluateBuffer(forceFlush = true)
                        }
                        return@launch
                    }
                    observedVersion = bufferVersion
                }
            }
        }
    }

    private fun evaluateBuffer(forceFlush: Boolean) {
        val text = buffer.toString()
        if (text.isBlank()) return

        val minCodePoints = if (firstChunk) config.firstChunkMinCodePoints else config.normalChunkMinCodePoints
        val currentCodePoints = codePointCount(text)
        if (currentCodePoints >= config.hardChunkMaxCodePoints) {
            flushAt(findBestSplitIndex(text, config.preferredChunkMaxCodePoints))
            return
        }

        for (boundary in strongBoundaries(text)) {
            when (boundaryDisposition(text, boundary, forceFlush)) {
                BoundaryDisposition.CONFIRMED -> {
                    metrics.acceptedCandidateBoundaries++
                    flushAt(boundary.endIndex)
                    return
                }
                BoundaryDisposition.WAIT -> {
                    scheduleCandidateConfirmation(boundary)
                    return
                }
                BoundaryDisposition.INTERNAL -> {
                    metrics.rejectedCandidateBoundaries++
                }
            }
        }

        // The first audible output optimizes for latency rather than perfect sentence prosody.
        // Once a useful short clause has arrived, a comma/colon/semicolon/dash is a safe place to
        // start speaking while the model continues generating the rest of the answer.
        val wholeFirstSentence = firstChunk && config.firstChunk == FirstChunkPolicy.WHOLE_SENTENCE
        if (firstChunk && config.firstChunk == FirstChunkPolicy.CLAUSE) {
            findLastSoftBoundary(text)?.let { boundary ->
                val prefix = text.substring(0, boundary.endIndex)
                if (codePointCount(prefix) >= minCodePoints) {
                    flushAt(boundary.endIndex)
                    return
                }
            }
        }
        // Words as they arrive: everything up to the last complete word, once a few words are there.
        if (firstChunk && config.firstChunk == FirstChunkPolicy.WORDS) {
            val end = lastWordEnd(text)
            if (end > 0 && codePointCount(text.substring(0, end)) >= minCodePoints) {
                flushAt(end)
                return
            }
        }

        val preferredMax = if (firstChunk) {
            config.firstChunkPreferredMaxCodePoints
        } else {
            config.preferredChunkMaxCodePoints
        }
        if (currentCodePoints >= preferredMax && !wholeFirstSentence) {
            findLastSoftBoundary(text)?.let {
                flushAt(it.endIndex)
                return
            }
        }

        // A pause in tokens does not cut the first sentence in WHOLE_SENTENCE; finish() still speaks it all.
        if (forceFlush && currentCodePoints >= minCodePoints && !wholeFirstSentence) {
            flushRemaining()
        }
    }

    /** The end of the last complete word: the start of the whitespace after it, or 0 when there is none yet. */
    private fun lastWordEnd(text: String): Int {
        var index = text.length - 1
        while (index > 0 && !text[index].isWhitespace()) index--
        while (index > 0 && text[index - 1].isWhitespace()) index--
        return if (index > 0 && text[index].isWhitespace()) index else 0
    }

    private enum class BoundaryDisposition { CONFIRMED, WAIT, INTERNAL }

    private fun boundaryDisposition(text: String, boundary: Boundary, forceFlush: Boolean): BoundaryDisposition {
        val punctuation = boundary.punctuation
        if (punctuation == '。' || punctuation == '！' || punctuation == '？' || punctuation == '\n' || punctuation == '\r') {
            return BoundaryDisposition.CONFIRMED
        }
        if (punctuation == '!' || punctuation == '?') {
            return BoundaryDisposition.CONFIRMED
        }
        if (punctuation != '.') return BoundaryDisposition.INTERNAL

        val next = text.getOrNull(boundary.endIndex)
        if (next == null) return if (forceFlush) BoundaryDisposition.CONFIRMED else BoundaryDisposition.WAIT
        if (next.isLetterOrDigit()) return BoundaryDisposition.INTERNAL // decimal, version, URL, filename, acronym
        if (isAcronymOrDottedIdentifier(text, boundary.punctuationIndex)) return BoundaryDisposition.INTERNAL
        if (isNumberedListMarker(text, boundary.punctuationIndex)) return BoundaryDisposition.INTERNAL

        val nextContent = nextNonWhitespace(text, boundary.endIndex)
            ?: return if (forceFlush) BoundaryDisposition.CONFIRMED else BoundaryDisposition.WAIT
        val wordLength = wordLengthBefore(text, boundary.punctuationIndex)
        // A short leading token before a capitalized name is more likely an initial/title than a
        // sentence. This is script-neutral and only defers; the later real boundary still wins.
        if (wordLength in 1..3 && nextContent.isUpperCase()) return BoundaryDisposition.INTERNAL
        return BoundaryDisposition.CONFIRMED
    }

    private fun scheduleCandidateConfirmation(boundary: Boundary) {
        if (candidateEndIndex == boundary.endIndex && candidateJob?.isActive == true) return
        candidateJob?.cancel()
        candidateEndIndex = boundary.endIndex
        val sessionId = activeSessionId
        candidateJob = scope.launch {
            delay(config.candidateBoundaryDelayMs)
            synchronized(lock) {
                if (sessionId != activeSessionId || buffer.length < boundary.endIndex) return@synchronized
                candidateJob = null
                candidateEndIndex = -1

                val noLaterText = buffer.length == boundary.endIndex
                val minCodePoints = if (firstChunk) config.firstChunkMinCodePoints else config.normalChunkMinCodePoints
                if (noLaterText && codePointCount(buffer.toString()) < minCodePoints) {
                    // Tiny fragments such as "Dr." are too ambiguous to speak immediately.
                    return@synchronized
                }

                // Re-evaluate with later context when available. If the model paused at a useful
                // sentence boundary, confirm it after the short candidate delay instead of waiting
                // for the much longer idle flush.
                evaluateBuffer(forceFlush = noLaterText)
            }
        }
    }

    private fun strongBoundaries(text: String): List<Boundary> {
        val boundaries = ArrayList<Boundary>()
        for (index in text.indices) {
            val c = text[index]
            if (!isStrongPunctuation(c)) continue
            var end = index + 1
            while (end < text.length && isClosingPunctuation(text[end])) end++
            boundaries += Boundary(index, end, c)
        }
        return boundaries
    }

    private fun findLastSoftBoundary(text: String): Boundary? {
        for (index in text.indices.reversed()) {
            if (!isSoftPunctuation(text[index])) continue
            var end = index + 1
            while (end < text.length && isClosingPunctuation(text[end])) end++
            return Boundary(index, end, text[index])
        }
        return null
    }

    private fun flushAt(index: Int) {
        if (index <= 0) return
        emitChunk(buffer.substring(0, index))
        buffer.deleteRange(0, index)
        bufferVersion++
        candidateJob?.cancel()
        candidateJob = null
        candidateEndIndex = -1
        if (buffer.isNotEmpty()) evaluateBuffer(forceFlush = false)
    }

    private fun flushRemaining() {
        emitChunk(buffer.toString())
        buffer.clear()
        bufferVersion++
    }

    private fun emitChunk(rawChunk: String) {
        val chunk = rawChunk.trim()
        if (chunk.isEmpty()) return
        firstChunk = false
        onChunkReady(activeSessionId, chunk)
    }

    private fun findBestSplitIndex(text: String, preferredCodePoints: Int): Int {
        val limit = offsetOfCodePoints(text, preferredCodePoints.coerceAtMost(codePointCount(text)))
        for (index in limit - 1 downTo 0) {
            if (isStrongPunctuation(text[index]) || isSoftPunctuation(text[index])) return index + 1
        }
        for (index in limit - 1 downTo 0) {
            if (text[index].isWhitespace()) return index + 1
        }
        return limit
    }

    private fun isAcronymOrDottedIdentifier(text: String, periodIndex: Int): Boolean {
        var start = periodIndex - 1
        while (start >= 0 && !text[start].isWhitespace()) start--
        val token = text.substring(start + 1, periodIndex + 1)
        return token.count { it == '.' } >= 2 || token.contains('@') || token.contains('/')
    }

    private fun isNumberedListMarker(text: String, periodIndex: Int): Boolean {
        var start = periodIndex - 1
        while (start >= 0 && text[start].isDigit()) start--
        return start + 1 < periodIndex && (start < 0 || text[start].isWhitespace())
    }

    private fun wordLengthBefore(text: String, periodIndex: Int): Int {
        var start = periodIndex - 1
        while (start >= 0 && text[start].isLetter()) start--
        return periodIndex - start - 1
    }

    private fun nextNonWhitespace(text: String, start: Int): Char? {
        for (index in start until text.length) {
            if (!text[index].isWhitespace()) return text[index]
        }
        return null
    }

    private fun isStrongPunctuation(c: Char) = c in STRONG_PUNCTUATION
    private fun isSoftPunctuation(c: Char) = c in SOFT_PUNCTUATION
    private fun isClosingPunctuation(c: Char) = c in CLOSING_PUNCTUATION

    private companion object {
        val STRONG_PUNCTUATION = charArrayOf('.', '!', '?', '。', '！', '？', '\n', '\r')
        val SOFT_PUNCTUATION = charArrayOf(',', ';', ':', '，', '；', '：', '—', '–')
        val CLOSING_PUNCTUATION = charArrayOf('"', '\'', ')', ']', '}', '》', '」', '』', '”', '’')
    }
}
