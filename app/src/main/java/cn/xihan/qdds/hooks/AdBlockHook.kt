package cn.xihan.qdds.hooks

import cn.xihan.qdds.FeatureOptions

internal object AdBlockHook {
    fun install(scope: OptionHookScope) {
        val selected = scope.selected(FeatureOptions.ADS)
        val host = OptionHookScope.HOST
        selected.forEach { option -> HookSupport.attempt("广告/$option") {
            when (option) {
                "splash_ad" -> {
                    // 先拦截分发，避免首次启动时 DexKit 延后定位，漏掉已缓存的推广。
                    val manager = "$host.bll.splash.SplashManager"
                    val signature = listOf("android.app.Activity", "int", "$host.repository.entity.SplashItem",
                        "java.lang.String", "$manager\$judian")
                    val dispatch = scope.clazz(manager)?.declaredMethods.orEmpty().filter { method ->
                        method.returnType == Void.TYPE && method.parameterTypes.map { it.name } == signature
                    }
                    // 宿主自身的取首帧并移除缓存方法：j(String): Bitmap，找不到时静默跳过清理。
                    val frameRemover = scope.clazz(manager)?.let { cls ->
                        runCatching {
                            cls.getMethod("j", String::class.java)
                                .takeIf { it.returnType.name == "android.graphics.Bitmap" }
                        }.getOrNull()
                    }
                    scope.before("闪屏推广", dispatch) { param ->
                        // 图片、H5、视频和 SDK 广告走宿主的无广告分支，保留原回调及纪念日页面。
                        val type = param.args[1] as Int
                        if (type in 0..3) {
                            val videoPath = param.args[3] as? String
                            param.args[1] = -1
                            param.args[2] = null
                            param.args[3] = null
                            if (type == 2 && !videoPath.isNullOrEmpty() && frameRemover != null) {
                                // 视频首帧在分发前已解码放入宿主缓存，仅由 SplashVideoActivity 取出；
                                // 拦截后用宿主自身方法移除，避免 Bitmap 长期滞留在静态单例中。
                                runCatching { frameRemover.invoke(param.thisObject, videoPath) }
                            }
                        }
                    }
                    scope.skip(option, scope.find(methodStrings = listOf("localLabels="),
                        params = listOf("android.content.Context"), returns = "void"))
                    val keys = listOf("SettingSplashEnableGDT", "SettingSplashGDTShowMaxCountOnDay",
                        "SettingSplashGDTShowBeginTime", "SettingSplashGDTShowEndTime")
                    // 四个闪屏专属配置键共同限定策略类，不匹配通用配置中心。
                    scope.skip(option, scope.find(classStrings = keys, returns = "boolean"), false)
                    scope.skip(option, scope.find(classStrings = keys, returns = "void"))
                }
                "gdt_ad" -> {
                    scope.skip(option, scope.methods("com.qq.e.comm.managers.GDTADManager", "initPlugin"))
                    scope.skip(option, scope.methods("com.qq.e.comm.managers.GDTADManager", "initWith"))
                    val markers = listOf("videolast-ad", "video-redpopup-ad")
                    markers.forEach { marker ->
                        scope.skip(option, scope.find(methodStrings = listOf(marker),
                            classStrings = markers, returns = "boolean"), false)
                    }
                }
                "home_daily_read_ad" -> scope.skip(option,
                    scope.methods("$host.ui.activity.DailyReadingActivity", "getADInfo"))
                "home_book_shelf_top_ad" -> scope.skip(option,
                    scope.methods("$host.ui.activity.MainGroupActivity", "doBKTAction"))
                "home_book_shelf_activity_ad" -> scope.skip(option,
                    scope.methods("$host.ui.modules.bookshelf.BookShelfOperationManager", "getBookShelfOperationRes"))
                "home_book_shelf_float_window_ad" -> {
                    val current = scope.methods("$host.ui.modules.bookshelf.QDBookShelfRebornFragment", "updateFloatingAd", 0)
                    val methods = current.ifEmpty {
                        scope.methods("$host.ui.fragment.main_group.QDBookShelfRebornFragment", "updateFloatingAd", 0)
                    }
                    scope.skip(option, methods.filter { it.returnType == Void.TYPE })
                }
                "me_middle_ad" -> scope.skip(option,
                    scope.methods("$host.ui.fragment.main_group.QDUserAccountRebornFragment", "loadADData"))
                "read_float_window_ad" -> {
                    // 当前宿主用 adv 承载浮窗广告；保留相册、角色、订阅等其它菜单数据。
                    scope.skip(option, scope.methods("$host.repository.entity.ReadMenuData", "getAdv", 0))
                }
                "read_reward_theater_ad" -> {
                    val legacy = scope.methods("$host.ui.activity.chapter.list.NewParagraphCommentListActivity", "getParagraphTip", 0)
                        .filter { it.returnType == Void.TYPE }
                    if (legacy.isNotEmpty()) {
                        scope.skip(option, legacy)
                    } else {
                        // 7.9.428 在章节刷新后发布提示事件，只拦截这一事件，不跳过刷新或支付入口。
                        val publishers = scope.methods("$host.readerengine.view.QDSuperEngineView", "postEvent", 3)
                            .filter { method ->
                                method.returnType == Void.TYPE && method.parameterTypes.map { it.name } ==
                                    listOf("java.lang.String", "long", "[Ljava.lang.Object;")
                            }
                        scope.before(option, publishers) { param ->
                            if (param.args[0] == "EVENT_PARAGRAPH_TIP") {
                                param.result = null
                                HookSupport.log(option, "已拦截小剧场提示事件")
                            }
                        }
                    }
                }
                "read_last_page_middle_ad" -> {
                    val legacy = scope.methods("$host.ui.activity.BookLastPageNewActivity", "updateADView", 2)
                        .filter { it.returnType == Void.TYPE }
                    val header = legacy.ifEmpty {
                        // 混淆方法 q：末页专属广告位 + 完整绑定签名，保留书籍信息/推荐等其它头部内容。
                        scope.find(methodStrings = listOf("newlastpage"),
                            params = listOf("$host.databinding.ItemLastPageHeadBinding", "$host.repository.entity.BookLastPage"),
                            returns = "void").filter {
                                it.declaringClass.name == "$host.ui.viewholder.lastpage.HeadViewHolder"
                            }
                    }
                    // 7.9.490 末页广告移至 BookLastPageView（7.9.428 为 f1、7.9.490 为 w1），仅触发 AdView 加载。
                    val viewLoaders = scope.find(methodStrings = listOf("newlastpage", "android_comic_last"),
                        returns = "void").filter {
                            it.declaringClass.name == "$host.ui.view.BookLastPageView" && it.parameterTypes.isEmpty()
                        }
                    val methods = (header + viewLoaders).distinct()
                    scope.before(option, methods) { param ->
                        if (param.method.declaringClass.name == "$host.ui.viewholder.lastpage.HeadViewHolder") {
                            (OptionHookScope.field(param.args[0], "judian") as? android.view.View)?.visibility = android.view.View.GONE
                        } else {
                            val adViewClass = scope.clazz("$host.ui.view.AdView")
                            if (adViewClass != null) {
                                HookSupport.fieldsOfType(param.thisObject, adViewClass).filterIsInstance<android.view.View>()
                                    .forEach { it.visibility = android.view.View.GONE }
                            }
                        }
                        param.result = null
                        HookSupport.log(option, "已拦截末页中间广告加载")
                    }
                }
                "read_last_page_dialog_ad" -> {
                    val manager = "$host.bll.manager.QDBKTManager"
                    val signature = listOf("$host.ui.activity.BaseActivity", "java.lang.String",
                        "long", "long", "$manager\$search")
                    // V4 末尾多一个 String。排除合成回调，在发起弹框任务前按广告位过滤。
                    val methods = scope.clazz(manager)?.declaredMethods?.filter { method ->
                        val types = method.parameterTypes.map { it.name }
                        method.returnType == Void.TYPE && !method.isSynthetic &&
                            (types == signature || types == signature + "java.lang.String")
                    }.orEmpty()
                    scope.before(option, methods) { param ->
                        if (param.args[1] == "POPUP_BOOKEND") param.result = null
                    }
                }
            }
        } }
    }
}
