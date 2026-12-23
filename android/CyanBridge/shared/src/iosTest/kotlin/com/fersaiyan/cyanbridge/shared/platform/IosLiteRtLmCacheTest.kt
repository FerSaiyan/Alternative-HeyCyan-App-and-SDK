package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class)
class IosLiteRtLmCacheTest {
    private val files = NSFileManager.defaultManager
    private val root = NSTemporaryDirectory() + "/litertlm-" + NSUUID().UUIDString
    private val old = "$root/Caches/litertlm"
    private val cache = IosLiteRtLmCache("$root/Support", old)

    private fun put(path: String) {
        files.createDirectoryAtPath(path.substringBeforeLast('/'), true, null, null)
        assertTrue(files.createFileAtPath(path, null, null))
    }

    @AfterTest
    fun cleanUp() {
        files.removeItemAtPath(root, null)
    }

    @Test
    fun theCacheOfAnOlderVersionIsMovedNotRebuilt() {
        put("$old/a.litertlm_1_2.xnnpack_cache")

        val folder = cache.directory()

        assertTrue(files.fileExistsAtPath("$folder/a.litertlm_1_2.xnnpack_cache"))
        assertFalse(files.fileExistsAtPath(old))
        assertEquals(folder, cache.directory())
    }

    @Test
    fun aDeletedModelTakesOnlyItsOwnFilesAlong() {
        val folder = cache.directory()
        put("$folder/a.litertlm_1_2.xnnpack_cache")
        put("$folder/b.litertlm_3_4.xnnpack_cache")

        cache.deleteFor("a.litertlm", installedModels = listOf("b.litertlm"))
        assertFalse(files.fileExistsAtPath("$folder/a.litertlm_1_2.xnnpack_cache"))
        assertTrue(files.fileExistsAtPath("$folder/b.litertlm_3_4.xnnpack_cache"))

        // No LiteRT-LM model left (a GGUF one does not use this folder): nothing is kept.
        cache.deleteFor("b.litertlm", installedModels = listOf("c.gguf"))
        assertFalse(files.fileExistsAtPath(folder))
    }
}
