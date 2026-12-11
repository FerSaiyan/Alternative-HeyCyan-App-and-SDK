package com.fersaiyan.cyanbridge.shared.billing

import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpResponse
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The account client against a fake relay: no network. Pins the requests Android's client sends. */
class ProAccountRelayClientTest {
    private class FakeTransport(private val reply: (HttpRequest) -> HttpResponse) : HttpTransport {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            return reply(request)
        }
    }

    private class MemoryCredentials(override var apiToken: String = "") : ProAccountCredentials {
        val accounts = mutableListOf<ProAccount>()
        override fun onAccount(account: ProAccount) {
            accounts += account
        }
    }

    private fun ok(body: String) = HttpResponse(200, emptyMap(), body)
    private fun status(code: Int, body: String = "") = HttpResponse(code, emptyMap(), body)

    private val HttpRequest.path get() = url.removePrefix(BASE)
    private fun HttpRequest.json() = parseJsonObject(body.orEmpty())

    private fun client(transport: HttpTransport, credentials: ProAccountCredentials) =
        ProAccountRelayClient(transport, credentials) { "$BASE/" }

    // ── Account ──

    @Test
    fun registerStoresTheNewTokenAndLaterRequestsSendItAsBearer() = runTest {
        val credentials = MemoryCredentials()
        val transport = FakeTransport { request ->
            when (request.path) {
                "/auth/register" -> ok("""{"api_token":" tok-1 ","email":"relay_abc","email_verified":false}""")
                else -> ok("""{"ok":true,"verification_method":"magic_link","message":"Check your inbox"}""")
            }
        }
        val client = client(transport, credentials)

        val account = client.fetchAccount().getOrThrow()
        assertEquals("tok-1", account.apiToken)
        assertEquals("free", account.plan)
        assertEquals("inactive", account.subscriptionStatus)
        assertEquals("tok-1", credentials.apiToken)
        assertEquals(listOf(account), credentials.accounts)
        val register = transport.requests.single()
        assertEquals("POST", register.method)
        assertEquals("{}", register.body)
        assertNull(register.headers["Authorization"])

        client.requestEmailVerification("me@example.com").getOrThrow()
        val accessLink = transport.requests.last()
        assertEquals("/api/auth/relay/access-link", accessLink.path)
        assertEquals("Bearer tok-1", accessLink.headers["Authorization"])
        assertEquals("application/json; charset=utf-8", accessLink.headers["Content-Type"])
        assertEquals("""{"email":"me@example.com"}""", accessLink.body)
    }

    @Test
    fun accountWithATokenUsesAuthMeAndFallsBackToRegisteringThatToken() = runTest {
        val credentials = MemoryCredentials("tok-old")
        val transport = FakeTransport { request ->
            when (request.path) {
                "/auth/me" -> status(401, """{"error":"unauthorized"}""")
                "/auth/register" -> ok("""{"api_token":"tok-new","email":"Me@Example.com","email_verified":true,"plan":"standard","subscription_status":"active"}""")
                else -> status(404)
            }
        }

        val account = client(transport, credentials).fetchAccount().getOrThrow()

        assertEquals(listOf("GET /auth/me", "POST /auth/register"), transport.requests.map { "${it.method} ${it.path}" })
        assertEquals("Bearer tok-old", transport.requests[0].headers["Authorization"])
        assertEquals("tok-old", transport.requests[1].json()["api_token"]?.let { (it as JsonPrimitive).content })
        assertEquals("tok-new", credentials.apiToken)
        assertTrue(account.emailVerified)
        assertEquals("standard", account.plan)
        assertEquals("active", account.subscriptionStatus)
    }

    // ── Email sign-in ──

    @Test
    fun emailMatchLinksWithoutACodeOnlyWhenTheServerEchoesTheSameEmail() = runTest {
        val credentials = MemoryCredentials("tok")
        var echoed = "ME@example.com"
        val transport = FakeTransport {
            ok("""{"ok":true,"verification_method":"email_match","email":"$echoed","message":"Linked"}""")
        }
        val client = client(transport, credentials)

        val matched = client.requestEmailVerification(" me@example.com ").getOrThrow()
        assertTrue(matched.emailMatched)
        assertEquals("Linked", matched.message)
        assertNull(matched.verificationUrl)

        echoed = "other@example.com"
        val mismatch = client.requestEmailVerification("me@example.com")
        assertEquals("The server confirmed a different email address.", mismatch.exceptionOrNull()?.message)
    }

    @Test
    fun magicLinkAndDirectLinkAskForACodeAndOnlyHttpsLinksAreAccepted() = runTest {
        val credentials = MemoryCredentials("tok")
        var reply = """{"ok":true,"verification_method":"magic_link","message":"Code sent"}"""
        val client = client(FakeTransport { ok(reply) }, credentials)

        val magic = client.requestEmailVerification("me@example.com").getOrThrow()
        assertFalse(magic.emailMatched)
        assertEquals("Code sent", magic.message)
        assertNull(magic.verificationUrl)

        reply = """{"ok":true,"verification_url":"https://cyanbridgelabs.com/verify?t=1"}"""
        val direct = client.requestEmailVerification("me@example.com").getOrThrow()
        assertFalse(direct.emailMatched)
        assertEquals("https://cyanbridgelabs.com/verify?t=1", direct.verificationUrl)
        assertEquals("Check your email to verify this CyanBridge account.", direct.message)

        reply = """{"ok":true,"verification_method":"magic_link","verification_url":null}"""
        assertNull(client.requestEmailVerification("me@example.com").getOrThrow().verificationUrl)

        reply = """{"ok":true,"verification_url":"http://cyanbridgelabs.com/verify"}"""
        assertEquals(
            "The server returned an invalid verification link.",
            client.requestEmailVerification("me@example.com").exceptionOrNull()?.message,
        )

        reply = """{"ok":true,"verification_method":"sms"}"""
        assertEquals("Unsupported email verification response.", client.requestEmailVerification("me@example.com").exceptionOrNull()?.message)

        reply = """{"ok":false,"message":"Too many requests"}"""
        assertEquals("Too many requests", client.requestEmailVerification("me@example.com").exceptionOrNull()?.message)
    }

    @Test
    fun verifyCodeSendsTheNormalizedCodeAndRequiresAVerifiedAccount() = runTest {
        val credentials = MemoryCredentials("tok")
        var verified = true
        val transport = FakeTransport { request ->
            when (request.path) {
                "/api/auth/relay/verify-code" -> ok("""{"ok":true,"message":"Verified"}""")
                "/auth/me" -> ok("""{"api_token":"tok","email":"me@example.com","email_verified":$verified}""")
                else -> status(404)
            }
        }
        val client = client(transport, credentials)

        val account = client.verifyEmailCode(" 123 456 ").getOrThrow()
        assertEquals("me@example.com", account.email)
        assertEquals(listOf("/api/auth/relay/verify-code", "/auth/me"), transport.requests.map { it.path })
        assertEquals("""{"code":"123456"}""", transport.requests[0].body)
        assertEquals("Bearer tok", transport.requests[0].headers["Authorization"])

        verified = false
        assertEquals("Email not verified yet.", client.verifyEmailCode("123-456").exceptionOrNull()?.message)
    }

    @Test
    fun malformedCodesAndRejectedCodesFail() = runTest {
        val transport = FakeTransport { ok("""{"ok":false,"message":"Code expired"}""") }
        val client = client(transport, MemoryCredentials("tok"))

        assertEquals("Enter the 6-digit code from your email.", client.verifyEmailCode("12a456").exceptionOrNull()?.message)
        assertEquals("Enter the 6-digit code from your email.", client.verifyEmailCode("12345").exceptionOrNull()?.message)
        assertTrue(transport.requests.isEmpty())

        assertEquals("Code expired", client.verifyEmailCode("654321").exceptionOrNull()?.message)
        assertEquals("123456", ProAccountRelayClient.normalizeVerificationCode(" 12 3-456 "))
    }

    // ── Entitlement ──

    @Test
    fun proVerifyPostsTheAccountTokenAndParsesTheEntitlement() = runTest {
        var reply = ok("""{"active":true,"plan":"standard","expires_at_ms":1893456000000,"provider":"asaas"}""")
        val transport = FakeTransport { reply }
        val client = client(transport, MemoryCredentials("tok"))
        val request = ProVerifyRequest(purchaseToken = "", packageName = "com.fersaiyan.cyanbridge", plan = "none", provider = "mock", platform = "ios")

        val answer = client.verifyEntitlement(request).getOrThrow()
        assertEquals(ProVerifyAnswer(active = true, plan = "standard", expiresAtMs = 1893456000000L, provider = "asaas"), answer)
        val sent = transport.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("$BASE/pro/verify", sent.url)
        assertEquals("Bearer tok", sent.headers["Authorization"])
        assertEquals(
            """{"purchase_token":"","package_name":"com.fersaiyan.cyanbridge","plan":"none","provider":"mock","platform":"ios"}""",
            sent.body,
        )

        reply = ok("""{"active":false}""")
        assertEquals(ProVerifyAnswer(active = false, plan = null, expiresAtMs = null, provider = ""), client.verifyEntitlement(request).getOrThrow())

        reply = ok("""{"active":"true","plan":"max","expires_at_ms":"42","provider":"google_play"}""")
        assertEquals(ProVerifyAnswer(active = true, plan = "max", expiresAtMs = 42L, provider = "google_play"), client.verifyEntitlement(request).getOrThrow())

        reply = status(500, "oops")
        assertEquals("verify_http_500", client.verifyEntitlement(request).exceptionOrNull()?.message)
    }

    @Test
    fun cancelSendsTheTokenInTheBodyAndHeader() = runTest {
        val transport = FakeTransport { ok("""{"ok":true,"active":true,"plan":"standard","expires_at_ms":5}""") }
        val result = client(transport, MemoryCredentials("tok")).cancelSubscription().getOrThrow()

        assertEquals(ProCancelResult(active = true, plan = "standard", expiresAtMs = 5L, message = "Subscription updated"), result)
        assertEquals("/web-subscribe/cancel", transport.requests.single().path)
        assertEquals("""{"api_token":"tok"}""", transport.requests.single().body)
        assertEquals("Bearer tok", transport.requests.single().headers["Authorization"])
    }

    // ── Website checkout ──

    @Test
    fun webCheckoutCreatesASessionOnTheCheckoutHostAndChecksTheReturnedLink() = runTest {
        var checkoutUrl = "https://relay.test/web-subscribe?checkout_session=cs_1"
        val transport = FakeTransport { ok("""{"checkout_url":"$checkoutUrl"}""") }
        val client = client(transport, MemoryCredentials("tok"))
        val returnUrl = ProCheckoutUrlPolicy.createVerifiedCallbackUrl("r-1")

        val url = client.createWebCheckout("standard", BillingProvider.ASAAS, returnUrl, changePlan = false).getOrThrow()
        assertEquals(checkoutUrl, url)
        val sent = transport.requests.single()
        assertEquals("$BASE/api/billing/checkout-sessions", sent.url)
        assertEquals("Bearer tok", sent.headers["Authorization"])
        assertEquals(
            """{"plan":"standard","provider":"asaas","return_url":"https://cyanbridgelabs.com/web-subscribe/callback?result=r-1","change_plan":false}""",
            sent.body,
        )

        checkoutUrl = "https://evil.test/web-subscribe?checkout_session=cs_1"
        assertEquals(
            "Checkout session returned an unexpected checkout URL",
            client.createWebCheckout("max", BillingProvider.PADDLE, returnUrl, changePlan = true).exceptionOrNull()?.message,
        )
        assertTrue(transport.requests.last().body.orEmpty().contains(""""provider":"paddle""""))
    }

    @Test
    fun webCheckoutRefusesStoreBillingUntrustedReturnsAndPlainHttpPagesBeforeAnyRequest() = runTest {
        val transport = FakeTransport { ok("""{"checkout_url":"https://relay.test/web-subscribe?checkout_session=x"}""") }
        val client = client(transport, MemoryCredentials("tok"))
        val returnUrl = ProCheckoutUrlPolicy.createVerifiedCallbackUrl("r")

        assertEquals(
            "Website checkout requires Asaas or Paddle",
            client.createWebCheckout("standard", BillingProvider.GOOGLE_PLAY, returnUrl, false).exceptionOrNull()?.message,
        )
        assertEquals(
            "Checkout must return through the verified app link",
            client.createWebCheckout("standard", BillingProvider.ASAAS, "https://evil.test/web-subscribe/callback?result=r", false)
                .exceptionOrNull()?.message,
        )
        assertEquals(
            "Website checkout must use HTTPS",
            client.createWebCheckout("standard", BillingProvider.ASAAS, returnUrl, false, checkoutPageUrl = "http://relay.test/web-subscribe")
                .exceptionOrNull()?.message,
        )
        assertTrue(transport.requests.isEmpty())
    }

    // ── Models and quota ──

    @Test
    fun modelCatalogMergesBothListsAndKeepsBothLiveModes() = runTest {
        val transport = FakeTransport { request ->
            when (request.path) {
                "/models" -> ok(
                    """{"data":[{"id":"xiaomi/mimo-v2.6-flash","label":"MiMo","supports_audio":true,"input_modalities":["text","image"]},"openrouter/free"],""" +
                        """"live_modes":[{"id":"economy","label":"Economy 9x","description":"cheap","quota_multiplier":9}],""" +
                        """"transcription_models":[{"id":"google/gemini-3.5-transcribe","label":"Gemini","quota_multiplier":16,"is_default":true},""" +
                        """{"id":"nvidia/parakeet-tdt-0.6b-v3","label":"Parakeet","quota_multiplier":3,"is_default":false},{"id":"bad"}]}""",
                )
                "/v1/models" -> ok("""{"models":[{"model":"XIAOMI/mimo-v2.6-flash","name":"dup"},{"name":"google/gemini-3.7-flash","display_name":"Gemini"}]}""")
                else -> status(404)
            }
        }

        val catalog = client(transport, MemoryCredentials("tok")).fetchModelCatalog().getOrThrow()

        assertEquals(
            listOf(
                ProModelOption("xiaomi/mimo-v2.6-flash", "MiMo", supportsVision = true, supportsAudio = true),
                ProModelOption("openrouter/free", "openrouter/free", supportsVision = false),
                ProModelOption("google/gemini-3.7-flash", "Gemini", supportsVision = false),
            ),
            catalog.models,
        )
        assertEquals(listOf("economy", "private"), catalog.liveModes.map { it.id })
        assertEquals("Economy 9x", catalog.liveModes[0].displayLabel)
        assertEquals("Gemini Live Private · 9×", catalog.liveModes[1].displayLabel) // Android 2.6.0: 9×
        assertEquals(ProTranscriptionModels.BUILT_IN, catalog.transcriptionModels)
        assertTrue(transport.requests.all { it.headers["Authorization"] == "Bearer tok" })
    }

    @Test
    fun quotaTriesTheModelQueryFirstAndDerivesMissingNumbers() = runTest {
        val transport = FakeTransport { request ->
            if (request.path == "/quota?model=openrouter%2Ffree") ok("""{"limit":100,"remaining":"40","reset_at_ms":7}""") else status(404)
        }

        val quota = client(transport, MemoryCredentials("tok")).fetchQuota("openrouter/free").getOrThrow()

        assertEquals(ProQuota(used = 60, limit = 100, remaining = 40, resetAtMs = 7L, model = "openrouter/free"), quota)
        assertEquals(listOf("/pro/quota?model=openrouter%2Ffree", "/quota?model=openrouter%2Ffree"), transport.requests.map { it.path })
    }

    @Test
    fun unreachableRelayHintsCoverAndroidAndIosNetworkErrors() {
        val hint = "Server may be down or this app may need an update to use the new server address."
        assertEquals(hint, ProAccountRelayClient.relayUnavailableHint(Exception("The Internet connection appears to be offline.")))
        assertEquals(hint, ProAccountRelayClient.relayUnavailableHint(IllegalStateException("wrapped", Exception("The request timed out."))))
        assertEquals(hint, ProAccountRelayClient.relayUnavailableHint(Exception("Could not connect to the server.")))
        assertNull(ProAccountRelayClient.relayUnavailableHint(IllegalStateException("HTTP 403: forbidden")))
    }

    // ── Emails ──

    @Test
    fun accountEmailsAreNormalizedAndPlaceholdersRejected() {
        assertEquals("me@example.com", ProAccountEmail.normalize("  Me@Example.COM "))
        assertTrue(ProAccountEmail.isUsable("Me@Example.com"))
        assertFalse(ProAccountEmail.isUsable("relay_123@example.com"))
        assertFalse(ProAccountEmail.isUsable("x@cyanbridge.placeholder"))
        assertFalse(ProAccountEmail.isUsable("not-an-email"))
        assertFalse(ProAccountEmail.isUsable(""))
        assertEquals("", ProAccountEmail.sanitize("relay_abc"))
    }

    private companion object {
        const val BASE = "https://relay.test"
    }

    @Test
    fun speechToTextChoiceFallsBackToTheDefaultAndKeepsParakeetOffChineseJapaneseKorean() {
        val models = ProTranscriptionModels.BUILT_IN
        assertEquals(ProTranscriptionModels.GEMINI, ProTranscriptionModels.resolve(null, models))
        assertEquals(ProTranscriptionModels.GEMINI, ProTranscriptionModels.resolve("gone/model", models))
        assertEquals(ProTranscriptionModels.PARAKEET, ProTranscriptionModels.resolve("NVIDIA/parakeet-tdt-0.6b-v3", models))
        assertEquals(models, ProTranscriptionModels.decode(null))
        assertEquals(models, ProTranscriptionModels.decode("not json"))
        assertEquals(models, ProTranscriptionModels.decode(ProTranscriptionModels.encode(models)))
        assertEquals(ProTranscriptionModels.PARAKEET, ProTranscriptionModels.forLanguage(ProTranscriptionModels.PARAKEET, "pt-BR"))
        assertEquals(ProTranscriptionModels.PARAKEET, ProTranscriptionModels.forLanguage(ProTranscriptionModels.PARAKEET, null))
        assertEquals(ProTranscriptionModels.GEMINI, ProTranscriptionModels.forLanguage(ProTranscriptionModels.PARAKEET, "zh-CN"))
        assertEquals(ProTranscriptionModels.GEMINI, ProTranscriptionModels.forLanguage(ProTranscriptionModels.GEMINI, "ja"))
    }
}
