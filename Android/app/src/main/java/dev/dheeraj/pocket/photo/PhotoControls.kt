package dev.dheeraj.pocket.photo

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.ColorLens
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.Filter
import androidx.compose.material.icons.outlined.Flip
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.SettingsBackupRestore
import androidx.compose.material.icons.outlined.Texture
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
private fun ControlRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val scroll = rememberScrollState()
    val base = MaterialTheme.colorScheme.background
    val left = remember(base) { Brush.horizontalGradient(listOf(base, base.copy(alpha = 0f))) }
    val right = remember(base) { Brush.horizontalGradient(listOf(base.copy(alpha = 0f), base)) }
    Row(
        modifier.fillMaxWidth().drawWithContent {
            drawContent()
            val fade = 20.dp.toPx().coerceAtMost(size.width / 5)
            val gradient = Size(fade, size.height)
            if (scroll.canScrollBackward) drawRect(left, size = gradient)
            if (scroll.canScrollForward) {
                val start = size.width - fade
                drawContext.transform.translate(start, 0f)
                drawRect(right, size = gradient)
                drawContext.transform.translate(-start, 0f)
            }
        }.horizontalScroll(scroll).padding(horizontal = 8.dp).selectableGroup(),
        verticalAlignment = Alignment.CenterVertically, content = content
    )
}

@Composable
private fun Option(label: String, selected: Boolean, edited: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val reveal = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    Box(
        Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
            .bringIntoViewRequester(reveal)
            .selectable(selected, role = Role.Tab) {
                onClick()
                scope.launch { reveal.bringIntoView() }
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
            maxLines = 1, color = if (selected) colors.primary else colors.onSurfaceVariant)
        if (edited) Spacer(Modifier.align(Alignment.BottomCenter).size(4.dp)
            .background(colors.primary, CircleShape))
    }
}

@Composable
private fun ToolBar(editor: PhotoSession) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant, thickness = .5.dp)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val minWidth = 60.dp * density.fontScale.coerceAtLeast(1f)
        val scroll = minWidth * 5 > maxWidth
        val width = if (scroll) minWidth else maxWidth / 5
        val bar = if (scroll) Modifier.horizontalScroll(rememberScrollState()) else Modifier.fillMaxWidth()
        Row(bar.selectableGroup()) {
            for (tool in PhotoTool.entries) {
                val selected = editor.tool == tool
                val tint = if (selected) colors.primary else colors.onSurfaceVariant
                val icon = when (tool) {
                    PhotoTool.Light -> Icons.Outlined.WbSunny
                    PhotoTool.Colour -> Icons.Outlined.ColorLens
                    PhotoTool.Detail -> Icons.Outlined.Texture
                    PhotoTool.Looks -> Icons.Outlined.Filter
                    PhotoTool.Crop -> Icons.Outlined.Crop
                }
                Column(
                    Modifier.width(width).heightIn(min = 68.dp)
                        .selectable(selected, role = Role.Tab) { editor.select(tool) }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
                ) {
                    Icon(icon, null, Modifier.size(23.dp), tint = tint)
                    Text(tool.label, style = MaterialTheme.typography.labelMedium, color = tint,
                        maxLines = 1, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun InfoBar(editor: PhotoSession, onDetails: () -> Unit) {
    val preview = editor.preview ?: return
    val dimensions = editor.outputSize ?: return
    val colors = MaterialTheme.colorScheme
    val fontScale = LocalDensity.current.fontScale
    val crop = editor.tool == PhotoTool.Crop
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val room = maxWidth > 354.dp * fontScale
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp).heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClickLabel = "Photo information", onClick = onDetails),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!crop && editor.showHistogram) {
                    LiveHistogram(preview.histogram)
                    Spacer(Modifier.width(12.dp))
                }
                if (room || !editor.showHistogram || crop) {
                    Text(dimensions.label, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f))
                }
            }
            if (crop) {
                IconButton(onClick = { editor.frame(editor.recipe.frame.turn()) }) {
                    Icon(Icons.AutoMirrored.Outlined.RotateRight, "Rotate 90 degrees clockwise")
                }
                IconButton(onClick = { editor.frame(editor.recipe.frame.flip()) }) {
                    Icon(Icons.Outlined.Flip, "Mirror horizontally")
                }
                IconButton(onClick = { editor.frame(Frame()) }, enabled = editor.recipe.frame != Frame()) {
                    Icon(Icons.Outlined.SettingsBackupRestore, "Reset crop")
                }
            } else {
                TextButton(
                    onClick = { editor.source?.let { editor.grade(editor.recipe.grade.autoTone(it.baseline.luma)) } },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface)
                ) {
                    Icon(Icons.Outlined.AutoFixHigh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Auto", maxLines = 1)
                }
                IconToggleButton(checked = editor.before, onCheckedChange = { editor.before = it },
                    modifier = Modifier.semantics { contentDescription = "Compare before adjustments" }) {
                    Icon(Icons.Outlined.Compare, null, tint = if (editor.before) colors.primary else colors.onSurface)
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = colors.outlineVariant, thickness = .5.dp)
}

@Composable
private fun AdjustmentPanel(editor: PhotoSession) {
    val controls = when (editor.tool) {
        PhotoTool.Light -> lightControls
        PhotoTool.Colour -> colourControls
        else -> detailControls
    }
    var light by rememberSaveable { mutableStateOf<Adjustment?>(Adjustment.Exposure) }
    var colour by rememberSaveable { mutableStateOf<Adjustment?>(Adjustment.Warmth) }
    var detail by rememberSaveable { mutableStateOf(Adjustment.Sharpness) }
    val current = when (editor.tool) {
        PhotoTool.Light -> light
        PhotoTool.Colour -> colour
        else -> detail
    }
    val grade = editor.recipe.grade
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        key(editor.tool) {
            ControlRow(Modifier.weight(1f)) {
                controls.forEach { control ->
                    Option(control.label, current == control, grade[control] != control.neutral) {
                        when (editor.tool) {
                            PhotoTool.Light -> light = control
                            PhotoTool.Colour -> colour = control
                            else -> detail = control
                        }
                    }
                }
            }
        }
        if (editor.tool != PhotoTool.Detail) {
            VerticalDivider(Modifier.height(18.dp), color = MaterialTheme.colorScheme.outlineVariant)
            if (editor.tool == PhotoTool.Light) {
                Option("Curve", light == null, grade.curve != linearCurve) { light = null }
            } else {
                Option("Mix", colour == null, grade.mixer.isNotEmpty()) { colour = null }
            }
            Spacer(Modifier.width(8.dp))
        }
    }
    when {
        current != null -> key(current) {
            EditRuler(editor, current, grade[current])
        }
        editor.tool == PhotoTool.Light -> CurveControl(editor)
        else -> Mixer(editor)
    }
}

@Composable
private fun EditRuler(editor: PhotoSession, setting: Adjustment, value: Int) {
    PhotoRuler(
        setting.label, value, setting.format(value), setting.first, setting.last, setting.neutral, setting.step,
        onChange = { v, draft ->
            if (setting == Adjustment.Angle) editor.frame(editor.recipe.frame.copy(angle = v), draft)
            else editor.grade(editor.recipe.grade.set(setting, v), draft)
        },
        onFinish = editor::commit
    )
}

@Composable
private fun Mixer(editor: PhotoSession) {
    val colors = MaterialTheme.colorScheme
    var band by rememberSaveable { mutableStateOf(Band.Red) }
    var axis by rememberSaveable { mutableStateOf(MixAxis.Hue) }
    val mix = editor.recipe.grade.mixer[band] ?: Mix()
    ControlRow {
        Band.entries.forEach { tone ->
            val selected = tone == band
            Box(
                Modifier.size(48.dp).clip(CircleShape)
                    .selectable(selected, role = Role.RadioButton) { band = tone }
                    .semantics { contentDescription = tone.label },
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.size(31.dp)
                    .then(if (selected) Modifier.border(1.6.dp, colors.onSurface, CircleShape) else Modifier)
                    .padding(4.dp)
                    .background(Color.hsv(tone.degrees.toFloat(), .8f, 1f), CircleShape))
            }
        }
    }
    ControlRow {
        MixAxis.entries.forEach { channel ->
            Option(channel.label, channel == axis, mix[channel] != 0) { axis = channel }
        }
    }
    PhotoRuler(
        "${band.label} ${axis.label}", mix[axis], Adjustment.Saturation.format(mix[axis]),
        -100, 100, 0, 1,
        onChange = { value, draft -> editor.grade(editor.recipe.grade.mix(band, axis, value), draft) },
        onFinish = editor::commit
    )
}

@Composable
private fun LookPanel(editor: PhotoSession, onSave: () -> Unit, onPresets: () -> Unit) {
    val grade = editor.recipe.grade
    val colors = MaterialTheme.colorScheme
    val touch = androidx.compose.ui.platform.LocalHapticFeedback.current
    val showPresetActions = grade != Grade() || editor.presets.isNotEmpty()
    val thumbnailHeight = 68.dp
    ControlRow {
        Look.entries.forEach { look ->
            val selected = grade.look == look
            val thumbnail = editor.thumbnails[look] ?: editor.source?.draft
            val reveal = remember { BringIntoViewRequester() }
            val scope = rememberCoroutineScope()
            Column(
                Modifier.width(86.dp).bringIntoViewRequester(reveal).clip(RoundedCornerShape(15.dp))
                    .selectable(selected, role = Role.RadioButton) {
                        if (!selected) {
                            touch.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                            editor.grade(grade.withLook(look))
                            scope.launch { reveal.bringIntoView() }
                        }
                    }
                    .padding(vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (thumbnail != null) Image(
                    thumbnail.asImageBitmap(), null, contentScale = ContentScale.Crop,
                    modifier = Modifier.size(82.dp, thumbnailHeight)
                        .then(if (selected) Modifier.border(2.dp, colors.primary, RoundedCornerShape(15.dp)) else Modifier)
                        .padding(4.dp).clip(RoundedCornerShape(11.dp))
                )
                Text(look.label, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                    color = if (selected) colors.primary else colors.onSurface)
            }
        }
    }
    if (grade.look != Look.None) {
        LookStrength(editor)
        grade.look.film?.let { profile ->
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    touch.performHapticFeedback(if (grade.filmGrain) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff
                        else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn)
                    editor.grade(grade.copy(filmGrain = !grade.filmGrain))
                }) {
                    Icon(Icons.Outlined.Texture, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (grade.filmGrain) "Grain on" else "Grain off")
                }
                var menu by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { menu = true }) {
                        Icon(Icons.Outlined.Filter, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(grade.border.label)
                    }
                    androidx.compose.material3.DropdownMenu(menu, { menu = false }) {
                        FilmBorder.entries.forEach { edge ->
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(edge.label, color = if (grade.border == edge) colors.primary else colors.onSurface) },
                                onClick = {
                                    menu = false
                                    touch.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                                    editor.grade(grade.copy(border = edge))
                                })
                        }
                    }
                }
                TextButton(onClick = onSave) { Text("Save preset") }
            }
            Text(profile.caption, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = 22.dp, end = 16.dp, bottom = 4.dp))
        }
    } else if (showPresetActions) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (grade != Grade()) TextButton(onClick = onSave) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                Text("Save preset")
            }
            if (editor.presets.isNotEmpty()) TextButton(onClick = onPresets) {
                Text("My presets (${editor.presets.size})")
            }
        }
    }
}

@Composable
private fun LookStrength(editor: PhotoSession) {
    val amount = editor.recipe.grade.amount
    val touch = androidx.compose.ui.platform.LocalHapticFeedback.current
    fun apply(value: Int, draft: Boolean = false) {
        val before = editor.recipe.grade.amount
        if (before != value && (!draft || value == 0 || value == 100 || before / 10 != value / 10))
            touch.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
        editor.grade(editor.recipe.grade.set(Adjustment.Amount, value), draft)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = { apply(amount - 1) }, enabled = amount > 0) {
            Icon(Icons.Outlined.Remove, "Decrease Intensity")
        }
        Slider(
            value = amount.toFloat(), valueRange = 0f..100f,
            onValueChange = { apply(it.roundToInt(), true) },
            onValueChangeFinished = editor::commit,
            modifier = Modifier.weight(1f).semantics {
                contentDescription = "Look intensity"
                stateDescription = "$amount%"
            }
        )
        Text("$amount%", style = MaterialTheme.typography.titleSmall, modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClickLabel = "Reset intensity") { apply(100) }
            .padding(horizontal = 10.dp, vertical = 14.dp))
        IconButton(onClick = { apply(amount + 1) }, enabled = amount < 100) {
            Icon(Icons.Outlined.Add, "Increase Intensity")
        }
    }
}

@Composable
private fun CropPanel(editor: PhotoSession) {
    val frame = editor.recipe.frame
    val source = editor.source ?: return
    ControlRow {
        Aspect.entries.forEach { aspect ->
            Option(aspect.label, frame.aspect == aspect) { editor.frame(frame.cropTo(aspect, source.size)) }
        }
    }
    EditRuler(editor, Adjustment.Angle, frame.angle)
}

@Composable
internal fun PhotoControls(
    editor: PhotoSession, onSavePreset: () -> Unit, onPresets: () -> Unit, onDetails: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier) {
        InfoBar(editor, onDetails)
        when (editor.tool) {
            PhotoTool.Crop -> CropPanel(editor)
            PhotoTool.Looks -> LookPanel(editor, onSavePreset, onPresets)
            else -> AdjustmentPanel(editor)
        }
        ToolBar(editor)
    }
}
