package com.evanna.player

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import kotlin.math.roundToInt
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import com.evanna.player.ui.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.LayoutDirection
import android.os.SystemClock
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveable
import com.evanna.player.library.ArtworkImage
import com.evanna.player.library.Lyrics
import com.evanna.player.ui.glass.GlassSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun routeLabel(route: String) = when (route) { "ANDROID" -> "Android audio"; "DIRECT_USB" -> "Direct USB"; "DLNA" -> "Network speaker"; else -> "Choose output" }

/** Title row for pushed screens: an accent chevron and a centred title. */
@Composable
internal fun ScreenHeader(title: String, onBack: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(top = 4.dp)) {
        IconButton(onClick = onBack, modifier = Modifier.align(Alignment.CenterStart).semantics { contentDescription = "Back" }) {
            Icon(PlayerIcons.ChevronLeft, contentDescription = null, tint = EvannaDesign.colorScheme.primary,
                modifier = Modifier.size(32.dp))
        }
        Text(title, style = EvannaDesign.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 56.dp).semantics { heading() })
    }
}

// Settings as an iOS inset-grouped list: a gray header above each rounded group, rows split by hairlines that start at the
// text, notes in a footer under the group. Rows are 17 sp, notes 13 sp.
private val SectionShape = RoundedCornerShape(22.dp).continuous()
internal val RowTitleStyle = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = (-0.2).sp)
internal val RowNoteStyle = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
private val SectionHeaderStyle = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
/** Where row text starts when the row has a 30 dp icon tile: the hairlines start there too. */
internal val SettingsTileInset = 60.dp
/** Rows inside a [SettingsSection] get the group's 16 dp side padding; on a plain list they sit almost flush. */
private val LocalInSection = staticCompositionLocalOf { false }

/** The rows of one [SettingsSection], in order. A [key] keeps a row's state when rows above it come and go. */
internal class SettingsRows {
    internal val rows = mutableListOf<Pair<Any?, @Composable () -> Unit>>()
    fun row(key: Any? = null, content: @Composable () -> Unit) { rows += key to content }
}

/** One iOS group: [header] above, the rows in one rounded card, [footer] notes below. */
@Composable
internal fun SettingsSection(header: String? = null, footer: String? = null, separatorInset: Dp = 16.dp, choices: Boolean = false,
    rows: SettingsRows.() -> Unit,
) {
    val colors = EvannaDesign.colorScheme
    val separator = AppleColors.separator(LocalLookStyle.current.look.dark)
    val content = SettingsRows().apply(rows).rows
    Column(Modifier.fillMaxWidth()) {
        if (header != null) Text(header, style = SectionHeaderStyle, color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 7.dp).semantics { heading() })
        if (content.isNotEmpty()) Surface(Modifier.fillMaxWidth(), shape = SectionShape, color = colors.surfaceContainer) {
            Column(if (choices) Modifier.selectableGroup() else Modifier) {
                CompositionLocalProvider(LocalInSection provides true) {
                    content.forEachIndexed { index, (rowKey, row) ->
                        key(rowKey ?: "row $index") {
                            if (index > 0) Box(Modifier.padding(start = separatorInset).fillMaxWidth().height(0.5.dp).background(separator))
                            row()
                        }
                    }
                }
            }
        }
        if (footer != null) Text(footer, style = RowNoteStyle, color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 7.dp))
    }
}

@Composable
private fun rowPadding() = if (LocalInSection.current) 16.dp else 4.dp

/** A row for anything that isn't a plain link, choice or switch: a status line, a slider, a segmented control. */
@Composable
internal fun SettingsCell(vertical: Dp = 10.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = rowPadding(), vertical = vertical),
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically), content = content)
}

@Composable
private fun RowText(title: String, note: String?, enabled: Boolean, modifier: Modifier, extra: List<String> = emptyList()) {
    val muted = EvannaDesign.colorScheme.onSurfaceVariant
    Column(modifier) {
        Text(title, style = RowTitleStyle, color = if (enabled) EvannaDesign.colorScheme.onSurface else muted.copy(alpha = 0.6f))
        for (line in listOfNotNull(note) + extra) Text(line, style = RowNoteStyle, color = muted)
    }
}

/** A 30 dp rounded tile with a white glyph, as in iOS Settings. */
@Composable
private fun IconTile(icon: ImageVector, color: Color) {
    Box(Modifier.size(30.dp).background(color, TileShape), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(19.dp))
    }
}
private val TileShape = RoundedCornerShape(8.dp).continuous()

/**
 * A row that opens another screen: an optional icon tile, the label (with an optional note under it), an optional
 * [value] in gray and the chevron.
 */
@Composable
internal fun SettingsLink(label: String, subtitle: String? = null, icon: ImageVector? = null, tile: Color? = null,
    value: String? = null, onClick: () -> Unit,
) {
    val muted = EvannaDesign.colorScheme.onSurfaceVariant
    val content: @Composable (Boolean) -> Unit = { stackValue ->
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = rowPadding(), vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                if (tile != null) IconTile(icon, tile)
                else Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = muted)
                Spacer(Modifier.width(14.dp))
            }
            RowText(label, subtitle, true, Modifier.weight(1f), if (stackValue) listOfNotNull(value) else emptyList())
            if (value != null && !stackValue) Text(value, style = RowTitleStyle, color = muted, maxLines = 1,
                modifier = Modifier.padding(start = 12.dp))
            Icon(PlayerIcons.ChevronRight, contentDescription = null, tint = EvannaDesign.colorScheme.onSurface.copy(alpha = 0.3f),
                modifier = Modifier.padding(start = 8.dp).size(15.dp))
        }
    }
    if (value == null) content(false) else BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = rememberTextMeasurer().measure(value, style = RowTitleStyle, maxLines = 1, softWrap = false).size.width
        val available = with(LocalDensity.current) { minOf(160.dp, maxWidth / 3).roundToPx() }
        content('\n' in value || width > available)
    }
}

/** One option of a choice: the chosen row shows a checkmark at the end, as iOS lists do. */
@Composable
internal fun CheckRow(label: String, selected: Boolean, enabled: Boolean = true, note: String? = null, extra: List<String> = emptyList(),
    onClick: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
        .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
        .padding(horizontal = rowPadding(), vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        RowText(label, note, enabled, Modifier.weight(1f), extra)
        Box(Modifier.padding(start = 12.dp).size(20.dp), contentAlignment = Alignment.Center) {
            if (selected) Icon(PlayerIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp),
                tint = EvannaDesign.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.4f))
        }
    }
}

// iOS system colours for the Settings icon tiles.
internal val TilePink = Color(0xFFFF2D55)
internal val TileOrange = Color(0xFFFF9500)
internal val TilePurple = Color(0xFFAF52DE)
internal val TileBlue = Color(0xFF007AFF)
internal val TileGray = Color(0xFF8E8E93)

/** A slider row with its value at the end, in tabular figures. */
@Composable
internal fun SettingsSliderCell(value: Float, range: ClosedFloatingPointRange<Float>, valueText: String, description: String,
    enabled: Boolean, onChange: (Float) -> Unit, onDone: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = rowPadding()), verticalAlignment = Alignment.CenterVertically) {
        Slider(value = value, onValueChange = onChange, onValueChangeFinished = onDone, valueRange = range, enabled = enabled,
            modifier = Modifier.weight(1f).semantics { contentDescription = description })
        Text(valueText, style = RowTitleStyle.copy(fontFeatureSettings = "tnum", textAlign = androidx.compose.ui.text.style.TextAlign.End),
            color = EvannaDesign.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(start = 12.dp).widthIn(min = 64.dp))
    }
}

/** A row that does something: the label in the accent colour, or red when [destructive]. */
@Composable
internal fun ActionRow(label: String, enabled: Boolean = true, destructive: Boolean = false, onClick: () -> Unit) {
    val ink = if (destructive) AppleColors.red(LocalLookStyle.current.look.dark) else EvannaDesign.colorScheme.primary
    Box(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = rowPadding(), vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
        Text(label, style = RowTitleStyle, color = if (enabled) ink else EvannaDesign.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
    }
}

/** A Settings row with a title, an optional short note and a switch; the whole row toggles it. */
@Composable
internal fun SwitchRow(title: String, note: String? = null, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    // One press source for the row and its switch: a press anywhere on the row lifts the knob.
    val interaction = remember { MutableInteractionSource() }
    val haptics = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
        .toggleable(checked, interaction, LocalIndication.current, enabled = enabled, role = Role.Switch,
            onValueChange = { haptics.toggle(it); onChange(it) })
        .semantics(mergeDescendants = true) {}
        .padding(horizontal = rowPadding(), vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        RowText(title, note, enabled, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled,
            modifier = Modifier.padding(start = 12.dp), interactionSource = interaction)
    }
}

/**
 * The floating mini player: at least 48 dp tall, 30 dp cover, one-line title, Play/Pause and Next.
 * A separate floating capsule above the navigation row. Tap or swipe up to open Now Playing.
 */
@Composable
internal fun MiniPlayer(state: PlayerPresentation, cover: Bitmap?, onOpen: () -> Unit, onPlayPause: () -> Unit,
    onPrevious: () -> Unit, onNext: () -> Unit, onOutput: (Rect?) -> Unit,
    motion: PlayerSheetMotion, flying: Boolean, onOpenChange: (Boolean) -> Unit,
    /** In the folded dock: narrower, so Next goes; swiping sideways still skips. */
    compact: Boolean = false,
) {
    if (!state.hasSong) return
    val look = LocalLookStyle.current.look
    val colors = EvannaDesign.colorScheme
    val shape = RoundedCornerShape(50)
    val border = evannaHairline(if (look.dark) 0.62f else 0.70f)
    val openPress = remember { MutableInteractionSource() }
    val canPrevious = state.connected && state.canPrevious
    val canNext = state.connected && state.canNext
    val previous by rememberUpdatedState(onPrevious)
    val next by rememberUpdatedState(onNext)
    GlassSurface(Modifier.fillMaxWidth().onGloballyPositioned { motion.miniBox = it }, shape,
        solidColor = if (look.dark) colors.surfaceContainerLow.copy(alpha = 0.94f) else colors.surfaceContainerHigh,
        border = border, shadowElevation = 6.dp) {
        val rowHeight = 56.dp
        Row(Modifier.heightIn(min = rowHeight).padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = rowHeight).playerPull(motion, false, state.id, onOpenChange)
                .pointerInput(state.id, canPrevious, canNext) {
                    if (!canPrevious && !canNext) return@pointerInput
                    var distance = 0f
                    val threshold = 40.dp.toPx()
                    detectHorizontalDragGestures(
                        onDragStart = { distance = 0f },
                        onHorizontalDrag = { _, delta -> distance += delta },
                        onDragEnd = {
                            if (distance <= -threshold && canNext) next()
                            if (distance >= threshold && canPrevious) previous()
                        },
                    )
                }
                .controlFocus(openPress, shape)
                .clickable(openPress, indication = null, onClick = onOpen).semantics {
                    contentDescription = "Open Now Playing"
                    customActions = buildList {
                        if (canPrevious) add(CustomAccessibilityAction("Previous track") { onPrevious(); true })
                        if (canNext) add(CustomAccessibilityAction("Next track") { onNext(); true })
                    }
                }
                .padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                ArtworkImage(cover, Modifier.size(38.dp).dockingCover(motion, flying, mini = true)
                    .shadow(2.dp, RoundedCornerShape(8.dp)), RoundedCornerShape(8.dp), albumKey = state.albumKey)
                Column(Modifier.padding(start = 10.dp, top = 4.dp, bottom = 4.dp).pressScale(openPress)) {
                    Text(state.title.ifBlank { "Local audio file" }, style = EvannaDesign.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 20.sp),
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!state.artist.isNullOrBlank()) Text(state.artist,
                        style = EvannaDesign.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (state.route == "NONE" && !state.canPlayPause) {
                // Audio output grows out of this button.
                var outputBox by remember { mutableStateOf<Rect?>(null) }
                TextButton(onClick = { onOutput(outputBox) }, enabled = state.connected,
                    modifier = Modifier.heightIn(min = 48.dp).onGloballyPositioned { outputBox = it.screenBox() }) { Text("Output") }
            } else {
                IconButton(onClick = onPlayPause, enabled = state.connected && state.canPlayPause,
                    modifier = Modifier.size(48.dp).semantics { contentDescription = if (state.playing) "Pause playback" else "Play playback" }) {
                    Icon(if (state.playing) PlayerIcons.Pause else PlayerIcons.Play, contentDescription = null, modifier = Modifier.size(26.dp))
                }
                if (!compact) IconButton(onClick = onNext, enabled = canNext,
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Next" }) {
                    Icon(PlayerIcons.Next, contentDescription = null, modifier = Modifier.size(26.dp))
                }
            }
        }
    }
}

/** The open dock's row height and the Search circle's size; the folded dock is one row of it. */
private val DockBar = 56.dp
private val DockGap = 8.dp
/** The tab bar's width when the dock is one row on a phone on its side. */
private val OneRowTabs = 300.dp

/** How far into the fold [part] is, for a part that runs from [start] to [end] of it, eased in and out. */
internal fun foldPart(fold: Float, start: Float, end: Float): Float {
    val t = ((fold - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

/**
 * The fold's timing. The tab bar shrinks over the first 60%; the mini player narrows and slides clear of it (30-75%)
 * before it drops into the row (55-100%). Opening runs the same path backwards, so the mini player rises before it
 * spreads back over where the tabs were, and it never crosses the round tab on the way.
 */
internal fun dockTabsFold(fold: Float) = foldPart(fold, 0f, 0.6f)
internal fun dockMiniSlide(fold: Float) = foldPart(fold, 0.3f, 0.75f)
internal fun dockMiniDrop(fold: Float) = foldPart(fold, 0.55f, 1f)

private fun lerpPx(open: Int, folded: Int, t: Float) = (open + (folded - open) * t).roundToInt()

/**
 * The floating dock (docs/ui-plan-liquid-glass.md, phase 2): open, the mini player sits over the tab bar and the Search
 * circle. Scrolling down folds it into one row, as iOS 26 does: the tab bar narrows to the current tab, the mini player
 * drops into the gap, and Search stays at the end. Tapping the folded tab opens it again; so does scrolling back up.
 * One layout places all three pieces, so the fold is a single movement rather than separate bars appearing and going.
 */
@Composable
internal fun PlayerDock(selected: PlayerScreen, onTab: (PlayerScreen) -> Unit,
    tabs: List<Triple<PlayerScreen, String, ImageVector>>, searchIcon: ImageVector, hasSong: Boolean,
    folded: Boolean, onUnfold: () -> Unit, modifier: Modifier = Modifier,
    /** On a phone on its side: one short row, the mini player then the tab bar then Search, so lists keep the height. */
    oneRow: Boolean = false, miniPlayer: @Composable (compact: Boolean) -> Unit,
) {
    // A tick when the tab changes, as the iOS tab bar gives (phase 6).
    val haptics = LocalHapticFeedback.current
    val current by rememberUpdatedState(selected)
    val pick by rememberUpdatedState(onTab)
    val onSelect = remember(haptics) { { tab: PlayerScreen ->
        if (tab != current) haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
        pick(tab)
    } }
    val colors = EvannaDesign.colorScheme
    val surface = if (LocalLookStyle.current.look.dark) colors.surfaceContainerLow.copy(alpha = 0.94f) else colors.surfaceContainer
    val border = evannaHairline(0.62f)
    val foldState = animateFloatAsState(if (folded) 1f else 0f, spring(dampingRatio = 0.86f, stiffness = 420f), label = "dock fold")
    val fold = { foldState.value }
    val compact by remember { derivedStateOf { foldState.value > 0.5f } }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val rowTabsWidth = if (hasSong) minOf(maxWidth * 0.38f, OneRowTabs) else maxWidth - DockBar - DockGap
        val tabsOpenWidth = if (oneRow) rowTabsWidth else maxWidth - DockBar - DockGap
        Layout(contents = listOf(
            { if (hasSong) miniPlayer(compact) },
            {
                GlassSurface(Modifier, CircleShape, solidColor = surface, border = border, shadowElevation = 6.dp) {
                    DockTabs(selected, onSelect, tabs, tabsOpenWidth, fold, compact, onUnfold)
                }
            },
            {
                GlassSurface(Modifier.size(DockBar), CircleShape, solidColor = surface, border = border, shadowElevation = 6.dp) {
                    val searchSelected = selected == PlayerScreen.SEARCH
                    val interaction = remember { MutableInteractionSource() }
                    val searchOpacity by animateFloatAsState(if (searchSelected) 1f else 0f, EvannaMotion.enter, label = "search selection opacity")
                    Box(Modifier.fillMaxSize().drawBehind { drawCircle(colors.onSurface.copy(alpha = SELECTION_PILL_ALPHA * searchOpacity)) }
                        .controlFocus(interaction, CircleShape)
                        .selectable(selected = searchSelected, interactionSource = interaction, indication = null,
                            role = Role.Tab, onClick = { onSelect(PlayerScreen.SEARCH) })
                        .semantics { text = AnnotatedString("Search") }, contentAlignment = Alignment.Center) {
                        Icon(searchIcon, contentDescription = null, modifier = Modifier.pressScale(interaction),
                            tint = if (searchSelected) colors.primary else colors.onSurfaceVariant)
                    }
                }
            },
        ), Modifier.fillMaxWidth().selectableGroup()) { (mini, tabsPill, search), constraints ->
            val width = constraints.maxWidth
            val bar = DockBar.roundToPx()
            val gap = DockGap.roundToPx()
            val tabsT = dockTabsFold(foldState.value)
            val slideT = dockMiniSlide(foldState.value)
            val dropT = dockMiniDrop(foldState.value)
            val searchPlaced = search.first().measure(Constraints.fixed(bar, bar))
            if (oneRow) {
                val tabsWidth = tabsOpenWidth.roundToPx()
                val tabsPlaced = tabsPill.first().measure(Constraints(tabsWidth, tabsWidth, 0, constraints.maxHeight))
                val miniWidth = (width - tabsWidth - bar - 2 * gap).coerceAtLeast(bar)
                val miniPlaced = mini.firstOrNull()?.measure(Constraints(miniWidth, miniWidth, 0, constraints.maxHeight))
                val height = maxOf(tabsPlaced.height, bar, miniPlaced?.height ?: 0)
                return@Layout layout(width, height) {
                    miniPlaced?.place(0, (height - miniPlaced.height) / 2)
                    tabsPlaced.place(width - bar - gap - tabsWidth, (height - tabsPlaced.height) / 2)
                    searchPlaced.place(width - bar, (height - bar) / 2)
                }
            }
            val tabsWidth = lerpPx(width - bar - gap, bar, tabsT)
            val tabsPlaced = tabsPill.first().measure(Constraints(tabsWidth, tabsWidth, 0, constraints.maxHeight))
            val row = maxOf(tabsPlaced.height, searchPlaced.height)
            val miniWidth = lerpPx(width, (width - 2 * bar - 2 * gap).coerceAtLeast(bar), slideT)
            val miniPlaced = mini.firstOrNull()?.measure(Constraints(miniWidth, miniWidth, 0, constraints.maxHeight))
            val miniHeight = miniPlaced?.height ?: 0
            val openHeight = if (miniPlaced != null) miniHeight + gap + row else row
            val height = lerpPx(openHeight, maxOf(row, miniHeight), dropT)
            layout(width, height) {
                val rowY = height - row
                tabsPlaced.place(0, rowY + (row - tabsPlaced.height) / 2)
                searchPlaced.place(width - bar, rowY + (row - searchPlaced.height) / 2)
                // Drawn last, so any brief touch at the corners is the mini player over the tab bar, not under it.
                miniPlaced?.place(lerpPx(0, bar + gap, slideT), lerpPx(0, height - miniHeight, dropT))
            }
        }
    }
}

/**
 * The tab bar's three tabs, laid out at the open bar's [openWidth] whatever width the bar has. Folding, the other tabs
 * and the labels fade, the row slides so the current tab sits in the middle of the narrowed bar, and the bar becomes
 * one button that opens the dock again ([onUnfold]).
 */
@Composable
private fun DockTabs(selected: PlayerScreen, onSelect: (PlayerScreen) -> Unit,
    tabs: List<Triple<PlayerScreen, String, ImageVector>>, openWidth: Dp, fold: () -> Float, compact: Boolean, onUnfold: () -> Unit,
) {
    val colors = EvannaDesign.colorScheme
    val tabShape = RoundedCornerShape(50)
    val selectedIndex = tabs.indexOfFirst { it.first == selected }
    val shownIndex = selectedIndex.coerceAtLeast(0)  // on Search, the folded bar shows the first tab
    val searchSelected = selected == PlayerScreen.SEARCH
    var draggedMarker by remember(selected) { mutableStateOf<Float?>(null) }
    val select by rememberUpdatedState(onSelect)
    val layout = LocalLayoutDirection.current
    val markerPosition by animateFloatAsState(draggedMarker ?: selectedIndex.takeIf { it >= 0 }?.toFloat() ?: tabs.lastIndex.toFloat(),
        if (draggedMarker != null) snap() else EvannaMotion.enter, label = "dock selection position")
    val markerOpacity by animateFloatAsState(if (searchSelected && draggedMarker == null) 0f else 1f,
        EvannaMotion.exit, label = "dock selection opacity")
    val unfoldPress = remember { MutableInteractionSource() }
    Box(Modifier.clip(CircleShape)) {
    Row(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).requiredWidth(openWidth)
        .graphicsLayer {
            // Slide the current tab's slot to the middle of the narrowed bar.
            val t = dockTabsFold(fold())
            val inset = 4.dp.toPx()
            val slot = (size.width - 2 * inset) / tabs.size
            val center = inset + (shownIndex + 0.5f) * slot
            val target = DockBar.toPx() / 2
            translationX = (if (layout == LayoutDirection.Ltr) target - center else center - target) * t
        }
        .then(if (compact) Modifier.clearAndSetSemantics {} else Modifier)
        .padding(4.dp).pointerInput(selectedIndex, tabs, layout, compact) {
        if (compact) return@pointerInput
        val direction = if (layout == LayoutDirection.Ltr) 1 else -1
        var start = 0
        var distance = 0f
        detectHorizontalDragGestures(
            onDragStart = { touch ->
                val logicalX = if (direction > 0) touch.x else size.width - touch.x
                val slot = (logicalX / size.width * tabs.size).toInt().coerceIn(tabs.indices)
                start = selectedIndex.takeIf { it >= 0 } ?: slot
                distance = 0f
            },
            onDragEnd = {
                val step = when {
                    distance >= 36.dp.toPx() -> 1
                    distance <= -36.dp.toPx() -> -1
                    else -> 0
                }
                val target = (start + step).coerceIn(tabs.indices)
                draggedMarker = null
                if (step != 0 && target != selectedIndex) select(tabs[target].first)
            },
            onDragCancel = { draggedMarker = null },
            onHorizontalDrag = { _, delta ->
                distance += delta * direction
                val slotWidth = (size.width.toFloat() / tabs.size).coerceAtLeast(1f)
                draggedMarker = (start + distance / slotWidth).coerceIn(0f, tabs.lastIndex.toFloat())
            },
        )
    }.slidingSelectionPill(tabs.size, { markerPosition },
        { colors.onSurface.copy(alpha = SELECTION_PILL_ALPHA * markerOpacity * (1 - dockTabsFold(fold()))) })) {
        tabs.forEachIndexed { index, (tab, label, icon) ->
            val on = tab == selected
            val shown = index == shownIndex
            val tint = if (on) colors.onSurface else colors.onSurfaceVariant
            val interaction = remember(tab) { MutableInteractionSource() }
            Column(Modifier.weight(1f).heightIn(min = 48.dp)
                .graphicsLayer { if (!shown) alpha = 1 - dockTabsFold(fold()) }
                .clip(tabShape)
                .controlFocus(interaction, tabShape)
                .selectable(selected = on, interactionSource = interaction, indication = null, enabled = !compact,
                    role = Role.Tab, onClick = { onSelect(tab) }).padding(vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                // Folded, the label goes and the icon moves down to the middle of the round.
                Icon(icon, contentDescription = null, tint = if (on) colors.primary else tint, modifier = Modifier.size(24.dp)
                    .graphicsLayer { translationY = 8.dp.toPx() * dockTabsFold(fold()) }.pressScale(interaction))
                Spacer(Modifier.height(3.dp))
                Text(label, style = EvannaDesign.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 13.sp),
                    fontWeight = FontWeight.Medium, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.graphicsLayer { alpha = 1 - dockTabsFold(fold()) })
            }
        }
    }
    // Folded, the whole round is one button that opens the dock again.
    if (compact) Box(Modifier.matchParentSize().pressScale(unfoldPress)
        .controlFocus(unfoldPress, CircleShape)
        .clickable(unfoldPress, indication = null, role = Role.Button, onClickLabel = "Show all tabs", onClick = onUnfold)
        .semantics { contentDescription = "${tabs[shownIndex].second}. Show all tabs" })
    }
}

/**
 * A short note in a capsule that drops in at the top of the screen, where Android would show a toast. It stays
 * until [text] goes back to null, and TalkBack reads it out.
 */
@Composable
internal fun BoxScope.NoticeCapsule(text: String?) {
    AnimatedContent(text, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 8.dp, start = 24.dp, end = 24.dp),
        transitionSpec = {
            (fadeIn(tween(220)) + slideInVertically(tween(260)) { -it / 2 }) togetherWith
                (fadeOut(tween(180)) + slideOutVertically(tween(200)) { -it / 2 })
        }, label = "notice") { shown ->
        if (shown != null) Surface(Modifier.widthIn(max = 420.dp).shadow(12.dp, CircleShape, clip = false)
            .semantics { liveRegion = LiveRegionMode.Polite }, shape = CircleShape, color = EvannaDesign.colorScheme.surfaceContainerHigh) {
            Text(shown, style = RowNoteStyle.copy(fontSize = 15.sp, lineHeight = 20.sp), textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 11.dp))
        }
    }
}

@Composable
internal fun BoxScope.UsbVolumeIndicator(db: Float?) {
    if (db == null) return
    Surface(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 8.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }, shape = EvannaDesign.shapes.large, color = EvannaDesign.colorScheme.surfaceContainerHigh) {
        Text("USB volume ${db.toString().removeSuffix(".0")} dB", style = EvannaType.technical,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
    }
}
