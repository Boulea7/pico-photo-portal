package io.github.boulea7.photoportal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.scrollByOffset
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import kotlinx.coroutines.launch

internal val Ink = Color(0xFF182428)
internal val Muted = Color(0xFF303D41)
internal val Hairline = Color(0x332C4149)
internal val ControlShape = RoundedCornerShape(14.dp)
internal val SpatialPanel = staticCompositionLocalOf { false }
internal val UnlockAudio = staticCompositionLocalOf<() -> Unit> { {} }

internal enum class Glyph(val path: String) {
    Capture("M3 9V5a2 2 0 0 1 2-2h4 M15 3h4a2 2 0 0 1 2 2v4 M21 15v4a2 2 0 0 1-2 2h-4 M9 21H5a2 2 0 0 1-2-2v-4 M12 8a4 4 0 1 0 0 8a4 4 0 0 0 0-8z"),
    Gallery("M4 7V5a2 2 0 0 1 2-2h12 M5 8h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-9a2 2 0 0 1 2-2z M4 18l4-4 3 3 4-5 5 6"),
    More("M5.6 12h.8 M11.6 12h.8 M17.6 12h.8"),
    Back("M14.8 5l-7 7 7 7"),
    Next("M9.5 6.5l5.5 5.5-5.5 5.5"),
    Down("M6.5 9.5l5.5 5.5 5.5-5.5"),
    Space("M3.3 9V5a1.7 1.7 0 0 1 1.7-1.7h4 M15 3.3h4A1.7 1.7 0 0 1 20.7 5v4 M20.7 15v4a1.7 1.7 0 0 1-1.7 1.7h-4 M9 20.7H5A1.7 1.7 0 0 1 3.3 19v-4 M7.5 9.7l4.5-2.6 4.5 2.6v5.1L12 17.4l-4.5-2.6z M7.7 9.9l4.3 2.5 4.3-2.5 M12 12.4v4.6"),
    Phone("M8 2.7h8a2 2 0 0 1 2 2v14.6a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V4.7a2 2 0 0 1 2-2z M10.5 18.6h3"),
    Import("M4 14v4.5A1.5 1.5 0 0 0 5.5 20h13a1.5 1.5 0 0 0 1.5-1.5V14 M12 3v12 M7.5 10.5l4.5 4.7 4.5-4.7"),
    Sound("M3 9h4l5-4v14l-5-4H3z M15.5 8.5a5 5 0 0 1 0 7 M18 5.5a9 9 0 0 1 0 13"),
    Silent("M3 9h4l5-4v14l-5-4H3z M16 9l5 6 M21 9l-5 6"),
    Check("M4.5 12.5l5 5L20 6.5"),
    Connect("M10 7.5l2-2a4.5 4.5 0 0 1 6.4 6.4l-2 2 M14 16.5l-2 2a4.5 4.5 0 0 1-6.4-6.4l2-2 M8.5 15.5l7-7"),
}

@Composable internal fun Mark(glyph: Glyph, size: Int = 23, color: Color = Ink) {
    val path = remember(glyph) { PathParser().parsePathString(glyph.path).toPath() }
    Canvas(Modifier.size(size.dp)) {
        scale(this.size.width / 24, this.size.height / 24, Offset.Zero) {
            drawPath(path, color, style = Stroke(if (glyph == Glyph.More) 3.3f else 1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable internal fun Label(
    text: String, size: Int = 17, color: Color = Ink, medium: Boolean = false,
    modifier: Modifier = Modifier, lines: Int = Int.MAX_VALUE,
) {
    BasicText(text, modifier, style = TextStyle(color = color, fontSize = size.sp, lineHeight = (size * 1.34f).sp,
        fontFamily = FontFamily.SansSerif, fontWeight = if (medium) FontWeight.Medium else FontWeight.Normal),
        maxLines = lines, overflow = TextOverflow.Ellipsis)
}

@Composable internal fun Modifier.gazeTarget(enabled: Boolean = true): Modifier =
    if (SpatialPanel.current) this.spatialHoverEffect(enabled = enabled) else this

@Composable internal fun Modifier.panelScroll(): Modifier {
    val state = rememberScrollState()
    return panelScrollActions(state).verticalScroll(state)
}

@Composable internal fun Modifier.panelScrollActions(state: ScrollableState): Modifier {
    if (SpatialPanel.current) return this
    val scope = rememberCoroutineScope()
    // The SDK's accessibility scroll calls an OS 6 framework class. Use the same list state on older systems.
    return semantics {
        scrollBy { _, y ->
            val canMove = y > 0 && state.canScrollForward || y < 0 && state.canScrollBackward
            if (canMove) scope.launch { state.scrollBy(y) }
            canMove
        }
        scrollByOffset { offset -> Offset(0f, state.scrollBy(offset.y)) }
    }
}

@Composable internal fun Target(
    action: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    description: String? = null, outline: Boolean = false, content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val unlock = UnlockAudio.current
    // Eye-only feedback is drawn by the PICO compositor. These states cover keyboard, pointer and press.
    val fill = when {
        enabled && pressed -> Color(0x370E303D)
        enabled && (focused || hovered) -> Color.White.copy(alpha = .86f)
        else -> Color.Transparent
    }
    val edge = when {
        enabled && focused -> Modifier.border(2.dp, Ink, ControlShape)
        outline -> Modifier.border(1.5.dp, Color(0x99506166), ControlShape)
        enabled && hovered -> Modifier.border(1.dp, Hairline, ControlShape)
        else -> Modifier
    }
    Box(modifier.sizeIn(minWidth = 56.dp, minHeight = 56.dp).clip(ControlShape).gazeTarget(enabled)
        .background(fill).then(edge).alpha(if (enabled) 1f else .45f)
        .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
        .clickable(interaction, indication = null, enabled = enabled, role = Role.Button) { unlock(); action() },
        contentAlignment = Alignment.Center) { content() }
}

@Composable internal fun Action(
    text: String, action: () -> Unit, glyph: Glyph? = null, modifier: Modifier = Modifier,
    enabled: Boolean = true, outline: Boolean = false,
) {
    Target(action, modifier, enabled = enabled, outline = outline) {
        Row(Modifier.heightIn(min = 56.dp).padding(horizontal = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (glyph != null) Mark(glyph)
            Label(text, size = 17, medium = true, lines = 2)
        }
    }
}
