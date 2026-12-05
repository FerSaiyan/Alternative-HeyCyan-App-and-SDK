package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModelFactory
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType
import com.fersaiyan.cyanbridge.localmodels.engine.QnnSkels
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Walking Aid models whose files are picked from the Hugging Face repo at download time, so a newly published SoC
 * build or retrained weights reach the next person who downloads without an app update.
 *
 * The owner publishes with ~/tools/npu-model-repo/publish_npu_models.py, which writes [MANIFEST_PATH] on the repo's
 * main branch: per model, the GPU/CPU file plus one NPU build per SoC, each with sha256 and size (no metrics). When
 * the wearer taps download, [plan] reads which commit main points at (`X-Repo-Commit`), fetches the manifest at that
 * commit and pins every file URL to the same commit, so the manifest and the files cannot come from different
 * commits. If the manifest cannot be fetched or parsed, or lists the model with an I/O contract this app does not
 * know, the built-in release (the pinned list shipped in the app) is used instead.
 *
 * Only the download path uses this. Installed files are never replaced or re-checked against a newer manifest (owner
 * rule: no forced updates, no migrations); [WalkingAidInstallRecords] keeps what was installed from which commit.
 */
internal object WalkingAidRemoteModels {
    const val REPO = "Fertroll10/cyanbridge-npu-models"
    const val MANIFEST_PATH = "walking_aid/models.json"
    private const val BASE = "https://huggingface.co/$REPO/resolve"
    private const val TAG = "WalkingAidRemoteModels"
    private const val MAX_MANIFEST_BYTES = 1L shl 20

    /**
     * The I/O contract this app can run, per model id. The publisher writes the same number; a model whose graph
     * changes (classes, input size, output layout) gets a new contract and older apps keep their built-in release.
     */
    val SUPPORTED_CONTRACTS: Map<String, Int> = mapOf(WalkingAidModelCatalog.YOLOX_ID to 1)

    enum class Source(val id: String) { MANIFEST("manifest"), BUILT_IN("built-in") }

    data class RemoteFile(val path: String, val sha256: String, val bytes: Long) {
        val baseName: String get() = path.substringAfterLast('/')
    }

    /** One NPU build: its artifact (tensors, URL pinned to the release commit) and the runtime it needs. */
    data class NpuBuild(val artifact: NpuArtifacts.Artifact, val minLiteRt: String? = null, val minQairt: String? = null)

    /** The files of one model at one commit. */
    data class Release(
        val modelId: String,
        val revision: String,
        val source: Source,
        val contract: Int,
        val fallback: RemoteFile,
        val npu: List<NpuBuild>,
    ) {
        val fallbackUrl: String get() = url(revision, fallback.path)
    }

    /** What this phone installs from [release]: the GPU/CPU file always, plus this SoC's NPU build when there is one. */
    data class Choice(val release: Release, val npu: NpuArtifacts.Artifact?)

    /** This phone, as far as picking a build goes. */
    data class Device(
        val vendor: LiteRtNpuSupport.Vendor?,
        val soc: String?,
        val npuUsable: Boolean,
        val liteRt: String? = null,
        val qairt: String? = null,
    )

    fun url(revision: String, path: String) = "$BASE/$revision/$path"

    /** Picks the release (manifest when usable, else built-in) and this phone's build in it. Pure. */
    fun choose(modelId: String, manifest: Map<String, Release>?, builtIn: Release, device: Device): Choice {
        val wanted = SUPPORTED_CONTRACTS[modelId]
        val release = manifest?.get(modelId)?.takeIf { wanted != null && it.contract == wanted } ?: builtIn
        return Choice(release, pickNpu(release, device))
    }

    internal fun pickNpu(release: Release, device: Device): NpuArtifacts.Artifact? {
        if (!device.npuUsable || device.vendor == null || device.soc == null) return null
        return release.npu.firstOrNull { build ->
            build.artifact.vendor == device.vendor && build.artifact.soc.equals(device.soc, ignoreCase = true) &&
                atLeast(device.liteRt, build.minLiteRt) && atLeast(device.qairt, build.minQairt)
        }?.artifact
    }

    /**
     * True when [have] meets [need], comparing major.minor.patch only (QAIRT strings carry a build stamp:
     * "2.52.0.261104115025" in the app vs "2.52.0.261104" in the manifest). Unknown versions on either side do not
     * block (debug builds bundle their runtimes).
     */
    internal fun atLeast(have: String?, need: String?): Boolean {
        if (have == null || need == null) return true
        val a = have.split('.').take(3).map { it.toLongOrNull() ?: 0L }
        val b = need.split('.').take(3).map { it.toLongOrNull() ?: 0L }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0L }
            val y = b.getOrElse(i) { 0L }
            if (x != y) return x > y
        }
        return true
    }

    /** Fetches the manifest and picks this phone's files for [modelId]; never throws (built-in release instead). */
    fun plan(context: Context, modelId: String, builtIn: Release): Choice {
        val manifest = fetch()
        val choice = choose(modelId, manifest, builtIn, device(context))
        Log.i(TAG, "$modelId: ${choice.release.source.id} @${choice.release.revision.take(12)}, " +
            "file ${choice.release.fallback.path}, NPU ${choice.npu?.url?.substringAfterLast('/') ?: "none"}")
        return choice
    }

    fun device(context: Context): Device {
        val status = if (LiteRtNpuModelFactory.AVAILABLE) runCatching { LiteRtNpuSupport.status(context) }.getOrNull() else null
        return Device(
            vendor = status?.vendor,
            soc = status?.socModel,
            npuUsable = status != null && (status.available || status.skelDownloadable),
            liteRt = liteRtFor(BuildConfig.LITERT_LM_VERSION),
            qairt = runCatching { QnnSkels.manifest(context)?.qairt }.getOrNull(),
        )
    }

    /** The LiteRT runtime each LiteRT-LM line pins (the NPU AAR must match it). */
    internal fun liteRtFor(liteRtLm: String): String? = when {
        liteRtLm.startsWith("0.18.") -> "2.3.0"
        liteRtLm.startsWith("0.19.") || liteRtLm.startsWith("0.20.") -> "2.4.0"
        else -> null
    }

    private val headClient by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
    }
    private val getClient by lazy {
        OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS).build()
    }

    /** Every model in the manifest on main, pinned to the commit main resolved to; null when unreachable or invalid. */
    fun fetch(): Map<String, Release>? = runCatching {
        val commit = headClient.newCall(Request.Builder().url("$BASE/main/$MANIFEST_PATH").head().build()).execute()
            .use { response ->
                check(response.code in 200..399) { "HTTP ${response.code}" }
                commitOf(response.header("X-Repo-Commit"))
            }
        val body = getClient.newCall(Request.Builder().url(url(commit, MANIFEST_PATH)).build()).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = checkNotNull(response.body) { "empty manifest" }
            check(body.contentLength() <= MAX_MANIFEST_BYTES) { "manifest too large" }
            body.string()
        }
        parse(body, commit)
    }.onFailure { Log.w(TAG, "Model manifest unavailable, using the built-in release: ${it.message}") }.getOrNull()

    private val COMMIT = Regex("^[0-9a-f]{40}$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val PATH = Regex("^[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*$")

    /** The full commit id from an `X-Repo-Commit` header; anything else (missing, short, a branch name) is refused. */
    internal fun commitOf(header: String?): String {
        val value = header?.trim()?.lowercase().orEmpty()
        require(COMMIT.matches(value)) { "no commit id in the manifest response" }
        return value
    }

    /** Parses the manifest written by publish_npu_models.py; throws on anything malformed. */
    internal fun parse(json: String, revision: String): Map<String, Release> {
        commitOf(revision)
        val root = JSONObject(json)
        require(root.getInt("schema") == 1) { "unknown manifest schema" }
        val models = root.getJSONObject("models")
        return models.keys().asSequence().associateWith { id ->
            val m = models.getJSONObject(id)
            val model = NpuArtifacts.Model.entries.firstOrNull { it.id == id }
            Release(
                modelId = id,
                revision = revision,
                source = Source.MANIFEST,
                contract = m.getInt("contract"),
                fallback = file(m.getJSONObject("fallback")),
                npu = if (model == null) emptyList() else m.optJSONArray("npu").objects().mapNotNull { npuBuild(it, model, revision) },
            )
        }
    }

    private fun npuBuild(o: JSONObject, model: NpuArtifacts.Model, revision: String): NpuBuild? {
        // An NPU vendor this app does not know is skipped, not an error: newer manifests may list more vendors.
        val vendor = VENDORS[o.getString("vendor")] ?: return null
        val file = file(o)
        val soc = o.getString("soc")
        require(PATH.matches(soc)) { "bad soc $soc" }
        val requires = o.optJSONObject("requires")
        return NpuBuild(
            artifact = NpuArtifacts.Artifact(
                model = model, vendor = vendor, soc = soc,
                localName = file.baseName.removeSuffix(".tflite").removeSuffix("_apply_plugin") + ".tflite",
                url = url(revision, file.path), sha256 = file.sha256, bytes = file.bytes,
                inputs = o.getJSONArray("inputs").objects().map(::tensor),
                outputs = o.getJSONArray("outputs").objects().map(::tensor),
            ),
            minLiteRt = requires?.optString("litert")?.takeIf { it.isNotBlank() },
            minQairt = requires?.optString("qairt")?.takeIf { it.isNotBlank() },
        )
    }

    private fun file(o: JSONObject): RemoteFile {
        val path = o.getString("path")
        require(PATH.matches(path) && path.split('/').none { it == "." || it == ".." }) { "bad path $path" }
        require(path.endsWith(".tflite")) { "not a model file: $path" }
        val sha = o.getString("sha256").lowercase()
        require(SHA256.matches(sha)) { "bad sha256 for $path" }
        val bytes = o.getLong("bytes")
        require(bytes in 1024L..(2L shl 30)) { "bad size for $path" }
        return RemoteFile(path, sha, bytes)
    }

    internal fun tensor(o: JSONObject): NpuArtifacts.TensorSpec {
        val dtype = DTYPES[o.getString("dtype")] ?: error("unknown dtype ${o.getString("dtype")}")
        val shape = o.getJSONArray("shape").let { a -> IntArray(a.length()) { a.getInt(it) } }
        return NpuArtifacts.TensorSpec(
            o.getString("name"), shape, dtype,
            scale = o.optDouble("scale", 0.0).toFloat(), zeroPoint = o.optInt("zero_point", 0),
        )
    }

    internal fun tensorJson(t: NpuArtifacts.TensorSpec): JSONObject = JSONObject()
        .put("name", t.name)
        .put("shape", JSONArray(t.shape.toList()))
        .put("dtype", DTYPES.entries.first { it.value == t.dtype }.key)
        .put("scale", t.scale.toDouble())
        .put("zero_point", t.zeroPoint)

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

    /** Manifest vendor names (the repo's stack folders). */
    internal val VENDORS = mapOf(
        "qualcomm" to LiteRtNpuSupport.Vendor.QUALCOMM,
        "mediatek" to LiteRtNpuSupport.Vendor.MEDIATEK,
        "google_tensor" to LiteRtNpuSupport.Vendor.GOOGLE_TENSOR,
        "samsung" to LiteRtNpuSupport.Vendor.SAMSUNG,
    )

    private val DTYPES = mapOf(
        "float32" to NpuDType.FLOAT32, "int8" to NpuDType.INT8, "uint8" to NpuDType.UINT8, "int16" to NpuDType.INT16,
    )
}
