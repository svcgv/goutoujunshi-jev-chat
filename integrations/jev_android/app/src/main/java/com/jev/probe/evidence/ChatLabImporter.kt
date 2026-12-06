package com.jev.probe.evidence

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.security.MessageDigest

/**
 * Reads ChatLab format v0.0.2 JSON/JSONL without treating a display name as identity.
 * JSONL is consumed one line at a time; previews retain counts and short diagnostics,
 * while unique normalized messages are handed to the caller for local storage.
 */
object ChatLabImporter {
    const val FORMAT_VERSION = "0.0.2"
    const val MAX_JSON_BYTES = 64L * 1024L * 1024L
    const val MAX_JSONL_BYTES = 512L * 1024L * 1024L
    const val MAX_LINE_CHARS = 2_000_000
    const val MAX_MESSAGES = 250_000
    const val MAX_ISSUES = 200
    private val MAX_CONTENT_CHARS = 2_000_000

    private val allowedTypes = setOf(
        0, 1, 2, 3, 4, 5, 7, 8,
        20, 21, 22, 23, 24, 25, 26, 27,
        80, 81, 99
    )

    internal fun scan(
        stagedId: String,
        createdAt: Long,
        sources: List<EvidenceSource>,
        onMessage: (ChatLabMessage) -> Unit
    ): ChatLabImportPreview {
        val collector = Collector(stagedId, createdAt, onMessage)
        if (sources.isEmpty()) collector.error("", null, "NO_FILES", "没有选择文件")
        for (source in sources) collector.parseSource(source)
        return collector.preview()
    }

    private class Collector(
        val stagedId: String,
        val createdAt: Long,
        val onMessage: (ChatLabMessage) -> Unit
    ) {
        private var meta: ChatLabMeta? = null
        private val members = LinkedHashMap<String, ChatLabMember>()
        private val files = ArrayList<ChatLabFileStats>()
        private val issues = ArrayList<ChatLabIssue>()
        private val seenFingerprints = HashSet<String>()
        private val platformFingerprints = HashMap<String, String>()
        private val platformIds = HashSet<String>()
        private val unresolvedReplies = LinkedHashMap<String, Pair<String, Int>>()
        private val sourceMemberIds = LinkedHashMap<Int, LinkedHashSet<String>>()
        private val sourceNames = LinkedHashMap<Int, String>()
        private var currentSourceOrdinal = -1
        private var messageCount = 0
        private var duplicateCount = 0
        private var errorCount = 0
        private var warningCount = 0
        private var fatal = false
        private var firstTimestamp: Long? = null
        private var lastTimestamp: Long? = null

        fun parseSource(source: EvidenceSource) {
            currentSourceOrdinal++
            sourceNames[currentSourceOrdinal] = source.name
            val startErrors = errorCount
            val startWarnings = warningCount
            var format = detectFormat(source)
            var fileBytes = 0L
            var records = 0
            var valid = 0
            var duplicates = 0
            try {
                if (format == ChatLabFileFormat.JSON) {
                    val bounded = readJsonBytes(source)
                    fileBytes = bounded.second
                    val root = JSONObject(String(bounded.first, Charsets.UTF_8).removePrefix("\uFEFF"))
                    val parsed = parseJson(root, source.name, this)
                    records = parsed.records
                    valid = parsed.valid
                    duplicates = parsed.duplicates
                } else {
                    val counter = CountingInputStream(source.open(), MAX_JSONL_BYTES)
                    counter.use { input ->
                        val parsed = parseJsonLines(input, source.name, this)
                        records = parsed.records
                        valid = parsed.valid
                        duplicates = parsed.duplicates
                        fileBytes = counter.count
                    }
                }
            } catch (e: IOException) {
                fatal = true
                error(source.name, null, "READ_ERROR", e.message ?: "文件读取失败")
            } catch (e: Exception) {
                fatal = true
                error(source.name, null, "FORMAT_ERROR", e.message ?: "文件无法解析")
            }
            files += ChatLabFileStats(
                sourceName = source.name,
                format = format,
                bytes = fileBytes,
                records = records,
                validMessages = valid,
                duplicates = duplicates,
                errors = errorCount - startErrors,
                warnings = warningCount - startWarnings
            )
        }

        private fun detectFormat(source: EvidenceSource): ChatLabFileFormat {
            val name = source.name.lowercase()
            if (name.endsWith(".jsonl") || name.endsWith(".ndjson")) return ChatLabFileFormat.JSONL
            if (name.endsWith(".json")) return ChatLabFileFormat.JSON
            val head = runCatching {
                source.open().bufferedReader(Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(8192)
                    val count = reader.read(buffer)
                    if (count <= 0) "" else String(buffer, 0, count)
                }
            }.getOrDefault("")
            val firstJson = head.lineSequence().map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith('#') }.orEmpty()
            return if (runCatching { JSONObject(firstJson).has("_type") }.getOrDefault(false))
                ChatLabFileFormat.JSONL else ChatLabFileFormat.JSON
        }

        private fun parseJson(root: JSONObject, source: String, collector: Collector): ParseCounts {
            val header = parseHeader(root.optJSONObject("chatlab"), root.optJSONObject("meta"))
            acceptHeader(header, source)
            val memberArray = root.optJSONArray("members")
                ?: throw IllegalArgumentException("JSON 缺少 members 数组；JSONL 才允许省略")
            val declared = memberArray.length() > 0
            for (i in 0 until memberArray.length()) {
                val row = memberArray.optJSONObject(i)
                if (row == null) {
                    error(source, i + 1, "BAD_MEMBER", "members[$i] 不是对象")
                    continue
                }
                addMember(parseMember(row, source, i + 1))
            }
            val messages = root.optJSONArray("messages")
                ?: throw IllegalArgumentException("缺少 messages 数组")
            if (messages.length() == 0) throw IllegalArgumentException("messages 至少需要一条")
            var valid = 0
            var duplicates = 0
            var previous = Long.MIN_VALUE
            for (i in 0 until messages.length()) {
                val row = messages.optJSONObject(i)
                if (row == null) {
                    error(source, i + 1, "BAD_MESSAGE", "messages[$i] 不是对象")
                    continue
                }
                val message = parseMessage(row, source, i + 1, declared) ?: continue
                if (previous != Long.MIN_VALUE && message.timestamp < previous) {
                    warning(source, i + 1, "UNSORTED", "消息时间不是升序；已按时间重新核对范围")
                    previous = Long.MAX_VALUE
                } else if (previous != Long.MAX_VALUE) previous = message.timestamp
                when (addMessage(message)) {
                    AddResult.UNIQUE -> { valid++; collector.record(message) }
                    AddResult.DUPLICATE -> { duplicates++; recordDuplicate() }
                    AddResult.REJECTED -> Unit
                }
            }
            return ParseCounts(messages.length(), valid, duplicates)
        }

        private fun parseJsonLines(input: InputStream, source: String, collector: Collector): ParseCounts {
            val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
            var lineNo = 0
            var records = 0
            var valid = 0
            var duplicates = 0
            var headerSeen = false
            var membersDeclared = false
            var firstMessageSeen = false
            var previous = Long.MIN_VALUE
            while (true) {
                val raw = reader.readLine() ?: break
                lineNo++
                if (raw.length > MAX_LINE_CHARS) {
                    error(source, lineNo, "LINE_TOO_LONG", "单行超过 $MAX_LINE_CHARS 字符，已跳过")
                    continue
                }
                val line = raw.trim().removePrefix("\uFEFF")
                if (line.isBlank() || line.startsWith('#')) continue
                val obj = try {
                    JSONObject(line)
                } catch (e: Exception) {
                    error(source, lineNo, "BAD_LINE_JSON", "JSONL 行不是有效 JSON，已跳过")
                    continue
                }
                when (obj.optString("_type")) {
                    "header" -> {
                        if (headerSeen || records > 0 || firstMessageSeen) {
                            error(source, lineNo, "HEADER_ORDER", "header 必须是首个有效行")
                            continue
                        }
                        val header = parseHeader(obj.optJSONObject("chatlab"), obj.optJSONObject("meta"))
                        acceptHeader(header, source)
                        headerSeen = true
                    }
                    "member" -> {
                        records++
                        if (!headerSeen) {
                            error(source, lineNo, "HEADER_MISSING", "member 出现在 header 之前")
                            continue
                        }
                        if (firstMessageSeen) {
                            error(source, lineNo, "MEMBER_ORDER", "member 行必须位于 message 之前")
                        }
                        membersDeclared = true
                        parseMember(obj, source, lineNo)?.let(::addMember)
                    }
                    "message" -> {
                        records++
                        if (!headerSeen) {
                            error(source, lineNo, "HEADER_MISSING", "message 出现在 header 之前")
                            continue
                        }
                        firstMessageSeen = true
                        val message = parseMessage(
                            obj, source, lineNo,
                            rejectUndeclared = membersDeclared
                        ) ?: continue
                        if (previous != Long.MIN_VALUE && message.timestamp < previous) {
                            warning(source, lineNo, "UNSORTED", "消息时间不是升序；已按时间重新核对范围")
                            previous = Long.MAX_VALUE
                        } else if (previous != Long.MAX_VALUE) previous = message.timestamp
                        when (addMessage(message)) {
                            AddResult.UNIQUE -> { valid++; collector.record(message) }
                            AddResult.DUPLICATE -> { duplicates++; recordDuplicate() }
                            AddResult.REJECTED -> Unit
                        }
                    }
                    else -> error(source, lineNo, "BAD_TYPE", "JSONL 行 _type 必须是 header/member/message")
                }
                if (messageCount >= MAX_MESSAGES) {
                    throw IllegalArgumentException("超过本机安全上限 $MAX_MESSAGES 条，请拆分文件或缩小导出范围")
                }
            }
            if (!headerSeen) throw IllegalArgumentException("JSONL 第一行必须是 header")
            if (!firstMessageSeen) throw IllegalArgumentException("JSONL 至少需要一条 message")
            return ParseCounts(records, valid, duplicates)
        }

        private fun parseHeader(chatlab: JSONObject?, metaObject: JSONObject?): ChatLabMeta {
            if (chatlab == null) throw IllegalArgumentException("缺少 chatlab 文件头")
            if (metaObject == null) throw IllegalArgumentException("缺少 meta 元信息")
            val version = chatlab.optString("version").trim()
            if (version != FORMAT_VERSION) throw IllegalArgumentException("只支持 ChatLab v$FORMAT_VERSION，实际为 ${version.ifBlank { "空" }}")
            val exportedAt = exactSeconds(chatlab, "exportedAt")
                ?: throw IllegalArgumentException("exportedAt 必须是秒级 Unix 时间戳")
            if (exportedAt <= 0) throw IllegalArgumentException("exportedAt 必须大于 0")
            val name = metaObject.optString("name").trim()
            val platform = metaObject.optString("platform").trim()
            val type = metaObject.optString("type").trim()
            if (name.isBlank() || platform.isBlank()) throw IllegalArgumentException("meta.name 和 meta.platform 必填")
            if (type != "private" && type != "group") throw IllegalArgumentException("meta.type 只接受 private/group")
            return ChatLabMeta(
                name = name,
                platform = platform,
                type = type,
                groupId = metaObject.optionalString("groupId"),
                ownerId = metaObject.optionalString("ownerId")
            )
        }

        private fun acceptHeader(header: ChatLabMeta, source: String) {
            val current = meta
            if (current == null) {
                meta = header
                return
            }
            val same = current.name == header.name && current.platform == header.platform &&
                current.type == header.type && current.groupId == header.groupId
            if (!same) {
                fatal = true
                error(source, null, "MIXED_CONVERSATION", "所选文件不是同一会话，已停止合并")
            } else if (current.ownerId != null && header.ownerId != null && current.ownerId != header.ownerId) {
                fatal = true
                error(source, null, "OWNER_MISMATCH", "同一会话文件的 ownerId 不一致")
            }
        }

        private fun parseMember(obj: JSONObject, source: String, record: Int): ChatLabMember? {
            val id = obj.optString("platformId").trim()
            val name = obj.optString("accountName").trim()
            if (id.isBlank() || name.isBlank()) {
                error(source, record, "BAD_MEMBER", "成员缺少 platformId 或 accountName")
                return null
            }
            val aliases = obj.optJSONArray("aliases")?.strings().orEmpty()
            val roles = obj.optJSONArray("roles")?.let { array ->
                (0 until array.length()).mapNotNull { i ->
                    array.optJSONObject(i)?.optString("id")?.trim()?.takeIf { it.isNotEmpty() }
                }
            }.orEmpty()
            return ChatLabMember(
                platformId = id,
                accountName = name,
                groupNickname = obj.optionalString("groupNickname"),
                aliases = aliases,
                roles = roles
            )
        }

        private fun addMember(member: ChatLabMember?) {
            member ?: return
            sourceMemberIds.getOrPut(currentSourceOrdinal) { LinkedHashSet() }.add(member.platformId)
            val old = members[member.platformId]
            if (old == null) {
                members[member.platformId] = member
            } else {
                val names = (old.aliases + old.accountName + member.accountName + member.aliases)
                    .filter { it.isNotBlank() && it != old.accountName }.distinct()
                members[member.platformId] = old.copy(
                    groupNickname = old.groupNickname ?: member.groupNickname,
                    aliases = names,
                    roles = (old.roles + member.roles).distinct()
                )
            }
        }

        private fun parseMessage(
            obj: JSONObject,
            source: String,
            record: Int,
            rejectUndeclared: Boolean
        ): ChatLabMessage? {
            for (key in listOf("sender", "accountName", "timestamp", "type", "content")) {
                if (!obj.has(key)) {
                    error(source, record, "MISSING_FIELD", "消息缺少 $key")
                    return null
                }
            }
            val sender = obj.optString("sender").trim()
            val accountName = obj.optString("accountName").trim()
            val timestamp = exactSeconds(obj, "timestamp")
            val type = exactInt(obj, "type")
            if (sender.isBlank() || accountName.isBlank()) {
                error(source, record, "BAD_MESSAGE", "消息 sender/accountName 不能为空")
                return null
            }
            if (timestamp == null || timestamp <= 0L) {
                error(source, record, "BAD_TIMESTAMP", "timestamp 必须是正秒级 Unix 时间戳")
                return null
            }
            if (type == null || type !in allowedTypes) {
                error(source, record, "BAD_MESSAGE_TYPE", "消息类型不在 ChatLab v0.0.2 标准中")
                return null
            }
            val rawContent = obj.opt("content")
            val content = when {
                rawContent == null || rawContent == JSONObject.NULL -> null
                rawContent is String -> rawContent
                else -> {
                    error(source, record, "BAD_CONTENT", "content 必须是字符串或 null")
                    return null
                }
            }
            if ((content?.length ?: 0) > MAX_CONTENT_CHARS) {
                error(source, record, "CONTENT_TOO_LONG", "单条 content 超过 $MAX_CONTENT_CHARS 字符")
                return null
            }
            if (rejectUndeclared && sender !in members) {
                error(source, record, "UNKNOWN_MEMBER", "消息 sender 未在 members 中声明")
                return null
            }
            if (sender !in members) {
                addMember(ChatLabMember(sender, accountName, inferredFromMessage = true))
            } else {
                addMember(ChatLabMember(sender, accountName))
            }
            val platformMessageId = if (obj.has("platformMessageId") && obj.opt("platformMessageId") != JSONObject.NULL) {
                obj.optString("platformMessageId").trim().takeIf { it.isNotEmpty() }
            } else null
            val replyTo = if (obj.has("replyToMessageId") && obj.opt("replyToMessageId") != JSONObject.NULL) {
                obj.optString("replyToMessageId").trim().takeIf { it.isNotEmpty() }
            } else null
            return ChatLabMessage(
                sourceName = source,
                sourceRecord = record,
                platformMessageId = platformMessageId,
                sender = sender,
                accountName = accountName,
                groupNickname = obj.optionalString("groupNickname"),
                timestamp = timestamp,
                type = type,
                content = content,
                replyToMessageId = replyTo
            )
        }

        private fun addMessage(message: ChatLabMessage): AddResult {
            val fingerprint = fingerprint(message)
            val platformId = message.platformMessageId
            if (platformId != null) {
                val previous = platformFingerprints[platformId]
                if (previous != null) {
                    if (previous == fingerprint) return AddResult.DUPLICATE
                    error(message.sourceName, message.sourceRecord, "MESSAGE_ID_CONFLICT",
                        "platformMessageId 重复但消息内容不同")
                    return AddResult.REJECTED
                }
                platformFingerprints[platformId] = fingerprint
                platformIds += platformId
            }
            if (!seenFingerprints.add(fingerprint)) return AddResult.DUPLICATE
            message.replyToMessageId?.let { reply ->
                if (reply == message.platformMessageId) {
                    warning(message.sourceName, message.sourceRecord, "SELF_REPLY", "消息引用了自己的 platformMessageId")
                } else unresolvedReplies.putIfAbsent(reply, message.sourceName to message.sourceRecord)
            }
            return AddResult.UNIQUE
        }

        fun record(message: ChatLabMessage) {
            require(messageCount < MAX_MESSAGES) {
                "超过本机安全上限 $MAX_MESSAGES 条，请拆分文件或缩小导出范围"
            }
            messageCount++
            firstTimestamp = minOf(firstTimestamp ?: message.timestamp, message.timestamp)
            lastTimestamp = maxOf(lastTimestamp ?: message.timestamp, message.timestamp)
            onMessage(message)
        }

        private fun recordDuplicate() {
            duplicateCount++
        }

        fun error(source: String, record: Int?, code: String, message: String) {
            errorCount++
            addIssue(ChatLabIssue(ChatLabIssueLevel.ERROR, source, record, code, message))
        }

        fun warning(source: String, record: Int?, code: String, message: String) {
            warningCount++
            addIssue(ChatLabIssue(ChatLabIssueLevel.WARNING, source, record, code, message))
        }

        private fun addIssue(issue: ChatLabIssue) {
            if (issues.size < MAX_ISSUES) issues += issue
        }

        fun preview(): ChatLabImportPreview {
            // A reply whose target id exists in this file is resolved; only
            // genuinely missing targets stay in unresolvedReplies.
            unresolvedReplies.keys.removeAll(platformIds)
            if (unresolvedReplies.isNotEmpty()) {
                val first = unresolvedReplies.entries.first()
                warning(first.value.first, first.value.second, "UNRESOLVED_REPLY",
                    "有 ${unresolvedReplies.size} 条引用回复在所选文件中找不到目标 ID")
            }
            val resolvedMeta = meta
            if (resolvedMeta == null) fatal = true
            if (messageCount == 0) fatal = true
            if (resolvedMeta?.type == "private" && sourceMemberIds.size > 1) {
                val first = sourceMemberIds.entries.first()
                for ((ordinal, ids) in sourceMemberIds.entries.drop(1)) {
                    if (ids != first.value) {
                        fatal = true
                        error(sourceNames[ordinal].orEmpty(), null, "PRIVATE_MEMBER_MISMATCH",
                            "同名私聊文件的成员 ID 不一致，未按名称合并")
                    }
                }
            }
            if (resolvedMeta?.type == "group" && resolvedMeta.groupId == null && sourceMemberIds.size > 1) {
                fatal = true
                error(sourceNames.values.lastOrNull().orEmpty(), null, "GROUP_ID_REQUIRED_FOR_MERGE",
                    "多个同名群聊文件没有 groupId，不能证明属于同一会话")
            }
            return ChatLabImportPreview(
                stagedId = stagedId,
                createdAt = createdAt,
                meta = meta,
                members = members.values.toList(),
                files = files.toList(),
                messageCount = messageCount,
                duplicateCount = duplicateCount,
                errorCount = errorCount,
                warningCount = warningCount,
                firstTimestamp = firstTimestamp,
                lastTimestamp = lastTimestamp,
                fatal = fatal,
                issues = issues.toList()
            )
        }

        private fun fingerprint(message: ChatLabMessage): String {
            val canonical = listOf(
                message.sender,
                message.timestamp.toString(),
                message.type.toString(),
                message.content.orEmpty()
            ).joinToString("\u0000")
            return sha256(canonical)
        }

        private fun readJsonBytes(source: EvidenceSource): Pair<ByteArray, Long> {
            val counting = CountingInputStream(source.open(), MAX_JSON_BYTES)
            counting.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
                return out.toByteArray() to counting.count
            }
        }
    }

    private enum class AddResult { UNIQUE, DUPLICATE, REJECTED }
    private data class ParseCounts(val records: Int, val valid: Int, val duplicates: Int)

    private fun exactInt(obj: JSONObject, key: String): Int? {
        val value = obj.opt(key)
        if (value !is Number) return null
        val d = value.toDouble()
        if (!d.isFinite() || d % 1.0 != 0.0 || d < Int.MIN_VALUE || d > Int.MAX_VALUE) return null
        return d.toInt()
    }

    private fun exactSeconds(obj: JSONObject, key: String): Long? {
        val value = obj.opt(key)
        if (value !is Number) return null
        val d = value.toDouble()
        if (!d.isFinite() || d % 1.0 != 0.0 || d < 0 || d > Long.MAX_VALUE.toDouble()) return null
        return d.toLong()
    }

    private fun JSONObject.optionalString(key: String): String? =
        if (has(key) && opt(key) != JSONObject.NULL) optString(key).trim().takeIf { it.isNotEmpty() } else null

    private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { i ->
        opt(i) as? String ?: optJSONObject(i)?.optString("text")?.takeIf { it.isNotBlank() }
    }.map { it.trim() }.filter { it.isNotEmpty() }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private class CountingInputStream(input: InputStream, private val maxBytes: Long) : FilterInputStream(input) {
        var count: Long = 0
            private set

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) add(1)
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val value = super.read(b, off, len)
            if (value > 0) add(value.toLong())
            return value
        }

        private fun add(value: Long) {
            count += value
            if (count > maxBytes) throw IOException("文件超过本机安全上限 ${maxBytes / 1024 / 1024} MB")
        }
    }
}
