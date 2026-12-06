package com.jev.probe.calibrate

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.jev.probe.capture.ChatTitle
import com.jev.probe.capture.TitleRegion
import com.jev.probe.capture.TitleRegions
import com.jev.probe.core.Prefs
import java.util.Locale

/**
 * Lets the user drag a box over a real chat screenshot to mark where the
 * conversation title is, and saves that box for QQ or WeChat.
 *
 * The title is the identity we match contacts by, but WeChat (and others) draw
 * the bar themselves so the text is invisible to accessibility — it can only be
 * read from pixels, which means the region has to come from the user rather than
 * from a guess at some fixed height.
 */
class TitleCalibrationActivity : Activity() {

    private data class Retained(
        val bitmap: Bitmap?,
        val targetPackage: String,
        val selection: TitleRegion?
    )

    private lateinit var prefs: Prefs
    private lateinit var selector: RegionSelectorView
    private lateinit var status: TextView
    private lateinit var image: ImageView
    private lateinit var targetButtons: LinearLayout
    private var shot: Bitmap? = null
    private var pkg: String = ""
    private var retainedSelection: TitleRegion? = null
    private var bitmapTransferred = false
    private var imageRequestGeneration = 0

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val retained = lastNonConfigurationInstance as? Retained
        if (retained == null) {
            pkg = intent.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty()
            TitleCalibrationHandoff.takePending()?.let { pending ->
                pkg = pending.targetPackage
                shot = pending.bitmap
            }
        } else {
            pkg = retained.targetPackage
            shot = retained.bitmap
            retainedSelection = retained.selection
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1115"))
            setPadding(dp(12), dp(20), dp(12), dp(12))
        }

        root.addView(TextView(this).apply {
            text = "框选会话标题"
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
        })

        root.addView(TextView(this).apply {
            text = "拖动框选聊天页顶部显示对方昵称的区域。" +
                "微信和 QQ 分别保存，不会互相覆盖。"
            setTextColor(Color.parseColor("#9CA3AF"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        })

        targetButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        root.addView(targetButtons)

        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        frame.addView(image)
        selector = RegionSelectorView(this)
        frame.addView(selector)
        root.addView(frame)

        status = TextView(this).apply {
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(6))
        }
        root.addView(status)

        val editButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        editButtons.addView(action("测试识别", accent = false) { testRead() })
        editButtons.addView(action("保存", accent = true) { save() })
        editButtons.addView(action("清除", accent = false) { clear() })
        root.addView(editButtons)

        val recoveryButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        recoveryButtons.addView(action("选择聊天截图", accent = false) { chooseScreenshot() })
        recoveryButtons.addView(action("取消", accent = false) { finish() })
        root.addView(recoveryButtons)

        setContentView(root)
        // Layout completes after onCreate. RegionSelectorView only learns its fit
        // scale in onSizeChanged, so seeding region pixels before that leaves a
        // red-looking box whose gesture math divides by zero.
        frame.post {
            if (isFinishing || isDestroyed) return@post
            applyShot()
            renderTargets()
            updateInitialStatus()
            // Buttons and frame are under the screen edge; defer accepting taps
            // until this first layout, otherwise an early tap targets the former
            // chat window instead of the page.
        }
        frame.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                frame.viewTreeObserver.removeOnGlobalLayoutListener(this)
                if (shot?.isRecycled == false) applyShot()
            }
        })

    }

    private fun updateInitialStatus() {
        if (!TitleCalibrationTarget.isSupported(pkg)) {
            status.text = if (pkg.isBlank()) {
                "没有收到聊天截图。请选择微信或 QQ，再选择一张聊天截图。"
            } else {
                "当前只支持微信和 QQ，请重新进入对应聊天后设置。"
            }
        } else if (shot?.isRecycled != false) {
            status.text = "截图已失效。当前目标：${TitleCalibrationTarget.label(pkg)}"
            Toast.makeText(this, "截图已失效，可选择聊天截图后重试", Toast.LENGTH_LONG).show()
        } else {
            status.text = existingSummary()
        }
    }

    override fun onResume() {
        super.onResume()
        if (shot?.isRecycled == false) return
        // A duplicate/cold Activity launch may race the in-process handoff. Pick
        // it up once more after resume; if it is genuinely gone, the page shows
        // an actionable re-capture message instead of a blank surface.
        TitleCalibrationHandoff.takePending()?.let { pending ->
            pkg = pending.targetPackage
            shot = pending.bitmap
            retainedSelection = null
            val retryFrame = findViewById<FrameLayout>(android.R.id.content)
            retryFrame?.post { applyShot(); renderTargets(); updateInitialStatus() }
        }
    }

    private fun applyShot() {
        val bmp = shot
        image.setImageDrawable(null)
        if (bmp == null || bmp.isRecycled) {
            shot = null
            return
        }
        image.setImageBitmap(bmp)
        selector.setImageSize(bmp.width, bmp.height)
        val restore = retainedSelection
            ?: TitleRegions.decode(prefs.titleRegions)[pkg]
        restore?.let { selector.setRegion(it) }
    }

    private fun renderTargets() {
        targetButtons.removeAllViews()
        targetButtons.addView(action("微信", accent = pkg == WECHAT_PACKAGE) {
            selectTarget(WECHAT_PACKAGE)
        })
        targetButtons.addView(action("QQ", accent = pkg == QQ_PACKAGE) {
            selectTarget(QQ_PACKAGE)
        })
    }

    private fun selectTarget(target: String) {
        pkg = target
        retainedSelection = null
        applyShot()
        renderTargets()
        status.text = existingSummary()
    }

    private fun existingSummary(): String {
        if (pkg.isBlank()) return "请先选择微信或 QQ"
        val saved = TitleRegions.decode(prefs.titleRegions)[pkg]
        val app = TitleCalibrationTarget.label(pkg)
        return if (saved == null) "$app 尚未设置标题区域"
        else "$app 已设置：${formatPercent(saved.top)}% – ${formatPercent(saved.bottom)}% 高度"
    }

    private fun formatPercent(value: Float): String =
        String.format(Locale.ROOT, "%.1f", value * 100)

    private fun save() {
        if (!TitleCalibrationTarget.isSupported(pkg)) {
            Toast.makeText(this, "请先选择微信或 QQ", Toast.LENGTH_SHORT).show()
            return
        }
        val bmp = shot?.takeUnless { it.isRecycled }
        if (bmp == null) {
            shot = null
            Toast.makeText(this, "截图已失效，请重新选择聊天截图", Toast.LENGTH_SHORT).show()
            return
        }
        val region = selector.selectedRegion()
        if (region == null) {
            Toast.makeText(this, "框选区域太小，请重新拖动", Toast.LENGTH_SHORT).show()
            return
        }
        val next = TitleRegions.with(
            TitleRegions.decode(prefs.titleRegions), pkg, region)
        prefs.titleRegions = TitleRegions.encode(next)
        status.text = "已保存（${TitleCalibrationTarget.label(pkg)}）"
        Toast.makeText(this, "已保存标题区域", Toast.LENGTH_SHORT).show()
    }

    private fun clear() {
        if (!TitleCalibrationTarget.isSupported(pkg)) {
            Toast.makeText(this, "请先选择微信或 QQ", Toast.LENGTH_SHORT).show()
            return
        }
        val next = TitleRegions.with(TitleRegions.decode(prefs.titleRegions), pkg, null)
        prefs.titleRegions = TitleRegions.encode(next)
        status.text = "已清除 ${TitleCalibrationTarget.label(pkg)} 的标题区域"
    }

    /** Reads the selected area so the user can see whether it captures the name. */
    private fun testRead() {
        val region = selector.selectedRegion()
        val bmp = shot?.takeUnless { it.isRecycled }
        if (region == null || bmp == null) {
            Toast.makeText(this, "请先选择截图并框选区域", Toast.LENGTH_SHORT).show()
            return
        }
        val px = region.pixelsFor(bmp.width, bmp.height) ?: run {
            Toast.makeText(this, "框选区域太小", Toast.LENGTH_SHORT).show()
            return
        }
        status.text = "识别中…"
        val mlKit = com.jev.probe.capture.ocr.MlKitOcr()
        // This bitmap is already in its own coordinate space; do not inherit
        // capture scaling from a service instance.
        mlKit.scaleX = 1f; mlKit.scaleY = 1f
        mlKit.originX = 0; mlKit.originY = 0
        mlKit.recognize(bmp, android.graphics.Rect(px[0], px[1], px[2], px[3])) { lines ->
            val picked = ChatTitle.pick(lines.map { it.text to it.bounds.top })
            if (!isFinishing && !isDestroyed) {
                status.text = if (picked == null) "这一区域没有识别到昵称，请调整框选范围"
                else "识别到：$picked"
            }
        }
    }

    private fun chooseScreenshot() {
        imageRequestGeneration++
        val request = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .setType("image/*")
            .addCategory(Intent.CATEGORY_OPENABLE)
        try {
            startActivityForResult(request, REQUEST_SCREENSHOT)
        } catch (_: Exception) {
            Toast.makeText(this, "无法打开图片选择器", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Activity result bridge")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SCREENSHOT) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            status.text = "没有选择截图，可继续使用现有画面"
            return
        }
        val generation = imageRequestGeneration
        status.text = "正在读取聊天截图…"
        Thread {
            val bitmap = try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
                    val scale = minOf(1.0, 2400.0 / maxOf(info.size.width, info.size.height))
                    decoder.setTargetSize(
                        maxOf(1, (info.size.width * scale).toInt()),
                        maxOf(1, (info.size.height * scale).toInt())
                    )
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (generation != imageRequestGeneration || isFinishing || isDestroyed) {
                    bitmap?.recycle()
                    return@runOnUiThread
                }
                if (bitmap == null) {
                    status.text = "图片无法读取，请选择普通聊天截图"
                    return@runOnUiThread
                }
                val previous = shot
                shot = bitmap
                image.setImageDrawable(null)
                if (previous != null && previous !== bitmap && !previous.isRecycled) {
                    previous.recycle()
                }
                retainedSelection = null
                applyShot()
                status.text = if (TitleCalibrationTarget.isSupported(pkg)) {
                    existingSummary()
                } else {
                    "截图已读取，请选择微信或 QQ"
                }
            }
        }.start()
    }

    private fun action(label: String, accent: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(if (accent) Color.WHITE else Color.parseColor("#E5E7EB"))
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor(if (accent) "#2B5245" else "#2A2E37"))
        }
        setPadding(dp(16), dp(11), dp(16), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onRetainNonConfigurationInstance(): Any {
        bitmapTransferred = true
        return Retained(
            bitmap = shot,
            targetPackage = pkg,
            selection = if (::selector.isInitialized && shot != null) {
                selector.selectedRegion()
            } else {
                null
            }
        )
    }

    override fun onDestroy() {
        // A configuration change transfers the bitmap to the replacement
        // Activity. Every other exit owns and releases it here.
        if (!bitmapTransferred) {
            if (::image.isInitialized) image.setImageDrawable(null)
            shot?.let { if (!it.isRecycled) it.recycle() }
        }
        shot = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TARGET_PACKAGE = "target_package"
        private const val REQUEST_SCREENSHOT = 3
    }
}
