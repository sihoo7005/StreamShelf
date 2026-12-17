package dev.streamshelf.app

import org.json.JSONObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/**
 * Chzzk's public VOD API. Does not invoke yt-dlp's DASH parser.
 * Only handles playable, unprotected media addresses returned by the official API.
 */
object ChzzkVodResolver {
    data class Variant(val height: Int, val url: String, val bandwidth: Long?, val transport: Transport)
    enum class Transport { MP4, HLS }
    data class Catalog(val videoNo: String, val title: String, val durationSeconds: Double, val variants: List<Variant>)
    data class Selection(val title: String, val videoNo: String, val variant: Variant,
                         val estimatedBytes: Long?, val exactSize: Boolean, val availableHeights: List<Int>,
                         val durationSeconds: Double)

    class Unavailable(message: String) : Exception(message)

    private const val MAX_RESPONSE = 3 * 1024 * 1024
    private val qualityLimits = intArrayOf(Int.MAX_VALUE, 1080, 720, 480, 360)

    fun select(variants: List<Variant>, quality: Int): Variant? {
        val limit = qualityLimits[quality.coerceIn(0, qualityLimits.lastIndex)]
        return variants.filter { it.height <= limit }
            .maxWithOrNull(compareBy<Variant> { it.height }
                .thenBy { if (it.transport == Transport.MP4) 1 else 0 }
                .thenBy { it.bandwidth ?: 0 })
    }

    fun estimatedBytes(bitrate: Long?, seconds: Double): Long? {
        if (bitrate == null || bitrate <= 0 || !seconds.isFinite() || seconds <= 0) return null
        val result = bitrate.toDouble() * seconds / 8.0
        return result.takeIf { it.isFinite() && it < Long.MAX_VALUE }?.toLong()
    }

    /**
     * Android's XML parser does not consistently implement Xerces feature URIs.
     * Reject DTD/entity declarations before parsing, then apply optional hardening
     * only when available. All external entity requests are rejected as well.
     */
    fun parseDashManifest(xml: String, manifestUrl: String): List<Variant> {
        if (Regex("<!\\s*(?:DOCTYPE|ENTITY)\\b", RegexOption.IGNORE_CASE).containsMatchIn(xml))
            throw Unavailable("DASH 재생 목록에 허용되지 않은 XML 선언이 있습니다.")
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { isXIncludeAware = false }
            // Unsupported SAX/Xerces features must not abort playback on Android.
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ ->
            throw org.xml.sax.SAXException("External XML entities are disabled")
        }
        val document = builder.parse(InputSource(StringReader(xml)))
        val reps = document.getElementsByTagNameNS("*", "Representation")
        val found = mutableListOf<Variant>()
        for (i in 0 until reps.length) {
            val rep = reps.item(i) as? Element ?: continue
            val adaptation = rep.parentNode as? Element ?: continue
            val mime = rep.getAttribute("mimeType").ifBlank { adaptation.getAttribute("mimeType") }
            if (mime != "video/mp4") continue // segmented DASH/SEA are not standalone MP4 files
            if (hasProtection(rep) || hasProtection(adaptation)) continue
            val width = rep.getAttribute("width").toIntOrNull()
                ?: adaptation.getAttribute("width").toIntOrNull() ?: continue
            val height = rep.getAttribute("height").toIntOrNull()
                ?: adaptation.getAttribute("height").toIntOrNull() ?: continue
            if (width <= 0 || height <= 0) continue
            val address = firstBaseUrl(rep) ?: firstBaseUrl(adaptation) ?: continue
            val url = runCatching { URI(manifestUrl).resolve(address).toString() }.getOrNull() ?: continue
            if (!isAllowedMediaUrl(url)) continue
            val bandwidth = rep.getAttribute("bandwidth").toLongOrNull()
                ?: adaptation.getAttribute("bandwidth").toLongOrNull()
            found += Variant(minOf(width, height), url, bandwidth, Transport.MP4)
        }
        return found.distinctBy { it.height to it.url }
    }

    private fun firstBaseUrl(element: Element): String? {
        val children = element.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node.localName == "BaseURL")
                return node.textContent.trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun hasProtection(element: Element): Boolean {
        val children = element.childNodes
        for (i in 0 until children.length)
            if (children.item(i).localName == "ContentProtection") return true
        return false
    }

    /** Public CDN content only, never private network or non-HTTPS schemes. */
    fun isAllowedMediaUrl(raw: String): Boolean {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443)) return false
        val host = uri.host?.lowercase() ?: return false
        val naverOwned = listOf("pstatic.net", "naver.com", "naver.net", "navercloud.com")
            .any { host == it || host.endsWith(".$it") }
        val naverVodAkamai = Regex("^[a-z0-9-]+-naver-vod\\.akamaized\\.net$").matches(host)
        return naverOwned || naverVodAkamai
    }

    fun resolve(url: String, quality: Int, check: () -> Unit = {}): Selection {
        val catalog = catalog(url, check)
        check()
        val picked = select(catalog.variants, quality)
            ?: throw Unavailable("선택한 화질의 공개 영상 파일이 없어요. 화질을 높여 보세요.")
        val headSize = if (picked.transport == Transport.MP4) probeSize(picked.url, check) else null
        check()
        val estimate = headSize ?: estimatedBytes(picked.bandwidth, catalog.durationSeconds)
        return Selection(catalog.title, catalog.videoNo, picked, estimate,
            exactSize = headSize != null, availableHeights = catalog.variants.map { it.height }.distinct().sortedDescending(),
            durationSeconds = catalog.durationSeconds)
    }

    private fun catalog(url: String, check: () -> Unit): Catalog {
        val id = PlatformRouter.chzzkVodId(url) ?: throw Unavailable("치지직 VOD 주소를 입력해 주세요.")
        val json = JSONObject(getText("https://api.chzzk.naver.com/service/v2/videos/$id", check = check))
        val content = json.optJSONObject("content") ?: throw Unavailable("치지직 VOD 정보를 불러올 수 없어요.")
        if (content.optBoolean("adult") || content.optString("membershipBenefitType") == "MEMBER_ONLY")
            throw Unavailable("이 VOD는 시청 권한이 필요합니다. 앱에서는 접근 제한을 우회하지 않습니다.")
        val title = content.optString("videoTitle").ifBlank { "치지직 영상 $id" }
        val duration = content.optDouble("duration", 0.0)
        val videoId = content.optString("videoId")
        val key = content.optString("inKey")
        val encryption = content.optString("encryptionType")
        if (encryption.isNotBlank() && encryption != "null")
            throw Unavailable("보호된 영상 형식은 지원하지 않습니다.")

        if (videoId.isNotBlank() && key.isNotBlank() && key != "null") {
            val manifestUrl = "https://apis.naver.com/neonplayer/vodplay/v2/playback/" +
                java.net.URLEncoder.encode(videoId, "UTF-8") + "?key=" +
                java.net.URLEncoder.encode(key, "UTF-8")
            val dash = getText(manifestUrl, "application/dash+xml", check)
            val variants = parseDashManifest(dash, manifestUrl)
            if (variants.isNotEmpty()) return Catalog(id, title, duration, variants)
        }

        // Newly ended broadcasts sometimes have an HLS playback manifest before MP4 encoding completes.
        val playback = content.optString("liveRewindPlaybackJson")
        if (playback.isNotBlank() && playback != "null") {
            val media = JSONObject(playback).optJSONArray("media")
            if (media != null) for (i in 0 until media.length()) {
                val entry = media.optJSONObject(i) ?: continue
                val path = entry.optString("path")
                if (entry.optString("protocol") == "HLS" && isAllowedMediaUrl(path)) {
                    val tracks = entry.optJSONArray("encodingTrack")
                    val variants = mutableListOf<Variant>()
                    if (tracks != null) for (j in 0 until tracks.length()) {
                        val track = tracks.optJSONObject(j) ?: continue
                        val w = track.optInt("videoWidth")
                        val h = track.optInt("videoHeight")
                        if (w > 0 && h > 0) {
                            val rate = track.optLong("videoBitRate") + track.optLong("audioBitRate")
                            variants += Variant(minOf(w, h), path, rate.takeIf { it > 0 }, Transport.HLS)
                        }
                    }
                    if (variants.isNotEmpty()) return Catalog(id, title, duration, variants)
                }
            }
        }
        throw Unavailable("다운로드 가능한 공개 MP4/HLS 스트림을 찾지 못했습니다.")
    }

    fun probeSize(url: String, check: () -> Unit = {}): Long? = runCatching {
        val conn = open(url, "HEAD", check = check)
        try {
            if (conn.responseCode in 200..299)
                conn.getHeaderFieldLong("Content-Length", -1).takeIf { it > 0 }
            else null
        } finally { conn.disconnect() }
    }.getOrNull()

    /** Caller closes/disconnects this connection. */
    fun open(url: String, method: String = "GET", accept: String = "*/*", range: String? = null,
             check: () -> Unit = {}): HttpURLConnection {
        if (!isAllowedMediaUrl(url)) throw Unavailable("허용되지 않은 영상 서버 주소입니다.")
        var current = url
        repeat(5) {
            check()
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Mozilla/5.0 StreamShelf/0.6")
                setRequestProperty("Accept", accept)
                setRequestProperty("Accept-Encoding", "identity")
                if (range != null) setRequestProperty("Range", range)
            }
            val status = conn.responseCode
            if (status !in 300..399) return conn
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            if (location.isNullOrBlank()) throw Unavailable("영상 서버의 이동 주소가 없습니다.")
            val next = URI(current).resolve(location).toString()
            if (!isAllowedMediaUrl(next)) throw Unavailable("허용되지 않은 영상 서버로 이동했어요.")
            current = next
        }
        throw Unavailable("영상 서버 리다이렉트가 너무 많습니다.")
    }

    private fun getText(url: String, accept: String = "application/json", check: () -> Unit = {}): String {
        val conn = open(url, accept = accept, check = check)
        return try {
            if (conn.responseCode !in 200..299)
                throw Unavailable("치지직 서버 응답 오류 (HTTP ${conn.responseCode})")
            val contentType = conn.contentType.orEmpty()
            if (contentType.contains("text/html"))
                throw Unavailable("영상 정보 대신 웹페이지가 반환되었어요.")
            conn.inputStream.use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val bytes = ByteArray(16_384)
                while (true) {
                    check()
                    val n = stream.read(bytes)
                    if (n < 0) break
                    if (output.size() + n > MAX_RESPONSE) throw Unavailable("치지직 재생 정보가 너무 큽니다.")
                    output.write(bytes, 0, n)
                }
                output.toString("UTF-8")
            }
        } finally { conn.disconnect() }
    }
}
