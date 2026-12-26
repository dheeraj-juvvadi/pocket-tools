package dev.dheeraj.pocket.extras

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException

private enum class CodeKind(val label: String) { Link("Link"), Text("Text"), Wifi("Wi-Fi"), Contact("Contact"), Upi("UPI") }

private enum class Next { Save, Share }

private class CodeState {
    var kind by mutableStateOf(CodeKind.Link)
    var link by mutableStateOf("")
    var text by mutableStateOf("")
    var network by mutableStateOf("")
    var password by mutableStateOf("")
    var security by mutableStateOf(QrPayload.WifiSecurity.Wpa)
    var hidden by mutableStateOf(false)
    var name by mutableStateOf("")
    var phone by mutableStateOf("")
    var email by mutableStateOf("")
    var company by mutableStateOf("")
    var payee by mutableStateOf("")
    var payeeName by mutableStateOf("")
    var amount by mutableStateOf("")
    var note by mutableStateOf("")
    var svg by mutableStateOf(false)

    /** What to do as soon as the file is ready, so one tap is enough. */
    var next: Next? by mutableStateOf(null)

    /** Empty until there is enough to make a working code. */
    fun payload(): String = when (kind) {
        CodeKind.Link -> QrPayload.link(link)
        CodeKind.Text -> text
        CodeKind.Wifi -> if (security != QrPayload.WifiSecurity.Open && password.isEmpty()) "" else QrPayload.wifi(network, password, security, hidden)
        CodeKind.Contact -> QrPayload.contact(name, phone, email, company)
        CodeKind.Upi -> QrPayload.upi(payee, payeeName, amount, note)
    }

    fun fileName(): String {
        val subject = when (kind) {
            CodeKind.Link -> runCatching { Uri.parse(QrPayload.link(link)).host }.getOrNull()?.removePrefix("www.")
            CodeKind.Text -> null
            CodeKind.Wifi -> network
            CodeKind.Contact -> name
            CodeKind.Upi -> payeeName
        }
        return FileNames.stem("QR ${subject.orEmpty().trim()}".trim() + ".x")
    }
}

@Composable
internal fun CreateCodeScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit,
                              initial: String? = null) {
    val state = session.state {
        CodeState().apply {
            if (!initial.isNullOrBlank()) {
                if (initial.startsWith("http://") || initial.startsWith("https://")) link = initial
                else { kind = CodeKind.Text; text = initial }
            }
        }
    }
    val payload = state.payload()
    val matrix = remember(payload) { if (payload.isEmpty()) null else QrMatrix.of(payload) }
    val work = session.work

    LaunchedEffect(work, state.next) {
        if (work is Work.Finished) {
            val next = state.next
            state.next = null
            when (next) { Next.Save -> delivery.save(); Next.Share -> delivery.share(); null -> Unit }
        }
    }
    // A finished file belongs to the choices that made it.
    LaunchedEffect(payload, state.svg) { if (state.next == null) session.edit() }

    fun make(next: Next) {
        val code = matrix ?: return
        state.next = next
        val name = state.fileName()
        val svg = state.svg
        session.produce("Drawing code") { folder -> Output(listOf(drawCode(code, name, svg, folder))) }
    }

    ToolFrame(
        entry.title, onBack,
        rail = {
            session.problem?.let { Problem(it) }
            (work as? Work.Finished)?.saved?.let { SavedLine(it) }
            val ready = matrix != null && work !is Work.Running
            Actions(
                secondary = { QuietButton("Share", { make(Next.Share) }, icon = Icons.Outlined.Share, enabled = ready) },
                primary = { PrimaryButton(if (state.svg) "Save SVG" else "Save PNG", { make(Next.Save) }, enabled = ready) },
            )
        },
    ) {
        ScrollingContent {
            Spacer(Modifier.height(12.dp))
            CodePreview(matrix, tooLong = payload.isNotEmpty() && matrix == null)
            Spacer(Modifier.height(20.dp))
            Presets(CodeKind.entries.map { it to it.label }, state.kind, { state.kind = it })
            Spacer(Modifier.height(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { CodeFields(state) }
            Spacer(Modifier.height(20.dp))
            Setting("File") {
                Segmented(listOf(false to "PNG picture", true to "SVG for print"), state.svg, { state.svg = it })
            }
        }
    }
}

private fun drawCode(code: QrMatrix, name: String, svg: Boolean, folder: File): OutputFile {
    if (svg) {
        val file = File(folder, "$name.svg").apply { writeText(code.toSvg()) }
        return OutputFile(file, file.name, "image/svg+xml")
    }
    val (pixels, side) = code.toPixels(1200)
    val bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
    val file = File(folder, "$name.png")
    file.outputStream().use { if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("encoder failed") }
    bitmap.recycle()
    return OutputFile(file, file.name, "image/png", "$side × $side")
}

@Composable
private fun CodePreview(matrix: QrMatrix?, tooLong: Boolean) = Box(Modifier.fillMaxWidth(), Alignment.Center) {
    // Scanners need dark on light with a clear margin, so this tile stays white in every theme.
    Box(
        Modifier.widthIn(max = 232.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(20.dp))
            .background(if (matrix == null) control else Color.White),
        Alignment.Center,
    ) {
        if (matrix != null) {
            val image = remember(matrix) {
                val (pixels, side) = matrix.toPixels(1)
                Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888).asImageBitmap()
            }
            Image(image, "QR code preview", Modifier.fillMaxSize(), contentScale = ContentScale.Fit, filterQuality = FilterQuality.None)
        } else if (tooLong) {
            Text("Too long for a QR code", Modifier.padding(24.dp), style = ExtraType.support, color = quiet)
        } else {
            Icon(Icons.Outlined.QrCode2, null, Modifier.size(72.dp), tint = quiet.copy(alpha = 0.5f))
        }
    }
}

@Composable
private fun CodeFields(state: CodeState) {
    fun keys(type: KeyboardType, words: Boolean = false) = KeyboardOptions(
        capitalization = if (words) KeyboardCapitalization.Words else KeyboardCapitalization.None,
        autoCorrectEnabled = false, keyboardType = type, imeAction = ImeAction.Next,
    )
    when (state.kind) {
        CodeKind.Link -> Field(state.link, { state.link = it }, "Web address", keyboard = keys(KeyboardType.Uri))
        CodeKind.Text -> Field(state.text, { state.text = it }, "Text", singleLine = false)
        CodeKind.Wifi -> {
            Field(state.network, { state.network = it }, "Network name", keyboard = keys(KeyboardType.Text))
            Segmented(QrPayload.WifiSecurity.entries.map { it to it.label }, state.security, { state.security = it })
            if (state.security != QrPayload.WifiSecurity.Open) PasswordField(state.password, { state.password = it }, "Password", ImeAction.Done)
            SwitchRow("Hidden network", null, state.hidden) { state.hidden = it }
        }
        CodeKind.Contact -> {
            Field(state.name, { state.name = it }, "Name", keyboard = keys(KeyboardType.Text, words = true))
            Field(state.phone, { state.phone = it }, "Phone", keyboard = keys(KeyboardType.Phone))
            Field(state.email, { state.email = it }, "Email", keyboard = keys(KeyboardType.Email))
            Field(state.company, { state.company = it }, "Company", keyboard = keys(KeyboardType.Text, words = true))
        }
        CodeKind.Upi -> {
            Field(
                state.payee, { state.payee = it }, "UPI ID", keyboard = keys(KeyboardType.Email),
                error = if (state.payee.contains('@') && state.payee.substringAfter('@').length > 1 && !QrPayload.isUpiAddress(state.payee)) "Use the form name@bank" else null,
            )
            Field(state.payeeName, { state.payeeName = it }, "Name", keyboard = keys(KeyboardType.Text, words = true))
            Field(
                state.amount, { value -> state.amount = value.filter { it.isDigit() || it == '.' } }, "Amount, optional",
                keyboard = keys(KeyboardType.Decimal), suffix = "₹",
                error = if (state.amount.isNotEmpty() && !QrPayload.isAmount(state.amount)) "Enter an amount such as 250 or 99.50" else null,
            )
            Field(state.note, { state.note = it }, "Note, optional", keyboard = keys(KeyboardType.Text))
        }
    }
}

// Read

private class ReadState {
    var picture: Bitmap? by mutableStateOf(null)
    val found = mutableStateListOf<FoundCode>()
}

@Composable
internal fun ReadCodeScreen(entry: ExtraTool, session: ExtraSession, onBack: () -> Unit) {
    val state = session.state { ReadState() }
    val context = LocalContext.current
    val picker = rememberPhotoPicker(session, many = false) { uris ->
        session.load("Looking for codes") {
            state.found.clear()
            state.picture = null
            val imported = session.import(uris[0], this)
            try {
                val found = PhotoEngine.readCodes(imported.file, ::check)
                if (found.isEmpty()) throw ToolException("No code found in this picture. Try a sharper one, or crop closer to the code.")
                state.picture = PhotoEngine.preview(imported.file, 900)
                state.found += found
            } finally {
                imported.file.delete()
            }
        }
    }
    val work = session.work
    if (work is Work.Running) {
        ToolFrame(entry.title, session::cancel, rail = { Actions(secondary = { QuietButton("Cancel", session::cancel) }, primary = {}) }) { WorkPane(work, null) }
        return
    }
    if (state.found.isEmpty()) {
        ToolFrame(entry.title, onBack) {
            EmptyTool(Subject.Code, "Reads QR codes and barcodes in a screenshot or photo.", session) {
                PhotoPickerActions(picker, "Choose picture")
            }
        }
        return
    }
    ToolFrame(
        entry.title, onBack,
        rail = {
            session.problem?.let { Problem(it) }
            Actions(primary = {}, secondary = { QuietButton("Choose another", picker.gallery) })
        },
    ) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = Gutter)) {
            item {
                Spacer(Modifier.height(12.dp))
                Picture(state.picture, "The picture you chose", Modifier.fillMaxWidth().height(180.dp), ContentScale.Fit)
                Spacer(Modifier.height(24.dp))
            }
            items(state.found) { code ->
                Hairline()
                FoundRow(code, { session.problem = it }, context)
            }
        }
    }
}

@Composable
private fun FoundRow(code: FoundCode, report: (String?) -> Unit, context: Context) {
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), Arrangement.spacedBy(12.dp)) {
        Text(code.kind, style = ExtraType.support, color = quiet)
        val action = code.action
        if (action is CodeAction.Wifi) {
            Text(action.name, style = ExtraType.title)
            Text(action.password ?: "No password", style = ExtraType.label, color = quiet)
        } else {
            SelectionContainer { Text(code.text, style = ExtraType.label, maxLines = 12, overflow = TextOverflow.Ellipsis) }
        }
        Actions(
            secondary = {
                val secret = action is CodeAction.Wifi
                val value = (action as? CodeAction.Wifi)?.password ?: code.text
                QuietButton(if (secret && action.password != null) "Copy password" else "Copy", { copy(context, value, secret) }, icon = Icons.Outlined.ContentCopy)
            },
            primary = {
                if (action is CodeAction.Open) PrimaryButton("Open", {
                    report(null)
                    try {
                        val scheme = Uri.parse(action.uri).normalizeScheme()
                        context.startActivity(Intent(Intent.ACTION_VIEW, scheme).addCategory(Intent.CATEGORY_BROWSABLE))
                    } catch (_: ActivityNotFoundException) {
                        report("No app on this phone opens this code. You can still copy it.")
                    }
                })
            },
        )
    }
}

/** Android 13 and later confirm the copy themselves, and keep a marked secret out of that preview. */
private fun copy(context: Context, text: String, secret: Boolean) {
    val clip = ClipData.newPlainText("QR code", text)
    if (secret && Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
