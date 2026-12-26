package dev.dheeraj.pocket.photo

import kotlin.math.roundToInt

/**
 * Original film studies for an already processed, upright sRGB image. A curve for luminance,
 * a cool-to-warm split and edits to particular hue bands keep a change to the sky from tinting
 * every neutral in the scene. These profiles contain no vendor LUTs or application resources.
 */
internal class FilmProfile(
    val tone: List<Int>,
    val split: List<Int>,
    val colours: Map<Band, Mix>,
    val caption: String
) {
    init {
        require(tone.size == 5 && split.size == 5)
        require(tone.zipWithNext().all { (a, b) -> a <= b })
    }
}

internal enum class FilmBorder(val label: String) {
    Off("No border"), Paper("Print"), Strip("35 mm"), Gate("8 mm")
}

private val films: Map<Look, FilmProfile> by lazy {
    mapOf(
        Look.FXN to FilmProfile(
            listOf(4, 54, 129, 201, 250), listOf(-2, -5, -1, 2, 0),
            mapOf(Band.Red to Mix(5, 9, 1), Band.Orange to Mix(1, -3, 7),
                Band.Yellow to Mix(-8, -10, 1), Band.Green to Mix(-14, -19, -12),
                Band.Aqua to Mix(12, 9, -5), Band.Blue to Mix(-12, 16, -12)),
            "Deep blues and cool shade"),
        Look.FXN2 to FilmProfile(
            listOf(12, 64, 138, 202, 248), listOf(-1, -4, 0, 3, 1),
            mapOf(Band.Red to Mix(4, 4), Band.Orange to Mix(4, -8, 11),
                Band.Green to Mix(-8, -26, 5), Band.Blue to Mix(-18, -6, 6),
                Band.Violet to Mix(-12, -25)),
            "Soft daylight and open shadows"),
        Look.Negative135 to FilmProfile(
            listOf(10, 58, 133, 197, 248), listOf(-1, -3, 2, 6, 2),
            mapOf(Band.Red to Mix(4, 12), Band.Orange to Mix(3, 5, 7),
                Band.Yellow to Mix(-6, -6, -7), Band.Green to Mix(-21, -15, -14),
                Band.Aqua to Mix(0, 12, -8), Band.Blue to Mix(-21, -8, -7)),
            "Golden light and shaded edges"),
        Look.DBlack to FilmProfile(
            listOf(6, 43, 134, 211, 252), listOf(0, 0, 0, 0, 0),
            mapOf(Band.Orange to Mix(luminance = 22), Band.Red to Mix(luminance = 10),
                Band.Yellow to Mix(luminance = 16), Band.Blue to Mix(luminance = -42)),
            "Luminous skin and dark skies"),
        Look.EightMM to FilmProfile(
            listOf(17, 59, 124, 192, 243), listOf(1, 3, 9, 12, 6),
            mapOf(Band.Red to Mix(16, 5, -4), Band.Orange to Mix(8, -6, 6),
                Band.Yellow to Mix(-13, 12), Band.Green to Mix(-27, -12, -9),
                Band.Aqua to Mix(-10, -9), Band.Blue to Mix(-29, -23)),
            "Honey highlights and a soft black point"),
        Look.CCD to FilmProfile(
            listOf(2, 51, 136, 212, 255), listOf(-2, -5, -3, -2, 0),
            mapOf(Band.Red to Mix(-2, 10), Band.Orange to Mix(0, -4, 12),
                Band.Blue to Mix(7, 14, -10), Band.Green to Mix(14, -5)),
            "Clear flash and crisp detail"),
        Look.Classic to FilmProfile(
            listOf(15, 67, 135, 193, 244), listOf(-2, -1, 3, 6, 4),
            mapOf(Band.Red to Mix(6, 8), Band.Yellow to Mix(-11, -6),
                Band.Green to Mix(-19, -23, 6), Band.Blue to Mix(-12, -11)),
            "Quiet colours and creamy whites"),
        Look.CPM35 to FilmProfile(
            listOf(21, 75, 141, 201, 246), listOf(-4, -8, -3, 2, 2),
            mapOf(Band.Orange to Mix(5, 1, 9), Band.Green to Mix(15, -21, 10),
                Band.Yellow to Mix(0, -19), Band.Blue to Mix(-24, 3, 10)),
            "Cool haze and pastel greens"),
        Look.FQS to FilmProfile(
            listOf(11, 54, 132, 205, 249), listOf(-3, -2, 8, 13, 5),
            mapOf(Band.Red to Mix(9, 15), Band.Orange to Mix(4, 8, 6),
                Band.Yellow to Mix(-12, 22), Band.Green to Mix(-22, -14, -9),
                Band.Blue to Mix(-28, -12, -18)),
            "Sunlit yellows and deep corners"),
        Look.Cine400 to FilmProfile(
            listOf(9, 55, 124, 199, 248), listOf(-4, -9, -3, 5, 2),
            mapOf(Band.Red to Mix(15, 8), Band.Orange to Mix(-2, 10, 12),
                Band.Yellow to Mix(-9, -7, 4), Band.Green to Mix(23, -32, -7),
                Band.Blue to Mix(-32, 4, -14)),
            "Cool nights and amber highlights")
    )
}

internal val Look.film: FilmProfile? get() = films[this]

internal fun Grade.filmMix(): Map<Band, Mix> {
    val film = look.film?.takeIf { amount > 0 } ?: return mixer
    if (amount == 100 && mixer.isEmpty()) return film.colours
    val result = mixer.toMutableMap()
    fun add(value: Int, bias: Int) = (value + bias * (amount / 100f)).roundToInt().coerceIn(-100, 100)
    for ((band, bias) in film.colours) {
        val value = mixer[band] ?: Mix()
        result[band] = Mix(add(value.hue, bias.hue), add(value.saturation, bias.saturation),
            add(value.luminance, bias.luminance))
    }
    return result
}
