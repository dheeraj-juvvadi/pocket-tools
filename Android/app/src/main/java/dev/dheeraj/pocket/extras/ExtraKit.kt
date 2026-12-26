package dev.dheeraj.pocket.extras

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** Sizes on top of the host's own font, so the tools match whatever typeface the app uses. */
internal object ExtraType {
    val figure: TextStyle
        @Composable get() = MaterialTheme.typography.displayMedium.copy(
            fontSize = 56.sp, lineHeight = 60.sp, letterSpacing = (-0.04).em,
            fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum",
        )
    val title: TextStyle
        @Composable get() = MaterialTheme.typography.titleLarge.copy(
            fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = (-0.02).em, fontWeight = FontWeight.SemiBold,
        )
    val label: TextStyle
        @Composable get() = MaterialTheme.typography.bodyLarge.copy(
            fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = (-0.01).em, fontWeight = FontWeight.Medium,
        )
    val support: TextStyle
        @Composable get() = MaterialTheme.typography.bodyMedium.copy(
            fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.em, fontFeatureSettings = "tnum",
        )
    val small: TextStyle
        @Composable get() = support.copy(fontSize = 12.sp, lineHeight = 16.sp)
}

internal val Gutter = 20.dp
internal val TileShape = RoundedCornerShape(20.dp)
internal val quiet: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
internal val control: Color @Composable get() = MaterialTheme.colorScheme.surfaceContainerHigh

/** Title bar, scrolling content and an action rail that stays within reach. */
@Composable
internal fun ToolFrame(
    title: String,
    onBack: () -> Unit,
    action: @Composable RowScope.() -> Unit = {},
    rail: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(start = 12.dp, end = Gutter),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
            Spacer(Modifier.width(4.dp))
            Text(
                title, Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge, maxLines = if (largeText) 2 else 1, overflow = TextOverflow.Ellipsis,
            )
            action()
        }
        Column(Modifier.weight(1f).fillMaxWidth(), content = content)
        if (rail != null) Column(
            Modifier.fillMaxWidth().padding(horizontal = Gutter).padding(top = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = rail,
        )
    }
}

/** The quiet action on the left and the main one under the right thumb. Buttons are as wide as their words. */
@Composable
internal fun Actions(secondary: @Composable RowScope.() -> Unit = {}, primary: @Composable RowScope.() -> Unit) {
    Layout({
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = secondary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = primary)
    }, Modifier.fillMaxWidth()) { measurables, constraints ->
        val (left, right) = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val gap = 12.dp.roundToPx()
        val width = constraints.maxWidth
        // Large text can need more than one line. Cutting a button's words short is worse than a taller rail.
        val stacked = left.width > 0 && right.width > 0 && left.width + gap + right.width > width
        val height = if (stacked) left.height + gap + right.height else maxOf(left.height, right.height)
        layout(width, height) {
            left.placeRelative(0, if (stacked) 0 else (height - left.height) / 2)
            right.placeRelative(width - right.width, if (stacked) height - right.height else (height - right.height) / 2)
        }
    }
}

/** True when text is large enough that side by side columns stop working. */
internal val largeText: Boolean
    @Composable get() = LocalDensity.current.fontScale >= 1.3f

/** Scrolling column with the standard gutter, for tools whose content is a set of choices. */
@Composable
internal fun ScrollingContent(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Gutter),
        content = content,
    )
}

@Composable
internal fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Button(
        onClick, modifier.defaultMinSize(minHeight = 56.dp), enabled = enabled, shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
        colors = ButtonDefaults.buttonColors(
            disabledContainerColor = control, disabledContentColor = quiet.copy(alpha = 0.7f),
        ),
    ) { Text(text, style = ExtraType.label.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

@Composable
internal fun QuietButton(
    text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true,
) {
    Button(
        onClick, modifier.defaultMinSize(minHeight = 56.dp), enabled = enabled, shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = control, contentColor = MaterialTheme.colorScheme.onSurface,
            disabledContainerColor = control, disabledContentColor = quiet.copy(alpha = 0.6f),
        ),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = ExtraType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The one number the screen is about. */
@Composable
internal fun Figure(value: String, unit: String, caption: String?, modifier: Modifier = Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}) {
        Row {
            BasicText(
                value, Modifier.weight(1f, fill = false).alignByBaseline(),
                style = ExtraType.figure.copy(color = LocalContentColor.current), maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 28.sp, maxFontSize = 56.sp),
            )
            Spacer(Modifier.width(8.dp))
            Text(unit, Modifier.alignByBaseline(), style = ExtraType.title.copy(fontWeight = FontWeight.Medium), color = quiet)
        }
        if (caption != null) Text(caption, style = ExtraType.support, color = quiet)
    }
}

@Composable
internal fun Hairline(modifier: Modifier = Modifier) =
    HorizontalDivider(modifier, 1.dp, MaterialTheme.colorScheme.outlineVariant)

/** A setting under its name, set off by a hairline. */
@Composable
internal fun Setting(name: String, value: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Hairline()
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f).semantics { heading() }, style = ExtraType.label)
            if (value != null) Text(value, style = ExtraType.label.copy(fontFeatureSettings = "tnum"), color = quiet)
        }
        content()
    }
}

/** One choice from a few. Selection is neutral, because the accent is kept for the action. */
@Composable
internal fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    val touch = LocalHapticFeedback.current
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(control).padding(4.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((value, label) in options) {
            val on = value == selected
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp))
                    .background(if (on) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f) else Color.Transparent)
                    .selectable(on, role = Role.RadioButton) {
                        if (!on) touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        onSelect(value)
                    }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, style = ExtraType.support.copy(fontWeight = FontWeight.Medium),
                    color = if (on) MaterialTheme.colorScheme.onSurface else quiet,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Common values as pills, wrapping when text is large. */
@Composable
internal fun <T> Presets(options: List<Pair<T, String>>, selected: T?, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    val touch = LocalHapticFeedback.current
    // One line that scrolls out to the screen edge. Wrapping would leave a single pill on a row of its own.
    Row(
        modifier.bleed(Gutter).horizontalScroll(rememberScrollState()).padding(horizontal = Gutter).selectableGroup(),
        Arrangement.spacedBy(8.dp),
    ) {
        for ((value, label) in options) {
            val on = value == selected
            Box(
                Modifier.heightIn(min = 48.dp).clip(CircleShape)
                    .background(if (on) MaterialTheme.colorScheme.onSurface else control)
                    .selectable(on, role = Role.RadioButton) {
                        if (!on) touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        onSelect(value)
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, maxLines = 1, style = ExtraType.support.copy(fontWeight = FontWeight.Medium),
                    color = if (on) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
internal fun SwitchRow(name: String, detail: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    val touch = LocalHapticFeedback.current
    Hairline()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .toggleable(checked, role = Role.Switch, onValueChange = { next ->
                touch.performHapticFeedback(if (next) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                onChange(next)
            }).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, style = ExtraType.label)
            if (detail != null) Text(detail, style = ExtraType.support, color = quiet)
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked, null)
    }
}

@Composable
internal fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    suffix: String? = null,
    error: String? = null,
    singleLine: Boolean = true,
    transformation: VisualTransformation = VisualTransformation.None,
    trailing: @Composable (() -> Unit)? = null,
) {
    OutlinedTextField(
        value, onChange, modifier.fillMaxWidth(),
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        textStyle = ExtraType.label, singleLine = singleLine, maxLines = if (singleLine) 1 else 6,
        shape = TileShape, keyboardOptions = keyboard, visualTransformation = transformation,
        suffix = suffix?.let { { Text(it, color = quiet) } },
        trailingIcon = trailing, isError = error != null,
        supportingText = error?.let { { Text(it) } },
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant),
    )
}

@Composable
internal fun NumberField(
    value: String, onChange: (String) -> Unit, label: String, suffix: String, modifier: Modifier = Modifier, error: String? = null,
) = Field(
    value, { onChange(it.filter(Char::isDigit).take(5)) }, label, modifier,
    KeyboardOptions(keyboardType = KeyboardType.Number), suffix, error,
)

/** What went wrong and, in the same sentence, what to do. */
@Composable
internal fun Problem(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(TileShape).background(control).padding(16.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error)
        Text(text, style = ExtraType.support)
    }
}

/** Progress takes over the screen's figure, so the number people watch is in the same place throughout. */
@Composable
internal fun WorkPane(work: Work.Running, units: Int?) {
    val known = work.total > 0
    val fraction by animateFloatAsState(if (known) work.done / work.total.toFloat() else 0f, label = "progress")
    Column(Modifier.fillMaxSize().padding(horizontal = Gutter), verticalArrangement = Arrangement.Center) {
        if (known) {
            val percent = (fraction * 100).toInt().coerceIn(0, 100)
            Column(Modifier.clearAndSetSemantics { contentDescription = "${work.label}, $percent percent" }) {
                Figure("$percent", "%", work.label)
            }
        } else {
            Text(work.label, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = ExtraType.title)
        }
        Spacer(Modifier.height(20.dp))
        Gauge(if (known) fraction else null, Modifier.fillMaxWidth(), units)
        Spacer(Modifier.height(48.dp))
    }
}

/** A gauge lit up to [fraction]. Null means the amount is unknown, so nothing is lit. */
@Composable
internal fun Gauge(fraction: Float?, modifier: Modifier = Modifier, units: Int? = null) {
    val lit = MaterialTheme.colorScheme.primary
    val idle = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    Spacer(modifier.height(20.dp).drawBehind { marks(units, fraction, lit, idle) })
}

/** A page or photo number that fills when its item is chosen. */
@Composable
internal fun OrderMark(number: Int, on: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier.height(26.dp).defaultMinSize(minWidth = 26.dp).clip(CircleShape)
            .background(if (on) colors.primary else colors.background.copy(alpha = 0.88f)).padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "$number", style = ExtraType.small.copy(fontWeight = FontWeight.SemiBold),
            color = if (on) colors.onPrimary else colors.onSurface, maxLines = 1,
        )
    }
}

internal fun count(number: Int, one: String, many: String = one + "s") = "$number ${if (number == 1) one else many}"

@Composable
internal fun selectionBorder(on: Boolean) =
    if (on) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

internal fun Modifier.tap(label: String, onClick: () -> Unit) = clickable(onClickLabel = label, onClick = onClick)

/** Lets a row reach past the page margin on both sides. */
private fun Modifier.bleed(margin: Dp) = layout { measurable, constraints ->
    val extra = margin.roundToPx() * 2
    val placeable = measurable.measure(constraints.copy(minWidth = constraints.maxWidth + extra, maxWidth = constraints.maxWidth + extra))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra / 2, 0) }
}
