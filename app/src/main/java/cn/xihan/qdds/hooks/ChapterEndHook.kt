package cn.xihan.qdds.hooks

import android.view.View
import cn.xihan.qdds.FeatureOptions

internal object ChapterEndHook {
    private const val ENTITY = "${OptionHookScope.HOST}.repository.entity"
    private const val ENGINE = "${OptionHookScope.HOST}.readerengine"
    private const val MODULE = "$ENGINE.specialline.module"
    private const val PROCESSOR = "$ENGINE.specialline.QDChapterEndDivideProcessing"
    private const val AUTHOR = "read_chapter_end_author_say"
    private const val COMMENTS = "read_chapter_end_book_say"
    private const val INTERACTION = "read_chapter_end_bottom_recommend"
    private const val VIDEO = "read_chapter_end_reward_video"
    private const val LAST_PAGE = "read_chapter_end_last_page"

    fun install(scope: OptionHookScope) {
        val hidden = if (scope.enabled(FeatureOptions.END_ENABLED)) {
            scope.selected(FeatureOptions.END_OPTIONS)
        } else emptySet()
        val context = scope.context
        val known = scope.selected(FeatureOptions.END_CATALOG)
        val catalog = CatalogReporter(context, FeatureOptions.REPORT_END, known)
        // 混淆类名可能跨版本复用，未知组件的选择只对当前宿主版本生效。
        val version = lazy {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        }
        // initChapterEndFull 可能直接返回。只有真正绑定提示数据才算发现。
        if (FeatureOptions.END_DIALOG in known && FeatureOptions.END_DIALOG in hidden) {
            scope.skip("章末新用户提示", scope.methods("$ENGINE.view.QDSuperEngineView", "initChapterEndFull", 0)
                .filter { it.returnType == Void.TYPE })
        } else if (FeatureOptions.END_DIALOG !in known) {
            val bindings = scope.methods("$ENGINE.specialline.para.ChapterSwitchFullSpecialLine",
                "setNewUserDialogReader", 1).filter { it.parameterTypes[0].name == "$ENTITY.newuser.mustread.NewUserDialogReader" }
            scope.after("章末新用户提示", bindings) { param ->
                if (param.args[0] == null) return@after
                if (FeatureOptions.END_DIALOG in hidden) (param.thisObject as? View)?.visibility = View.GONE
                catalog.report(setOf(FeatureOptions.END_DIALOG))
            }
        }
        if (FeatureOptions.END_UPDATE !in known || FeatureOptions.END_UPDATE in hidden) {
            // 催更状态附在作家说中，保留正文、作者信息和其他互动。
            val getters = listOf("CrazyUpdate", "CrazyUpdating").flatMap { type ->
                scope.methods("$ENTITY.ReadChapterActivity", "get$type", 0)
                    .filter { it.returnType.name == "$ENTITY.$type" }
            }
            scope.after("章末疯狂更新", getters) { param ->
                if (param.result == null) return@after
                if (FeatureOptions.END_UPDATE in hidden) param.result = null
                catalog.report(setOf(FeatureOptions.END_UPDATE))
            }
        }
        if (hidden.isNotEmpty()) protectLastTextPage(scope)
        scope.after("章末选项", scope.methods(PROCESSOR, "buildChapterEndData", 1)
            .filter { java.util.List::class.java.isAssignableFrom(it.returnType) }) { param ->
            val original = param.result as? List<*> ?: return@after
            val discovered = linkedSetOf<String>()
            val filtered = original.filterNotTo(ArrayList()) { item ->
                val key = optionFor(item, version) ?: return@filterNotTo false
                discovered.add(key)
                key in hidden
            }
            if (filtered.size != original.size) {
                param.result = filtered
                HookSupport.log("章末选项", "本次隐藏 ${original.size - filtered.size} 个模块")
            }
            catalog.report(discovered)
        }
        // 2046 的书末附加页由独立方法构建，宿主允许返回空值。
        val lastPage = scope.methods(PROCESSOR, "buildLastPageModules", 3)
            .filter { it.returnType.name == "$MODULE.ChapterLastPageModule" }
        if (lastPage.isNotEmpty()) scope.after("书末附加页", lastPage) { param ->
            if (param.result == null) return@after
            if (LAST_PAGE in hidden) param.result = null
            catalog.report(setOf(LAST_PAGE))
        }
    }

    private fun protectLastTextPage(scope: OptionHookScope) {
        val reward = scope.clazz("$ENGINE.specialline.chapterend.QDReadRewardBaseSpecialLine") ?: return
        val methods = scope.methods("$MODULE.judian", "processDivideSpecialLine", 3).filter {
            it.returnType == Void.TYPE && it.parameterTypes[0].name == "$ENGINE.specialline.BaseReadSpecialLine"
        }
        scope.before("章末正文保护", methods) { param ->
            if (!reward.isInstance(param.args[0])) return@before
            // 1706 / 2046 的奖励行排在最后。宿主清理仅有一条奖励行的页时未检查正文。
            val pages = OptionHookScope.field(param.args[2], "b") as? List<*> ?: return@before
            val page = pages.lastOrNull() ?: return@before
            val text = OptionHookScope.field(page, "richLineItems") as? List<*> ?: return@before
            val special = OptionHookScope.field(page, "readSpecialLineItems") as? List<*> ?: return@before
            if (text.isNotEmpty() && special.isEmpty()) param.result = null
        }
    }

    private fun optionFor(item: Any?, version: Lazy<Int>): String? {
        val name = item?.javaClass?.name ?: return null
        if (!name.startsWith("$MODULE.")) return null
        when (name) {
            "$MODULE.QDAuthorCommentModule" -> return AUTHOR
            "$MODULE.QDChapterCommentModule" -> return COMMENTS
            "$MODULE.ChapterLastPageModule" -> return LAST_PAGE
        }
        // 互动栏的数据允许为空，此时仍可从字段声明识别组件。
        val data = OptionHookScope.field(item, "search")
        val type = data?.javaClass ?: item.javaClass.declaredFields.firstOrNull { it.name == "search" }?.type
        return when (type?.name) {
            "$ENTITY.InteractionItem" -> INTERACTION
            "$ENTITY.ReadVideoPageData" -> VIDEO
            "$ENTITY.newuser.mustread.ChapterEndBookRecommend" -> "read_chapter_end_book_recommend"
            "$ENTITY.ChapterEndModule" -> {
                val showType = OptionHookScope.field(data, "ShowType") as? Int ?: return null
                if (showType == 2) VIDEO else FeatureOptions.END_TYPE_PREFIX + showType
            }
            else -> FeatureOptions.END_MODULE_PREFIX + name.removePrefix("$MODULE.") + " (${version.value})"
        }
    }
}
