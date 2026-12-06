package com.jev.probe.evidence

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/**
 * App-private evidence import/session store.
 *
 * Large text lives only in `dataset.jsonl`. Range queries read the small
 * `index.jsonl`, and [open] jumps through an offset table only when the user asks
 * for one original record. Activity/Intent handoffs therefore carry a short token.
 */
class EvidenceStore internal constructor(private val root: File) {
    private val lock = Any()

    private val stagesDir: File get() = File(root, "staging")
    private val importsDir: File get() = File(root, "imports")
    private val handoffsDir: File get() = File(root, "handoffs")

    fun stage(sources: List<EvidenceSource>): ChatLabImportPreview {
        val stagedId = UUID.randomUUID().toString()
        val dir = File(stagesDir, stagedId)
        check(dir.mkdirs()) { "无法创建临时导入目录" }
        val dataset = File(dir, "dataset.jsonl")
        val index = File(dir, "index.jsonl")
        val offsets = File(dir, "offsets.bin")
        var sequence = 0
        var dataOffset = 0L
        val preview = try {
            BufferedOutputStream(dataset.outputStream()).use { datasetOut ->
                BufferedOutputStream(index.outputStream()).use { indexOut ->
                    DataOutputStream(BufferedOutputStream(offsets.outputStream())).use { offsetOut ->
                        ChatLabImporter.scan(stagedId, System.currentTimeMillis(), sources) { message ->
                            sequence++
                            val messageId = "m%08d".format(sequence)
                            val row = datasetJson(sequence, messageId, message)
                            offsetOut.writeLong(dataOffset)
                            val rowBytes = row.toString().toByteArray(Charsets.UTF_8)
                            datasetOut.write(rowBytes)
                            datasetOut.write('\n'.code)
                            dataOffset += rowBytes.size + 1L
                            val indexRow = indexJson(sequence, messageId, message)
                            indexOut.write(indexRow.toString().toByteArray(Charsets.UTF_8))
                            indexOut.write('\n'.code)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            val failed = ChatLabImportPreview(
                stagedId = stagedId,
                createdAt = System.currentTimeMillis(),
                meta = null,
                members = emptyList(),
                files = emptyList(),
                messageCount = 0,
                duplicateCount = 0,
                errorCount = 1,
                warningCount = 0,
                firstTimestamp = null,
                lastTimestamp = null,
                fatal = true,
                issues = listOf(ChatLabIssue(
                    ChatLabIssueLevel.ERROR, "", null, "IMPORT_FAILED",
                    e.message ?: "导入过程失败"))
            )
            File(dir, "preview.json").writeText(previewJson(failed), Charsets.UTF_8)
            return failed
        }
        File(dir, "preview.json").writeText(previewJson(preview), Charsets.UTF_8)
        return preview
    }

    fun preview(stagedId: String): ChatLabImportPreview? = synchronized(lock) {
        runCatching { previewFromJson(JSONObject(File(File(stagesDir, stagedId), "preview.json").readText())) }
            .getOrNull()
    }

    fun commit(stagedId: String): EvidenceSession {
        synchronized(lock) {
            val sourceDir = File(stagesDir, stagedId)
            val preview = previewFromJson(JSONObject(File(sourceDir, "preview.json").readText()))
            require(preview.canCommit) { "导入预览有致命错误或没有有效消息" }
            val meta = requireNotNull(preview.meta)
            val first = requireNotNull(preview.firstTimestamp)
            val last = requireNotNull(preview.lastTimestamp)
            val target = File(importsDir, stagedId)
            target.parentFile?.mkdirs()
            require(!target.exists()) { "导入会话已存在" }
            require(sourceDir.renameTo(target)) { "无法提交导入会话" }
            val session = EvidenceSession(
                id = stagedId,
                createdAt = preview.createdAt,
                meta = meta,
                members = preview.members,
                messageCount = preview.messageCount,
                duplicateCount = preview.duplicateCount,
                errorCount = preview.errorCount,
                warningCount = preview.warningCount,
                firstTimestamp = first,
                lastTimestamp = last,
                lockedMap = null
            )
            writeSession(target, session, preview.files, preview.issues)
            runCatching { File(sourceDir, "preview.json").delete() }
            return session
        }
    }

    fun discard(stagedId: String) {
        synchronized(lock) { File(stagesDir, stagedId).deleteRecursively() }
    }

    /** Removes stale or interrupted staging directories without touching committed sessions. */
    fun cleanupStaging(maxAgeMillis: Long = 24L * 60L * 60L * 1_000L): Int = synchronized(lock) {
        val cutoff = System.currentTimeMillis() - maxAgeMillis.coerceAtLeast(0)
        var removed = 0
        stagesDir.listFiles().orEmpty().filter { it.isDirectory && it.lastModified() < cutoff }.forEach {
            if (it.deleteRecursively()) removed++
        }
        removed
    }

    /** Deletes the imported original copy and any coach handoffs that name that session. */
    fun deleteSession(sessionId: String): Boolean = synchronized(lock) {
        val dir = sessionDir(sessionId)
        val exists = dir.exists()
        val deleted = !exists || dir.deleteRecursively()
        if (deleted) {
            handoffsDir.listFiles().orEmpty().filter { file ->
                runCatching { JSONObject(file.readText()).optString("sessionId") == sessionId }.getOrDefault(false)
            }.forEach { runCatching { it.delete() } }
        }
        deleted
    }

    fun session(id: String): EvidenceSession? = synchronized(lock) { readSession(id) }

    fun latestSession(): EvidenceSession? = synchronized(lock) {
        importsDir.listFiles().orEmpty().filter { it.isDirectory }
            .mapNotNull { readSession(it.name) }
            .maxByOrNull { it.createdAt }
    }

    fun sessions(): List<EvidenceSession> = synchronized(lock) {
        importsDir.listFiles().orEmpty().filter { it.isDirectory }
            .mapNotNull { readSession(it.name) }
            .sortedByDescending { it.createdAt }
    }

    /** Explicit confirmation is part of the API contract; names never lock a mapping. */
    fun lockMapping(
        sessionId: String,
        selfMemberId: String,
        targetMemberId: String,
        confirmedByUser: Boolean
    ): EvidenceSession {
        require(confirmedByUser) { "说话人映射必须由用户明确确认" }
        require(selfMemberId != targetMemberId) { "“我”和对象必须是不同成员 ID" }
        synchronized(lock) {
            val dir = sessionDir(sessionId)
            val current = readSession(sessionId) ?: error("找不到导入会话")
            val ids = current.members.map { it.platformId }.toSet()
            require(selfMemberId in ids && targetMemberId in ids) { "所选成员 ID 不在该会话中" }
            val updated = current.copy(lockedMap = LockedSpeakerMap(
                selfMemberId = selfMemberId,
                targetMemberId = targetMemberId,
                confirmedAt = System.currentTimeMillis()
            ))
            val old = JSONObject(File(dir, "manifest.json").readText())
            writeManifest(dir, updated, old.optJSONArray("files"), old.optJSONArray("issues"))
            return updated
        }
    }

    fun page(sessionId: String, range: EvidenceRange, offset: Int = 0, limit: Int = 40): EvidencePage {
        require(offset >= 0) { "offset 不能为负" }
        val capped = limit.coerceIn(1, 100)
        synchronized(lock) {
            val session = requireLocked(sessionId)
            val rows = matchingRows(session, range)
            val refs = rows.drop(offset.coerceAtMost(rows.size)).take(capped).map { it.toRef(session) }
            return EvidencePage(sessionId, range, offset.coerceAtMost(rows.size), capped,
                rows.size, refs)
        }
    }

    fun summary(sessionId: String, range: EvidenceRange): EvidenceSummary = synchronized(lock) {
        val session = requireLocked(sessionId)
        val rows = matchingRows(session, range)
        require(rows.isNotEmpty()) { "所选成员和时间范围内没有消息" }
        EvidenceAnalysis.summary(session, range, rows)
    }

    fun chapters(sessionId: String, range: EvidenceRange): List<ChapterBoundary> = synchronized(lock) {
        val session = requireLocked(sessionId)
        EvidenceAnalysis.chapters(matchingRows(session, range))
    }

    fun open(sessionId: String, citation: Int, range: EvidenceRange? = null): EvidenceDetail? = synchronized(lock) {
        val session = requireLocked(sessionId)
        require(citation > 0) { "证据编号必须大于 0" }
        val dir = sessionDir(sessionId)
        val offsets = File(dir, "offsets.bin")
        var offset: Long? = null
        DataInputStream(offsets.inputStream().buffered()).use { input ->
            var current = 0
            while (true) {
                val value = runCatching { input.readLong() }.getOrNull() ?: break
                current++
                if (current == citation) { offset = value; break }
            }
        }
        val start = offset ?: return@synchronized null
        RandomAccessFile(File(dir, "dataset.jsonl"), "r").use { file ->
            file.seek(start)
            val line = file.readLine() ?: return@synchronized null
            val obj = JSONObject(String(line.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8))
            val detail = detailFromJson(obj, session)
            val map = requireNotNull(session.lockedMap)
            if (detail.sender != map.selfMemberId && detail.sender != map.targetMemberId) return@synchronized null
            if (range != null && detail.timestamp !in range.startSec..range.endSec) return@synchronized null
            detail
        }
    }

    fun createHandoff(sessionId: String, range: EvidenceRange, citations: List<Int>): EvidenceHandoff {
        synchronized(lock) {
            val session = requireLocked(sessionId)
            val allowed = matchingRows(session, range).map { it.evidenceNo }.toSet()
            require(citations.isNotEmpty()) { "咨询交接至少需要一个证据编号" }
            require(citations.all { it in allowed }) { "咨询交接只能包含已锁定成员和时间范围内的证据编号" }
            val token = UUID.randomUUID().toString()
            val handoff = EvidenceHandoff(
                token = token,
                sessionId = sessionId,
                range = range,
                citations = citations.distinct().filter { it > 0 }.take(24),
                createdAt = System.currentTimeMillis()
            )
            handoffsDir.mkdirs()
            File(handoffsDir, "$token.json").writeText(handoffJson(handoff).toString(), Charsets.UTF_8)
            return handoff
        }
    }

    fun handoff(token: String): EvidenceHandoff? = synchronized(lock) {
        runCatching { handoffFromJson(JSONObject(File(handoffsDir, "$token.json").readText())) }.getOrNull()
    }

    /** Compatibility read for a coach that received a handoff but kept only its session/citation. */
    fun openViaHandoff(sessionId: String, citation: Int): EvidenceDetail? = synchronized(lock) {
        val handoff = handoffsDir.listFiles().orEmpty().asSequence()
            .mapNotNull { runCatching { handoffFromJson(JSONObject(it.readText())) }.getOrNull() }
            .filter { it.sessionId == sessionId && citation in it.citations }
            .maxByOrNull { it.createdAt }
            ?: return@synchronized null
        open(sessionId, citation, handoff.range)
    }

    fun openHandoff(
        token: String,
        maxExcerpts: Int = 24,
        maxCharsPerMessage: Int = 4_000
    ): EvidenceCoachPackage? = synchronized(lock) {
        val handoff = handoff(token) ?: return@synchronized null
        val session = requireLocked(handoff.sessionId)
        val summary = summary(session.id, handoff.range)
        val chapters = chapters(session.id, handoff.range)
        var truncated = false
        val excerpts = handoff.citations.take(maxExcerpts.coerceIn(1, 80)).mapNotNull { citation ->
            val detail = open(session.id, citation, handoff.range) ?: return@mapNotNull null
            val content = detail.content
            if (content != null && content.length > maxCharsPerMessage.coerceAtLeast(200)) {
                truncated = true
                detail.copy(
                    content = content.take(maxCharsPerMessage.coerceAtLeast(200)),
                    displayText = detail.displayText.take(maxCharsPerMessage.coerceAtLeast(200))
                )
            } else detail
        }
        return@synchronized EvidenceCoachPackage(
            handoff = handoff,
            title = session.meta.name,
            mapping = requireNotNull(session.lockedMap),
            summary = summary.text,
            excerpts = excerpts,
            chapters = chapters,
            truncated = truncated
        )
    }

    fun openContext(
        sessionId: String,
        citation: Int,
        range: EvidenceRange,
        before: Int = 2,
        after: Int = 2
    ): List<EvidenceDetail> {
        val target = open(sessionId, citation, range) ?: return emptyList()
        val startCitation = (citation - before.coerceIn(0, 10)).coerceAtLeast(1)
        val endCitation = citation + after.coerceIn(0, 10)
        val details = ArrayList<EvidenceDetail>()
        for (number in startCitation..endCitation) open(sessionId, number, range)?.let(details::add)
        return if (details.any { it.citation == target.citation }) details else details + target
    }

    private fun matchingRows(session: EvidenceSession, range: EvidenceRange): List<EvidenceIndexRow> {
        val map = requireNotNull(session.lockedMap) { "请先确认并锁定说话人映射" }
        val result = ArrayList<EvidenceIndexRow>()
        File(sessionDir(session.id), "index.jsonl").bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                if (line.isBlank()) return@forEach
                val row = indexFromJson(JSONObject(line))
                if (row.timestamp in range.startSec..range.endSec &&
                    (row.sender == map.selfMemberId || row.sender == map.targetMemberId)) {
                    result.add(row)
                }
            }
        }
        result.sortWith(compareBy<EvidenceIndexRow> { it.timestamp }.thenBy { it.evidenceNo })
        return result
    }

    private fun requireLocked(sessionId: String): EvidenceSession {
        val session = readSession(sessionId) ?: error("找不到导入会话")
        require(session.lockedMap != null) { "请先按成员 ID 明确确认并锁定说话人映射" }
        return session
    }

    private fun sessionDir(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9-]{8,64}"))) { "无效的会话 ID" }
        return File(importsDir, id)
    }

    private fun readSession(id: String): EvidenceSession? = runCatching {
        val obj = JSONObject(File(sessionDir(id), "manifest.json").readText())
        sessionFromJson(obj)
    }.getOrNull()

    private fun writeSession(
        dir: File,
        session: EvidenceSession,
        files: List<ChatLabFileStats>,
        issues: List<ChatLabIssue>
    ) {
        dir.mkdirs()
        val filesArray = JSONArray().apply { files.forEach { put(fileStatsJson(it)) } }
        val issuesArray = JSONArray().apply { issues.forEach { put(issueJson(it)) } }
        writeManifest(dir, session, filesArray, issuesArray)
    }

    private fun writeManifest(dir: File, session: EvidenceSession, files: JSONArray?, issues: JSONArray?) {
        val obj = JSONObject()
            .put("schema", 1)
            .put("id", session.id)
            .put("createdAt", session.createdAt)
            .put("meta", metaJson(session.meta))
            .put("members", membersJson(session.members))
            .put("messageCount", session.messageCount)
            .put("duplicateCount", session.duplicateCount)
            .put("errorCount", session.errorCount)
            .put("warningCount", session.warningCount)
            .put("firstTimestamp", session.firstTimestamp)
            .put("lastTimestamp", session.lastTimestamp)
            .put("lockedMap", session.lockedMap?.let { mapJson(it) } ?: JSONObject.NULL)
            .put("files", files ?: JSONArray())
            .put("issues", issues ?: JSONArray())
        File(dir, "manifest.json").writeText(obj.toString(), Charsets.UTF_8)
    }

    private fun datasetJson(no: Int, id: String, message: ChatLabMessage): JSONObject = JSONObject()
        .put("evidenceNo", no)
        .put("messageId", id)
        .put("sourceName", message.sourceName)
        .put("sourceRecord", message.sourceRecord)
        .put("platformMessageId", message.platformMessageId ?: JSONObject.NULL)
        .put("sender", message.sender)
        .put("accountName", message.accountName)
        .put("groupNickname", message.groupNickname ?: JSONObject.NULL)
        .put("timestamp", message.timestamp)
        .put("type", message.type)
        .put("content", message.content ?: JSONObject.NULL)
        .put("replyToMessageId", message.replyToMessageId ?: JSONObject.NULL)

    private fun indexJson(no: Int, id: String, message: ChatLabMessage): JSONObject = JSONObject()
        .put("evidenceNo", no)
        .put("messageId", id)
        .put("sender", message.sender)
        .put("timestamp", message.timestamp)
        .put("type", message.type)
        .put("preview", message.displayText.take(160).replace('\n', ' '))

    private fun indexFromJson(obj: JSONObject) = EvidenceIndexRow(
        evidenceNo = obj.getInt("evidenceNo"),
        messageId = obj.getString("messageId"),
        sender = obj.getString("sender"),
        timestamp = obj.getLong("timestamp"),
        type = obj.getInt("type"),
        preview = obj.optString("preview")
    )

    private fun detailFromJson(obj: JSONObject, session: EvidenceSession): EvidenceDetail {
        val sender = obj.getString("sender")
        val map = requireNotNull(session.lockedMap)
        val type = obj.getInt("type")
        val content = if (obj.isNull("content")) null else obj.optString("content")
        val message = ChatLabMessage(
            sourceName = obj.getString("sourceName"),
            sourceRecord = obj.getInt("sourceRecord"),
            platformMessageId = if (obj.isNull("platformMessageId")) null else obj.optString("platformMessageId"),
            sender = sender,
            accountName = obj.getString("accountName"),
            groupNickname = if (obj.isNull("groupNickname")) null else obj.optString("groupNickname"),
            timestamp = obj.getLong("timestamp"),
            type = type,
            content = content,
            replyToMessageId = if (obj.isNull("replyToMessageId")) null else obj.optString("replyToMessageId")
        )
        return EvidenceDetail(
            citation = obj.getInt("evidenceNo"),
            messageId = obj.getString("messageId"),
            sender = sender,
            speaker = if (sender == map.selfMemberId) "我" else "对象",
            accountName = message.accountName,
            groupNickname = message.groupNickname,
            timestamp = message.timestamp,
            type = type,
            content = content,
            displayText = message.displayText,
            platformMessageId = message.platformMessageId,
            sourceName = message.sourceName,
            sourceRecord = message.sourceRecord
        )
    }

    private fun previewJson(preview: ChatLabImportPreview): String = JSONObject()
        .put("stagedId", preview.stagedId)
        .put("createdAt", preview.createdAt)
        .put("meta", preview.meta?.let(::metaJson) ?: JSONObject.NULL)
        .put("members", membersJson(preview.members))
        .put("files", JSONArray().apply { preview.files.forEach { put(fileStatsJson(it)) } })
        .put("messageCount", preview.messageCount)
        .put("duplicateCount", preview.duplicateCount)
        .put("errorCount", preview.errorCount)
        .put("warningCount", preview.warningCount)
        .put("firstTimestamp", preview.firstTimestamp ?: JSONObject.NULL)
        .put("lastTimestamp", preview.lastTimestamp ?: JSONObject.NULL)
        .put("fatal", preview.fatal)
        .put("issues", JSONArray().apply { preview.issues.forEach { put(issueJson(it)) } })
        .toString()

    private fun previewFromJson(obj: JSONObject): ChatLabImportPreview = ChatLabImportPreview(
        stagedId = obj.getString("stagedId"),
        createdAt = obj.getLong("createdAt"),
        meta = if (obj.isNull("meta")) null else metaFromJson(obj.getJSONObject("meta")),
        members = membersFromJson(obj.optJSONArray("members") ?: JSONArray()),
        files = fileStatsFromJson(obj.optJSONArray("files") ?: JSONArray()),
        messageCount = obj.getInt("messageCount"),
        duplicateCount = obj.getInt("duplicateCount"),
        errorCount = obj.getInt("errorCount"),
        warningCount = obj.getInt("warningCount"),
        firstTimestamp = if (obj.isNull("firstTimestamp")) null else obj.getLong("firstTimestamp"),
        lastTimestamp = if (obj.isNull("lastTimestamp")) null else obj.getLong("lastTimestamp"),
        fatal = obj.getBoolean("fatal"),
        issues = issuesFromJson(obj.optJSONArray("issues") ?: JSONArray())
    )

    private fun sessionFromJson(obj: JSONObject) = EvidenceSession(
        id = obj.getString("id"),
        createdAt = obj.getLong("createdAt"),
        meta = metaFromJson(obj.getJSONObject("meta")),
        members = membersFromJson(obj.getJSONArray("members")),
        messageCount = obj.getInt("messageCount"),
        duplicateCount = obj.getInt("duplicateCount"),
        errorCount = obj.getInt("errorCount"),
        warningCount = obj.getInt("warningCount"),
        firstTimestamp = obj.getLong("firstTimestamp"),
        lastTimestamp = obj.getLong("lastTimestamp"),
        lockedMap = if (obj.isNull("lockedMap")) null else mapFromJson(obj.getJSONObject("lockedMap"))
    )

    private fun metaJson(meta: ChatLabMeta) = JSONObject()
        .put("name", meta.name)
        .put("platform", meta.platform)
        .put("type", meta.type)
        .put("groupId", meta.groupId ?: JSONObject.NULL)
        .put("ownerId", meta.ownerId ?: JSONObject.NULL)

    private fun metaFromJson(obj: JSONObject) = ChatLabMeta(
        name = obj.getString("name"),
        platform = obj.getString("platform"),
        type = obj.getString("type"),
        groupId = if (obj.isNull("groupId")) null else obj.optString("groupId"),
        ownerId = if (obj.isNull("ownerId")) null else obj.optString("ownerId")
    )

    private fun membersJson(members: List<ChatLabMember>) = JSONArray().apply {
        members.forEach { member ->
            put(JSONObject()
                .put("platformId", member.platformId)
                .put("accountName", member.accountName)
                .put("groupNickname", member.groupNickname ?: JSONObject.NULL)
                .put("aliases", JSONArray(member.aliases))
                .put("roles", JSONArray(member.roles))
                .put("inferredFromMessage", member.inferredFromMessage))
        }
    }

    private fun membersFromJson(array: JSONArray): List<ChatLabMember> = (0 until array.length()).map { i ->
        val obj = array.getJSONObject(i)
        ChatLabMember(
            platformId = obj.getString("platformId"),
            accountName = obj.getString("accountName"),
            groupNickname = if (obj.isNull("groupNickname")) null else obj.optString("groupNickname"),
            aliases = obj.optJSONArray("aliases")?.let { strings(it) }.orEmpty(),
            roles = obj.optJSONArray("roles")?.let { strings(it) }.orEmpty(),
            inferredFromMessage = obj.optBoolean("inferredFromMessage")
        )
    }

    private fun fileStatsJson(stats: ChatLabFileStats) = JSONObject()
        .put("sourceName", stats.sourceName)
        .put("format", stats.format.name)
        .put("bytes", stats.bytes)
        .put("records", stats.records)
        .put("validMessages", stats.validMessages)
        .put("duplicates", stats.duplicates)
        .put("errors", stats.errors)
        .put("warnings", stats.warnings)

    private fun fileStatsFromJson(array: JSONArray): List<ChatLabFileStats> = (0 until array.length()).map { i ->
        val obj = array.getJSONObject(i)
        ChatLabFileStats(
            sourceName = obj.getString("sourceName"),
            format = ChatLabFileFormat.valueOf(obj.getString("format")),
            bytes = obj.getLong("bytes"),
            records = obj.getInt("records"),
            validMessages = obj.getInt("validMessages"),
            duplicates = obj.getInt("duplicates"),
            errors = obj.getInt("errors"),
            warnings = obj.getInt("warnings")
        )
    }

    private fun issueJson(issue: ChatLabIssue) = JSONObject()
        .put("level", issue.level.name)
        .put("sourceName", issue.sourceName)
        .put("record", issue.record ?: JSONObject.NULL)
        .put("code", issue.code)
        .put("message", issue.message)

    private fun issuesFromJson(array: JSONArray): List<ChatLabIssue> = (0 until array.length()).map { i ->
        val obj = array.getJSONObject(i)
        ChatLabIssue(
            level = ChatLabIssueLevel.valueOf(obj.getString("level")),
            sourceName = obj.optString("sourceName"),
            record = if (obj.isNull("record")) null else obj.getInt("record"),
            code = obj.getString("code"),
            message = obj.getString("message")
        )
    }

    private fun mapJson(map: LockedSpeakerMap) = JSONObject()
        .put("selfMemberId", map.selfMemberId)
        .put("targetMemberId", map.targetMemberId)
        .put("confirmedAt", map.confirmedAt)

    private fun mapFromJson(obj: JSONObject) = LockedSpeakerMap(
        selfMemberId = obj.getString("selfMemberId"),
        targetMemberId = obj.getString("targetMemberId"),
        confirmedAt = obj.getLong("confirmedAt")
    )

    private fun handoffJson(value: EvidenceHandoff) = JSONObject()
        .put("token", value.token)
        .put("sessionId", value.sessionId)
        .put("startSec", value.range.startSec)
        .put("endSec", value.range.endSec)
        .put("citations", JSONArray(value.citations))
        .put("createdAt", value.createdAt)

    private fun handoffFromJson(obj: JSONObject) = EvidenceHandoff(
        token = obj.getString("token"),
        sessionId = obj.getString("sessionId"),
        range = EvidenceRange(obj.getLong("startSec"), obj.getLong("endSec")),
        citations = obj.getJSONArray("citations").let { array ->
            (0 until array.length()).mapNotNull { i -> (array.opt(i) as? Number)?.toInt() }
        },
        createdAt = obj.getLong("createdAt")
    )

    private fun strings(array: JSONArray): List<String> = (0 until array.length()).mapNotNull { i ->
        array.opt(i) as? String
    }

    companion object {
        @Volatile private var instance: EvidenceStore? = null

        fun get(context: Context): EvidenceStore = instance ?: synchronized(this) {
            instance ?: EvidenceStore(File(context.applicationContext.filesDir, "evidence")).also { instance = it }
        }
    }
}
