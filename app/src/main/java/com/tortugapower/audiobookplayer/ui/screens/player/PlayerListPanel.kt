package com.tortugapower.audiobookplayer.ui.screens.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import com.tortugapower.audiobookplayer.ui.components.findActivity
import com.tortugapower.audiobookplayer.viewmodel.PlayerViewModel
import kotlinx.coroutines.flow.emptyFlow
import androidx.compose.ui.unit.dp

/**
 * Where the chapters and bookmarks go beside the player on a foldable (iOS PlayerListPanel, the iPhone Duo).
 * It follows the fold, not the screen's shape:
 * - a fold running top to bottom, the device held like a book (flat or half open): BESIDE the player, when the
 *   window isn't short. A flip phone (Galaxy Z Flip) held sideways has its fold that way too, but it's a phone in
 *   landscape: split, each side would be ~500 x 380 dp, so it keeps the phone's player;
 * - a fold running across, half open (tabletop, iOS's L pose; the Flip's Flex Mode): BELOW it, the player above
 *   the fold;
 * - flat with the fold running across, or no fold (folded, a phone, a tablet): NONE, the player alone.
 */
internal enum class PlayerListPlacement {
    NONE, BESIDE, BELOW;

    companion object {
        /** The window height under which it's short (the Material compact-height bucket, the player's own cutoff) */
        const val SHORT_WINDOW_DP = 480f

        /** Under this width, the player always stacks: the artwork beside the controls would crush them */
        const val SIDE_BY_SIDE_MIN_WIDTH_DP = 600f

        /**
         * The window height under which the player alone goes side by side: stacked, not even its smallest artwork fits
         * with the controls. A phone at Android's smallest display size is ~485 dp in landscape; tablets start at 600.
         */
        const val SIDE_BY_SIDE_MAX_HEIGHT_DP = 560f

        /** [foldIsVertical] is null when the window has no fold; [windowHeightDp] is the whole window's */
        fun of(foldIsVertical: Boolean?, halfOpened: Boolean, windowHeightDp: Float): PlayerListPlacement = when {
            foldIsVertical == null -> NONE
            foldIsVertical -> if (windowHeightDp >= SHORT_WINDOW_DP) BESIDE else NONE
            halfOpened -> BELOW
            else -> NONE
        }

        /**
         * Whether the player lays out side by side (iOS PlayerView), artwork beside the controls: where it's short, on
         * a phone in landscape or above the lists. Only with the width for both: on an iPhone Duo or Pixel Fold the
         * player's half is wide and short, but a flip phone's (~411 x 450 dp) is about square, so there it stacks,
         * without the artwork. [windowHeightDp] is the whole window's.
         */
        fun playerSideBySide(placement: PlayerListPlacement, playerWidthDp: Float, windowHeightDp: Float): Boolean =
            (placement == BELOW || windowHeightDp < SIDE_BY_SIDE_MAX_HEIGHT_DP) && playerWidthDp >= SIDE_BY_SIDE_MIN_WIDTH_DP
    }
}

/** The window's fold, as the player splits on it: where the lists go, and the fold's bounds in window pixels */
internal data class PlayerFold(
    val placement: PlayerListPlacement,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
) {
    companion object {
        val NONE = PlayerFold(PlayerListPlacement.NONE)

        fun from(info: WindowLayoutInfo, windowHeightDp: Float): PlayerFold {
            val fold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull() ?: return NONE
            val placement = PlayerListPlacement.of(
                foldIsVertical = fold.orientation == FoldingFeature.Orientation.VERTICAL,
                halfOpened = fold.state == FoldingFeature.State.HALF_OPENED,
                windowHeightDp = windowHeightDp,
            )
            val b = fold.bounds
            return PlayerFold(placement, b.left, b.top, b.right, b.bottom)
        }
    }
}

/** The fold of the window this composition is in, followed while the UI is started */
@Composable
internal fun rememberPlayerFold(): PlayerFold {
    val activity = LocalContext.current.findActivity()
    val layoutInfo = remember(activity) {
        activity?.let { WindowInfoTracker.getOrCreate(it).windowLayoutInfo(it) } ?: emptyFlow()
    }
    val fold by layoutInfo.collectAsStateWithLifecycle(initialValue = null)
    val windowHeightDp = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp().value }
    return fold?.let { PlayerFold.from(it, windowHeightDp) } ?: PlayerFold.NONE
}

/**
 * The player and its lists, split on the fold. [origin] is where this layout sits in the window (the fold's
 * bounds are in window pixels); unknown, it splits in half. Each side keeps clear of the system bars itself.
 * [player] gets its side's height, which the player's layout reads instead of the screen's, and whether to lay
 * out side by side (above the lists, with the width for it: PlayerListPlacement.playerSideBySide).
 *
 * The sizes come from the window and its insets, not from BoxWithConstraints: that composes its content during
 * layout, after the frame has dropped movable content nobody took, so the player's artwork (a video book's
 * PlayerView) would be rebuilt whenever it moves in or out of the split.
 */
@Composable
internal fun PlayerFoldSplit(
    fold: PlayerFold,
    origin: Offset?,
    player: @Composable (paneHeight: Dp, sideBySide: Boolean) -> Unit,
    lists: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    // The player fills the window while split (it skips its inset padding), so the window is its size
    val window = LocalWindowInfo.current.containerSize
    val statusTop = WindowInsets.statusBars.getTop(density)
    val navigationBottom = WindowInsets.navigationBars.getBottom(density)
    val beside = fold.placement == PlayerListPlacement.BESIDE
    val total = if (beside) window.width else window.height
    val start = if (beside) origin?.x else origin?.y
    // The fold's span along the split axis, in this layout's pixels; a fold outside the middle half is a
    // window that doesn't straddle it the way we expect, so split in half instead
    var firstPx = total / 2
    var gapPx = 0
    if (start != null) {
        val foldStart = (if (beside) fold.left else fold.top) - start.toInt()
        val foldEnd = (if (beside) fold.right else fold.bottom) - start.toInt()
        if (foldStart in (total / 4)..(total * 3 / 4) && foldEnd >= foldStart) {
            firstPx = foldStart
            gapPx = (foldEnd - foldStart).coerceAtMost(total - foldStart)
        }
    }
    val first = with(density) { firstPx.toDp() }
    val gap = with(density) { gapPx.toDp() }

    if (beside) {
        val paneHeight = with(density) { (window.height - statusTop - navigationBottom).coerceAtLeast(0).toDp() }
        Row(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .width(first)
                    .fillMaxHeight()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) { player(paneHeight, false) }
            Spacer(modifier = Modifier.width(gap))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) { lists() }
        }
    } else {
        val paneHeight = with(density) { (firstPx - statusTop).coerceAtLeast(0).toDp() }
        val sideBySide = with(density) {
            PlayerListPlacement.playerSideBySide(fold.placement, window.width.toDp().value, window.height.toDp().value)
        }
        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .height(first)
                    .fillMaxWidth()
                    .statusBarsPadding()
            ) { player(paneHeight, sideBySide) }
            Spacer(modifier = Modifier.height(gap))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .navigationBarsPadding()
            ) { lists() }
        }
    }
}

/**
 * The chapters and bookmarks beside or below the player (iOS PlayerListPanel), switched with Chapters | Bookmarks.
 * It starts on the list the player's list button opens (Settings › Player › list button). No close button, and a
 * pick seeks without leaving: there's nothing to close beside the player.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerListPanel(
    viewModel: PlayerViewModel,
    absolutePosition: Long,
) {
    val prefersBookmarks = viewModel.listButtonOpens == PlaybackSettingsManager.LIST_OPENS_BOOKMARKS
    var showBookmarks by rememberSaveable(prefersBookmarks) { mutableStateOf(prefersBookmarks) }

    // The lists' text takes the content color a sheet gives them (ModalBottomSheet's contentColor); give it here too
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
        ) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(vertical = 12.dp)
            ) {
                SegmentedButton(
                    selected = !showBookmarks,
                    onClick = { showBookmarks = false },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    label = { Text(stringResource(R.string.player_chapters_title)) }
                )
                SegmentedButton(
                    selected = showBookmarks,
                    onClick = { showBookmarks = true },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    label = { Text(stringResource(R.string.player_bookmarks_title)) }
                )
            }
            if (showBookmarks) {
                BookmarksList(viewModel, Modifier.fillMaxWidth().weight(1f))
            } else {
                // The chapters' rows are ruled, the first one above too (iOS); the bookmarks' aren't
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
                ChaptersList(viewModel, absolutePosition, Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}
