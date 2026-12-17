package dev.streamshelf.app

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Keep the preceding keyframe for decoding but hide preroll with the MP4 edit list. */
internal class YoutubeCut(
    private val binary: File, private val libraries: String, private val temp: File,
    private val cancelled: () -> Boolean
) {
    @Volatile private var current: Process? = null
    var failure = ""
        private set
    fun cancel() { current?.destroyForcibly() }

    private fun run(args: List<String>, line: (String) -> Unit) {
        check(!cancelled())
        val p = ProcessBuilder(listOf(binary.absolutePath, "-nostdin", "-v", "error", "-xerror") + args)
            .redirectErrorStream(true).apply {
                environment()["LD_LIBRARY_PATH"] = libraries
                environment()["TMPDIR"] = temp.absolutePath
            }.start()
        current = p
        try {
            if (cancelled()) error("중단")
            var reason: String? = null
            p.inputStream.bufferedReader().useLines { lines -> lines.forEach { text ->
                if (reason == null) reason = when {
                    "No space left" in text -> "저장공간 부족"
                    "Connection reset" in text || "Connection refused" in text -> "연결 중단"
                    "timed out" in text -> "시간 초과"
                    "prematurely" in text || "partial file" in text -> "입력 끊김"
                    "Invalid data" in text -> "입력 형식 오류"
                    "decoder" in text || "decoding" in text -> "디코딩 오류"
                    "encoder" in text || "encoding" in text -> "인코더 오류"
                    "Non-monotonic" in text -> "시간 정보 오류"
                    "does not match" in text -> "트랙 누락"
                    "Error opening input" in text -> "입력 열기 실패"
                    "Error opening output" in text -> "출력 열기 실패"
                    else -> null
                }
                line(text)
            } }
            check(p.waitFor(10, TimeUnit.SECONDS) && !cancelled())
            if (p.exitValue() != 0) {
                failure = "FFmpeg ${p.exitValue()} · ${reason ?: "기타 오류"}"
                error(failure)
            }
        } finally {
            current = null
            if (p.isAlive) p.destroyForcibly()
        }
    }

    fun copy(video: String, audio: String?, window: ChzzkSectionPlan.Window, output: File,
             progress: (Long) -> Unit) {
        val inputs = listOfNotNull(video, audio).flatMap {
            listOf("-rw_timeout", "30000000", "-ss", window.startSeconds.toString(),
                "-t", window.durationSeconds.toString(), "-i", it)
        }
        run(inputs + listOf("-map", "0:v:0", "-map", if (audio == null) "0:a:0" else "1:a:0",
            "-c", "copy", "-avoid_negative_ts", "disabled", "-use_editlist", "1",
            "-progress", "pipe:1", "-nostats", "-f", "mp4", output.absolutePath)) {
            if (it.startsWith("out_time_us=")) it.substringAfter('=').toLongOrNull()?.let(progress)
        }
    }

    private data class Sample(val track: Int, val start: Double, val end: Double, val hash: String)
    private fun frames(args: List<String>): List<Sample> {
        val units = DoubleArray(2)
        val samples = mutableListOf<Sample>()
        run(args + listOf("-threads:v", "1", "-vsync", "0", "-f", "framemd5", "-")) { line ->
            if (line.startsWith("#tb ")) {
                val unit = line.substringAfter(": ").split('/')
                units[line[4].digitToInt()] = unit[0].toDouble() / unit[1].toDouble()
            } else if (line.startsWith("0,") || line.startsWith("1,")) {
                val fields = line.split(',').map { it.trim() }
                val track = fields[0].toInt()
                val start = fields[2].toDouble() * units[track]
                samples += Sample(track, start, start + fields[3].toDouble() * units[track], fields[5])
            }
        }
        return samples
    }

    fun reference(video: String, window: ChzzkSectionPlan.Window): String {
        return frames(listOf("-rw_timeout", "30000000", "-ss", window.startSeconds.toString(),
            "-i", video, "-map", "0:v:0", "-frames:v", "1")).first().hash
    }

    fun verify(reference: String, window: ChzzkSectionPlan.Window, file: File) {
        val duration = window.durationSeconds.toDouble()
        val start = frames(listOf("-copyts", "-i", file.absolutePath, "-t", "0.15",
            "-map", "0:v:0", "-map", "0:a:0"))
        val end = frames(listOf("-copyts", "-ss", (duration - 0.35).toString(), "-i", file.absolutePath,
            "-map", "0:v:0", "-map", "0:a:0"))
        for (track in 0..1) {
            val first = start.first { it.track == track }
            val last = end.last { it.track == track }
            if (abs(first.start) > 0.04 || abs(last.end - duration) > 0.04) {
                failure = "${if (track == 0) "영상" else "음성"} 시각 차이(ms) ${(first.start * 1000).toLong()} / ${((last.end - duration) * 1000).toLong()}"
                error(failure)
            }
        }
        if (start.first { it.track == 0 }.hash != reference) {
            failure = "첫 화면 불일치"
            error(failure)
        }
    }
}
