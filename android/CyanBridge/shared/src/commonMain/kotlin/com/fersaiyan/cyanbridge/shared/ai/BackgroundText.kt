package com.fersaiyan.cyanbridge.shared.ai

import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlinx.coroutines.CancellationException

/** Where an app-internal background prompt (memory extraction, daily summary, daily review) runs. */
enum class BackgroundTextRoute { LOCAL, CLOUD, SKIP }

/**
 * Background prompts follow the provider chosen for chat answers ([AiProviderRouting.chatBackend]); the Tasker
 * backend setting only counts when Tasker is that provider. They never fall back to the other side: a local model
 * that is not ready skips the job (the chat's content stays on the phone), and the cloud runs only when allowed
 * (signed in with a plan, online).
 */
object BackgroundTextRouting {
    fun resolve(
        provider: AgentProviderType,
        taskerBackend: () -> AiProviderType,
        localReady: () -> Boolean,
        cloudAllowed: () -> Boolean,
    ): BackgroundTextRoute = when (AiProviderRouting.chatBackend(provider, taskerBackend)) {
        AiProviderType.LOCAL_MODELS -> if (localReady()) BackgroundTextRoute.LOCAL else BackgroundTextRoute.SKIP
        AiProviderType.CLI_RELAY -> if (cloudAllowed()) BackgroundTextRoute.CLOUD else BackgroundTextRoute.SKIP
        // Demo and stub backends give no real answer to store.
        AiProviderType.MOCK, AiProviderType.COMPANY_BACKEND -> BackgroundTextRoute.SKIP
    }
}

/** The background job did not run (local model not ready, cloud not allowed); callers skip it quietly. */
class BackgroundTextSkipped(message: String) : Exception(message)

/**
 * Runs a background prompt on [route]'s side. Only a real answer is a success: a failure, a skip, a blank reply or
 * an error text ([ErrorReplyText]) is a failed [Result], so callers never store one.
 */
class BackgroundTextModel(
    private val route: () -> BackgroundTextRoute,
    private val local: suspend (prompt: String) -> String,
    private val cloud: suspend (prompt: String) -> Result<String>,
) {
    suspend fun reply(prompt: String): Result<String> {
        val result = when (val chosen = route()) {
            BackgroundTextRoute.LOCAL -> try {
                Result.success(local(prompt))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
            BackgroundTextRoute.CLOUD -> cloud(prompt)
            BackgroundTextRoute.SKIP -> Result.failure(BackgroundTextSkipped("Background prompt skipped ($chosen)"))
        }
        return result.mapCatching { reply ->
            reply.trim().also {
                check(it.isNotEmpty()) { "Empty background reply" }
                check(!ErrorReplyText.looksLikeError(it)) { "Background reply is an error text" }
            }
        }
    }
}
