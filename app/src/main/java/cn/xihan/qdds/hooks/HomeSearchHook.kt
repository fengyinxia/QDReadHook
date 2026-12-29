package cn.xihan.qdds.hooks

import android.view.View
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import cn.xihan.qdds.FeatureOptions
import de.robv.android.xposed.XposedHelpers
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.query.matchers.MethodsMatcher

internal object HomeSearchHook {
    fun install(scope: OptionHookScope) {
        val host = OptionHookScope.HOST
        val home = scope.selected(FeatureOptions.HOME)
        if ("home_top_box_tip" in home) {
            scope.skip("主页宝箱提示", scope.methods("$host.ui.activity.MainGroupActivity", "getGlobalMsg"))
        }
        if ("book_shelf_daily_recommend" in home) {
            HookSupport.attempt("书架每日导读定位") {
                val methods = scope.lookup("bookshelf-daily-header-v1:$host") {
                    val required = MethodsMatcher.create()
                        .add(MethodMatcher.create().paramTypes(listOf("int")).returnType("$host.repository.entity.BookItem"))
                        .add(MethodMatcher.create().paramTypes(listOf("$host.repository.entity.BookShelfItem")).returnType("void"))
                    val matcher = MethodMatcher.create().name("getHeaderItemCount").paramCount(0).returnType("int")
                        .declaredClass(ClassMatcher.create().methods(required))
                    FindMethod.create().matcher(matcher)
                }
                scope.skip("书架每日导读", methods, 0)
            }
            scope.skip("每日导读数据", scope.methods("$host.ui.modules.bookshelf.BookShelfViewModel", "fetchDailyReading", 2))
        }
        if ("book_shelf_top_title" in home) scope.skip("书架顶部标题", scope.methods(
            "$host.ui.modules.bookshelf.adapter.BaseBooksAdapter", "getHeaderItemCount", 0
        ), 0)
        if ("book_shelf_guess_you_like" in home) {
            // 仅 combineMultiFlow 调用；返回 false 时不拉取也不拼接书架“猜你喜欢”推书模块。
            scope.skip("书架猜你喜欢", scope.methods(
                "$host.ui.modules.bookshelf.BookShelfViewModel", "checkBookShelfRecommend", 1
            ))
        }
        val search = scope.selected(FeatureOptions.SEARCH)
        val hidden = search.intersect(setOf("1", "2", "3", "4", "5"))
        val hideSuggestions = "search_bar_suggestions" in search
        if (hidden.isEmpty() && !hideSuggestions) return
        if (hidden.isNotEmpty()) installSearchGroups(scope, hidden)
        if (hideSuggestions) installSearchBar(scope)
        installSearchRoute(scope)
    }

    private fun installSearchGroups(scope: OptionHookScope, hidden: Set<String>) {
        val host = OptionHookScope.HOST
        val adapter = scope.clazz("$host.ui.adapter.search.NewSearchHomeAdapter") ?: return
        val bean = scope.clazz("$host.repository.entity.search.SearchHomeCombineBean") ?: return
        val writers = adapter.declaredMethods.filter { it.returnType == Void.TYPE }
        val replace = writers.singleOrNull { it.parameterTypes.contentEquals(arrayOf(List::class.java)) } ?: return
        val insert = writers.singleOrNull { it.parameterTypes.contentEquals(arrayOf(bean, Int::class.javaPrimitiveType)) }
        fun shouldHide(item: Any?): Boolean = item != null && bean.isInstance(item) &&
            XposedHelpers.getIntField(item, "type").toString() in hidden

        scope.before("搜索选项", listOf(replace)) { param ->
            val original = param.args[0] as? List<*> ?: return@before
            val filtered = original.filterNotTo(ArrayList(), ::shouldHide)
            if (filtered.isEmpty()) {
                // 宿主遇到空列表会直接返回，须清掉上一轮显示的卡片。只改适配器，不动历史存储。
                val current = OptionHookScope.field(param.thisObject, "d") as? MutableList<*>
                if (!current.isNullOrEmpty()) {
                    current.clear()
                    XposedHelpers.callMethod(param.thisObject, "notifyDataSetChanged")
                }
            }
            if (filtered.size != original.size) {
                param.args[0] = filtered
                HookSupport.log("搜索选项", "本次隐藏 ${original.size - filtered.size} 个分组")
            }
        }
        // 从搜索结果返回时，历史记录通过单条插入回填。
        if (insert != null) scope.before("搜索分组回填", listOf(insert)) { param ->
            if (shouldHide(param.args[0])) param.result = null
        }
    }

    private fun installSearchBar(scope: OptionHookScope) {
        val activity = "${OptionHookScope.HOST}.ui.activity.QDSearchActivity"
        // 空输入提交时宿主会取轮播词搜索，阻止所有重载填入推荐列表。
        scope.skip("搜索栏推荐词", scope.methods(activity, "setShadingWords"))
        scope.after("搜索栏猜你想搜", scope.methods(activity, "initStatus", 0)) { param ->
            val input = OptionHookScope.field(param.thisObject, "mSearchEditText") as? EditText ?: return@after
            input.hint = ""
            val banner = OptionHookScope.field(param.thisObject, "banner") as? View ?: return@after
            banner.visibility = View.GONE
            // 宿主的 TextWatcher 在清空输入后会重新显示轮播层。
            input.doAfterTextChanged { if (it.isNullOrEmpty()) banner.visibility = View.GONE }
        }

        // 7.9.490 精选页的 Flutter 搜索栏按频道读取展示列表，保留原始词库和搜索入口。
        val store = "${OptionHookScope.HOST}.ui.fragment.bookstore.BookStoreV189DataManager"
        val displayWords = scope.methods(store, "getDisplaySiteHintSearchWordsModel", 1).filter {
            it.parameterTypes[0] == String::class.java && it.returnType == List::class.java
        }
        if (displayWords.isNotEmpty()) scope.skip("精选页搜索栏推荐词", displayWords, emptyList<Any>())
    }

    private fun installSearchRoute(scope: OptionHookScope) {
        // 2046 默认走 Flutter，仅切换到支持分组和搜索栏过滤的原生页，保留搜索参数。
        val host = OptionHookScope.HOST
        val flutter = scope.clazz("$host.flutter.QDSearchFlutterActivity") ?: return
        val native = scope.clazz("$host.ui.activity.QDSearchActivity") ?: return
        val routes = scope.methods("$host.flutter.e1", "d", 1).filter {
            it.returnType == Class::class.java && it.parameterTypes[0] == Int::class.javaObjectType
        }.ifEmpty {
            scope.find(methodStrings = listOf("flutter", "native"), classStrings = listOf("QDSearchRouter"),
                params = listOf("java.lang.Integer"), returns = "java.lang.Class", searchPackage = "$host.flutter")
        }
        scope.after("搜索首页", routes) { param ->
            if (param.result == flutter) param.result = native
        }
    }
}
