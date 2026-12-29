package cn.xihan.qdds.hooks

import cn.xihan.qdds.FeatureOptions
import de.robv.android.xposed.XposedHelpers

/** 仅改阅读背景列表的本地展示字段，不改会员身份、余额或服务端响应。 */
internal object MemberBackgroundHook {
    fun install(scope: OptionHookScope) {
        if (!scope.enabled(FeatureOptions.MEMBER_BACKGROUND)) return
        val host = OptionHookScope.HOST
        val entity = "$host.repository.dal.store.ReaderThemeEntity"
        val details = scope.methods("$host.ui.activity.QDReaderThemeDetailActivity", "updateViews", 1)
            .filter { it.parameterTypes[0] == List::class.java }
        scope.before("会员卡背景", details) { param ->
            val items = param.args[0] as? List<*> ?: return@before
            var changed = 0
            items.filterNotNull().filter { it.javaClass.name == entity }.forEach { item ->
                if (XposedHelpers.getLongField(item, "themeType") == 102L) {
                    XposedHelpers.setLongField(item, "themeType", 101L)
                    XposedHelpers.setIntField(item, "haveStatus", 1)
                    changed++
                }
            }
            if (changed > 0) HookSupport.log("会员卡背景", "本次调整 $changed 个背景展示项")
        }

        // 7.9.490 的阅读菜单优先打开网页装扮中心。空地址走宿主自带的原生背景列表。
        if (details.isEmpty() || scope.clazz("$host.ui.activity.QDReaderThemeListActivity") == null) return
        val route = scope.methods("$host.repository.entity.ReadMenuData", "getNewDecoratorReadingBackGroundUrl", 0)
            .filter { it.returnType == String::class.java }
        if (route.isNotEmpty()) scope.skip("阅读背景原生入口", route, "")
    }
}
