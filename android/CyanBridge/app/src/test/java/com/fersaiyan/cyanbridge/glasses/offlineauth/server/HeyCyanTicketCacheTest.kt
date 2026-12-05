package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeyCyanTicketCacheTest {

    private class FakeStore : HeyCyanTicketCache.Store {
        val map = HashMap<String, String>()
        override fun read(mac: String) = map[mac]
        override fun write(mac: String, value: String) { map[mac] = value }
        override fun remove(mac: String) { map.remove(mac) }
    }

    private fun ticket(mac: String, issued: Long, expires: Long) =
        ServerSignedTicket(mac, issued, expires, ByteArray(256) { 7 })

    @Test
    fun putThenGetValidWithinWindow() {
        val store = FakeStore()
        val cache = HeyCyanTicketCache(store)
        val now = 1_700_000_000L
        cache.put(ticket("aa:bb:cc:dd:ee:ff", now - 10, now + 172_800))
        val got = cache.getValid("AABBCCDDEEFF", now)
        assertNotNull(got)
        assertEquals("AABBCCDDEEFF", got!!.mac)
    }

    @Test
    fun macIsNormalizedAcrossSeparatorsAndCase() {
        val store = FakeStore()
        val cache = HeyCyanTicketCache(store)
        val now = 1_700_000_000L
        cache.put(ticket("aa-bb-cc-dd-ee-ff", now, now + 1000))
        assertNotNull(cache.getValid("AA:BB:CC:DD:EE:FF", now))
        assertEquals(1, store.map.size) // single normalized key
    }

    @Test
    fun expiredTicketIsNotReturned() {
        val cache = HeyCyanTicketCache(FakeStore())
        val now = 1_700_000_000L
        cache.put(ticket("AABBCCDDEEFF", now - 10_000, now - 1))
        assertNull(cache.getValid("AABBCCDDEEFF", now))
    }

    @Test
    fun safetyMarginBlocksTicketAtTheEdge() {
        val cache = HeyCyanTicketCache(FakeStore())
        val now = 1_700_000_000L
        // expires in 30s but default margin is 60s -> treated as not valid.
        cache.put(ticket("AABBCCDDEEFF", now - 100, now + 30))
        assertNull(cache.getValid("AABBCCDDEEFF", now))
    }

    @Test
    fun corruptEntryIsEvicted() {
        val store = FakeStore()
        store.write("AABBCCDDEEFF", "garbage-not-a-ticket")
        val cache = HeyCyanTicketCache(store)
        assertNull(cache.getValid("AABBCCDDEEFF", 1_700_000_000L))
        assertFalse(store.map.containsKey("AABBCCDDEEFF"))
    }

    @Test
    fun serializeDeserializeRoundTrip() {
        val sig = ByteArray(256) { (it * 3 and 0xFF).toByte() }
        val t = ServerSignedTicket("AABBCCDDEEFF", 1_700_000_000L, 1_700_172_800L, sig)
        val round = HeyCyanTicketCache.deserialize(HeyCyanTicketCache.serialize(t))
        assertEquals(t, round)
    }

    @Test
    fun peekReturnsEvenIfExpired() {
        val cache = HeyCyanTicketCache(FakeStore())
        cache.put(ticket("AABBCCDDEEFF", 1L, 2L))
        assertNotNull(cache.peek("AABBCCDDEEFF"))
        assertTrue(cache.peek("AABBCCDDEEFF")!!.isNearExpiry(nowEpoch = 1_000_000L))
    }

    @Test
    fun clearRemoves() {
        val cache = HeyCyanTicketCache(FakeStore())
        val now = 1_700_000_000L
        cache.put(ticket("AABBCCDDEEFF", now, now + 1000))
        cache.clear("AABBCCDDEEFF")
        assertNull(cache.getValid("AABBCCDDEEFF", now))
    }
}
