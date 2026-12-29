package cn.xihan.qdds.hooks

import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import cn.xihan.qdds.FeatureOptions
import cn.xihan.qdds.MeTabOptions
import java.util.concurrent.Executors

internal object NavigationHook {
    private var reported: Set<String> = emptySet()
    private val reporter by lazy { Executors.newSingleThreadExecutor { r ->
        Thread(r, "QD-Navigation-Catalog").apply { isDaemon = true }
    } }

    fun install(scope: OptionHookScope) {
        val dots = scope.selected(FeatureOptions.RED_DOTS)
        val dotName = "${OptionHookScope.HOST}.framework.widget.customerview.SmallDotsView"
        val account = "${OptionHookScope.HOST}.ui.fragment.main_group.QDUserAccountRebornFragment"
        if ("part_red_dot" in dots) scope.skip("部分小红点", scope.methods(dotName, "onDraw", 1))
        if ("me_red_dot" in dots) {
            scope.skip("我消息红点开关", scope.methods(
                "${OptionHookScope.HOST}.component.config.QDAppConfigHelper\$Companion", "isEnableUniteMessage"
            ), false)
            scope.after("我消息红点", scope.methods(account, "initView")) {
                (OptionHookScope.field(it.thisObject, "msgDotView") as? View)?.visibility = View.GONE
            }
        }
        val customizeTabs = scope.enabled(FeatureOptions.NAV_ENABLED)
        val hideBadges = "bottom_navigation_bar" in dots
        if (!customizeTabs && !hideBadges) return
        val markers = listOf(
            "Icon tab provider return null when index in [0, tab count).", "tabLayout",
            "BOTTOM_TAB_OPERATION_RED_DOT_"
        )
        val methods = scope.find(methodStrings = markers)
        fun tabId(name: String) = scope.context.resources.getIdentifier(name, "id", OptionHookScope.HOST)
        val titleId = tabId("view_tab_title_title")
        val iconId = tabId("view_tab_title_icon")
        val animationId = tabId("view_tab_pag_view")
        // 未读数和运营角标使用 QDUITagView。只匹配底栏资源，不改消息计数或其他页面的标签。
        val badgeIds = if (hideBadges) {
            listOf("dotImg", "tagView", "operationRedDot").map(::tabId).filter { it != 0 }.toSet()
        } else emptySet()
        scope.after("底部导航", methods) { param ->
            val root = HookSupport.fieldsOfType(param.thisObject, LinearLayout::class.java)
                .filterIsInstance<LinearLayout>().firstOrNull() ?: return@after
            val hidden = if (customizeTabs) scope.selected(FeatureOptions.NAV_HIDDEN) else emptySet()
            val names = linkedSetOf<String>()
            for (index in 0 until root.childCount) {
                val slot = root.getChildAt(index)
                for (id in badgeIds) slot.findViewById<View>(id)?.visibility = View.GONE
                if (!customizeTabs) continue
                val label = slot.findViewById<View>(titleId)
                val title = when {
                    label is TextView -> label.text.toString().trim()
                    // 活动使用独立的纯图布局，图片、文案和位置会随运营配置变化。
                    titleId != 0 && label == null && slot.findViewById<View>(iconId) != null &&
                        slot.findViewById<View>(animationId) != null -> "活动"
                    else -> continue
                }
                if (!MeTabOptions.validName(title) || title.contains("回到顶部")) continue
                names.add(title)
                if (title in hidden) slot.visibility = View.GONE
            }
            if (customizeTabs) report(scope, names)
        }
    }

    private fun report(scope: OptionHookScope, names: Set<String>) {
        if (names.isEmpty()) return
        synchronized(this) {
            if (reported == names) return
            reported = names
        }
        reporter.execute {
            if (!HookSupport.attempt("底部导航目录") {
                val bundle = Bundle().apply { putStringArrayList(MeTabOptions.ITEMS_KEY, ArrayList(names)) }
                val result = scope.context.contentResolver.call(
                    MeTabOptions.catalogUri, FeatureOptions.REPORT_NAV, null, bundle
                )
                check(result?.getBoolean("ok") == true)
            }) synchronized(this) { if (reported == names) reported = emptySet() }
        }
    }
}
