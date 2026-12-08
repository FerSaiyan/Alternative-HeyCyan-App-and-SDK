package com.fersaiyan.cyanbridge.glasses.guide

import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideCachePolicy
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideRequestKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** The offline cache of the controls guide: ETag re-checks, firmware changes and loop downloads. */
@RunWith(RobolectricTestRunner::class)
class GlassesGuideRepositoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val mac = "AA:BB:CC:DD:EE:FF"
    private val key = GuideRequestKey("0x16", "A02W93_V1.2", "1.20.00_260411", "en")
    private var clock = 1_800_000_000_000L

    private fun body(caption: String = "Take a photo", mp4: String = "upper_click_photo.599615fa222b.mp4") = """
        {"ok":true,"manifest_version":"m","resolved":{"layout":"0x16","model":"A02W93","match":"exact","confidence":"verified"},
         "locale":"en","controls":[],"modes":[{"id":"normal","label":"Normal use","gestures":["upper_click_photo"]}],
         "gestures":{"upper_click_photo":{"control":"upper","gesture":"click","action":"photo","caption":"$caption",
           "gesture_label":"Upper button: press once","spoken":"Upper button: press once to take a photo.",
           "practice_event":null,"asset_variant":"text_free",
           "assets":{"mp4":"https://cdn.example.com/guide/v1/w_ai_3/any/$mp4",
                     "still":"https://cdn.example.com/guide/v1/w_ai_3/any/upper_click_photo.6c2296c935aa.png"}}},
         "warnings":[]}
    """.trimIndent()

    private class FakeTransport : GuideTransport {
        val requests = mutableListOf<Pair<GuideRequestKey, String?>>()
        val downloads = mutableListOf<String>()
        var reply: GuideHttpResult = GuideHttpResult.Failed("unset")
        var downloadsWork = true

        override fun fetchGuide(request: GuideRequestKey, etag: String?): GuideHttpResult {
            requests += request to etag
            return reply
        }

        override fun download(url: String, target: File): Boolean {
            downloads += url
            if (!downloadsWork) return false
            target.writeText("data:$url")
            return true
        }
    }

    private fun <T> notNull(value: T?): T {
        assertNotNull(value)
        return value!!
    }

    private val transport = FakeTransport()
    private val repository by lazy { GlassesGuideRepository(temp.root, transport) { clock } }

    @Test
    fun firstFetchStoresTheGuideAndItsLoops() {
        transport.reply = GuideHttpResult.Ok(body(), "\"gg1-one\"")
        val cached = notNull(repository.refresh(mac, key))
        assertEquals(listOf(key to null), transport.requests)
        assertEquals("Take a photo", cached.guide.gestures.getValue("upper_click_photo").caption)
        assertTrue(cached.videos.getValue("upper_click_photo").name.endsWith("599615fa222b.mp4"))
        assertTrue(cached.stills.containsKey("upper_click_photo"))
        assertEquals("\"gg1-one\"", cached.meta.etag)
        // Offline later: the same guide and files come from storage.
        assertEquals(cached, repository.load(mac))
    }

    @Test
    fun withinAWeekNothingIsRequested() {
        transport.reply = GuideHttpResult.Ok(body(), "\"gg1-one\"")
        repository.refresh(mac, key)
        clock += GuideCachePolicy.RECHECK_MS - 1
        repository.refresh(mac, key)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun weeklyRecheckSendsTheEtagAndKeepsTheCacheOn304() {
        transport.reply = GuideHttpResult.Ok(body(), "\"gg1-one\"")
        repository.refresh(mac, key)
        clock += GuideCachePolicy.RECHECK_MS
        transport.reply = GuideHttpResult.NotModified
        val cached = notNull(repository.refresh(mac, key))
        assertEquals(key to "\"gg1-one\"", transport.requests.last())
        assertEquals(clock, cached.meta.checkedAtMs)
        // Confirmed: the next week starts now.
        clock += 1
        repository.refresh(mac, key)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun newFirmwareAsksAgainWithoutEtagAndReplacesTheLoops() {
        transport.reply = GuideHttpResult.Ok(body(), "\"gg1-one\"")
        val first = repository.refresh(mac, key)!!
        val newKey = key.copy(firmware = "1.21.00_260601")
        transport.reply = GuideHttpResult.Ok(body(caption = "Photo", mp4 = "upper_click_photo.aaaaaaaaaaaa.mp4"), "\"gg1-two\"")
        val second = notNull(repository.refresh(mac, newKey))
        assertEquals(newKey to null, transport.requests.last())
        assertEquals("Photo", second.guide.gestures.getValue("upper_click_photo").caption)
        assertTrue(second.videos.getValue("upper_click_photo").name.endsWith("aaaaaaaaaaaa.mp4"))
        // The old loop is gone from storage.
        assertTrue(!first.videos.getValue("upper_click_photo").exists())
    }

    @Test
    fun offlineOrBadRepliesKeepTheCachedGuide() {
        transport.reply = GuideHttpResult.Ok(body(), "\"gg1-one\"")
        val first = repository.refresh(mac, key)
        clock += GuideCachePolicy.RECHECK_MS
        transport.reply = GuideHttpResult.Failed("UnknownHostException")
        assertEquals(first!!.guide, repository.refresh(mac, key)!!.guide)
        transport.reply = GuideHttpResult.Ok("<html>oops</html>", null)
        assertEquals(first.guide, repository.refresh(mac, key)!!.guide)
        // Nothing cached and no network: no guide.
        assertNull(GlassesGuideRepository(temp.newFolder("empty"), transport) { clock }.refresh(mac, key))
    }

    @Test
    fun missingLoopsAreRetriedAtMostDaily() {
        transport.downloadsWork = false
        transport.reply = GuideHttpResult.Ok(body(), "\"gg1-one\"")
        val cached = repository.refresh(mac, key)!!
        assertTrue(cached.videos.isEmpty())
        assertEquals(2, transport.downloads.size)
        repository.refresh(mac, key)
        assertEquals("no retry within a day", 2, transport.downloads.size)
        clock += GlassesGuideRepository.ASSET_RETRY_MS
        transport.downloadsWork = true
        val later = repository.refresh(mac, key)!!
        assertEquals(4, transport.downloads.size)
        assertTrue(later.videos.containsKey("upper_click_photo"))
    }

    @Test
    fun aMissedLayoutReplyReusesTheCachedLayout() {
        transport.reply = GuideHttpResult.Ok(body(), "\"gg1-one\"")
        repository.refresh(mac, key)
        repository.refresh(mac, key.copy(layout = null))
        assertEquals("served from the cache, no new request", 1, transport.requests.size)
    }

    @Test
    fun assetFileNamesStayInsideTheFolder() {
        assertEquals(
            "upper_click_photo.599615fa222b.mp4",
            GlassesGuideRepository.assetFileName("https://cdn.example.com/a/upper_click_photo.599615fa222b.mp4?x=1", "mp4"),
        )
        val odd = GlassesGuideRepository.assetFileName("https://cdn.example.com/a/..%2F..%2Fevil.mp4", "mp4")
        assertTrue(odd, odd.matches(Regex("[0-9a-f]{24}\\.mp4")))
        assertTrue(GlassesGuideRepository.assetFileName("https://cdn.example.com/a/loop.png", "mp4").endsWith(".mp4"))
        assertTrue(GlassesGuideRepository.isAllowedAssetUrl("https://cdn.example.com/a.mp4"))
        assertTrue(!GlassesGuideRepository.isAllowedAssetUrl("ftp://cdn.example.com/a.mp4"))
        assertTrue(!GlassesGuideRepository.isAllowedAssetUrl("file:///data/a.mp4"))
    }
}
