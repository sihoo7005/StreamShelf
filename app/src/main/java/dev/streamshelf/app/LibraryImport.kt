package dev.streamshelf.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject

/** A stable library key for a document. No media bytes are stored at this path. */
internal class LinkedMedia(root: File, val uri: Uri, name: String, private val size: Long, val added: Long, id: String) :
    File(File(root, ".linked/$id"), name) {
    override fun length() = size
    override fun lastModified() = added
}

internal object LibraryImport {
    enum class Mode { COPY, LINK, MOVE }
    private val worker = Executors.newSingleThreadExecutor()
    private fun prefs(context: Context) = context.getSharedPreferences("library_links", Context.MODE_PRIVATE)
    fun links(context: Context): List<LinkedMedia> {
        val root = MediaFiles.directory(context)
        return prefs(context).all.mapNotNull { (id, value) ->
            runCatching {
                val data = JSONObject(value as String)
                LinkedMedia(root, Uri.parse(data.getString("uri")), data.getString("name"),
                    data.getLong("size"), data.getLong("added"), id)
            }.getOrNull()
        }
    }

    fun resolve(context: Context, path: String): File? {
        val file = File(path).canonicalFile
        val root = MediaFiles.directory(context).canonicalFile
        if (file.parentFile == root && file.isFile) return file
        return links(context).firstOrNull { it.canonicalFile == file }
    }

    fun playbackUri(context: Context, file: File): Uri = if (file is LinkedMedia) file.uri
        else FileProvider.getUriForFile(context, "${context.packageName}.files", file)

    fun input(context: Context, file: File): InputStream = if (file is LinkedMedia)
        context.contentResolver.openInputStream(file.uri) ?: error("연결한 원본을 열 수 없어요.")
        else file.inputStream()

    fun remove(context: Context, file: File): Boolean {
        if (file !is LinkedMedia) return file.delete()
        prefs(context).edit().remove(file.parentFile!!.name).apply()
        runCatching { context.contentResolver.releasePersistableUriPermission(file.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        return true
    }

    fun unique(root: File, name: String): File {
        val ext = name.substringAfterLast('.', "").lowercase()
        require(ext in MediaFiles.playable) { "지원하지 않는 형식이에요." }
        val base = MediaFiles.safeName(name.substringBeforeLast('.'), 72, "미디어").trimStart('.').ifBlank { "미디어" }
        var target = File(root, "$base.$ext")
        var suffix = 2
        while (target.exists()) target = File(root, "$base (${suffix++}).$ext")
        return target
    }

    fun copy(root: File, name: String, expected: Long, source: InputStream): File {
        val temp = File.createTempFile(".import-", ".tmp", root)
        try {
            val count = temp.outputStream().use { out ->
                val bytes = source.copyTo(out, 256 * 1024)
                out.fd.sync()
                bytes
            }
            check(count > 0 && temp.length() == count && (expected < 0 || count == expected)) {
                "파일 크기가 맞지 않아 복사를 중단했어요."
            }
            val target = unique(root, name)
            check(target.createNewFile()) { "같은 이름의 파일이 생겼어요." }
            if (!temp.renameTo(target)) {
                target.delete()
                error("파일을 저장할 수 없어요.")
            }
            return target
        } finally { temp.delete() }
    }

    fun start(context: Context, uris: List<Uri>, mode: Mode, done: (String) -> Unit) {
        val app = context.applicationContext
        val resolver = app.contentResolver
        worker.execute {
            var added = 0
            var retained = 0
            var skipped = 0
            var failed = 0
            var reason = ""
            for (uri in uris.distinct()) {
                try {
                    require(uri.scheme == "content" && uri.authority != "${app.packageName}.files")
                    val existing = links(app).firstOrNull { it.uri == uri }
                    if (existing != null && mode == Mode.LINK) { skipped++; continue }
                    val (raw, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null, null, null)?.use { cursor ->
                        check(cursor.moveToFirst())
                        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                        cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) to
                            if (index < 0 || cursor.isNull(index)) -1L else cursor.getLong(index)
                    } ?: error("파일 정보를 읽을 수 없어요.")
                    val root = MediaFiles.directory(app)
                    val name = raw ?: error("파일 이름을 확인할 수 없어요.")
                    val safe = unique(root, name)
                    if (mode == Mode.LINK) {
                        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        val data = JSONObject().put("uri",uri.toString()).put("name",safe.name)
                            .put("size",size).put("added",System.currentTimeMillis())
                        check(prefs(app).edit().putString(UUID.randomUUID().toString(),data.toString()).commit())
                    } else {
                        resolver.openInputStream(uri)?.use { copy(root, name, size, it) }
                            ?: error("원본을 열 수 없어요.")
                        if (mode == Mode.MOVE) {
                            val deleted = size > 0 && runCatching {
                                DocumentsContract.deleteDocument(resolver, uri)
                            }.getOrDefault(false)
                            if (!deleted) retained++ else if (existing != null) remove(app, existing)
                        }
                    }
                    added++
                } catch (e: Exception) {
                    failed++
                    reason = when (e) {
                        is SecurityException -> "파일 접근 권한을 확인하세요."
                        is IllegalArgumentException, is IllegalStateException -> e.message.orEmpty().take(80)
                        else -> "저장 공간과 원본 파일을 확인하세요."
                    }
                }
            }
            android.os.Handler(app.mainLooper).post {
                done(buildString {
                    append("보관함에 ${added}개 추가")
                    if (retained > 0) append("\n${retained}개는 복사만 하고 원본을 남겼어요.")
                    if (skipped > 0) append("\n이미 연결됨 ${skipped}개")
                    if (failed > 0) append("\n실패 ${failed}개 · $reason")
                })
            }
        }
    }
}
