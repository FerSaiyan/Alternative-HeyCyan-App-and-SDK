package com.fersaiyan.cyanbridge.shared.billing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The website checkout link checks ported from Android's SubscriptionCheckoutPolicy. */
class ProCheckoutUrlPolicyTest {
    private val page = "https://cyanbridgelabs.com/web-subscribe"

    @Test
    fun checkoutPageAndSessionEndpointComeFromTheRelayOrigin() {
        assertEquals(page, ProCheckoutUrlPolicy.webCheckoutUrl("https://cyanbridgelabs.com/"))
        assertEquals("", ProCheckoutUrlPolicy.webCheckoutUrl("cyanbridgelabs.com"))
        assertEquals(
            "https://cyanbridgelabs.com/api/billing/checkout-sessions",
            ProCheckoutUrlPolicy.checkoutSessionEndpoint(page),
        )
        assertEquals(
            "https://relay.test:8443/api/billing/checkout-sessions",
            ProCheckoutUrlPolicy.checkoutSessionEndpoint("https://relay.test:8443/web-subscribe?x=1#top"),
        )
        assertFailsWith<IllegalArgumentException> { ProCheckoutUrlPolicy.checkoutSessionEndpoint("not a url") }
    }

    @Test
    fun onlyHttpsLinksWithAHostCount() {
        assertTrue(ProCheckoutUrlPolicy.isHttps(page))
        assertTrue(ProCheckoutUrlPolicy.isHttps("HTTPS://cyanbridgelabs.com"))
        assertFalse(ProCheckoutUrlPolicy.isHttps("http://cyanbridgelabs.com/web-subscribe"))
        assertFalse(ProCheckoutUrlPolicy.isHttps("https:///web-subscribe"))
        assertFalse(ProCheckoutUrlPolicy.isHttps("javascript:alert(1)"))
    }

    @Test
    fun aSessionLinkMustBeTheCheckoutPageWithASessionAndNoCredentials() {
        fun expected(url: String) = ProCheckoutUrlPolicy.isExpectedCheckoutSessionUrl(page, url)

        assertTrue(expected("https://cyanbridgelabs.com/web-subscribe?checkout_session=cs_123"))
        assertTrue(expected("https://CyanBridgeLabs.com/web-subscribe?lang=pt&checkout_session=cs%5F1"))

        assertFalse(expected("http://cyanbridgelabs.com/web-subscribe?checkout_session=cs_123"))
        assertFalse(expected("https://evil.example/web-subscribe?checkout_session=cs_123"))
        assertFalse(expected("https://cyanbridgelabs.com.evil.example/web-subscribe?checkout_session=cs_123"))
        assertFalse(expected("https://cyanbridgelabs.com:8443/web-subscribe?checkout_session=cs_123"))
        assertFalse(expected("https://cyanbridgelabs.com/other?checkout_session=cs_123"))
        assertFalse(expected("https://user:pw@cyanbridgelabs.com/web-subscribe?checkout_session=cs_123"))
        assertFalse(expected("https://cyanbridgelabs.com/web-subscribe?checkout_session=cs_123#frag"))
        assertFalse(expected("https://cyanbridgelabs.com/web-subscribe?checkout_session=cs_123&api_token=secret"))
        assertFalse(expected("https://cyanbridgelabs.com/web-subscribe?checkout_session="))
        assertFalse(expected("https://cyanbridgelabs.com/web-subscribe"))
        assertFalse(expected("not a url"))
    }

    @Test
    fun theVerifiedReturnLinkRoundTripsAndOtherLinksAreRejected() {
        val url = ProCheckoutUrlPolicy.createVerifiedCallbackUrl("a b/c")
        assertEquals("https://cyanbridgelabs.com/web-subscribe/callback?result=a%20b%2Fc", url)
        assertEquals("a b/c", ProCheckoutUrlPolicy.callbackResultFrom(url))
        assertEquals("r1", ProCheckoutUrlPolicy.callbackResultFrom("https://CYANBRIDGELABS.com/web-subscribe/callback?x=1&result=r1"))

        assertNull(ProCheckoutUrlPolicy.callbackResultFrom(null))
        assertNull(ProCheckoutUrlPolicy.callbackResultFrom("http://cyanbridgelabs.com/web-subscribe/callback?result=r1"))
        assertNull(ProCheckoutUrlPolicy.callbackResultFrom("https://evil.example/web-subscribe/callback?result=r1"))
        assertNull(ProCheckoutUrlPolicy.callbackResultFrom("https://cyanbridgelabs.com/web-subscribe/other?result=r1"))
        assertNull(ProCheckoutUrlPolicy.callbackResultFrom("https://cyanbridgelabs.com:444/web-subscribe/callback?result=r1"))
        assertNull(ProCheckoutUrlPolicy.callbackResultFrom("https://u@cyanbridgelabs.com/web-subscribe/callback?result=r1"))
        assertNull(ProCheckoutUrlPolicy.callbackResultFrom("https://cyanbridgelabs.com/web-subscribe/callback?result=%20"))
        assertNull(ProCheckoutUrlPolicy.callbackResultFrom("https://cyanbridgelabs.com/web-subscribe/callback"))
        assertFailsWith<IllegalArgumentException> { ProCheckoutUrlPolicy.createVerifiedCallbackUrl(" ") }
    }
}
