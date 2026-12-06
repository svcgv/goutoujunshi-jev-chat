package com.jev.probe

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.ImageDecoder
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Build
import android.media.projection.MediaProjectionConfig
import android.view.Gravity
import android.widget.TextView
import com.jev.probe.capture.ocr.CaptureHandoff
import com.jev.probe.capture.ocr.ProjectionCaptureService
import com.jev.probe.capture.ocr.ProjectionSessionHandoff

internal enum class CapturePermissionMode {
    SCREENSHOT,
    IMPORT,
    SESSION
}

internal fun capturePermissionMode(session: Boolean, importImage: Boolean): CapturePermissionMode? =
    when {
        session && importImage -> null
        session -> CapturePermissionMode.SESSION
        importImage -> CapturePermissionMode.IMPORT
        else -> CapturePermissionMode.SCREENSHOT
    }

/**
 * Visible system consent / document picker, launched only from an explicit user action.
 *
 * Three modes:
 * - import  : document picker → one bitmap
 * - one-shot: MediaProjection consent → exactly one frame
 * - session : MediaProjection consent → a live session that serves frames while a
 *             backfill run drives the chat
 */
class CapturePermissionActivity : Activity() {
    private var requestId: String = ""
    private lateinit var mode: CapturePermissionMode

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        val parsedMode = capturePermissionMode(
            session = intent.getBooleanExtra(EXTRA_SESSION, false),
            importImage = intent.getBooleanExtra(EXTRA_IMPORT, false)
        )
        if (parsedMode == null) {
            if (intent.getBooleanExtra(EXTRA_SESSION, false)) {
                ProjectionSessionHandoff.fail(requestId, "系统授权请求无效")
            } else {
                CaptureHandoff.finish(requestId, null, "系统授权请求无效")
            }
            finish()
            return
        }
        mode = parsedMode

        val current = if (mode == CapturePermissionMode.SESSION) {
            ProjectionSessionHandoff.isCurrent(requestId)
        } else {
            CaptureHandoff.isCurrent(requestId)
        }
        if (!current) {
            finish()
            return
        }

        if (savedInstanceState != null) {
            // ActivityManager owns the in-flight child result across a
            // configuration change. Keep a visible state instead of an opaque,
            // apparently frozen blank page while that result is pending.
            setContentView(TextView(this).apply {
                text = "正在等待系统授权…"
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(Color.DKGRAY)
            })
            return
        }

        val request = when (mode) {
            CapturePermissionMode.IMPORT ->
                Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE)
            else -> {
                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                if (Build.VERSION.SDK_INT >= 34) {
                    manager.createScreenCaptureIntent(
                        MediaProjectionConfig.createConfigForDefaultDisplay())
                } else {
                    manager.createScreenCaptureIntent()
                }
            }
        }
        try {
            startActivityForResult(
                request,
                if (mode == CapturePermissionMode.IMPORT) REQUEST_IMPORT else REQUEST_PROJECTION
            )
        } catch (_: Exception) {
            fail("无法打开系统授权或图片选择器")
            finish()
        }
    }

    @Deprecated("Activity result bridge")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PROJECTION && requestCode != REQUEST_IMPORT) return
        if (resultCode != RESULT_OK || data == null) {
            fail(when (mode) {
                CapturePermissionMode.SESSION -> "已取消系统截屏授权"
                CapturePermissionMode.IMPORT -> "已取消图片导入"
                CapturePermissionMode.SCREENSHOT -> "已取消系统截屏授权"
            })
            finish()
            return
        }

        if (requestCode == REQUEST_PROJECTION) {
            if (mode == CapturePermissionMode.SESSION) {
                if (!ProjectionSessionHandoff.isCurrent(requestId)) { finish(); return }
            } else if (!CaptureHandoff.isCurrent(requestId)) {
                finish()
                return
            }
            try {
                startForegroundService(Intent(this, ProjectionCaptureService::class.java)
                    .putExtra(EXTRA_REQUEST_ID, requestId)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_RESULT_DATA, data)
                    .putExtra(EXTRA_SESSION, mode == CapturePermissionMode.SESSION))
            } catch (e: Exception) {
                fail("系统不允许启动截屏：${e.javaClass.simpleName}")
            }
            finish()
            return
        }

        if (mode != CapturePermissionMode.IMPORT || !CaptureHandoff.isCurrent(requestId)) {
            finish()
            return
        }
        val uri = data.data
        finish()
        Thread {
            val bitmap = try {
                require(uri != null)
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
                CaptureHandoff.finish(
                    requestId,
                    bitmap,
                    if (bitmap == null) "图片无法读取，请选择普通聊天截图" else null
                )
            }
        }.start()
    }

    private fun fail(message: String) {
        if (::mode.isInitialized && mode == CapturePermissionMode.SESSION) {
            ProjectionSessionHandoff.fail(requestId, message)
        } else {
            CaptureHandoff.finish(requestId, null, message)
        }
    }

    private companion object {
        const val REQUEST_PROJECTION = 1
        const val REQUEST_IMPORT = 2

        const val EXTRA_REQUEST_ID = "requestId"
        const val EXTRA_SESSION = "session"
        const val EXTRA_IMPORT = "import"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
    }
}
