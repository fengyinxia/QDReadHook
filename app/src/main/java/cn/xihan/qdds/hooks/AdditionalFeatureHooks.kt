package cn.xihan.qdds.hooks

internal object AdditionalFeatureHooks {
    fun install(scope: OptionHookScope) {
        HookSupport.attempt("小红点及底部导航") { NavigationHook.install(scope) }
        HookSupport.attempt("广告拦截") { AdBlockHook.install(scope) }
        HookSupport.attempt("拦截设置") { InterceptHook.install(scope) }
        HookSupport.attempt("章评操作") { ChapterCommentHook.install(scope) }
        HookSupport.attempt("章末选项") { ChapterEndHook.install(scope) }
        HookSupport.attempt("主页及搜索") { HomeSearchHook.install(scope) }
        HookSupport.attempt("会员卡背景") { MemberBackgroundHook.install(scope) }
        HookSupport.attempt("章节卡激励自动任务") {
            if (scope.enabled(AutoChapterTaskHook.OPTION_KEY) ||
                scope.enabled(AutoChapterTaskHook.FRAGMENT_OPTION_KEY)
            ) {
                AutoChapterTaskHook.install(scope)
            }
        }
        HookSupport.attempt("书架导出") {
            if (scope.enabled(ShelfExportHook.OPTION_KEY)) {
                ShelfExportHook.install(scope)
            }
        }
    }
}
