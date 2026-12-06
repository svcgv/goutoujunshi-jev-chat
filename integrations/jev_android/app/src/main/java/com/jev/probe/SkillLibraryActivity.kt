package com.jev.probe

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.text.Editable
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.jev.probe.core.skill.SkillCatalog
import kotlin.math.roundToInt

/**
 * Independent, offline browser for the bundled skill: categories, search,
 * verbatim section reading, internal links and a back stack.
 */
class SkillLibraryActivity : AppCompatActivity() {

    private lateinit var catalog: SkillCatalog
    private lateinit var scroll: ScrollView
    private lateinit var container: LinearLayout
    private var query = ""
    private var category = SkillCatalog.Category.ALL
    private var lastSearch: EditText? = null
    private val stack = ArrayDeque<SkillCatalog.Reference>()

    private val accent = Color.parseColor("#2B5245")
    private val ink = Color.parseColor("#111827")
    private val sub = Color.parseColor("#6B7280")
    private val pillOff = Color.parseColor("#EEF1F5")

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(), resources.displayMetrics).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        catalog = SkillCatalog.get(this)
        window.decorView.setBackgroundColor(Color.parseColor("#F2F3F5"))
        scroll = ScrollView(this)
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(30))
        }
        container.padForSystemBars()
        scroll.addView(container)
        setContentView(scroll)
        val ref = intent.getStringExtra(EXTRA_SECTION_ID)?.let { catalog.referenceFor(it) }
        if (ref != null) open(ref) else renderList()
    }

    override fun onBackPressed() {
        if (stack.isNotEmpty()) {
            stack.removeLast()
            renderList()
        } else {
            super.onBackPressed()
        }
    }

    // --------------------------------------------------------------- list

    private fun renderList() {
        title("技能资料库")
        caption("完整技能原文，仅存在本机。章节引用可追到原文行号。")
        val search = EditText(this).apply {
            hint = "搜索标题或正文，例如：边界、邀约、MBTI"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 14f
            setTextColor(ink)
            setHintTextColor(sub)
            background = round(dp(10), Color.WHITE, false)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        if (lastSearch !== search) {
            lastSearch = search
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val next = s?.toString().orEmpty()
                    if (next == query) return
                    query = next
                    renderList()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        search.setText(query)
        container.addView(search)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        SkillCatalog.Category.entries.forEach { item ->
            row.addView(pill(item.label, item == category) { category = item; renderList() })
        }
        container.addView(row)
        val docs = catalog.search(query, category, limit = catalog.documents.size)
        caption("${docs.size} 份资料")
        if (docs.isEmpty()) {
            container.addView(cardText("没有匹配的资料。换个词试试。"))
        } else {
            docs.forEach { doc ->
                container.addView(cardText("${doc.title}\n${doc.category.label} · ${doc.path}") {
                    open(catalog.referenceForPath(doc.path) ?: return@cardText)
                })
            }
        }
    }

    // -------------------------------------------------------------- reader

    private fun open(reference: SkillCatalog.Reference) {
        reference.externalUrl?.let {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
            return
        }
        stack.addLast(reference)
        container.removeAllViews()
        val path = reference.documentPath
        if (path != null && reference.sectionId != null && reference.line != null) {
            title(reference.title)
            caption("原文 $path · 第 ${reference.line}–${reference.endLine ?: reference.line} 行")
        } else {
            title(reference.title)
            caption(path.orEmpty())
        }
        val body = TextView(this).apply {
            this.text = readerBodyText(reference)
            textSize = 14f
            setTextColor(ink)
            setLineSpacing(4f, 1.08f)
            background = round(dp(12), Color.WHITE, false)
            setPadding(dp(14), dp(12), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
            movementMethod = LinkMovementMethod.getInstance()
            setOnClickListener { link ->
                (link as? android.text.Spannable)?.let { openLink(it) }
            }
        }
        container.addView(body)
        val back = TextView(this).apply {
            text = "← 返回目录"
            textSize = 14f
            setTextColor(accent)
            setPadding(dp(4), dp(14), dp(4), dp(6))
            setOnClickListener {
                if (stack.isNotEmpty()) stack.removeLast()
                renderList()
            }
        }
        container.addView(back)
        scroll.scrollTo(0, 0)
    }

    /** Convert only local Markdown links into clickable in-app references. */
    internal fun markdownLinks(markdown: String): String {
        val pattern = Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)")
        return pattern.replace(markdown) { match ->
            val label = match.groupValues[1]
            val target = match.groupValues[2]
            if (target.contains("://")) {
                "<a href=\"${target.replace("\"", "&quot;")}\">$label</a>"
            } else {
                val resolved = resolvePath(target)
                if (resolved == null) label else
                    "<a href=\"ref:${resolved}\">$label</a>"
            }
        }.replace("\n", "<br>")
    }

    internal fun openLink(link: android.text.Spannable): Boolean {
        val spans = link.getSpans(0, link.length, android.text.style.URLSpan::class.java)
        val url = spans.firstOrNull()?.url ?: return false
        if (url.startsWith("ref:")) {
            val path = url.removePrefix("ref:")
            val doc = catalog.document(path) ?: return false
            open(catalog.referenceForPath(doc.path) ?: return false)
            return true
        }
        if (url.contains("://")) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            return true
        }
        return false
    }

    internal fun resolvePath(target: String, currentPath: String? = null): String? {
        val current = currentPath ?: stack.lastOrNull()?.documentPath ?: return null
        val clean = target.substringBefore('#')
        val base = if (current == "SKILL.md") "references/" else current.substringBeforeLast('/') + "/"
        val path = when {
            clean.startsWith("../") -> "references/" + clean.removePrefix("../")
            clean.contains("/") -> clean
            else -> base + clean
        }
        val candidate = if (path.startsWith("references/")) path else "references/$path"
        return catalog.document(candidate)?.path
    }

    private fun title(value: String) {
        container.addView(TextView(this).apply {
            text = value; textSize = 22f; setTextColor(ink)
            setTypeface(typeface, Typeface.BOLD)
        })
    }

    private fun caption(value: String) {
        container.addView(TextView(this).apply {
            text = value; textSize = 12f; setTextColor(sub)
            setPadding(0, dp(6), 0, dp(8))
        })
    }

    internal fun readerBodyText(reference: SkillCatalog.Reference): String {
        val text = reference.text.orEmpty()
        return android.text.Html.fromHtml(markdownLinks(text), HtmlCompatFlags).toString()
    }

    private fun pill(label: String, active: Boolean, click: () -> Unit): TextView = TextView(this).apply {
        text = label; textSize = 12f; gravity = Gravity.CENTER
        setPadding(dp(10), dp(7), dp(10), dp(7))
        setTextColor(if (active) Color.WHITE else sub)
        setTypeface(typeface, if (active) Typeface.BOLD else Typeface.NORMAL)
        background = round(dp(8), if (active) accent else pillOff)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
        setOnClickListener { click() }
    }

    private fun cardText(text: String, click: (() -> Unit)? = null): TextView = TextView(this).apply {
        this.text = text; textSize = 13f; setTextColor(ink)
        background = round(dp(12), Color.WHITE, false)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(7) }
        if (click != null) setOnClickListener { click() }
    }

    private fun round(radius: Int, color: Int, stroke: Boolean = true): GradientDrawable =
        GradientDrawable().apply {
            setColor(color); cornerRadius = radius.toFloat()
            if (stroke) setStroke(dp(1), Color.parseColor("#D8DEE7"))
        }

    internal fun visibleDocuments(): List<SkillCatalog.Document> = catalog.search(query, category, catalog.documents.size)
    internal fun currentQuery(): String = query
    internal fun currentCategory(): SkillCatalog.Category = category

    companion object {
        const val EXTRA_SECTION_ID = "skill_library_section_id"

        /** Start the reader at a traced injection; `ref` comes from SkillCatalog. */
        fun open(context: Context, ref: SkillCatalog.Reference) {
            val intent = Intent(context, SkillLibraryActivity::class.java)
            ref.sectionId?.let { intent.putExtra(EXTRA_SECTION_ID, it) }
            runCatching { context.startActivity(intent) }
                .onFailure { Toast.makeText(context, "打不开技能资料库", Toast.LENGTH_SHORT).show() }
        }
    }
}

private val HtmlCompatFlags = 0
