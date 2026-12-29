package cn.xihan.qdds.hooks

import cn.xihan.qdds.FeatureOptions

internal object ChapterEndHook {
    private const val ENTITY = "${OptionHookScope.HOST}.repository.entity"
    private const val ENGINE = "${OptionHookScope.HOST}.readerengine"
    private const val MODULE = "$ENGINE.specialline.module"
    private const val AUTHOR = "read_chapter_end_author_say"
    private const val COMMENTS = "read_chapter_end_book_say"
    private const val INTERACTION = "read_chapter_end_bottom_recommend"
    private const val VIDEO = "read_chapter_end_reward_video"

    fun install(scope: OptionHookScope) {
        if (!scope.enabled(FeatureOptions.END_ENABLED)) return
        val hidden = scope.selected(FeatureOptions.END_OPTIONS)
        if (hidden.isEmpty()) return
        // 全屏提示独立于章末列表，跳过创建以免留下空白控件。
        if ("read_chapter_end_new_user_dialog" in hidden) {
            scope.skip("章末新用户提示", scope.methods("$ENGINE.view.QDSuperEngineView", "initChapterEndFull", 0)
                .filter { it.returnType == Void.TYPE })
        }
        if ("read_chapter_end_fantastic_update" in hidden) {
            // 催更状态附在作家说中，保留正文、作者信息和其他互动。
            val getters = listOf("CrazyUpdate", "CrazyUpdating").flatMap { type ->
                scope.methods("$ENTITY.ReadChapterActivity", "get$type", 0)
                    .filter { it.returnType.name == "$ENTITY.$type" }
            }
            scope.skip("章末疯狂更新", getters)
        }
        if (hidden.none { it == VIDEO || it == INTERACTION || it == AUTHOR || it == COMMENTS }) return
        scope.after("章末选项", scope.methods(
            "$ENGINE.specialline.QDChapterEndDivideProcessing", "buildChapterEndData", 1
        ).filter { java.util.List::class.java.isAssignableFrom(it.returnType) }) { param ->
            val original = param.result as? List<*> ?: return@after
            val filtered = original.filterNot { item -> optionFor(item) in hidden }
            if (filtered.size != original.size) {
                param.result = ArrayList(filtered)
                HookSupport.log("章末选项", "本次隐藏 ${original.size - filtered.size} 个模块")
            }
        }
    }

    private fun optionFor(item: Any?): String? {
        val name = item?.javaClass?.name ?: return null
        if (!name.startsWith("$MODULE.")) return null
        when (name) {
            "$MODULE.QDAuthorCommentModule" -> return AUTHOR
            "$MODULE.QDChapterCommentModule" -> return COMMENTS
        }
        // 1706 和 2046 的混淆模块都以 search 持有数据，用实体类型区分视频、互动栏和书单。
        val data = OptionHookScope.field(item, "search") ?: return null
        return when (data.javaClass.name) {
            "$ENTITY.InteractionItem" -> INTERACTION
            "$ENTITY.ReadVideoPageData" -> VIDEO
            // ChapterEndModule.TYPE_VIDEO = 2，同一模块还会展示排行、福利等内容。
            "$ENTITY.ChapterEndModule" -> if (OptionHookScope.field(data, "ShowType") == 2) VIDEO else null
            else -> null
        }
    }
}
