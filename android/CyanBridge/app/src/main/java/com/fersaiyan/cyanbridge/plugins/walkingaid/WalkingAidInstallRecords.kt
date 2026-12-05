package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import org.json.JSONObject
import java.io.File

/**
 * What a Walking Aid model download installed: the commit, whether it came from the HF manifest or the built-in list,
 * the GPU/CPU file and the NPU build picked for this phone (with its tensors, so a build published after this app
 * version still runs). `filesDir/walking-aid-installs/<model id>.json`. Installs made before records existed have
 * none and keep using the built-in list.
 */
internal object WalkingAidInstallRecords {
    private const val TAG = "WalkingAidInstallRecords"

    data class Record(
        val modelId: String,
        val revision: String,
        val source: WalkingAidRemoteModels.Source,
        val fallback: WalkingAidRemoteModels.RemoteFile,
        /** The file name on the phone (the catalog entry's expectedFilename). */
        val localName: String,
        /** The NPU build picked at download time, installed or (if its download failed) still to be fetched. */
        val npu: NpuArtifacts.Artifact?,
        val installedAtMs: Long,
    )

    fun file(context: Context, modelId: String): File = File(context.filesDir, "walking-aid-installs/$modelId.json")

    fun read(context: Context, modelId: String): Record? {
        val f = file(context, modelId)
        if (!f.isFile) return null
        return runCatching { fromJson(f.readText()) }
            .onFailure { Log.w(TAG, "Unreadable install record ${f.name}: ${it.message}") }.getOrNull()
    }

    /** Written next to the file, then renamed: a half-written record is never read. */
    fun write(context: Context, record: Record) {
        val f = file(context, record.modelId)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "${f.name}.tmp")
        tmp.writeText(toJson(record).toString(1))
        check(tmp.renameTo(f)) { "Could not save ${f.name}" }
    }

    internal fun toJson(r: Record): JSONObject = JSONObject()
        .put("model_id", r.modelId)
        .put("revision", r.revision)
        .put("source", r.source.id)
        .put("local_name", r.localName)
        .put("installed_at_ms", r.installedAtMs)
        .put("file", JSONObject().put("path", r.fallback.path).put("sha256", r.fallback.sha256).put("bytes", r.fallback.bytes))
        .put("npu", r.npu?.let { a ->
            JSONObject()
                .put("vendor", WalkingAidRemoteModels.VENDORS.entries.first { it.value == a.vendor }.key)
                .put("soc", a.soc)
                .put("local_name", a.localName)
                .put("url", a.url)
                .put("sha256", a.sha256)
                .put("bytes", a.bytes)
                .put("inputs", org.json.JSONArray(a.inputs.map(WalkingAidRemoteModels::tensorJson)))
                .put("outputs", org.json.JSONArray(a.outputs.map(WalkingAidRemoteModels::tensorJson)))
        } ?: JSONObject.NULL)

    internal fun fromJson(json: String): Record {
        val o = JSONObject(json)
        val modelId = o.getString("model_id")
        val f = o.getJSONObject("file")
        val npu = o.optJSONObject("npu")?.let { n ->
            val model = NpuArtifacts.Model.entries.first { it.id == modelId }
            val array = { key: String -> n.getJSONArray(key).let { a -> (0 until a.length()).map { WalkingAidRemoteModels.tensor(a.getJSONObject(it)) } } }
            NpuArtifacts.Artifact(
                model = model,
                vendor = checkNotNull(WalkingAidRemoteModels.VENDORS[n.getString("vendor")]),
                soc = n.getString("soc"),
                localName = n.getString("local_name"),
                url = n.getString("url"),
                sha256 = n.getString("sha256"),
                bytes = n.getLong("bytes"),
                inputs = array("inputs"),
                outputs = array("outputs"),
            )
        }
        return Record(
            modelId = modelId,
            revision = o.getString("revision"),
            source = WalkingAidRemoteModels.Source.entries.first { it.id == o.getString("source") },
            fallback = WalkingAidRemoteModels.RemoteFile(f.getString("path"), f.getString("sha256"), f.getLong("bytes")),
            localName = o.getString("local_name"),
            npu = npu,
            installedAtMs = o.optLong("installed_at_ms"),
        )
    }

    /** The recorded NPU build when it was made for this phone's vendor and SoC. */
    internal fun npuFor(record: Record, vendor: LiteRtNpuSupport.Vendor?, soc: String?): NpuArtifacts.Artifact? =
        record.npu?.takeIf { it.vendor == vendor && it.soc.equals(soc, ignoreCase = true) }
}
