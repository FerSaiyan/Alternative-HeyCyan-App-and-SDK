package com.fersaiyan.cyanbridge.hil

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidInstallRecords
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidModelCatalog
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidModelInstaller
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidRemoteModels
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/**
 * The YOLOX download the wearer starts from the settings card or the popup, end to end against the public HF repo:
 * the manifest on main, the commit it resolved to, this phone's file and its checks (WalkingAidRemoteModels).
 * Skips when YOLOX is already installed (existing installs are never replaced). The Walking Aid e2e runs it on a
 * read-only emulator instance before the sessions (tools/hil/run_walking_aid_e2e.sh).
 */
@RunWith(AndroidJUnit4::class)
class WalkingAidModelDownloadHilTest {
    @Test
    fun yoloxDownloadFollowsTheHfManifest() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val entry = WalkingAidModelCatalog.defaultDetector
        assumeFalse("YOLOX is already installed", WalkingAidModelInstaller.isInstalled(context, entry))

        runBlocking { WalkingAidModelInstaller.install(context, entry) {} }

        val record = checkNotNull(WalkingAidInstallRecords.read(context, entry.id)) { "no install record" }
        assertEquals("the download must come from the HF manifest", WalkingAidRemoteModels.Source.MANIFEST, record.source)
        assertTrue(record.revision, Regex("^[0-9a-f]{40}$").matches(record.revision))
        val file = WalkingAidModelInstaller.installedFile(context, entry)
        assertEquals(record.fallback.bytes, file.length())
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> input.copyTo(DigestSink(digest)) }
        assertEquals(record.fallback.sha256, digest.digest().joinToString("") { "%02x".format(it) })
        // The emulator has no NPU: the GPU/CPU file only.
        println("WALKING_AID_MODEL_DOWNLOAD source=${record.source.id} revision=${record.revision} " +
            "file=${record.fallback.path} npu=${record.npu?.localName ?: "none"}")
    }

    private class DigestSink(private val digest: MessageDigest) : java.io.OutputStream() {
        override fun write(b: Int) = digest.update(b.toByte())
        override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
    }
}
