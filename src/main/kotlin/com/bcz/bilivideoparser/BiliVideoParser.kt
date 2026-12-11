package com.bcz.bilivideoparser

import com.google.gson.Gson
import kotlinx.coroutines.*
import kotlinx.coroutines.async
import net.mamoe.mirai.console.command.CommandManager
import net.mamoe.mirai.console.plugin.jvm.JvmPluginDescription
import net.mamoe.mirai.console.plugin.jvm.KotlinPlugin
import net.mamoe.mirai.contact.Group
import net.mamoe.mirai.event.events.GroupMessageEvent
import net.mamoe.mirai.event.globalEventChannel
import net.mamoe.mirai.message.data.content
import net.mamoe.mirai.utils.ExternalResource.Companion.toExternalResource
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Paths
import javax.imageio.ImageIO
import com.google.gson.JsonParser
import java.util.concurrent.ConcurrentHashMap



object BiliVideoParser : KotlinPlugin(
    JvmPluginDescription(
        id = "com.bcz.bilivideoparser",
        name = "BiliVideoParser",
        version = "2.4.2"
    ) {
        author("Bcz")
    }
) {
    internal val biliHttp by lazy { BiliHttpClient({ Config.bilibiliCookie }, { logger.warning(it) }) }
    private val biliApi by lazy { BiliApiClient(warning = { logger.warning(it) }, http = biliHttp) }
    internal val biliLogin by lazy {
        BiliLoginService(biliHttp, BiliLoginStore(File(dataFolder, "bilibili-session.json")), this, dataFolder) { logger.warning(it) }
    }

    // 冷却缓存
    private val parseCache = ConcurrentHashMap<String, Long>()

    // 检查是否处于冷却中的函数
    private fun isRateLimited(id: String, type: String): Boolean {
        //  30 秒冷却
        val cooldownMillis = 30_000L

        val currentTime = System.currentTimeMillis()
        val lastParsedTime = parseCache[id]

        if (lastParsedTime != null && (currentTime - lastParsedTime) < cooldownMillis) {
            logger.info("[$type] ID: $id 仍在 30 秒解析冷却中，已跳过。")
            return true // 处于冷却中
        }

        // 更新时间戳并允许解析
        parseCache[id] = currentTime
        return false
    }


    val DOWNLOAD_DIR = Paths.get("bilidownload").toFile().apply {
        if (!exists()) mkdirs()
    }
    private fun cleanupOldFiles() {
        val files = DOWNLOAD_DIR.listFiles()
        files?.forEach {
            if (it.exists() && it.isFile) {
                if (!it.delete()) {
                    logger.warning("无法删除文件: ${it.name}")
                }
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun startAutoCleanupJob() {
        GlobalScope.launch {
            while (true) {
                try {
                    cleanupOldFiles()
                    logger.info("定时清理已执行")
                } catch (e: Exception) {
                    logger.error("定时清理任务异常: ${e.message}")
                }
                delay(24 * 60 * 60 * 1000) // 每24小时执行一次
            }
        }
    }

    private data class VideoReference(val bvId: String, val page: Int = 1) {
        val rateLimitKey: String
            get() = if (page > 1) "$bvId:p$page" else bvId

        fun longUrl(): String {
            return "https://www.bilibili.com/video/$bvId" + if (page > 1) "?p=$page" else ""
        }
    }

    // Bilibili bvids are 12 chars: BV1 + 9 chars from Bilibili's base58 alphabet.
    private const val BV_ID_ALPHABET = "FcwAPNKTMug3GV5Lj7EJnHpWsx4tb8haYeviqBz6rkCy12mUSDQX9RdoZf"
    private val BV_ID_REGEX = Regex("""(?<![0-9A-Za-z])[Bb][Vv]1[$BV_ID_ALPHABET]{9}(?![0-9A-Za-z])""")
    private val BILIBILI_VIDEO_URL_REGEX =
        Regex("""https?://(www\.)?bilibili\.com/video/[Bb][Vv]1[$BV_ID_ALPHABET]{9}(?=$|[^0-9A-Za-z])(?:[/?#][^\s"]*)?""")

    private fun normalizeBvId(bvId: String): String {
        return "BV" + bvId.substring(2)
    }

    private fun resolveRedirectUrl(url: String): String? {
        return try {
            var currentUrl = url
            repeat(5) {
                val connection = URL(currentUrl).openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.setRequestProperty("User-Agent", BiliApiClient.USER_AGENT)
                connection.setRequestProperty("Referer", "https://www.bilibili.com/")
                connection.connect()
                val location = connection.getHeaderField("Location")
                connection.disconnect()

                if (location.isNullOrBlank()) {
                    return currentUrl
                }

                currentUrl = URL(URL(currentUrl), location).toString()
                if (!currentUrl.contains("b23.tv/")) {
                    return currentUrl
                }
            }
            currentUrl
        } catch (e: Exception) {
            logger.warning("解析短链接跳转失败: ${e.message}")
            null
        }
    }

    private fun extractPageNumberFromUrl(url: String): Int {
        val normalized = url
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        return Regex("""[?&]p=(\d+)""")
            .find(normalized)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: 1
    }

    private fun extractVideoReferenceFromUrl(url: String): VideoReference? {
        return try {
            val normalized = url.replace("\\/", "/")
            val directMatch = BV_ID_REGEX.find(normalized)
            if (directMatch != null) {
                return VideoReference(normalizeBvId(directMatch.value), extractPageNumberFromUrl(normalized))
            }

            if (normalized.contains("b23.tv/")) {
                val shortUrl = extractBilibiliUrlFromText(normalized) ?: normalized
                val realUrl = resolveRedirectUrl(shortUrl) ?: return null
                val bvIdMatch = BV_ID_REGEX.find(realUrl) ?: return null
                val resolvedPage = extractPageNumberFromUrl(realUrl)
                val shortUrlPage = extractPageNumberFromUrl(shortUrl)
                return VideoReference(
                    bvId = normalizeBvId(bvIdMatch.value),
                    page = if (resolvedPage > 1) resolvedPage else shortUrlPage
                )
            }
            null
        } catch (e: Exception) {
            logger.warning("提取视频ID失败: ${e.message}")
            null
        }
    }

    data class VideoDetails(
        val title: String,
        val desc: String,
        val owner: Owner,
        val stat: Stat,
        val pic: String, // 封面图 URL
        val duration: Int, // 视频时长（秒）
        val cid: Long, // 默认分P的 cid
        val pages: List<Page>? // 分P列表，用于按 p 参数选择对应 cid
    ) {
        data class Page(
            val cid: Long,
            val page: Int,
            val part: String?,
            val duration: Int
        )

        data class Owner(val name: String)
        data class Stat(
            val view: Int,
            val danmaku: Int,
            val reply: Int,
            val favorite: Int,
            val coin: Int,
            val share: Int,
            val like: Int
        )
    }

    private fun getVideoDetails(bvId: String): VideoDetails {
        return Gson().fromJson(biliApi.getVideoData(bvId), VideoDetails::class.java)
    }

    private fun VideoDetails.selectedPage(pageNumber: Int): VideoDetails.Page? {
        val pageList = pages.orEmpty()
        return pageList.firstOrNull { it.page == pageNumber } ?: pageList.getOrNull(pageNumber - 1)
    }

    private fun VideoDetails.selectedCid(pageNumber: Int): Long {
        return selectedPage(pageNumber)?.cid ?: cid
    }

    private fun VideoDetails.selectedDuration(pageNumber: Int): Int {
        return selectedPage(pageNumber)?.duration ?: duration
    }

    private fun VideoDetails.selectedTitle(pageNumber: Int): String {
        val page = selectedPage(pageNumber)
        val part = page?.part?.takeIf { it.isNotBlank() }
        return if (part != null && pages.orEmpty().size > 1) {
            "$title - P${page.page} $part"
        } else {
            title
        }
    }

    private fun VideoDetails.pageCount(): Int {
        return pages?.size ?: 1
    }


    private fun downloadThumbnail(url: String): File? {
        val rawImageFile = File(DOWNLOAD_DIR, "raw_thumbnail_${url.hashCode()}.img")
        val jpgFile = File(DOWNLOAD_DIR, "thumbnail_${url.hashCode()}.jpg")

        try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            connection.connect()

            if (connection.responseCode != 200) {
                logger.error("封面图下载失败: HTTP ${connection.responseCode}")
                return null
            }

            connection.inputStream.use { input ->
                rawImageFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            val originalImage = ImageIO.read(rawImageFile)
            if (originalImage == null) {
                logger.error("无法解码封面图")
                rawImageFile.delete()
                return null
            }

            val rgbImage = BufferedImage(originalImage.width, originalImage.height, BufferedImage.TYPE_INT_RGB)
            val graphics = rgbImage.createGraphics()
            graphics.color = Color.WHITE
            graphics.fillRect(0, 0, originalImage.width, originalImage.height)
            graphics.drawImage(originalImage, 0, 0, null)
            graphics.dispose()

            val success = ImageIO.write(rgbImage, "jpg", jpgFile)
            if (!success) {
                logger.error("封面图转JPG失败")
                rawImageFile.delete()
                jpgFile.delete()
                return null
            }

            rawImageFile.delete()
            return jpgFile
        } catch (e: Exception) {
            logger.error("封面图处理失败: ${e.message}")
            rawImageFile.delete()
            jpgFile.delete()
            return null
        }
    }

    private fun generateDefaultThumbnail(): File {
        val defaultThumb = File(DOWNLOAD_DIR, "default_thumbnail.jpg")
        if (!defaultThumb.exists()) {
            try {
                val width = 1656
                val height = 931
                val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
                val graphics = image.createGraphics()
                graphics.color = Color.BLACK
                graphics.fillRect(0, 0, width, height)
                graphics.dispose()

                ImageIO.write(image, "jpg", defaultThumb)
            } catch (e: Exception) {
                logger.error("生成默认缩略图失败: ${e.message}")
            }
        }
        return defaultThumb
    }

    private suspend fun sendStandaloneThumbnailMessage(group: Group, thumbnailUrl: String?): Boolean {
        val url = thumbnailUrl?.takeIf { it.isNotBlank() } ?: return false

        var thumbnailFile: File? = null
        var thumbnailResource: net.mamoe.mirai.utils.ExternalResource? = null
        var sent = false

        try {
            val downloadedThumbnail = withContext(Dispatchers.IO) {
                downloadThumbnail(url)
            }

            if (downloadedThumbnail == null) {
                logger.warning("封面图下载失败，已跳过发送")
            } else {
                thumbnailFile = downloadedThumbnail
                val resource = downloadedThumbnail.toExternalResource("jpg")
                thumbnailResource = resource
                withTimeout(5000) {
                    val imageMessage = group.uploadImage(resource)
                    group.sendMessage(imageMessage)
                }
                sent = true
            }
        } catch (e: Exception) {
            logger.warning("封面图发送失败: ${e.message}")
        } finally {
            withContext(Dispatchers.IO) {
                try {
                    thumbnailResource?.close()
                } catch (e: Exception) {
                    logger.warning("关闭缩略图资源失败: ${e.message}")
                }
                try {
                    thumbnailFile?.delete()
                } catch (e: Exception) {
                    logger.warning("删除封面图临时文件失败: ${e.message}")
                }
            }
        }

        return sent
    }

    private suspend fun sendShortVideoMessage(
        group: Group,
        videoFile: File,
        thumbnailUrl: String? = null,
        sendThumbnailSeparately: Boolean = Config.enableThumbnail
    ) {
        if (!videoFile.exists()) {
            logger.warning("视频文件不存在: ${videoFile.name}")
            return
        }

        var thumbnailFile: File? = null
        var videoResource: net.mamoe.mirai.utils.ExternalResource? = null
        var thumbnailResource: net.mamoe.mirai.utils.ExternalResource? = null

        try {
            val resolvedThumbnailUrl = thumbnailUrl?.takeIf { it.isNotBlank() }
            val thumbnailJob = async(Dispatchers.IO) {
                if (resolvedThumbnailUrl != null) {
                    try {
                        downloadThumbnail(resolvedThumbnailUrl)
                    } catch (e: Exception) {
                        logger.warning("封面图下载失败: ${e.message}")
                        null
                    }
                } else null
            }

            val videoResourceJob = async(Dispatchers.IO) {
                try {
                    videoFile.toExternalResource("mp4")
                } catch (e: Exception) {
                    logger.error("视频资源准备失败: ${e.message}")
                    null
                }
            }

            thumbnailFile = thumbnailJob.await()
            val thumbnailToUse = thumbnailFile ?: generateDefaultThumbnail()
            val preparedThumbnailResource = thumbnailToUse.toExternalResource("jpg")
            thumbnailResource = preparedThumbnailResource
            val preparedVideoResource = videoResourceJob.await()

            if (preparedVideoResource == null) {
                logger.error("视频资源准备失败")
                return
            }
            videoResource = preparedVideoResource

            if (sendThumbnailSeparately && thumbnailFile != null) {
                try {
                    withTimeout(5000) {
                        val imageMessage = group.uploadImage(preparedThumbnailResource)
                        group.sendMessage(imageMessage)
                    }
                } catch (e: Exception) {
                    logger.warning("封面图发送失败，继续发送视频: ${e.message}")
                }
            }

            try {
                withTimeout(30000) {
                    val shortVideo = group.uploadShortVideo(preparedThumbnailResource, preparedVideoResource, videoFile.name)
                    group.sendMessage(shortVideo)
                    logger.info("✅ 视频发送成功: ${videoFile.name}")
                }
            } catch (e: Exception) {
                if (e.message?.contains("timeout", ignoreCase = true) == true ||
                    e.message?.contains("Timed out", ignoreCase = true) == true) {
                    logger.warning("视频发送超时，但可能已成功发送: ${e.message}")
                } else {
                    logger.error("视频发送失败: ${e.message}")
                }
            }

        } catch (e: Exception) {
            logger.error("视频发送过程异常: ${e.message}")
        } finally {
            withContext(Dispatchers.IO) {
                try {
                    videoResource?.close()
                } catch (e: Exception) {
                    logger.warning("关闭视频资源失败: ${e.message}")
                }
                try {
                    thumbnailResource?.close()
                } catch (e: Exception) {
                    logger.warning("关闭缩略图资源失败: ${e.message}")
                }
            }

            withContext(Dispatchers.IO) {
                delay(2000)
                try {
                    videoFile.delete()
                    thumbnailFile?.delete()
                } catch (e: Exception) {
                    logger.warning("删除临时文件失败: ${e.message}")
                }
            }
        }
    }

    private suspend fun GroupMessageEvent.handleMiniAppMessage() {
        val jsonData = Gson().fromJson(message.content, MiniAppJsonData::class.java)
        if (jsonData.app == "com.tencent.miniapp_01" &&
            jsonData.meta.detail_1.appid == "1109937557") {

            val shortUrl = jsonData.meta.detail_1.qqdocurl
            if (handleBilibiliUrl(shortUrl, message.content)) {
                return
            }
        }

        val fallbackUrl = extractBilibiliUrlFromText(message.content)
        if (!fallbackUrl.isNullOrBlank()) {
            handleBilibiliUrl(fallbackUrl, message.content)
        }
    }

    private suspend fun GroupMessageEvent.handleOfficialMiniAppCard(rawText: String): Boolean {
        val card = QqMiniAppCardParser.parse(rawText) ?: return false
        if (!QqMiniAppCardParser.isBilibiliCard(card)) return false

        if (!card.url.isNullOrBlank() && handleBilibiliUrl(card.url)) {
            return true
        }

        val title = QqMiniAppCardParser.effectiveTitle(card) ?: return false
        val searchRateKey = "miniapp:$title"
        if (isRateLimited(searchRateKey, "MiniApp")) {
            return true
        }

        logger.info("检测到 QQ 官方 B站小程序卡片，尝试按标题反查 BV 号: $title")
        val bvId = try {
            withContext(Dispatchers.IO) { biliApi.searchVideoByTitle(title) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            parseCache.remove(searchRateKey)
            logger.warning("QQ 官方 B站小程序标题反查异常: ${e.message}")
            return false
        }

        if (bvId == null) {
            logger.warning("QQ 官方 B站小程序卡片未能按标题匹配到对应视频: $title")
            return false
        }

        logger.info("QQ 官方 B站小程序卡片标题反查成功: $title -> $bvId")
        val video = VideoReference(normalizeBvId(bvId))
        handleParsedBVId(group, video, video.longUrl(), sender.id)
        return true
    }

    private suspend fun GroupMessageEvent.handleBilibiliUrl(url: String, qqAppJson: String? = null): Boolean {
        val originalLink = extractBilibiliUrlFromText(url) ?: url
        // Resolve a short link once, before routing to a video, article or dynamic parser.
        val resolvedUrl = withContext(Dispatchers.IO) {
            if (originalLink.contains("b23.tv/")) resolveRedirectUrl(originalLink) else originalLink
        } ?: return false
        val dynamicId = BiliDynamicParser.extractDynamicIdFromAnyUrl(resolvedUrl)
        if (dynamicId != null) {
            if (isRateLimited(dynamicId, "Dynamic")) return true
            val dynamicResult = withContext(Dispatchers.IO) { BiliDynamicParser.parseDynamic(resolvedUrl, qqAppJson) }
            if (dynamicResult != null) {
                BiliDynamicParser.sendDynamicMessage(group, dynamicResult)
                return true
            }
            parseCache.remove(dynamicId)
            group.sendMessage("❌ 动态解析失败或内容暂不可见，请稍后重试。")
            return true
        }

        val articleId = BiliArticleParser.extractArticleIdFromAnyUrl(resolvedUrl)
        if (articleId != null) {
            if (isRateLimited("cv$articleId", "Article")) return true
            val articleResult = withContext(Dispatchers.IO) { BiliArticleParser.parseArticle(resolvedUrl, qqAppJson) }
            if (articleResult != null) {
                sendArticleMessage(group, articleResult)
                return true
            }
            group.sendMessage("❌ 解析专栏失败或专栏不存在")
            return true
        }

        val video = extractVideoReferenceFromUrl(resolvedUrl)
        if (video != null) {
            val videoLink = if (Config.useShortLink) originalLink else video.longUrl()
            handleParsedBVId(group, video, videoLink, sender.id)
            return true
        }

        return false
    }

    suspend fun sendArticleMessage(group: Group, result: BiliArticleParser.BiliArticleResult) {
        val sb = StringBuilder()
        sb.appendLine("【B站专栏】")
        sb.appendLine("作者: ${result.authorName}")
        sb.appendLine("标题：${result.title}")
        if (result.summary.isNotBlank()) {
            sb.appendLine("内容：${result.summary}")
        }
        sb.appendLine(result.jumpUrl)
        group.sendMessage(sb.toString().trim())
    }

    private fun extractBilibiliUrlFromText(text: String): String? {
        val normalized = text.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        val regex = Regex("""https?://(?:(?:www|m|t)\.)?(?:bilibili\.com|b23\.tv)/[^\s\"]+""")
        return regex.find(normalized)?.value
    }

    private suspend fun GroupMessageEvent.handleLinkMessage(shortUrl: String) {
        val video = extractVideoReferenceFromUrl(shortUrl)
        if (video == null) {
            logger.warning("短链接未解析到有效 BV 号: $shortUrl")
            return
        }
        val videoLink = if (Config.useShortLink) shortUrl else video.longUrl()


        handleParsedBVId(group, video, videoLink, sender.id)
    }

    // 原生签名 API 优先，保留第三方备用解析。
    private suspend fun proceedToDownload(
        group: Group,
        video: VideoReference,
        details: VideoDetails?,
        sendThumbnailSeparately: Boolean = Config.enableThumbnail
    ) {
        val tempVideoFile = File(DOWNLOAD_DIR, "downloaded_video_${video.bvId}_p${video.page}_api.mp4")
        var success = false
        var videoUrl: String?

        // --- 方案 B: 原生 API
        val cid = details?.selectedCid(video.page)
        if (cid != null) {
            try {
                // 在 IO 线程中执行网络请求
                val requestedQuality = Config.videoQuality.toIntOrNull() ?: 16
                val muxer = FfmpegMuxer(Config.ffmpegPath.ifBlank { "ffmpeg" })
                val allowDash = withContext(Dispatchers.IO) { requestedQuality > 16 && muxer.available() }
                val playback = withContext(Dispatchers.IO) {
                    biliApi.getPlayback(video.bvId, cid, Config.videoQuality, allowDash)
                }
                if (playback.quality < requestedQuality) {
                    val reason = if (!allowDash && requestedQuality > 64) "未检测到 FFmpeg，高画质 DASH 需要安装 FFmpeg；" else ""
                    group.sendMessage("${reason}所选 ${VideoQuality.name(requestedQuality)} 不可用，本次使用 ${VideoQuality.name(playback.quality)}。")
                }
                withContext(Dispatchers.IO) {
                    if (playback.dash) {
                        val videoTrack = File.createTempFile("${video.bvId}-p${video.page}-", ".video.m4s", DOWNLOAD_DIR)
                        var audioTrack: File? = null
                        try {
                            downloadFromMirrors(playback.videoUrls, videoTrack, video.longUrl())
                            if (playback.audioUrls.isNotEmpty()) {
                                audioTrack = File.createTempFile("${video.bvId}-p${video.page}-", ".audio.m4s", DOWNLOAD_DIR)
                                downloadFromMirrors(playback.audioUrls, audioTrack!!, video.longUrl())
                            }
                            muxer.mux(videoTrack, audioTrack, tempVideoFile)
                        } finally {
                            videoTrack.delete()
                            audioTrack?.delete()
                        }
                    } else {
                        downloadFromMirrors(playback.videoUrls, tempVideoFile, video.longUrl())
                    }
                }
                success = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("❌ [方案B] 原生 API 失败: ${e.message}")
                // 捕获异常，继续执行方案 A
            }
        } else {
            logger.warning("⚠️ [方案B] 跳过：未能获取到视频 CID。")
        }


        // --- 方案 A: 第三方 API (备用) ---
        if (!success) {
            if (video.page > 1) {
                logger.warning("⚠️ [方案A] 分P视频跳过备用 API，避免备用接口忽略 p 参数后误下载 P1。")
            } else {
                logger.info("🚀 [方案A] 方案B失败，正在启动备用 API  解析...")
                try {
                    videoUrl = withContext(Dispatchers.IO) {
                        downloadWithFallbackApi(video.bvId, Config.videoQuality)
                    }

                    if (videoUrl != null) {
                        logger.info("✅ [方案A] API 解析成功，正在下载视频...")
                        withContext(Dispatchers.IO) {
                            downloadVideoFile(videoUrl, tempVideoFile, video.longUrl())
                        }
                        success = true
                    } else {
                        logger.error("❌ [方案A] 备用 API 解析失败: 未找到 video.url")
                    }
                } catch (e: Exception) {
                    logger.error("❌ [方案A] 备用 API 失败: ${e.message}")
                }
            }
        }

        // 最终处理
        if (success && tempVideoFile.exists() && tempVideoFile.length() > 0) {
            val fileSizeMB = tempVideoFile.length() / (1024 * 1024)
            logger.info("✅ 视频下载完成 (${fileSizeMB}MB)，正在发送...")
            sendShortVideoMessage(group, tempVideoFile, details?.pic, sendThumbnailSeparately)
        } else {
            logger.error("❌ 所有下载方案均失败。")
            group.sendMessage("❌ 视频下载失败 (所有方案均已尝试)。")
        }
    }

    // 方案A的实现 (injahow)
    private fun downloadWithFallbackApi(bvId: String, quality: String): String? {
        val apiUrl = "https://api.injahow.cn/bparse/?bv=$bvId&q=$quality&format=mp4&otype=json"

        logger.info("[方案A] 正在请求 injahow API: $apiUrl")

        try {
            val connection = URL(apiUrl).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                logger.error("[方案A] API 解析失败: HTTP ${connection.responseCode}")
                return null
            }

            val response = connection.inputStream.bufferedReader(Charsets.UTF_8).readText()
            connection.disconnect()

            val json = JsonParser.parseString(response).asJsonObject

            if (json.has("code") && json["code"].asInt == 0 && json.has("data")) {
                val data = json["data"].asJsonObject
                return data["url"]?.asString
            }
            logger.error("[方案A] API 解析失败: ${json["msg"]?.asString ?: "未知错误"}")
            return null
        } catch (e: Exception) {
            logger.error("[方案A] API 异常: ${e.message}")
            return null
        }
    }

    // 统一的视频文件下载函数
    private fun downloadFromMirrors(urls: List<String>, destination: File, referer: String) {
        var lastFailure: IOException? = null
        for (url in urls) {
            try {
                downloadVideoFile(url, destination, referer)
                return
            } catch (e: IOException) {
                lastFailure = e
                logger.warning("视频 CDN 下载失败，尝试备用地址: ${e.message}")
            }
        }
        throw lastFailure ?: IOException("没有可用的下载地址")
    }

    @Throws(Exception::class)
    private fun downloadVideoFile(videoUrl: String, destination: File, referer: String = "https://www.bilibili.com/") {
        val videoConnection = URL(videoUrl).openConnection() as HttpURLConnection
        try {
            videoConnection.connectTimeout = 15000
            videoConnection.readTimeout = 180000
            videoConnection.setRequestProperty("User-Agent", BiliApiClient.USER_AGENT)
            videoConnection.setRequestProperty("Referer", referer)
            if (videoConnection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP ${videoConnection.responseCode}")
            }
            val contentType = videoConnection.contentType.orEmpty()
            if (contentType.contains("text/") || contentType.contains("json")) {
                throw IOException("下载地址返回了 $contentType，未返回视频")
            }
            val expectedSize = videoConnection.contentLengthLong
            videoConnection.inputStream.use { input ->
                destination.outputStream().use { output -> input.copyTo(output) }
            }
            if (destination.length() == 0L || (expectedSize >= 0 && destination.length() != expectedSize)) {
                throw IOException("视频文件为空或下载不完整")
            }
        } catch (e: Exception) {
            destination.delete()
            throw e
        } finally {
            videoConnection.disconnect()
        }
    }


    private suspend fun waitForUserReply(group: Group, userId: Long, timeoutMillis: Long = 30000): String? {
        return try {
            val deferred = CompletableDeferred<String?>()
            val subscription = globalEventChannel().subscribeAlways<GroupMessageEvent> {
                if (it.group.id == group.id && it.sender.id == userId) {
                    deferred.complete(it.message.contentToString())
                }
            }

            withTimeout(timeoutMillis) {
                deferred.await()
            }.also {
                subscription.complete()
            }
        } catch (e: TimeoutCancellationException) {
            null
        }
    }


    private suspend fun handleParsedBVId(group: Group, video: VideoReference, videoLink: String, senderId: Long) {
        if (isRateLimited(video.rateLimitKey, "Video")) {
            return // 处于冷却中，停止执行
        }
        val details = try {
            withContext(Dispatchers.IO) { getVideoDetails(video.bvId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("获取视频详情失败: ${e.message}")
            parseCache.remove(video.rateLimitKey)
            val link = if (Config.enableSendLink) "\n链接: $videoLink" else ""
            group.sendMessage("❌ 获取视频详情失败，可能受到B站风控限制。请查看控制台日志；管理员可执行 /bvp login 更新登录会话。$link")
            return
        }
        val selectedPage = details.selectedPage(video.page)

        if (video.page > 1 && details.pages.orEmpty().isNotEmpty() && selectedPage == null) {
            group.sendMessage("❌ 未找到该视频的 P${video.page}，当前共 ${details.pageCount()}P。")
            return
        }

        var message = ""

        if (Config.enableDetailedInfo) {
            message += buildString {
                appendLine("【${details.selectedTitle(video.page)}】")
                if (details.pageCount() > 1) {
                    val currentPage = selectedPage?.page ?: video.page
                    appendLine("分P: P$currentPage/${details.pageCount()}")
                }
                appendLine("UP: ${details.owner.name}")
                appendLine("播放: ${details.stat.view}   弹幕: ${details.stat.danmaku}")
                appendLine("评论: ${details.stat.reply}   收藏: ${details.stat.favorite}")
                appendLine("投币: ${details.stat.coin}   分享: ${details.stat.share}")
                appendLine("点赞: ${details.stat.like}")
                appendLine("简介: ${details.desc}")
            }
        }

        if (Config.enableSendLink) {
            message += "\n链接: $videoLink"
        }

        if (message.isNotBlank()) {
            group.sendMessage(message)
        }

        val thumbnailUrl = details.pic.takeIf { it.isNotBlank() }
        val standaloneThumbnailSent = if (Config.enableThumbnail && thumbnailUrl != null) {
            sendStandaloneThumbnailMessage(group, thumbnailUrl)
        } else {
            false
        }

        if (Config.enableDownload) {
            val durationMinutes = details.selectedDuration(video.page) / 60.0
            if (Config.minimumDuration > 0 && durationMinutes < Config.minimumDuration) {
                logger.info("视频 (BV:${video.bvId}, P:${video.page}) 太短 ($durationMinutes min)，已跳过下载。")
                if (Config.minDurationTip.isNotBlank()) { //
                    group.sendMessage(Config.minDurationTip) //
                }
                return
            }
            if (Config.maximumDuration > 0 && durationMinutes > Config.maximumDuration) {
                logger.info("视频 (BV:${video.bvId}, P:${video.page}) 太长 ($durationMinutes min)，已跳过下载。")
                if (Config.maxDurationTip.isNotBlank()) { //
                    group.sendMessage(Config.maxDurationTip) //
                }
                return
            }
        }

        if (Config.enableDownload && video.bvId != "未知BV号") {
            if (Config.askBeforeDownload) {
                group.sendMessage("📦 是否下载并发送该视频？请回复 ‘下载’ 或 ‘是’（30秒内有效）")
                try {
                    val reply = waitForUserReply(group, senderId)
                    val keywords = listOf("下载", "是", "要")
                    if (keywords.any { reply?.contains(it) == true }) {
                        proceedToDownload(group, video, details, sendThumbnailSeparately = !standaloneThumbnailSent)
                    } else {
                        group.sendMessage("✅ 已忽略视频下载请求")
                    }
                } catch (e: TimeoutCancellationException) {
                    logger.info("⌛ 下载请求超时，已跳过下载")
                }
            } else {
                logger.info("🚀 自动下载模式，开始处理视频: ${video.bvId} P${video.page}")
                proceedToDownload(group, video, details, sendThumbnailSeparately = !standaloneThumbnailSent)
            }
        }
    }


    override fun onEnable() {
        logger.info("BiliVideoParser 插件已启用")

        Config.reload()
        biliLogin.restore()
        CommandManager.registerCommand(BiliVideoParserCommand)
        cleanupOldFiles()
        startAutoCleanupJob()

        globalEventChannel().subscribeAlways<GroupMessageEvent> {
            if (!Config.enableParsing) {
                return@subscribeAlways
            }

            if (!Config.isGroupAllowed(group.id)) {
                return@subscribeAlways
            }

            val rawText = message.content
            val miraiCode = message.serializeToMiraiCode()


            if (miraiCode.startsWith("[mirai:app")) {
                val content = message.content
                try {
                    val jsonStart = content.indexOf('{')
                    if (jsonStart != -1) {
                        val jsonStr = content.substring(jsonStart)
                        val json = JsonParser.parseString(jsonStr).asJsonObject

                        var bilibiliUrl: String? = null

                        if (json.has("meta") && json["meta"].asJsonObject.has("news")) {
                            val news = json["meta"].asJsonObject["news"].asJsonObject
                            bilibiliUrl = news["jumpUrl"]?.asString
                        }
                        else if (json.has("meta") && json["meta"].asJsonObject.has("detail_1")) {
                            val detail = json["meta"].asJsonObject["detail_1"].asJsonObject
                            bilibiliUrl = detail["qqdocurl"]?.asString
                        }

                        if (!bilibiliUrl.isNullOrBlank()) {
                            if (handleBilibiliUrl(bilibiliUrl, jsonStr)) {
                                return@subscribeAlways
                            }
                        } else {
                            handleMiniAppMessage()
                        }
                    }
                } catch (e: Exception) {
                    logger.warning("解析mirai:app消息异常: ${e.message}")
                    try {
                        handleMiniAppMessage()
                    } catch (e2: Exception) {
                        logger.warning("备用小程序解析方案也失败了: ${e2.message}")
                    }
                }
            } else {
                if (handleBilibiliUrl(rawText)) {
                    return@subscribeAlways
                }

                val b23Regex = Regex("""https?://(www\.)?b23\.tv/[A-Za-z0-9]+(?:[/?#][^\s"]*)?""")

                val b23Match = b23Regex.find(rawText)
                val longMatch = BILIBILI_VIDEO_URL_REGEX.find(rawText)

                if (b23Match != null) {
                    val shortUrl = b23Match.value
                    handleLinkMessage(shortUrl)
                } else if (longMatch != null) {
                    val longUrl = longMatch.value
                    val video = extractVideoReferenceFromUrl(longUrl)
                    if (video != null) {
                        val videoLink = if (Config.useShortLink) longUrl else video.longUrl()
                        handleParsedBVId(group, video, videoLink, sender.id)
                    }
                } else {
                    handleOfficialMiniAppCard(rawText)
                }
            }
        }
    }

    override fun onDisable() {
        biliHttp.close()
    }
}

data class MiniAppJsonData(val app: String, val meta: Meta) {
    data class Meta(val detail_1: Detail)
    data class Detail(val desc: String?, val qqdocurl: String, val appid: String)
}
