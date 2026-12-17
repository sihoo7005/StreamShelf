package dev.streamshelf.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.util.UUID
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

class DownloadService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val cancelRequested = AtomicBoolean(false)
    private val userCanceled = AtomicBoolean(false)
    private val wifiInterrupted = AtomicBoolean(false)
    private val timedOut = AtomicBoolean(false)
    private val networkLock = Any()
    @Volatile private var networkWorking = false
    private var networkMonitorRegistered = false
    @Volatile private var running = false
    @Volatile private var processId: String? = null
    @Volatile private var activeQueueId: String? = null
    @Volatile private var lastProgress = -1
    @Volatile private var lastPreciseProgress = -1
    private var lastYtDlpReportMs = 0L
    @Volatile private var nativeDownload: ChzzkFileDownloader? = null
    @Volatile private var youtubeDownload: YoutubeSectionDownloader? = null
    @Volatile private var sectionDownload: ChzzkSectionDownloader? = null
    @Volatile private var cimeDownload: CimeVodDownloader? = null
    @Volatile private var hevcDownload: HevcChunkDownloader? = null
    @Volatile private var localHevcDownload: LocalHevcCompressor? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = checkNetwork()
        override fun onLost(network: Network) = checkNetwork(forceStop = true)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = checkNetwork()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "영상 다운로드", NotificationManager.IMPORTANCE_LOW)
        )
        // Remove any progress notification left by older versions of StreamShelf.
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        networkMonitorRegistered = runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
            true
        }.getOrDefault(false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_QUEUE_WAKE -> {
                if (!running && !startNextQueueItem()) stopSelf(startId)
            }
            ACTION_CANCEL -> {
                if (!running) {
                    stopSelf()
                } else {
                    synchronized(networkLock) {
                        userCanceled.set(true)
                        cancelRequested.set(true)
                    }
                    saveState(true, lastProgress.coerceAtLeast(0), "다운로드 취소 중...")
                    stopCurrentWork()
                }
            }
            ACTION_CHECK_NETWORK -> if (running) checkNetwork() else stopSelf(startId)
            ACTION_START, ACTION_COMPRESS_LOCAL -> {
                if (running) return START_NOT_STICKY
                val input = intent.getStringExtra(EXTRA_URL).orEmpty()
                val localFile = if (intent.action == ACTION_COMPRESS_LOCAL) runCatching {
                    LibraryImport.resolve(this, intent.getStringExtra(EXTRA_LOCAL_PATH).orEmpty())
                }.getOrNull() else null
                val validationError = if (intent.action == ACTION_COMPRESS_LOCAL) {
                    if (localFile == null) "보관함에서 압축할 영상을 찾을 수 없습니다." else null
                } else PlatformRouter.downloadValidationError(input)
                if (validationError != null) {
                    saveState(false, 0, validationError, "")
                    activeQueueId?.let { DownloadQueue.finish(this, it, false, validationError, "") }
                    activeQueueId = null
                    if (!startNextQueueItem()) stopAfterStart(startId)
                    return START_NOT_STICKY
                }
                val url = if (localFile == null) PlatformRouter.normalizeDownloadUrl(input) else ""
                val quality = intent.getIntExtra(EXTRA_QUALITY, 0).coerceIn(0, 4)
                val sections = intent.getStringArrayListExtra(EXTRA_SECTIONS).orEmpty()
                val requestedMode = intent.getIntExtra(EXTRA_MODE, MODE_ORIGINAL).coerceIn(0, 5)
                val mode = if (localFile != null && requestedMode == MODE_ORIGINAL) MODE_HEVC_FULL else requestedMode
                val outputHeight = intent.getIntExtra(EXTRA_OUTPUT_HEIGHT, 0).takeIf { it in listOf(0, 1080, 720, 480, 360) } ?: 0
                if (!DownloadWorkGate.beginDownload()) {
                    saveState(false, 0, "이미 다운로드 또는 저장공간 정리 작업이 실행 중입니다.")
                    activeQueueId?.let { DownloadQueue.defer(this, it) }
                    activeQueueId = null
                    stopAfterStart(startId)
                    return START_NOT_STICKY
                }
                running = true
                WorkSessionInfo.current = WorkSessionInfo.Settings(url, quality, mode, sections, localFile?.absolutePath.orEmpty(), outputHeight)
                if (PlaybackSession.file?.let { MediaFiles.isPartialVideo(it) ||
                    it.name.contains("-미완성") && CimePrefixStore.findForPlayback(it) != null } == true)
                    PlaybackSession.close()
                userCanceled.set(false)
                wifiInterrupted.set(false)
                cancelRequested.set(false)
                lastProgress = -1
                lastPreciseProgress = -1
                lastYtDlpReportMs = 0L
                processId = UUID.randomUUID().toString()
                val initial = if (localFile != null) "영상 압축 준비 중..." else "영상 정보 분석 준비 중..."
                saveState(true, 0, initial, "")
                getSystemService(NotificationManager::class.java).cancel(FINISHED_NOTIFICATION_ID)
                startForeground(NOTIFICATION_ID,
                    notification(if (localFile != null) "영상 압축" else "영상 다운로드", initial, 0, true))
                worker.execute { awaitNetworkAndDownload(url, quality, sections, mode, localFile) }
            }
        }
        return START_NOT_STICKY
    }

    private fun startNextQueueItem(): Boolean {
        if (running || DownloadWorkGate.isBusy()) return false
        val item = DownloadQueue.takeNext(this) ?: return false
        activeQueueId = item.id
        val intent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_URL, item.url)
            putExtra(EXTRA_QUALITY, item.quality)
            putExtra(EXTRA_MODE, item.mode)
            putExtra(EXTRA_OUTPUT_HEIGHT, item.outputHeight)
            putStringArrayListExtra(EXTRA_SECTIONS, ArrayList(item.sections))
        }
        onStartCommand(intent, 0, 0)
        return true
    }

    private fun stopAfterStart(startId: Int) {
        if (startId == 0) stopSelf() else stopSelf(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut.set(true)
        userCanceled.set(true)
        cancelRequested.set(true)
        saveState(false, lastProgress.coerceAtLeast(0), "시스템 시간 제한으로 중단됐어요. 앱을 연 뒤 다시 시도해 주세요.")
        stopSelf()
    }

    private fun networkAllowed(): Boolean = !DownloadNetworkPolicy.wifiOnly(this) ||
        networkMonitorRegistered && DownloadNetworkPolicy.allowed(this)

    private fun checkNetwork(forceStop: Boolean = false): Unit = synchronized(networkLock) {
        if (!running || !networkWorking || userCanceled.get()) return
        if (forceStop && !DownloadNetworkPolicy.wifiOnly(this)) return
        if (!forceStop && networkAllowed()) return
        if (wifiInterrupted.compareAndSet(false, true)) {
            cancelRequested.set(true)
            saveState(true, lastProgress.coerceAtLeast(0), "Wi-Fi 연결이 끊겨 다운로드를 일시 중지합니다.")
            stopCurrentWork()
        }
    }

    private fun stopCurrentWork() {
        val native = nativeDownload
        youtubeDownload?.cancel()
        val section = sectionDownload
        val cime = cimeDownload
        val hevc = hevcDownload
        val local = localHevcDownload
        val id = processId
        runCatching { native?.cancel() }
        runCatching { section?.cancel() }
        runCatching { cime?.cancel() }
        runCatching { hevc?.cancel() }
        runCatching { local?.cancel() }
        if (id != null) Thread { runCatching { YoutubeDL.getInstance().destroyProcessById(id) } }.start()
    }

    private fun networkPhaseCompleted() = synchronized(networkLock) {
        networkWorking = false
        if (!userCanceled.get() && wifiInterrupted.get()) {
            wifiInterrupted.set(false)
            cancelRequested.set(false)
        }
    }

    private fun awaitNetworkAndDownload(url: String, quality: Int, sections: List<String>, mode: Int, localFile: File?) {
        try {
            val savedLocally = localFile == null && mode in listOf(MODE_HEVC_FULL, MODE_H264_FULL) &&
                WorkSessionInfo.current?.let { settings -> runCatching {
                    FullCompressionSource.load(File(filesDir, "full-compression-sources"), MediaFiles.directory(this), settings) != null
                }.getOrDefault(false) } == true
            var waitingShown = false
            while (localFile == null && !savedLocally && !networkAllowed() && !userCanceled.get()) {
                if (!waitingShown) {
                    saveState(true, lastProgress.coerceAtLeast(0), "Wi-Fi 연결을 기다리는 중...")
                    notifyProgress("StreamShelf", "Wi-Fi 연결을 기다리는 중...", lastProgress.coerceAtLeast(0))
                    waitingShown = true
                }
                Thread.sleep(1_000L)
            }
            val start = synchronized(networkLock) {
                if (userCanceled.get()) false else {
                    wifiInterrupted.set(false)
                    cancelRequested.set(false)
                    processId = UUID.randomUUID().toString()
                    networkWorking = localFile == null && !savedLocally
                    true
                }
            }
            if (!start) {
                saveState(false, 0, "다운로드 취소됨")
                finishWork(false, "다운로드 취소됨", "")
                return
            }
            checkNetwork()
            download(url, quality, sections, mode, localFile)
        } catch (_: InterruptedException) {
            saveState(false, 0, "다운로드가 중단됐어요")
            finishWork(false, "다운로드 중단", "")
        }
    }

    private fun download(url: String, quality: Int, sections: List<String>, mode: Int, localFile: File? = null) {
        var title = ""
        var finishedMessage = "다운로드 중단"
        var succeeded = false
        var probe: YoutubeSectionProbe? = null
        var copied = false
        var cafeMissing = 0
        var cancelled = false
        try {
            if (cancelRequested.get()) throw InterruptedException("취소됨")
            if (mode != MODE_ORIGINAL && sections.isNotEmpty())
                throw IllegalArgumentException("압축과 오디오 다운로드는 전체 영상에서만 지원합니다.")
            val settings = WorkSessionInfo.current
            val savedSource = if (localFile == null && settings != null &&
                mode in listOf(MODE_HEVC_FULL, MODE_H264_FULL)) {
                saveState(true, 0, "저장된 압축 원본을 확인하는 중...")
                val folder = MediaFiles.directory(this)
                val index = File(filesDir, "full-compression-sources")
                FullCompressionSource.load(index, folder, settings)
                    ?: FullCompressionSource.findLegacy(folder, settings) {
                        if (cancelRequested.get()) throw InterruptedException("취소됨")
                    }
            } else null
            if (localFile != null) {
                title = localFile.nameWithoutExtension
                compressDownloaded(localFile, title, mode)
            } else if (savedSource != null) {
                title = savedSource.file.nameWithoutExtension
                networkPhaseCompleted()
                saveState(true, 0, "저장된 원본으로 압축을 이어갑니다...", title)
                compressDownloaded(savedSource.file, title, mode, savedSource.deleteAfterSuccess)
            } else if (PlatformRouter.isCafe(url)) {
                title = "카페 글"
                saveState(true, 0, "카페 글을 가져오는 중...", title)
                cafeMissing = com.example.cafepocket.CafeDownload.save(this, url, cancelRequested) { done, total ->
                    val percent = if (total > 0) (done * 99 / total).coerceIn(0, 99) else 0
                    reportProgress(percent, percent * 100, "카페 글 저장 중 · 사진 $done/$total", title)
                }
                networkPhaseCompleted()
            } else if (PlatformRouter.cimeMediaLink(url) != null) {
                saveState(true, 0, "씨미 공개 영상 정보 및 화질 확인 중...")
                val downloader = CimeVodDownloader(this, cancelRequested)
                cimeDownload = downloader
                if (isChunkMode(mode)) {
                    val (selection, dataSource) = downloader.compressionSource(url, quality)
                    title = selection.title
                    val chunker = HevcChunkDownloader(this, cancelRequested, isFastMode(mode))
                    hevcDownload = chunker
                    try {
                        chunker.download(url, quality, selection, selection.durationSeconds,
                            MediaFiles.directory(this), remoteSource = dataSource, requireAudio = true,
                            remoteBufferBytes = { downloader.compressionBufferBytes() },
                            remoteBufferSlots = { downloader.compressionBufferSlots() }) { percent, precise, message ->
                            reportProgress(percent, precise, message, title)
                        }
                    } finally { downloader.closeCompressionSource() }
                    hevcDownload = null
                    networkPhaseCompleted()
                } else {
                val source = downloader.download(url, quality, MediaFiles.directory(this), sections,
                    fullCompressionMode = if (mode == MODE_HEVC_FULL || mode == MODE_H264_FULL)
                        mode + 10 * (WorkSessionInfo.current?.outputHeight ?: 0) else null,
                    onTitle = { videoTitle ->
                        title = videoTitle
                        saveState(true, 0, "씨미 다운로드 준비 중...", title)
                        notifyProgress(title, "씨미 다운로드 준비 중...", 0)
                    },
                    onProgress = { percent, precise, message ->
                        reportProgress(percent, precise, message, title)
                    })
                networkPhaseCompleted()
                if (mode == MODE_AUDIO) {
                    saveState(true, 96, "씨미 오디오 추출 중...", title)
                    notifyProgress(title, "씨미 오디오 추출 중...", 96)
                    try { downloader.extractAudio(source) }
                    catch (error: Exception) {
                        throw IllegalStateException("오디오 추출 실패. 다운로드한 영상은 보관함에 남아 있습니다: ${error.localizedMessage}", error)
                    }
                } else if (mode != MODE_ORIGINAL) {
                    var offline = downloader.offlineCompression
                    if (offline != null) {
                      var repaired = false
                      while (true) {
                        val currentOffline = offline ?: throw IOException("씨미 압축 원본을 찾지 못했습니다.")
                        val chunker = HevcChunkDownloader(this, cancelRequested, isFastMode(mode))
                        hevcDownload = chunker
                        var reclaimed = 0
                        var pruningEnabled = !repaired
                        saveState(true, 0, "원본 다운로드 완료 · 구간 압축 준비 중...", title)
                        try { chunker.download(url, quality, currentOffline.selection, currentOffline.selection.durationSeconds,
                            MediaFiles.directory(this), remoteSource = DefaultDataSource.Factory(this), requireAudio = true,
                            onGroupCommitted = { endMs ->
                                if (pruningEnabled) {
                                    CimeSegmentStore.removeHeld(currentOffline.directory)
                                    val count = CimeSegmentStore.reclaimableSegments(currentOffline.durations, endMs)
                                    for (i in (reclaimed + 1)..count) CimeSegmentStore.stagePart(currentOffline.directory, i)
                                    reclaimed = maxOf(reclaimed, count)
                                }
                            }, canReencodeInvalid = { startMs, endMs ->
                                CimeSegmentStore.hasRange(currentOffline.directory, currentOffline.durations, startMs, endMs)
                            }, onInputRetry = {
                                pruningEnabled = false
                                CimeSegmentStore.restoreHeld(currentOffline.directory)
                            }, requireDurableOutput = true) { percent, precise, message ->
                            reportProgress(percent, precise, message, title)
                        } } catch (error: Exception) {
                            CimeSegmentStore.restoreHeld(currentOffline.directory)
                            if (!cancelRequested.get() && !repaired && !CimeSegmentStore.allPlaylistPartsPresent(currentOffline.directory)) {
                                CimeSegmentStore.markCompression(currentOffline.directory, -1)
                                saveState(true, lastProgress.coerceAtLeast(0), "압축 재개에 필요한 원본 조각을 복구하는 중...", title)
                                synchronized(networkLock) { networkWorking = true }
                                checkNetwork()
                                try { downloader.download(url, quality, MediaFiles.directory(this), sections,
                                    fullCompressionMode = mode + 10 * (WorkSessionInfo.current?.outputHeight ?: 0),
                                    onTitle = {}, onProgress = { percent, precise, message ->
                                        if (!cancelRequested.get()) {
                                            saveState(true, percent, "원본 복구 · $message", title, preciseProgress = precise)
                                            notifyProgress(title, "원본 복구 · $message", percent, preciseProgress = precise)
                                        }
                                    }) } finally { synchronized(networkLock) { networkWorking = false } }
                                offline = downloader.offlineCompression ?: throw IOException("씨미 압축 원본 복구 실패", error)
                                repaired = true
                                continue
                            }
                            throw error
                        } finally { CimeSegmentStore.restoreHeld(currentOffline.directory) }
                        hevcDownload = null
                        if (cancelRequested.get()) throw InterruptedException("압축 취소됨")
                        currentOffline.directory.deleteRecursively()
                        break
                      }
                    } else compressDownloaded(source, title, mode, deleteSourceAfterSuccess = true)
                }
                }
                cimeDownload = null
            } else if (PlatformRouter.chzzkVodId(url) != null) {
                saveState(true, 0, "치지직 영상 화질 및 용량 확인 중...")
                val selection = ChzzkVodResolver.resolve(url, quality) {
                    if (cancelRequested.get()) throw InterruptedException("취소됨")
                }
                title = selection.title
                saveState(true, 0, "치지직 ${selection.variant.height}p 다운로드 준비 중...", title)
                notifyProgress(title, "다운로드 준비 중...", 0)
                if (cancelRequested.get()) throw InterruptedException("취소됨")
                val folder = MediaFiles.directory(this)
                if (mode == MODE_AUDIO) {
                    val safeTitle = MediaFiles.safeName(selection.title, 90, "치지직 오디오").replace("%", "%%")
                    downloadAudio(selection.variant.url, title, folder,
                        "$safeTitle-${selection.videoNo}-오디오.%(ext)s")
                } else if (isChunkMode(mode) && selection.variant.transport == ChzzkVodResolver.Transport.HLS) {
                    val streamSelection = selection.copy(videoNo = "hls-${selection.videoNo}",
                        variant = selection.variant.copy(transport = ChzzkVodResolver.Transport.MP4))
                    val factory = DefaultHttpDataSource.Factory().setUserAgent("Mozilla/5.0 StreamShelf/0.6")
                    val chunker = HevcChunkDownloader(this, cancelRequested, isFastMode(mode))
                    hevcDownload = chunker
                    chunker.download(url, quality, streamSelection, selection.durationSeconds, folder,
                        remoteSource = factory, requireAudio = true) { percent, precise, message ->
                        reportProgress(percent, precise, message, title)
                    }
                    hevcDownload = null
                    networkPhaseCompleted()
                } else if (isChunkMode(mode) && selection.variant.transport == ChzzkVodResolver.Transport.MP4) {
                    val downloader = HevcChunkDownloader(this, cancelRequested, isFastMode(mode))
                    hevcDownload = downloader
                    downloader.download(url, quality, selection, selection.durationSeconds,
                        folder) { percent, precise, message ->
                        reportProgress(percent, precise, message, title)
                    }
                    hevcDownload = null
                    networkPhaseCompleted()
                } else if (selection.variant.transport == ChzzkVodResolver.Transport.MP4 &&
                    sections.isNotEmpty()) {
                    // yt-dlp --force-keyframes-at-cuts transcodes even in original mode.
                    // Stream-copy the MP4's requested sections instead.
                    val downloader = ChzzkSectionDownloader(this)
                    sectionDownload = downloader
                    downloader.download(selection, sections, folder, cancelRequested) {
                            percent, precise, message ->
                        reportProgress(percent, precise, message, title)
                    }
                    sectionDownload = null
                    networkPhaseCompleted()
                } else if (selection.variant.transport == ChzzkVodResolver.Transport.MP4 && sections.isEmpty()) {
                    val downloader = ChzzkFileDownloader()
                    nativeDownload = downloader
                    val source = downloader.download(selection, folder, cancelRequested) { progress, precise, message ->
                        reportProgress(progress, precise, message, title)
                    }
                    nativeDownload = null
                    networkPhaseCompleted()
                    if (mode == MODE_HEVC_FULL || mode == MODE_H264_FULL)
                        compressDownloaded(source, title, mode, deleteSourceAfterSuccess = true)
                } else {
                    // Early VOD HLS and section cuts can be handled by yt-dlp from the
                    // direct media URL, never the broken original VOD DASH extractor.
                    FfmpegRuntime.prepare(applicationContext)
                    val dl = YoutubeDL.getInstance()
                    updateYtDlpIfAllowed()
                    if (cancelRequested.get()) throw InterruptedException("취소됨")
                    val req = YoutubeDLRequest(selection.variant.url)
                    val existingFiles = folder.listFiles().orEmpty().map { it.canonicalPath }.toSet()
                    req.addOption("--continue")
                    req.addOption("--no-playlist")
                    req.addOption("--no-mtime")
                    req.addOption("--newline")
                    if (selection.variant.transport == ChzzkVodResolver.Transport.HLS)
                        req.addOption("-f", FORMAT_BY_QUALITY[quality])
                    for (part in sections) req.addOption("--download-sections", part)
                    if (sections.isNotEmpty()) req.addOption("--force-keyframes-at-cuts")
                    req.addOption("--merge-output-format", "mp4")
                    if (mode != MODE_ORIGINAL) {
                        req.addOption("--print", "after_move:STREAMSHELF_FILE:%(filepath)s")
                        req.addOption("--progress")
                    }
                    val sectionSuffix = if (sections.isEmpty()) "" else "-%(section_start)s-%(section_end)s"
                    req.addOption("-o", folder.absolutePath +
                        "/%(title).130s-%(id)s$sectionSuffix.%(ext)s")
                    val id = processId ?: throw InterruptedException("취소됨")
                    val response = dl.execute(req, id) { progress: Float, eta: Long, _: String ->
                        reportYtDlpProgress(progress, eta, title)
                        Unit
                    }
                    networkPhaseCompleted()
                    if (mode != MODE_ORIGINAL) {
                        val source = downloadedPath(response.out, folder)
                        compressDownloaded(source, title, mode, deleteSourceAfterSuccess = source.canonicalPath !in existingFiles)
                    }
                }
            } else if (mode == MODE_AUDIO) {
                title = "오디오"
                downloadAudio(url, title, MediaFiles.directory(this), "%(title).130s-%(id)s-오디오.%(ext)s")
            } else if (isChunkMode(mode)) {
                title = compressGenericStream(url, quality, isFastMode(mode))
            } else {
            FfmpegRuntime.prepare(applicationContext)
            val dl = YoutubeDL.getInstance()
            if (cancelRequested.get()) return
            saveState(true, 0, "다운로드 엔진 버전 확인 중...")
            updateYtDlpIfAllowed()
            if (cancelRequested.get()) return

            title = "영상 다운로드"
            saveState(true, 0, "다운로드 준비 중...", title)
            notifyProgress(title, "다운로드 준비 중...", 0)

            val folder = MediaFiles.directory(this)
            val youtubeSection = sections.isNotEmpty() && PlatformRouter.recognize(url) == PlatformRouter.Site.YOUTUBE
            if (youtubeSection) {
                if (YoutubeSectionProbe.prefs(this).getBoolean("enabled", false)) {
                    probe = YoutubeSectionProbe(this)
                    probe.record("원본 복사 · 주소 조회 시작 (ms)")
                }
                reportProgress(0, 0, "유튜브 영상과 소리 주소 확인 중", title)
                val downloader = YoutubeSectionDownloader(this, cancelRequested)
                youtubeDownload = downloader
                try {
                    val format = FORMAT_BY_QUALITY[quality]
                    val video = format.substringBefore("+ba")
                    val info = getCancellableInfo(YoutubeDLRequest(url).addOption("--no-playlist")
                        .addOption("--live-from-start")
                        .addOption("-f", "$video+ba[acodec^=mp4a.40.][protocol=https]/$format"))
                    probe?.record("주소 확보")
                    title = info.optString("title", title)
                    title = downloader.download(info, sections, folder) { precise, message ->
                        reportProgress(precise / 100, precise, message, title)
                        if (!message.contains("원본 복사 · 수신") && !message.contains("· 조각 ")) probe?.record(message)
                    }
                    copied = true
                    networkPhaseCompleted()
                } catch (e: Exception) {
                    if (cancelRequested.get() || copied) throw e
                    val detail = (e as? LiveError)?.reason ?: downloader.diagnostic().ifBlank { e.javaClass.simpleName }
                    val failure = "${downloader.stage} 실패 · $detail"
                    probe?.record("$failure · ${e.javaClass.simpleName}")
                    throw IOException("원본 구간 저장 중단 · $failure", e)
                } finally {
                    youtubeDownload = null
                }
            } else {
                val existingFiles = folder.listFiles().orEmpty().map { it.canonicalPath }.toSet()
                val request = YoutubeDLRequest(url)
                request.addOption("--continue")
                request.addOption("--no-playlist")
                request.addOption("--no-mtime")
                request.addOption("--newline")
                request.addOption("-f", FORMAT_BY_QUALITY[quality])
                request.addOption("--merge-output-format", "mp4")
                request.addOption("--print", "after_move:STREAMSHELF_TITLE:%(title)s")
                request.addOption("--progress")
                if (mode != MODE_ORIGINAL) request.addOption("--print", "after_move:STREAMSHELF_FILE:%(filepath)s")
                // yt-dlp accepts multiple "*START-END" sections; FFmpeg handles cuts.
                for (section in sections) request.addOption("--download-sections", section)
                if (sections.isNotEmpty()) request.addOption("--force-keyframes-at-cuts")
                val sectionSuffix = if (sections.isEmpty()) "" else "-%(section_start)s-%(section_end)s"
                request.addOption("-o", folder.absolutePath + "/%(title).130s-%(id)s$sectionSuffix.%(ext)s")
                val id = processId ?: return
                saveState(true, 0, "영상 분석 및 서버 연결 중...", title)
                // FFmpeg may write progress only to stderr, which the library does not report.
                val initialParts = folder.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".part") }
                    .associate { it.absolutePath to it.length() }
                val monitorDone = AtomicBoolean(false)
                val monitor = Thread {
                    try {
                        while (!monitorDone.get() && !cancelRequested.get()) {
                            Thread.sleep(1000)
                            if (monitorDone.get() || cancelRequested.get() || lastPreciseProgress >= 0) continue
                            val size = folder.listFiles().orEmpty().asSequence()
                                .filter { it.isFile && it.name.endsWith(".part") }
                                .map { it to it.length() }
                                .filter { (file, length) -> length > (initialParts[file.absolutePath] ?: 0L) }
                                .maxOfOrNull { it.second } ?: continue
                            if (monitorDone.get() || cancelRequested.get() || lastPreciseProgress >= 0) continue
                            val message = "${DownloadProgressText.UNKNOWN_PROGRESS} · 임시 파일 ${MediaFiles.readableSize(size)}"
                            saveState(true, 0, message, title)
                            notifyProgress(title, message, 0)
                        }
                    } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                }.apply { isDaemon = true; start() }
                val response = try { dl.execute(request, id) { progress: Float, eta: Long, line: String ->
                    val unknown = DownloadProgressText.unknownProgress(line)
                    if (unknown != null) {
                        val now = SystemClock.elapsedRealtime()
                        if (!cancelRequested.get() && now - lastYtDlpReportMs >= 500L) {
                            lastYtDlpReportMs = now
                            saveState(true, 0, unknown, title)
                            notifyProgress(title, unknown, 0)
                        }
                    } else if (line.contains('%') && progress >= 0f) {
                        reportYtDlpProgress(progress, eta, title)
                    }
                    Unit
                } } finally {
                    monitorDone.set(true)
                    monitor.interrupt()
                    runCatching { monitor.join(1500) }
                }
                networkPhaseCompleted()
                title = response.out.lineSequence().firstOrNull { it.startsWith("STREAMSHELF_TITLE:") }
                    ?.removePrefix("STREAMSHELF_TITLE:")?.takeIf { it.isNotBlank() } ?: title
                if (mode != MODE_ORIGINAL) {
                    val source = downloadedPath(response.out, folder)
                    compressDownloaded(source, title, mode, deleteSourceAfterSuccess = source.canonicalPath !in existingFiles)
                }
            }
            }
            if (!cancelRequested.get()) {
                succeeded = true
                finishedMessage = if (cafeMissing > 0) "카페 글 저장 완료 · 사진 ${cafeMissing}개 누락"
                    else if (PlatformRouter.isCafe(url)) "카페 글 저장 완료"
                    else if (localFile != null) "압축 완료" else "다운로드 완료"
                saveState(false, 100, if (cafeMissing > 0) finishedMessage
                    else if (PlatformRouter.isCafe(url)) "카페 글 저장 완료! 보관함에서 읽을 수 있어요."
                    else if (copied) "재압축 없이 원본 구간 저장 완료"
                    else if (localFile != null) "압축 완료! 보관함에서 재생할 수 있어요."
                    else "완료! 저장한 영상에서 재생할 수 있어요.", title)
            }
        } catch (t: Exception) {
            if (!cancelRequested.get()) {
                val reason = DownloadErrorFormatter.summarize(
                    t.localizedMessage, PlatformRouter.recognize(url))
                finishedMessage = "다운로드 실패"
                saveState(false, 0, "실패: $reason", title)
            }
        } finally {
            synchronized(networkLock) { networkWorking = false }
            cancelled = cancelRequested.get()
            probe?.record(if (cancelled) "중단" else if (succeeded) "완료" else "실패")
            val cimePartialSaved = cimeDownload?.partialVideoSaved == true
            val cimePartialError = cimeDownload?.partialSaveError
            val chzzkResumable = nativeDownload?.resumeAvailable == true
            val chzzkPartialSaved = nativeDownload?.partialVideoSaved == true
            val chunkCompression = hevcDownload != null
            nativeDownload = null
            sectionDownload = null
            cimeDownload = null
            hevcDownload = null
            localHevcDownload = null
            val waitForWifi = wifiInterrupted.get() && !userCanceled.get() && !succeeded && localFile == null
            if (waitForWifi) {
                saveState(true, lastProgress.coerceAtLeast(0), "Wi-Fi 연결을 기다리는 중...", title)
                notifyProgress(title.ifBlank { "StreamShelf" }, "Wi-Fi 연결을 기다리는 중...", lastProgress.coerceAtLeast(0))
                try {
                    worker.execute { awaitNetworkAndDownload(url, quality, sections, mode, localFile) }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    saveState(false, 0, "다운로드가 중단됐어요", title)
                    finishWork(false, "다운로드 중단", title)
                }
            } else {
              if (cancelled) {
                finishedMessage = "다운로드 취소됨"
                saveState(false, 0, if (isCompressionMode(mode) && chunkCompression)
                    "압축 중단됨. 완료한 구간은 보관했어요. 같은 영상·화질·방식으로 다시 시작하면 재개돼요."
                    else if (isCompressionMode(mode))
                        "압축 중단됨. 다운로드한 원본이 있다면 보관함에서 확인할 수 있어요."
                    else if (PlatformRouter.cimeMediaLink(url) != null && sections.isEmpty())
                        if (cimePartialSaved)
                            "씨미 중지됨. 미완성 영상을 보관함에 저장했어요. 같은 영상과 화질로 다시 시작하면 이어받아요."
                        else if (cimePartialError != null)
                            "씨미 미완성 영상 저장 실패: $cimePartialError. 같은 영상으로 다시 시도해 주세요."
                        else "씨미 중지됨. 받은 HLS 조각이 있다면 같은 영상과 화질로 다시 시작해 주세요."
                    else if (chzzkResumable)
                        if (chzzkPartialSaved)
                            "치지직 중지됨. 미완성 영상을 보관함에 저장했어요. 같은 영상과 화질로 이어받을 수 있어요."
                        else "치지직 중지됨. 같은 영상과 화질로 다시 시작하면 이어받아요."
                    else "다운로드 취소됨 (미완성 파일이 남을 수 있어요)", title)
              }
              finishWork(succeeded, finishedMessage, title)
            }
        }
    }

    private fun finishWork(succeeded: Boolean, finishedMessage: String, title: String) {
        if (timedOut.get()) saveState(false, lastProgress.coerceAtLeast(0),
            "시스템 시간 제한으로 중단됐어요. 앱을 연 뒤 다시 시도해 주세요.", title)
        activeQueueId?.let { id ->
            DownloadQueue.finish(this, id, succeeded, state(this).message.substringBefore(" §버퍼:"), title)
        }
        activeQueueId = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        val manager = getSystemService(NotificationManager::class.java)
        manager.cancel(NOTIFICATION_ID)
        manager.notify(FINISHED_NOTIFICATION_ID, notification(
            if (title.isNotBlank()) title else "StreamShelf",
            if (timedOut.get()) "시스템 시간 제한으로 중단됨" else finishedMessage,
            if (succeeded) 100 else 0, false
        ))
        running = false
        WorkSessionInfo.current = null
        DownloadWorkGate.endDownload()
        processId = null
        android.os.Handler(mainLooper).post {
            if (!running && (timedOut.get() || !startNextQueueItem())) stopSelf()
        }
    }

    private fun updateYtDlpIfAllowed() {
        if (!DownloadNetworkPolicy.wifiOnly(this)) YtDlpUpdateManager.ensureCurrent(applicationContext)
    }

    private fun downloadAudio(url: String, title: String, folder: File, output: String) {
        FfmpegRuntime.prepare(applicationContext)
        val dl = YoutubeDL.getInstance()
        updateYtDlpIfAllowed()
        if (cancelRequested.get()) throw InterruptedException("취소됨")
        folder.mkdirs()
        val key = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            .hexKey(12)
        val tempDir = File(folder, ".audio-work-$key")
        if (!tempDir.isDirectory && !tempDir.mkdirs()) error("오디오 임시 저장소를 만들지 못했습니다.")
        WorkSessionInfo.record(tempDir)
        val request = YoutubeDLRequest(url)
        request.addOption("--continue")
        request.addOption("--no-playlist")
        request.addOption("--no-mtime")
        request.addOption("--newline")
        request.addOption("-f", "bestaudio/best")
        request.addOption("--extract-audio")
        request.addOption("--audio-format", "m4a")
        request.addOption("-P", folder.absolutePath)
        request.addOption("--paths", "temp:${tempDir.absolutePath}")
        request.addOption("-o", output)
        val id = processId ?: throw InterruptedException("취소됨")
        saveState(true, 0, "오디오 다운로드 중...", title)
        dl.execute(request, id) { progress: Float, eta: Long, _: String ->
            reportYtDlpProgress(progress, eta, title)
            Unit
        }
        networkPhaseCompleted()
        if (cancelRequested.get()) throw InterruptedException("취소됨")
        tempDir.deleteRecursively()
    }

    private fun getCancellableInfo(request: YoutubeDLRequest): JSONObject {
        val id = processId ?: throw InterruptedException("취소됨")
        request.addOption("--dump-json")
        val response = YoutubeDL.getInstance().execute(request, id)
        if (cancelRequested.get()) throw InterruptedException("취소됨")
        return JSONObject(response.out)
    }

    private fun compressGenericStream(url: String, quality: Int, fast: Boolean): String {
        FfmpegRuntime.prepare(applicationContext)
        updateYtDlpIfAllowed()
        if (cancelRequested.get()) throw InterruptedException("압축 취소됨")
        val limits = arrayOf("", "[height<=1080]", "[height<=720]", "[height<=480]", "[height<=360]")
        val info = getCancellableInfo(YoutubeDLRequest(url).addOption("--no-playlist")
            .addOption("-f", "b${limits[quality]}[vcodec!=none][acodec!=none]"))
        val address = info.optString("url").takeIf { PlatformRouter.isWebUrl(it) }
            ?: throw IllegalArgumentException("영상과 소리가 함께 제공되는 스트림을 찾지 못했습니다. 전체 압축을 선택해 주세요.")
        val height = info.optInt("height", 0)
        val duration = info.optDouble("duration", 0.0)
        if (height <= 0 || !duration.isFinite() || duration <= 0)
            throw IllegalArgumentException("영상의 해상도나 길이를 확인하지 못해 동시 압축할 수 없습니다.")
        val uri = java.net.URI(address)
        val volatile = setOf("expire", "expires", "sig", "signature", "lsig", "s", "sp", "n", "ip", "ipbits")
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        val query = if (host == "googlevideo.com" || host.endsWith(".googlevideo.com"))
            uri.rawQuery.orEmpty().split('&').filter { it.substringBefore('=').lowercase(Locale.ROOT) !in volatile }.joinToString("&")
            else uri.rawQuery.orEmpty()
        val identity = listOf(url, info.optString("id"), info.optString("format_id"), height.toString(),
            duration.toInt().toString(), uri.host.orEmpty(), uri.rawPath.orEmpty(), query).joinToString("\n")
        val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            .hexKey(12)
        val title = info.optString("title").takeIf { it.isNotBlank() } ?: "영상"
        val bytes = info.optLong("filesize", 0).takeIf { it > 0 }
            ?: info.optLong("filesize_approx", 0).takeIf { it > 0 }
        val bandwidth = bytes?.let { (it.toDouble() * 8 / duration).toLong() }
        val variant = ChzzkVodResolver.Variant(height, address, bandwidth, ChzzkVodResolver.Transport.MP4)
        val selection = ChzzkVodResolver.Selection(title, "remote-$key", variant, bytes, false,
            listOf(height), duration)
        val allowedHeaders = setOf("user-agent", "referer", "origin", "accept", "accept-language")
        val headers = mutableMapOf<String, String>()
        info.optJSONObject("http_headers")?.let { fields ->
            val keys = fields.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.lowercase(Locale.ROOT) in allowedHeaders) headers[key] = fields.optString(key)
            }
        }
        val factory = DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers)
        saveState(true, 0, "${height}p 통합 스트림으로 ${if (fast) "H.264" else "H.265"} 구간 압축 준비 중...", title)
        val chunker = HevcChunkDownloader(this, cancelRequested, fast)
        hevcDownload = chunker
        chunker.download(url, quality, selection, selection.durationSeconds, MediaFiles.directory(this),
            remoteSource = factory, requireAudio = true) { percent, precise, message ->
            reportProgress(percent, precise, message, title)
        }
        hevcDownload = null
        networkPhaseCompleted()
        return title
    }

    private fun downloadedPath(output: String, folder: File): File {
        val prefix = "STREAMSHELF_FILE:"
        val path = output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith(prefix) }
            ?.removePrefix(prefix) ?: throw IllegalStateException("다운로드한 원본 경로를 확인하지 못했습니다.")
        val file = File(path).canonicalFile
        if (file.parentFile != folder.canonicalFile || !file.isFile)
            throw IllegalStateException("다운로드한 원본 파일을 확인하지 못했습니다.")
        return file
    }

    private fun compressDownloaded(source: File, title: String, mode: Int, deleteSourceAfterSuccess: Boolean = false) {
        if (cancelRequested.get()) throw InterruptedException("압축 취소됨")
        val settings = WorkSessionInfo.current
        val index = File(filesDir, "full-compression-sources")
        val recordSource = settings != null && settings.localPath.isEmpty() &&
            mode in listOf(MODE_HEVC_FULL, MODE_H264_FULL)
        if (recordSource) FullCompressionSource.save(index, MediaFiles.directory(this), settings!!, source, deleteSourceAfterSuccess)
        val fast = isFastMode(mode)
        val codec = if (fast) "H.264" else "H.265"
        val compressor = LocalHevcCompressor(applicationContext, cancelRequested, fast)
        saveState(true, 0, "다운로드 완료 · $codec 압축 준비 중...", title)
        notifyProgress(title, "$codec 압축 준비 중...", 0)
        if (isCompressionMode(mode)) {
            val info = compressor.videoInfo(source)
            if (info.durationUs <= 0) throw IllegalStateException("영상 길이를 확인하지 못했습니다.")
            val digest = MessageDigest.getInstance("SHA-256")
            saveState(true, 0, "구간 압축용 원본 확인 중...", title)
            LibraryImport.input(this, source).buffered().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    if (cancelRequested.get()) throw InterruptedException("압축 취소됨")
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val key = digest.digest().hexKey(12)
            val height = minOf(info.width, info.height)
            val variant = ChzzkVodResolver.Variant(height, android.net.Uri.fromFile(source).toString(),
                info.bitrate, ChzzkVodResolver.Transport.MP4)
            val selection = ChzzkVodResolver.Selection(source.nameWithoutExtension, key, variant,
                source.length(), true, listOf(height), info.durationUs / 1_000_000.0)
            val chunker = HevcChunkDownloader(this, cancelRequested, fast)
            hevcDownload = chunker
            val compressed = chunker.download("", 0, selection, selection.durationSeconds, if (source is LinkedMedia) MediaFiles.directory(this) else source.parentFile!!, source,
                requireAudio = info.hasAudio, requireDurableOutput = deleteSourceAfterSuccess) {
                        percent, precise, message ->
                    reportProgress(percent, precise, message, title)
            }
            hevcDownload = null
            if (deleteSourceAfterSuccess) {
                if (cancelRequested.get()) throw InterruptedException("압축 취소됨")
                if (!compressed.isFile || compressed.canonicalFile == source.canonicalFile || !source.delete())
                    throw IOException("압축은 완료됐지만 원본 파일을 정리하지 못했습니다.")
            }
            if (recordSource) FullCompressionSource.clear(index, settings!!)
        } else {
            localHevcDownload = compressor
            val durationUs = compressor.videoInfo(source).durationUs
            val started = SystemClock.elapsedRealtime()
            try {
                compressor.compress(source) { percent ->
                    if (!cancelRequested.get()) {
                        lastProgress = percent
                        val elapsed = SystemClock.elapsedRealtime() - started
                        val speed = if (durationUs > 0 && elapsed > 0) String.format(Locale.US, "%.2fx", durationUs / 1000.0 * percent / 100.0 / elapsed) else "측정 중"
                        val message = "$codec 전체 압축 중 · $percent% · 평균 $speed · 원본 보관"
                        saveState(true, percent, message, title)
                        notifyProgress(title, message, percent)
                    }
                }
            } finally { localHevcDownload = null }
        }
    }

    private fun reportYtDlpProgress(progress: Float, eta: Long, title: String) {
        if (cancelRequested.get()) return
        val precise = DownloadProgressText.fromPercent(progress)
        val now = SystemClock.elapsedRealtime()
        if (precise == lastPreciseProgress ||
            (now - lastYtDlpReportMs < 200L && precise < 9_999)) return
        lastYtDlpReportMs = now
        lastPreciseProgress = precise
        val percent = precise / 100
        lastProgress = percent
        val value = DownloadProgressText.format(precise)
        val message = if (precise == 0) "다운로드 시작 중 · $value"
            else if (eta > 0L) "$value · 약 ${eta}초 남음"
            else "$value 다운로드 중"
        saveState(true, percent, message, title, preciseProgress = precise)
        notifyProgress(title, message, percent, preciseProgress = precise)
    }

    private fun reportProgress(percent: Int, precise: Int, message: String, title: String) {
        if (cancelRequested.get()) return
        lastProgress = percent
        saveState(true, percent, message, title, preciseProgress = precise)
        notifyProgress(title, message, percent, preciseProgress = precise)
    }

    private fun notifyProgress(title: String, message: String, progress: Int,
                               preciseProgress: Int = progress * 100) {
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            notification(if (title.isNotBlank()) title else "StreamShelf",
                message, progress, true, preciseProgress)
        )
    }

    private fun notification(title: String, message: String,
                             progress: Int, ongoing: Boolean,
                             preciseProgress: Int = progress * 100): Notification {
        val launch = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (ongoing) android.R.drawable.stat_sys_download
                          else android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(DownloadProgressText.normalize(message.substringBefore(" §버퍼:"))).setContentIntent(launch)
            .setOnlyAlertOnce(true).setAutoCancel(!ongoing).setOngoing(ongoing)
        if (ongoing) {
            builder.setProgress(10_000, preciseProgress.coerceIn(0, 10_000),
                message.startsWith(DownloadProgressText.UNKNOWN_PROGRESS))
            val cancel = PendingIntent.getService(this, 1,
                Intent(this, DownloadService::class.java).apply { action = ACTION_CANCEL },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "취소", cancel)
        } else {
            builder.setProgress(0, 0, false)
        }
        return builder.build()
    }

    private fun saveState(active: Boolean, progress: Int, message: String,
                          title: String? = null, preciseProgress: Int = progress * 100) {
        val edit = getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("active", active).putInt("progress", progress)
            .putInt("precise_progress", preciseProgress.coerceIn(0, 10_000))
            .putString("message", DownloadProgressText.normalize(message))
        if (title != null) edit.putString("title", title)
        edit.apply()
    }

    override fun onDestroy() {
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        if (running) {
            userCanceled.set(true)
            cancelRequested.set(true)
            stopCurrentWork()
            if (!timedOut.get()) saveState(false, 0, "다운로드가 중단됐어요")
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        }
        worker.shutdownNow()
        super.onDestroy()
    }

    data class DownloadState(
        val active: Boolean, val progress: Int, val message: String, val title: String,
        val preciseProgress: Int
    )

    companion object {
        const val ACTION_START = "dev.streamshelf.DOWNLOAD_START"
        const val ACTION_COMPRESS_LOCAL = "dev.streamshelf.COMPRESS_LOCAL"
        const val ACTION_CANCEL = "dev.streamshelf.DOWNLOAD_CANCEL"
        const val ACTION_CHECK_NETWORK = "dev.streamshelf.DOWNLOAD_CHECK_NETWORK"
        const val ACTION_QUEUE_WAKE = "dev.streamshelf.DOWNLOAD_QUEUE_WAKE"
        const val EXTRA_URL = "url"
        const val EXTRA_LOCAL_PATH = "local_path"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_OUTPUT_HEIGHT = "output_height"
        const val EXTRA_SECTIONS = "sections"
        const val EXTRA_MODE = "download_mode"
        const val MODE_ORIGINAL = 0
        const val MODE_HEVC = 1
        const val MODE_HEVC_FULL = 2
        const val MODE_AUDIO = 3
        const val MODE_H264 = 4
        const val MODE_H264_FULL = 5
        fun isFastMode(mode: Int) = mode == MODE_H264 || mode == MODE_H264_FULL
        fun isChunkMode(mode: Int) = mode == MODE_HEVC || mode == MODE_H264
        fun isCompressionMode(mode: Int) = isChunkMode(mode) || mode == MODE_HEVC_FULL || mode == MODE_H264_FULL
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 2001
        private const val FINISHED_NOTIFICATION_ID = 2002
        private const val PREFS = "download_state"
        private val FORMAT_BY_QUALITY = listOf(
            "bv*+ba/b", "bv*[height<=1080]+ba/b[height<=1080]",
            "bv*[height<=720]+ba/b[height<=720]",
            "bv*[height<=480]+ba/b[height<=480]",
            "bv*[height<=360]+ba/b[height<=360]"
        )
        fun clearStaleState(context: Context) {
            if (!DownloadWorkGate.isDownloading()) context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("active", false).apply()
        }
        fun state(context: Context): DownloadState {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return DownloadState(
                p.getBoolean("active", false),
                p.getInt("progress", 0),
                p.getString("message", "다운로드 대기 중") ?: "대기 중",
                p.getString("title", "") ?: "",
                p.getInt("precise_progress", p.getInt("progress", 0) * 100)
            )
        }
    }
}
