package dev.streamshelf.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

internal class YoutubeSectionDownloader(
    private val context: Context, private val cancelled: AtomicBoolean
) {
    private val live = YoutubeLive(cancelled::get)
    private val ranges = YoutubeRanges(cancelled::get)
    private val cut = YoutubeCut(FfmpegRuntime.prepare(context), FfmpegRuntime.libraryPath(context),
        context.cacheDir, cancelled::get)
    var source: YoutubeRangeSource? = null
        private set
    fun diagnostic() = listOfNotNull(source?.failure, cut.failure, source?.let { "수신 ${it.received.get()/1024} KiB" })
        .filter { it.isNotBlank() }.joinToString(" · ")
    var stage = "주소 조회"
        private set

    fun cancel() {
        cut.cancel()
        Thread { live.close(); ranges.close() }.start()
    }

    fun download(info: JSONObject, sections: List<String>, folder: File, progress: (Int, String) -> Unit): String {
        stage = "형식 확인"
        val isLive = info.optBoolean("is_live") || info.optString("live_status") == "is_live"
        val windows = ChzzkSectionPlan.parseAll(sections, if (isLive) Double.NaN else info.optDouble("duration"))
        val formats = info.optJSONArray("requested_formats")?.let { array ->
            (0 until array.length()).map { array.getJSONObject(it) }
        } ?: listOf(info)
        val video = formats.single { it.optString("vcodec", "none") != "none" }
        val audio = formats.single { it.optString("acodec", "none") != "none" }
        val codec = when (audio.optString("acodec").substringBefore('.')) {
            "mp4a", "aac" -> "AAC"
            "opus" -> "Opus"
            else -> "기타"
        }
        val title = info.getString("title")
        val id = info.getString("id")
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,32}")))
        val base = MediaFiles.safeName(title, 52, "YouTube").trimStart('.').ifBlank { "YouTube" }
        val dir = File(folder, ".section-${System.nanoTime()}")
        check(dir.mkdir())
        val committed = mutableListOf<File>()
        try {
            val staged = if (isLive) {
                stage = "라이브 과거 구간 저장"
                val tracks = listOf(video, audio).distinct().map { format ->
                    if (!format.optBoolean("is_from_start") || !format.optString("protocol").startsWith("http_dash"))
                        throw LiveError("이 방송에서는 과거 구간을 받을 수 없어요.")
                    val headers = format.optJSONObject("http_headers") ?: info.optJSONObject("http_headers")
                    YoutubeLive.Track(format.getString("url"), headers?.optString("User-Agent").orEmpty(),
                        format.optInt("target_duration"))
                }
                progress(0, "라이브 과거 구간 확인 중 · 음성 $codec")
                live.use { it.save(tracks, windows, dir, cut, progress) }
            } else ranges.use {
                val tracks = listOf(video, audio).distinct().map { format ->
                    require(format.optString("protocol") == "https")
                    stage = "범위 수신"
                    val headers = format.optJSONObject("http_headers") ?: info.optJSONObject("http_headers")
                    ranges.track(URL(format.getString("url")), headers?.optString("User-Agent").orEmpty())
                }
                YoutubeRangeSource(tracks, cancelled::get).use { source ->
                    this.source = source
                    windows.mapIndexed { i, window ->
                        check(!cancelled.get())
                        val file = File(dir, "$i.mp4")
                        stage = "원본 첫 화면 읽기"
                        val label = "구간 ${i+1}/${windows.size}"
                        progress(i * 10000 / windows.size, "$label · 원본 병렬 수신 중 · 음성 $codec")
                        source.prefetch = false
                        val reference = cut.reference(source.address(0), window)
                        stage = "영상·음성 복사"
                        progress(i * 10000 / windows.size, "$label · 첫 화면 확인 완료 · 병렬 수신 중")
                        source.prefetch = true
                        cut.copy(source.address(0), if (tracks.size > 1) source.address(1) else null, window, file) { us ->
                            val part = (us / (window.durationSeconds * 100)).coerceIn(0, 9999).toInt()
                            progress((i * 10000 + part) / windows.size,
                                "$label · 원본 복사 · 수신 ${MediaFiles.readableSize(source.received.get())}")
                        }
                        stage = "재생 시간 검증"
                        progress((i * 10000 + 9999) / windows.size, "$label · 첫 화면과 영상·소리 시간 확인 중")
                        cut.verify(reference, window, file)
                        file
                    }
                }
            }
            stage = "파일 저장"
            staged.forEachIndexed { i, file ->
                check(!cancelled.get())
                val w = windows[i]
                val name = "$base-$id-${w.startSeconds}-${w.endSeconds}"
                var target = File(folder, "$name.mp4")
                var suffix = 2
                while (target.exists()) target = File(folder, "$name-${suffix++}.mp4")
                check(file.renameTo(target))
                committed.add(target)
            }
            return title
        } catch (e: Exception) {
            committed.forEach { it.delete() }
            throw e
        } finally { dir.deleteRecursively() }
    }
}
