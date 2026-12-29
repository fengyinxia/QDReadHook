package cn.xihan.qdds.hooks

import android.os.SystemClock
import android.view.View
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Calendar
import kotlin.random.Random

/** 新版按 binding 中的控件类型定位，旧版保留原有的两套签到布局。 */
internal object AutoSignHook {
    private const val FEATURE = "自动签到"
    private var lastClick: Long? = null

    fun install(classLoader: ClassLoader, versionCode: Int) {
        HookSupport.attempt(FEATURE) {
            val modernClass = XposedHelpers.findClassIfExists(
                "com.qidian.QDReader.ui.modules.bookshelf.view.BookShelfCheckInView",
                classLoader
            )
            val methods = modernClass?.declaredMethods?.filter {
                it.name == "updateCheckIn" && it.parameterTypes.size == 2
            }.orEmpty()
            if (methods.isNotEmpty()) {
                val signedToday = dailyCheck(classLoader, versionCode)
                val buttonClass = XposedHelpers.findClass(
                    "com.qd.ui.component.widget.QDUIButton", classLoader
                )
                methods.forEach { method ->
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            // 签到请求返回后，宿主会用 true 再刷新一次按钮。
                            if (param.hasThrowable() || param.args[1] == true) return
                            val data = param.args[0] ?: return
                            val view = param.thisObject
                            HookSupport.attempt(FEATURE) signAction@{
                                val activity = XposedHelpers.getObjectField(view, "mActivity") ?: return@signAction
                                val binding = XposedHelpers.getObjectField(view, "binding")
                                    ?: return@signAction
                                HookSupport.fieldsOfType(binding, buttonClass).filterIsInstance<View>()
                                    .forEach { button ->
                                        schedule(button) {
                                            // 未登录也可能显示“签到”，切换账号或刷新后丢弃旧任务。
                                            XposedHelpers.getObjectField(view, "checkInData") === data &&
                                                XposedHelpers.callMethod(data, "getHasCheckIn") == 0 &&
                                                XposedHelpers.callMethod(data, "getBtnTypeV2") != 6 &&
                                                hasSignText(button) && XposedHelpers.callMethod(activity, "isLogin") == true &&
                                                !signedToday()
                                        }
                                    }
                            }
                        }
                    })
                }
                HookSupport.log(FEATURE, "已安装新版签到 Hook")
            } else {
                // 自动兼容两套旧签到控件，不再依赖或切换宿主布局。
                var legacyHooks = 0
                for (useOldLayout in listOf(true, false)) {
                    HookSupport.attempt(FEATURE) {
                        legacyHooks += installLegacy(classLoader, useOldLayout)
                    }
                }
                if (legacyHooks == 0) HookSupport.log(FEATURE, "未找到签到控件，未安装 Hook")
            }
        }
    }

    private fun dailyCheck(loader: ClassLoader, versionCode: Int): () -> Boolean {
        // 仅这两个版本核实过混淆名，其他版本仍按书架返回的状态判断。
        if (versionCode != 1706 && versionCode != 2046) return { false }
        var signedToday: () -> Boolean = { false }
        HookSupport.attempt(FEATURE) {
            val type = XposedHelpers.findClass("com.qidian.QDReader.component.manager.n", loader)
            val instance = type.getDeclaredMethod("m")
            val signed = type.getDeclaredMethod("q")
            val startOfDay = type.getDeclaredMethod("n")
            check(instance.returnType == type && signed.returnType == Boolean::class.javaPrimitiveType &&
                startOfDay.returnType == Long::class.javaPrimitiveType)
            signedToday = { signed.invoke(instance.invoke(null)) == true }
            // 宿主用 Calendar.HOUR 清零，下午得到的是中午，导致上午的签到被判过期。
            XposedBridge.hookMethod(startOfDay, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val time = param.result as? Long ?: return
                    val day = Calendar.getInstance().apply { timeInMillis = time }
                    if (day.get(Calendar.HOUR_OF_DAY) == 12) {
                        day.set(Calendar.HOUR_OF_DAY, 0)
                        param.result = day.timeInMillis
                    }
                }
            })
        }
        return signedToday
    }

    private fun hasSignText(button: Any): Boolean {
        return HookSupport.fieldsOfType(button, TextView::class.java)
            .filterIsInstance<TextView>().any { it.text.toString() == "签到" }
    }

    private fun schedule(button: View, isUnsigned: () -> Boolean) {
        if (!isUnsigned()) return
        button.postDelayed({
            HookSupport.attempt(FEATURE) {
                // 点击在主线程串行执行，多个书架实例共享短暂的请求冷却期。
                val now = SystemClock.elapsedRealtime()
                if (lastClick?.let { now - it < 10_000 } == true) return@attempt
                if (button.windowToken == null || !button.isShown || !button.isEnabled || !isUnsigned()) return@attempt
                if (button.performClick()) lastClick = now
            }
        }, Random.nextLong(50, 550))
    }

    private fun installLegacy(classLoader: ClassLoader, useOldLayout: Boolean): Int {
        val className = "com.qidian.QDReader.ui.view.bookshelfview." +
            if (useOldLayout) "CheckInReadingTimeView" else "CheckInReadingTimeViewNew"
        val target = XposedHelpers.findClassIfExists(className, classLoader) ?: return 0
        val methodName = if (useOldLayout) "S" else "E"
        val hooks = XposedBridge.hookAllMethods(target, methodName, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.hasThrowable()) return
                HookSupport.attempt(FEATURE) {
                    if (useOldLayout) {
                        val text = XposedHelpers.getObjectField(param.thisObject, "m") as? TextView
                        val button = XposedHelpers.getObjectField(param.thisObject, "l") as? View
                        if (button != null) schedule(button) { text?.text?.toString() == "签到" }
                    } else {
                        val button = XposedHelpers.getObjectField(param.thisObject, "s") as? View
                        val text = button?.let { XposedHelpers.getObjectField(it, "e") as? TextView }
                        if (button != null) schedule(button) { text?.text?.toString() == "签到" }
                    }
                }
            }
        })
        HookSupport.log(FEATURE, "已安装旧版签到 Hook：${hooks.size} 个方法")
        return hooks.size
    }
}
