package com.fersaiyan.cyanbridge.shared.devices.njy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NjyMediaManifestTest {
    @Test
    fun plainListHasOneFilePerLine() {
        val body = "20200101001150990.jpg\r\n20261213181638014.jpg\n20261213182001123.mp4\n"

        assertEquals(
            listOf("20200101001150990.jpg", "20261213181638014.jpg", "20261213182001123.mp4"),
            NjyMediaManifest.fileNames(body),
        )
    }

    @Test
    fun jsonArrayAndPathsAreAccepted() {
        assertEquals(
            listOf("a_1.JPG", "b-2.opus"),
            NjyMediaManifest.fileNames("""{"files":["/files/a_1.JPG","/files/b-2.opus"]}"""),
        )
    }

    @Test
    fun htmlIndexListsEachFileOnce() {
        val body = """<a href="20261213181638014.jpg">20261213181638014.jpg</a><a href="media.config">media.config</a>"""

        assertEquals(listOf("20261213181638014.jpg"), NjyMediaManifest.fileNames(body))
    }

    @Test
    fun emptyOrUnrelatedBodyHasNoFiles() {
        assertEquals(emptyList(), NjyMediaManifest.fileNames(""))
        assertEquals(emptyList(), NjyMediaManifest.fileNames("404 Not Found: index.html"))
    }

    @Test
    fun kindFollowsTheExtension() {
        assertEquals(NjyMediaKind.PHOTO, NjyMediaManifest.kindOf("20261213181638014.jpg"))
        assertEquals(NjyMediaKind.VIDEO, NjyMediaManifest.kindOf("clip.MP4"))
        assertEquals(NjyMediaKind.AUDIO, NjyMediaManifest.kindOf("note.opus"))
        assertNull(NjyMediaManifest.kindOf("media.config"))
    }
}
