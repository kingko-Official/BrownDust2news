import kotlinx.coroutines.*
import net.mamoe.mirai.console.command.CommandSenderOnMessage
import net.mamoe.mirai.console.command.SimpleCommand
import net.mamoe.mirai.console.data.AutoSavePluginConfig
import net.mamoe.mirai.console.data.ValueDescription
import net.mamoe.mirai.console.data.value
import net.mamoe.mirai.event.GlobalEventChannel
import net.mamoe.mirai.event.Listener
import net.mamoe.mirai.event.events.MessageEvent
import net.mamoe.mirai.message.data.Image
import net.mamoe.mirai.message.data.PlainText
import net.mamoe.mirai.message.data.messageChainOf
import net.mamoe.mirai.message.data.ForwardMessage
import net.mamoe.mirai.message.data.buildForwardMessage
import net.mamoe.mirai.utils.ExternalResource.Companion.toExternalResource
import org.jsoup.Jsoup
import java.awt.Image as AwtImage
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

// 配置文件类
object AnnouncementConfig : AutoSavePluginConfig("AnnouncementConfig") {
    @ValueDescription("文本段落的最大长度")
    val maxTextLength by value(800)

    @ValueDescription("最大发送段数")
    val maxSegments by value(10)

    @ValueDescription("消息发送间隔(毫秒)")
    val sendDelayMs by value(2000L)

    @ValueDescription("图片发送延迟(毫秒)，建议比普通消息延迟更长")
    val imageSendDelayMs by value(3000L)

    @ValueDescription("图片压缩阈值(字节)，超过此大小将压缩")
    val imageCompressionThreshold by value(5 * 1024 * 1024) // 5MB

    @ValueDescription("压缩后图片的最大宽度或高度(像素)")
    val maxImageDimension by value(2048)

    @ValueDescription("JPEG压缩质量(0.0-1.0)")
    val jpegQuality by value(0.85f)

    @ValueDescription("保留原始HTML段落格式")
    val preserveParagraphFormat by value(true)

    @ValueDescription("是否启用继续发送功能")
    val enableContinueFeature by value(true)

    @ValueDescription("继续发送等待时间(毫秒)")
    val continueWaitTimeMs by value(30000L)

    @ValueDescription("是否使用转发消息模式发送公告（默认启用）")
    val useForwardMessage by value(true)

    @ValueDescription("转发消息模式下每批最多包含的内容片段数")
    val forwardBatchParts by value(20)
}

object AnnouncementCommand : SimpleCommand(
    AnnouncementPlugin,
    primaryName = "announcement",
    secondaryNames = arrayOf("查询公告", "公告查询"),
    description = "查询指定公告内容"
) {
    // 定义公告内容中所解析的消息部分
    private sealed class ContentPart {
        data class Text(val value: String) : ContentPart()
        data class ImageUrl(val url: String) : ContentPart()
    }

    @Handler
    suspend fun CommandSenderOnMessage<*>.handle(id: Int, type: String? = null) {
        try {
            val announcement = withTimeout(15_000) {
                fetchAnnouncement(id)
            }
            if (announcement == null) {
                sendMessage("🔍 未找到 ID 为 $id 的公告")
                return
            }
            // 根据参数选择发送模式：
            // "no"：只发文字
            // "tu"：只发图片
            // "split"：使用分段发送模式（原有模式）
            // 其他或空：默认使用转发消息模式发送完整内容
            when (type) {
                "no" -> sendTextOnlyMessage(announcement, useSplitMode = type == "no")
                "tu" -> sendImageOnlyMessage(announcement, useSplitMode = type == "tu")
                "split" -> sendCombinedMessage(announcement, useSplitMode = true)
                else -> sendCombinedMessage(announcement, useSplitMode = false)
            }
        } catch (e: TimeoutCancellationException) {
            sendMessage("⏳ 操作超时，请稍后重试")
        } catch (e: Exception) {
            sendMessage("❌ 发生错误：${e.message?.take(60)}")
        }
    }

    private suspend fun CommandSenderOnMessage<*>.fetchAnnouncement(id: Int): Announcement? {
        sendMessage("🔍 正在查询公告 ID: $id...")
        delay(800) // 模拟查询延时
        return try {
            AnnouncementFetcher.fetchAnnouncementById(id).also {
                sendMessage("✅ 成功获取公告内容")
                delay(300)
            }
        } catch (e: Exception) {
            sendMessage("⚠️ 公告获取失败：${e.message?.take(50)}")
            null
        }
    }

    // 解析 HTML 内容，提取<p>文本和<img>的src链接
    private fun parseContent(rawContent: String?): List<ContentPart> {
        if (rawContent.isNullOrBlank()) return emptyList()

        val document = Jsoup.parse(rawContent)
        val results = ArrayList<ContentPart>()

        // 避免 select("p, img") 先构建完整 Elements 列表，直接遍历节点降低峰值内存
        for (element in document.body().getAllElements()) {
            when (element.tagName()) {
                "p" -> {
                    val text = if (AnnouncementConfig.preserveParagraphFormat) {
                        element.text().trim()
                    } else {
                        element.text()
                    }
                    if (text.isNotBlank() || !AnnouncementConfig.preserveParagraphFormat) {
                        results.add(ContentPart.Text(text))
                    }
                }
                "img" -> {
                    val src = element.attr("src")
                    if (src.isNotBlank()) {
                        results.add(ContentPart.ImageUrl(src))
                    }
                }
            }
        }

        return results
    }

    private fun toRgbImage(source: BufferedImage): BufferedImage {
        if (source.type == BufferedImage.TYPE_INT_RGB) return source

        val rgbImage = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_RGB)
        val graphics = rgbImage.createGraphics()
        graphics.drawImage(source, 0, 0, null)
        graphics.dispose()
        return rgbImage
    }

    private fun resizeToMaxDimension(source: BufferedImage, maxDim: Int): BufferedImage {
        if (source.width <= maxDim && source.height <= maxDim) return source

        val scale = minOf(maxDim.toFloat() / source.width, maxDim.toFloat() / source.height)
        val newWidth = (source.width * scale).toInt().coerceAtLeast(1)
        val newHeight = (source.height * scale).toInt().coerceAtLeast(1)

        val resized = BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB)
        val graphics = resized.createGraphics()
        graphics.drawImage(source.getScaledInstance(newWidth, newHeight, AwtImage.SCALE_SMOOTH), 0, 0, null)
        graphics.dispose()
        return resized
    }

    // 通过 ImageReader 子采样减少解码峰值；仅在需要时生成压缩后的字节数组
    private fun compressImageFromFile(imageFile: java.io.File): ByteArray? {
        return try {
            ImageIO.createImageInputStream(imageFile).use { input ->
                if (input == null) return null

                val readers = ImageIO.getImageReaders(input)
                if (!readers.hasNext()) return null

                val reader = readers.next()
                try {
                    reader.input = input
                    val width = reader.getWidth(0)
                    val height = reader.getHeight(0)
                    val maxDim = AnnouncementConfig.maxImageDimension

                    val readParam = reader.defaultReadParam
                    if (width > maxDim || height > maxDim) {
                        val sampling = maxOf(width, height).toDouble().div(maxDim).toInt().coerceAtLeast(1)
                        readParam.setSourceSubsampling(sampling, sampling, 0, 0)
                    }

                    val decoded = reader.read(0, readParam) ?: return null
                    val resized = resizeToMaxDimension(decoded, maxDim)
                    val finalImage = toRgbImage(resized)

                    val outputStream = ByteArrayOutputStream()
                    val writers = ImageIO.getImageWritersByFormatName("jpg")
                    if (!writers.hasNext()) return null

                    val writer = writers.next()
                    val writeParam = writer.defaultWriteParam
                    writeParam.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    writeParam.compressionQuality = AnnouncementConfig.jpegQuality

                    ImageIO.createImageOutputStream(outputStream).use { ios ->
                        writer.output = ios
                        writer.write(null, javax.imageio.IIOImage(finalImage, null, null), writeParam)
                    }
                    writer.dispose()

                    outputStream.toByteArray()
                } finally {
                    reader.dispose()
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    // 图片下载处理
    private suspend fun CommandSenderOnMessage<*>.downloadImage(imageUrl: String): Image? = withContext(Dispatchers.IO) {
        try {
            val connection = URL(imageUrl).openConnection().apply {
                connectTimeout = 10_000
                readTimeout = 15_000
            }

            val contentLength = connection.contentLengthLong
            val threshold = AnnouncementConfig.imageCompressionThreshold.toLong()

            // 已知为小图时直接流式上传，避免整图读入内存
            if (contentLength in 1..threshold) {
                connection.getInputStream().use { stream ->
                    stream.toExternalResource().use { resource ->
                        return@withContext subject?.uploadImage(resource)
                    }
                }
            }

            val tempFile = kotlin.io.path.createTempFile(prefix = "announcement-image-", suffix = ".tmp").toFile()
            try {
                connection.getInputStream().use { input ->
                    tempFile.outputStream().buffered().use { output ->
                        input.copyTo(output)
                    }
                }

                return@withContext if (tempFile.length() > threshold) {
                    val compressedBytes = compressImageFromFile(tempFile)
                    if (compressedBytes != null) {
                        ByteArrayInputStream(compressedBytes).use { stream ->
                            stream.toExternalResource().use { resource ->
                                subject?.uploadImage(resource)
                            }
                        }
                    } else {
                        tempFile.inputStream().buffered().use { stream ->
                            stream.toExternalResource().use { resource ->
                                subject?.uploadImage(resource)
                            }
                        }
                    }
                } else {
                    tempFile.inputStream().buffered().use { stream ->
                        stream.toExternalResource().use { resource ->
                            subject?.uploadImage(resource)
                        }
                    }
                }
            } finally {
                tempFile.delete()
            }
        } catch (e: Exception) {
            null
        }
    }

    // 构建转发消息
    private suspend fun CommandSenderOnMessage<*>.buildForwardMessageFromContent(
        announcement: Announcement,
        contentParts: List<ContentPart>,
        includeHeader: Boolean = true
    ): ForwardMessage? {
        val currentBot = bot ?: return null
        val currentSubject = subject ?: return null

        return buildForwardMessage(currentSubject) {
            if (includeHeader) {
                // 添加标题节点
                currentBot says "📢 ${announcement.attributes.subject}\n" +
                    "📅 ${formatDate(announcement.attributes.publishedAt)}\n" +
                    "━━━━━━━━━━━━━━"
            }

            // 遍历内容部分
            for (part in contentParts) {
                when (part) {
                    is ContentPart.Text -> {
                        currentBot says part.value
                    }
                    is ContentPart.ImageUrl -> {
                        val image = downloadImage(part.url)
                        if (image != null) {
                            currentBot says image
                        } else {
                            currentBot says "[图片加载失败]"
                        }
                    }
                }
            }
        }
    }


    // 分批构建转发消息，避免一次构建过多节点导致内存峰值过高
    private suspend fun CommandSenderOnMessage<*>.sendForwardMessagesInBatches(
        announcement: Announcement,
        contentParts: List<ContentPart>
    ): Boolean {
        val batchSize = AnnouncementConfig.forwardBatchParts.coerceAtLeast(1)
        var start = 0
        var isFirstBatch = true

        while (start < contentParts.size) {
            val end = minOf(start + batchSize, contentParts.size)
            val forwardMsg = buildForwardMessageFromContent(
                announcement = announcement,
                contentParts = contentParts.subList(start, end),
                includeHeader = isFirstBatch
            ) ?: return false

            sendMessage(forwardMsg)
            isFirstBatch = false
            start = end

            if (start < contentParts.size) {
                delay(AnnouncementConfig.sendDelayMs)
            }
        }

        return true
    }


    // 估算内容将发送的段数
    private fun estimateContentSegments(parts: List<ContentPart>): Int {
        var segments = 0
        var currentTextLength = 0

        for (part in parts) {
            when (part) {
                is ContentPart.Text -> {
                    val textLength = part.value.length
                    if (currentTextLength + textLength > AnnouncementConfig.maxTextLength) {
                        // 当前文本段已满，开始新段
                        if (currentTextLength > 0) {
                            segments++
                        }
                        currentTextLength = textLength
                    } else {
                        currentTextLength += textLength
                    }
                }
                is ContentPart.ImageUrl -> {
                    // 图片前如果有文本，先发送文本
                    if (currentTextLength > 0) {
                        segments++
                        currentTextLength = 0
                    }
                    // 每张图片算一段
                    segments++
                }
            }
        }

        // 最后如果还有未计数的文本
        if (currentTextLength > 0) {
            segments++
        }

        return segments
    }

    // 仅发送文字部分（分段处理）
    private suspend fun CommandSenderOnMessage<*>.sendTextOnlyMessage(
        announcement: Announcement,
        useSplitMode: Boolean = false
    ) {
        val textParts = parseContent(announcement.attributes.NewContent)
            .filterIsInstance<ContentPart.Text>()

        // 如果启用转发消息模式且未强制使用分段模式
        if (AnnouncementConfig.useForwardMessage && !useSplitMode) {
            try {
                if (sendForwardMessagesInBatches(announcement, textParts)) {
                    return
                }
            } catch (e: Exception) {
                sendMessage("⚠️ 转发消息构建失败，切换为分段发送模式")
            }
        }

        // 使用分段发送逻辑（保留原有代码）
        // 发送前检测内容量
        if (AnnouncementConfig.enableContinueFeature) {
            val estimatedSegments = estimateContentSegments(textParts)
            if (estimatedSegments > AnnouncementConfig.maxSegments) {
                sendMessage("📊 检测到公告内容较多（预计 $estimatedSegments 段文本），是否继续发送？请在${AnnouncementConfig.continueWaitTimeMs / 1000}秒内回复【继续】")
                if (!awaitUserContinue()) {
                    sendMessage("⚠️ 已取消发送")
                    return
                }
            }
        }

        // 使用新的发送方法处理文本
        sendContentWithContinueSupport(textParts) { parts, startIndex, endIndex ->
            val text = StringBuilder().apply {
                if (startIndex == 0) {
                    // 仅在第一段添加标题和时间
                    append("📢 标题: ${announcement.attributes.subject}\n")
                    append("📅 时间: ${formatDate(announcement.attributes.publishedAt)}\n")
                    append("----------------\n")
                }

                // 添加文本段落
                parts.subList(startIndex, endIndex).forEach { part ->
                    append((part as ContentPart.Text).value).append("\n\n")
                }
            }

            messageChainOf(PlainText(text.toString().trim()))
        }
    }

    // 仅发送图片部分（逐张发送）
    private suspend fun CommandSenderOnMessage<*>.sendImageOnlyMessage(
        announcement: Announcement,
        useSplitMode: Boolean = false
    ) {
        val imageParts = parseContent(announcement.attributes.NewContent)
            .filterIsInstance<ContentPart.ImageUrl>()

        if (imageParts.isEmpty()) {
            sendMessage("⚠️ 公告未包含图片")
            return
        }

        // 如果启用转发消息模式且未强制使用分段模式
        if (AnnouncementConfig.useForwardMessage && !useSplitMode) {
            try {
                if (sendForwardMessagesInBatches(announcement, imageParts)) {
                    return
                }
            } catch (e: Exception) {
                sendMessage("⚠️ 转发消息构建失败，切换为分段发送模式")
            }
        }

        // 使用分段发送逻辑（保留原有代码）
        sendMessage("📸 共发现 ${imageParts.size} 张图片，开始逐张发送...")

        // 发送前检测内容量
        if (AnnouncementConfig.enableContinueFeature && imageParts.size > AnnouncementConfig.maxSegments) {
            sendMessage("📊 检测到图片数量较多（共 ${imageParts.size} 张），是否继续发送？请在${AnnouncementConfig.continueWaitTimeMs / 1000}秒内回复【继续】")
            if (!awaitUserContinue()) {
                sendMessage("⚠️ 已取消发送")
                return
            }
        }

        // 使用新的发送方法处理图片
        sendContentWithContinueSupport(imageParts) { parts, startIndex, endIndex ->
            val part = parts[startIndex] as ContentPart.ImageUrl
            val image = downloadImage(part.url)

            if (image != null) {
                messageChainOf(PlainText("📦 图片 ${startIndex + 1}/${parts.size}\n"), image)
            } else {
                messageChainOf(PlainText("📦 图片 ${startIndex + 1}/${parts.size} [加载失败]"))
            }
        }
    }

    // 同时发送文字和图片，保持原始顺序
    private suspend fun CommandSenderOnMessage<*>.sendCombinedMessage(
        announcement: Announcement,
        useSplitMode: Boolean = false
    ) {
        val contentParts = parseContent(announcement.attributes.NewContent)

        // 如果启用转发消息模式且未强制使用分段模式
        if (AnnouncementConfig.useForwardMessage && !useSplitMode) {
            try {
                if (sendForwardMessagesInBatches(announcement, contentParts)) {
                    return
                }
            } catch (e: Exception) {
                sendMessage("⚠️ 转发消息构建失败，切换为分段发送模式")
            }
        }

        // 使用分段发送逻辑（保留原有代码）
        // 发送前检测内容量
        if (AnnouncementConfig.enableContinueFeature) {
            val estimatedSegments = estimateContentSegments(contentParts)
            if (estimatedSegments > AnnouncementConfig.maxSegments) {
                sendMessage("📊 检测到公告内容较多（预计 $estimatedSegments 段），是否继续发送？请在${AnnouncementConfig.continueWaitTimeMs / 1000}秒内回复【继续】")
                if (!awaitUserContinue()) {
                    sendMessage("⚠️ 已取消发送")
                    return
                }
            }
        }

        // 使用更复杂的逻辑进行组合发送
        var index = 0
        var sentSegments = 0
        var shouldContinue = true

        while (index < contentParts.size && sentSegments < AnnouncementConfig.maxSegments && shouldContinue) {
            when (val part = contentParts[index]) {
                is ContentPart.Text -> {
                    val textBuffer = StringBuilder()
                    if (index == 0) {
                        // 在第一段添加标题和时间
                        textBuffer.append("📢 标题: ${announcement.attributes.subject}\n")
                        textBuffer.append("📅 时间: ${formatDate(announcement.attributes.publishedAt)}\n")
                        textBuffer.append("----------------\n")
                    }

                    // 尝试收集连续的文本
                    var textIndex = index
                    while (textIndex < contentParts.size &&
                        contentParts[textIndex] is ContentPart.Text &&
                        textBuffer.length + (contentParts[textIndex] as ContentPart.Text).value.length <= AnnouncementConfig.maxTextLength) {
                        textBuffer.append((contentParts[textIndex] as ContentPart.Text).value).append("\n\n")
                        textIndex++
                    }

                    // 发送收集的文本
                    sendMessage(messageChainOf(PlainText(textBuffer.toString().trim())))
                    sentSegments++
                    delay(AnnouncementConfig.sendDelayMs) // 添加延迟

                    // 更新索引
                    index = textIndex

                    // 检查是否需要继续
                    if (sentSegments >= AnnouncementConfig.maxSegments && index < contentParts.size) {
                        shouldContinue = awaitUserContinue()
                        if (shouldContinue) sentSegments = 0
                    }
                }

                is ContentPart.ImageUrl -> {
                    // 发送单个图片
                    val image = downloadImage(part.url)
                    if (image != null) {
                        sendMessage(messageChainOf(PlainText("📦 图片 ${sentSegments + 1}\n"), image))
                    } else {
                        sendMessage(messageChainOf(PlainText("📦 图片 [加载失败]")))
                    }
                    sentSegments++
                    index++
                    delay(AnnouncementConfig.imageSendDelayMs) // 使用更长的图片延迟

                    // 检查是否需要继续
                    if (sentSegments >= AnnouncementConfig.maxSegments && index < contentParts.size) {
                        shouldContinue = awaitUserContinue()
                        if (shouldContinue) sentSegments = 0
                    }
                }
            }
        }

        if (index < contentParts.size && !shouldContinue) {
            sendMessage("⚠️ 内容过长，已停止发送剩余部分")
        }
    }

    // 通用的内容发送方法，支持继续功能
    private suspend fun <T : ContentPart> CommandSenderOnMessage<*>.sendContentWithContinueSupport(
        parts: List<T>,
        messageBuilder: suspend (List<T>, Int, Int) -> net.mamoe.mirai.message.data.MessageChain
    ) {
        if (parts.isEmpty()) {
            sendMessage("⚠️ 没有可发送的内容")
            return
        }

        var index = 0
        var sentSegments = 0

        while (index < parts.size) {
            // 确定本次发送的内容范围
            val endIndex = if (parts[index] is ContentPart.Text) {
                // 文本类型，尝试打包多段
                var tempIndex = index + 1
                var totalLength = (parts[index] as ContentPart.Text).value.length

                while (tempIndex < parts.size &&
                    parts[tempIndex] is ContentPart.Text &&
                    totalLength + (parts[tempIndex] as ContentPart.Text).value.length <= AnnouncementConfig.maxTextLength) {
                    totalLength += (parts[tempIndex] as ContentPart.Text).value.length
                    tempIndex++
                }

                tempIndex
            } else {
                // 图片类型，每次只发一张
                index + 1
            }

            // 构建并发送消息
            val message = messageBuilder(parts, index, endIndex)
            sendMessage(message)
            sentSegments++

            // 更新索引
            index = endIndex

            // 根据消息类型添加不同的延迟
            if (parts[endIndex - 1] is ContentPart.ImageUrl) {
                delay(AnnouncementConfig.imageSendDelayMs)
            } else {
                delay(AnnouncementConfig.sendDelayMs)
            }

            // 检查是否达到段数限制，是否启用继续功能
            if (sentSegments >= AnnouncementConfig.maxSegments && index < parts.size && AnnouncementConfig.enableContinueFeature) {
                val shouldContinue = awaitUserContinue()
                if (shouldContinue) {
                    sentSegments = 0 // 重置计数器
                } else {
                    sendMessage("⚠️ 已停止发送剩余内容")
                    break
                }
            }
        }
    }

    // 重写继续发送功能 - 修复竞态条件
    private suspend fun CommandSenderOnMessage<*>.awaitUserContinue(): Boolean {
        sendMessage(
            "⚠️ 内容较长，还有更多内容。" +
                "请在 ${AnnouncementConfig.continueWaitTimeMs / 1000} 秒内发送【继续】查看剩余部分..."
        )

        val senderId = (this as? net.mamoe.mirai.console.command.UserCommandSender)
            ?.user?.id ?: return false

        return withTimeoutOrNull(AnnouncementConfig.continueWaitTimeMs) {
            suspendCancellableCoroutine<Boolean> { cont ->
                lateinit var listener: Listener<MessageEvent>

                listener = GlobalEventChannel.subscribeAlways<MessageEvent> { event ->
                    if (
                        event.sender.id == senderId &&
                        event.message.contentToString().trim() == "继续"
                    ) {
                        listener.cancel()
                        if (cont.isActive) {
                            cont.resume(true)
                        }
                    }
                }

                cont.invokeOnCancellation {
                    listener.cancel()
                }
            }
        } ?: false

    }


    private fun formatDate(isoDate: String): String {
        val instant = Instant.parse(isoDate)
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())
            .format(instant)
    }
}
