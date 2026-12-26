package dev.dheeraj.pocket.fit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private val quickLimits = listOf(50, 100, 200, 500)

@Composable
private fun NumericInput(
    value: String, title: String, unit: String, valid: Boolean, enabled: Boolean, modifier: Modifier,
    label: Boolean = true, next: Boolean = false, onChange: (String) -> Unit
) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = value, onValueChange = { onChange(it.take(10)) }, singleLine = true, isError = !valid, enabled = enabled,
        modifier = modifier.semantics { contentDescription = title },
        label = if (label) ({ Text(title) }) else null, suffix = { Text(unit) },
        shape = RoundedCornerShape(15.dp),
        textStyle = MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.End),
        keyboardOptions = KeyboardOptions(keyboardType = if (unit == "MB") KeyboardType.Decimal else KeyboardType.Number,
            imeAction = if (next) ImeAction.Next else ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() },
            onNext = { focus.moveFocus(FocusDirection.Next) })
    )
}

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean, modifier: Modifier, onSelect: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    Box(
        modifier.clip(RoundedCornerShape(15.dp))
            .background(if (selected) colors.primary else colors.surfaceContainer)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = {
                if (!selected) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                onSelect()
            })
            .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = if (selected) colors.onPrimary else colors.onSurface,
            style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun LimitChooser(draft: FitDraft, enabled: Boolean, change: (FitDraft, Boolean) -> Unit) {
    val focus = LocalFocusManager.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val small = maxWidth < 272.dp * scale
        val presets = if (maxWidth < 294.dp * scale) 2 else 4
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(false, true).forEach { mb ->
                    Choice(if (mb) "MB" else "KB", draft.mb == mb, enabled, Modifier.weight(1f)) {
                        focus.clearFocus()
                        if (draft.mb != mb) change(draft.switchUnit(mb), true)
                    }
                }
            }
            val field: @Composable (Modifier) -> Unit = { modifier ->
                NumericInput(draft.limit, "File limit", if (draft.mb) "MB" else "KB", draft.kb != null, enabled, modifier, label = small) {
                    change(draft.copy(limit = it), false)
                }
            }
            if (small) {
                field(Modifier.fillMaxWidth())
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("File limit", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    field(Modifier.width(132.dp * scale.coerceIn(1f, 1.6f)))
                }
            }
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                (if (draft.mb) listOf(1000, 2000, 5000, 10000) else quickLimits).chunked(presets).forEach { limits ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        limits.forEach { kb ->
                            Choice(if (draft.mb) (kb / 1000).toString() + " MB" else "$kb KB", draft.kb == kb, enabled, Modifier.weight(1f)) {
                                focus.clearFocus()
                                change(draft.copy(limit = (if (draft.mb) kb / 1000 else kb).toString()), true)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PixelControls(session: FitSession, enabled: Boolean) {
    val draft = session.draft
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    val touch = LocalHapticFeedback.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .toggleable(value = draft.exact, enabled = enabled, role = Role.Switch,
                onValueChange = {
                    focus.clearFocus()
                    touch.performHapticFeedback(if (it) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                    session.usePixels(it)
                })
            .heightIn(min = 58.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Exact pixels", style = MaterialTheme.typography.titleMedium)
            if (!draft.exact) Text("Automatic size, same proportions", style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant)
        }
        Switch(checked = draft.exact, onCheckedChange = null, enabled = enabled)
    }
    if (!draft.exact) return
    Spacer(Modifier.height(10.dp))
    val widthField: @Composable (Modifier) -> Unit = { modifier ->
        NumericInput(draft.width, "Width", "px", draft.w != null, enabled, modifier, next = true) {
            session.update(draft.copy(width = it, x = .5f, y = .5f))
        }
    }
    val heightField: @Composable (Modifier) -> Unit = { modifier ->
        NumericInput(draft.height, "Height", "px", draft.h != null, enabled, modifier) {
            session.update(draft.copy(height = it, x = .5f, y = .5f))
        }
    }
    val swap: @Composable () -> Unit = {
        IconButton(enabled = enabled, onClick = {
            focus.clearFocus()
            session.update(draft.copy(width = draft.height, height = draft.width, x = .5f, y = .5f), true)
        }) {
            Icon(Icons.AutoMirrored.Outlined.CompareArrows, "Swap width and height")
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 292.dp * LocalDensity.current.fontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) { widthField(Modifier.weight(1f)); swap() }
                heightField(Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                widthField(Modifier.weight(1f))
                swap()
                heightField(Modifier.weight(1f))
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(Framing.Fit to "Fit on white", Framing.Crop to "Crop to fill").forEach { (mode, label) ->
            Choice(label, draft.framing == mode, enabled, Modifier.weight(1f)) {
                focus.clearFocus()
                session.update(draft.copy(framing = mode), immediate = true)
            }
        }
    }
    if (draft.problem == null) {
        val spec = draft.spec() ?: return
        val original = session.input?.photo?.size ?: return
        val sameShape = spec.fixed?.let { it.w.toLong() * original.h == original.w.toLong() * it.h } == true
        if (!sameShape) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (spec.crop) "Drag the photo to reframe it." else "White margins keep the whole photo.",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant
                )
                if (spec.crop && (draft.x != .5f || draft.y != .5f)) {
                    TextButton(onClick = { session.update(draft.copy(x = .5f, y = .5f), true) }) {
                        Icon(Icons.Outlined.CenterFocusStrong, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Centre")
                    }
                }
            }
        }
    }
}

@Composable
internal fun FitControls(session: FitSession) {
    val colors = MaterialTheme.colorScheme
    val enabled = !session.loading && !session.writing
    val issue = session.draft.problem ?: session.problem
    Column(Modifier.fillMaxWidth()) {
        LimitChooser(session.draft, enabled, session::update)
        Spacer(Modifier.height(18.dp))
        HorizontalDivider(color = colors.outlineVariant)
        Spacer(Modifier.height(8.dp))
        PixelControls(session, enabled)
        if (issue != null) {
            Text(issue, style = MaterialTheme.typography.bodyMedium, color = colors.error,
                modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
        } else if ((session.output?.encoded?.quality ?: 100) < 32) {
            Text("Fine detail may blur at this limit. Use fewer pixels if the form allows.",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
        }
        Spacer(Modifier.height(12.dp))
        Text("No camera or location details. 1 MB = 1,000 KB. Each KB is 1,000 bytes.",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}
