package app.nocturne.player.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.nocturne.player.data.model.ArtworkShape
import app.nocturne.player.data.model.Track
import app.nocturne.player.ui.theme.AriaPaperTheme

@Composable
fun MiniPlayerBar(
    visible: Boolean,
    track: Track?,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    preferFolderCover: Boolean,
    onExpand: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    modifier: Modifier = Modifier,
    isBuffering: Boolean = false,
    errorMessage: String? = null
) {
    val palette = AriaPaperTheme.palette
    val motion = AriaPaperTheme.motion
    AnimatedVisibility(
        visible = visible && track != null,
        enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(tween(motion.durationMs)),
        exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(tween(motion.durationMs / 2)),
        modifier = modifier
    ) {
        if (track != null) {
            var dragSum by remember { mutableFloatStateOf(0f) }
            val targetProgress = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
            val animatedProgress by animateFloatAsState(
                targetValue = targetProgress,
                animationSpec = tween(durationMillis = if (motion.isReduced) 0 else 220),
                label = "mini_progress"
            )

            PaperCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("mini_player_bar")
                    .pointerInput(track.uriString) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragSum = 0f },
                            onHorizontalDrag = { _, delta -> dragSum += delta },
                            onDragEnd = {
                                if (dragSum < -70f) onNext()
                                else if (dragSum > 70f) onPrevious()
                                dragSum = 0f
                            }
                        )
                    },
                containerColor = palette.paperElevated,
                elevation = 2.dp,
                cornerRadius = 0.dp,
                onClick = onExpand,
                contentPadding = PaddingValues(0.dp)
            ) {
                Column {
                    // 2dp terracotta editorial progress rule along the top edge
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .background(palette.paperPressed)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(animatedProgress)
                                .height(2.dp)
                                .background(palette.accent)
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PrintedArtwork(
                            trackUri = track.uriString,
                            customCoverUri = track.customCoverUri,
                            folderPath = track.folderPath,
                            preferFolderCover = preferFolderCover,
                            artworkShape = ArtworkShape.PHOTO_PRINT,
                            modifier = Modifier.size(44.dp),
                            mattePadding = 2.dp,
                            targetSizePx = 180
                        )
                        Spacer(Modifier.width(10.dp))
                        AnimatedContent(
                            targetState = track,
                            contentKey = { it.uriString },
                            transitionSpec = {
                                (slideInVertically(tween(motion.durationMs)) { it / 3 } + fadeIn(tween(motion.durationMs))) togetherWith
                                    (slideOutVertically(tween(motion.durationMs / 2)) { -it / 3 } + fadeOut(tween(motion.durationMs / 2)))
                            },
                            label = "mini_headline",
                            modifier = Modifier.weight(1f)
                        ) { animatedTrack ->
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (isPlaying) {
                                        AnimatedInkEqualizer(isPlaying = true)
                                    }
                                    Text(
                                        text = animatedTrack.title,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = palette.inkPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .weight(1f, fill = false)
                                            .basicMarquee()
                                    )
                                }
                                Text(
                                    text = when {
                                        !errorMessage.isNullOrBlank() -> errorMessage
                                        isBuffering && animatedTrack.isOnline -> "${animatedTrack.artist} · Resolving stream…"
                                        else -> "${animatedTrack.artist} · ${animatedTrack.album.ifBlank { animatedTrack.formatLabel }}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (!errorMessage.isNullOrBlank()) palette.danger else palette.inkSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .basicMarquee()
                                )
                            }
                        }

                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(38.dp)
                                .background(palette.accent)
                                .border(1.dp, palette.inkPrimary)
                                .clickable(onClick = onTogglePlay)
                                .testTag("mini_player_play_pause"),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isBuffering && !isPlaying) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = palette.onAccent
                                )
                            } else {
                                AnimatedContent(
                                    targetState = isPlaying,
                                    transitionSpec = {
                                        (scaleIn(tween(170)) + fadeIn(tween(140))) togetherWith
                                            (scaleOut(tween(140)) + fadeOut(tween(110)))
                                    },
                                    label = "mini_play_morph"
                                ) { playing ->
                                    Icon(
                                        imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                        contentDescription = if (playing) "Pause" else "Play",
                                        tint = palette.onAccent,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(38.dp)
                                .background(palette.paperCream)
                                .border(1.dp, palette.inkPrimary.copy(alpha = 0.78f))
                                .clickable(onClick = onNext)
                                .testTag("mini_player_next"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SkipNext,
                                contentDescription = "Next track",
                                tint = palette.inkPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
