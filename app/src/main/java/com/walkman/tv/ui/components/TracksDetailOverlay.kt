package com.walkman.tv.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.walkman.tv.data.model.Track
import com.walkman.tv.ui.playList
import com.walkman.tv.ui.theme.AppColors

/**
 * Generic "songlist / leaderboard / playlist detail" overlay: title + subtitle + TrackList.
 *
 * Opens immediately on click with [loading] = true so the user gets an instant page transition
 * into a pulsing skeleton preload page (no progress bar), then swaps smoothly to [TrackList]
 * once tracks arrive.
 */
@Composable
fun TracksDetailOverlay(
    title: String,
    tracks: List<Track>,
    onBack: () -> Unit,
    onOpenPlayer: () -> Unit,
    subtitle: String? = null,
    loading: Boolean = false,
    error: String? = null,
) {
    BackHandler { onBack() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppColors.BgDeep)
            .padding(top = 8.dp),
    ) {
        Text(
            title,
            color = AppColors.TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!subtitle.isNullOrBlank()) {
            Text(subtitle, color = AppColors.TextMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(6.dp))
        when {
            loading -> DetailPreloadSkeleton(Modifier.fillMaxWidth().weight(1f))
            error != null -> EmptyHint(error, Modifier.fillMaxWidth().weight(1f))
            tracks.isEmpty() -> EmptyHint("暂无歌曲", Modifier.fillMaxWidth().weight(1f))
            else -> {
                val nowId = com.walkman.tv.ui.rememberCurrentTrackId()
                TrackList(
                    tracks,
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 0.dp),
                    nowPlayingId = nowId,
                    initialFocus = true,
                ) { idx ->
                    playList(tracks, idx, title); onOpenPlayer()
                }
            }
        }
    }
}

@Composable
private fun DetailPreloadSkeleton(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "detail-skeleton")
    val pulse by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.62f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "skeleton-pulse",
    )
    Column(
        modifier = modifier.padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            "正在加载曲目…",
            color = AppColors.TextMuted,
            fontSize = 13.sp,
            modifier = Modifier.padding(bottom = 2.dp),
        )
        val widths = listOf(0.56f, 0.44f, 0.62f, 0.48f, 0.52f, 0.40f, 0.58f, 0.46f)
        widths.forEach { titleFrac ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = 0.04f))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .alpha(pulse),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.White.copy(alpha = 0.14f)),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(titleFrac)
                            .height(13.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.White.copy(alpha = 0.16f)),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(titleFrac * 0.55f)
                            .height(10.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.White.copy(alpha = 0.10f)),
                    )
                }
                Box(
                    modifier = Modifier
                        .width(38.dp)
                        .height(10.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.White.copy(alpha = 0.10f)),
                )
            }
        }
    }
}
