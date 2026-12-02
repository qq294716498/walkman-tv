package com.walkman.tv.ui.recommend

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Radio
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.walkman.tv.playback.LyricParser
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.ui.NavSection
import com.walkman.tv.ui.appContainer
import com.walkman.tv.ui.components.Artwork
import com.walkman.tv.ui.components.TvFocusable
import com.walkman.tv.ui.components.TvPill
import com.walkman.tv.ui.theme.AppColors

@Composable
fun RecommendScreen(
  onNavigate: (NavSection) -> Unit,
  onOpenPlayer: () -> Unit,
  modifier: Modifier = Modifier,
  showCloudLibrary: Boolean = false,
) {
  // 获取屏幕物理总高度（DP）
  val configuration = androidx.compose.ui.platform.LocalConfiguration.current
  val screenHeight = configuration.screenHeightDp.dp

  // 优化：左侧面板总宽度精调为屏幕高度的 55%
  val panelDynamicWidth = screenHeight * 0.55f

  Row(modifier = modifier.fillMaxSize().padding(vertical = 8.dp)) {
    NowPlayingPanel(
      onOpenPlayer = onOpenPlayer,
      modifier = Modifier.width(panelDynamicWidth).fillMaxHeight()
    )
    Spacer(Modifier.width(16.dp))
    if (showCloudLibrary) {
      CloudLibraryScreen(
        onOpenPlayer = onOpenPlayer,
        modifier = Modifier.weight(1f).fillMaxHeight(),
      )
    } else {
      RecommendGrid(
        onNavigate = onNavigate,
        onOpenPlayer = onOpenPlayer,
        modifier = Modifier.weight(1f).fillMaxHeight(),
      )
    }
  }
}

private data class NowPlayingStaticBits(
  val track: com.walkman.tv.data.model.Track?,
  val isPlaying: Boolean,
  val resolving: Boolean,
)

@Composable
private fun NowPlayingPanel(onOpenPlayer: () -> Unit, modifier: Modifier = Modifier) {
  val controller = appContainer.playbackController
  val settings by appContainer.settingsStore.settings.collectAsState()
  val staticBits by androidx.compose.runtime.remember {
    controller.state
      .map { NowPlayingStaticBits(it.currentTrack, it.isPlaying, it.resolving) }
      .distinctUntilChanged()
  }.collectAsState(
    initial = controller.state.value.let { NowPlayingStaticBits(it.currentTrack, it.isPlaying, it.resolving) },
  )
  val track = staticBits.track

  val configuration = androidx.compose.ui.platform.LocalConfiguration.current
  val screenHeight = configuration.screenHeightDp.dp

  // 默认使用圆角矩形封面图（占屏高 36%），在设置里开启「旋转黑胶盘」时切换为旋转黑胶（44%），下方保留 4 行同步滚动歌词
  val useVinyl = settings.homeCoverVinyl
  val coverSize = if (useVinyl) screenHeight * 0.44f else screenHeight * 0.36f
  val contentWidth = screenHeight * 0.46f

  Column(
    modifier = modifier.padding(start = 0.dp, end = 8.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    if (useVinyl) {
      // 旋转黑胶盘（点击进入全屏播放器）
      TvFocusable(
        onClick = onOpenPlayer,
        modifier = Modifier.size(coverSize),
        shape = androidx.compose.foundation.shape.CircleShape,
        container = Color.Transparent,
        focusedContainer = Color.White.copy(alpha = 0.06f),
      ) {
        com.walkman.tv.ui.player.VinylDisc(
          picURL = track?.picURL,
          isPlaying = staticBits.isPlaying,
          palette = com.walkman.tv.ui.player.vinylPalette(settings.vinylColor),
          modifier = Modifier.fillMaxSize(),
        )
      }
    } else {
      // 圆角矩形封面图（默认，点击进入全屏播放器）
      TvFocusable(
        onClick = onOpenPlayer,
        modifier = Modifier.size(coverSize),
        shape = RoundedCornerShape(14.dp),
      ) {
        Artwork(
          track?.picURL,
          modifier = Modifier.fillMaxSize(),
          shape = RoundedCornerShape(14.dp),
          decodeSizePx = 512,
        )
      }
    }
    Spacer(Modifier.height(if (useVinyl) 4.dp else 10.dp))
    if (track != null) {
      Text(
        track.name,
        color = AppColors.TextPrimary,
        fontSize = 16.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.width(contentWidth),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
      )
      Text(
        track.singer,
        color = AppColors.TextSecondary,
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.width(contentWidth),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
      )
      Spacer(Modifier.height(6.dp))
      NowPlayingLyricsBlock(
        resolving = staticBits.resolving,
        modifier = Modifier.width(contentWidth).height(86.dp),
      )
    } else {
      Text("暂无播放，去推荐里点歌开始吧", color = AppColors.TextSecondary, fontSize = 14.sp)
    }

    if (track != null) {
      Spacer(Modifier.height(4.dp))
      NowPlayingWaveform(
        isPlaying = staticBits.isPlaying,
        modifier = Modifier.width(contentWidth).height(20.dp),
      )
      Spacer(Modifier.height(4.dp))
      NowPlayingProgress(modifier = Modifier.width(contentWidth))
    }
    Spacer(Modifier.height(8.dp))
    // 底部控制按钮
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.Center,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      CircleControl(Icons.Filled.SkipPrevious) { controller.prev() }
      Spacer(Modifier.width(20.dp))
      CircleControl(if (staticBits.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow) { controller.togglePlay() }
      Spacer(Modifier.width(20.dp))
      CircleControl(Icons.Filled.SkipNext) { controller.next() }
    }
  }
}

@Composable
private fun NowPlayingLyricsBlock(resolving: Boolean, modifier: Modifier = Modifier) {
  val controller = appContainer.playbackController
  val lyrics by controller.lyrics.collectAsState()
  val positionMs by androidx.compose.runtime.remember {
    controller.state.map { it.positionMs }.distinctUntilChanged()
  }.collectAsState(initial = controller.state.value.positionMs)

  Box(modifier = modifier, contentAlignment = Alignment.Center) {
    if (lyrics.isEmpty()) {
      Text(
        text = if (resolving) "正在加载歌曲与歌词…" else "暂无歌词",
        color = AppColors.TextMuted,
        fontSize = 12.sp,
        maxLines = 1,
      )
      return@Box
    }
    val active = LyricParser.activeIndex(positionMs / 1000.0, lyrics)
    val startIdx = when {
      active <= 0 -> 0
      active >= lyrics.size - 2 -> (lyrics.size - 4).coerceAtLeast(0)
      else -> active - 1
    }
    val endExclusive = (startIdx + 4).coerceAtMost(lyrics.size)
    Column(
      modifier = Modifier.fillMaxWidth(),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
    ) {
      for (i in startIdx until endExclusive) {
        val isCurrent = i == active || (active < 0 && i == 0)
        Text(
          text = lyrics[i].text,
          color = when {
            isCurrent -> AppColors.AccentGreen
            kotlin.math.abs(i - active.coerceAtLeast(0)) == 1 -> AppColors.TextSecondary
            else -> AppColors.TextMuted.copy(alpha = 0.72f)
          },
          fontSize = if (isCurrent) 14.sp else 12.sp,
          fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          textAlign = androidx.compose.ui.text.style.TextAlign.Center,
          modifier = Modifier.fillMaxWidth(),
        )
      }
    }
  }
}

@Composable
private fun NowPlayingWaveform(isPlaying: Boolean, modifier: Modifier = Modifier) {
  val levelState = appContainer.playbackController.audioLevel.collectAsState()
  com.walkman.tv.ui.components.Waveform(
    isPlaying = isPlaying,
    modifier = modifier,
    levelProvider = { levelState.value },
  )
}

@Composable
private fun NowPlayingProgress(modifier: Modifier = Modifier) {
  val controller = appContainer.playbackController
  val timing by androidx.compose.runtime.remember {
    controller.state.map { it.positionMs to it.durationMs }.distinctUntilChanged()
  }.collectAsState(initial = controller.state.value.let { it.positionMs to it.durationMs })
  MiniProgressBar(
    positionMs = timing.first,
    durationMs = timing.second,
    modifier = modifier,
  )
}

/** 只读进度条 */
@Composable
private fun MiniProgressBar(positionMs: Long, durationMs: Long, modifier: Modifier = Modifier) {
  val fraction = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
  Column(modifier = modifier) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(2.dp)
        .clip(RoundedCornerShape(2.dp))
        .background(AppColors.Card),
    ) {
      Box(
        modifier = Modifier
          .fillMaxWidth(fraction)
          .fillMaxHeight()
          .background(AppColors.AccentGreen),
      )
    }
    Row(
      modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Text(fmtMillis(positionMs), color = AppColors.TextMuted, fontSize = 10.sp)
      Text(fmtMillis(durationMs), color = AppColors.TextMuted, fontSize = 10.sp)
    }
  }
}

private fun fmtMillis(ms: Long): String {
  val s = (ms / 1000).toInt().coerceAtLeast(0)
  return "%02d:%02d".format(s / 60, s % 60)
}

@Composable
private fun CircleControl(icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
  TvPill(
    onClick = onClick,
    shape = androidx.compose.foundation.shape.CircleShape,
    contentPadding = androidx.compose.foundation.layout.PaddingValues(10.dp),
  ) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
  }
}

// ============== 右侧推荐内容 =====================================================

private data class DetailView(
  val requestId: Long,
  val title: String,
  val subtitle: String?,
  val tracks: List<com.walkman.tv.data.model.Track>,
  val loading: Boolean = false,
  val error: String? = null,
)

@Composable
private fun RecommendGrid(
  onNavigate: (NavSection) -> Unit,
  onOpenPlayer: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val settings by appContainer.settingsStore.settings.collectAsState()
  val home by appContainer.homeStore.state.collectAsState()
  val scope = androidx.compose.runtime.rememberCoroutineScope()
  var detail by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<DetailView?>(null) }
  var detailJob by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<kotlinx.coroutines.Job?>(null) }
  var detailSeq by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(0L) }
  val publicListState = rememberLazyListState()

  androidx.compose.runtime.LaunchedEffect(settings.homeSources) {
    appContainer.homeStore.loadIfNeeded(settings.homeSources)
  }

  val activeLabel = home.sources.joinToString(" · ") { it.displayName }

  fun closeDetail() {
    detailJob?.cancel()
    detailJob = null
    detail = null
  }

  fun openSonglist(info: com.walkman.tv.data.model.SonglistInfo) {
    detailJob?.cancel()
    val reqId = ++detailSeq
    val sub = info.author.takeIf { it.isNotBlank() } ?: info.source.displayName
    // Instant transition to the preload page; fetch tracks in the background and refresh in place.
    detail = DetailView(
      requestId = reqId,
      title = info.name,
      subtitle = sub,
      tracks = emptyList(),
      loading = true,
    )
    detailJob = scope.launch {
      val svc = appContainer.songlists.serviceFor(info.source)
      val res = runCatching { svc?.fetchDetail(info)?.tracks ?: emptyList() }
      if (detail?.requestId == reqId) {
        detail = detail?.copy(
          tracks = res.getOrDefault(emptyList()),
          loading = false,
          error = res.exceptionOrNull()?.message?.let { "加载失败：$it" },
        )
      }
    }
  }

  fun openBoard(board: com.walkman.tv.data.model.BoardInfo) {
    detailJob?.cancel()
    val reqId = ++detailSeq
    detail = DetailView(
      requestId = reqId,
      title = board.name,
      subtitle = board.source.displayName,
      tracks = emptyList(),
      loading = true,
    )
    detailJob = scope.launch {
      val svc = appContainer.boards.serviceFor(board.source)
      val res = runCatching { svc?.fetchTracks(board.bangid, 1) ?: emptyList() }
      if (detail?.requestId == reqId) {
        detail = detail?.copy(
          tracks = res.getOrDefault(emptyList()),
          loading = false,
          error = res.exceptionOrNull()?.message?.let { "加载失败：$it" },
        )
      }
    }
  }

  Box(modifier = modifier) {
    val currentDetail = detail
    if (currentDetail == null) {
      androidx.compose.foundation.lazy.LazyColumn(
        modifier = Modifier.fillMaxSize().focusGroup(),
        state = publicListState,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        item {
          Column {
            Text(
              "发现音乐",
              color = AppColors.TextPrimary,
              fontSize = 22.sp,
              fontWeight = FontWeight.Bold,
            )
            Text(
              "来自已启用的音乐平台",
              color = AppColors.TextMuted,
              fontSize = 12.sp,
            )
          }
        }
        when {
          settings.homeSources.isEmpty() -> item { NoSourcesHint(onNavigate) }
          home.isLoading && home.heroes.isEmpty() && home.recommendations.isEmpty() && home.boards.isEmpty() ->
            item { LoadingPlaceholder() }
          else -> {
            if (!home.isLoading && home.heroes.isEmpty() && home.recommendations.isEmpty()) {
              item {
                HomeErrorCard(
                  message = home.error ?: "暂时未能获取到推荐内容，请检查电视网络后重试",
                  onRetry = { appContainer.homeStore.reload() },
                )
              }
            }
            if (home.heroes.isNotEmpty()) item {
              HeroCarousel(home.heroes) { hero -> openSonglist(hero.songlist) }
            }
            if (home.recommendations.isNotEmpty()) {
              item {
                SectionHeader("平台推荐歌单", activeLabel, trailing = "查看全部") {
                  onNavigate(NavSection.Songlist)
                }
              }
              item { SonglistRow(home.recommendations) { info -> openSonglist(info) } }
            }
            if (home.boards.isNotEmpty()) {
              item {
                SectionHeader("排行榜", activeLabel, trailing = "查看全部") {
                  onNavigate(NavSection.Leaderboard)
                }
              }
              item { BoardRow(home.boards) { board -> openBoard(board) } }
            }
            item { StatsRow(onNavigate) }
          }
        }
      }
    } else {
      com.walkman.tv.ui.components.TracksDetailOverlay(
        title = currentDetail.title,
        subtitle = currentDetail.subtitle,
        tracks = currentDetail.tracks,
        loading = currentDetail.loading,
        error = currentDetail.error,
        onBack = { closeDetail() },
        onOpenPlayer = onOpenPlayer,
      )
    }
  }
}

@Composable
private fun StatsRow(onNavigate: (NavSection) -> Unit) {
  val played by appContainer.libraryStore.history.collectAsState()
  val loved by appContainer.libraryStore.love.collectAsState()
  Row(
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    modifier = Modifier.fillMaxWidth().height(72.dp),
  ) {
    StatTile(
      label = "已播",
      count = played.tracks.size,
      picURL = StatThumbs.PLAYED,
      modifier = Modifier.weight(1f),
    ) { onNavigate(NavSection.Library) }
    StatTile(
      label = "收藏",
      count = loved.tracks.size,
      picURL = StatThumbs.LOVE,
      modifier = Modifier.weight(1f),
    ) { onNavigate(NavSection.Library) }
  }
}

private object StatThumbs {
  const val PLAYED = "https://images.unsplash.com/photo-1511671782779-c97d3d27a1d4?w=200&q=60"
  const val LOVE   = "https://images.unsplash.com/photo-1459749411175-04bf5292ceea?w=200&q=60"
}

@Composable
private fun StatTile(label: String, count: Int, picURL: String, modifier: Modifier, onClick: () -> Unit) {
  TvFocusable(onClick = onClick, modifier = modifier, shape = RoundedCornerShape(36.dp)) {
    Row(
      modifier = Modifier.fillMaxSize().padding(start = 8.dp, end = 20.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(modifier = Modifier.size(48.dp).clip(RoundedCornerShape(50))) {
        AsyncImage(
          model = picURL,
          contentDescription = null,
          modifier = Modifier.fillMaxSize(),
          contentScale = ContentScale.Crop,
        )
      }
      Spacer(Modifier.width(12.dp))
      Text(
        label,
        color = AppColors.TextSecondary,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.weight(1f),
      )
      Text(
        "$count",
        color = AppColors.TextPrimary,
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold,
      )
    }
  }
}

@Composable
private fun SectionHeader(
  title: String,
  subtitle: String?,
  trailing: String?,
  onTrailingClick: () -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
    verticalAlignment = Alignment.Bottom,
  ) {
    Text(title, color = AppColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    if (!subtitle.isNullOrBlank()) {
      Spacer(Modifier.width(10.dp))
      Text(
        subtitle,
        color = AppColors.TextMuted,
        fontSize = 13.sp,
        modifier = Modifier.padding(bottom = 4.dp),
      )
    }
    Spacer(Modifier.weight(1f))
    if (!trailing.isNullOrBlank()) {
      TvPill(
        onClick = onTrailingClick,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 6.dp),
      ) {
        Text(trailing, fontSize = 12.sp)
      }
    }
  }
}

@Composable
private fun HeroCarousel(heroes: List<HeroItem>, onSelect: (HeroItem) -> Unit) {
  var index by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(0) }
  var hasFocus by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
  val bannerFocus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }

  androidx.compose.runtime.LaunchedEffect(Unit) {
    runCatching { bannerFocus.requestFocus() }
  }

  androidx.compose.runtime.LaunchedEffect(heroes.size, index, hasFocus) {
    if (heroes.size > 1 && !hasFocus) {
      kotlinx.coroutines.delay(6_000)
      index = (index + 1) % heroes.size
    }
  }
  val current = heroes.getOrNull(index) ?: return

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .onFocusChanged { hasFocus = it.hasFocus },
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    HeroBanner(
      item = current,
      focusRequester = bannerFocus,
      onClick = { onSelect(current) },
      // Left / Right on the focused banner flips slides (#19). Left on the first slide falls
      // through so the user can still reach the nav rail.
      modifier = Modifier.onPreviewKeyEvent { e ->
        if (heroes.size < 2 || e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (e.key) {
          androidx.compose.ui.input.key.Key.DirectionRight -> { index = (index + 1) % heroes.size; true }
          androidx.compose.ui.input.key.Key.DirectionLeft -> if (index > 0) { index -= 1; true } else false
          else -> false
        }
      },
    )
    if (heroes.size > 1) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
      ) {
        heroes.forEachIndexed { i, _ ->
          val active = i == index
          TvFocusable(
            onClick = { index = i },
            shape = RoundedCornerShape(50),
          ) {
            Box(
              modifier = Modifier
                .width(if (active) 28.dp else 12.dp)
                .height(8.dp)
                .clip(RoundedCornerShape(50))
                .background(
                  if (active) AppColors.BrandPrimary
                  else AppColors.TextMuted.copy(alpha = 0.5f),
                ),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun HeroBanner(
  item: HeroItem,
  focusRequester: androidx.compose.ui.focus.FocusRequester,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val tint = item.source.tintColor()
  val accentEnd = tint.copy(alpha = 0.65f)
  TvFocusable(
    onClick = onClick,
    modifier = modifier
      .fillMaxWidth()
      .height(260.dp)
      .focusRequester(focusRequester),
    shape = RoundedCornerShape(20.dp),
  ) {
    Box(modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp))) {
      Box(
        modifier = Modifier.fillMaxSize().background(
          Brush.linearGradient(
            colors = listOf(tint, accentEnd, Color.Black.copy(alpha = 0.85f)),
          ),
        ),
      )
      item.songlist.picURL?.let {
        AsyncImage(
          model = it,
          contentDescription = null,
          modifier = Modifier.fillMaxSize().alpha(0.18f),
          contentScale = ContentScale.Crop,
        )
      }
      Row(
        modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            item.songlist.name,
            color = Color.White,
            fontSize = 30.sp,
            // Explicit: the inherited TV text style's line height is sized for body text, so a
            // wrapped 30sp title overlapped its second line.
            lineHeight = 38.sp,
            fontWeight = FontWeight.Black,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          Spacer(Modifier.height(8.dp))
          val subParts = buildList {
            add(item.source.displayName)
            val plays = item.songlist.playCount
            if (!plays.isNullOrBlank()) add(plays) else add("热门播放")
          }
          Text(
            subParts.joinToString(" · "),
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          Spacer(Modifier.height(16.dp))
          Box(
            modifier = Modifier
              .clip(RoundedCornerShape(50))
              .background(Color.White)
              .padding(horizontal = 18.dp, vertical = 10.dp),
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp),
              )
              Spacer(Modifier.width(4.dp))
              Text("立即播放", color = tint, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
          }
        }
        Spacer(Modifier.width(20.dp))
        Box(
          modifier = Modifier.size(180.dp).clip(RoundedCornerShape(14.dp)),
        ) {
          item.songlist.picURL?.let {
            AsyncImage(
              model = it,
              contentDescription = null,
              modifier = Modifier.fillMaxSize(),
              contentScale = ContentScale.Crop,
            )
          } ?: Artwork(null, modifier = Modifier.fillMaxSize(), shape = RoundedCornerShape(14.dp))
        }
      }
    }
  }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun SonglistRow(items: List<com.walkman.tv.data.model.SonglistInfo>, onSelect: (com.walkman.tv.data.model.SonglistInfo) -> Unit) {
  val unique = androidx.compose.runtime.remember(items) { items.distinctBy { "${it.source.key}_${it.id}" } }
  androidx.compose.foundation.lazy.LazyRow(
    modifier = Modifier.focusRestorer(),
    horizontalArrangement = Arrangement.spacedBy(14.dp),
    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 4.dp),
  ) {
    items(unique, key = { "${it.source.key}_${it.id}" }) { info ->
      AlbumCard(
        picURL = info.picURL,
        title = info.name,
        subtitle = info.playCount?.let { "▶ $it" } ?: info.source.displayName,
        fallbackTint = info.source.tintColor(),
        onClick = { onSelect(info) },
      )
    }
  }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun BoardRow(items: List<com.walkman.tv.data.model.BoardInfo>, onSelect: (com.walkman.tv.data.model.BoardInfo) -> Unit) {
  val unique = androidx.compose.runtime.remember(items) { items.distinctBy { "${it.source.key}_${it.id}" } }
  androidx.compose.foundation.lazy.LazyRow(
    modifier = Modifier.focusRestorer(),
    horizontalArrangement = Arrangement.spacedBy(14.dp),
    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 4.dp),
  ) {
    items(unique, key = { "${it.source.key}_${it.id}" }) { board ->
      AlbumCard(
        picURL = board.picURL,
        title = board.name,
        subtitle = board.source.displayName,
        fallbackTint = board.source.tintColor(),
        onClick = { onSelect(board) },
      )
    }
  }
}

@Composable
private fun AlbumCard(
  picURL: String?,
  title: String,
  subtitle: String?,
  fallbackTint: Color,
  onClick: () -> Unit,
) {
  Column(modifier = Modifier.width(170.dp)) {
    TvFocusable(onClick = onClick, modifier = Modifier.size(170.dp), shape = RoundedCornerShape(12.dp)) {
      Box(modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp))) {
        if (!picURL.isNullOrBlank()) {
          AsyncImage(
            model = picURL,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
          )
        } else {
          Box(
            modifier = Modifier.fillMaxSize().background(
              Brush.linearGradient(listOf(fallbackTint, fallbackTint.copy(alpha = 0.5f))),
            ),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              Icons.Filled.PlayArrow,
              contentDescription = null,
              tint = Color.White.copy(alpha = 0.7f),
              modifier = Modifier.size(40.dp),
            )
          }
        }
      }
    }
    Spacer(Modifier.height(8.dp))
    Text(
      title,
      color = AppColors.TextPrimary,
      fontSize = 16.sp,
      fontWeight = FontWeight.SemiBold,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
    if (!subtitle.isNullOrBlank()) {
      Text(
        subtitle,
        color = AppColors.TextMuted,
        fontSize = 13.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun LoadingPlaceholder() {
  Column(
    modifier = Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(20.dp),
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth().height(260.dp)
        .clip(RoundedCornerShape(20.dp))
        .background(AppColors.Card),
    )
    repeat(2) {
      Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        repeat(4) {
          Box(
            modifier = Modifier
              .size(170.dp)
              .clip(RoundedCornerShape(12.dp))
              .background(AppColors.Card),
          )
        }
      }
    }
  }
}

@Composable
private fun HomeErrorCard(message: String, onRetry: () -> Unit) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(16.dp))
      .background(AppColors.BgPanel)
      .padding(horizontal = 24.dp, vertical = 22.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Text("推荐内容加载失败", color = AppColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    Text(message, color = AppColors.TextSecondary, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Spacer(Modifier.height(2.dp))
    TvPill(onClick = onRetry, selected = true) {
      Text("重新加载", fontSize = 13.sp)
    }
  }
}

@Composable
private fun NoSourcesHint(onNavigate: (NavSection) -> Unit) {
  Column(
    modifier = Modifier.fillMaxWidth().padding(top = 80.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text("没有勾选任何音源", color = AppColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Text("去设置里勾选一个音源后再来发现", color = AppColors.TextMuted, fontSize = 13.sp)
    Spacer(Modifier.height(16.dp))
    TvPill(onClick = { onNavigate(NavSection.Settings) }, selected = true) {
      Text("打开设置", fontSize = 13.sp)
    }
  }
}

private fun com.walkman.tv.data.model.SourceID.tintColor(): Color = when (this) {
  com.walkman.tv.data.model.SourceID.QS -> AppColors.SourceQs
  com.walkman.tv.data.model.SourceID.KW -> AppColors.SourceKw
  com.walkman.tv.data.model.SourceID.KG -> AppColors.SourceKg
  com.walkman.tv.data.model.SourceID.TX -> AppColors.SourceTx
  com.walkman.tv.data.model.SourceID.WY -> AppColors.SourceWy
  com.walkman.tv.data.model.SourceID.MG -> AppColors.SourceMg
  com.walkman.tv.data.model.SourceID.LOCAL -> AppColors.SourceLocal
}
