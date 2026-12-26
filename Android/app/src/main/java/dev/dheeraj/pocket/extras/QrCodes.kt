package dev.dheeraj.pocket.extras

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.Result
import com.google.zxing.WriterException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder

/** Builds the text that phones recognise for each kind of code. */
internal object QrPayload {
    enum class WifiSecurity(val code: String, val label: String) {
        Wpa("WPA", "WPA"), Wep("WEP", "WEP"), Open("nopass", "None")
    }

    fun link(text: String): String {
        val value = text.trim()
        return if (value.isEmpty() || SCHEME.containsMatchIn(value)) value else "https://$value"
    }

    fun wifi(name: String, password: String, security: WifiSecurity, hidden: Boolean): String {
        if (name.isEmpty()) return ""
        val secret = if (security == WifiSecurity.Open) "" else "P:${wifiEscape(password)};"
        return "WIFI:T:${security.code};S:${wifiEscape(name)};$secret${if (hidden) "H:true;" else ""};"
    }

    fun contact(name: String, phone: String, email: String, company: String): String {
        if (name.isBlank()) return ""
        val clean = name.trim()
        val given = clean.substringBeforeLast(' ', clean)
        val family = clean.substringAfterLast(' ', "")
        return buildList {
            add("BEGIN:VCARD")
            add("VERSION:3.0")
            add("N:${cardEscape(family)};${cardEscape(given)};;;")
            add("FN:${cardEscape(clean)}")
            if (company.isNotBlank()) add("ORG:${cardEscape(company.trim())}")
            if (phone.isNotBlank()) add("TEL;TYPE=CELL:${cardEscape(phone.trim())}")
            if (email.isNotBlank()) add("EMAIL:${cardEscape(email.trim())}")
            add("END:VCARD")
        }.joinToString("\r\n")
    }

    /** A payment request in the format every UPI app reads. A blank amount lets the payer choose. */
    fun upi(address: String, name: String, amount: String, note: String): String {
        val payee = address.trim()
        if (!UPI_ADDRESS.matches(payee)) return ""
        val value = amount.trim()
        if (value.isNotEmpty() && !isAmount(value)) return ""
        return buildString {
            append("upi://pay?pa=").append(payee)
            if (name.isNotBlank()) append("&pn=").append(percentEncode(name.trim()))
            if (value.isNotEmpty()) append("&am=").append(value.toBigDecimal().setScale(2).toPlainString())
            append("&cu=INR")
            if (note.isNotBlank()) append("&tn=").append(percentEncode(note.trim()))
        }
    }

    fun isUpiAddress(value: String) = UPI_ADDRESS.matches(value.trim())
    fun isAmount(value: String) = AMOUNT.matches(value) && value.toBigDecimal().signum() > 0

    private fun wifiEscape(text: String) = text.replace(Regex("[\\\\;,:\"]")) { "\\" + it.value }
    private fun cardEscape(text: String) =
        text.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")

    private fun percentEncode(text: String) = buildString {
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xFF
            if (c < 128 && (c.toChar().isLetterOrDigit() || c.toChar() in "-._~")) append(c.toChar())
            else append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
        }
    }

    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val UPI_ADDRESS = Regex("[A-Za-z0-9._-]{2,256}@[A-Za-z][A-Za-z0-9.-]{1,64}")
    private val AMOUNT = Regex("\\d{1,8}(\\.\\d{1,2})?")
}

/** A square grid of dark and light modules, without its margin. */
internal class QrMatrix(val size: Int, private val dark: BooleanArray) {
    operator fun get(x: Int, y: Int) = dark[y * size + x]

    /** One path covering every dark run, with a four-module margin around it as the standard requires. */
    fun toSvg(): String {
        val path = StringBuilder()
        for (y in 0 until size) {
            var x = 0
            while (x < size) {
                if (!this[x, y]) { x++; continue }
                val start = x
                while (x < size && this[x, y]) x++
                path.append("M${start + MARGIN} ${y + MARGIN}h${x - start}v1h-${x - start}z")
            }
        }
        val side = size + MARGIN * 2
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $side $side\" shape-rendering=\"crispEdges\">" +
            "<path fill=\"#fff\" d=\"M0 0h${side}v${side}H0z\"/><path d=\"$path\"/></svg>\n"
    }

    /** ARGB pixels of a square no larger than [pixels], with whole-pixel modules so edges stay sharp. */
    fun toPixels(pixels: Int): Pair<IntArray, Int> {
        val modules = size + MARGIN * 2
        val scale = maxOf(1, pixels / modules)
        val side = modules * scale
        val out = IntArray(side * side) { WHITE }
        for (y in 0 until size) for (x in 0 until size) if (this[x, y]) {
            val left = (x + MARGIN) * scale
            for (row in (y + MARGIN) * scale until (y + MARGIN + 1) * scale) {
                out.fill(BLACK, row * side + left, row * side + left + scale)
            }
        }
        return out to side
    }

    companion object {
        const val MARGIN = 4
        private const val WHITE = -1
        private const val BLACK = 0xFF000000.toInt()

        /** Returns null when [text] is too long for a code. */
        fun of(text: String): QrMatrix? {
            // M survives a smudge or a crease. Long text falls back to L, which holds more.
            for (level in listOf(ErrorCorrectionLevel.M, ErrorCorrectionLevel.L)) {
                try {
                    val matrix = Encoder.encode(text, level, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")).matrix
                    return QrMatrix(
                        matrix.width,
                        BooleanArray(matrix.width * matrix.width) {
                            matrix.get(it % matrix.width, it / matrix.width).toInt() == 1
                        },
                    )
                } catch (_: WriterException) {
                    continue
                }
            }
            return null
        }
    }
}

internal sealed interface CodeAction {
    data class Open(val uri: String) : CodeAction
    data class Wifi(val name: String, val password: String?, val security: String) : CodeAction
    data object None : CodeAction
}

/** Something found in a picture. [kind] is a short label such as "Link". */
internal class FoundCode(val text: String, val format: String) {
    val action: CodeAction
    val kind: String

    init {
        val scheme = text.substringBefore(':', "").lowercase()
        when {
            scheme == "wifi" -> {
                val fields = wifiFields(text.substring(5))
                action = CodeAction.Wifi(fields["S"].orEmpty(), fields["P"]?.ifEmpty { null }, fields["T"] ?: "nopass")
                kind = "Wi-Fi"
            }
            scheme == "http" || scheme == "https" -> { action = CodeAction.Open(text.trim()); kind = "Link" }
            scheme in OPENABLE -> { action = CodeAction.Open(text.trim()); kind = OPENABLE.getValue(scheme) }
            text.startsWith("BEGIN:VCARD", ignoreCase = true) -> { action = CodeAction.None; kind = "Contact" }
            format == "QR code" -> { action = CodeAction.None; kind = "Text" }
            else -> { action = CodeAction.None; kind = format }
        }
    }

    private fun wifiFields(body: String): Map<String, String> {
        val fields = HashMap<String, String>()
        val current = StringBuilder()
        var key: String? = null
        var escaped = false
        for (c in body) {
            when {
                escaped -> { current.append(c); escaped = false }
                c == '\\' -> escaped = true
                c == ':' && key == null -> { key = current.toString().uppercase(); current.setLength(0) }
                c == ';' -> {
                    key?.let { fields[it] = current.toString() }
                    key = null
                    current.setLength(0)
                }
                else -> current.append(c)
            }
        }
        return fields
    }

    private companion object {
        /** Schemes that open a familiar app and wait for the person there. Anything else is shown as text only. */
        val OPENABLE = mapOf(
            "tel" to "Phone", "mailto" to "Email", "sms" to "Message", "smsto" to "Message",
            "geo" to "Place", "upi" to "UPI payment",
        )
    }
}

internal object QrReader {
    /** Finds every QR code, or failing that a single barcode of another kind. [pixels] is ARGB. */
    fun read(pixels: IntArray, width: Int, height: Int, check: () -> Unit = {}): List<FoundCode> {
        val source = RGBLuminanceSource(width, height, pixels)
        val hints = mapOf(DecodeHintType.TRY_HARDER to true)
        val found = LinkedHashMap<String, Result>()
        for (view in listOf<LuminanceSource>(source, source.invert())) {
            for (bitmap in listOf(BinaryBitmap(HybridBinarizer(view)), BinaryBitmap(GlobalHistogramBinarizer(view)))) {
                check()
                attempt { QRCodeMultiReader().decodeMultiple(bitmap, hints).forEach { found.putIfAbsent(it.text, it) } }
                if (found.isEmpty()) attempt {
                    MultiFormatReader().decode(bitmap, hints).let { found.putIfAbsent(it.text, it) }
                }
            }
            if (found.isNotEmpty()) break
        }
        return found.values.map { FoundCode(it.text, label(it.barcodeFormat)) }
    }

    private inline fun attempt(block: () -> Unit) {
        try {
            block()
        } catch (_: ReaderException) {
            // Nothing in this view of the picture.
        } catch (_: IndexOutOfBoundsException) {
            // ZXing can step outside the image on a badly skewed false match.
        } catch (_: IllegalArgumentException) {
            // Same cause, reported by its matrix code.
        }
    }

    private fun label(format: BarcodeFormat) = when (format) {
        BarcodeFormat.QR_CODE -> "QR code"
        BarcodeFormat.EAN_13 -> "EAN-13"
        BarcodeFormat.EAN_8 -> "EAN-8"
        BarcodeFormat.UPC_A -> "UPC-A"
        BarcodeFormat.UPC_E -> "UPC-E"
        BarcodeFormat.PDF_417 -> "PDF417"
        BarcodeFormat.AZTEC -> "Aztec"
        BarcodeFormat.DATA_MATRIX -> "Data Matrix"
        else -> "Barcode"
    }
}
