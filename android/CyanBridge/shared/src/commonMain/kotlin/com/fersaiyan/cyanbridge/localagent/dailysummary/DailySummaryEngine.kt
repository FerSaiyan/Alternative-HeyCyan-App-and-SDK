package com.fersaiyan.cyanbridge.localagent.dailysummary

import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextRoute
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextSkipped
import com.fersaiyan.cyanbridge.shared.ai.ErrorReplyText
import com.fersaiyan.cyanbridge.shared.ai.VoiceQueryDetails
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout
import com.fersaiyan.cyanbridge.shared.dailyfacts.parseMarkdownFacts
import com.fersaiyan.cyanbridge.shared.format.formatLocalDate
import com.fersaiyan.cyanbridge.shared.format.formatLocalDateTime
import com.fersaiyan.cyanbridge.shared.json.optBoolean
import com.fersaiyan.cyanbridge.shared.json.optLong
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlinx.coroutines.CancellationException

/** The memory files and models behind the daily summary, on each platform. Paths are [LocalAgentMemoryLayout]'s. */
interface DailySummaryHost {
    /** The on-device provider answers chats: events become bullets on the phone, and an update is merged without a model. */
    val usesLocalProvider: Boolean

    /** The provider's name in the run history: "local_models" or "cli_relay". */
    fun providerHint(): String

    /** Where this summary may be written now. The cloud only when the user's settings allow it; never a fallback. */
    fun route(): BackgroundTextRoute

    fun ensureSeedFiles()
    fun exists(path: String): Boolean
    fun read(path: String): String
    fun write(path: String, text: String)
    fun readScreenCaptureLines(date: String, maxLines: Int): List<String>
    fun appendDraftFacts(date: String, facts: List<String>)

    fun bulletPrompt(): String
    fun maxTokensPerBullet(): Int

    /** The on-device model at background priority. */
    suspend fun localReply(prompt: String, maxTokens: Int? = null, onToken: (String) -> Unit = {}): String
    suspend fun cloudReply(prompt: String): Result<VoiceQueryDetails>

    /**
     * What a host that cannot read the screen (iPhone) knows about the day besides the confirmed facts, one line each;
     * null on hosts with screen captures. With it every summary is written anew from everything there is.
     */
    fun dayNotes(date: String): List<String>? = null
}

/** Nothing was saved for the day, so there is nothing a summary could be made of. */
class DailySummaryNothingSaved : IllegalStateException("Nothing saved for this day yet")

/** The run stopped for power or foreground work and goes on later from its checkpoints. */
class DailySummaryDeferredException : IllegalStateException("Daily summary paused for power or foreground work")

/** Writes the day's summary from the confirmed facts and what the phone recorded (Android and iOS). */
class DailySummaryEngine(
    private val host: DailySummaryHost,
    /** SHA-256 of UTF-8 text as lower-case hex: the key of a finished bullet. */
    sha256Hex: (String) -> String,
) {
    private val checkpoints = DailyBulletCheckpointStore(host::read, host::write, sha256Hex)

    private data class ProviderResponse(
        val text: String,
        val metrics: DailySummaryRunHistory.RunMetrics,
    )

    private data class ScreenCaptureEvent(
        val tsMs: Long,
        val packageName: String,
        val text: String,
    )

    private data class EventBullet(
        val tsMs: Long,
        val packageName: String,
        val bullet: String,
    )

    data class BulletProgress(
        val done: Int,
        val total: Int,
    )

    private data class Input(
        val date: String,
        val confirmedFacts: String,
        val previousSummary: String?,
        val newScreenSnippets: String,
        val screenEvents: List<ScreenCaptureEvent>,
        val processedCaptureMaxTsMs: Long,
        val isIncremental: Boolean,
        val outputPath: String,
        val dayNotes: List<String>? = null,
    )

    private fun todayString(): String = formatLocalDate(platformCurrentTimeMillis())

    fun estimateInputTokensForDate(
        date: String = todayString(),
    ): Int {
        val input = buildInputForDate(date = date)
        val prompt = buildPrompt(input)
        return DailySummaryRunHistory.estimateTokenCount(prompt)
    }

    fun estimateBulletEventsForDate(
        date: String = todayString(),
    ): Int {
        if (!host.usesLocalProvider) return 0
        val input = buildInputForDate(date = date)
        return input.screenEvents.size
    }

    private fun buildInputForDate(
        date: String = todayString(),
        maxCaptureLines: Int = 220,
        maxCharsPerCapture: Int = 1_200,
        maxTotalChars: Int = 48_000,
        forceFullRebuild: Boolean = false,
    ): Input {
        host.ensureSeedFiles()

        val confirmedFile = LocalAgentMemoryLayout.confirmedDailyFacts(date)
        if (!host.exists(confirmedFile)) {
            host.write(
                confirmedFile,
                "# Confirmed daily facts ($date)\n\n- \n",
            )
        }
        val confirmedFacts = host.read(confirmedFile).trim()

        val lastProcessedAtMs = DailySummaryPrefs.getLastCaptureProcessedAtMs(date)
        val hasExistingSummary = DailySummaryPrefs.getLastGeneratedAtMs(date) > 0L

        val dayNotes = host.dayNotes(date)
        val previousSummary = if (hasExistingSummary && !forceFullRebuild && dayNotes == null) {
            val existing = host.read(LocalAgentMemoryLayout.dailySummary(date)).trim()
            if (existing.isNotBlank() && !existing.contains("(Generate from Settings")) existing else null
        } else {
            null
        }

        val allCaptureLines = host.readScreenCaptureLines(date, maxCaptureLines * 3)
        val allEvents = parseScreenCaptureEvents(
            lines = allCaptureLines,
            maxCharsPerCapture = maxCharsPerCapture,
        )

        val newEvents = if (lastProcessedAtMs > 0L && allEvents.isNotEmpty() && previousSummary != null && !forceFullRebuild) {
            allEvents
                .filter { it.tsMs > lastProcessedAtMs }
                .takeLast(maxCaptureLines)
        } else {
            allEvents.takeLast(maxCaptureLines)
        }

        val snippets = if (newEvents.isNotEmpty()) {
            formatTailScreenCaptures(
                events = newEvents,
                maxTotalChars = maxTotalChars,
            )
        } else {
            "(no new screen captures since last summary)"
        }

        val isIncremental = lastProcessedAtMs > 0L && previousSummary != null && !forceFullRebuild

        return Input(
            date = date,
            confirmedFacts = confirmedFacts,
            previousSummary = previousSummary,
            newScreenSnippets = snippets,
            screenEvents = newEvents,
            processedCaptureMaxTsMs = newEvents.maxOfOrNull { it.tsMs } ?: 0L,
            isIncremental = isIncremental,
            outputPath = LocalAgentMemoryLayout.dailySummary(date),
            dayNotes = dayNotes,
        )
    }

    private fun parseScreenCaptureEvents(
        lines: List<String>,
        maxCharsPerCapture: Int,
    ): List<ScreenCaptureEvent> {
        if (lines.isEmpty()) return emptyList()

        val lastSeenTsByKey = HashMap<String, Long>()
        val out = ArrayList<ScreenCaptureEvent>(lines.size)

        for (line in lines) {
            val obj = runCatching { parseJsonObject(line) }.getOrNull() ?: continue
            val ts = obj.optLong("ts_ms", 0L)
            val pkg = obj.optString("package", "?").ifBlank { "?" }
            val rawText = obj.optString("text", "").trim()
            if (rawText.isBlank()) continue

            val text = rawText
                .replace(Regex("\\s+"), " ")
                .replace(Regex("[\\u0000-\\u001F]"), " ")
                .trim()
                .take(maxCharsPerCapture)
            if (!looksLikeUsefulCapture(text)) continue

            val dedupeKey = "${pkg.lowercase()}|" + text
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .take(500)
            val previousTs = lastSeenTsByKey[dedupeKey]
            if (previousTs != null && ts > 0L && previousTs > 0L && (ts - previousTs) in 0 until DEDUPE_EVENT_WINDOW_MS) {
                continue
            }
            lastSeenTsByKey[dedupeKey] = ts

            out += ScreenCaptureEvent(
                tsMs = ts,
                packageName = pkg,
                text = text,
            )
        }

        return out
    }

    private fun formatTailScreenCaptures(
        events: List<ScreenCaptureEvent>,
        maxTotalChars: Int,
    ): String {
        if (events.isEmpty()) return "(screen captures file is empty)"

        val out = StringBuilder()
        var remaining = maxTotalChars

        for (event in events) {
            if (remaining <= 0) break
            val time = if (event.tsMs > 0L) clock(event.tsMs) else "??:??"
            val row = "- [$time] ${event.packageName}: ${event.text}\n"
            if (row.length > remaining) {
                val clipped = row.take(remaining.coerceAtLeast(0))
                out.append(clipped)
                break
            }
            out.append(row)
            remaining -= row.length
        }

        val rendered = out.toString().trimEnd()
        return if (rendered.isBlank()) {
            "(screen captures existed but were mostly noisy/duplicated UI text)"
        } else {
            rendered
        }
    }

    private suspend fun prepareInputForGeneration(
        input: Input,
        onBulletProgress: ((BulletProgress) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true },
    ): Input {
        if (!host.usesLocalProvider || input.screenEvents.isEmpty()) return input

        val mergedEventBullets = buildMergedEventBulletsForLocalModel(
            date = input.date,
            events = input.screenEvents,
            onBulletProgress = onBulletProgress,
            shouldContinue = shouldContinue,
        )

        if (mergedEventBullets.isBlank()) return input
        return input.copy(newScreenSnippets = mergedEventBullets)
    }

    private suspend fun buildMergedEventBulletsForLocalModel(
        date: String,
        events: List<ScreenCaptureEvent>,
        onBulletProgress: ((BulletProgress) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true },
    ): String {
        if (events.isEmpty()) return ""

        val started = platformCurrentTimeMillis()
        val bullets = ArrayList<EventBullet>(events.size)
        var modelCalls = 0
        var processed = 0
        val finished = checkpoints.load(date)
        onBulletProgress?.invoke(BulletProgress(done = 0, total = events.size))

        for (event in events) {
            val eventKey = checkpoints.eventKey(event.tsMs, event.packageName, event.text)
            val cachedBullet = finished[eventKey]?.bullet
            val mappedBullet = if (cachedBullet != null) {
                cachedBullet
            } else if (modelCalls < MAX_LOCAL_EVENT_BULLETIZER_CALLS) {
                if (!shouldContinue()) throw DailySummaryDeferredException()
                modelCalls += 1
                runCatching {
                    val raw = host.localReply(
                        buildSingleEventBulletPrompt(event),
                        maxTokens = host.maxTokensPerBullet().takeIf { it > 0 } ?: 96,
                    )
                    parseSingleEventBullet(raw)
                }.getOrNull()
            } else {
                null
            }

            val fallbackBullet = heuristicEventBullet(event)
            val resolvedBullet = mappedBullet ?: fallbackBullet
            processed += 1
            onBulletProgress?.invoke(BulletProgress(done = processed, total = events.size))

            if (resolvedBullet.isBlank()) continue
            if (cachedBullet == null) {
                checkpoints.put(
                    date = date,
                    record = DailyBulletCheckpointStore.Record(
                        key = eventKey,
                        tsMs = event.tsMs,
                        packageName = event.packageName,
                        bullet = resolvedBullet,
                    ),
                )
            }
            bullets += EventBullet(
                tsMs = event.tsMs,
                packageName = event.packageName,
                bullet = resolvedBullet,
            )
        }

        val elapsedMs = (platformCurrentTimeMillis() - started).coerceAtLeast(1L)
        DailySummaryBulletRunHistory.record(totalBullets = events.size, totalMs = elapsedMs)

        return mergeEventBullets(bullets)
    }

    private fun buildSingleEventBulletPrompt(event: ScreenCaptureEvent): String {
        val time = if (event.tsMs > 0L) {
            clock(event.tsMs)
        } else {
            "unknown"
        }

        return host.bulletPrompt()
            .replace("\${event.packageName}", event.packageName)
            .replace("\${event.time}", time)
            .replace("\${event.text}", event.text)
    }

    private fun parseSingleEventBullet(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null

        val jsonCandidate = extractFirstJsonObject(trimmed)
        val json = jsonCandidate?.let { runCatching { parseJsonObject(it) }.getOrNull() }
        if (json != null) {
            val skip = json.optBoolean("skip", false)
            if (skip) return null
            return sanitizeEventBullet(json.optString("bullet", ""))
        }

        val firstLine = trimmed.lineSequence().firstOrNull().orEmpty()
        return sanitizeEventBullet(firstLine)
    }

    private fun extractFirstJsonObject(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }

    private fun sanitizeEventBullet(raw: String): String? {
        var text = raw.trim()
        if (text.isBlank()) return null

        text = text
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
            .removePrefix("-")
            .removePrefix("*")
            .trim()
            .removePrefix("\"")
            .removeSuffix("\"")
            .trim()

        if (text.isBlank()) return null
        if (text.length > 180) {
            text = text.take(177).trimEnd() + "..."
        }
        return text
    }

    private fun heuristicEventBullet(event: ScreenCaptureEvent): String {
        val compact = event.text
            .replace(Regex("\\s+"), " ")
            .trim()
        if (compact.isBlank()) return ""
        val snippet = if (compact.length > 120) compact.take(117).trimEnd() + "..." else compact
        return "Viewed ${event.packageName}: $snippet"
    }

    private fun mergeEventBullets(bullets: List<EventBullet>): String {
        if (bullets.isEmpty()) return ""

        val sorted = bullets.sortedBy { it.tsMs }
        val seen = HashSet<String>()
        val out = StringBuilder()
        var remaining = MAX_LOCAL_EVENT_BULLETS_CHARS
        var rendered = 0

        for (item in sorted) {
            if (remaining <= 0 || rendered >= MAX_LOCAL_EVENT_BULLETS_RENDERED) break
            val normalizedBullet = item.bullet
                .lowercase()
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (normalizedBullet.length < 8) continue

            val dedupeKey = "${item.packageName.lowercase()}|${normalizedBullet.take(260)}"
            if (!seen.add(dedupeKey)) continue

            val time = if (item.tsMs > 0L) clock(item.tsMs) else "??:??"
            val row = "- [$time] ${item.packageName}: ${item.bullet}\n"
            if (row.length > remaining) {
                out.append(row.take(remaining.coerceAtLeast(0)))
                break
            }

            out.append(row)
            remaining -= row.length
            rendered += 1
        }

        return out.toString().trimEnd()
    }

    private fun mergeIncrementalSummaryWithoutModel(
        date: String,
        previousSummary: String,
        newScreenSnippets: String,
    ): String {
        val baseSummary = previousSummary.trim()
        if (baseSummary.isBlank()) return baseSummary

        val parsedNewBullets = extractSummaryBulletsFromSnippets(newScreenSnippets)
            .take(MAX_INCREMENTAL_APPEND_BULLETS)
        if (parsedNewBullets.isEmpty()) return baseSummary

        val existingDedupe = extractExistingSummaryBulletKeys(baseSummary).toMutableSet()
        val uniqueNewBullets = parsedNewBullets.filter { b ->
            existingDedupe.add(normalizeSummaryBulletForDedupe(b))
        }
        if (uniqueNewBullets.isEmpty()) return baseSummary

        val lines = baseSummary.lines().toMutableList()
        val highlightsIndex = lines.indexOfFirst { it.trim().equals("## Highlights", ignoreCase = true) }

        if (highlightsIndex < 0) {
            val sb = StringBuilder(baseSummary)
            if (!baseSummary.endsWith('\n')) sb.append('\n')
            sb.append("\n## Highlights\n")
            uniqueNewBullets.forEach { sb.append("- ").append(it).append('\n') }
            return ensureDailySummaryHeader(sb.toString().trimEnd(), date)
        }

        var insertAt = highlightsIndex + 1
        while (insertAt < lines.size) {
            val t = lines[insertAt].trim()
            if (t.startsWith("## ")) break
            insertAt += 1
        }

        val insertion = uniqueNewBullets.map { "- $it" }
        lines.addAll(insertAt, insertion)

        val merged = lines.joinToString("\n").trimEnd()
        return ensureDailySummaryHeader(merged, date)
    }

    private fun ensureDailySummaryHeader(summary: String, date: String): String {
        val trimmed = summary.trim()
        if (trimmed.startsWith("# Daily Summary", ignoreCase = true)) return trimmed
        return "# Daily Summary ($date)\n\n$trimmed".trim()
    }

    private fun extractSummaryBulletsFromSnippets(snippets: String): List<String> {
        if (snippets.isBlank()) return emptyList()
        val out = ArrayList<String>()
        val linePattern = Regex("^- \\[(.*?)\\]\\s+([^:]+):\\s*(.+)$")

        for (line in snippets.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("- ")) continue

            val normalized = linePattern.matchEntire(trimmed)?.let { m ->
                val time = m.groupValues[1].trim()
                val pkg = m.groupValues[2].trim()
                val detail = m.groupValues[3].trim()
                "[$time] $pkg: $detail"
            } ?: trimmed.removePrefix("-").trim()

            val cleaned = normalized
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(260)
            if (cleaned.length < 10) continue
            out += cleaned
        }

        return out
    }

    private fun extractExistingSummaryBulletKeys(summary: String): Set<String> {
        if (summary.isBlank()) return emptySet()
        return summary.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("- ") }
            .map { it.removePrefix("-").trim() }
            .map { normalizeSummaryBulletForDedupe(it) }
            .filter { it.isNotBlank() }
            .toSet()
    }

    private fun normalizeSummaryBulletForDedupe(bullet: String): String {
        return bullet
            .lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(260)
    }

    private fun looksLikeUsefulCapture(text: String): Boolean {
        val clean = text.trim()
        if (clean.length < 12) return false

        val alphaNum = clean.count { it.isLetterOrDigit() }
        if (alphaNum < 8) return false

        val symbolRatio = 1.0 - (alphaNum.toDouble() / clean.length.toDouble())
        if (symbolRatio > 0.60) return false

        return true
    }

    private fun buildPrompt(input: Input): String {
        return if (input.isIncremental && input.previousSummary != null) {
            buildIncrementalPrompt(input)
        } else {
            buildFullPrompt(input)
        }
    }

    private fun buildFullPrompt(input: Input): String {
        return """
You are my personal AI assistant. Create a daily summary from the information below.

FACTS I CONFIRMED TODAY:
${input.confirmedFacts.ifBlank { "(none)" }}

${activitySection(input)}

OUTPUT FORMAT:
# Daily Summary (${input.date})

[Short first-person narrative - what you did today]

## Highlights
- [bullet 1]
- [bullet 2]
- [bullet 3]
- [bullet 4]
- [bullet 5]

## Open questions
[Only include if real uncertainties exist]

IMPORTANT:
- Do not invent facts
- Do not refuse - always produce a summary even if input is messy
- Do not apologize or say you can't help
- If uncertain, note it in "Open questions"
""".trim()
    }

    private fun activitySection(input: Input): String {
        val notes = input.dayNotes
            ?: return "SCREEN ACTIVITY (OCR from my phone - may have UI noise but meaningful content is real):\n" +
                input.newScreenSnippets.ifBlank { "(no screen captures)" }
        return "OTHER NOTES FROM TODAY (from my chats, recordings and photos; not checked by me):\n" +
            notes.joinToString("\n") { "- $it" }.take(MAX_DAY_NOTES_CHARS).ifBlank { "(none)" }
    }

    private fun buildIncrementalPrompt(input: Input): String {
        return """
You are my personal AI assistant. Your task is to UPDATE a daily summary.

CURRENT SUMMARY (keep this, just add to it):
${input.previousSummary}

NEW SCREEN ACTIVITY (add relevant items to the summary above):
${input.newScreenSnippets.ifBlank { "(no new captures since last summary)" }}

OUTPUT INSTRUCTIONS:
- Output Markdown
- Keep the "# Daily Summary (YYYY-MM-DD)" header  
- Keep existing narrative and bullets
- ADD new events from the new captures above
- If new captures contain nothing useful, just return the original summary unchanged
- NEVER refuse, NEVER say you can't, NEVER ask for more details
- If uncertain, note it briefly in "## Open questions"

Remember: You MUST output a valid summary. Do not refuse.
""".trim()
    }

    /** Writes the day's summary and returns its path in the memory folder. */
    suspend fun generateAndStore(
        date: String = todayString(),
        onBulletProgress: ((BulletProgress) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true },
    ): Result<String> {
        val forceFullRebuild = false

        return runCatching {
            val input = buildInputForDate(date, forceFullRebuild = forceFullRebuild)
            val preparedInput = prepareInputForGeneration(
                input,
                onBulletProgress = onBulletProgress,
                shouldContinue = shouldContinue,
            )
            if (input.dayNotes?.isEmpty() == true && parseMarkdownFacts(input.confirmedFacts).isEmpty()) throw DailySummaryNothingSaved()
            val isLocalProvider = host.usesLocalProvider

            if (isLocalProvider && preparedInput.screenEvents.isNotEmpty()) {
                host.appendDraftFacts(
                    date,
                    extractSummaryBulletsFromSnippets(preparedInput.newScreenSnippets),
                )
            }

            if (isLocalProvider && preparedInput.isIncremental && preparedInput.previousSummary != null) {
                val mergedSummary = mergeIncrementalSummaryWithoutModel(
                    date = date,
                    previousSummary = preparedInput.previousSummary,
                    newScreenSnippets = preparedInput.newScreenSnippets,
                )
                require(mergedSummary.isNotBlank()) { "Empty summary returned" }

                host.write(preparedInput.outputPath, mergedSummary + "\n")
                val generatedAtMs = platformCurrentTimeMillis()
                DailySummaryPrefs.setLastGeneratedAtMs(date, generatedAtMs)
                val processedAtMs = preparedInput.processedCaptureMaxTsMs
                    .takeIf { it > 0L }
                    ?: generatedAtMs
                DailySummaryPrefs.setLastCaptureProcessedAtMs(date, processedAtMs)

                val inputTokens = DailySummaryRunHistory.estimateTokenCount(preparedInput.newScreenSnippets)
                val outputTokens = DailySummaryRunHistory.estimateTokenCount(mergedSummary)
                DailySummaryRunHistory.record(
                    DailySummaryRunHistory.RunMetrics(
                        provider = "local_models_merge",
                        inputTokens = inputTokens,
                        outputTokens = outputTokens,
                        promptTokensPerSec = inputTokens.coerceAtLeast(1).toDouble(),
                        generationTokensPerSec = outputTokens.coerceAtLeast(1).toDouble(),
                        totalMs = 1L,
                    ),
                )

                return@runCatching preparedInput.outputPath
            }

            val (usedInput, providerResult) = try {
                preparedInput to generateSummary(buildPrompt(preparedInput))
            } catch (skipped: BackgroundTextSkipped) {
                throw skipped
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                val fallbackInput = buildInputForDate(
                    date = date,
                    maxCaptureLines = 50,
                    maxCharsPerCapture = 400,
                    maxTotalChars = 8_000,
                    forceFullRebuild = true,
                )
                val preparedFallbackInput = prepareInputForGeneration(
                    fallbackInput,
                    onBulletProgress = onBulletProgress,
                    shouldContinue = shouldContinue,
                )
                preparedFallbackInput to generateSummary(buildFullPrompt(preparedFallbackInput))
            }

            val summary = providerResult.text.trim()

            require(summary.isNotBlank()) { "Empty summary returned" }

            if (!isLocalProvider && usedInput.screenEvents.isNotEmpty()) {
                val summaryFacts = summary.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("- ") || it.startsWith("* ") }
                    .map { it.removePrefix("- ").removePrefix("* ").trim() }
                    .filter { it.isNotBlank() }
                    .take(MAX_INCREMENTAL_APPEND_BULLETS)
                    .toList()
                host.appendDraftFacts(date, summaryFacts)
            }

            host.write(usedInput.outputPath, summary + "\n")
            val generatedAtMs = platformCurrentTimeMillis()
            DailySummaryPrefs.setLastGeneratedAtMs(date, generatedAtMs)
            val processedAtMs = usedInput.processedCaptureMaxTsMs
                .takeIf { it > 0L }
                ?: generatedAtMs
            DailySummaryPrefs.setLastCaptureProcessedAtMs(date, processedAtMs)
            DailySummaryRunHistory.record(providerResult.metrics)

            usedInput.outputPath
        }
    }

    /**
     * On the provider chosen for chat answers ([DailySummaryHost.route]): a local model only when ready (never a cloud
     * fallback, so the day stays on the phone), the cloud only when allowed. A skip is a failure.
     */
    private suspend fun generateSummary(prompt: String): ProviderResponse =
        when (host.route()) {
            BackgroundTextRoute.LOCAL -> runLocalModels(prompt)
            BackgroundTextRoute.CLOUD -> runRelay(prompt)
            BackgroundTextRoute.SKIP -> throw BackgroundTextSkipped("No ready model for the daily summary")
        }

    private suspend fun runRelay(prompt: String): ProviderResponse {
        val details = host.cloudReply(prompt).getOrElse { err ->
            throw IllegalStateException("Pro relay unavailable (${err.message}).")
        }

        val reply = details.reply.trim()
        if (!isUsableSummaryReply(reply)) {
            throw IllegalStateException("Unable to generate daily summary from active provider.")
        }

        return ProviderResponse(
            text = reply,
            metrics = DailySummaryRunHistory.RunMetrics(
                provider = "cli_relay",
                inputTokens = details.telemetry.inputTokens,
                outputTokens = details.telemetry.outputTokens,
                promptTokensPerSec = details.telemetry.promptTokensPerSec,
                generationTokensPerSec = details.telemetry.generationTokensPerSec,
                totalMs = details.telemetry.totalMs,
            ),
        )
    }

    private suspend fun runLocalModels(prompt: String): ProviderResponse {
        val inputTokens = DailySummaryRunHistory.estimateTokenCount(prompt)
        var tokenCount = 0
        var firstTokenAtMs = 0L
        val started = platformCurrentTimeMillis()

        val reply = host.localReply(
            prompt,
            onToken = {
                if (firstTokenAtMs <= 0L) {
                    firstTokenAtMs = platformCurrentTimeMillis()
                }
                tokenCount += 1
            },
        ).trim()

        if (!isUsableSummaryReply(reply)) {
            throw IllegalStateException("Local model returned an unusable response.")
        }

        val ended = platformCurrentTimeMillis()
        val totalMs = (ended - started).coerceAtLeast(1L)
        val outputTokens = tokenCount.coerceAtLeast(DailySummaryRunHistory.estimateTokenCount(reply))
        val promptMs = if (firstTokenAtMs > started) {
            (firstTokenAtMs - started).coerceAtLeast(1L)
        } else {
            (totalMs * 0.35).toLong().coerceAtLeast(1L)
        }
        val generationMs = (totalMs - promptMs).coerceAtLeast(1L)

        return ProviderResponse(
            text = reply,
            metrics = DailySummaryRunHistory.RunMetrics(
                provider = "local_models",
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                promptTokensPerSec = inputTokens / (promptMs / 1000.0),
                generationTokensPerSec = outputTokens / (generationMs / 1000.0),
                totalMs = totalMs,
            ),
        )
    }

    private fun isUsableSummaryReply(text: String): Boolean {
        val s = text.trim()
        val lower = s.lowercase()
        if (s.isBlank()) return false
        if (ErrorReplyText.looksLikeError(s)) return false
        if (s.startsWith("Demo mode reply:", ignoreCase = true)) return false
        if (s.startsWith("Relay unavailable (", ignoreCase = true)) return false
        if (s.startsWith("Company backend is not configured", ignoreCase = true)) return false
        if (s.startsWith("I couldn't generate a reply yet.", ignoreCase = true)) return false
        if (s.startsWith("No local model is installed.", ignoreCase = true)) return false
        if (lower.startsWith("i apologize")) return false
        if (lower.startsWith("i'm sorry")) return false
        if (lower.startsWith("sorry")) return false
        if (lower.contains("i don't have any specific context")) return false
        if (lower.contains("i don't have enough information")) return false
        if (lower.contains("random lines of text")) return false
        if (lower.contains("cannot generate a summary")) return false
        if (lower.contains("please provide more details")) return false
        if (lower.contains("can't provide")) return false
        if (lower.contains("unable to provide")) return false
        if (lower.contains("don't have enough context")) return false
        if (lower.contains("not enough information")) return false
        if (lower.contains("provide more details")) return false
        if (lower.contains("what specific content")) return false
        if (lower.contains("what you're looking for")) return false
        if (lower.contains("clarify what you need")) return false
        if (lower.contains("mix of different apps")) return false
        return true
    }

    /** "HH:mm" in the phone's time zone. */
    private fun clock(tsMs: Long): String = formatLocalDateTime(tsMs).takeLast(5)

    private companion object {
        const val MAX_LOCAL_EVENT_BULLETIZER_CALLS = 80
        const val MAX_LOCAL_EVENT_BULLETS_RENDERED = 220
        const val MAX_LOCAL_EVENT_BULLETS_CHARS = 52_000
        const val MAX_INCREMENTAL_APPEND_BULLETS = 20
        const val DEDUPE_EVENT_WINDOW_MS = 8 * 60 * 1000L
        const val MAX_DAY_NOTES_CHARS = 12_000
    }
}
