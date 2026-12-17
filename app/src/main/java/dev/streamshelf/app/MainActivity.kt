package dev.streamshelf.app

import android.Manifest
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.util.Rational
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.transition.Fade
import android.transition.TransitionManager
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.core.widget.addTextChangedListener
import java.util.concurrent.Executors
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import dev.streamshelf.app.databinding.ActivityMainBinding
import java.io.File

/** Three-tab app shell. The playback session survives navigation and rotation. */
class MainActivity : ComponentActivity() {
    private lateinit var binding: ActivityMainBinding
    private val handler = Handler(Looper.getMainLooper())
    private var tab = TAB_DOWNLOAD
    private var pipWasVisible = false
    private lateinit var miniController: FloatingMiniPlayer
    private var sort = 0
    private var showCafeArticles = false
    private var queueSignature = ""
    private var exportCandidate: File? = null
    private val previewExecutor = Executors.newSingleThreadExecutor()
    private var previewSequence = 0
    private var previewTask: Runnable? = null
    private var previewCanceled: java.util.concurrent.atomic.AtomicBoolean? = null
    @Volatile private var previewDownloader: CimeVodDownloader? = null

    private val poll = object : Runnable {
        override fun run() {
            refreshState()
            updateMini()
            handler.postDelayed(this, 700)
        }
    }
    private val importPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            fun add(mode: LibraryImport.Mode) {
                binding.libraryAddButton.isEnabled = false
                binding.libraryCount.text = "파일 추가 중…"
                LibraryImport.start(this, uris, mode) { result ->
                    Toast.makeText(applicationContext, result, Toast.LENGTH_LONG).show()
                    if (!isDestroyed && !isFinishing) {
                        binding.libraryAddButton.isEnabled = true
                        refreshLibrary()
                    }
                }
            }
            AlertDialog.Builder(this).setTitle("보관함에 파일 ${uris.size}개 추가")
                .setItems(arrayOf("복사 · 원본 유지", "연결 · 원본 위치에서 재생", "이동 · 복사 후 원본 삭제")) { _, index ->
                    when (index) {
                        0 -> add(LibraryImport.Mode.COPY)
                        1 -> add(LibraryImport.Mode.LINK)
                        2 -> AlertDialog.Builder(this).setTitle("파일 ${uris.size}개를 이동할까요?")
                            .setMessage("복사를 확인한 뒤 기존 위치에서 원본을 삭제합니다. 앱을 삭제하면 보관함의 파일도 사라집니다.")
                            .setNegativeButton("취소", null)
                            .setPositiveButton("이동") { _, _ -> add(LibraryImport.Mode.MOVE) }.show()
                    }
                }.setNegativeButton("취소", null).show()
        }
    }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { play(it, "선택한 영상") }
    }
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()) { }
    private val createDocument = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val source = exportCandidate
        exportCandidate = null
        if (uri != null && source != null) {
            Thread {
                val result = runCatching {
                    check(source !is LinkedMedia || source.uri != uri) { "다른 저장 위치를 선택하세요." }
                    contentResolver.openOutputStream(uri)?.use { output ->
                        MediaExport.write(this, source, output)
                    } ?: error("파일을 저장할 수 없습니다")
                }
                runOnUiThread {
                    Toast.makeText(this,
                        if (result.isSuccess) "영상 내보내기 완료"
                        else "내보내기 실패: " + result.exceptionOrNull()?.localizedMessage,
                        Toast.LENGTH_LONG).show()
                    wakeQueue()
                }
            }.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        binding.appVersionLabel.text = "버전 $version · 오프라인 영상 보관함"
        UiInsets.install(this, binding.shellRoot, avoidIme = true)

        val choices = arrayOf("최고 화질", "1080p 이하", "720p 이하", "480p 이하", "360p 이하")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, choices)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.qualitySpinner.adapter = adapter
        binding.qualitySpinner.setSelection(0)
        val modeChoices = arrayOf("원본 다운로드", "H.265 구간 압축 (재개 가능)", "H.265 전체 압축", "오디오만 다운로드 (M4A)",
            "H.264 빠른 구간 압축 (재개 가능)", "H.264 빠른 전체 압축")
        binding.downloadModeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, modeChoices)
        binding.downloadModeSpinner.setSelection(0)
        binding.outputHeightSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            arrayOf("원본 해상도 유지", "최대 1080p", "최대 720p", "최대 480p", "최대 360p"))
        binding.qualitySpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?,
                                            position: Int, id: Long) {
                    scheduleVideoPreview()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        binding.urlInput.addTextChangedListener { scheduleVideoPreview() }

        val skipAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
            PlaybackPreferences.skipChoices.map { "${it}초" })
        skipAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.skipSecondsSpinner.adapter = skipAdapter
        binding.skipSecondsSpinner.setSelection(
            PlaybackPreferences.skipChoices.indexOf(PlaybackPreferences.skipSeconds(this))
                .coerceAtLeast(0))
        binding.autoPipSwitch.isChecked = PlaybackPreferences.autoPip(this)
        binding.autoPipSwitch.setOnCheckedChangeListener { _, enabled ->
            PlaybackPreferences.setAutoPip(this, enabled)
        }
        val diagnostic = YoutubeSectionProbe.prefs(this)
        binding.youtubeProbeSwitch.isChecked = diagnostic.getBoolean("enabled", false)
        binding.youtubeProbeSwitch.setOnCheckedChangeListener { _, on ->
            diagnostic.edit().putBoolean("enabled", on).apply()
        }
        binding.youtubeReportButton.setOnClickListener {
            val report = diagnostic.getString("last", null) ?: "진단을 켠 뒤 유튜브 원본 구간 다운로드를 시작하세요."
            AlertDialog.Builder(this).setTitle("유튜브 구간 다운로드 진단").setMessage(report)
                .setPositiveButton("닫기", null).setNeutralButton("복사") { _, _ ->
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("다운로드 진단", report))
                }.show()
        }
        binding.wifiOnlySwitch.isChecked = DownloadNetworkPolicy.wifiOnly(this)
        binding.wifiOnlySwitch.setOnCheckedChangeListener { _, enabled ->
            DownloadNetworkPolicy.setWifiOnly(this, enabled)
            if (DownloadService.state(this).active) startService(Intent(this, DownloadService::class.java).apply {
                action = DownloadService.ACTION_CHECK_NETWORK
            })
            scheduleVideoPreview()
        }
        binding.skipSecondsSpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?,
                                            position: Int, id: Long) {
                    PlaybackPreferences.setSkipSeconds(
                        this@MainActivity, PlaybackPreferences.skipChoices[position])
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }

        tab = savedInstanceState?.getInt(KEY_TAB, TAB_DOWNLOAD) ?: TAB_DOWNLOAD
        showCafeArticles = savedInstanceState?.getBoolean("library_cafe") ?: false

        binding.tabLibrary.setOnClickListener { showTab(TAB_LIBRARY) }
        binding.tabDownload.setOnClickListener { showTab(TAB_DOWNLOAD) }
        binding.tabSettings.setOnClickListener { showTab(TAB_SETTINGS) }
        binding.tabExplore.setOnClickListener {
            startActivity(Intent(this, com.example.cafepocket.MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            })
        }
        binding.cafeLoginButton.setOnClickListener {
            startActivity(Intent(this, com.example.cafepocket.CafeLoginActivity::class.java))
        }
        val cafeSettings = getSharedPreferences("cafe_pocket_settings", MODE_PRIVATE)
        binding.cafeWifiSwitch.isChecked = cafeSettings.getBoolean("wifiOnly", true)
        binding.cafeWifiSwitch.setOnCheckedChangeListener { _, checked ->
            cafeSettings.edit().putBoolean("wifiOnly", checked).apply()
        }
        binding.cafeOriginalImagesSwitch.isChecked = cafeSettings.getBoolean("highQualityImages", false)
        binding.cafeOriginalImagesSwitch.setOnCheckedChangeListener { _, checked ->
            cafeSettings.edit().putBoolean("highQualityImages", checked).apply()
        }
        binding.cafeThreadsButton.setOnClickListener {
            val counts = intArrayOf(4, 8, 12, 20, 50)
            AlertDialog.Builder(this).setTitle("카페 사진 동시 다운로드 수")
                .setSingleChoiceItems(counts.map { "${it}개" }.toTypedArray(),
                    counts.indexOf(cafeSettings.getInt("imageThreads", 20)).coerceAtLeast(0)) { dialog, which ->
                    cafeSettings.edit().putInt("imageThreads", counts[which]).apply()
                    dialog.dismiss()
                }.setNegativeButton("닫기", null).show()
        }
        binding.libraryAddButton.setOnClickListener {
            importPicker.launch(arrayOf("video/*", "audio/*"))
        }
        binding.librarySortButton.setOnClickListener {
            sort = (sort + 1) % 3
            refreshLibrary()
        }
        binding.libraryVideoFilter.setOnClickListener { showLibraryFilter(false) }
        binding.libraryCafeFilter.setOnClickListener { showLibraryFilter(true) }
        binding.clearTempFilesButton.setOnClickListener { confirmStorageCleanup(false) }
        binding.clearResumeFilesButton.setOnClickListener { confirmStorageCleanup(true) }
        binding.manageHiddenFilesButton.setOnClickListener { startActivity(Intent(this, WorkFilesActivity::class.java)) }
        binding.appSystemSettingsButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
        }
        binding.downloadButton.setOnClickListener {
            val url = binding.urlInput.text.toString().trim()
            val error = PlatformRouter.downloadValidationError(url)
            if (error != null) {
                binding.urlInput.error = error
                binding.statusLabel.text = error
                return@setOnClickListener
            }
            if (PlatformRouter.isCafe(url)) {
                DownloadQueue.add(this, url, 0, 0, emptyList())
                refreshQueue()
                wakeQueue()
                Toast.makeText(this, "카페 글을 대기열에 추가했어요", Toast.LENGTH_SHORT).show()
            } else if (binding.timeRangeCheckbox.isChecked) {
                TimeRangeDialog.show(this, PlatformRouter.recognize(url) == PlatformRouter.Site.YOUTUBE) { sections -> startDownload(url, sections) }
            } else {
                startDownload(url, arrayListOf())
            }
        }
        binding.stopButton.setOnClickListener {
            startService(Intent(this, DownloadService::class.java).apply {
                action = DownloadService.ACTION_CANCEL
            })
        }
        binding.openFileButton.setOnClickListener {
            filePicker.launch(arrayOf("video/*", "audio/*"))
        }
        binding.streamButton.setOnClickListener {
            val url = binding.urlInput.text.toString().trim()
            if (!PlatformRouter.isWebUrl(url) || !PlatformRouter.isDirectStream(url)) {
                Toast.makeText(this, "직접 MP4, MKV, WebM, m3u8 또는 mpd 주소를 넣어 주세요",
                    Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            play(Uri.parse(url), "온라인 스트리밍")
        }

        miniController = FloatingMiniPlayer(binding.contentFrame, binding.miniPlayerBar,
            binding.miniPlayerView, binding.miniEdgeHandle,
            close = { binding.miniCloseButton.performClick() }) { expandMini() }
        binding.miniPlayButton.setOnClickListener {
            PlaybackSession.pauseOrResume()
            updateMini()
        }
        binding.miniCloseButton.setOnClickListener {
            PlaybackSession.close()
            updateMini()
        }

        showTab(tab)
        setSharedText(intent)
        runCatching { DownloadQueue.migrateCafeQueue(this) }.onFailure {
            Toast.makeText(this, "기존 카페 대기열 이전 실패: ${it.localizedMessage}", Toast.LENGTH_LONG).show()
        }
        if (!DownloadWorkGate.isDownloading()) {
            DownloadQueue.recover(this)
            DownloadService.clearStaleState(this)
            wakeQueue()
        }
    }

    private fun scheduleVideoPreview() {
        previewSequence++
        val ticket = previewSequence
        previewTask?.let { handler.removeCallbacks(it) }
        previewCanceled?.set(true)
        previewDownloader?.cancel()
        val url = PlatformRouter.normalizeDownloadUrl(binding.urlInput.text.toString().trim())
        val chzzk = PlatformRouter.chzzkVodId(url) != null
        val cime = PlatformRouter.cimeMediaLink(url) != null
        if (!chzzk && !cime) {
            binding.videoSizeEstimate.visibility = View.GONE
            return
        }
        if (DownloadNetworkPolicy.wifiOnly(this)) {
            binding.videoSizeEstimate.visibility = View.VISIBLE
            binding.videoSizeEstimate.text = "Wi-Fi 전용 다운로드 · 영상 정보는 시작할 때 확인합니다."
            return
        }
        binding.videoSizeEstimate.visibility = View.VISIBLE
        binding.videoSizeEstimate.text = "영상 화질 및 용량 조회 중..."
        val quality = binding.qualitySpinner.selectedItemPosition.coerceIn(0, 4)
        val canceled = java.util.concurrent.atomic.AtomicBoolean(false)
        previewCanceled = canceled
        val request = Runnable {
            previewExecutor.execute {
                val result = runCatching {
                    fun check() {
                        if (canceled.get() || DownloadNetworkPolicy.wifiOnly(this))
                            throw InterruptedException("영상 정보 조회 취소됨")
                    }
                    check()
                    if (chzzk) ChzzkSizeLabels.label(ChzzkVodResolver.resolve(url, quality) { check() })
                    else {
                        val downloader = CimeVodDownloader(this, canceled)
                        previewDownloader = downloader
                        try { check(); downloader.preview(url, quality) }
                        finally { if (previewDownloader === downloader) previewDownloader = null }
                    }
                }
                runOnUiThread {
                    if (ticket != previewSequence || isDestroyed) return@runOnUiThread
                    binding.videoSizeEstimate.text = result.getOrElse {
                        "영상 정보 확인 불가: " + (it.localizedMessage ?: "연결 오류").take(90)
                    }
                }
            }
        }
        previewTask = request
        handler.postDelayed(request, 600)
    }

    private fun setSharedText(incoming: Intent?) {
        incoming?.getStringExtra("explore_video_url")?.let { url ->
            binding.urlInput.setText(url)
            showTab(TAB_DOWNLOAD)
            incoming.removeExtra("explore_video_url")
            Toast.makeText(this, "화질과 저장 방식을 선택해 주세요", Toast.LENGTH_SHORT).show()
        }
        if (incoming?.getBooleanExtra("open_download_queue", false) == true) {
            showTab(TAB_DOWNLOAD)
            incoming.removeExtra("open_download_queue")
        }
        if (incoming?.action == Intent.ACTION_SEND) {
            val value = incoming.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val link = Regex("https?://\\S+").find(value)?.value
                ?.trimEnd(')', ',', ' ') ?: value
            val host = runCatching { Uri.parse(link).host?.lowercase() }.getOrNull().orEmpty()
            binding.urlInput.setText(link)
            showTab(TAB_DOWNLOAD)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        setSharedText(intent)
    }

    private fun showLibraryFilter(cafe: Boolean) {
        if (showCafeArticles == cafe) return
        showCafeArticles = cafe
        refreshLibrary()
        binding.libraryItems.animate().cancel()
        binding.libraryItems.alpha = 0f
        binding.libraryItems.animate().alpha(1f).setDuration(160).start()
    }

    private fun showTab(next: Int) {
        if (next != tab && binding.contentFrame.isLaidOut) {
            TransitionManager.beginDelayedTransition(binding.contentFrame, Fade().apply {
                duration = 160
                addTarget(binding.rootScroll)
                addTarget(binding.libraryPage)
                addTarget(binding.settingsPage)
            })
        }
        tab = next
        binding.rootScroll.visibility = if (tab == TAB_DOWNLOAD) View.VISIBLE else View.GONE
        binding.libraryPage.visibility = if (tab == TAB_LIBRARY) View.VISIBLE else View.GONE
        binding.settingsPage.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        binding.tabDownload.alpha = if (tab == TAB_DOWNLOAD) 1f else 0.55f
        binding.tabLibrary.alpha = if (tab == TAB_LIBRARY) 1f else 0.55f
        binding.tabSettings.alpha = if (tab == TAB_SETTINGS) 1f else 0.55f
        if (tab == TAB_LIBRARY) refreshLibrary()
    }

    private fun outputHeight() = intArrayOf(0, 1080, 720, 480, 360)[binding.outputHeightSpinner.selectedItemPosition.coerceIn(0, 4)]

    private fun startDownload(url: String, sections: ArrayList<String>) {
        val mode = binding.downloadModeSpinner.selectedItemPosition
        if (mode != DownloadService.MODE_ORIGINAL && sections.isNotEmpty()) {
            binding.statusLabel.text = "압축과 오디오 다운로드는 전체 영상에서 사용할 수 있어요."
            Toast.makeText(this, "압축 또는 오디오 모드에서는 시간 지정을 해제해 주세요",
                Toast.LENGTH_LONG).show()
            return
        }
        try {
            DownloadQueue.add(this, url, binding.qualitySpinner.selectedItemPosition, mode, sections,
                if (mode in listOf(1, 2, 4, 5)) outputHeight() else 0)
            refreshQueue()
            wakeQueue()
            Toast.makeText(this, "대기열에 추가했어요", Toast.LENGTH_SHORT).show()
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this,
                    Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "대기열 추가 실패: " + e.localizedMessage,
                Toast.LENGTH_LONG).show()
        }
    }

    private fun wakeQueue() {
        if (DownloadWorkGate.isBusy() || DownloadQueue.list(this).none { it.status == "waiting" }) return
        try {
            ContextCompat.startForegroundService(this, Intent(this, DownloadService::class.java).apply {
                action = DownloadService.ACTION_QUEUE_WAKE
            })
        } catch (e: Exception) {
            Toast.makeText(this, "대기열 시작 실패: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshQueue() {
        val items = DownloadQueue.list(this).filter { it.status != "completed" }
        val signature = items.toString()
        if (queueSignature == signature) return
        queueSignature = signature
        binding.queueHeading.text = "다운로드 대기열 · ${items.size}개"
        binding.queueItems.removeAllViews()
        if (items.isEmpty()) {
            binding.queueItems.addView(android.widget.TextView(this).apply {
                text = "대기 중인 영상이 없어요."
                setTextColor(getColor(R.color.secondary_text)); textSize = 13f
            })
        }
        items.forEachIndexed { index, item ->
            val uri = runCatching { Uri.parse(item.url) }.getOrNull()
            val host = uri?.host.orEmpty()
            val videoId = when (PlatformRouter.recognize(item.url)) {
                PlatformRouter.Site.YOUTUBE -> uri?.getQueryParameter("v") ?: uri?.lastPathSegment
                PlatformRouter.Site.CHZZK -> PlatformRouter.chzzkVodId(item.url)
                PlatformRouter.Site.CIME -> PlatformRouter.cimeMediaLink(item.url)?.id
                else -> uri?.lastPathSegment
            }?.take(35).orEmpty()
            val cafe = PlatformRouter.isCafe(item.url)
            val label = item.title.ifBlank { "${if (cafe) "카페 글" else "영상"} ${index + 1} · $host${if (videoId.isNotBlank()) " · $videoId" else ""}" }
            val quality = arrayOf("최고 화질", "1080p 이하", "720p 이하", "480p 이하", "360p 이하")[item.quality.coerceIn(0, 4)]
            val mode = arrayOf("원본", "H.265 구간 압축", "H.265 전체 압축", "오디오", "H.264 빠른 구간 압축", "H.264 빠른 전체 압축")[item.mode.coerceIn(0, 5)]
            val output = if (item.mode in listOf(1, 2, 4, 5))
                " · 출력 " + if (item.outputHeight == 0) "원본" else "최대 ${item.outputHeight}p" else ""
            val status = when (item.status) { "running" -> "진행 중"; "failed" -> item.message.ifBlank { "중단됨" }; else -> "대기 중" }
            binding.queueItems.addView(android.widget.TextView(this).apply {
                text = (if (cafe) "$label\n$status" else "$label\n$quality · $mode$output${if (item.sections.isNotEmpty()) " · 시간 지정" else ""} · $status") +
                    if (item.status == "running") "" else "\n눌러서 관리"
                textSize = 14f; setTextColor(getColor(R.color.primary_text))
                setPadding(24, 20, 24, 20); setBackgroundResource(R.drawable.bg_card)
                if (item.status != "running") setOnClickListener { queueMenu(item) }
            }, android.widget.LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8 })
        }
    }

    private fun queueMenu(item: DownloadQueue.Item) {
        val retry = item.status == "failed"
        val options = if (PlatformRouter.isCafe(item.url)) {
            if (retry) arrayOf("재시도", "삭제") else arrayOf("위로 이동", "아래로 이동", "삭제")
        } else if (retry) arrayOf("재시도", "화질 변경", "방식 변경", "출력 해상도 변경", "시간 지정 변경", "삭제")
            else arrayOf("위로 이동", "아래로 이동", "화질 변경", "방식 변경", "출력 해상도 변경", "시간 지정 변경", "삭제")
        AlertDialog.Builder(this).setTitle(item.title.ifBlank { "대기열 항목" })
            .setItems(options) { _, which ->
                when (options[which]) {
                    "재시도" -> { DownloadQueue.update(this, item.id) { it.copy(status = "waiting", message = "") }; wakeQueue() }
                    "위로 이동" -> DownloadQueue.move(this, item.id, -1)
                    "아래로 이동" -> DownloadQueue.move(this, item.id, 1)
                    "화질 변경" -> AlertDialog.Builder(this).setTitle("화질 변경")
                        .setItems(arrayOf("최고 화질", "1080p 이하", "720p 이하", "480p 이하", "360p 이하")) { _, quality ->
                            DownloadQueue.update(this, item.id) { it.copy(quality = quality) }; refreshQueue()
                        }.show()
                    "방식 변경" -> AlertDialog.Builder(this).setTitle("저장 방식 변경")
                        .setItems(arrayOf("원본", "H.265 구간 압축", "H.265 전체 압축", "오디오", "H.264 빠른 구간 압축", "H.264 빠른 전체 압축")) { _, mode ->
                            if (mode != DownloadService.MODE_ORIGINAL && item.sections.isNotEmpty())
                                Toast.makeText(this, "시간 지정을 먼저 해제해 주세요", Toast.LENGTH_LONG).show()
                            else DownloadQueue.update(this, item.id) { it.copy(mode = mode) }
                            refreshQueue()
                        }.show()
                    "출력 해상도 변경" -> AlertDialog.Builder(this).setTitle("압축 결과 해상도")
                        .setItems(arrayOf("원본 해상도 유지", "최대 1080p", "최대 720p", "최대 480p", "최대 360p")) { _, index ->
                            DownloadQueue.update(this, item.id) { it.copy(outputHeight = intArrayOf(0, 1080, 720, 480, 360)[index]) }
                            refreshQueue()
                        }.show()
                    "시간 지정 변경" -> AlertDialog.Builder(this).setItems(arrayOf("구간 설정", "시간 지정 해제")) { _, choice ->
                        if (choice == 1) { DownloadQueue.update(this, item.id) { it.copy(sections = emptyList()) }; refreshQueue() }
                        else if (item.mode != DownloadService.MODE_ORIGINAL)
                            Toast.makeText(this, "원본 다운로드에서 사용할 수 있어요", Toast.LENGTH_LONG).show()
                        else TimeRangeDialog.show(this, PlatformRouter.recognize(item.url) == PlatformRouter.Site.YOUTUBE) { sections -> DownloadQueue.update(this, item.id) { it.copy(sections = sections) }; refreshQueue() }
                    }.show()
                    "삭제" -> DownloadQueue.remove(this, item.id)
                }
                refreshQueue()
            }.setNegativeButton("닫기", null).show()
    }

    private fun play(uri: Uri, title: String, file: File? = null) {
        PlaybackSession.open(this, uri, title, file)
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            data = uri
            putExtra(PlayerActivity.EXTRA_TITLE, title)
            if (file != null) putExtra(PlayerActivity.EXTRA_SOURCE_PATH, file.absolutePath)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun openFile(file: File) {
        val uri = LibraryImport.playbackUri(this, file)
        play(uri, MediaFiles.displayName(file), file)
    }

    private fun refreshLibrary() {
        val files = MediaFiles.list(this).let {
            when (sort) {
                1 -> it.sortedBy { f -> f.name.lowercase() }
                2 -> it.sortedByDescending { f -> f.length() }
                else -> it
            }
        }
        val articles = com.example.cafepocket.CafeLibrary.list(this)
        binding.libraryCount.text = "영상 ${files.size}개 · 카페 글 ${articles.size}개"
        binding.libraryVideoFilter.alpha = if (showCafeArticles) 0.5f else 1f
        binding.libraryCafeFilter.alpha = if (showCafeArticles) 1f else 0.5f
        binding.libraryAddButton.visibility = if (showCafeArticles) View.GONE else View.VISIBLE
        binding.librarySortButton.visibility = if (showCafeArticles) View.GONE else View.VISIBLE
        binding.librarySortButton.text = arrayOf("최신순", "이름순", "크기순")[sort]
        if (!showCafeArticles) {
            LibraryViews.populate(this, binding.libraryItems, files,
                onPlay = { openFile(it) },
                onExport = { exportFile(it) },
                onDelete = { confirmDelete(it) },
                onCompress = { chooseCompression(it) })
            return
        }
        binding.libraryItems.removeAllViews()
        if (articles.isEmpty()) binding.libraryItems.addView(android.widget.TextView(this).apply {
            text = "저장한 카페 글이 없어요."
            textSize = 15f
            setTextColor(getColor(R.color.secondary_text))
            setPadding(24, 48, 24, 48)
        })
        articles.forEach { article ->
            binding.libraryItems.addView(android.widget.TextView(this).apply {
                text = "카페 글 · ${article.title}\n눌러서 읽기 · 길게 눌러 삭제"
                textSize = 14f
                setTextColor(getColor(R.color.primary_text))
                setPadding(24, 20, 24, 20)
                setBackgroundResource(R.drawable.bg_card)
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, com.example.cafepocket.ReaderActivity::class.java)
                        .putExtra("id", article.id))
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("카페 글 삭제")
                        .setMessage("${article.title}을 삭제할까요?")
                        .setNegativeButton("취소", null)
                        .setPositiveButton("삭제") { _, _ ->
                            if (com.example.cafepocket.CafeLibrary.delete(this@MainActivity, article.id)) refreshLibrary()
                            else Toast.makeText(this@MainActivity, "삭제하지 못했습니다", Toast.LENGTH_SHORT).show()
                        }.show()
                    true
                }
            }, android.widget.LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8 })
        }
    }

    private fun chooseCompression(file: File) {
        if (DownloadWorkGate.isBusy()) {
            Toast.makeText(this, "진행 중인 작업을 마친 뒤 압축해 주세요", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("영상 압축")
            .setItems(arrayOf("H.265 구간 압축 · 재개 가능", "H.265 전체 압축", "H.264 빠른 구간 압축 · 재개 가능", "H.264 빠른 전체 압축")) { _, which ->
              AlertDialog.Builder(this).setTitle("압축 결과 해상도")
                .setItems(arrayOf("원본 해상도 유지", "최대 1080p", "최대 720p", "최대 480p", "최대 360p")) { _, heightIndex ->
                val intent = Intent(this, DownloadService::class.java).apply {
                    action = DownloadService.ACTION_COMPRESS_LOCAL
                    putExtra(DownloadService.EXTRA_LOCAL_PATH, file.absolutePath)
                    putExtra(DownloadService.EXTRA_OUTPUT_HEIGHT, intArrayOf(0, 1080, 720, 480, 360)[heightIndex])
                    putExtra(DownloadService.EXTRA_MODE,
                        when (which) { 0 -> DownloadService.MODE_HEVC; 1 -> DownloadService.MODE_HEVC_FULL
                            2 -> DownloadService.MODE_H264; else -> DownloadService.MODE_H264_FULL })
                }
                try {
                    ContextCompat.startForegroundService(this, intent)
                    showTab(TAB_DOWNLOAD)
                    binding.statusLabel.text = "영상 압축 준비 중..."
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this,
                            Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                } catch (error: Exception) {
                    Toast.makeText(this, "압축 시작 실패: ${error.localizedMessage}", Toast.LENGTH_LONG).show()
                }
              }.setNegativeButton("취소", null).show()
            }.setNegativeButton("취소", null).show()
    }

    private fun exportFile(file: File) {
        exportCandidate = file
        createDocument.launch(MediaFiles.exportName(file))
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this).setTitle(if (file is LinkedMedia) "연결 해제" else "파일 삭제")
            .setMessage(file.name + if (file is LinkedMedia) "\n원본을 유지하고 보관함에서만 제거할까요?" else if (MediaFiles.isPartialVideo(file) || file.nameWithoutExtension.contains("-미완성"))
                "\n이 파일을 삭제하면 이어받을 수 없습니다. 삭제할까요?" else "\n이 파일을 삭제할까요?")
            .setNegativeButton("취소", null)
            .setPositiveButton(if (file is LinkedMedia) "연결 해제" else "삭제") { _, _ ->
                if (LibraryImport.remove(this, file)) {
                    if (PlaybackSession.file?.absolutePath == file.absolutePath) {
                        PlaybackSession.close()
                        updateMini()
                    }
                    refreshLibrary()
                } else {
                    Toast.makeText(this, "파일 삭제 실패", Toast.LENGTH_SHORT).show()
                }
            }.show()
    }

    private fun confirmStorageCleanup(includeResume: Boolean) {
        if (DownloadWorkGate.isBusy()) {
            Toast.makeText(this, "다운로드 또는 정리 작업이 끝난 뒤 실행해 주세요",
                Toast.LENGTH_SHORT).show()
            return
        }
        val root = MediaFiles.directory(this)
        // Storage scans must not block playback/UI, particularly for large
        // interrupted HEVC sessions.
        Thread {
            val inventory = TemporaryFileCleanup.inspect(root, includeResume)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (inventory.entries.isEmpty()) {
                    Toast.makeText(this, "삭제할 파일이 없습니다", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val message = buildString {
                    append("정리 대상: ").append(MediaFiles.readableSize(inventory.bytes))
                    append(" · ").append(inventory.files).append("개 파일")
                    if (includeResume) {
                        append("\n\n이어받기 작업 ")
                            .append(inventory.resumeSessions).append("개도 삭제합니다.")
                        append("\n받아 둔 조각과 이어받기 기록을 복구할 수 없습니다.")
                        append("\n보관함의 이어받기용 완료 구간도 삭제됩니다. 필요한 구간은 먼저 내보내세요.")
                        append("\n완성된 영상 파일은 삭제하지 않습니다.")
                    } else {
                        append("\n\n이어받기 기록과 받은 조각은 유지합니다.")
                        append("\n완성된 영상은 삭제하지 않습니다.")
                    }
                }
                AlertDialog.Builder(this)
                    .setTitle(if (includeResume) "이어받기 데이터 삭제" else "임시 파일 정리")
                    .setMessage(message)
                    .setNegativeButton("취소", null)
                    .setPositiveButton("삭제") { _, _ ->
                        if (!DownloadWorkGate.beginCleanup()) {
                            Toast.makeText(this, "다운로드 중에는 삭제할 수 없습니다",
                                Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        binding.clearTempFilesButton.isEnabled = false
                        binding.clearResumeFilesButton.isEnabled = false
                        binding.downloadButton.isEnabled = false
                        Thread {
                            try {
                                val result = TemporaryFileCleanup.remove(root, includeResume)
                                runOnUiThread {
                                    if (!isDestroyed) {
                                        val size = MediaFiles.readableSize(result.bytesReclaimed)
                                        Toast.makeText(this,
                                            if (result.failedEntries == 0)
                                                "정리 완료: $size 확보 · ${result.filesDeleted}개 파일"
                                            else "일부 정리 실패: ${result.failedEntries}개 항목",
                                            Toast.LENGTH_LONG).show()
                                    }
                                }
                            } catch (error: Exception) {
                                runOnUiThread {
                                    if (!isDestroyed) Toast.makeText(this,
                                        "정리 실패: " + (error.localizedMessage ?: "파일 접근 오류"),
                                        Toast.LENGTH_LONG).show()
                                }
                            } finally {
                                DownloadWorkGate.endCleanup()
                                runOnUiThread {
                                    if (!isDestroyed) {
                                        binding.clearTempFilesButton.isEnabled = true
                                        binding.clearResumeFilesButton.isEnabled = true
                                        refreshState()
                                        wakeQueue()
                                    }
                                }
                            }
                        }.start()
                    }.show()
            }
        }.start()
    }

    private fun updateMini() {
        val exo = PlaybackSession.current()
        val shown = exo != null && (!PlaybackSession.pictureInPictureActive || isInPictureInPictureMode)
        miniController.setActive(shown)
        if (shown) {
            PlaybackSession.attach(binding.miniPlayerView)
            val playing = exo?.playWhenReady == true
            binding.miniPlayButton.setImageResource(if (playing) R.drawable.ic_mini_pause else R.drawable.ic_mini_play)
            binding.miniPlayButton.contentDescription = if (playing) "일시정지" else "재생"
        } else {
            PlaybackSession.detach(binding.miniPlayerView)
        }
        updateMiniAutoPip()
    }

    private fun updateMiniAutoPip() {
        if (Build.VERSION.SDK_INT < 31) return
        val enabled = PlaybackPreferences.autoPip(this) && PlaybackSession.current()?.isPlaying == true
        runCatching { setPictureInPictureParams(PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9)).setAutoEnterEnabled(enabled).build()) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && PlaybackPreferences.autoPip(this) &&
            PlaybackSession.current()?.isPlaying == true) {
            runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) }
        }
    }

    override fun onPictureInPictureModeChanged(inPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPictureMode, newConfig)
        PlaybackSession.pictureInPictureActive = inPictureInPictureMode
        if (inPictureInPictureMode) pipWasVisible = true
        binding.bottomTabs.visibility = if (inPictureInPictureMode) View.GONE else View.VISIBLE
        binding.rootScroll.visibility = if (!inPictureInPictureMode && tab == TAB_DOWNLOAD) View.VISIBLE else View.GONE
        binding.libraryPage.visibility = if (!inPictureInPictureMode && tab == TAB_LIBRARY) View.VISIBLE else View.GONE
        binding.settingsPage.visibility = if (!inPictureInPictureMode && tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        binding.miniPlayButton.visibility = if (inPictureInPictureMode) View.GONE else View.VISIBLE
        binding.miniCloseButton.visibility = if (inPictureInPictureMode) View.GONE else View.VISIBLE
        miniController.setPictureInPicture(inPictureInPictureMode)
        updateMini()
    }

    private fun expandMini() {
        if (PlaybackSession.current() != null) {
            startActivity(Intent(this, PlayerActivity::class.java).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        }
    }

    private fun refreshState() {
        val state = DownloadService.state(this)
        refreshQueue()
        binding.statusLabel.text = state.message.substringBefore(" §버퍼:")
        val buffer = Regex("임시 버퍼 ([0-9.]+)/([0-9.]+) MiB").find(state.message)
        val used = buffer?.groupValues?.get(1)?.toDoubleOrNull()
        val capacity = buffer?.groupValues?.get(2)?.toDoubleOrNull()
        val showBuffer = state.active && used != null && capacity != null && capacity > 0
        binding.bufferLabel.visibility = if (showBuffer) android.view.View.VISIBLE else android.view.View.GONE
        binding.bufferBar.visibility = if (showBuffer) android.view.View.VISIBLE else android.view.View.GONE
        if (showBuffer) {
            binding.bufferLabel.text = buffer!!.value
            binding.bufferBar.progress = (used!! * 1000 / capacity!!).toInt().coerceIn(0, 1000)
        }
        val slots = if (state.active && " §버퍼:" in state.message)
            state.message.substringAfter(" §버퍼:").split(';').mapNotNull { item ->
                val parts = item.split(',')
                if (parts.size != 2) null else {
                    val usedBytes = parts[0].toLongOrNull()
                    val maxBytes = parts[1].toLongOrNull()
                    if (usedBytes == null || maxBytes == null) null else usedBytes to maxBytes
                }
            } else emptyList()
        binding.bufferSlots.visibility = if (slots.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        if (binding.bufferSlots.childCount != slots.size) {
            binding.bufferSlots.removeAllViews()
            slots.forEach { _ ->
                val row = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding(0, 8, 0, 0)
                    addView(android.widget.TextView(context).apply { textSize = 12f })
                    addView(android.widget.ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 1000
                        layoutParams = android.widget.LinearLayout.LayoutParams(-1, (4 * resources.displayMetrics.density).toInt().coerceAtLeast(1))
                    })
                }
                binding.bufferSlots.addView(row)
            }
        }
        slots.forEachIndexed { index, (usedBytes, maxBytes) ->
            val row = binding.bufferSlots.getChildAt(index) as android.widget.LinearLayout
            val label = row.getChildAt(0) as android.widget.TextView
            val bar = row.getChildAt(1) as android.widget.ProgressBar
            label.text = if (maxBytes == 0L) "버퍼 ${index + 1} · 대기" else if (maxBytes < 0L)
                String.format(java.util.Locale.US, "버퍼 %d · %.1f MiB · 크기 확인 중", index + 1, usedBytes / 1048576.0)
            else String.format(java.util.Locale.US, "버퍼 %d · %.1f / %.1f MiB", index + 1, usedBytes / 1048576.0, maxBytes / 1048576.0)
            bar.isIndeterminate = maxBytes < 0L
            if (maxBytes >= 0L) bar.progress = if (maxBytes == 0L) 0 else (usedBytes * 1000 / maxBytes).toInt().coerceIn(0, 1000)
        }
        binding.downloadTitleLabel.text = if (state.title.isBlank())
            "영상 제목: 아직 확인되지 않음" else "영상 제목: ${state.title}"
        val unknownProgress = state.active && state.message.startsWith(DownloadProgressText.UNKNOWN_PROGRESS)
        binding.progressBar.isIndeterminate = unknownProgress
        if (!unknownProgress) binding.progressBar.progress = state.preciseProgress
        binding.progressPercent.text = if (unknownProgress) "진행 중" else DownloadProgressText.format(state.preciseProgress)
        binding.stopButton.isEnabled = state.active
        binding.downloadButton.isEnabled = !DownloadWorkGate.isCleaning()
        binding.clearTempFilesButton.isEnabled = !DownloadWorkGate.isBusy()
        binding.clearResumeFilesButton.isEnabled = !DownloadWorkGate.isBusy()
    }

    override fun onResume() {
        super.onResume()
        if (!isInPictureInPictureMode) pipWasVisible = false
        refreshState()
        wakeQueue()
        if (tab == TAB_LIBRARY) refreshLibrary()
        updateMini()
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 700)
    }

    override fun onPause() {
        handler.removeCallbacks(poll)
        super.onPause()
    }

    override fun onStop() {
        if (pipWasVisible && !isChangingConfigurations) {
            pipWasVisible = false
            PlaybackSession.pictureInPictureActive = false
            PlaybackSession.close()
        }
        if (!isInPictureInPictureMode) PlaybackSession.detach(binding.miniPlayerView)
        super.onStop()
    }

    override fun onDestroy() {
        previewSequence++
        previewTask?.let { handler.removeCallbacks(it) }
        previewCanceled?.set(true)
        previewDownloader?.cancel()
        previewExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(KEY_TAB, tab)
        outState.putBoolean("library_cafe", showCafeArticles)
        super.onSaveInstanceState(outState)
    }

    companion object {
        private const val KEY_TAB = "selected_tab"
        private const val TAB_LIBRARY = 0
        private const val TAB_DOWNLOAD = 1
        private const val TAB_SETTINGS = 2
    }
}
