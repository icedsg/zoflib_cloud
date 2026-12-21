package net.biz59.zoflib.cloud.android

import org.json.JSONObject

data class ProviderPreset(
    val id: String,
    val name: String,
    val protocol: String,
    val classification: String,
    val endpointTemplate: String? = null,
    val region: String? = null,
    val addressing: String? = null,
    val caveats: String = "",
)

/** Reads `spec/providers.json` (for example from an Android asset) with the org.json parser built into Android. */
object ProviderPresets {
    fun load(json: String): Map<String, ProviderPreset> {
        val rows = JSONObject(json).getJSONArray("providers")
        val out = LinkedHashMap<String, ProviderPreset>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val preset = ProviderPreset(
                id = row.getString("id"),
                name = row.getString("name"),
                protocol = row.getString("protocol"),
                classification = row.getString("classification"),
                endpointTemplate = row.text("endpoint_template"),
                region = row.text("region"),
                addressing = row.text("addressing"),
                caveats = row.text("caveats").orEmpty(),
            )
            out[preset.id] = preset
        }
        return out
    }

    /** Providers the generic S3 adapter can talk to: protocol `s3`, classification `compatible_by_protocol`. */
    fun s3(json: String): List<ProviderPreset> =
        load(json).values.filter { it.protocol == "s3" && it.classification == "compatible_by_protocol" }

    private fun JSONObject.text(key: String): String? = if (!has(key) || isNull(key)) null else getString(key)
}
