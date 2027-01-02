package cn.xihan.qdds.hooks

import android.app.Activity
import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 起点 QDUI 风格的激励收获弹窗。
 * 配色对齐宿主 qd_tip_dialog：品牌红 #E5353E、主文字 #191919、次文字 #808080、标题 18sp、正文 14sp。
 * 仅使用代码构建视图，不引用模块 R 资源，避免在宿主 Context 中资源 ID 错位。
 */
internal object ChapterRewardReporter {

    /** onUserConfirm 仅在用户主动关闭（按钮/返回键/点击外部）时回调；代码 dismiss 不触发。 */
    fun show(activity: Activity, report: JSONObject, onUserConfirm: () -> Unit): Dialog {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val dark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val cardBg = Color.parseColor(if (dark) "#242424" else "#FFFFFF")
        val textPrimary = Color.parseColor(if (dark) "#EDEDED" else "#191919")
        val textSecondary = Color.parseColor(if (dark) "#9A9A9A" else "#808080")
        val dividerColor = Color.parseColor(if (dark) "#383838" else "#F2F2F2")
        val brandRed = Color.parseColor("#E5353E")
        val tintBg = Color.parseColor(if (dark) "#3A2224" else "#FCEBED")

        val completed = report.optBoolean("completed", false)
        val hitRisk = report.optBoolean("hitRisk", false)
        val retryable = report.optBoolean("retryable", false)
        val reason = report.optString("reason", "")
        val cardPoints = report.optLong("cardPoints", 0L)
        val cardCount = report.optLong("cardCount", 0L)
        val claimedRuns = report.optInt("claimedRuns", 0)
        val items: JSONArray = report.optJSONArray("items") ?: JSONArray()
        val titleOverride = report.optString("titleOverride", "")
        val summaryLabelOverride = report.optString("summaryLabelOverride", "")
        val bigTextOverride = report.optString("bigTextOverride", "")
        val tipOverride = report.optString("tipOverride", "")

        val dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        dialog.setOwnerActivity(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        var userConfirmed = false
        fun confirmOnce() {
            if (!userConfirmed) {
                userConfirmed = true
                onUserConfirm()
            }
        }
        dialog.setOnCancelListener { confirmOnce() }

        fun makeText(
            content: String,
            sizeSp: Float,
            color: Int,
            bold: Boolean = false,
            gravity: Int = Gravity.START
        ): TextView {
            return TextView(activity).apply {
                text = content
                textSize = sizeSp
                setTextColor(color)
                this.gravity = gravity
                if (bold) setTypeface(typeface, Typeface.BOLD)
            }
        }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(16))
        }

        // 标题与副标题
        content.addView(makeText(
            when {
                titleOverride.isNotEmpty() -> titleOverride
                items.length() == 0 -> "章节卡任务已暂停"
                completed -> "本次福利已到账"
                else -> "本次激励收获"
            },
            18f, textPrimary, bold = true, gravity = Gravity.CENTER
        ))
        val subtitle = when {
            hitRisk && reason.isNotEmpty() -> reason
            hitRisk -> "触发风控验证，今日自动领取已停止"
            reason.isNotEmpty() -> reason
            completed -> "章节卡激励任务已自动完成"
            else -> "本次任务未全部完成，可在福利中心手动查看"
        }
        val reportDay = report.optString("day", "")
        val today = SimpleDateFormat("yyyyMMdd", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
            .format(Date())
        val dayPrefix = if (reportDay.length == 8 && reportDay != today) {
            val label = runCatching {
                "${reportDay.substring(4, 6).toInt()}月${reportDay.substring(6, 8).toInt()}日"
            }.getOrNull()
            if (label != null) "$label · " else ""
        } else ""
        val subtitleView = makeText(dayPrefix + subtitle, 13f, textSecondary, gravity = Gravity.CENTER)
        subtitleView.setPadding(0, dp(6), 0, 0)
        content.addView(subtitleView)

        // 汇总卡片（有收获时才显示）
        if (items.length() > 0 || claimedRuns > 0 || bigTextOverride.isNotEmpty()) {
            val summaryBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(14), dp(12), dp(14))
                background = GradientDrawable().apply {
                    setColor(tintBg)
                    cornerRadius = dp(12).toFloat()
                }
            }
            val summaryLabel = when {
                summaryLabelOverride.isNotEmpty() -> summaryLabelOverride
                cardPoints > 0L || cardCount > 0L -> "本次获得章节卡"
                else -> "本次领取激励奖励"
            }
            summaryBox.addView(makeText(summaryLabel, 12f, brandRed, gravity = Gravity.CENTER))

            val bigText = when {
                bigTextOverride.isNotEmpty() -> bigTextOverride
                cardPoints > 0L -> "$cardPoints 点"
                cardCount > 0L -> "$cardCount 份"
                else -> "共领取 $claimedRuns 次"
            }
            val bigView = makeText(bigText, 24f, brandRed, bold = true, gravity = Gravity.CENTER)
            bigView.setPadding(0, dp(4), 0, 0)
            summaryBox.addView(bigView)

            content.addView(summaryBox, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) })
        }

        // 奖励明细列表
        if (items.length() > 0) {
            val detailTitle = makeText("奖励明细", 12f, textSecondary)
            detailTitle.setPadding(0, dp(16), 0, dp(4))
            content.addView(detailTitle)

            val listLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val name = obj.optString("name", "福利奖励")
                val count = obj.optInt("count", 1)
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(9), 0, dp(9))

                    val dot = View(activity).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(brandRed)
                        }
                    }
                    addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                        rightMargin = dp(10)
                    })
                    addView(makeText(name, 14f, textPrimary), LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ))
                    addView(makeText("×$count", 14f, textSecondary, bold = true, gravity = Gravity.END))
                }
                listLayout.addView(row)
                if (i < items.length() - 1) {
                    val line = View(activity).apply { setBackgroundColor(dividerColor) }
                    listLayout.addView(line, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 1
                    ))
                }
            }
            content.addView(listLayout, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        if (hitRisk || !completed || tipOverride.isNotEmpty()) {
            val tip = when {
                tipOverride.isNotEmpty() -> tipOverride
                hitRisk -> "当天不再自动尝试，请前往福利中心查看验证要求。"
                retryable -> "本次任务开始 30 分钟后，再次进入主界面时可自动重试。"
                else -> "当天不再自动尝试，可在福利中心查看任务进度。"
            }
            val tipView = makeText(tip, 13f, textSecondary, gravity = Gravity.CENTER)
            tipView.setPadding(dp(6), dp(14), dp(6), dp(4))
            content.addView(tipView)
        }

        // 底部全圆角胶囊主按钮
        val okButton = makeText("知道了", 15f, Color.WHITE, bold = true, gravity = Gravity.CENTER).apply {
            background = GradientDrawable().apply {
                setColor(brandRed)
                cornerRadius = dp(22).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                confirmOnce()
                dialog.dismiss()
            }
        }
        content.addView(okButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ).apply { topMargin = dp(20) })

        // 外层用圆角背景包裹，并放入 ScrollView 以兼容横屏/小屏高度
        val cardContainer = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(16).toFloat()
            }
            addView(content, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        dialog.setContentView(cardContainer)
        dialog.window?.let { window ->
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.attributes = window.attributes.apply { dimAmount = 0.45f }
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setGravity(Gravity.CENTER)
            val widthPx = activity.resources.displayMetrics.widthPixels
            val targetWidth = minOf(widthPx - dp(56), dp(330))
            window.setLayout(targetWidth, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        return dialog
    }
}
