package dev.dheeraj.pocket.photo

import org.json.JSONArray
import org.json.JSONObject

/** Presets contain image adjustments only. File paths and framing are specific to the original. */
internal data class PhotoPreset(val name: String, val grade: Grade)

internal fun encodePresets(presets: List<PhotoPreset>): String {
    val array = JSONArray()
    for ((name, grade) in presets) {
        val values = JSONObject()
        grade.values.forEach { (control, value) -> values.put(control.name, value) }
        val mixer = JSONObject()
        grade.mixer.forEach { (band, mix) ->
            mixer.put(band.name, JSONArray(listOf(mix.hue, mix.saturation, mix.luminance)))
        }
        array.put(JSONObject().put("name", name).put("values", values).put("look", grade.look.name)
            .put("filmGrain", grade.filmGrain).put("border", grade.border.name)
            .put("amount", grade.amount).put("mixer", mixer).put("curve", JSONArray(grade.curve)))
    }
    return array.toString()
}

internal fun readPresets(json: String?): List<PhotoPreset> {
    if (json.isNullOrBlank()) return emptyList()
    val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
    return buildList {
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val title = obj.optString("name").trim().take(32)
            if (title.isBlank()) continue
            val look = Look.entries.firstOrNull { it.name == obj.optString("look") } ?: Look.None
            val border = FilmBorder.entries.firstOrNull { it.name == obj.optString("border") } ?: FilmBorder.Off
            var grade = Grade(look = look, amount = obj.optInt("amount", 100).coerceIn(0, 100),
                filmGrain = look.film == null || obj.optBoolean("filmGrain", true),
                border = if (look.film != null) border else FilmBorder.Off)
            val values = obj.optJSONObject("values")
            for (control in lightControls + colourControls + detailControls) {
                grade = grade.set(control, values?.optInt(control.name) ?: 0)
            }
            val mixer = obj.optJSONObject("mixer")
            for (band in Band.entries) {
                val mix = mixer?.optJSONArray(band.name) ?: continue
                for (axis in MixAxis.entries) grade = grade.mix(band, axis, mix.optInt(axis.ordinal))
            }
            obj.optJSONArray("curve")?.takeIf { it.length() == linearCurve.size }?.let { curve ->
                for (index in linearCurve.indices) grade = grade.point(index, curve.optInt(index, linearCurve[index]))
            }
            add(PhotoPreset(title, grade))
        }
    }
}
