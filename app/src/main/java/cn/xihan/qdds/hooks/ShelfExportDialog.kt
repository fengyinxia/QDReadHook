package cn.xihan.qdds.hooks

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.DialogInterface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers

/** 起点 7.9.490 的居中对话框，用于读取、进度和结果提示。 */
internal class ShelfExportDialog(private val activity: Activity) {
    private fun resource(name: String, type: String) =
        activity.resources.getIdentifier(name, type, OptionHookScope.HOST)

    fun themeColor(name: String): Int? = runCatching {
        val colors = activity.classLoader.loadClass("com.qd.ui.component.util.u")
        XposedHelpers.callStaticMethod(colors, "b", resource(name, "color")) as Int
    }.getOrNull()

    private val secondary by lazy { themeColor("ai6") }

    fun dp(value: Int) = (activity.resources.displayMetrics.density * value + 0.5f).toInt()

    fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, dp(16))
    }

    fun label(value: String) = TextView(activity).apply {
        text = value
        textSize = 14f
        secondary?.let { setTextColor(it) }
        setPadding(dp(24), 0, dp(24), 0)
        gravity = Gravity.CENTER_VERTICAL
    }

    fun show(
        title: String,
        message: String? = null,
        content: View? = null,
        confirm: String = "知道了",
        cancelable: Boolean = true,
        onConfirm: (DialogInterface) -> Unit = { it.dismiss() }
    ): Dialog {
        val confirmClick = DialogInterface.OnClickListener { dialog, _ -> onConfirm(dialog) }
        return runCatching {
            val type = activity.classLoader.loadClass("com.qidian.QDReader.framework.widget.dialog.c")
            val builder = XposedHelpers.newInstance(type, activity)
            val dialog = XposedHelpers.callMethod(builder, "c") as Dialog
            XposedHelpers.callMethod(builder, "N", title)
            if (message != null) XposedHelpers.callMethod(builder, "A", message)
            // 点击回调负责关闭弹窗。
            XposedHelpers.callMethod(builder, "J", confirm, confirmClick, false)
            if (content != null) XposedHelpers.callMethod(builder, "T", content)
            XposedHelpers.callMethod(builder, "i")
            dialog.setCancelable(cancelable)
            if (!cancelable) dialog.setCanceledOnTouchOutside(false)
            // X 会启用主题圆角背景，直接调用 W 会保留布局默认的透明底色。
            XposedHelpers.callMethod(builder, "X")
            dialog
        }.getOrElse { error ->
            HookSupport.log("书架导出", "起点弹窗不可用，使用系统弹窗：$error")
            (content?.parent as? ViewGroup)?.removeView(content)
            AlertDialog.Builder(activity).apply {
                setTitle(title)
                if (message != null) setMessage(message)
                if (content != null) setView(content)
                setPositiveButton(confirm, null)
                setCancelable(cancelable)
            }.show().apply {
                getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { onConfirm(this) }
            }
        }
    }
}
