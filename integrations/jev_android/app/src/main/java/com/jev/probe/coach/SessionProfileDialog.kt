package com.jev.probe.coach

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * Temporary questionnaire shared by the main screen and coach. The dialog keeps
 * every field in its view state and returns an immutable in-memory value. It does
 * not create a contact, write preferences, or persist any profile.
 */
object SessionProfileDialog {
    /**
     * @param initial optional in-memory result to edit again.
     * @param onResult exactly one [SessionProfileResult.Completed] or [Skipped].
     */
    fun show(
        activity: Activity,
        initial: SessionProfiles? = null,
        onResult: (SessionProfileResult) -> Unit
    ): AlertDialog {
        val drafts = initial?.toDrafts() ?: SessionProfilesFactory.initialDrafts(1)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 8), dp(activity, 18), dp(activity, 8))
        }
        root.addView(hint(activity, "可留空，也可选择“跳过”。这些资料只在本次页面会话内存中，不会自动写入联系人、精简记忆或磁盘。"))

        val selfFields = ProfileFields(activity, "本人", drafts.first)
        root.addView(selfFields.card(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(activity, 12) })

        root.addView(section(activity, "比较对象"))
        val targetBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(targetBox)
        var targetDrafts = drafts.second.toMutableList()
        var targetEditors = mutableListOf<ProfileFields>()

        fun captureTargets() {
            if (targetEditors.isNotEmpty()) targetDrafts = targetEditors.map { it.read() }.toMutableList()
        }

        fun renderTargets() {
            targetBox.removeAllViews()
            targetEditors = targetDrafts.mapIndexed { index, draft ->
                ProfileFields(activity, "对象 ${index + 1}", draft, remove = if (targetDrafts.size > 1) {
                    {
                        captureTargets()
                        targetDrafts.removeAt(index)
                        renderTargets()
                    }
                } else null)
            }.toMutableList()
            targetEditors.forEach { fields ->
                targetBox.addView(fields.card(), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(activity, 10) })
            }
        }
        renderTargets()

        val addTarget = Button(activity).apply {
            text = "添加比较对象"
            isAllCaps = false
            setTextColor(Color.parseColor("#2B5245"))
            setOnClickListener {
                captureTargets()
                targetDrafts += SessionProfileDraft()
                renderTargets()
            }
        }
        root.addView(addTarget)

        val error = TextView(activity).apply {
            setTextColor(Color.parseColor("#B42318"))
            textSize = 12f
            setPadding(0, dp(activity, 8), 0, 0)
            visibility = android.view.View.GONE
        }
        root.addView(error)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("临时个人 / 对象问卷")
            .setView(ScrollView(activity).apply { addView(root) })
            .setNegativeButton("跳过", null)
            .setPositiveButton("完成", null)
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener { onResult(SessionProfileResult.Skipped) }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                onResult(SessionProfileResult.Skipped)
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val result = SessionProfilesFactory.fromDrafts(
                    self = selfFields.read(),
                    targets = targetEditors.map { it.read() }
                )
                val profiles = result.profiles
                if (profiles == null) {
                    error.text = result.issues.joinToString("\n") { it.message }
                    error.visibility = android.view.View.VISIBLE
                    return@setOnClickListener
                }
                onResult(SessionProfileResult.Completed(profiles))
                dialog.dismiss()
            }
        }
        dialog.show()
        return dialog
    }

    private class ProfileFields(
        context: Context,
        title: String,
        initial: SessionProfileDraft,
        private val remove: (() -> Unit)? = null
    ) {
        private val codeName = input(context, initial.codeName, "代号或昵称")
        private val mbti = input(context, initial.mbti, "MBTI，例如 INFP（不知道可留空）").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        private val score = input(context, initial.subjectiveScore, "主观综合评分 0–100（可留空）").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        private val background = multiline(context, initial.background, "背景、认识方式和关键事件")
        private val goal = multiline(context, initial.goal, "本轮目标，例如推进、确认、修复或退出")
        private val heading = TextView(context).apply {
            text = title
            textSize = 16f
            setTextColor(Color.parseColor("#24382D"))
            setTypeface(typeface, Typeface.BOLD)
        }
        private val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 12).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(context, 1), Color.parseColor("#D1D5DB"))
            }
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }.also { view ->
            view.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (remove != null) addView(TextView(context).apply {
                    text = "移除"
                    textSize = 13f
                    setTextColor(Color.parseColor("#B42318"))
                    setPadding(dp(context, 8), 0, 0, 0)
                    setOnClickListener { remove.invoke() }
                })
            })
            addField(context, view, "代号", codeName)
            addField(context, view, "MBTI", mbti)
            addField(context, view, "主观评分", score)
            addField(context, view, "背景", background)
            addField(context, view, "本轮目标", goal)
        }

        fun card(): LinearLayout = card

        fun read(): SessionProfileDraft = SessionProfileDraft(
            codeName = codeName.text.toString(),
            mbti = mbti.text.toString(),
            subjectiveScore = score.text.toString(),
            background = background.text.toString(),
            goal = goal.text.toString()
        )
    }

    private fun input(context: Context, value: String, hint: String) = EditText(context).apply {
        setText(value)
        this.hint = hint
        textSize = 14f
        setTextColor(Color.parseColor("#111827"))
        background = fieldBackground(context)
        setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
    }

    private fun multiline(context: Context, value: String, hint: String) = input(context, value, hint).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        gravity = android.view.Gravity.TOP
        minLines = 2
        maxLines = 5
    }

    private fun addField(context: Context, parent: LinearLayout, label: String, field: EditText) {
        parent.addView(TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(0, dp(context, 8), 0, dp(context, 3))
        })
        parent.addView(field, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun section(context: Context, value: String) = TextView(context).apply {
        text = value
        textSize = 13f
        setTextColor(Color.parseColor("#6B7280"))
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(context, 12), 0, 0)
    }

    private fun hint(context: Context, value: String) = TextView(context).apply {
        text = value
        textSize = 12f
        setTextColor(Color.parseColor("#6B7280"))
        setLineSpacing(dp(context, 3).toFloat(), 1f)
    }

    private fun fieldBackground(context: Context) = GradientDrawable().apply {
        cornerRadius = dp(context, 9).toFloat()
        setColor(Color.WHITE)
        setStroke(dp(context, 1), Color.parseColor("#D1D5DB"))
    }

    private fun dp(context: Context, value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        context.resources.displayMetrics
    ).toInt()
}
