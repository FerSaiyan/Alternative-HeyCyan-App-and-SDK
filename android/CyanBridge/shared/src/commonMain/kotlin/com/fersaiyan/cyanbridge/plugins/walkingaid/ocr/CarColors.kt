package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox

/**
 * Car colours: the colour word in a ride notification (in the app languages) and a rough body-colour estimate of a
 * detected car. The estimate only ranks which car to read first when several are in view; the plate decides.
 */
object CarColors {
    enum class Family { WHITE, SILVER, GRAY, BLACK, RED, ORANGE, YELLOW, GOLD, BEIGE, BROWN, GREEN, BLUE }

    private val WORDS: Map<Family, List<String>> = mapOf(
        Family.WHITE to listOf("branco", "branca", "white", "blanco", "blanca", "blanc", "blanche", "bianco", "bianca", "weiß", "weiss", "белый", "белая", "白色", "흰색"),
        Family.BLACK to listOf("preto", "preta", "black", "negro", "negra", "noir", "noire", "nero", "nera", "schwarz", "черный", "чёрный", "黑色", "검정색", "검은색"),
        Family.SILVER to listOf("prata", "prateado", "prateada", "silver", "plata", "plateado", "plateada", "argent", "argenté", "argento", "silber", "серебристый", "银色", "은색"),
        Family.GRAY to listOf("cinza", "chumbo", "grafite", "gray", "grey", "gris", "grigio", "grau", "серый", "灰色", "회색"),
        Family.RED to listOf("vermelho", "vermelha", "vinho", "bordô", "red", "rojo", "roja", "rouge", "rosso", "rossa", "rot", "красный", "红色", "빨간색"),
        Family.ORANGE to listOf("laranja", "orange", "naranja", "arancione", "оранжевый", "橙色", "주황색"),
        Family.YELLOW to listOf("amarelo", "amarela", "yellow", "amarillo", "amarilla", "jaune", "giallo", "gialla", "gelb", "желтый", "жёлтый", "黄色", "노란색"),
        Family.GOLD to listOf("dourado", "dourada", "gold", "golden", "dorado", "dorada", "doré", "oro", "золотой", "金色", "금색"),
        Family.BEIGE to listOf("bege", "beige", "бежевый", "米色", "베이지"),
        Family.BROWN to listOf("marrom", "brown", "marrón", "brun", "marrone", "braun", "коричневый", "棕色", "갈색"),
        Family.GREEN to listOf("verde", "green", "vert", "verte", "grün", "зеленый", "зелёный", "绿色", "초록색"),
        Family.BLUE to listOf("azul", "blue", "bleu", "bleue", "blu", "blau", "синий", "蓝色", "파란색"),
    )

    /** The first colour word in [text]: its family, the word as written and where it starts. */
    fun find(text: String): Triple<Family, String, Int>? = WORDS.flatMap { (family, words) ->
        words.mapNotNull { word ->
            Regex("(?i)(?<![\\p{L}])${Regex.escape(word)}(?![\\p{L}])").find(text)?.let { Triple(family, it.value, it.range.first) }
        }
    }.minByOrNull { it.third }

    /** Two colours a person could name differently for the same car (silver/grey/white, gold/beige/yellow...). */
    fun compatible(a: Family, b: Family): Boolean = a == b || NEAR.any { a in it && b in it }

    private val NEAR = listOf(
        setOf(Family.WHITE, Family.SILVER), setOf(Family.SILVER, Family.GRAY), setOf(Family.GRAY, Family.BLACK),
        setOf(Family.RED, Family.ORANGE), setOf(Family.ORANGE, Family.YELLOW), setOf(Family.GOLD, Family.BEIGE, Family.YELLOW),
        setOf(Family.BEIGE, Family.BROWN), setOf(Family.BEIGE, Family.SILVER),
    )

    /** Majority colour of the car body in the frame (lower middle of [box]: below the windows, above the road). */
    fun estimate(width: Int, height: Int, box: NormalizedBox, hsvAt: (x: Int, y: Int, hsv: FloatArray) -> Unit): Family? {
        val x0 = ((box.left + 0.15f * box.width()) * width).toInt().coerceIn(0, width - 1)
        val x1 = ((box.right - 0.15f * box.width()) * width).toInt().coerceIn(x0 + 1, width)
        val y0 = ((box.top + 0.45f * box.height()) * height).toInt().coerceIn(0, height - 1)
        val y1 = ((box.top + 0.85f * box.height()) * height).toInt().coerceIn(y0 + 1, height)
        val counts = IntArray(Family.entries.size)
        val hsv = FloatArray(3)
        val stepX = maxOf(1, (x1 - x0) / 24)
        val stepY = maxOf(1, (y1 - y0) / 16)
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                hsvAt(x, y, hsv)
                classify(hsv[0], hsv[1], hsv[2])?.let { counts[it.ordinal]++ }
                x += stepX
            }
            y += stepY
        }
        val best = counts.indices.maxBy { counts[it] }
        return if (counts[best] == 0) null else Family.entries[best]
    }

    fun estimate(frame: PixelImage, box: NormalizedBox): Family? =
        estimate(frame.width, frame.height, box) { x, y, hsv -> toHsv(frame.argb[y * frame.width + x], hsv) }

    /** Hue 0-360, saturation and value 0-1 (Android Color.colorToHSV). */
    internal fun toHsv(argb: Int, hsv: FloatArray) {
        val r = (argb shr 16 and 0xFF) / 255f
        val g = (argb shr 8 and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val delta = max - minOf(r, g, b)
        hsv[2] = max
        hsv[1] = if (max == 0f) 0f else delta / max
        val sixth = when {
            delta == 0f -> 0f
            r == max -> (g - b) / delta
            g == max -> 2f + (b - r) / delta
            else -> 4f + (r - g) / delta
        }
        hsv[0] = (sixth * 60f).let { if (it < 0f) it + 360f else it }
    }

    internal fun classify(hue: Float, saturation: Float, value: Float): Family? = when {
        value < 0.2f -> Family.BLACK
        saturation < 0.18f -> when {
            value > 0.78f -> Family.WHITE
            value > 0.48f -> Family.SILVER
            else -> Family.GRAY
        }
        hue < 15f || hue >= 340f -> Family.RED
        hue < 40f -> if (value < 0.5f) Family.BROWN else Family.ORANGE
        hue < 70f -> if (saturation < 0.4f) Family.BEIGE else Family.YELLOW
        hue < 170f -> Family.GREEN
        hue < 260f -> Family.BLUE
        else -> null
    }
}
