package com.jixiexiaoge.drivingassist.tripcenter

import android.content.Context
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import androidx.compose.ui.zIndex
import com.jixiexiaoge.drivingassist.R
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.jixiexiaoge.drivingassist.ui.utils.localized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/** 倍速循环档位：点按依次切换，长按直接回 1.0x。 */
private val SPEED_STEPS = listOf(1f, 1.5f, 2f, 0.5f)

/** `1x` / `1.5x` —— 整数值不带 `.0`，单行工具栏里每个字符都要省。 */
private fun formatSpeed(speed: Float): String =
    if (speed == speed.toInt().toFloat()) "${speed.toInt()}x" else "${speed}x"

/**
 * 分段视频播放（2026-11-27，Media3）。
 *
 * ## 三个刻意的取舍
 *
 * 1. **本地文件优先于在线流**：断网时要能看已下载的，这是"离线可看"的唯一实现方式；
 * 2. **播放位置存本地 manifest**，不读车端 `/read-state` —— 那个只有"最近分段"、没有秒数；
 * 3. **裸 TS 可能放不出来**：车端 `?download=1` 拿到的若是 TS，Media3 支持有限。
 *    放不出来时给"已保存原始文件"的提示，**不弹崩溃**，也不假装能播。
 */
@Composable
// setShowNextButton / setShowPreviousButton 标了 @UnstableApi（lint 会当 Error，
// 导致 gradlew lint 直接失败）。这里只是隐藏两个按钮，行为稳定，显式 opt-in 即可。
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun TripVideoPlayer(
    client: TripCenterClient?,
    archive: TripArchiveStore,
    deviceId: String,
    route: TripRoute,
    segment: TripSegment,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** 是否还有上一段/下一段（决定导航按钮显不显示） */
    hasPrev: Boolean = false,
    hasNext: Boolean = false,
    /** 从事件一键跳入时指定的段内起点（毫秒）；优先于本地续播位置 */
    initialSeekMs: Long? = null,
    onPrev: () -> Unit = {},
    onNext: () -> Unit = {},
) {
    val context = LocalContext.current
    val localFile: File? = remember(segment.segmentId) {
        archive.videoFile(deviceId, route.routeId, segment.segmentId)
    }
    var speed by remember { mutableFloatStateOf(1f) }
    var failure by remember { mutableStateOf<String?>(null) }
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    // 缓冲态：车端首次播放某段要实时转封装（1~3 秒），没有提示会被当成卡死
    var buffering by remember(segment.segmentId) { mutableStateOf(true) }
    var autoAdvance by remember { mutableStateOf(true) }
    // 连播回调用最新值：避免段落切换时闭包捕获到旧的 segments 列表
    val latestNext = rememberUpdatedState(onNext)

    /*
     * 四角回放 HUD（2026-11-29）。
     *
     * 数据来源两级：先看本地旁路缓存（离线看视频时也有 HUD），没有再去车端拉 qlog。
     * `hudEnabled` 可关：有些场景（比如就想看纯画面）不该被叠层干扰。
     */
    var hudEnabled by rememberSaveable { mutableStateOf(true) }
    var hudTrack by remember(segment.segmentId) { mutableStateOf<TripHudTrack?>(null) }
    var hudLoading by remember(segment.segmentId) { mutableStateOf(false) }
    var hudSample by remember(segment.segmentId) { mutableStateOf<TripHudSample?>(null) }
    var controllerVisible by remember { mutableStateOf(true) }

    /*
     * 留住 PlayerView 引用（2026-11-29）。
     *
     * Media3 的约束是：**先解绑再 release**。以前 `onDispose` 直接 `instance.release()`，
     * 而 PlayerView 还挂着这个已释放的播放器，等下一帧重组 `update` 才改 —— 中间那一帧
     * 若触发 Surface/状态回调就是崩溃。拿到引用后可以在释放前主动解绑。
     */
    var playerViewRef by remember { mutableStateOf<PlayerView?>(null) }

    // 1) 先本地、再车端；不阻塞起播（在独立协程里跑，播放器照常开始）
    LaunchedEffect(deviceId, route.routeId, segment.segmentId, client) {
        hudTrack = null
        hudSample = null
        val cached = withContext(Dispatchers.IO) {
            archive.readHudTrack(deviceId, route.routeId, segment.segmentId)
        }
        if (cached != null && cached.samples.isNotEmpty()) {
            Log.w(
                "TripHudDiag",
                "命中本地HUD缓存: seg=${segment.segmentId} samples=${cached.samples.size} " +
                    "range=${cached.samples.first().timeMs}..${cached.samples.last().timeMs}ms",
            )
            hudTrack = cached
            return@LaunchedEffect
        }
        if (client == null) return@LaunchedEffect
        hudLoading = true
        /*
         * try/finally 不能省（2026-11-29）：协程被取消（切段/离开页面）时
         * `getOrNull()` 之后的赋值不会执行，`hudLoading` 会停 true，
         * 同一 segmentId 下界面就永远显示 "HUD…"。
         */
        val fetched = try {
            client.fetchHudTrack(
                segmentId = segment.segmentId,
                expectedSegmentIndex = segment.index?.takeIf { it >= 0 },
            ).getOrNull()
        } finally {
            hudLoading = false
        }
        if (fetched != null && fetched.samples.isNotEmpty()) {
            Log.i(
                "TripVideoPlayer",
                "HUD 已就绪: seg=${segment.segmentId} samples=${fetched.samples.size} " +
                    "range=${fetched.samples.first().timeMs}..${fetched.samples.last().timeMs}ms",
            )
            hudTrack = fetched
            // 这段已离线保存 → 顺手补齐旁路缓存，下次断网也有 HUD
            if (localFile != null) {
                withContext(Dispatchers.IO) {
                    runCatching { archive.saveHudTrack(deviceId, route.routeId, segment.segmentId, fetched) }
                }
            }
        }
    }

    // 2) 拖动进度条立即对齐（否则拖完要等下一拍 80ms 才发现变了）
    DisposableEffect(player, hudTrack, hudEnabled) {
        val track = hudTrack
        val instance = player
        if (!hudEnabled || track == null || instance == null) {
            hudSample = null
            return@DisposableEffect onDispose { }
        }
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                hudSample = track.sampleAt(newPosition.positionMs)
            }
        }
        instance.addListener(listener)
        onDispose { instance.removeListener(listener) }
    }

    // 3) 播放中按 80ms 节拍取样本（视频 20fps = 50ms/帧，80ms 足够跟手且不浪费重组）
    LaunchedEffect(player, hudTrack, hudEnabled) {
        val track = hudTrack
        val instance = player
        if (!hudEnabled || track == null || instance == null) {
            hudSample = null
            return@LaunchedEffect
        }
        while (isActive) {
            hudSample = track.sampleAt(instance.currentPosition)
            delay(80L)
        }
    }

    // 播放器随组合生灭：不 remember 到跨页面，避免离开后还占着解码器
    DisposableEffect(segment.segmentId, localFile?.absolutePath, initialSeekMs) {
        val instance = ExoPlayer.Builder(context).build()
        player = instance
        buffering = true
        val source = localFile?.let { MediaItem.fromUri(android.net.Uri.fromFile(it)) }
            ?: client?.videoUrl(segment.segmentId)?.let { MediaItem.fromUri(it) }
        if (source == null) {
            failure = localized("没有可播放的地址（未连接车机且未下载）", "Nothing to play")
            buffering = false
        } else {
            instance.setMediaItem(source)
            /*
             * 入点优先级：事件一键跳入 > 本地续播。
             * 续播要防"上次停在片尾"：只剩最后 2 秒的位置没有续播价值，
             * 否则用户点进来看到的是已经结束的黑屏。
             */
            val savedMs = archive.position(deviceId, route.routeId, segment.segmentId)
            val durationMs = segment.durationMs?.takeIf { it > 0 } ?: 60_000L
            val resumeFloor = 1_500L
            val resumeCeil = (durationMs - 2_000L).coerceAtLeast(resumeFloor + 1)
            val targetSeek = initialSeekMs?.coerceAtLeast(0L)
                ?: savedMs.takeIf { it in resumeFloor..resumeCeil }
            if (targetSeek != null && targetSeek > 0) instance.seekTo(targetSeek)
            instance.prepare()
            instance.playWhenReady = true
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
                // 连播：本段播完自动进下一段（先把进度归零，避免下次点进来停在片尾）
                if (playbackState == Player.STATE_ENDED && autoAdvance && hasNext) {
                    runCatching {
                        archive.savePosition(deviceId, route.routeId, segment.segmentId, 0L)
                    }
                    latestNext.value.invoke()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                buffering = false
                failure = localized(
                    "这个格式播不了（${error.errorCodeName}）。\n" +
                        "若已下载，原始文件已保存在本机，可导出后用其它播放器打开。",
                    "Unsupported format (${error.errorCodeName})",
                )
            }
        }
        instance.addListener(listener)
        onDispose {
            instance.removeListener(listener)
            // 离开时记位置：杀掉播放器前读，否则拿不到
            runCatching {
                val position = instance.currentPosition
                if (position > 1_500) {
                    archive.savePosition(deviceId, route.routeId, segment.segmentId, position)
                }
            }
            /*
             * 顺序不能反（2026-11-29）：先让 PlayerView 松手，再释放解码器。
             *
             * 反过来的话，`release()` 之后到下一帧重组之前，PlayerView 还持有一个
             * 已释放的 player；这段窗口里任何 Surface/状态回调都可能踩到已释放对象。
             */
            playerViewRef?.player = null
            if (player === instance) player = null
            instance.release()
        }
    }

    LaunchedEffect(speed) { player?.setPlaybackSpeed(speed) }

    Column(modifier.background(Color(0xFF0B1220))) {
        /*
         * 单行工具栏（2026-11-29 压缩）。
         *
         * 原来是两行：第一行「收起 + 标题 + 4 个倍速 + HUD」，第二行「上一段 / 连播 / 下一段」。
         * 车机上这两行吃掉约 70dp，而 60 秒一段的视频本身只有 16:9 的一小块 ——
         * 现在合并成一行，配合详情页在播放时隐藏外层标题与 Tab，画面高度多出 110dp 以上。
         *
         * 三处取舍：
         * 1. **倍速从 4 个按钮变成一个循环按钮**（1.0 → 1.5 → 2.0 → 0.5）：省 3 个按钮的宽度；
         *    长按直接回到 1.0x —— 循环点回来最多要按 4 次，长按是逃生口。
         * 2. **‹上 / 下› 常驻**（不可用时变暗不响应），只把「连播」按需显隐：
         *    上一段/下一段位置固定，切到首/末段时按钮不会跳走。
         * 3. 标题只留「第 N 段 · HH:mm:ss · 本地/在线」：年份对找片段没有意义，
         *    秒是关键（要和日志/事件时刻对齐）。
         */
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                localized("‹ 收起", "‹ Close"),
                color = Color(0xFF38BDF8),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clickable(onClick = onClose)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )

            val segLabel = segment.index?.let {
                localized("第${it + 1}段", "S${it + 1}")
            } ?: segment.segmentId.take(8)
            val timeOnly = segment.startAtMs?.let { TripCenterClient.formatTimeOfDay(it) }
            val sourceLabel = if (localFile != null) {
                localized("本地", "local")
            } else {
                localized("在线", "online")
            }
            Text(
                listOfNotNull(segLabel, timeOnly, sourceLabel).joinToString("·"),
                color = Color(0xFF7D93AD),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            NavChip(label = localized("‹上", "‹"), enabled = hasPrev, onClick = onPrev)
            if (hasPrev || hasNext) {
                Text(
                    if (autoAdvance) localized("连播", "Auto") else localized("单播", "Once"),
                    color = if (autoAdvance) Color(0xFF38BDF8) else Color(0xFF7D93AD),
                    fontSize = 11.sp,
                    modifier = Modifier
                        .background(
                            if (autoAdvance) Color(0x3338BDF8) else Color(0x1AFFFFFF),
                            RoundedCornerShape(6.dp),
                        )
                        .clickable { autoAdvance = !autoAdvance }
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
            NavChip(label = localized("下›", "›"), enabled = hasNext, onClick = onNext)

            // 倍速：点按循环、长按回 1.0x
            Text(
                formatSpeed(speed),
                color = Color(0xFF38BDF8),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .background(Color(0x2638BDF8), RoundedCornerShape(6.dp))
                    .combinedClickable(
                        onClick = {
                            val idx = SPEED_STEPS.indexOf(speed)
                            speed = SPEED_STEPS[(idx + 1) % SPEED_STEPS.size]
                        },
                        onLongClick = { speed = 1f },
                    )
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )

            /*
             * HUD 开关（2026-11-29）。
             *
             * 文案分四态而不是"开/关"两态：`无HUD` 明确告诉用户"这段没有车辆日志"，
             * 否则会被当成开关坏了。点一下即可整体关掉叠层（只想看纯画面时）。
             */
            val hudLabel = when {
                !hudEnabled -> "HUD关"
                hudLoading -> "HUD…"
                hudTrack != null -> {
                    val firstS = (hudTrack!!.samples.first().timeMs / 1000L).toInt()
                    val lastS = (hudTrack!!.samples.last().timeMs / 1000L).toInt()
                    if (firstS <= 1) "HUD ${lastS}s" else "HUD ${firstS}-${lastS}s"
                }
                else -> "无HUD"
            }
            Text(
                hudLabel,
                color = when {
                    !hudEnabled -> Color(0xFF94A3B8)
                    hudTrack != null -> Color(0xFF22C55E)
                    else -> Color(0xFF64748B)
                },
                fontSize = 11.sp,
                fontWeight = if (hudEnabled && hudTrack != null) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier
                    .background(
                        if (hudEnabled && hudTrack != null) Color(0xFF14532D) else Color(0x1AFFFFFF),
                        RoundedCornerShape(6.dp),
                    )
                    .clickable { hudEnabled = !hudEnabled }
                    .testTag("trip-hud-toggle")
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }
        Box(Modifier.fillMaxWidth().weight(1f).testTag("trip-video-player")) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewContext ->
                    (LayoutInflater.from(viewContext).inflate(R.layout.view_trip_player, null, false) as PlayerView).apply {
                        useController = true
                        setShowNextButton(false)
                        setShowPreviousButton(false)
                        /*
                         * 控制栏显隐 → 下两角避让（2026-11-29）。
                         *
                         * PlayerView 的控制器是它自己管的，Compose 侧拿不到它的状态，
                         * 只能靠这个回调把"进度条出来了"同步进来；不做这件事，
                         * 拖进度条时下两角会被控制栏压住。
                         */
                        setControllerVisibilityListener(
                            PlayerView.ControllerVisibilityListener { visibility ->
                                controllerVisible = visibility == View.VISIBLE
                            },
                        )
                    }.also { playerViewRef = it }
                },
                // 只在真的换了播放器时才赋值，避免每帧重组都打断 Media3 内部状态
                update = { view ->
                    if (view.player !== player) view.player = player
                },
                // View 被移除时解绑：这是"最后一帧"能保证执行的地方
                onRelease = { view ->
                    view.player = null
                    if (playerViewRef === view) playerViewRef = null
                },
            )
            // 四角叠层：只在开关打开且这段没播挂时渲染（播挂了说明画面本身就是错误页）
            if (hudEnabled && failure == null) {
                TripReplayCornerHud(
                    sample = hudSample,
                    controllerVisible = controllerVisible,
                    modifier = Modifier.zIndex(1f),
                )
            }
            if (buffering && failure == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(Modifier.size(26.dp), color = Color(0xFF38BDF8))
                        Text(
                            localized("正在缓冲车机视频流…", "Buffering from device…"),
                            color = Color(0xFF7D93AD),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
            failure?.let { message ->
                Box(
                    Modifier.fillMaxSize().background(Color(0xE60B1220)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        message,
                        color = Color(0xFFFBBF24),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            }
        }
    }
}

/**
 * 分段下载（2026-11-27）。
 *
 * ## P0 的边界（刻意不做完）
 *
 * **没有前台服务**：报告建议用 `dataSync` 前台服务保证锁屏/切后台继续下载，
 * 但那要加三条权限 + 一个 Service + 通知渠道，风险面比收益大。
 * P0 先做"页内下载"——离开页面会中断，[TripArchiveStore.saveVideo] 写的是 `.part`
 * 临时文件，中断不会留下半截被误判成"已下载"。
 * 等真机验证过"在线播放确实能用"，再把这里换成前台服务也不迟。
 *
 * **扩展名按响应判断，不按 URL 猜**：车端 `?download=1` 失败回退时可能仍是 TS。
 */
internal object TripDownloader {

    private const val TAG = "TripDownloader"

    /** 单段上限：超过就直接失败，避免把手机填满（车端一段通常几十 MB）。
     *  与 [TripArchiveStore.MAX_VIDEO_BYTES] 同一个来源，避免两处数字各自漂移。 */
    private const val MAX_SEGMENT_BYTES = TripArchiveStore.MAX_VIDEO_BYTES

    /**
     * 下载专用客户端：**复用共享连接池**，只放大超时。
     *
     * 原来每次点「下载」都 `OkHttpClient.Builder().build()` —— 每建一次就多一套
     * dispatcher 线程池 + connectionPool，且从不 shutdown。
     * `callTimeout(0)` = 不设总时限：大文件下载不该被总时限掐断。
     */
    private val downloadHttp: okhttp3.OkHttpClient by lazy {
        TripCenterClient.defaultClient().newBuilder()
            .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    suspend fun download(
        context: Context,
        client: TripCenterClient,
        archive: TripArchiveStore,
        deviceId: String,
        routeId: String,
        segmentId: String,
        onProgress: (Long) -> Unit,
    ): Result<File> = runCatching {
        val request = okhttp3.Request.Builder()
            .url(client.downloadUrl(segmentId))
            .get()
            .build()
        // 下载是长读，且首次要车端实时转封装（1~3 秒起），读超时给到 60s
        val http = downloadHttp
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw TripError.DataMissing("download/$segmentId（HTTP ${response.code}）")
            }
            val body = response.body ?: throw TripError.DataMissing("download/$segmentId（空响应）")
            val declared = body.contentLength()
            if (declared > MAX_SEGMENT_BYTES) {
                throw java.io.IOException("分段过大：${formatBytes(declared)}")
            }
            val contentType = response.header("Content-Type").orEmpty()
            // R-3 关键修复：**只包一次** buffered，并把这个实例同时交给判魔数与 saveVideo。
            // 旧写法在 extensionFor 里内部 new BufferedInputStream(stream)，预读 8KiB 后
            // reset 的是那个一次性包装流，随后传下去的原始 stream 已被消费掉前 8KiB
            // （MP4 的 ftyp/moov 头就在里面）→ 落盘视频 100% 打不开。
            body.byteStream().buffered().use { stream ->
                val extension = extensionFor(contentType, stream)
                archive.saveVideo(
                    deviceId = deviceId,
                    routeId = routeId,
                    segmentId = segmentId,
                    input = stream,
                    extension = extension,
                    onProgress = onProgress,
                )
            }
        }
        // use 块返回的是 Unit，这里重新取一遍刚落盘的视频文件
        val saved = archive.videoFile(deviceId, routeId, segmentId)
            ?: throw java.io.IOException("视频落盘后找不到文件")
        /*
         * 顺手把这条分段的 HUD 轨迹一起归档（2026-11-29）。
         *
         * 失败**不影响下载成功**：视频已经落盘了，用户下次在线看时还能拉到 HUD；
         * 反过来（因为 HUD 拉不到就报下载失败）会把"视频好好的"说成失败，更糟。
         */
        runCatching {
            client.fetchHudTrack(segmentId).getOrNull()?.let { track ->
                archive.saveHudTrack(deviceId, routeId, segmentId, track)
            }
        }.onFailure { Log.w(TAG, "下载 $segmentId 后补 HUD 轨迹失败：${it.message}") }
        saved
    }.onFailure { Log.w(TAG, "下载 $segmentId 失败：${it.message}") }

    /**
     * 判扩展名：`Content-Type` 优先，其次看魔数。
     *
     * 魔数表只放两种真实会遇到的：
     * - `47 40` = MPEG-TS 的 sync byte（0x47 打头）；
     * - `ftyp` 在第 4~8 字节 = MP4。
     * 其它一律 `.bin`，让"放不出来"变成"格式未知"而不是误判成 mp4。
     *
     * @param stream 必须是**调用方已 buffered、且之后还要继续用**的流。
     *   这里只会 mark/reset 回原位（最多读 8 字节），不会吃掉正文。
     */
    private fun extensionFor(contentType: String, stream: java.io.InputStream): String {
        val type = contentType.lowercase()
        if (type.contains("mp4")) return "mp4"
        if (type.contains("mpegts") || type.contains("mp2t")) return "ts"
        val head = ByteArray(8)
        var read = 0
        if (!stream.markSupported()) return "bin"
        stream.mark(head.size)
        try {
            while (read < head.size) {
                val n = stream.read(head, read, head.size - read)
                if (n <= 0) break
                read += n
            }
        } finally {
            stream.reset()
        }
        if (read < 8) return "bin"
        if (head[0] == 0x47.toByte()) return "ts"
        if (head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
            head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
        ) return "mp4"
        Log.d(TAG, "未知魔数，按 .bin 保存（已读 $read 字节并复位）")
        return "bin"
    }
}

/** 播放器里的上一段/下一段胶囊；不可用时降透明度且不响应点击。 */
@Composable
private fun NavChip(label: String, enabled: Boolean, onClick: () -> Unit) {
    Text(
        label,
        color = if (enabled) Color(0xFF38BDF8) else Color(0x557D93AD),
        fontSize = 11.sp,
        modifier = Modifier
            .background(
                if (enabled) Color(0x2238BDF8) else Color(0x0FFFFFFF),
                RoundedCornerShape(8.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    )
}
