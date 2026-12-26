package com.tortugapower.audiobookplayer.ui.screens.player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.database.entities.BookmarkEntity
import com.tortugapower.audiobookplayer.logic.PlayableItem
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import com.tortugapower.audiobookplayer.ui.components.BookPlayerSlider
import com.tortugapower.audiobookplayer.viewmodel.PlayerViewModel
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.ui.graphics.vector.ImageVector
import android.content.Intent
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChaptersListSheet(
    viewModel: PlayerViewModel,
    absolutePosition: Long,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.size(40.dp)) // Spacer
                Text(
                    text = stringResource(R.string.player_chapters_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                SheetHeaderButton(text = stringResource(R.string.common_done), onClick = onDismiss)
            }

            Spacer(modifier = Modifier.height(24.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))

            ChaptersList(viewModel, absolutePosition, Modifier.fillMaxWidth())
        }
    }
}

/**
 * The book's chapters, the playing one checked; a tap seeks there. Shown in the chapters sheet, and beside or
 * below the player on an open foldable (PlayerListPanel).
 */
@Composable
internal fun ChaptersList(
    viewModel: PlayerViewModel,
    absolutePosition: Long,
    modifier: Modifier = Modifier
) {
    val chapters by viewModel.chapters.collectAsStateWithLifecycle()
    val playable by viewModel.currentPlayable.collectAsStateWithLifecycle()
    // The player's own lookup, so the check is always on the chapter its title names
    val playingIndex = playable?.chapterIndexAt(absolutePosition)
    LazyColumn(modifier = modifier) {
        itemsIndexed(chapters, key = { _, chapter -> chapter.id }) { index, chapter ->
            val isPlaying = index == playingIndex

            Surface(
                onClick = { viewModel.seekToChapter(chapter) },
                color = Color.Transparent,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .padding(vertical = 16.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = chapterTitle(chapter.title, chapter.index),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (isPlaying) FontWeight.Bold else FontWeight.Normal
                        )
                        Text(
                            text = stringResource(
                                R.string.player_chapter_details,
                                formatTime((chapter.start * 1000).toLong()),
                                formatTime((chapter.duration * 1000).toLong())
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                    if (isPlaying) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
        }
    }
}

/** A chapter's name in the chapters and bookmarks lists: its title, or "Chapter 2" without one */
@Composable
private fun chapterTitle(title: String, index: Int): String =
    title.ifBlank { stringResource(R.string.player_chapter_number, index + 1) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreOptionsSheet(
    viewModel: PlayerViewModel,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()

    val currentItem by viewModel.currentItem.collectAsStateWithLifecycle()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val listOpensBookmarks = viewModel.listButtonOpens == PlaybackSettingsManager.LIST_OPENS_BOOKMARKS
            if (listOpensBookmarks) {
                BookmarkDialogButton(text = stringResource(R.string.player_chapters_title)) {
                    viewModel.showMoreOptions = false
                    viewModel.showChaptersList = true
                }
            } else {
                BookmarkDialogButton(text = stringResource(R.string.player_bookmarks_title)) {
                    viewModel.showMoreOptions = false
                    viewModel.showBookmarksList = true
                }
            }
            BookmarkDialogButton(text = stringResource(R.string.player_jump_to_start)) {
                viewModel.jumpToStart()
            }
            BookmarkDialogButton(text = currentItem?.let { if (it.isFinished) stringResource(R.string.player_mark_as_unfinished) else stringResource(R.string.player_mark_as_finished) } ?: stringResource(R.string.player_mark_as_finished)) {
                viewModel.toggleFinished()
            }
            BookmarkDialogButton(text = if (viewModel.isRepeatEnabled) stringResource(R.string.player_repeat_off) else stringResource(R.string.player_repeat_on)) {
                viewModel.toggleRepeat()
            }
            BookmarkDialogButton(text = stringResource(R.string.library_add_shortcut_to_home_screen)) {
                viewModel.showMoreOptions = false
                viewModel.createHomeScreenShortcut()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookmarksListSheet(
    viewModel: PlayerViewModel,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(40.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), CircleShape)
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close), tint = MaterialTheme.colorScheme.primary)
                }
                Text(
                    text = stringResource(R.string.player_bookmarks_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Box(modifier = Modifier.size(40.dp))
            }

            Spacer(modifier = Modifier.height(24.dp))

            BookmarksList(viewModel, Modifier.fillMaxWidth())
        }
    }
}

/**
 * The book's bookmarks: a tap seeks, the pencil edits the note, a swipe asks to delete. Refreshed from the cloud
 * when it appears. Shown in the bookmarks sheet, and beside or below the player on an open foldable
 * (PlayerListPanel).
 */
@Composable
internal fun BookmarksList(
    viewModel: PlayerViewModel,
    modifier: Modifier = Modifier
) {
    val bookmarks by viewModel.bookmarks.collectAsStateWithLifecycle()
    val playable by viewModel.currentPlayable.collectAsStateWithLifecycle()
    var bookmarkToDelete by remember { mutableStateOf<BookmarkEntity?>(null) }
    // A confirmed delete keeps its row swiped away until Room drops it from the list; snapping it back
    // first would slide it in, then make it vanish.
    var confirmedDeleteId by remember { mutableStateOf<Long?>(null) }

    // iOS parity: opening the list refreshes it from the cloud (a no-op without an active sync account).
    // Keyed on the book: beside the player on a foldable the list stays open while the next book starts.
    val currentItem by viewModel.currentItem.collectAsStateWithLifecycle()
    LaunchedEffect(currentItem?.uuid) { viewModel.refreshBookmarksFromCloud() }

    Column(modifier = modifier) {
        Text(
            stringResource(R.string.player_bookmarks_manual),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(vertical = 16.dp)
        )

        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(bookmarks, key = { it.id }) { bookmark ->
                BookmarkRow(
                    bookmark = bookmark,
                    chapter = bookmarkChapter(bookmark, playable),
                    pendingDelete = bookmarkToDelete?.id == bookmark.id || confirmedDeleteId == bookmark.id,
                    onSeek = { viewModel.seekToBookmark(bookmark) },
                    onEditNote = { viewModel.editBookmarkNote(bookmark) },
                    onRequestDelete = { bookmarkToDelete = bookmark }
                )
            }
        }
    }

    bookmarkToDelete?.let { bookmark ->
        AlertDialog(
            onDismissRequest = { bookmarkToDelete = null },
            title = {
                Text(stringResource(R.string.player_bookmark_delete_title, formatTime((bookmark.time * 1000).toLong())))
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmedDeleteId = bookmark.id
                    viewModel.deleteBookmark(bookmark)
                    bookmarkToDelete = null
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { bookmarkToDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

/**
 * The bookmark's chapter and the time inside it, e.g. "Chapter 2 · 01:09", as iOS shows it. Null while the player
 * still holds the previous book's chapters.
 */
@Composable
private fun bookmarkChapter(bookmark: BookmarkEntity, playable: PlayableItem?): String? {
    if (playable?.uuid != bookmark.bookUuid) return null
    val position = playable.timeline.chapterOfBookmark(bookmark.time) ?: return null
    val chapter = playable.chapters[position.chapterIndex]
    return stringResource(
        R.string.player_bookmark_chapter,
        chapterTitle(chapter.title, chapter.index),
        formatTime(position.positionMs)
    )
}

/**
 * One bookmark: tap seeks, the pencil edits the note, an end-to-start swipe asks to delete (iOS's
 * swipe actions). Both actions are also exposed as accessibility actions, since a swipe is not
 * reachable with TalkBack or switch access.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BookmarkRow(
    bookmark: BookmarkEntity,
    chapter: String?,
    pendingDelete: Boolean,
    onSeek: () -> Unit,
    onEditNote: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val dismissState = rememberSwipeToDismissBoxState()
    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) onRequestDelete()
    }
    // The confirmation was dismissed without deleting: snap the row back into place.
    LaunchedEffect(pendingDelete) {
        if (!pendingDelete && dismissState.currentValue != SwipeToDismissBoxValue.Settled) dismissState.reset()
    }
    val editLabel = stringResource(R.string.player_bookmark_edit_note)
    val deleteLabel = stringResource(R.string.player_bookmark_delete)

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            // Same reveal as the library rows: a neutral strip with one icon that tints and grows once
            // the drag crosses the commit threshold — the row itself is opaque (below), so only the
            // uncovered strip ever shows.
            if (dismissState.dismissDirection == SwipeToDismissBoxValue.EndToStart) {
                val crossedThreshold = dismissState.targetValue == SwipeToDismissBoxValue.EndToStart
                val iconScale by animateFloatAsState(
                    targetValue = if (crossedThreshold) 1.2f else 1f,
                    label = "bookmarkSwipeIconScale"
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            if (crossedThreshold) MaterialTheme.colorScheme.errorContainer
                            else MaterialTheme.colorScheme.surfaceVariant,
                            RoundedCornerShape(12.dp)
                        ),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = null,
                        tint = if (crossedThreshold) MaterialTheme.colorScheme.onErrorContainer
                               else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(end = 24.dp)
                            .graphicsLayer {
                                scaleX = iconScale
                                scaleY = iconScale
                            }
                    )
                }
            }
        }
    ) {
        Surface(
            onClick = onSeek,
            // The other sheets paint rows as a 5% onSurface wash; here that wash must be flattened onto
            // the sheet color, or the delete strip shows through the row while it slides.
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
                .compositeOver(MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction(editLabel) { onEditNote(); true },
                        CustomAccessibilityAction(deleteLabel) { onRequestDelete(); true }
                    )
                }
        ) {
            Row(
                modifier = Modifier
                    .padding(start = 16.dp, top = 4.dp, bottom = 4.dp, end = 4.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formatTime((bookmark.time * 1000).toLong()),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f).padding(vertical = 8.dp)) {
                    val note = bookmark.note
                    if (!note.isNullOrEmpty()) {
                        Text(
                            text = note,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (chapter != null) {
                        Text(
                            text = chapter,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                }
                IconButton(onClick = onEditNote) {
                    Icon(Icons.Default.Edit, contentDescription = editLabel, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerControlsSheet(
    viewModel: PlayerViewModel,
    onDismiss: () -> Unit,
    onMoreClick: () -> Unit
) {
    val context = LocalContext.current
    var currentSpeed by remember { mutableStateOf(viewModel.playbackSpeed.value) }
    var currentVolume by remember { mutableStateOf(viewModel.playbackVolume.value) }
    val volumeBoost by viewModel.volumeBoost.collectAsStateWithLifecycle()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp)
        ) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(40.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), CircleShape)
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close), tint = MaterialTheme.colorScheme.primary)
                }
                Text(
                    text = stringResource(R.string.player_controls_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                SheetHeaderButton(text = stringResource(R.string.common_more), onClick = onMoreClick)
            }

            Spacer(modifier = Modifier.height(32.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.player_set_speed), style = MaterialTheme.typography.bodyLarge)
                Text(formatSpeed(currentSpeed), fontWeight = FontWeight.Bold)
            }

            BookPlayerSlider(
                value = currentSpeed,
                onValueChange = {
                    // Steps of 0.1, as the iOS slider
                    currentSpeed = (it * 10).roundToInt() / 10f
                    viewModel.setPlaybackSpeed(context, currentSpeed)
                },
                valueRange = 0.5f..4.0f
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(stringResource(R.string.player_speed_min), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                Text(stringResource(R.string.player_speed_max), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Steps of 0.05, as the iOS buttons (its slider moves by 0.1)
                QuickSpeedButton(icon = Icons.Default.Remove) {
                    currentSpeed = PlaybackManager.roundedSpeed(currentSpeed - 0.05f).toFloat().coerceAtLeast(0.5f)
                    viewModel.setPlaybackSpeed(context, currentSpeed)
                }
                QuickSpeedLabelButton(formatSpeed(viewModel.quickAction1), currentSpeed == viewModel.quickAction1) {
                    currentSpeed = viewModel.quickAction1
                    viewModel.setPlaybackSpeed(context, viewModel.quickAction1)
                }
                QuickSpeedLabelButton(formatSpeed(viewModel.quickAction2), currentSpeed == viewModel.quickAction2) {
                    currentSpeed = viewModel.quickAction2
                    viewModel.setPlaybackSpeed(context, viewModel.quickAction2)
                }
                QuickSpeedLabelButton(formatSpeed(viewModel.quickAction3), currentSpeed == viewModel.quickAction3) {
                    currentSpeed = viewModel.quickAction3
                    viewModel.setPlaybackSpeed(context, viewModel.quickAction3)
                }
                QuickSpeedButton(icon = Icons.Default.Add) {
                    currentSpeed = PlaybackManager.roundedSpeed(currentSpeed + 0.05f).toFloat().coerceAtMost(4.0f)
                    viewModel.setPlaybackSpeed(context, currentSpeed)
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
            Spacer(modifier = Modifier.height(24.dp))

            Text(stringResource(R.string.player_volume), style = MaterialTheme.typography.bodyLarge)
            BookPlayerSlider(
                value = currentVolume,
                onValueChange = {
                    currentVolume = it
                    viewModel.setPlaybackVolume(context, it)
                },
                valueRange = 0.0f..1.0f
            )

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.player_boost_volume), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.player_boost_volume_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
                Switch(
                    checked = volumeBoost,
                    onCheckedChange = { viewModel.toggleVolumeBoost(context) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = MaterialTheme.colorScheme.primary
                    )
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomSleepTimerPicker(
    viewModel: PlayerViewModel,
    onDismiss: () -> Unit
) {
    var selectedHours by remember { mutableIntStateOf(1) }
    var selectedMinutes by remember { mutableIntStateOf(0) }
    val sheetState = rememberModalBottomSheetState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(40.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), CircleShape)
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close), tint = MaterialTheme.colorScheme.primary)
                }
                Text(
                    text = stringResource(R.string.player_custom_timer),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Box(modifier = Modifier.size(40.dp))
            }

            Spacer(modifier = Modifier.height(32.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TimeWheelPicker(
                    range = 0..23,
                    selectedValue = selectedHours,
                    onValueChange = { selectedHours = it },
                    label = stringResource(R.string.player_timer_hours),
                    padToTwoDigits = false,
                    modifier = Modifier.weight(1f)
                )
                TimeWheelPicker(
                    range = 0..59,
                    selectedValue = selectedMinutes,
                    onValueChange = { selectedMinutes = it },
                    label = stringResource(R.string.player_timer_min),
                    padToTwoDigits = true,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(32.dp))

            Button(
                onClick = {
                    val totalMinutes = (selectedHours * 60) + selectedMinutes
                    if (totalMinutes > 0) {
                        viewModel.startSleepTimer(totalMinutes)
                        onDismiss()
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(stringResource(R.string.player_start_timer), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TimeWheelPicker(
    range: IntRange,
    selectedValue: Int,
    onValueChange: (Int) -> Unit,
    label: String,
    padToTwoDigits: Boolean = false,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = selectedValue
    )
    val flingBehavior = rememberSnapFlingBehavior(lazyListState = listState)

    // Update selected value based on scroll
    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress) {
            onValueChange(listState.firstVisibleItemIndex)
        }
    }

    Box(
        modifier = modifier.height(150.dp),
        contentAlignment = Alignment.Center
    ) {
        // Selection highlight
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), RoundedCornerShape(8.dp))
        )

        LazyColumn(
            state = listState,
            flingBehavior = flingBehavior,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 55.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            items((range.last - range.first + 1)) { index ->
                val value = range.first + index
                val isSelected = value == selectedValue
                Box(
                    modifier = Modifier
                        .height(40.dp)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (!padToTwoDigits) value.toString() else (if (value < 10) "0$value" else value.toString()),
                        style = if (isSelected) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }

        // Label (e.g., "hours", "min") positioned to the right of the numbers
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 16.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SleepTimerSheet(
    viewModel: PlayerViewModel,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 48.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(40.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), CircleShape)
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close), tint = MaterialTheme.colorScheme.primary)
                }
                Text(
                    text = stringResource(R.string.player_sleep_timer_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Box(modifier = Modifier.size(40.dp))
            }

            Spacer(modifier = Modifier.height(32.dp))

            val options = listOf(
                stringResource(R.string.player_timer_off) to 0,
                stringResource(R.string.player_timer_5m) to 5,
                stringResource(R.string.player_timer_10m) to 10,
                stringResource(R.string.player_timer_15m) to 15,
                stringResource(R.string.player_timer_30m) to 30,
                stringResource(R.string.player_timer_45m) to 45,
                stringResource(R.string.player_timer_1h) to 60,
                stringResource(R.string.player_timer_end_chapter) to -1
            )

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                options.forEach { (label, minutes) ->
                    BookmarkDialogButton(
                        text = label,
                        onClick = {
                            if (minutes == 0) {
                                viewModel.stopSleepTimer()
                            } else if (minutes == -1) {
                                viewModel.startSleepTimerEndOfChapter()
                            } else {
                                viewModel.startSleepTimer(minutes)
                            }
                        }
                    )
                }

                BookmarkDialogButton(text = stringResource(R.string.player_timer_custom)) {
                    viewModel.toggleSleepTimerMenu()
                    viewModel.toggleCustomSleepTimerPicker()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtendedControlsSheet(
    viewModel: PlayerViewModel,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val volumeBoost by viewModel.volumeBoost.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) {
        viewModel.loadSettings(context)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(40.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), CircleShape)
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close), tint = MaterialTheme.colorScheme.primary)
                }
                Text(
                    text = stringResource(R.string.player_controls_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Box(modifier = Modifier.size(40.dp))
            }

            Spacer(modifier = Modifier.height(24.dp))

            PlayerControlsSettingsContent(
                rewindInterval = viewModel.rewindInterval,
                forwardInterval = viewModel.forwardInterval,
                smartRewind = viewModel.smartRewind,
                smartRewindLimit = viewModel.smartRewindLimit,
                autoSleep = viewModel.autoSleep,
                volumeBoost = volumeBoost,
                quickAction1 = viewModel.quickAction1,
                quickAction2 = viewModel.quickAction2,
                quickAction3 = viewModel.quickAction3,
                globalSpeed = viewModel.globalSpeed,
                progressBarSeeking = viewModel.progressBarSeeking,
                listButtonOpens = viewModel.listButtonOpens,
                useRemainingTime = viewModel.useRemainingTime,
                useChapterContext = viewModel.useChapterContext,
                videoBackgroundPlayback = viewModel.videoBackgroundPlayback,
                videoPictureInPicture = viewModel.videoPictureInPicture,
                onUpdateRewindInterval = { viewModel.updateRewindInterval(context, it) },
                onUpdateForwardInterval = { viewModel.updateForwardInterval(context, it) },
                onUpdateSmartRewind = { viewModel.updateSmartRewind(context, it) },
                onUpdateSmartRewindLimit = { viewModel.updateSmartRewindLimit(context, it) },
                onUpdateAutoSleep = { viewModel.updateAutoSleep(context, it) },
                onToggleVolumeBoost = { viewModel.toggleVolumeBoost(context) },
                onUpdateQuickAction1 = { viewModel.updateQuickAction1(context, it) },
                onUpdateQuickAction2 = { viewModel.updateQuickAction2(context, it) },
                onUpdateQuickAction3 = { viewModel.updateQuickAction3(context, it) },
                onUpdateGlobalSpeed = { viewModel.updateGlobalSpeed(context, it) },
                onUpdateProgressBarSeeking = { viewModel.updateProgressBarSeeking(context, it) },
                onUpdateListButtonOpens = { viewModel.updateListButtonOpens(context, it) },
                onUpdateUseRemainingTime = { viewModel.updateUseRemainingTime(context, it) },
                onUpdateUseChapterContext = { viewModel.updateUseChapterContext(context, it) },
                onUpdateVideoBackgroundPlayback = { viewModel.updateVideoBackgroundPlayback(context, it) },
                onUpdateVideoPictureInPicture = { viewModel.updateVideoPictureInPicture(context, it) }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastOptionsSheet(
    viewModel: PlayerViewModel,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    val context = androidx.compose.ui.platform.LocalContext.current
    // Resolved here (not in the click handlers, which aren't composable contexts) so the
    // terminal fallbacks below can tell the user instead of appearing broken.
    val castUnavailableMessage = stringResource(R.string.player_cast_unavailable)
    val showCastUnavailable = {
        android.widget.Toast.makeText(context, castUnavailableMessage, android.widget.Toast.LENGTH_SHORT).show()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = stringResource(R.string.player_cast),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            // Option 1: System Media Output Dialog (AirPlay & Bluetooth)
            RoutingOptionItem(
                title = stringResource(R.string.cast_option_media_output_title),
                description = stringResource(R.string.cast_option_media_output_desc),
                icon = Icons.Outlined.Cast,
                onClick = {
                    onDismiss()
                    val intent = Intent("com.android.settings.panel.action.MEDIA_OUTPUT").apply {
                        putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName)
                    }
                    try {
                        context.startActivity(intent)
                    } catch (e: Exception) {
                        try {
                            val fallbackIntent = Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                            context.startActivity(fallbackIntent)
                        } catch (ex: Exception) {
                            showCastUnavailable()
                        }
                    }
                }
            )

            // Option 2: Screen Cast / Wireless Displays
            RoutingOptionItem(
                title = stringResource(R.string.cast_option_wireless_display_title),
                description = stringResource(R.string.cast_option_wireless_display_desc),
                icon = Icons.Default.Tv,
                onClick = {
                    onDismiss()
                    try {
                        val intent = Intent("android.settings.CAST_SETTINGS")
                        context.startActivity(intent)
                    } catch (e: Exception) {
                        showCastUnavailable()
                    }
                }
            )

            // Option 3: Bluetooth settings shortcut
            RoutingOptionItem(
                title = stringResource(R.string.cast_option_bluetooth_settings_title),
                description = stringResource(R.string.cast_option_bluetooth_settings_desc),
                icon = Icons.Default.Bluetooth,
                onClick = {
                    onDismiss()
                    try {
                        val intent = Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                        context.startActivity(intent)
                    } catch (e: Exception) {
                        showCastUnavailable()
                    }
                }
            )
        }
    }
}

@Composable
private fun RoutingOptionItem(
    title: String,
    description: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(40.dp)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape)
                    .padding(8.dp)
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        }
    }
}
