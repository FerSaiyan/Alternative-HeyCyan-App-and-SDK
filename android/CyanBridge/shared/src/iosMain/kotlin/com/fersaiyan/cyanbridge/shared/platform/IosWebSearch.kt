package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKNavigationResponse
import platform.WebKit.WKNavigationResponsePolicy
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.NSObject
import kotlin.coroutines.resume

/**
 * Android 2.6.0 WebSearchAssist (ai/search) on iOS: web lookups for spoken `[search]` questions with no API key. The
 * search engine's results page loads in an invisible WKWebView on the user's iPhone (their own IP, like a normal
 * search) and is read with the same page scripts as Android. Plain HTTP clients get bot challenges, so this needs a
 * real browser engine. Google is the default engine, as on Android (AssistantPrefs.QuestionRouting.webSearchEngine).
 *
 * Keep [IosWebSearchEngine]'s scripts and the reading rules in sync with the Android file.
 */
internal enum class IosWebSearchEngine {
    DUCKDUCKGO {
        override fun url(query: String, languageTag: String?): String =
            "https://duckduckgo.com/?q=${encode(query)}&ia=web&assist=true"

        override val readPage = """
            (() => {
              const text = document.body ? document.body.innerText : '';
              const answer = document.querySelector('[data-testid="duckassist-answer-content"]');
              const snippets = [...document.querySelectorAll('[data-testid="result"]')].map(r => {
                const title = r.querySelector('[data-testid="result-title-a"]');
                const snippet = r.querySelector('[data-result="snippet"]');
                return [title && title.innerText.trim(), snippet && snippet.innerText.trim()].filter(Boolean).join(': ');
              }).filter(Boolean).slice(0, 3);
              let box = null;
              for (const e of document.querySelectorAll('ol.react-results--main > li[data-layout]')) {
                const layout = e.getAttribute('data-layout');
                if (layout === 'ad') continue;
                if (layout !== 'organic' && layout !== 'related_searches') box = e;
                break;
              }
              return JSON.stringify({
                answer: answer ? ([...answer.querySelectorAll('p, li')].map(e => e.innerText.trim()).filter(Boolean)
                  .join(' ') || answer.innerText.trim()) : '',
                pending: !!document.querySelector('[data-testid^="duckassist"], a[data-assist-icon-trigger]'),
                complete: false,
                snippets,
                infoBox: box ? box.innerText : '',
                loaded: document.readyState === 'complete' && !!document.querySelector('[data-testid="mainline"]'),
                blocked: /bots use DuckDuckGo|Unexpected error\. Please try again/.test(text),
              });
            })()
        """.trimIndent()
    },

    GOOGLE {
        override fun url(query: String, languageTag: String?): String =
            "https://www.google.com/search?q=${encode(query)}" + languageTag?.let { "&hl=${encode(it)}" }.orEmpty()

        override val readPage = """
            (() => {
              const text = document.body ? document.body.innerText : '';
              const overview = [...document.querySelectorAll('[data-subtree="aimc"]')].find(e => !e.closest('[data-initq]'));
              const main = overview && overview.querySelector('[data-container-id="main-col"]');
              const lead = '';
              const snippets = [...document.querySelectorAll('#rso .VwiC3b')].map(snippet => {
                const block = snippet.closest('#rso > div') || snippet.parentElement;
                const heading = block && block.querySelector('h3, [role="heading"]');
                return [heading && heading.innerText.trim(), snippet.innerText.trim()].filter(Boolean).join(': ');
              }).filter(Boolean).slice(0, 3);
              const box = [];
              const rso = document.querySelector('#rso');
              if (rso) for (const c of rso.children) {
                if (c.querySelector('.VwiC3b, [data-subtree="aimc"], [data-initq]')) break;
                const t = (c.innerText || '').trim();
                if (t) box.push(t);
              }
              return JSON.stringify({
                answer: lead,
                overviewText: main ? (main.innerText || '').slice(0, 1500) : '',
                pending: !!overview,
                complete: !!overview && overview.getAttribute('data-complete') === 'true',
                snippets,
                infoBox: box.join('\n'),
                loaded: document.readyState === 'complete' && !!document.querySelector('#rso, #botstuff'),
                blocked: location.pathname.startsWith('/sorry') || /unusual traffic|tráfego incomum|not a robot/i.test(text),
              });
            })()
        """.trimIndent()
    },
    ;

    abstract fun url(query: String, languageTag: String?): String
    abstract val readPage: String

    /** A query value, percent-encoded as UTF-8 (unreserved characters kept, like Android's URLEncoder). */
    protected fun encode(value: String): String = buildString {
        for (byte in value.trim().encodeToByteArray()) {
            val c = byte.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-_.~") append(ch)
            else append('%').append(HEX[c shr 4]).append(HEX[c and 0x0F])
        }
    }

    companion object {
        private const val HEX = "0123456789ABCDEF"

        /** The saved engine (Android QuestionRoutingPrefs.webSearchEngine); Google by default. */
        fun selected(): IosWebSearchEngine =
            AssistantPrefs.QuestionRouting.webSearchEngine.get()?.let { raw -> entries.firstOrNull { it.name == raw } } ?: GOOGLE
    }
}

@OptIn(ExperimentalForeignApi::class)
internal object IosWebSearch {
    data class Result(
        val engine: IosWebSearchEngine,
        val answer: String?,
        val infoBox: String?,
        val snippets: List<String>,
        val blocked: Boolean,
        val elapsedMs: Long,
        val failure: Failure? = null,
    ) {
        val foundSomething: Boolean get() = answer != null || infoBox != null || snippets.isNotEmpty()
    }

    enum class Failure { WEBVIEW_UNAVAILABLE, NETWORK, BLOCKED, TIMEOUT }

    private const val TAG = "WebSearchAssist"
    private const val POLL_MS = 250L
    private const val STABLE_MS = 750L
    private const val OPEN_LEAD_STABLE_MS = 2_000L
    private const val NO_ASSIST_MS = 1_000L
    private const val MAX_INFO_BOX_CHARS = 800
    private val NOT_FOUND = Regex("""no relevant information|couldn't find|could not find""", RegexOption.IGNORE_CASE)

    private data class PageState(
        val answer: String = "",
        val pending: Boolean = false,
        val complete: Boolean = false,
        val snippets: List<String> = emptyList(),
        val infoBox: String = "",
        val blocked: Boolean = false,
        val loaded: Boolean = false,
        val overviewText: String = "",
    )

    /** Main-frame load failures (offline, DNS, TLS, HTTP errors other than Google's 429 challenge). */
    private class LoadWatcher : NSObject(), WKNavigationDelegateProtocol {
        var error: String? = null

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
            error = "${withError.code} ${withError.localizedDescription}"
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) {
            error = "${withError.code} ${withError.localizedDescription}"
        }

        override fun webView(
            webView: WKWebView,
            decidePolicyForNavigationResponse: WKNavigationResponse,
            decisionHandler: (WKNavigationResponsePolicy) -> Unit,
        ) {
            val status = (decidePolicyForNavigationResponse.response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: 0
            if (decidePolicyForNavigationResponse.forMainFrame && status >= 400 && status != 429) error = "HTTP $status"
            decisionHandler(WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow)
        }
    }

    /** iOS's own Safari user agent: WKWebView's default lacks the Safari token and gets reduced pages. */
    private fun safariUserAgent(): String {
        val version = UIDevice.currentDevice.systemVersion
        val underscored = version.replace('.', '_')
        val major = version.substringBefore('.')
        return "Mozilla/5.0 (iPhone; CPU iPhone OS $underscored like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) " +
            "Version/$major.0 Mobile/15E148 Safari/604.1"
    }

    /** [languageTag] (e.g. "pt-BR") sets Google's interface and AI Overview language; DuckDuckGo ignores it. */
    suspend fun search(
        query: String,
        engine: IosWebSearchEngine = IosWebSearchEngine.selected(),
        languageTag: String? = null,
        timeoutMs: Long = 12_000L,
    ): Result = withContext(Dispatchers.Main) {
        val started = platformElapsedRealtimeMillis()
        @Suppress("DEPRECATION")
        val window = UIApplication.sharedApplication.keyWindow
        val config = WKWebViewConfiguration()
        // Cookies persist like Safari's (a consent choice is kept between searches).
        config.websiteDataStore = WKWebsiteDataStore.defaultDataStore()
        val web = WKWebView(frame = CGRectMake(0.0, 0.0, 412.0, 900.0), configuration = config)
        val watcher = LoadWatcher()
        try {
            web.customUserAgent = safariUserAgent()
            web.navigationDelegate = watcher
            web.userInteractionEnabled = false
            // Laid out at phone size behind the app's screen: WebKit throttles a view outside any window.
            window?.insertSubview(web, atIndex = 0)
            val url = NSURL.URLWithString(engine.url(query, languageTag))
                ?: return@withContext Result(engine, null, null, emptyList(), false, 0L, Failure.NETWORK)
            web.loadRequest(NSURLRequest.requestWithURL(url))

            var answer = ""
            var answerSince = 0L
            var snippetsSince = 0L
            var emptySince = 0L
            var page = PageState()
            while (platformElapsedRealtimeMillis() - started < timeoutMs) {
                delay(POLL_MS)
                if (watcher.error != null) break
                page = readPage(web, engine.readPage) ?: continue
                val now = platformElapsedRealtimeMillis()
                if (page.blocked) break
                val pageAnswer = if (engine == IosWebSearchEngine.GOOGLE) IosAiOverviewLead.from(page.overviewText) else page.answer
                if (pageAnswer != answer) {
                    answer = pageAnswer
                    answerSince = now
                }
                val settled = now - answerSince >= STABLE_MS &&
                    (engine != IosWebSearchEngine.GOOGLE || IosAiOverviewLead.endsSentence(answer) || now - answerSince >= OPEN_LEAD_STABLE_MS)
                if (answer.isNotEmpty() && (page.complete || settled)) break
                if (page.snippets.isNotEmpty() && snippetsSince == 0L) snippetsSince = now
                if (!page.pending && snippetsSince != 0L && now - snippetsSince >= NO_ASSIST_MS) break
                if (page.loaded && !page.pending && page.snippets.isEmpty() && page.infoBox.isBlank()) {
                    if (emptySince == 0L) emptySince = now else if (now - emptySince >= NO_ASSIST_MS) break
                }
            }
            val lead = answer.ifBlank { null }?.let { raw -> if (engine == IosWebSearchEngine.GOOGLE) IosAiOverviewChips.strip(raw) else raw }
            val loadError = watcher.error
            Result(
                engine = engine,
                answer = lead?.takeUnless { NOT_FOUND.containsMatchIn(it) },
                infoBox = page.infoBox.replace(Regex("""\n\s*\n"""), "\n").trim().take(MAX_INFO_BOX_CHARS).ifBlank { null },
                snippets = page.snippets,
                blocked = page.blocked,
                elapsedMs = platformElapsedRealtimeMillis() - started,
                failure = when {
                    page.blocked -> Failure.BLOCKED
                    loadError != null -> Failure.NETWORK
                    answer.isEmpty() && page.infoBox.isBlank() && page.snippets.isEmpty() && !page.loaded -> Failure.TIMEOUT
                    else -> null
                },
            ).also {
                PlatformLogger.i(
                    TAG,
                    "engine=$engine query='${query.take(80)}' answer=${it.answer != null} infoBox=${it.infoBox != null} " +
                        "snippets=${it.snippets.size} failure=${it.failure} ${loadError.orEmpty()} ms=${it.elapsedMs}",
                )
            }
        } finally {
            web.stopLoading()
            web.navigationDelegate = null
            web.removeFromSuperview()
        }
    }

    private suspend fun readPage(web: WKWebView, script: String): PageState? = suspendCancellableCoroutine { done ->
        web.evaluateJavaScript(script) { raw, _ ->
            // WKWebView hands back the script's string as is (Android's evaluateJavascript JSON-encodes it).
            val state = runCatching {
                val json = Json.parseToJsonElement(raw as String).jsonObject
                PageState(
                    answer = json.text("answer"),
                    pending = json.flag("pending"),
                    complete = json.flag("complete"),
                    snippets = json["snippets"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                    infoBox = json.text("infoBox"),
                    blocked = json.flag("blocked"),
                    loaded = json.flag("loaded"),
                    overviewText = json.text("overviewText"),
                )
            }.getOrNull()
            if (done.isActive) done.resume(state)
        }
    }

    private fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
    private fun JsonObject.flag(key: String): Boolean = this[key]?.jsonPrimitive?.booleanOrNull == true
}

/** Android AiOverviewChips: drops the source chips Google renders after an AI Overview's last sentence. */
internal object IosAiOverviewChips {
    private const val MAX_MARKED_CHIP_CHARS = 60
    private const val MAX_BARE_CHIP_CHARS = 30
    private val MARKED_CHIP = Regex("""^.{1,$MAX_MARKED_CHIP_CHARS}?\s*\+\s*\d*$""")
    private val BARE_CHIP = Regex("""^\S{1,$MAX_BARE_CHIP_CHARS}$""")
    private val ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "st", "jr", "sr", "sra", "srs", "vs", "etc", "inc", "co", "no", "nº", "av", "prof", "dra",
    )

    fun strip(lead: String): String {
        val text = lead.trim()
        for (index in text.indices.reversed()) {
            val char = text[index]
            if (char !in ".!?…" || index == text.lastIndex || !text[index + 1].isWhitespace()) continue
            val tail = text.substring(index + 1).trim()
            if (MARKED_CHIP.matches(tail)) return text.substring(0, index + 1)
            if (char == '.' && isAbbreviation(text, index)) continue
            return if (BARE_CHIP.matches(tail)) text.substring(0, index + 1) else text
        }
        return text
    }

    fun isAbbreviation(text: String, index: Int): Boolean {
        val start = text.lastIndexOfAny(charArrayOf(' ', '\t', '\n', '(', '"'), index - 1) + 1
        val word = text.substring(start, index)
        if (word.isEmpty()) return false
        if (word.split('.').all { it.length == 1 && it[0].isLetter() }) return true
        return word.lowercase() in ABBREVIATIONS
    }
}

/** Android AiOverviewLead: the lead paragraph of a Google AI Overview from its rendered lines. */
internal object IosAiOverviewLead {
    private const val MAX_CHARS = 600
    private const val MAX_LINES = 12
    private val MARKER = Regex("""^\[[^\[\]]{2,40}]$""")
    private val NOT_TEXT = Regex("""^(AI Mode replied|function\s*\()""")
    private val CHIP_COUNT = Regex("""^\+\s*\d*$""")

    fun from(overviewText: String): String {
        val lines = overviewText.split('\n').map { it.trim() }.filter { it.isNotEmpty() && !MARKER.matches(it) }
        val start = lines.indexOfFirst { line -> !NOT_TEXT.containsMatchIn(line) && line.any(Char::isLetterOrDigit) }
        if (start < 0) return ""
        val parts = mutableListOf<String>()
        for (line in lines.drop(start).take(MAX_LINES)) {
            if (CHIP_COUNT.matches(line)) {
                if (parts.size > 1) parts.removeAt(parts.lastIndex)
                break
            }
            parts += line
            val text = IosAiOverviewChips.strip(join(parts))
            if (endsSentence(text) || text.endsWith(':') || text.length >= MAX_CHARS) break
        }
        return IosAiOverviewChips.strip(join(parts))
    }

    fun endsSentence(text: String): Boolean {
        val trimmed = text.trimEnd().trimEnd('"', '”', ')')
        val last = trimmed.lastOrNull() ?: return false
        if (last !in ".!?…") return false
        return last != '.' || !IosAiOverviewChips.isAbbreviation(trimmed, trimmed.lastIndex)
    }

    private fun join(parts: List<String>): String = buildString {
        for (part in parts) {
            if (isNotEmpty() && part.first() !in ".,;:!?)…") append(' ')
            append(part)
        }
    }
}
