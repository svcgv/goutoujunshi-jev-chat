package com.jev.probe

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.jev.probe.evidence.ChapterBoundary
import com.jev.probe.evidence.ChatLabImportPreview
import com.jev.probe.evidence.EvidenceCoachApi
import com.jev.probe.evidence.EvidenceDetail
import com.jev.probe.evidence.EvidenceDisplayFormat
import com.jev.probe.evidence.EvidencePage
import com.jev.probe.evidence.EvidenceRange
import com.jev.probe.evidence.EvidenceSession
import com.jev.probe.evidence.EvidenceSource
import com.jev.probe.evidence.EvidenceStore
import com.jev.probe.evidence.EvidenceSummary
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Phone-side ChatLab v0.0.2 import and evidence workspace.
 *
 * Coach owns the Manifest registration. This Activity itself carries only a
 * session id in its launch Intent; record text is read by [EvidenceStore] on demand.
 */
class EvidenceImportActivity : AppCompatActivity() {
    private lateinit var store: EvidenceStore
    private lateinit var container: LinearLayout
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var preview: ChatLabImportPreview? = null
    private var session: EvidenceSession? = null
    private var range: EvidenceRange? = null
    private var page: EvidencePage? = null
    private var summary: EvidenceSummary? = null
    private var chapters: List<ChapterBoundary> = emptyList()

    private val accent = Color.parseColor("#2B5245")
    private val ink = Color.parseColor("#111827")
    private val sub = Color.parseColor("#6B7280")

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        stage(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = EvidenceStore.get(this)
        runCatching { store.cleanupStaging() }
        window.decorView.setBackgroundColor(Color.parseColor("#F2F3F5"))
        val scroll = ScrollView(this)
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(30))
        }
        container.padForSystemBars()
        scroll.addView(container)
        setContentView(scroll)

        val sessionId = savedInstanceState?.getString(STATE_SESSION)
            ?: intent.getStringExtra(EXTRA_SESSION_ID)
        val previewId = savedInstanceState?.getString(STATE_PREVIEW)
        if (!sessionId.isNullOrBlank()) {
            session = store.session(sessionId)
        }
        if (!previewId.isNullOrBlank() && session == null) {
            preview = store.preview(previewId)
        }
        val start = savedInstanceState?.getLong(STATE_START, Long.MIN_VALUE) ?: Long.MIN_VALUE
        val end = savedInstanceState?.getLong(STATE_END, Long.MIN_VALUE) ?: Long.MIN_VALUE
        val offset = savedInstanceState?.getInt(STATE_OFFSET, 0) ?: 0
        if (start != Long.MIN_VALUE && end != Long.MIN_VALUE) range = EvidenceRange(start, end)

        when {
            session?.lockedMap != null -> loadEvidence(range ?: session?.let {
                EvidenceRange(it.firstTimestamp, it.lastTimestamp)
            } ?: return renderStart(), offset)
            session != null -> renderMapping(requireNotNull(session))
            preview != null -> renderPreview(requireNotNull(preview))
            else -> renderStart()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        session?.let { outState.putString(STATE_SESSION, it.id) }
        preview?.let { outState.putString(STATE_PREVIEW, it.stagedId) }
        range?.let {
            outState.putLong(STATE_START, it.startSec)
            outState.putLong(STATE_END, it.endSec)
        }
        outState.putInt(STATE_OFFSET, page?.offset ?: 0)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun renderStart() {
        clear()
        add(title("ChatLab 证据导入"))
        add(text("从手机文件选择器读取 ChatLab v0.0.2 JSON/JSONL。只导入你主动选择的文件；不读取微信、QQ 数据库，也不上传原文件。", 13f, sub))
        add(button("选择 JSON / JSONL（可多选）") {
            picker.launch(arrayOf(
                "application/json",
                "application/x-ndjson",
                "text/plain",
                "application/octet-stream"
            ))
        })
        add(note("JSONL 可省略 members，会按 message.sender 汇集；同名成员只要 platformId 不同就保持为不同对象。"))
        val sessions = store.sessions().take(5)
        if (sessions.isNotEmpty()) {
            add(section("本机已导入会话"))
            sessions.forEach { imported ->
                add(text("${imported.meta.name} · ${imported.messageCount} 条 · " +
                    if (imported.lockedMap == null) "未锁定" else "已锁定", 12f, sub))
                add(button("继续：${imported.meta.name}", outlined = true) {
                    session = imported
                    if (imported.lockedMap == null) renderMapping(imported)
                    else loadEvidence(EvidenceRange(imported.firstTimestamp, imported.lastTimestamp), 0)
                })
                add(button("删除本机导入：${imported.meta.name}", outlined = true) {
                    confirmDelete(imported)
                })
            }
        }
    }

    private fun stage(uris: List<Uri>) {
        clear()
        add(title("读取预览"))
        add(text("正在流式计数、校验并去重。大文件不会把全部正文放进界面状态。", 13f, sub))
        worker.submit {
            val sources = uris.map { uri ->
                EvidenceSource(displayName(uri), declaredBytes(uri)) {
                    contentResolver.openInputStream(uri) ?: error("无法读取 ${displayName(uri)}")
                }
            }
            val result = runCatching { store.stage(sources) }
            main.post {
                if (isFinishing || isDestroyed) return@post
                result.onSuccess {
                    preview = it
                    renderPreview(it)
                }.onFailure { renderError(it.message ?: "导入预览失败") }
            }
        }
    }

    private fun renderPreview(value: ChatLabImportPreview) {
        clear()
        add(title("导入预览"))
        val meta = value.meta
        if (meta != null) {
            add(card("${meta.name}\n${meta.platform} · ${if (meta.isPrivate) "私聊" else "群聊"}"))
        }
        add(card(buildString {
            append("有效消息：${value.messageCount} 条\n")
            append("重复：${value.duplicateCount} 条\n")
            append("错误：${value.errorCount} 项 · 警告：${value.warningCount} 项\n")
            value.firstTimestamp?.let { append("范围：${time(it)} 至 ${time(value.lastTimestamp ?: it)}") }
        }))
        add(note("提交后保存范围：所选文件中的全部有效、去重后消息原文副本，位于本应用私有目录。" +
            "它用于按成员 ID/时间范围取证和原文回看，直到你删除该导入会话。" +
            "它不是精简长期记忆，不会自动写入关系档案或跨任务记忆；原文件本身不会上传。"))
        if (value.members.isNotEmpty()) {
            add(section("成员（按 ID 区分）"))
            value.members.take(30).forEach { member ->
                add(text("${member.accountName} · ID ${member.platformId}${if (member.inferredFromMessage) " · 由消息汇集" else ""}", 13f, ink))
            }
            if (value.members.size > 30) add(text("另有 ${value.members.size - 30} 个成员", 12f, sub))
        }
        if (value.files.isNotEmpty()) {
            add(section("文件"))
            value.files.forEach { file ->
                add(text("${file.sourceName} · ${file.format} · ${file.validMessages} 条 · 重复 ${file.duplicates} · 错误 ${file.errors}", 12f, sub))
            }
        }
        if (value.issues.isNotEmpty()) {
            add(section("诊断（不显示消息正文）"))
            value.issues.take(20).forEach { issue ->
                add(text("${issue.level} · ${issue.code}${issue.record?.let { " · 第 $it 行" } ?: ""}\n${issue.message}", 12f,
                    if (issue.level.name == "ERROR") Color.parseColor("#B42318") else sub))
            }
            if (value.errorCount + value.warningCount > value.issues.size) {
                add(text("诊断仅展示前 ${value.issues.size} 项；计数保留全部。", 12f, sub))
            }
        }
        if (value.canCommit) {
            add(button("确认写入本机证据库") { commit(value) })
        } else {
            add(note("预览存在致命错误或没有可导入消息，不能提交。请修正文件后重选。", error = true))
        }
        add(button("取消并删除本次临时文件", outlined = true) {
            store.discard(value.stagedId)
            preview = null
            renderStart()
        })
    }

    private fun commit(value: ChatLabImportPreview) {
        val result = runCatching { store.commit(value.stagedId) }
        result.onSuccess {
            preview = null
            session = it
            renderMapping(it)
        }.onFailure { renderError(it.message ?: "无法写入证据库") }
    }

    private fun renderMapping(value: EvidenceSession) {
        clear()
        add(title("锁定说话人映射"))
        add(text("对象：${value.meta.name} · 有效消息 ${value.messageCount} 条", 13f, sub))
        val owner = value.meta.ownerId
        if (owner != null) add(note("文件声明 ownerId=$owner。仍须由你明确选择，程序不会自动把昵称或 ownerId 当作确认。"))
        else add(note("文件没有 ownerId。请按成员 ID 明确选择“我”和“对象”。"))

        val labels = listOf("请选择成员") + value.members.map {
            "${it.accountName} · ID ${it.platformId}"
        }
        val self = Spinner(this).apply {
            adapter = ArrayAdapter(this@EvidenceImportActivity, android.R.layout.simple_spinner_dropdown_item, labels)
        }
        val target = Spinner(this).apply {
            adapter = ArrayAdapter(this@EvidenceImportActivity, android.R.layout.simple_spinner_dropdown_item, labels)
        }
        add(section("我（用户）"))
        add(self)
        add(section("对象"))
        add(target)
        val confirm = CheckBox(this).apply {
            text = "我已核对成员 ID；我＝选择前者，对象＝选择后者。此后不按同名、左右、语气或性别静默翻转。"
            setTextColor(ink)
        }
        add(confirm)
        add(button("明确确认并锁定") {
            val selfMember = value.members.getOrNull(self.selectedItemPosition - 1)
            val targetMember = value.members.getOrNull(target.selectedItemPosition - 1)
            if (selfMember == null || targetMember == null || selfMember.platformId == targetMember.platformId) {
                toast("请选择两个不同的成员 ID")
                return@button
            }
            if (!confirm.isChecked) {
                toast("必须勾选明确确认后才能锁定")
                return@button
            }
            val updated = runCatching {
                store.lockMapping(value.id, selfMember.platformId, targetMember.platformId, true)
            }.getOrElse { renderError(it.message ?: "锁定失败"); return@button }
            session = updated
            range = EvidenceRange(updated.firstTimestamp, updated.lastTimestamp)
            loadEvidence(requireNotNull(range), 0)
        })
    }

    private fun renderRangeEditor(value: EvidenceSession) {
        clear()
        val map = requireNotNull(value.lockedMap)
        add(title("按成员 ID 与时间范围取证"))
        add(card("我＝${memberName(value, map.selfMemberId)} · ID ${map.selfMemberId}\n对象＝${memberName(value, map.targetMemberId)} · ID ${map.targetMemberId}"))
        val start = edit(time(range?.startSec ?: value.firstTimestamp))
        val end = edit(time(range?.endSec ?: value.lastTimestamp))
        add(section("开始时间（本机时区）"))
        add(start)
        add(section("结束时间（本机时区）"))
        add(end)
        add(button("核对范围并生成摘要") {
            val parsedStart = parseTime(start.text.toString())
            val parsedEnd = parseTime(end.text.toString())
            if (parsedStart == null || parsedEnd == null) {
                toast("时间格式应为 yyyy-MM-dd HH:mm:ss")
                return@button
            }
            if (parsedStart > parsedEnd) {
                toast("开始时间不能晚于结束时间")
                return@button
            }
            val selected = EvidenceRange(parsedStart, parsedEnd)
            range = selected
            loadEvidence(selected, 0)
        })
        add(button("重新选择成员映射", outlined = true) {
            // A new explicit checkbox is still required; this only reopens the picker.
            renderMapping(value)
        })
        add(button("删除本机导入会话", outlined = true) { confirmDelete(value) })
    }

    private fun loadEvidence(selected: EvidenceRange, offset: Int) {
        val current = session ?: return renderStart()
        range = selected
        clear()
        add(title("核对证据"))
        add(text("正在按锁定成员 ID 和时间范围分批读取索引…", 13f, sub))
        worker.submit {
            val result = runCatching {
                val summary = store.summary(current.id, selected)
                val page = store.page(current.id, selected, offset.coerceAtLeast(0), 40)
                val chapters = store.chapters(current.id, selected)
                Triple(summary, page, chapters)
            }
            main.post {
                if (isFinishing || isDestroyed) return@post
                result.onSuccess { (summary, page, chapters) ->
                    this.summary = summary
                    this.page = page
                    this.chapters = chapters
                    renderEvidence(current, summary, page, chapters)
                }.onFailure { renderError(it.message ?: "范围核对失败") }
            }
        }
    }

    private fun renderEvidence(
        value: EvidenceSession,
        summary: EvidenceSummary,
        page: EvidencePage,
        chapters: List<ChapterBoundary>
    ) {
        clear()
        add(title("证据摘要与原文回看"))
        add(card(summary.text))
        add(text(EvidenceDisplayFormat.stats(summary), 12f, sub))
        if (summary.lowSampleNotice != null) add(note(summary.lowSampleNotice, error = false))

        add(section("章节交界"))
        if (chapters.isEmpty()) add(note("所选范围没有可显示章节。"))
        chapters.take(12).forEach { chapter ->
            add(text("第 ${chapter.index} 章 · #${chapter.firstCitation}–#${chapter.lastCitation} · ${chapter.messageCount} 条 · ${chapter.reason}",
                12f, ink))
            add(text("${time(chapter.startsAt)} → ${time(chapter.endsAt)}", 12f, sub))
        }

        add(section("本批证据 ${page.offset + 1}–${page.offset + page.refs.size} / ${page.total}"))
        page.refs.forEach { ref ->
            val row = text("[#${ref.citation}] ${time(ref.timestamp)} · ${ref.speaker}\n${ref.preview}", 13f, ink).apply {
                background = round(dp(10), Color.WHITE)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { openOriginal(value.id, ref.citation, summary.range) }
            }
            add(row)
        }
        add(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            if (page.hasPrevious) addView(button("上一批", outlined = true) {
                loadEvidence(summary.range, (page.offset - 40).coerceAtLeast(0))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (page.hasNext) addView(button("下一批", outlined = true) {
                loadEvidence(summary.range, page.offset + 40)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })

        add(button("交给军师咨询（只生成短 token）") {
            val citations = (summary.samples.map { it.citation } + page.refs.map { it.citation })
                .distinct().take(24)
            val handoff = store.createHandoff(value.id, summary.range, citations)
            setResult(RESULT_OK, Intent()
                .putExtra(EXTRA_SESSION_ID, value.id)
                .putExtra(EvidenceCoachApi.EXTRA_HANDOFF_TOKEN, handoff.token))
            startActivity(Intent(this, CoachActivity::class.java)
                .putExtra(CoachActivity.EXTRA_TASK, "consult")
                .putExtra(CoachActivity.EXTRA_AUTO_START, true)
                .putExtra(EvidenceCoachApi.EXTRA_HANDOFF_TOKEN, handoff.token))
        })
        add(button("修改核对范围", outlined = true) { renderRangeEditor(value) })
        add(button("删除本机导入会话", outlined = true) { confirmDelete(value) })
    }

    private fun openOriginal(sessionId: String, citation: Int, selectedRange: EvidenceRange) {
        val detail = runCatching { store.open(sessionId, citation, selectedRange) }.getOrNull()
        if (detail == null) {
            toast("找不到证据 #$citation")
            return
        }
        val body = buildString {
            append("[$citation] ${detail.speaker} · ${detail.accountName}\n")
            append("发送者 ID：${detail.sender}\n")
            append("时间：${time(detail.timestamp)}\n")
            append("类型：${detail.type} · 来源：${detail.sourceName} 第 ${detail.sourceRecord} 条\n\n")
            append(detail.displayText)
            if (detail.content == null) append("\n\n原始 content=null；此处仅显示类型占位。")
            else if (detail.content != detail.displayText) {
                append("\n\n原始 content：\n")
                append(detail.content)
            }
        }
        val view = TextView(this).apply {
            text = body
            textSize = 14f
            setTextColor(ink)
            setTextIsSelectable(true)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("原文证据 #$citation")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun confirmDelete(value: EvidenceSession) {
        AlertDialog.Builder(this)
            .setTitle("删除本机导入会话？")
            .setMessage("将删除“${value.meta.name}”的原文副本、索引和已生成的咨询 tokens；原始手机文件不受影响。此操作不能撤销。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                val deleted = runCatching { store.deleteSession(value.id) }.getOrDefault(false)
                if (!deleted) {
                    toast("删除失败，请稍后重试")
                } else {
                    if (session?.id == value.id) session = null
                    if (preview?.stagedId == value.id) preview = null
                    page = null
                    summary = null
                    range = null
                    renderStart()
                }
            }
            .show()
    }

    private fun renderError(message: String) {
        clear()
        add(title("证据导入失败"))
        add(note(message, error = true))
        add(button("返回", outlined = true) {
            if (session != null) renderMapping(requireNotNull(session)) else renderStart()
        })
    }

    private fun displayName(uri: Uri): String {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "chatlab.jsonl"
    }

    private fun declaredBytes(uri: Uri): Long? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    }.getOrNull()

    private fun memberName(session: EvidenceSession, id: String): String =
        session.members.firstOrNull { it.platformId == id }?.accountName ?: id

    private fun parseTime(raw: String): Long? = runCatching {
        LocalDateTime.parse(raw.trim(), TIME_FORMAT).atZone(ZoneId.systemDefault()).toEpochSecond()
    }.getOrNull()

    private fun time(sec: Long): String = Instant.ofEpochSecond(sec)
        .atZone(ZoneId.systemDefault()).format(TIME_FORMAT)

    private fun clear() = container.removeAllViews()

    private fun add(view: View) = container.addView(view, LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(10) })

    private fun title(value: String) = TextView(this).apply {
        text = value; textSize = 24f; setTextColor(ink); setTypeface(typeface, Typeface.BOLD)
    }

    private fun text(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color)
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    private fun section(value: String) = TextView(this).apply {
        text = value; textSize = 13f; setTextColor(sub); setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(10), 0, 0)
    }

    private fun card(value: String) = TextView(this).apply {
        text = value; textSize = 14f; setTextColor(ink)
        background = round(dp(12), Color.WHITE)
        setPadding(dp(13), dp(12), dp(13), dp(12))
        setLineSpacing(dp(3).toFloat(), 1f)
        setTextIsSelectable(true)
    }

    private fun note(value: String, error: Boolean = false) = TextView(this).apply {
        text = value; textSize = 12f
        setTextColor(if (error) Color.parseColor("#B42318") else sub)
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    private fun edit(value: String) = EditText(this).apply {
        setText(value); textSize = 14f; setTextColor(ink)
        inputType = InputType.TYPE_CLASS_DATETIME
        background = round(dp(10), Color.WHITE, stroke = true)
        setPadding(dp(11), dp(9), dp(11), dp(9))
    }

    private fun button(value: String, outlined: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = value; textSize = 14f; isAllCaps = false
        setTextColor(if (outlined) accent else Color.WHITE)
        background = round(dp(10), if (outlined) Color.WHITE else accent, stroke = outlined)
        setOnClickListener { onClick() }
    }

    private fun round(radius: Int, color: Int, stroke: Boolean = false) = GradientDrawable().apply {
        cornerRadius = radius.toFloat(); setColor(color)
        if (stroke) setStroke(dp(1), Color.parseColor("#CBD5E1"))
    }

    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).roundToInt()

    companion object {
        const val EXTRA_SESSION_ID = "evidence_session_id"
        private const val STATE_SESSION = "evidence_state_session"
        private const val STATE_PREVIEW = "evidence_state_preview"
        private const val STATE_START = "evidence_state_start"
        private const val STATE_END = "evidence_state_end"
        private const val STATE_OFFSET = "evidence_state_offset"
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }
}
