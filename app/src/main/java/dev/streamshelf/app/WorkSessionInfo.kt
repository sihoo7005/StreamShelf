package dev.streamshelf.app

import java.io.File
import java.util.Properties

/** Settings needed to start the same work again. */
internal object WorkSessionInfo {
    data class Settings(val url: String, val quality: Int, val mode: Int,
                        val sections: List<String>, val localPath: String = "", val outputHeight: Int = 0)
    @Volatile var current: Settings? = null
    private const val NAME = "work-session.properties"

    fun record(dir: File) { current?.let { save(dir, it) } }

    fun save(dir: File, settings: Settings) {
        val props = Properties().apply {
            setProperty("url", settings.url)
            setProperty("quality", settings.quality.toString())
            setProperty("mode", settings.mode.toString())
            setProperty("localPath", settings.localPath)
            setProperty("outputHeight", settings.outputHeight.toString())
            setProperty("sectionCount", settings.sections.size.toString())
            settings.sections.forEachIndexed { index, value -> setProperty("section.$index", value) }
        }
        val temp = File(dir, "$NAME.tmp")
        temp.outputStream().use { props.store(it, null); it.fd.sync() }
        check(temp.renameTo(File(dir, NAME))) { "이어받기 설정 저장 실패" }
    }

    fun load(dir: File): Settings? = runCatching {
        val props = Properties().apply { File(dir, NAME).inputStream().use { load(it) } }
        val url = props.getProperty("url", "")
        val localPath = props.getProperty("localPath", "")
        val quality = props.getProperty("quality").toInt().also { require(it in 0..4) }
        val mode = props.getProperty("mode").toInt().also { require(it in 0..5) }
        val count = props.getProperty("sectionCount", "0").toInt().also { require(it in 0..100) }
        val sections = (0 until count).map { requireNotNull(props.getProperty("section.$it")) }
        require(url.isNotBlank() || localPath.isNotBlank())
        Settings(url, quality, mode, sections, localPath, props.getProperty("outputHeight", "0").toInt().also { require(it in listOf(0, 1080, 720, 480, 360)) })
    }.getOrNull()
}
