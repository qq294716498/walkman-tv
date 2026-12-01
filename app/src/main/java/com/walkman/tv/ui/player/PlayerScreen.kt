package com.walkman.tv.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.walkman.tv.data.model.Track
import com.walkman.tv.playback.LyricParser
import com.walkman.tv.playback.RepeatMode
import com.walkman.tv.ui.appContainer
import com.walkman.tv.ui.components.Artwork
import com.walkman.tv.ui.components.TvFocusable
import com.walkman.tv.ui.components.TvPill
import com.walkman.tv.ui.theme.AppColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
fun PlayerScreen(onClose: () -> Unit, modifier: Modifier = Modifier) {
  val controller = appContainer.playbackController
  // Strip per-second positionMs ticks at the root so FoliaWebViewStage and the outer layout
  // never recompose every second while playing. ProgressBar & LyricPane subscribe locally.
  val state by remember {
    controller.state
      .map { it.copy(positionMs = 0L, durationMs = 0L) }
      .distinctUntilChanged()
  }.collectAsState(initial = controller.state.value.copy(positionMs = 0L, durationMs = 0L))
  val lyrics by controller.lyrics.collectAsState()
  val love by appContainer.libraryStore.love.collectAsState()
  val settings by appContainer.settingsStore.settings.collectAsState()
  val lyricSize = settings.lyricSize
  val scope = rememberCoroutineScope()
  val context = androidx.compose.ui.platform.LocalContext.current
  var showMvQueue by remember { mutableStateOf(false) }
  val playFocus = remember { FocusRequester() }
  val progressFocus = remember { FocusRequester() }

  val track = state.currentTrack

  var showEqDialog by remember { mutableStateOf(false) }
  var showQualityDialog by remember { mutableStateOf(false) }
  var showLyricStyleDialog by remember { mutableStateOf(false) }
  var showPicker by remember { mutableStateOf(false) }

  // 核心自适应算法：获取屏幕物理总高度（DP），彻底摆脱内部组件相互挤压的局限
  val configuration = androidx.compose.ui.platform.LocalConfiguration.current
  val screenHeight = configuration.screenHeightDp.dp
  // 强制将黑胶总盘面尺寸锚定为全屏高度的 67%（大屏自动等比放大，且视觉效果极为饱满）
  val vinylAbsoluteSize = screenHeight * 0.67f

  val wantsFocus = !state.isMv && !showMvQueue && !showEqDialog && !showQualityDialog && !showLyricStyleDialog && !showPicker
  LaunchedEffect(wantsFocus) {
    if (wantsFocus) tryRequestFocus(playFocus)
  }

  var foliaTemplateShuffleTick by remember { mutableStateOf(0) }
  var foliaBgShuffleTick by remember { mutableStateOf(0) }
  // 随机模式下，原生「经典」和「类苹果」也会与 Folia 17 个动态舞台模板一起参与随机。
  val randomLyricChoice = remember(
    track?.id,
    settings.lyricStyle,
    settings.foliaRandomTemplate,
    foliaTemplateShuffleTick,
  ) {
    if (settings.lyricStyle == com.walkman.tv.data.store.LyricStyle.FOLIA_WEBVIEW &&
      settings.foliaRandomTemplate
    ) {
      val pool: List<Any> = listOf(
        com.walkman.tv.data.store.LyricStyle.CLASSIC,
        com.walkman.tv.data.store.LyricStyle.APPLE,
      ) + com.walkman.tv.data.store.FoliaTemplate.entries.filter {
        it != com.walkman.tv.data.store.FoliaTemplate.STILL
      }
      val seed = abs((track?.id?.hashCode() ?: 0) * 31 + foliaTemplateShuffleTick * 17)
      pool[seed % pool.size]
    } else {
      null
    }
  }
  val effectiveLyricStyle = when (randomLyricChoice) {
    is com.walkman.tv.data.store.LyricStyle -> randomLyricChoice
    is com.walkman.tv.data.store.FoliaTemplate -> com.walkman.tv.data.store.LyricStyle.FOLIA_WEBVIEW
    else -> settings.lyricStyle
  }
  val effectiveFoliaTemplate = (randomLyricChoice as? com.walkman.tv.data.store.FoliaTemplate)
    ?: settings.foliaTemplate
  val effectiveFoliaBackground = remember(track?.id, settings.foliaRandomBackground, settings.foliaBackground, foliaBgShuffleTick) {
    if (!settings.foliaRandomBackground) {
      settings.foliaBackground
    } else {
      val pool = com.walkman.tv.data.store.FoliaBackground.entries.filter {
        it != com.walkman.tv.data.store.FoliaBackground.PURE
      }
      val seed = abs((track?.id?.hashCode() ?: 0) * 13 + foliaBgShuffleTick * 23)
      pool[seed % pool.size]
    }
  }

  // 播放控件自动隐藏：空闲 5 秒隐藏进度条 + 控制栏。隐藏后 Compose 内没有焦点，按键只会落到
  // Activity，所以在 Activity.dispatchKeyEvent 层拦截：方向键 / 确认键只负责唤出控件（吞掉该次
  // 按键，避免确认键误触暂停）；返回、菜单、媒体键照常放行。
  val isFoliaWebViewActive =
    effectiveLyricStyle == com.walkman.tv.data.store.LyricStyle.FOLIA_WEBVIEW
  var controlsVisible by remember { mutableStateOf(true) }
  var idleTick by remember { mutableStateOf(0) }
  val autoHideActive = (settings.autoHidePlayerControls || isFoliaWebViewActive) && wantsFocus
  LaunchedEffect(autoHideActive, controlsVisible, idleTick) {
    if (!autoHideActive) {
      controlsVisible = true
      return@LaunchedEffect
    }
    if (controlsVisible) {
      delay(AUTO_HIDE_MS)
      controlsVisible = false
    }
  }
  androidx.compose.runtime.DisposableEffect(autoHideActive) {
    val events = appContainer.events
    // 唤出控件那一次按键的后续（长按重复 + 抬起）也吞掉，否则抬起时焦点已在播放键上会触发暂停。
    var wakeKey: Int? = null
    val interceptor: (android.view.KeyEvent) -> Boolean = interceptor@{ e ->
      idleTick++
      if (e.keyCode == wakeKey) {
        if (e.action == android.view.KeyEvent.ACTION_UP) wakeKey = null
        return@interceptor true
      }
      if (controlsVisible || e.keyCode !in WAKE_KEYS) return@interceptor false
      if (e.action == android.view.KeyEvent.ACTION_DOWN) {
        wakeKey = e.keyCode
        controlsVisible = true
        scope.launch { tryRequestFocus(playFocus) }
      }
      true
    }
    if (autoHideActive) events.keyInterceptor = interceptor
    onDispose { if (events.keyInterceptor === interceptor) events.keyInterceptor = null }
  }

  BackHandler(enabled = true) {
    when {
      showMvQueue -> showMvQueue = false
      state.isMv -> controller.exitMv()
      else -> onClose()
    }
  }

  LaunchedEffect(Unit) {
    appContainer.events.menuKey.collect { showMvQueue = !showMvQueue }
  }

  if (state.isMv) {
    Box(modifier = modifier.fillMaxSize().background(AppColors.BgDeep)) {
      AndroidView(
        factory = { ctx -> PlayerView(ctx).apply { player = controller.player; useController = true } },
        modifier = Modifier.fillMaxSize(),
      )
      MvQueueDrawer(
        visible = showMvQueue,
        queue = state.queue,
        queueTitle = state.queueTitle,
        currentIndex = state.index,
        onSelect = { idx ->
          showMvQueue = false
          controller.playAt(idx)
        },
        modifier = Modifier.align(Alignment.CenterEnd),
      )
    }
    return
  }

  var songTheme by remember { mutableStateOf<SongTheme?>(null) }
  var aiRemixSeed by remember { mutableStateOf(0) }
  LaunchedEffect(track?.id, lyrics.size, settings.aiThemeEnabled, settings.foliaAiPalette, aiRemixSeed) {
    if (!settings.aiThemeEnabled || track == null) {
      songTheme = null
      return@LaunchedEffect
    }
    songTheme = when {
      settings.foliaAiPalette != com.walkman.tv.data.store.FoliaAiPalette.AUTO -> {
        val p = settings.foliaAiPalette
        SongTheme(
          accent = Color(p.accentArgb),
          bright = Color(p.brightArgb),
          orbPrimary = Color(p.orb1Argb),
          orbSecondary = Color(p.orb2Argb),
          moodLabel = p.label,
        )
      }
      aiRemixSeed > 0 -> SongThemeEngine.remix(aiRemixSeed + track.id.hashCode())
      else -> SongThemeEngine.resolve(context, track, lyrics)
    }
  }
  LaunchedEffect(track?.id) { aiRemixSeed = 0 }
  val activeTheme = if (settings.aiThemeEnabled) songTheme else null
  val effectiveAccent by androidx.compose.animation.animateColorAsState(
    targetValue = activeTheme?.accent ?: AppColors.AccentGreen,
    animationSpec = tween(durationMillis = 800),
    label = "ai-accent",
  )
  val effectiveBright by androidx.compose.animation.animateColorAsState(
    targetValue = activeTheme?.bright ?: AppColors.LyricActive,
    animationSpec = tween(durationMillis = 800),
    label = "ai-bright",
  )
  val orbPrimary by androidx.compose.animation.animateColorAsState(
    targetValue = activeTheme?.orbPrimary ?: Color.Transparent,
    animationSpec = tween(durationMillis = 900),
    label = "ai-orb1",
  )
  val orbSecondary by androidx.compose.animation.animateColorAsState(
    targetValue = activeTheme?.orbSecondary ?: Color.Transparent,
    animationSpec = tween(durationMillis = 900),
    label = "ai-orb2",
  )

  Box(modifier = modifier.fillMaxSize().background(AppColors.BgDeep)) {
    if (!isFoliaWebViewActive) {
      CoverBackdrop(
        picURL = track?.picURL,
        orbPrimary = orbPrimary,
        orbSecondary = orbSecondary,
      )
    }

    if (track == null) {
      Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("暂无播放", color = AppColors.TextSecondary)
      }
      return@Box
    }

    if (isFoliaWebViewActive) {
      FoliaWebViewStage(
        track = track,
        lyrics = lyrics,
        template = effectiveFoliaTemplate,
        background = effectiveFoliaBackground,
        beatReactive = settings.foliaBeatReactive,
        glowEnabled = settings.foliaGlowEnabled,
        filmGrain = settings.foliaFilmGrain,
        renderQuality = settings.foliaRenderQuality,
        showBottomSubtitle = settings.foliaShowBottomSubtitle,
        isDaylight = settings.foliaDaylight,
        bgStatic = settings.foliaBgStatic,
        fontStyle = settings.foliaFontStyle,
        animIntensity = settings.foliaAnimIntensity,
        fontScale = settings.foliaFontScale,
        moodLabel = activeTheme?.moodLabel ?: "",
        isPlaying = state.isPlaying,
        // Pass un-animated target colors to FoliaWebViewStage so Compose's 800ms color
        // animation doesn't fire ~48 redundant evaluateJavascript(__foliaState) calls per song switch.
        accentColor = activeTheme?.accent ?: AppColors.AccentGreen,
        brightColor = activeTheme?.bright ?: AppColors.LyricActive,
        orbPrimary = activeTheme?.orbPrimary ?: Color.Transparent,
        orbSecondary = activeTheme?.orbSecondary ?: Color.Transparent,
        showDebugInfo = settings.showDebugInfo,
        modifier = Modifier.fillMaxSize(),
      )
      AnimatedVisibility(
        visible = controlsVisible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(180)),
        modifier = Modifier.align(Alignment.TopCenter),
      ) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .height(130.dp)
            .background(
              Brush.verticalGradient(
                listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent)
              )
            )
        )
      }
      AnimatedVisibility(
        visible = controlsVisible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(180)),
        modifier = Modifier.align(Alignment.BottomCenter),
      ) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .height(200.dp)
            .background(
              Brush.verticalGradient(
                listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))
              )
            )
        )
      }
    }

    // 支持鼠标/触屏/飞鼠点击空白画面唤醒隐藏的播放菜单，同时保持非聚焦状态避免干扰遥控器方向键焦点。
    Box(
      modifier = Modifier
        .fillMaxSize()
        .pointerInput(Unit) {
          detectTapGestures {
            idleTick++
            if (!controlsVisible) {
              controlsVisible = true
              scope.launch { tryRequestFocus(playFocus) }
            }
          }
        }
    )

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp)) {
      if (isFoliaWebViewActive) {
        // 顶部歌曲信息栏：随底部播放控制栏一起淡入淡出/轻滑隐藏，极低资源占用
        AnimatedVisibility(
          visible = controlsVisible,
          enter = fadeIn(tween(220)) + slideInVertically(tween(220)) { -it / 3 },
          exit = fadeOut(tween(180)) + slideOutVertically(tween(180)) { -it / 3 },
        ) {
          Column(modifier = Modifier.fillMaxWidth()) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Text(
                track.name,
                color = AppColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
              )
              Box(
                modifier = Modifier
                  .clip(RoundedCornerShape(50))
                  .background(Color(0x660B0F19))
                  .padding(horizontal = 10.dp, vertical = 3.dp),
              ) {
                Text(
                  effectiveFoliaTemplate.label,
                  color = effectiveBright,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Medium,
                  maxLines = 1,
                )
              }
            }
            Spacer(Modifier.height(2.dp))
            Text(
              buildString {
                append(track.singer)
                track.albumName?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
              },
              color = AppColors.TextSecondary,
              fontSize = 13.sp,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            val status = state.error ?: state.warning ?: if (settings.showDebugInfo && state.resolving) "正在获取播放地址…" else null
            if (status != null) {
              Text(
                status,
                color = if (state.error != null) AppColors.Danger else AppColors.Warning,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
              )
            }
          }
        }
        Spacer(Modifier.weight(1f))
      } else {
        // 主展示内容区 Row
        Row(modifier = Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
          // 左侧歌词自适应收缩区：吃掉除去右侧唱片尺寸后剩下的全部横向空间
          Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
              track.name,
              color = AppColors.TextPrimary,
              fontSize = 22.sp,
              fontWeight = FontWeight.Bold,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                track.singer,
                color = AppColors.TextSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              activeTheme?.moodLabel?.let { mood ->
                Box(
                  modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(effectiveAccent.copy(alpha = 0.18f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                  Text(
                    "✦ $mood",
                    color = effectiveBright,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                  )
                }
              }
            }
            val status = state.error ?: state.warning ?: if (settings.showDebugInfo && state.resolving) "正在获取播放地址…" else null
            if (status != null) {
              Text(
                status,
                color = if (state.error != null) AppColors.Danger else AppColors.Warning,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
              )
            }
            Spacer(Modifier.height(18.dp))
            LiveLyricPane(
              lyrics = lyrics,
              lyricSize = lyricSize,
              lyricStyle = effectiveLyricStyle,
              isPlaying = state.isPlaying,
              showTranslation = settings.showLyricTranslation,
              accentColor = effectiveAccent,
              brightColor = effectiveBright,
              modifier = Modifier.fillMaxWidth().weight(1f),
            )
          }

          Spacer(Modifier.width(36.dp))

          // 右侧黑胶盘面容器：直接赋予正方形物理尺寸命令，从根本上锁死比例，粉碎椭圆化风险
          Box(
            modifier = Modifier.size(vinylAbsoluteSize),
            contentAlignment = Alignment.Center,
          ) {
            VinylDisc(
              picURL = track.picURL,
              isPlaying = state.isPlaying,
              palette = vinylPalette(settings.vinylColor),
              modifier = Modifier.fillMaxSize()
            )
          }
        }

        Spacer(Modifier.height(10.dp))
        PlayerWaveform(
          isPlaying = state.isPlaying,
          accentColor = effectiveAccent,
          modifier = Modifier.fillMaxWidth().height(40.dp),
        )
      }
      AnimatedVisibility(
        visible = controlsVisible,
        enter = fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 4 },
        exit = fadeOut(tween(180)) + slideOutVertically(tween(180)) { it / 4 },
      ) {
        Column {
          Spacer(Modifier.height(6.dp))
          LiveProgressBar(
            onSeek = { controller.seekTo(it) },
            onInteract = { idleTick++ },
            focusRequester = progressFocus,
            downFocusRequester = playFocus,
          )
          Spacer(Modifier.height(14.dp))
          val audioSpec by controller.audioSpec.collectAsState()
          TransportBar(
            state = state,
            love = love,
            audioSpec = audioSpec,
            onTogglePlay = { controller.togglePlay() },
            onPrev = { controller.prev() },
            onNext = { controller.next() },
            onCycleRepeat = {
              val mode = state.repeatMode
              val shuffle = state.shuffle
              when {
                mode == RepeatMode.ALL && !shuffle -> {
                  controller.setRepeatMode(RepeatMode.ONE)
                }
                mode == RepeatMode.ONE && !shuffle -> {
                  controller.setRepeatMode(RepeatMode.ALL)
                  if (!state.shuffle) controller.toggleShuffle()
                }
                else -> {
                  controller.setRepeatMode(RepeatMode.ALL)
                  if (state.shuffle) controller.toggleShuffle()
                }
              }
            },
            onToggleFav = { showPicker = true },
            onMv = {
              android.widget.Toast.makeText(context, "正在获取 MV…", android.widget.Toast.LENGTH_SHORT).show()
              scope.launch {
                val info = runCatching { appContainer.mvResolver.getMvUrl(track) }.getOrNull()
                val url = info?.bestUrl()
                if (url != null) {
                  controller.playMvUrl(url)
                } else {
                  android.widget.Toast.makeText(context, "暂无可用 MV", android.widget.Toast.LENGTH_SHORT).show()
                }
              }
            },
            onShowQueue = { showMvQueue = true },
            onTuneClick = { showEqDialog = true },
            onQualityClick = { showQualityDialog = true },
            onLyricStyleClick = { showLyricStyleDialog = true },
            playFocusRequester = playFocus,
            progressFocusRequester = progressFocus,
          )
        }
      }
    }

    MvQueueDrawer(
      visible = showMvQueue,
      queue = state.queue,
      queueTitle = state.queueTitle,
      currentIndex = state.index,
      onSelect = { idx -> controller.playAt(idx) },
      modifier = Modifier.align(Alignment.CenterEnd),
    )

    if (showEqDialog) {
      EqualizerDialog(onDismiss = { showEqDialog = false })
    }
    if (showQualityDialog) {
      QualityPickerDialog(
        currentPreferred = settings.preferredQuality,
        currentPlaying = com.walkman.tv.playback.displayQuality(state.quality, controller.audioSpec.collectAsState().value),
        onSelect = { q ->
          showQualityDialog = false
          scope.launch { appContainer.settingsStore.update { it.copy(preferredQuality = q) } }
          controller.switchQuality(q)
        },
        onDismiss = { showQualityDialog = false },
      )
    }
    if (showLyricStyleDialog) {
      LyricStyleStudioDialog(
        settings = settings,
        activeLyricStyle = effectiveLyricStyle,
        activeFoliaTemplate = effectiveFoliaTemplate,
        activeFoliaBackground = effectiveFoliaBackground,
        currentMoodLabel = activeTheme?.moodLabel,
        currentAccent = effectiveAccent,
        currentBright = effectiveBright,
        onUpdateSettings = { transform ->
          scope.launch { appContainer.settingsStore.update(transform) }
        },
        onShuffleTemplate = { foliaTemplateShuffleTick++ },
        onShuffleBackground = { foliaBgShuffleTick++ },
        onRemixAiPalette = { aiRemixSeed++ },
        onDismiss = { showLyricStyleDialog = false },
      )
    }
    if (showPicker) {
      com.walkman.tv.ui.components.PlaylistPickerDialog(
        track = track,
        onDismiss = { showPicker = false },
        showDownloadButton = true,
      )
    }
  }
}

// ============== Vinyl disc (去除了中心小黑洞，封面直达圆心) =====================================================================

@Composable
internal fun VinylDisc(
  picURL: String?,
  isPlaying: Boolean,
  palette: VinylPalette,
  modifier: Modifier = Modifier,
) {
  val rotation = remember { Animatable(0f) }
  LaunchedEffect(isPlaying) {
    if (isPlaying) {
      while (true) {
        rotation.animateTo(
          rotation.value + 360f,
          animationSpec = tween(durationMillis = 30_000, easing = LinearEasing),
        )
      }
    }
  }
  val circle = androidx.compose.foundation.shape.CircleShape

  Box(modifier = modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
    // 1) 外圈光晕（颜色随黑胶配色） (填满全尺寸)
    Box(
      modifier = Modifier
        .fillMaxSize()
        .clip(circle)
        .background(
          Brush.radialGradient(
            colors = listOf(
              palette.glow.copy(alpha = 0.55f * palette.glowStrength),
              palette.glow.copy(alpha = 0.20f * palette.glowStrength),
              palette.glow.copy(alpha = 0.00f),
            ),
          ),
        ),
    )
    // 2) 黑胶主体盘面 (比例计算：300 / 360 ≈ 83.33%)
    Box(
      modifier = Modifier
        .fillMaxSize(0.8333f)
        .aspectRatio(1f)
        .graphicsLayer { rotationZ = rotation.value },
      contentAlignment = Alignment.Center,
    ) {
      VinylGrooves(palette, modifier = Modifier.fillMaxSize())

      // 3) 内圈专辑封面 (比例计算：220 / 300 ≈ 73.33%)
      // 优化：封面图现在无缝延伸到轴心最中心，不再被黑色块覆盖
      Box(
        modifier = Modifier
          .fillMaxSize(0.7333f)
          .aspectRatio(1f)
          .clip(circle)
          .background(AppColors.BgDeep),
      ) {
        Artwork(picURL, modifier = Modifier.fillMaxSize(), shape = circle)
      }
    }
    // 💡 4) 原本位于此处的中心金属轴孔 Box 已被彻底移除，解决了黑洞不好看的问题
  }
}

@Composable
private fun VinylGrooves(palette: VinylPalette, modifier: Modifier) {
  androidx.compose.foundation.Canvas(modifier = modifier.aspectRatio(1f)) {
    val center = androidx.compose.ui.geometry.Offset(size.width / 2f, size.height / 2f)
    val outerRadius = size.minDimension / 2f
    val innerRadius = outerRadius * 0.7333f

    val baseScale = outerRadius / 150.dp.toPx()

    drawCircle(color = palette.base, radius = outerRadius, center = center)

    drawCircle(
      brush = Brush.radialGradient(
        colors = palette.body,
        center = center,
        radius = outerRadius,
      ),
      radius = outerRadius,
      center = center,
    )

    val grooveCount = 32
    for (i in 0 until grooveCount) {
      val frac = i / (grooveCount - 1).toFloat()
      val r = innerRadius + (outerRadius - innerRadius) * frac
      val alpha = 0.20f + 0.10f * ((i % 5) / 5f)
      val w = (if (i % 7 == 0) 1.2.dp.toPx() else 0.6.dp.toPx()) * baseScale
      drawCircle(
        color = Color.Black.copy(alpha = alpha),
        radius = r,
        center = center,
        style = androidx.compose.ui.graphics.drawscope.Stroke(width = w),
      )
    }

    drawCircle(
      color = palette.rim.copy(alpha = 0.45f),
      radius = innerRadius + 2.dp.toPx() * baseScale,
      center = center,
      style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx() * baseScale),
    )

    drawCircle(
      color = palette.rim.copy(alpha = 0.55f),
      radius = outerRadius - 1.dp.toPx() * baseScale,
      center = center,
      style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx() * baseScale),
    )
  }
}

/** 黑胶配色：盘面底色 / 径向渐变 / 内外描边 / 外圈光晕。GREEN 即原版配色。 */
internal class VinylPalette(
  val base: Color,
  val body: List<Color>,
  val rim: Color,
  val glow: Color,
  val glowStrength: Float = 1f,
)

internal fun vinylPalette(color: com.walkman.tv.data.store.VinylColor): VinylPalette = when (color) {
  com.walkman.tv.data.store.VinylColor.GREEN -> VinylPalette(
    base = Color(0xFF0E2818),
    body = listOf(Color(0xFF0A1F12), Color(0xFF112F1C), Color(0xFF1B4528)),
    rim = AppColors.AccentGreen,
    glow = AppColors.AccentGreen,
  )
  // 真黑胶：近黑盘面 + 淡灰描边，光晕压得很弱，避免发灰
  com.walkman.tv.data.store.VinylColor.BLACK -> VinylPalette(
    base = Color(0xFF0B0B0B),
    body = listOf(Color(0xFF080808), Color(0xFF141414), Color(0xFF242424)),
    rim = Color(0xFF9A9A9A),
    glow = Color(0xFFFFFFFF),
    glowStrength = 0.25f,
  )
  com.walkman.tv.data.store.VinylColor.RED -> VinylPalette(
    base = Color(0xFF2A0D12),
    body = listOf(Color(0xFF1E080C), Color(0xFF341018), Color(0xFF4E1A24)),
    rim = Color(0xFFE0566B),
    glow = Color(0xFFE0566B),
  )
  com.walkman.tv.data.store.VinylColor.BLUE -> VinylPalette(
    base = Color(0xFF0C1A2E),
    body = listOf(Color(0xFF081222), Color(0xFF102440), Color(0xFF1A365C)),
    rim = Color(0xFF5B9BFF),
    glow = Color(0xFF5B9BFF),
  )
  com.walkman.tv.data.store.VinylColor.GOLD -> VinylPalette(
    base = Color(0xFF2A1E08),
    body = listOf(Color(0xFF1E1505), Color(0xFF35260A), Color(0xFF4F3A12)),
    rim = Color(0xFFE8B04A),
    glow = Color(0xFFE8B04A),
  )
}

// ============== 下方其余交互逻辑组件保持完全不变 =================================================================

@Composable
private fun EqualizerDialog(onDismiss: () -> Unit) {
  val eq = appContainer.equalizerManager
  val presets = remember { eq.presets }
  var selected by remember { mutableStateOf(eq.currentPresetIndex) }
  val activeRowFocus = remember { FocusRequester() }
  LaunchedEffect(Unit) {
    tryRequestFocus(activeRowFocus)
  }

  androidx.compose.ui.window.Dialog(
    onDismissRequest = onDismiss,
    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Column(
      modifier = Modifier
        .width(360.dp)
        .clip(RoundedCornerShape(16.dp))
        .background(AppColors.BgPanel)
        .padding(horizontal = 22.dp, vertical = 20.dp),
    ) {
      Text("均衡器", color = AppColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
      Spacer(Modifier.height(4.dp))
      Text(
        if (presets.isEmpty()) "本机不支持系统均衡器" else "选择一个预设，立即生效",
        color = AppColors.TextSecondary,
        fontSize = 12.sp,
      )
      Spacer(Modifier.height(14.dp))
      if (presets.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          presets.forEachIndexed { idx, label ->
            val active = idx == selected
            val rowModifier = Modifier
              .fillMaxWidth()
              .let { if (active) it.focusRequester(activeRowFocus) else it }
            TvFocusable(
              onClick = {
                selected = idx
                eq.applyPreset(idx)
              },
              modifier = rowModifier,
            ) {
              Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  label,
                  color = if (active) AppColors.AccentGreen else AppColors.TextPrimary,
                  fontSize = 14.sp,
                  fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                  modifier = Modifier.weight(1f),
                )
                if (active) {
                  Text("✓", color = AppColors.AccentGreen, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun QualityPickerDialog(
  currentPreferred: com.walkman.tv.data.model.Quality,
  currentPlaying: com.walkman.tv.data.model.Quality?,
  onSelect: (com.walkman.tv.data.model.Quality) -> Unit,
  onDismiss: () -> Unit,
) {
  val qualities = com.walkman.tv.data.model.Quality.orderedHighToLow
  val activeFocus = remember { FocusRequester() }
  val activeTarget = currentPlaying ?: currentPreferred
  LaunchedEffect(Unit) {
    delay(60)
    runCatching { activeFocus.requestFocus() }
  }

  androidx.compose.ui.window.Dialog(
    onDismissRequest = onDismiss,
    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Column(
      modifier = Modifier
        .width(380.dp)
        .clip(RoundedCornerShape(16.dp))
        .background(AppColors.BgPanel)
        .padding(horizontal = 22.dp, vertical = 20.dp),
    ) {
      Text("切换音质", color = AppColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
      Spacer(Modifier.height(4.dp))
      Text(
        "选择目标音质后将从当前进度重新加载（受音源支持情况限制）",
        color = AppColors.TextSecondary,
        fontSize = 12.sp,
      )
      Spacer(Modifier.height(14.dp))
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        qualities.forEach { q ->
          val isPlaying = q == currentPlaying
          val isPreferred = q == currentPreferred
          val rowMod = Modifier
            .fillMaxWidth()
            .let { if (q == activeTarget) it.focusRequester(activeFocus) else it }
          TvFocusable(
            onClick = { onSelect(q) },
            modifier = rowMod,
          ) {
            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                q.badgeLabel,
                color = if (isPlaying) AppColors.AccentGreen else AppColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.width(52.dp),
              )
              Text(
                q.displayName,
                color = if (isPlaying) AppColors.AccentGreen else AppColors.TextPrimary,
                fontSize = 14.sp,
                fontWeight = if (isPlaying) FontWeight.Bold else FontWeight.Medium,
                modifier = Modifier.weight(1f),
              )
              if (isPlaying) {
                Text("当前 ✓", color = AppColors.AccentGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold)
              } else if (isPreferred) {
                Text("偏好", color = AppColors.TextMuted, fontSize = 11.sp)
              }
            }
          }
        }
      }
    }
  }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun TransportBar(
  state: com.walkman.tv.playback.PlaybackState,
  love: com.walkman.tv.data.model.Playlist,
  audioSpec: com.walkman.tv.playback.AudioSpec?,
  onTogglePlay: () -> Unit,
  onPrev: () -> Unit,
  onNext: () -> Unit,
  onCycleRepeat: () -> Unit,
  onToggleFav: () -> Unit,
  onMv: () -> Unit,
  onShowQueue: () -> Unit,
  onTuneClick: () -> Unit,
  onQualityClick: () -> Unit,
  onLyricStyleClick: () -> Unit,
  playFocusRequester: FocusRequester? = null,
  progressFocusRequester: FocusRequester? = null,
) {
  val track = state.currentTrack
  val faved = track?.let { t -> love.tracks.any { it.id == t.id } } ?: false
  val tuneFocus = remember { FocusRequester() }
  val qualityFocus = remember { FocusRequester() }
  val repeatFocus = remember { FocusRequester() }
  val prevFocus = remember { FocusRequester() }
  val playFocus = playFocusRequester ?: remember { FocusRequester() }
  val nextFocus = remember { FocusRequester() }
  val faveFocus = remember { FocusRequester() }
  val lyricStyleFocus = remember { FocusRequester() }
  val mvFocus = remember { FocusRequester() }
  val queueFocus = remember { FocusRequester() }
  // 播放页盖在主界面上，主界面的控件仍在下面参与焦点查找。交给系统按位置找的话，会找到被盖住的
  // 控件（比如推荐页迷你播放条的上一曲，#24），所以控制栏每个方向都写死。
  // 音质标签只在成功播放过后才有（第一首就失败时没有），两侧的跳转按有无标签切换。
  val hasQuality = state.quality != null

  // 向下拦住（控制栏在最底部），向上统一回进度条。
  Box(
    modifier = Modifier.fillMaxWidth().focusProperties {
      down = FocusRequester.Cancel
      if (progressFocusRequester != null) up = progressFocusRequester
    },
  ) {
    Row(
      modifier = Modifier.align(Alignment.CenterStart),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      IconPill(
        Icons.Filled.Tune,
        onClick = onTuneClick,
        focusRequester = tuneFocus,
        modifier = Modifier.focusProperties {
          left = FocusRequester.Cancel
          right = if (hasQuality) qualityFocus else repeatFocus
        },
      )
      val displayed = com.walkman.tv.playback.displayQuality(state.quality, audioSpec)
      displayed?.let { q ->
        TvPill(
          onClick = onQualityClick,
          selected = true,
          focusRequester = qualityFocus,
          modifier = Modifier.focusProperties {
            left = tuneFocus
            right = repeatFocus
          },
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        ) {
          Text(q.badgeLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        audioSpec?.let { spec ->
          Text(
            spec.displayText,
            color = AppColors.TextMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
          )
        }
      }
    }
    Row(
      modifier = Modifier.align(Alignment.Center),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      val repeatIcon = when {
        state.shuffle -> Icons.Filled.Shuffle
        state.repeatMode == RepeatMode.ONE -> Icons.Filled.RepeatOne
        else -> Icons.Filled.Repeat
      }
      IconPill(
        repeatIcon,
        active = true,
        focusRequester = repeatFocus,
        onClick = onCycleRepeat,
        modifier = Modifier.focusProperties {
          left = if (hasQuality) qualityFocus else tuneFocus
          right = prevFocus
        },
      )
      IconPill(
        Icons.Filled.SkipPrevious,
        focusRequester = prevFocus,
        onClick = onPrev,
        modifier = Modifier.focusProperties {
          left = repeatFocus
          right = playFocus
        },
      )
      IconPill(
        if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
        large = true,
        focusRequester = playFocus,
        onClick = onTogglePlay,
        modifier = Modifier.focusProperties {
          left = prevFocus
          right = nextFocus
        },
      )
      IconPill(
        Icons.Filled.SkipNext,
        focusRequester = nextFocus,
        onClick = onNext,
        modifier = Modifier.focusProperties {
          left = playFocus
          right = faveFocus
        },
      )
      IconPill(
        if (faved) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
        active = faved,
        focusRequester = faveFocus,
        onClick = onToggleFav,
        modifier = Modifier.focusProperties {
          left = nextFocus
          right = lyricStyleFocus
        },
      )
    }
    Row(
      modifier = Modifier.align(Alignment.CenterEnd),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      TvPill(
        onClick = onLyricStyleClick,
        focusRequester = lyricStyleFocus,
        modifier = Modifier.focusProperties {
          left = faveFocus
          right = mvFocus
        },
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 8.dp),
      ) {
        Text("歌词样式", fontSize = 12.sp, fontWeight = FontWeight.Bold)
      }
      TvPill(
        onClick = onMv,
        focusRequester = mvFocus,
        modifier = Modifier.focusProperties {
          left = lyricStyleFocus
          right = queueFocus
        },
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 8.dp),
      ) {
        Text("MV", fontSize = 12.sp, fontWeight = FontWeight.Bold)
      }
      IconPill(
        Icons.AutoMirrored.Filled.QueueMusic,
        focusRequester = queueFocus,
        onClick = onShowQueue,
        modifier = Modifier.focusProperties {
          left = mvFocus
          right = FocusRequester.Cancel
        },
      )
    }
  }
}

private const val AUTO_HIDE_MS = 5_000L
/** 控件隐藏时用来唤出控件的键：方向键 + 确认键。 */
private val WAKE_KEYS = setOf(
  android.view.KeyEvent.KEYCODE_DPAD_UP,
  android.view.KeyEvent.KEYCODE_DPAD_DOWN,
  android.view.KeyEvent.KEYCODE_DPAD_LEFT,
  android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
  android.view.KeyEvent.KEYCODE_DPAD_CENTER,
  android.view.KeyEvent.KEYCODE_ENTER,
  android.view.KeyEvent.KEYCODE_NUMPAD_ENTER,
)
private const val SCRUB_TAP_MS = 220L
private const val SCRUB_TAP_STEP_MS = 5_000L
private const val SCRUB_BASE_PER_SEC = 6_000f
private const val SCRUB_MAX_PER_SEC = 60_000f
private const val SCRUB_ACCEL_PER_SEC2 = 40_000f
private const val SCRUB_RELEASE_TIMEOUT_MS = 1_000L

@Composable
private fun LiveProgressBar(
  onSeek: (Long) -> Unit,
  onInteract: () -> Unit = {},
  focusRequester: FocusRequester,
  downFocusRequester: FocusRequester,
) {
  val controller = appContainer.playbackController
  val timing by remember {
    controller.state.map { it.positionMs to it.durationMs }.distinctUntilChanged()
  }.collectAsState(initial = controller.state.value.let { it.positionMs to it.durationMs })
  ProgressBar(
    positionMs = timing.first,
    durationMs = timing.second,
    onSeek = onSeek,
    onInteract = onInteract,
    focusRequester = focusRequester,
    downFocusRequester = downFocusRequester,
  )
}

@Composable
private fun LiveLyricPane(
  lyrics: List<com.walkman.tv.playback.LyricLine>,
  lyricSize: com.walkman.tv.data.store.LyricSize,
  lyricStyle: com.walkman.tv.data.store.LyricStyle,
  isPlaying: Boolean,
  showTranslation: Boolean,
  accentColor: Color = AppColors.AccentGreen,
  brightColor: Color = AppColors.LyricActive,
  modifier: Modifier = Modifier,
) {
  val controller = appContainer.playbackController
  val positionMs by remember {
    controller.state.map { it.positionMs }.distinctUntilChanged()
  }.collectAsState(initial = controller.state.value.positionMs)
  LyricPane(
    lyrics = lyrics,
    positionMs = positionMs,
    lyricSize = lyricSize,
    lyricStyle = lyricStyle,
    isPlaying = isPlaying,
    showTranslation = showTranslation,
    accentColor = accentColor,
    brightColor = brightColor,
    modifier = modifier,
  )
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun ProgressBar(
  positionMs: Long,
  durationMs: Long,
  onSeek: (Long) -> Unit,
  onInteract: () -> Unit = {},
  focusRequester: FocusRequester,
  downFocusRequester: FocusRequester,
) {
  var focused by remember { mutableStateOf(false) }
  var scrubDir by remember { mutableStateOf(0) }
  var previewMs by remember { mutableStateOf(0L) }
  var scrubStartPos by remember { mutableStateOf(0L) }
  var scrubStartAt by remember { mutableStateOf(0L) }
  var lastKeyAt by remember { mutableStateOf(0L) }
  var touchScrubbing by remember { mutableStateOf(false) }
  var touchPreviewMs by remember { mutableStateOf(0L) }
  var barWidthPx by remember { mutableStateOf(0) }

  fun commit() {
    if (scrubDir == 0) return
    val held = android.os.SystemClock.uptimeMillis() - scrubStartAt
    val target = if (held <= SCRUB_TAP_MS) {
      (scrubStartPos + scrubDir * SCRUB_TAP_STEP_MS).coerceIn(0L, durationMs)
    } else {
      previewMs.coerceIn(0L, durationMs)
    }
    onSeek(target)
    scrubDir = 0
  }

  LaunchedEffect(scrubDir) {
    if (scrubDir == 0) return@LaunchedEffect
    var lastT = android.os.SystemClock.uptimeMillis()
    while (scrubDir != 0) {
      withFrameNanos { }
      val now = android.os.SystemClock.uptimeMillis()
      val dt = (now - lastT).coerceAtLeast(0L)
      lastT = now
      val heldSec = (now - scrubStartAt) / 1000f
      val speed = (SCRUB_BASE_PER_SEC + SCRUB_ACCEL_PER_SEC2 * heldSec).coerceAtMost(SCRUB_MAX_PER_SEC)
      previewMs = (previewMs + scrubDir * speed * (dt / 1000f)).toLong().coerceIn(0L, durationMs)
      if (now - lastKeyAt > SCRUB_RELEASE_TIMEOUT_MS) commit()
    }
  }

  val isScrubbing = touchScrubbing || scrubDir != 0
  val activeVisual = focused || touchScrubbing
  val shownMs = when {
    touchScrubbing -> touchPreviewMs
    scrubDir != 0 -> previewMs
    else -> positionMs
  }
  val fraction = if (durationMs > 0) (shownMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
  val density = androidx.compose.ui.platform.LocalDensity.current
  val thumbHalfPx = with(density) { 7.dp.roundToPx() }

  Column(
    modifier = Modifier
      .fillMaxWidth()
      // 播放页是盖在主界面上的浮层，进度条上方没有可聚焦控件；不拦住的话再按上键焦点会
      // 穿到被盖住的顶部导航，之后怎么按都回不来。
      .focusRequester(focusRequester)
      .focusProperties {
        up = FocusRequester.Cancel
        down = downFocusRequester
      }
      .onFocusChanged { fs ->
        focused = fs.isFocused
        if (!fs.isFocused && scrubDir != 0) commit()
      }
      .onPreviewKeyEvent { evt ->
        if (durationMs <= 0) return@onPreviewKeyEvent false
        val dir = when (evt.key) {
          Key.DirectionLeft -> -1
          Key.DirectionRight -> 1
          else -> return@onPreviewKeyEvent false
        }
        when (evt.type) {
          KeyEventType.KeyDown -> {
            lastKeyAt = android.os.SystemClock.uptimeMillis()
            if (scrubDir == 0) {
              scrubStartPos = positionMs
              previewMs = positionMs
              scrubStartAt = lastKeyAt
            }
            scrubDir = dir
            true
          }
          KeyEventType.KeyUp -> {
            commit(); true
          }
          else -> false
        }
      }
      .focusable(),
  ) {
    // Generous vertical touch target (28dp) so fingers / air-mouse can easily tap or drag the bar.
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(28.dp)
        .onSizeChanged { barWidthPx = it.width }
        .pointerInput(durationMs) {
          if (durationMs <= 0L) return@pointerInput
          awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            onInteract()
            fun xToMs(x: Float): Long {
              val w = barWidthPx.coerceAtLeast(1).toFloat()
              val ratio = (x / w).coerceIn(0f, 1f)
              return (ratio * durationMs).toLong().coerceIn(0L, durationMs)
            }
            var latestMs = xToMs(down.position.x)
            touchScrubbing = true
            touchPreviewMs = latestMs
            var committed = false
            while (true) {
              val event = awaitPointerEvent()
              val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
              if (!change.pressed) {
                change.consume()
                onSeek(latestMs)
                onInteract()
                committed = true
                break
              }
              latestMs = xToMs(change.position.x)
              touchPreviewMs = latestMs
              change.consume()
              onInteract()
            }
            if (!committed) {
              touchScrubbing = false
            } else {
              touchScrubbing = false
            }
          }
        },
      contentAlignment = Alignment.CenterStart,
    ) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(if (activeVisual) 6.dp else 3.dp)
          .clip(RoundedCornerShape(3.dp))
          .background(if (activeVisual) AppColors.Card.copy(alpha = 0.9f) else AppColors.Card),
      ) {
        Box(
          modifier = Modifier
            .fillMaxWidth(fraction)
            .fillMaxHeight()
            .background(AppColors.AccentGreen),
        )
      }
      if (activeVisual && barWidthPx > 0) {
        val thumbX = ((barWidthPx * fraction).toInt() - thumbHalfPx)
          .coerceIn(0, (barWidthPx - thumbHalfPx * 2).coerceAtLeast(0))
        Box(
          modifier = Modifier
            .offset { IntOffset(thumbX, 0) }
            .size(14.dp)
            .clip(CircleShape)
            .background(Color.White),
        )
      }
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      Text(
        fmt(shownMs),
        color = if (activeVisual || isScrubbing) AppColors.AccentGreen else AppColors.TextMuted,
        fontSize = 11.sp,
        fontWeight = if (activeVisual || isScrubbing) FontWeight.Bold else FontWeight.Normal,
      )
      Text(fmt(durationMs), color = AppColors.TextMuted, fontSize = 11.sp)
    }
  }
}

@Composable
private fun LyricPane(
  lyrics: List<com.walkman.tv.playback.LyricLine>,
  positionMs: Long,
  lyricSize: com.walkman.tv.data.store.LyricSize,
  lyricStyle: com.walkman.tv.data.store.LyricStyle,
  isPlaying: Boolean,
  showTranslation: Boolean,
  accentColor: Color = AppColors.AccentGreen,
  brightColor: Color = AppColors.LyricActive,
  modifier: Modifier = Modifier,
) {
  if (lyrics.isEmpty()) {
    Box(modifier, contentAlignment = Alignment.Center) { Text("暂无歌词", color = AppColors.TextMuted) }
    return
  }
  if (lyricStyle != com.walkman.tv.data.store.LyricStyle.CLASSIC) {
    AppleLyricPane(
      lyrics = lyrics,
      fallbackPositionMs = positionMs,
      lyricSize = lyricSize,
      lyricStyle = lyricStyle,
      isPlaying = isPlaying,
      showTranslation = showTranslation,
      accentColor = accentColor,
      brightColor = brightColor,
      modifier = modifier,
    )
    return
  }
  val active = LyricParser.activeIndex(positionMs / 1000.0, lyrics)
  val listState = rememberLazyListState()
  LaunchedEffect(active) {
    if (active >= 0) runCatching { listState.animateScrollToItem(active, scrollOffset = -160) }
  }
  LazyColumn(
    state = listState,
    modifier = modifier,
    verticalArrangement = Arrangement.spacedBy(14.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 80.dp),
  ) {
    itemsIndexed(lyrics) { i, line ->
      val isActive = i == active
      val distance = if (active >= 0) abs(i - active) else 0
      val a = if (isActive) 1f else (1f - distance * 0.22f).coerceAtLeast(0.18f)
      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
          line.text,
          color = if (isActive) brightColor else AppColors.TextSecondary,
          fontSize = if (isActive) lyricSize.activeSp.sp else lyricSize.inactiveSp.sp,
          // 显式行高：默认行高跟不上大字号，长歌词换行时上下两行会重叠（#21）。
          lineHeight = ((if (isActive) lyricSize.activeSp else lyricSize.inactiveSp) * 1.3f).sp,
          fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
          textAlign = TextAlign.Center,
          modifier = Modifier.alpha(a),
        )
        line.translation?.takeIf { showTranslation }?.let {
          Text(
            it,
            color = if (isActive) brightColor.copy(alpha = 0.7f) else AppColors.TextMuted,
            fontSize = lyricSize.translationSp.sp,
            lineHeight = (lyricSize.translationSp * 1.3f).sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.alpha(a),
          )
        }
      }
    }
  }
}

/**
 * Shared 60fps smooth lyric pane optimised for Android TV supporting AMLL + 5 Folia-inspired styles:
 * - APPLE (类苹果): left-aligned bold white typography, GPU spring scale, soft edge fade
 * - FOLIA (流光): centered editorial layout, luminous bloom glow, wide feather sweep, active-line translation
 * - FUME (浮名): wide letter-spacing poetic mist flow with gentle slow fade
 * - TILT (倾诉): subtle kinetic tilt on inactive lines straightening smoothly into focus
 * - PARTITA (云阶): staggered poetic stair-step indentation with luminous sweep
 * - PENDOLO (时计): minimalist editorial clock-tick layout with active timestamp & hairline divider
 */
@Composable
private fun AppleLyricPane(
  lyrics: List<com.walkman.tv.playback.LyricLine>,
  fallbackPositionMs: Long,
  lyricSize: com.walkman.tv.data.store.LyricSize,
  lyricStyle: com.walkman.tv.data.store.LyricStyle,
  isPlaying: Boolean,
  showTranslation: Boolean,
  accentColor: Color,
  brightColor: Color,
  modifier: Modifier = Modifier,
) {
  val controller = appContainer.playbackController
  val livePositionMs = remember { androidx.compose.runtime.mutableLongStateOf(fallbackPositionMs) }
  // Sync on manual seek while paused (without resetting every 1s tick while playing).
  LaunchedEffect(fallbackPositionMs, isPlaying) {
    if (!isPlaying || abs(fallbackPositionMs - livePositionMs.longValue) > 1500L) {
      livePositionMs.longValue = fallbackPositionMs
    }
  }
  LaunchedEffect(isPlaying, lyrics) {
    if (!isPlaying) {
      livePositionMs.longValue = controller.player.currentPosition.coerceAtLeast(0L)
      return@LaunchedEffect
    }
    while (true) {
      withFrameNanos {
        livePositionMs.longValue = controller.player.currentPosition.coerceAtLeast(0L)
      }
    }
  }

  val active by remember(lyrics) {
    androidx.compose.runtime.derivedStateOf {
      LyricParser.activeIndex(livePositionMs.longValue / 1000.0, lyrics)
    }
  }
  val listState = rememberLazyListState()
  LaunchedEffect(active) {
    if (active >= 0) {
      runCatching { listState.animateScrollToItem(active, scrollOffset = -110) }
    }
  }

  val edgeFadeBrush = remember {
    Brush.verticalGradient(
      0f to Color.Transparent,
      0.14f to Color.Black,
      0.84f to Color.Black,
      1f to Color.Transparent,
    )
  }

  LazyColumn(
    state = listState,
    modifier = modifier
      .graphicsLayer(compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen)
      .drawWithContent {
        drawContent()
        drawRect(brush = edgeFadeBrush, blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
      },
    verticalArrangement = Arrangement.spacedBy(18.dp),
    horizontalAlignment = Alignment.Start,
    contentPadding = androidx.compose.foundation.layout.PaddingValues(
      top = 64.dp,
      bottom = 140.dp,
      start = 4.dp,
      end = 16.dp,
    ),
  ) {
    if (active < 0 && lyrics.firstOrNull()?.time?.let { it > 1.5 } == true) {
      item(key = "amll-intro-dots") {
        AppleInterludeDots(
          isPlaying = isPlaying,
          dotColor = Color.White,
          modifier = Modifier.padding(vertical = 8.dp),
        )
      }
    }
    itemsIndexed(lyrics, key = { idx, line -> "${line.id}-$idx" }) { i, line ->
      val nextTime = lyrics.getOrNull(i + 1)?.time
      val lineDuration = if (nextTime != null && line.time >= 0.0 && nextTime > line.time) {
        (nextTime - line.time).coerceIn(1.2, 8.0)
      } else {
        4.0
      }
      AppleLyricRow(
        line = line,
        index = i,
        activeIndex = active,
        lineDurationSec = lineDuration,
        positionProvider = { livePositionMs.longValue },
        isPlaying = isPlaying,
        lyricSize = lyricSize,
        showTranslation = showTranslation,
      )
    }
  }
}

@Composable
private fun AppleLyricRow(
  line: com.walkman.tv.playback.LyricLine,
  index: Int,
  activeIndex: Int,
  lineDurationSec: Double,
  positionProvider: () -> Long,
  isPlaying: Boolean,
  lyricSize: com.walkman.tv.data.store.LyricSize,
  showTranslation: Boolean,
) {
  val isActive = index == activeIndex

  // Keep fontSize constant across active/inactive and drive the size transition purely via GPU
  // scale so switching lines never causes a sudden layout pop or text re-wrap jitter.
  val targetScale = if (isActive) 1.0f else 0.78f
  val targetAlpha = when {
    isActive -> 1f
    activeIndex < 0 -> (0.52f - index * 0.10f).coerceAtLeast(0.16f)
    index < activeIndex -> (0.28f - (activeIndex - index - 1) * 0.07f).coerceAtLeast(0.13f)
    else -> (0.56f - (index - activeIndex - 1) * 0.11f).coerceAtLeast(0.16f)
  }
  val scale by androidx.compose.animation.core.animateFloatAsState(
    targetValue = targetScale,
    animationSpec = androidx.compose.animation.core.spring(
      dampingRatio = 0.78f,
      stiffness = androidx.compose.animation.core.Spring.StiffnessLow,
    ),
    label = "lyric-scale",
  )
  val rowAlpha by androidx.compose.animation.core.animateFloatAsState(
    targetValue = targetAlpha,
    animationSpec = tween(durationMillis = 360),
    label = "lyric-alpha",
  )

  if (line.text.isBlank()) {
    if (isActive) {
      AppleInterludeDots(
        isPlaying = isPlaying,
        dotColor = Color.White,
        modifier = Modifier.padding(vertical = 8.dp),
      )
    }
    return
  }

  val baseSp = lyricSize.activeSp + 4
  var textLayout by remember(line.text) { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }

  Column(
    horizontalAlignment = Alignment.Start,
    modifier = Modifier
      .fillMaxWidth()
      .graphicsLayer {
        scaleX = scale
        scaleY = scale
        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
        alpha = rowAlpha
      },
  ) {
    val sweepModifier = if (isActive && line.time >= 0.0) {
      Modifier
        .graphicsLayer(compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen)
        .drawWithContent {
          drawContent()
          val layout = textLayout ?: return@drawWithContent
          val posSec = positionProvider() / 1000.0
          val progress = ((posSec - line.time) / lineDurationSec).coerceIn(0.0, 1.0).toFloat()
          val featherPx = 44.dp.toPx()
          var totalWidth = 0f
          for (l in 0 until layout.lineCount) {
            totalWidth += (layout.getLineRight(l) - layout.getLineLeft(l)).coerceAtLeast(1f)
          }
          val sweptPx = progress * (totalWidth + featherPx)
          val unsungMask = Color.White.copy(alpha = 0.36f)
          var accWidth = 0f
          for (l in 0 until layout.lineCount) {
            val left = layout.getLineLeft(l)
            val right = layout.getLineRight(l)
            val top = layout.getLineTop(l)
            val bottom = layout.getLineBottom(l)
            val lineW = (right - left).coerceAtLeast(1f)
            val lineSwept = sweptPx - accWidth
            val rectTopLeft = androidx.compose.ui.geometry.Offset(left, top)
            val rectSize = androidx.compose.ui.geometry.Size(lineW, (bottom - top).coerceAtLeast(1f))
            when {
              lineSwept <= 0f -> drawRect(
                color = unsungMask,
                topLeft = rectTopLeft,
                size = rectSize,
                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
              )
              lineSwept - featherPx >= lineW -> {
                // Fully sung line — keep original alpha = 1f.
              }
              else -> drawRect(
                brush = Brush.horizontalGradient(
                  colors = listOf(Color.White, unsungMask),
                  startX = left + lineSwept - featherPx,
                  endX = left + lineSwept,
                ),
                topLeft = rectTopLeft,
                size = rectSize,
                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
              )
            }
            accWidth += lineW
          }
        }
    } else {
      Modifier
    }

    Text(
      text = line.text,
      color = Color.White,
      fontSize = baseSp.sp,
      lineHeight = (baseSp * 1.28f).sp,
      fontWeight = FontWeight.Bold,
      textAlign = TextAlign.Start,
      onTextLayout = { textLayout = it },
      modifier = sweepModifier,
    )
    line.translation?.takeIf { showTranslation && it.isNotBlank() }?.let { trans ->
      Spacer(Modifier.height(4.dp))
      Text(
        text = trans,
        color = Color.White.copy(alpha = 0.72f),
        fontSize = (lyricSize.translationSp + 2).sp,
        lineHeight = ((lyricSize.translationSp + 2) * 1.3f).sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Start,
      )
    }
  }
}

@Composable
private fun AppleInterludeDots(
  isPlaying: Boolean,
  dotColor: Color = Color.White,
  modifier: Modifier = Modifier,
) {
  val phase = if (isPlaying) {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "amll-dots")
    transition.animateFloat(
      initialValue = 0f,
      targetValue = 3f,
      animationSpec = androidx.compose.animation.core.infiniteRepeatable(
        animation = tween(durationMillis = 1500, easing = LinearEasing),
        repeatMode = androidx.compose.animation.core.RepeatMode.Restart,
      ),
      label = "amll-dots-phase",
    ).value
  } else {
    0.5f
  }
  Row(
    modifier = modifier,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    for (i in 0 until 3) {
      val dist = abs(phase - i).coerceAtMost(1.5f)
      val a = (1f - dist * 0.45f).coerceIn(0.28f, 0.95f)
      val s = (1.15f - dist * 0.2f).coerceIn(0.85f, 1.15f)
      Box(
        modifier = Modifier
          .size(10.dp)
          .graphicsLayer {
            scaleX = s
            scaleY = s
            alpha = a
          }
          .clip(androidx.compose.foundation.shape.CircleShape)
          .background(dotColor),
      )
    }
  }
}

@Composable
private fun IconPill(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  active: Boolean = false,
  large: Boolean = false,
  focusRequester: FocusRequester? = null,
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
) {
  TvPill(
    onClick = onClick,
    modifier = modifier,
    shape = androidx.compose.foundation.shape.CircleShape,
    contentPadding = androidx.compose.foundation.layout.PaddingValues(if (large) 14.dp else 10.dp),
    selected = active,
    focusRequester = focusRequester,
  ) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(if (large) 30.dp else 22.dp))
  }
}

private fun fmt(ms: Long): String {
  val s = (ms / 1000).toInt()
  return "%02d:%02d".format(s / 60, s % 60)
}

private suspend fun tryRequestFocus(target: FocusRequester) {
  repeat(5) {
    kotlinx.coroutines.delay(50)
    if (runCatching { target.requestFocus() }.isSuccess) return
  }
}

@Composable
private fun MvQueueDrawer(
  visible: Boolean,
  queue: List<Track>,
  queueTitle: String?,
  currentIndex: Int,
  onSelect: (Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  val listState = rememberLazyListState()
  val firstFocus = remember { FocusRequester() }

  LaunchedEffect(visible) {
    if (visible && queue.isNotEmpty()) {
      val target = currentIndex.coerceIn(0, queue.size - 1)
      runCatching { listState.scrollToItem(target) }
      delay(80)
      runCatching { firstFocus.requestFocus() }
    }
  }

  AnimatedVisibility(
    visible = visible,
    enter = slideInHorizontally(initialOffsetX = { it }),
    exit = slideOutHorizontally(targetOffsetX = { it }),
    modifier = modifier,
  ) {
    Box(modifier = Modifier.fillMaxHeight().width(360.dp).background(AppColors.BgPanel.copy(alpha = 0.95f))) {
      Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        val headerTitle = queueTitle?.takeIf { it.isNotBlank() } ?: "播放队列"
        Text(
          "$headerTitle (${queue.size})",
          color = AppColors.TextPrimary,
          fontSize = 16.sp,
          fontWeight = FontWeight.Bold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(10.dp))
        val rowKeys = remember(queue) { com.walkman.tv.ui.components.uniqueKeys(queue.map { it.id }) }
        LazyColumn(
          state = listState,
          verticalArrangement = Arrangement.spacedBy(6.dp),
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 4.dp),
          modifier = Modifier.fillMaxSize(),
        ) {
          itemsIndexed(queue, key = { i, _ -> rowKeys[i] }) { idx, track ->
            val isCurrent = idx == currentIndex
            QueueRow(
              track = track,
              index = idx,
              isCurrent = isCurrent,
              modifier = if (isCurrent) Modifier.focusRequester(firstFocus) else Modifier,
              onClick = { onSelect(idx) },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun QueueRow(
  track: Track,
  index: Int,
  isCurrent: Boolean,
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
) {
  TvFocusable(onClick = onClick, modifier = modifier.fillMaxWidth(), focusedScale = 1.015f) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        modifier = Modifier.width(22.dp),
        contentAlignment = Alignment.Center,
      ) {
        if (isCurrent) {
          com.walkman.tv.ui.components.MiniWaveform(
            modifier = Modifier.size(width = 18.dp, height = 14.dp),
          )
        } else {
          Text(
            "${index + 1}",
            color = AppColors.TextMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
          )
        }
      }
      Spacer(Modifier.width(8.dp))
      Column(modifier = Modifier.weight(1f)) {
        Text(
          track.name,
          color = if (isCurrent) AppColors.AccentGreen else AppColors.TextPrimary,
          fontSize = 13.sp,
          fontWeight = FontWeight.SemiBold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          track.singer,
          color = AppColors.TextMuted,
          fontSize = 11.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun PlayerWaveform(
  isPlaying: Boolean,
  accentColor: Color = AppColors.AccentGreen,
  modifier: Modifier = Modifier,
) {
  val levelState = appContainer.playbackController.audioLevel.collectAsState()
  com.walkman.tv.ui.components.Waveform(
    isPlaying = isPlaying,
    modifier = modifier,
    accentColor = accentColor,
    levelProvider = { levelState.value },
  )
}

// ============== Cover backdrop =================================================================

@Composable
private fun CoverBackdrop(
  picURL: String?,
  orbPrimary: Color = Color.Transparent,
  orbSecondary: Color = Color.Transparent,
) {
  Box(modifier = Modifier.fillMaxSize()) {
    if (!picURL.isNullOrBlank()) {
      val context = androidx.compose.ui.platform.LocalContext.current
      val request = remember(picURL, context) {
        coil.request.ImageRequest.Builder(context)
          .data(picURL)
          // For a heavily blurred full-screen backdrop, blurring a 160x160 decode and scaling
          // up looks identically smooth while cutting RenderScript CPU & bitmap RAM ~40x.
          .size(160, 160)
          .transformations(com.walkman.tv.ui.components.BlurTransformation(context, radius = 20f, sampling = 1f))
          .crossfade(400)
          .build()
      }
      val scrimBrush = remember {
        Brush.verticalGradient(
          0f to Color.Black.copy(alpha = 0.78f),
          0.28f to Color.Black.copy(alpha = 0.55f),
          0.72f to Color.Black.copy(alpha = 0.55f),
          1f to Color.Black.copy(alpha = 0.85f),
        )
      }
      coil.compose.AsyncImage(
        model = request,
        contentDescription = null,
        modifier = Modifier.fillMaxSize(),
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
      )
      Box(modifier = Modifier.fillMaxSize().background(scrimBrush))
    } else {
      val fallbackBrush = remember {
        Brush.verticalGradient(listOf(AppColors.BgPanel, AppColors.BgDeep))
      }
      Box(modifier = Modifier.fillMaxSize().background(fallbackBrush))
    }

    // Lightweight hardware-accelerated AI ambient aurora overlay (2 radial gradients, 0 WebGL).
    if (orbPrimary.alpha > 0.01f || orbSecondary.alpha > 0.01f) {
      androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (orbPrimary.alpha > 0.01f) {
          drawRect(
            brush = Brush.radialGradient(
              colors = listOf(orbPrimary.copy(alpha = 0.34f), Color.Transparent),
              center = androidx.compose.ui.geometry.Offset(w * 0.22f, h * 0.28f),
              radius = w * 0.60f,
            ),
          )
        }
        if (orbSecondary.alpha > 0.01f) {
          drawRect(
            brush = Brush.radialGradient(
              colors = listOf(orbSecondary.copy(alpha = 0.32f), Color.Transparent),
              center = androidx.compose.ui.geometry.Offset(w * 0.78f, h * 0.72f),
              radius = w * 0.62f,
            ),
          )
        }
      }
    }
  }
}
