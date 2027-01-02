package cn.xihan.qdds.hooks

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import cn.xihan.qdds.FeatureOptions
import de.robv.android.xposed.XposedHelpers
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 书架书籍导出 TXT：勾选后直接导出；本地未缓存或仅部分缓存的书籍先交给起点官方下载队列补齐缺失章节，完成后再导出。
 *
 * 缓存边界：只提交书架的官方下载队列，章节权限与是否可下载由起点决定，不触发购买。
 * 本地导出边界：
 * - 只读取本地已存在的 .qd 缓存正文文件与目录索引库，绝不调用网络下载（bll.z#M）或自动购买（preBuy / E(Z)）。
 * - 只导出当前登录账号目录下的内容；未购 VIP 章本地无有效缓存时自然跳过。
 * - 本地正文读取复用宿主 QDChapterContentLoader 的本地方法（普通章日志 getCompatibleChapterContentItem:，
 *   VIP 章 T(J, ChapterItem)），正文返回值为字序乱序态，需用 FockUtil.restoreShufflingText 还原。
 * - 导出目录：Android 10+ 走 MediaStore.Downloads（免权限），低版本写公共 Download 目录。
 */
internal object ShelfExportHook {
    const val OPTION_KEY = FeatureOptions.SHELF_EXPORT
    private const val TAG = "书架导出"

    private const val POPUP_CLS = "com.qd.ui.component.widget.popupwindow.QDUIPopupWindow"
    private const val POPUP_LISTENER_IFACE =
        "com.qd.ui.component.widget.popupwindow.QDUIPopupWindow\$a"
    private const val POPUP_ITEM_BASE_CLS = "com.qd.ui.component.widget.popupwindow.a"
    private const val CHAPTER_ITEM_CLS = "com.qidian.QDReader.repository.entity.ChapterItem"
    private const val CHAPTER_CONTENT_ITEM_CLS =
        "com.qidian.QDReader.repository.entity.ChapterContentItem"
    private const val FOCK_UTIL_CLS = "com.qidian.QDReader.component.util.FockUtil"
    private const val USER_MANAGER_CLS =
        "com.qidian.QDReader.component.user.QDUserManager"
    private const val USER_TOKEN_CLS = "com.qidian.QDReader.repository.entity.UserTokenItem"

    private const val MENU_EXPORT_TAG = "qddsExportShelf"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "QD-Shelf-Export").apply { isDaemon = true }
        }
    }
    private val exporting = AtomicBoolean(false)
    private val readerLocateLock = Any()

    @Volatile private var appContext: Context? = null
    @Volatile private var lastActivity: Activity? = null

    // 正文加载器（混淆类）定位结果
    @Volatile private var methodCommon: Method? = null
    @Volatile private var methodVip: Method? = null

    private class ReaderApi(
        val methodCommon: Method,
        val methodVip: Method?,
        val chapterItemCtor: java.lang.reflect.Constructor<*>,
        val setChapterId: (Any, Long) -> Unit,
        val setChapterName: (Any, String) -> Unit,
        val setVolumeCode: (Any, String) -> Unit,
        val setIsVip: (Any, Int) -> Unit,
        val setShowOrder: (Any, Long) -> Unit,
        val setChapterIndex: (Any, Int) -> Unit,
        val setChapterType: (Any, Int) -> Unit,
        val getErrorCode: Method,
        val getChapterContent: Method,
        val cleanContent: Method?,
        val fockInstance: Any,
        val restoreShufflingText: Method
    )

    @Volatile private var readerApi: ReaderApi? = null

    internal data class ShelfBook(
        val bookId: Long,
        val name: String,
        val author: String,
        val cachedCount: Int,
        val chapterCount: Int = 0
    )

    private data class LocalChapter(
        val id: Long,
        val name: String,
        val volumeCode: String,
        val volumeName: String,
        val isVip: Boolean,
        val showOrder: Long,
        val chapterIndex: Int,
        val chapterType: Int
    )

    private data class BookExportResult(
        val book: ShelfBook,
        val exportedChapters: Int,
        val skippedChapters: Int,
        val location: String?,
        val error: String? = null
    )

    fun install(scope: OptionHookScope) {
        val app = scope.context.applicationContext
        appContext = app
        if (app is Application) {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    lastActivity = activity
                }
                override fun onActivityPaused(activity: Activity) {
                    if (lastActivity === activity) lastActivity = null
                }
                override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) {
                    if (lastActivity === activity) lastActivity = null
                }
            })
        }
        val loader = scope.loader

        installPopupMenuEntry(scope, loader)

        // 正文读取器类名混淆，走 DexKit 带缓存定位；首次未命中时 HookSupport.attempt 自动延后重放这一个任务，
        // 不影响上面已经安装好的 UI Hook。
        HookSupport.attempt("$TAG-正文定位") {
            locateReader(scope)
        }
        HookSupport.log(TAG, "已启用：书架右上角「更多」菜单提供导出")
    }

    // ---------------------------------------------------------------------
    // 书架右上角「⋯」QDUIPopupWindow 列表菜单
    // ---------------------------------------------------------------------

    private fun installPopupMenuEntry(scope: OptionHookScope, loader: ClassLoader) {
        val popupCls = scope.clazz(POPUP_CLS) ?: run {
            HookSupport.log(TAG, "未找到 QDUIPopupWindow，跳过更多菜单入口")
            return
        }
        val itemBaseCls = scope.clazz(POPUP_ITEM_BASE_CLS)
        val tagGetter = findTagGetter(itemBaseCls)
        val tagSetter = findTagSetter(itemBaseCls)
        val itemFactory = findItemFactory(itemBaseCls)
        if (tagGetter == null || tagSetter == null || itemFactory == null) {
            HookSupport.log(TAG, "菜单项模型签名不匹配，跳过更多菜单入口")
            return
        }

        // 包装 QDUIPopupWindow.p(QDUIPopupWindow$a) 注册的监听器：命中我们自定义 tag 时消费点击，
        // 不转调宿主监听器（宿主若按 index 分发也不受影响，因为宿主永远收不到这一项）。
        val listenerMethods = popupCls.declaredMethods.filter {
            it.parameterTypes.size == 1 && it.parameterTypes[0].name == POPUP_LISTENER_IFACE
        }
        scope.before("$TAG-更多菜单点击", listenerMethods) { param ->
            val original = param.args.getOrNull(0) ?: return@before
            val existingHandler = runCatching {
                if (Proxy.isProxyClass(original.javaClass)) Proxy.getInvocationHandler(original) else null
            }.getOrNull()
            if (existingHandler is ExportMenuClickHandler) return@before
            param.args[0] = Proxy.newProxyInstance(
                loader,
                arrayOf(listenerMethods.first().parameterTypes[0]),
                ExportMenuClickHandler(original, tagGetter)
            )
        }

        // 弹窗显示前后各尝试注入一次（幂等，按 tag 去重）。showAsDropDown 是保留方法名。
        val showMethods = scope.methods(POPUP_CLS, "showAsDropDown")
        val action: (de.robv.android.xposed.XC_MethodHook.MethodHookParam) -> Unit = { param ->
            runCatching {
                ensurePopupMenuItem(param.thisObject, tagGetter, tagSetter, itemFactory)
            }
        }
        scope.before("$TAG-更多菜单注入前", showMethods, action)
        scope.after("$TAG-更多菜单注入后", showMethods, action)
    }

    private class ExportMenuClickHandler(
        private val original: Any,
        private val tagGetter: Method
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any>?): Any? {
            if (method.declaringClass == Any::class.java) {
                return when (method.name) {
                    "toString" -> "QDReadHook.ExportListener"
                    "hashCode" -> System.identityHashCode(original)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> runCatching { method.invoke(original, *(args ?: emptyArray())) }.getOrNull()
                }
            }
            val item = args?.getOrNull(1)
            val tag = item?.let { runCatching { tagGetter.invoke(it) as? String }.getOrNull() }
            if (tag == MENU_EXPORT_TAG) {
                val activity = lastActivity
                if (activity != null) {
                    mainHandler.post {
                        runCatching { openShelfPicker(activity) }
                            .onFailure { toast(activity, "打开导出面板失败，请查看日志") }
                    }
                } else {
                    toastContextFallback("请回到书架页后再试")
                }
                return true
            }
            return runCatching { method.invoke(original, *(args ?: emptyArray())) }.getOrNull()
        }
    }

    private fun findTagGetter(itemBaseCls: Class<*>?): Method? {
        val cls = itemBaseCls ?: return null
        // popupwindow/a 中只有 i() 满足 public 无参返回 String（取 tag 字段）
        return cls.declaredMethods.firstOrNull {
            Modifier.isPublic(it.modifiers) && it.parameterTypes.isEmpty() &&
                it.returnType == String::class.java
        }?.apply { isAccessible = true }
    }

    private fun findTagSetter(itemBaseCls: Class<*>?): Method? {
        val cls = itemBaseCls ?: return null
        // popupwindow/a 中只有 n(String) 满足 public (String)V（设 tag 字段）
        return cls.declaredMethods.firstOrNull {
            Modifier.isPublic(it.modifiers) && it.returnType == Void.TYPE &&
                it.parameterTypes.contentEquals(arrayOf(String::class.java))
        }?.apply { isAccessible = true }
    }

    private fun findItemFactory(itemBaseCls: Class<*>?): Method? {
        val cls = itemBaseCls ?: return null
        // popupwindow/a.cihai(Drawable, CharSequence) 唯一匹配该签名
        return cls.declaredMethods.firstOrNull {
            Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.contentEquals(arrayOf(Drawable::class.java, CharSequence::class.java))
        }?.apply { isAccessible = true }
    }

    private fun ensurePopupMenuItem(
        popup: Any,
        tagGetter: Method,
        tagSetter: Method,
        itemFactory: Method
    ) {
        val adapter = findPopupAdapter(popup) ?: return
        val list = findAdapterList(adapter) ?: return
        if (list.any { runCatching { tagGetter.invoke(it) }.getOrNull() == MENU_EXPORT_TAG }) return

        val tags = list.mapNotNull { runCatching { tagGetter.invoke(it) as? String }.getOrNull() }.toSet()
        // 只注入书架右上角更多菜单，避免污染别的 QDUIPopupWindow
        val isShelfMenu = "shelfStyle" in tags || "fixBookShelf" in tags ||
            ("localBook" in tags && "sweep" in tags)
        if (!isShelfMenu) return

        // 复用相邻菜单项的图标 Drawable（popupwindow/search 里的 h 字段）
        val icon = list.firstNotNullOfOrNull { item ->
            findDrawableOf(item)
        }
        val newItem = itemFactory.invoke(null, icon, "导出书籍") ?: return
        tagSetter.invoke(newItem, MENU_EXPORT_TAG)
        list.add(newItem)
        runCatching {
            adapter.javaClass.getMethod("notifyDataSetChanged").invoke(adapter)
        }
        HookSupport.log(TAG, "已在书架更多菜单注入「导出书籍」")
    }

    private fun findDrawableOf(item: Any?): Drawable? {
        item ?: return null
        var cls: Class<*>? = item.javaClass
        while (cls != null && cls != Any::class.java) {
            for (f in cls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                if (!Drawable::class.java.isAssignableFrom(f.type)) continue
                val value = runCatching {
                    f.isAccessible = true
                    f.get(item) as? Drawable
                }.getOrNull()
                if (value != null) return value
            }
            cls = cls.superclass
        }
        return null
    }

    private fun findPopupAdapter(popup: Any): Any? {
        for (f in popup.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers)) continue
            val value = runCatching {
                f.isAccessible = true
                f.get(popup)
            }.getOrNull() ?: continue
            if (hasAdapterMethods(value.javaClass)) return value
        }
        return null
    }

    private fun hasAdapterMethods(cls: Class<*>): Boolean {
        return runCatching {
            cls.getMethod("getItemCount")
            cls.getMethod("notifyDataSetChanged")
            true
        }.getOrDefault(false)
    }

    @Suppress("UNCHECKED_CAST")
    private fun findAdapterList(adapter: Any): MutableList<Any>? {
        for (f in adapter.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers)) continue
            if (List::class.java.isAssignableFrom(f.type)) {
                val value = runCatching {
                    f.isAccessible = true
                    f.get(adapter)
                }.getOrNull()
                if (value is MutableList<*>) {
                    return value as MutableList<Any>
                }
                if (value == null) {
                    val created = ArrayList<Any>()
                    runCatching {
                        f.isAccessible = true
                        f.set(adapter, created)
                    }
                    return created
                }
            }
        }
        return null
    }

    // ---------------------------------------------------------------------
    // 选书、缓存与导出
    // ---------------------------------------------------------------------

    private fun openShelfPicker(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val loading = ShelfExportDialog(activity).show("正在读取书架", "正在统计本地缓存章节…", confirm = "取消")

        pool.execute {
            val uid = currentUserId(activity.classLoader)
            val loadResult = runCatching { loadShelfBooks(activity, uid) }
            mainHandler.post {
                if (!loading.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                loading.dismiss()
                if (uid <= 0L) {
                    showMessage(activity, "无法导出", "未获取到当前登录账号信息，请先登录起点账号后再导出本地缓存书籍。")
                    return@post
                }
                val books = loadResult.getOrNull()
                if (books == null) {
                    showMessage(activity, "读取失败", "读取书架数据失败，请重试。")
                    return@post
                }
                if (books.isEmpty()) {
                    showMessage(activity, "书架为空", "没有找到可用的文字书。")
                    return@post
                }
                runCatching {
                    ShelfExportSheet(activity, books) { selected, wifiOnly ->
                        startExport(activity, selected, wifiOnly)
                    }.show()
                }.onFailure {
                    HookSupport.log(TAG, "选书面板打开失败：$it")
                    toast(activity, "无法打开导出面板")
                }
            }
        }
    }

    private fun startExport(activity: Activity, books: List<ShelfBook>, wifiOnly: Boolean) {
        if (!exporting.compareAndSet(false, true)) {
            toast(activity, "已有导出任务正在进行中")
            return
        }
        val cancelled = AtomicBoolean(false)

        val ui = ShelfExportDialog(activity)
        val container = ui.column()
        val statusText = ui.label("正在准备导出…").apply {
            gravity = Gravity.CENTER
            maxLines = 4
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        container.addView(statusText)
        container.addView(progressBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(ui.dp(24), ui.dp(12), ui.dp(24), 0) })

        var session: ExportSession? = null
        val dialog = ui.show("导出 TXT", content = container, confirm = "停止导出", cancelable = false) {
            cancelled.set(true)
            it.dismiss()
            session?.cancel()
        }

        pool.execute {
            val uid = currentUserId(activity.classLoader)
            val api = runCatching { ensureReaderApi(activity.classLoader) }.getOrNull()
            mainHandler.post {
                if (uid <= 0L || api == null) {
                    runCatching { dialog.dismiss() }
                    exporting.set(false)
                    showMessage(
                        activity, "无法导出",
                        if (uid <= 0L) "未获取到当前登录账号信息，请确认已登录起点账号。"
                        else "正文本地读取器定位失败，请查看模块日志（Hook 关键词：$TAG）。"
                    )
                    return@post
                }
                if (cancelled.get() || !dialog.isShowing) {
                    exporting.set(false)
                    return@post
                }
                session = ExportSession(activity, dialog, statusText, progressBar, uid, api, books, wifiOnly, cancelled)
                session?.start()
            }
        }
    }

    /**
     * 逐本处理：本地可下载章节缓存齐全直接导出（未购 VIP 章不计缺失）；有可下载缺章先把该书交给起点官方下载队列补齐，完成后再导出。
     * 补齐失败但本地已有缓存章节时，回退导出本地已有的部分。
     * 除扫描与正文解析在工作线程外，其余状态流转都在主线程执行。
     */
    private class ExportSession(
        private val activity: Activity,
        private val dialog: Dialog,
        private val statusText: TextView,
        private val progressBar: ProgressBar,
        private val uid: Long,
        private val api: ReaderApi,
        private val books: List<ShelfBook>,
        private val wifiOnly: Boolean,
        private val cancelled: AtomicBoolean
    ) {
        private val results = ArrayList<BookExportResult>()
        private var index = 0
        private var cachedBooks = 0
        private var cachedChapters = 0
        private var cache: ShelfOfflineCache? = null
        private var finished = false

        fun start() = next()

        /** 用户点击停止：取消当前等待与后续导出，汇总已完成部分。 */
        fun cancel() {
            cancelled.set(true)
            cache?.cancel()
            cache = null
            finish()
        }

        private fun alive(): Boolean = !cancelled.get() && !finished && dialog.isShowing &&
            !activity.isFinishing && !activity.isDestroyed

        private fun status(text: String, percent: Int? = null) {
            runCatching {
                if (!dialog.isShowing) return
                statusText.text = text
                if (percent == null || percent <= 0) {
                    progressBar.isIndeterminate = true
                } else {
                    progressBar.isIndeterminate = false
                    progressBar.progress = percent.coerceIn(0, 100)
                }
            }
        }

        private fun next() {
            if (!alive()) return finish()
            if (index >= books.size) return finish()
            val book = books[index]
            status("(${index + 1}/${books.size}) 《${book.name}》\n检查本地缓存…")
            pool.execute {
                val bookDir = bookDirOf(book.bookId, uid, activity.classLoader)
                val cachedIds = runCatching { chapterCacheIds(bookDir) }.getOrNull()
                val count = cachedIds?.size ?: book.cachedCount
                // 起点口径：可下载章节都已缓存即为已齐（未购 VIP 章不算缺失）；
                // 目录索引不可用时回退按书架总章数/是否有缓存判断。
                val missingDownloadable = cachedIds?.let { ids ->
                    runCatching { hasUncachedDownloadableChapters(bookDir, book.bookId, ids) }.getOrNull()
                }
                val hasMissing = missingDownloadable ?: run {
                    if (book.chapterCount > 0) count < book.chapterCount else count == 0
                }
                mainHandler.post {
                    if (!alive()) return@post finish()
                    if (hasMissing) {
                        cacheThenExport(book.copy(cachedCount = count))
                    } else {
                        exportBook(book.copy(cachedCount = count))
                    }
                }
            }
        }

        private fun cacheThenExport(book: ShelfBook) {
            val partial = book.cachedCount > 0
            status(
                "(${index + 1}/${books.size}) 《${book.name}》\n" +
                    if (partial) "已缓存 ${book.cachedCount} 章，先补齐缺失章节…" else "尚未缓存，先缓存再导出…"
            )
            if (!ShelfOfflineCache.versionSupported(activity)) {
                cacheFailed(book, "自动缓存仅适配起点 7.9.490")
                return
            }
            val controller = ShelfOfflineCache.create(
                activity, uid, wifiOnly, pool,
                sameAccount = { currentUserId(activity.classLoader) == uid },
                onProgress = { text, percent ->
                    if (alive()) {
                        status(
                            "(${index + 1}/${books.size}) 《${book.name}》\n先缓存：$text",
                            if (percent > 0) percent else null
                        )
                    }
                },
                onFinished = { added, error ->
                    cache = null
                    if (!alive()) return@create finish()
                    if (error != null) {
                        cacheFailed(book, "缓存失败：$error")
                        return@create
                    }
                    status("(${index + 1}/${books.size}) 《${book.name}》\n缓存完成，检查缓存章节…")
                    pool.execute {
                        val count = runCatching {
                            countChapterFiles(book.bookId, uid, activity.classLoader)
                        }.getOrDefault(0)
                        mainHandler.post {
                            if (!alive()) return@post finish()
                            if (count <= 0) {
                                results.add(BookExportResult(book, 0, 0, null, "下载完成但未发现可用章节"))
                                index++
                                return@post next()
                            }
                            cachedBooks++
                            cachedChapters += added
                            exportBook(book.copy(cachedCount = count))
                        }
                    }
                }
            )
            cache = controller
            controller.start(book)
        }

        /** 自动缓存未完成时：本地已有部分缓存仍导出已有章节，完全没有缓存才记为失败。 */
        private fun cacheFailed(book: ShelfBook, reason: String) {
            pool.execute {
                val current = runCatching {
                    countChapterFiles(book.bookId, uid, activity.classLoader)
                }.getOrDefault(book.cachedCount)
                mainHandler.post {
                    if (!alive()) return@post finish()
                    if (current > 0) {
                        HookSupport.log(TAG, "《${book.name}》$reason，回退导出本地已缓存的 $current 个章节文件")
                        exportBook(book.copy(cachedCount = current))
                    } else {
                        results.add(BookExportResult(book, 0, 0, null, reason))
                        index++
                        next()
                    }
                }
            }
        }

        private fun exportBook(book: ShelfBook) {
            status("(${index + 1}/${books.size}) 正在导出 《${book.name}》…", 0)
            pool.execute {
                val result = exportOneBook(
                    context = activity,
                    loader = activity.classLoader,
                    uid = uid,
                    book = book,
                    api = api,
                    cancelled = cancelled
                ) { done, total ->
                    val pct = if (total > 0) done * 100 / total else 0
                    mainHandler.post {
                        if (alive()) {
                            status(
                                "(${index + 1}/${books.size}) 正在导出 《${book.name}》\n已处理 $done / $total 章",
                                pct
                            )
                        }
                    }
                }
                mainHandler.post {
                    if (finished) return@post
                    results.add(result)
                    index++
                    next()
                }
            }
        }

        private fun finish() {
            if (finished) return
            finished = true
            cache?.cancel()
            cache = null
            exporting.set(false)
            runCatching { dialog.dismiss() }
            if (activity.isFinishing || activity.isDestroyed) return
            showExportSummary(activity, results, cancelled.get(), cachedBooks, cachedChapters)
        }
    }

    private fun showExportSummary(
        activity: Activity,
        results: List<BookExportResult>,
        cancelled: Boolean,
        cachedBooks: Int = 0,
        cachedChapters: Int = 0
    ) {
        if (results.isEmpty()) {
            showMessage(
                activity,
                if (cancelled) "已停止导出" else "导出结束",
                if (cancelled) "已取消，尚未完成任何书籍。" else "没有可导出的结果。"
            )
            return
        }
        val successBooks = results.filter { (it.location != null && it.exportedChapters > 0) }
        val failedBooks = results - successBooks.toSet()
        val totalChapters = successBooks.sumOf { it.exportedChapters }

        val msg = StringBuilder()
        if (cancelled) msg.append("任务已手动停止（已完成的文件已保留）。\n\n")
        msg.append("成功导出：${successBooks.size} 本，共 $totalChapters 章\n")
        if (cachedBooks > 0) {
            msg.append("其中先缓存后导出：$cachedBooks 本，新增缓存约 $cachedChapters 章\n")
        }
        if (failedBooks.isNotEmpty()) {
            msg.append("未完成：${failedBooks.size} 本\n")
            failedBooks.take(4).forEach {
                msg.append("· 《${it.book.name}》：${it.error ?: "未导出"}\n")
            }
            if (failedBooks.size > 4) msg.append("· 等 ${failedBooks.size} 本\n")
        }
        msg.append("保存位置：Download/QDReader/\n")
        successBooks.take(6).forEach {
            msg.append("\n· ${File(it.location.orEmpty()).name}")
        }
        if (successBooks.size > 6) msg.append("\n· ……等 ${successBooks.size} 个文件")

        showMessage(activity, if (cancelled) "导出已停止" else "导出完成", msg.toString())
    }

    // ---------------------------------------------------------------------
    // 书架与本地缓存扫描（纯本地只读）
    // ---------------------------------------------------------------------

    /** 当前登录 uid：QDUserManager.getInstance() -> 唯一无参返回 UserTokenItem 的方法 -> UserId 字段。 */
    private fun currentUserId(loader: ClassLoader): Long {
        return runCatching {
            val mgrCls = XposedHelpers.findClassIfExists(USER_MANAGER_CLS, loader) ?: return 0L
            val instance = mgrCls.getMethod("getInstance").invoke(null) ?: return 0L
            val tokenMethod = mgrCls.declaredMethods.firstOrNull {
                it.parameterTypes.isEmpty() && it.returnType.name == USER_TOKEN_CLS
            } ?: return 0L
            tokenMethod.isAccessible = true
            val token = tokenMethod.invoke(instance) ?: return 0L
            val field = token.javaClass.getField("UserId")
            field.getLong(token)
        }.getOrDefault(0L)
    }

    private fun isNonTextType(type: String?): Boolean {
        if (type.isNullOrBlank()) return false
        return when (type.lowercase(Locale.ROOT)) {
            "audio", "audiobook", "comic", "manga", "newdialog", "comicvideo", "video" -> true
            else -> false
        }
    }

    private fun loadShelfBooks(context: Context, uid: Long): List<ShelfBook> {
        if (uid <= 0L) return emptyList()
        val books = LinkedHashMap<Long, ShelfBook>()
        val dbFile = context.getDatabasePath("QDReader")
        if (dbFile.isFile) {
            runCatching {
                SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT * FROM book", null).use { cursor ->
                        val idxBookId = cursor.getColumnIndex("QDBookId")
                        val idxName = cursor.getColumnIndex("BookName")
                        val idxAuthor = cursor.getColumnIndex("Author")
                        val idxType = cursor.getColumnIndex("Type")
                        val idxUid = cursor.getColumnIndex("QDUserId")
                        val idxStatus = cursor.getColumnIndex("Status")
                        val idxChapterCount = cursor.getColumnIndex("ChapterCount")
                        if (idxBookId >= 0) {
                            while (cursor.moveToNext()) {
                                val bookId = cursor.getLong(idxBookId)
                                if (bookId <= 0L) continue
                                if (idxStatus >= 0 && cursor.getInt(idxStatus) == -3) continue
                                if (idxUid >= 0 && cursor.getLong(idxUid) != uid) continue
                                val type = if (idxType >= 0) cursor.getString(idxType) else null
                                if (isNonTextType(type)) continue
                                val name = (if (idxName >= 0) cursor.getString(idxName) else null)
                                    .orEmpty().ifBlank { "书籍$bookId" }
                                val author = (if (idxAuthor >= 0) cursor.getString(idxAuthor) else null)
                                    .orEmpty()
                                val chapterCount = if (idxChapterCount >= 0) {
                                    cursor.getInt(idxChapterCount)
                                } else 0
                                books[bookId] = ShelfBook(bookId, name, author, 0, chapterCount)
                            }
                        }
                    }
                }
            }.onFailure {
                HookSupport.log(TAG, "读取书架数据库失败：${it.javaClass.simpleName}")
            }
        }

        // 兜底：若主库 book 表没读到（例如库名变更），尝试 QDBookShelfManager 静态列表
        if (books.isEmpty()) {
            loadShelfFromManager(context.classLoader).forEach { books.putIfAbsent(it.bookId, it) }
        }

        // 离线缓存也需要列出从未下载的书。本地导出页单独筛选有缓存的书。
        return books.values.map { book ->
            book.copy(cachedCount = countChapterFiles(book.bookId, uid, context.classLoader))
        }
    }

    private fun loadShelfFromManager(loader: ClassLoader): List<ShelfBook> {
        val result = ArrayList<ShelfBook>()
        runCatching {
            // l1.a() 类名混淆，仅在 DB 读取失败时兜底，遍历可能位置
            val candidates = listOf(
                "com.qidian.QDReader.component.bll.manager.l1"
            )
            val shelfCls = candidates.mapNotNull { XposedHelpers.findClassIfExists(it, loader) }
                .firstOrNull { cls ->
                    cls.declaredMethods.any {
                        Modifier.isStatic(it.modifiers) && it.parameterTypes.isEmpty() &&
                            List::class.java.isAssignableFrom(it.returnType)
                    }
                } ?: return@runCatching
            val method = shelfCls.declaredMethods.first {
                Modifier.isStatic(it.modifiers) && it.parameterTypes.isEmpty() &&
                    List::class.java.isAssignableFrom(it.returnType)
            }
            method.isAccessible = true
            val list = method.invoke(null) as? List<*> ?: return@runCatching
            fun visit(item: Any?) {
                item ?: return
                val isGroup = runCatching {
                    item.javaClass.getMethod("isGroup").invoke(item) as? Boolean
                }.getOrDefault(false) == true
                if (isGroup) {
                    val children = runCatching {
                        item.javaClass.getMethod("getBookItems").invoke(item) as? List<*>
                    }.getOrNull()
                    children?.forEach { visit(it) }
                } else {
                    val bi = runCatching {
                        item.javaClass.getMethod("getBookItem").invoke(item)
                    }.getOrNull() ?: item
                    val bookId = readLongField(bi, "QDBookId")
                    val type = readStrField(bi, "Type")
                    if (bookId > 0L && !isNonTextType(type)) {
                        result.add(
                            ShelfBook(
                                bookId,
                                readStrField(bi, "BookName").orEmpty().ifBlank { "书籍$bookId" },
                                readStrField(bi, "Author").orEmpty(),
                                0,
                                readIntField(bi, "ChapterCount")
                            )
                        )
                    }
                }
            }
            list.forEach { visit(it) }
        }
        return result
    }

    /** 书籍正文缓存目录：…/QDReader/book/<uid>/<bookId>/ */
    private fun bookDirOf(bookId: Long, uid: Long, loader: ClassLoader): File {
        // 首选 com.qidian.common.lib.e 中 (long, long) -> String 的路径拼接方法（e.f(bookId, uid)）
        val commonLibCls = XposedHelpers.findClassIfExists("com.qidian.common.lib.e", loader)
        if (commonLibCls != null) {
            val candidates = commonLibCls.declaredMethods.filter {
                Modifier.isStatic(it.modifiers) && it.returnType == String::class.java &&
                    it.parameterTypes.contentEquals(arrayOf(java.lang.Long.TYPE, java.lang.Long.TYPE))
            }
            for (m in candidates) {
                val value = runCatching {
                    m.isAccessible = true
                    m.invoke(null, bookId, uid) as? String
                }.getOrNull()
                if (!value.isNullOrBlank() &&
                    (value.contains("/$uid/$bookId/") || value.endsWith("/$uid/$bookId"))
                ) {
                    return File(value)
                }
            }
        }
        // 回退路径
        val ctx = appContext
        val baseExternal = ctx?.getExternalFilesDir(null)
            ?: File(Environment.getExternalStorageDirectory(), "Android/data/com.qidian.QDReader/files")
        return File(File(baseExternal, "QDReader/book"), "$uid/$bookId")
    }

    private fun listChapterCacheFiles(bookDir: File): List<File> {
        val files = bookDir.listFiles() ?: return emptyList()
        return files.filter { f ->
            f.isFile && f.name.endsWith(".qd") &&
                f.name.dropLast(3).toLongOrNull() != null &&
                f.length() > 0L
        }
    }

    private fun countChapterFiles(bookId: Long, uid: Long, loader: ClassLoader): Int {
        return listChapterCacheFiles(bookDirOf(bookId, uid, loader)).size
    }

    private fun chapterCacheIds(bookDir: File): Set<Long> {
        return listChapterCacheFiles(bookDir).mapNotNullTo(HashSet()) {
            it.name.dropLast(3).toLongOrNull()
        }
    }

    /**
     * 对齐起点批量下载口径判断是否存在“未缓存的可下载章节”：
     * 起点筛待下条件为 `!isDownLoad && (!needBuy || isLimitFree)`，未购 VIP 章不会下载、不计入缺失。
     * 本地目录库 `chapter` 表的 `NeedBuy` 列由起点落盘，这里取保守近似：
     * 非 VIP 章一律视为可下载；VIP 章仅当本地 `NeedBuy` 不为 1 时视为可下载（已购/免费 VIP 章仍会触发补齐）。
     * 目录索引库缺失、无 `chapter` 数据或读取失败时返回 null，由调用方回退到书架总章数比较。
     */
    private fun hasUncachedDownloadableChapters(
        bookDir: File,
        bookId: Long,
        cachedIds: Set<Long>
    ): Boolean? {
        val indexDb = File(bookDir.parentFile, "$bookId.qd")
        if (!indexDb.isFile) return null
        return runCatching {
            SQLiteDatabase.openDatabase(indexDb.path, null, SQLiteDatabase.OPEN_READONLY).use dbUse@{ db ->
                db.rawQuery("SELECT ChapterId, IsVip, NeedBuy FROM chapter", null).use cursorUse@{ cursor ->
                    val idIdx = cursor.getColumnIndex("ChapterId")
                    if (idIdx < 0) return@cursorUse null
                    val vipIdx = cursor.getColumnIndex("IsVip")
                    val needBuyIdx = cursor.getColumnIndex("NeedBuy")
                    var total = 0
                    var missing = 0
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idIdx)
                        if (id <= 0L) continue
                        total++
                        if (id in cachedIds) continue
                        val isVip = vipIdx >= 0 && cursor.getInt(vipIdx) == 1
                        val needBuy = if (needBuyIdx >= 0) cursor.getInt(needBuyIdx) != 0 else isVip
                        if (!isVip || !needBuy) missing++
                    }
                    if (total == 0) null else missing > 0
                }
            }
        }.getOrNull()
    }

    /** 读取本地目录索引 SQLite（<base>/<uid>/<bookId>.qd，含 chapter 与 volume 表），按正文文件存在情况筛选并补漏。 */
    private fun loadLocalChapters(bookDir: File, bookId: Long): List<LocalChapter> {
        val cacheFiles = listChapterCacheFiles(bookDir)
        val fileIds = cacheFiles.mapNotNull { it.name.dropLast(3).toLongOrNull() }.toHashSet()
        val result = LinkedHashMap<Long, LocalChapter>()

        val indexDb = File(bookDir.parentFile, "$bookId.qd")
        if (indexDb.isFile) {
            runCatching {
                SQLiteDatabase.openDatabase(indexDb.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    val volumes = HashMap<String, String>()
                    runCatching {
                        db.rawQuery("SELECT * FROM volume", null).use { vc ->
                            val codeIdx = vc.getColumnIndex("VolumeCode")
                            val nameIdx = vc.getColumnIndex("VolumeName")
                            if (codeIdx >= 0 && nameIdx >= 0) {
                                while (vc.moveToNext()) {
                                    val code = vc.getString(codeIdx) ?: continue
                                    volumes[code] = vc.getString(nameIdx) ?: ""
                                }
                            }
                        }
                    }
                    db.rawQuery("SELECT * FROM chapter", null).use { cc ->
                        val idIdx = cc.getColumnIndex("ChapterId")
                        val nameIdx = cc.getColumnIndex("ChapterName")
                        val vipIdx = cc.getColumnIndex("IsVip")
                        val orderIdx = cc.getColumnIndex("ShowOrder")
                        val indexIdx = cc.getColumnIndex("ChapterIndex")
                        val volCodeIdx = cc.getColumnIndex("VolumeCode")
                        val typeIdx = cc.getColumnIndex("ChapterType")
                        if (idIdx >= 0) {
                            while (cc.moveToNext()) {
                                val id = cc.getLong(idIdx)
                                if (id !in fileIds || result.containsKey(id)) continue
                                val vc = if (volCodeIdx >= 0) cc.getString(volCodeIdx).orEmpty() else ""
                                val rawName = if (nameIdx >= 0) cc.getString(nameIdx).orEmpty() else ""
                                result[id] = LocalChapter(
                                    id = id,
                                    name = rawName.ifBlank { "章节 $id" },
                                    volumeCode = vc,
                                    volumeName = volumes[vc].orEmpty(),
                                    isVip = vipIdx >= 0 && cc.getInt(vipIdx) == 1,
                                    showOrder = if (orderIdx >= 0) cc.getLong(orderIdx) else 0L,
                                    chapterIndex = if (indexIdx >= 0) cc.getInt(indexIdx) else 0,
                                    chapterType = if (typeIdx >= 0) cc.getInt(typeIdx) else 0
                                )
                            }
                        }
                    }
                }
            }.onFailure {
                HookSupport.log(TAG, "读取目录索引库失败 book=$bookId：${it.javaClass.simpleName}")
            }
        }

        val ordered = if (result.isNotEmpty() && result.values.all { it.showOrder == 0L }) {
            result.values.sortedWith(compareBy({ it.chapterIndex }, { it.id }))
        } else {
            result.values.sortedWith(compareBy({ it.showOrder }, { it.chapterIndex }, { it.id }))
        }
        val finalList = ArrayList(ordered)
        // 目录索引未记录的本地缓存文件一并补上，保证有缓存文件不遗漏
        for (id in fileIds.sorted()) {
            if (!result.containsKey(id)) {
                finalList.add(
                    LocalChapter(
                        id = id,
                        name = "本地缓存章节 $id",
                        volumeCode = "",
                        volumeName = "",
                        isVip = false,
                        showOrder = Long.MAX_VALUE,
                        chapterIndex = Int.MAX_VALUE,
                        chapterType = 0
                    )
                )
            }
        }
        return finalList
    }

    // ---------------------------------------------------------------------
    // 正文读取器定位与构建（bll.z 混淆类 -> DexKit）
    // ---------------------------------------------------------------------

    private fun locateReader(scope: OptionHookScope) {
        val itemCls = scope.clazz(CHAPTER_ITEM_CLS) ?: return
        val contentCls = scope.clazz(CHAPTER_CONTENT_ITEM_CLS) ?: return
        val found = scope.find(
            methodStrings = listOf("getCompatibleChapterContentItem:"),
            params = listOf("long", CHAPTER_ITEM_CLS),
            count = 2,
            returns = CHAPTER_CONTENT_ITEM_CLS
        )
        val common = found.firstOrNull { Modifier.isStatic(it.modifiers) }
        if (common != null) {
            val vip = findVipSibling(common, itemCls, contentCls)
            buildReaderApi(scope.loader, common, vip)?.let {
                readerApi = it
                HookSupport.log(TAG, "正文本地读取器已就绪（缓存命中或 DexKit 定位）")
            }
        }
    }

    private fun findVipSibling(common: Method, itemCls: Class<*>, contentCls: Class<*>): Method? {
        // 同一加载器类下签名同为 (long, ChapterItem) -> ChapterContentItem 的另一静态方法即 VIP 本地读取 T
        return common.declaringClass.declaredMethods.firstOrNull {
            it != common && Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.contentEquals(arrayOf(java.lang.Long.TYPE, itemCls)) &&
                it.returnType == contentCls
        }?.apply { isAccessible = true }
    }

    private fun ensureReaderApi(loader: ClassLoader): ReaderApi? {
        readerApi?.let { return it }
        synchronized(readerLocateLock) {
            readerApi?.let { return it }
            if (methodCommon != null) {
                methodCommon?.let { common ->
                    val itemCls = common.parameterTypes[1]
                    val contentCls = common.returnType
                    buildReaderApi(loader, common, findVipSibling(common, itemCls, contentCls))?.let {
                        readerApi = it
                        return it
                    }
                }
            }
            // 后台导出线程内允许同步 DexKit（首次使用尚未完成延迟定位时兜底）
            val ctx = appContext ?: return null
            runCatching { System.loadLibrary("dexkit") }
            val bridge = DexKitBridge.create(ctx.applicationInfo.sourceDir)
            try {
                val matcher = MethodMatcher.create()
                    .usingStrings(listOf("getCompatibleChapterContentItem:"))
                    .paramTypes(listOf("long", CHAPTER_ITEM_CLS))
                    .paramCount(2)
                    .returnType(CHAPTER_CONTENT_ITEM_CLS)
                val found = bridge.findMethod(FindMethod.create().matcher(matcher))
                    .mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                val itemCls = XposedHelpers.findClass(CHAPTER_ITEM_CLS, loader)
                val contentCls = XposedHelpers.findClass(CHAPTER_CONTENT_ITEM_CLS, loader)
                val common = found.firstOrNull { Modifier.isStatic(it.modifiers) }
                if (common != null) {
                    methodCommon = common
                    val vip = findVipSibling(common, itemCls, contentCls)
                    methodVip = vip
                    buildReaderApi(loader, common, vip)?.let {
                        readerApi = it
                        return it
                    }
                }
            } finally {
                runCatching { bridge.close() }
            }
        }
        return null
    }

    private fun buildReaderApi(
        loader: ClassLoader,
        common: Method,
        vip: Method?
    ): ReaderApi? = runCatching {
        common.isAccessible = true
        vip?.isAccessible = true
        val chapterItemCls = common.parameterTypes[1]
        val contentCls = common.returnType

        val fockCls = XposedHelpers.findClass(FOCK_UTIL_CLS, loader)
        val fockInstance = fockCls.getField("INSTANCE").get(null)
            ?: error("FockUtil.INSTANCE null")
        val restoreMethod = fockCls.getMethod(
            "restoreShufflingText", String::class.java,
            java.lang.Long.TYPE, java.lang.Long.TYPE
        ).apply { isAccessible = true }

        val ctor = chapterItemCls.getConstructor()
        val chapterIdField = chapterItemCls.getField("ChapterId")
        val chapterNameField = chapterItemCls.getField("ChapterName")
        val volumeCodeField = chapterItemCls.getField("VolumeCode")
        val isVipField = chapterItemCls.getField("IsVip")
        val showOrderField = chapterItemCls.getField("ShowOrder")
        val chapterIndexField = chapterItemCls.getField("ChapterIndex")
        val chapterTypeField = runCatching { chapterItemCls.getField("chapterType") }.getOrNull()

        ReaderApi(
            methodCommon = common,
            methodVip = vip,
            chapterItemCtor = ctor,
            setChapterId = { o, v -> chapterIdField.setLong(o, v) },
            setChapterName = { o, v -> chapterNameField.set(o, v) },
            setVolumeCode = { o, v -> volumeCodeField.set(o, v) },
            setIsVip = { o, v -> isVipField.setInt(o, v) },
            setShowOrder = { o, v -> showOrderField.setLong(o, v) },
            setChapterIndex = { o, v -> chapterIndexField.setInt(o, v) },
            setChapterType = { o, v -> chapterTypeField?.setInt(o, v) },
            getErrorCode = contentCls.getMethod("getErrorCode").apply { isAccessible = true },
            getChapterContent = contentCls.getMethod("getChapterContent").apply { isAccessible = true },
            cleanContent = common.declaringClass.declaredMethods.firstOrNull {
                Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.contentEquals(arrayOf(String::class.java)) &&
                    it.returnType == Array<String>::class.java
            }?.apply { isAccessible = true },
            fockInstance = fockInstance,
            restoreShufflingText = restoreMethod
        )
    }.getOrNull()

    // ---------------------------------------------------------------------
    // 单书导出
    // ---------------------------------------------------------------------

    private fun exportOneBook(
        context: Context,
        loader: ClassLoader,
        uid: Long,
        book: ShelfBook,
        api: ReaderApi,
        cancelled: AtomicBoolean,
        onChapter: (Int, Int) -> Unit
    ): BookExportResult {
        try {
            val bookDir = bookDirOf(book.bookId, uid, loader)
            val chapters = loadLocalChapters(bookDir, book.bookId)
            if (chapters.isEmpty()) {
                return BookExportResult(book, 0, 0, null, "无本地缓存文件")
            }

            val total = chapters.size
            val bodyBuilder = StringBuilder(total * 200)
            bodyBuilder.append("书名：").append(book.name).append('\n')
            if (book.author.isNotBlank()) {
                bodyBuilder.append("作者：").append(book.author).append('\n')
            }
            bodyBuilder.append("导出时间：").append(
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date())
            ).append('\n')
            bodyBuilder.append('\n')

            var exported = 0
            var skipped = 0
            var lastVolume: String? = null
            var sinceUiUpdate = 0

            for (ch in chapters) {
                if (cancelled.get()) break
                // 再次确认文件存在（避免导出中途被宿主清理）
                if (!File(bookDir, "${ch.id}.qd").isFile) {
                    skipped++
                    continue
                }
                val contentItem = readChapterLocally(api, book.bookId, ch)
                if (contentItem == null) {
                    skipped++
                } else {
                    val rawText = runCatching {
                        api.getChapterContent.invoke(contentItem) as? String
                    }.getOrNull()
                    val cleaned = if (rawText.isNullOrBlank()) "" else {
                        cleanBody(api, rawText, book.bookId, ch)
                    }
                    if (cleaned.isBlank()) {
                        skipped++
                    } else {
                        val vol = ch.volumeName.trim()
                        if (vol.isNotEmpty() && vol.length <= 40 && vol != lastVolume) {
                            bodyBuilder.append('\n').append(vol).append("\n\n")
                            lastVolume = vol
                        } else if (lastVolume != null && vol.isEmpty()) {
                            lastVolume = null
                        }
                        val title = ch.name.trim().ifBlank { "章节 ${ch.id}" }
                        bodyBuilder.append(title).append("\n\n").append(cleaned).append("\n\n")
                        exported++
                    }
                }
                sinceUiUpdate++
                if (sinceUiUpdate >= 5 || exported + skipped == total) {
                    sinceUiUpdate = 0
                    onChapter(exported + skipped, total)
                }
            }

            if (exported == 0) {
                return BookExportResult(book, 0, skipped, null, "本地缓存均无法解密（可能未购买或已过期）")
            }

            val stem = sanitizeFileName(book.name, book.bookId)
            val location = writeTxtToDownloads(context, stem, bodyBuilder.toString())
            return BookExportResult(book, exported, skipped, location)
        } catch (error: Throwable) {
            HookSupport.log(TAG, "书籍导出失败 bookId=${book.bookId}：${error.javaClass.simpleName}")
            return BookExportResult(book, 0, 0, null, error.javaClass.simpleName)
        }
    }

    private fun readChapterLocally(api: ReaderApi, bookId: Long, ch: LocalChapter): Any? {
        val chapterItem = api.chapterItemCtor.newInstance()
        api.setChapterId(chapterItem, ch.id)
        api.setChapterName(chapterItem, ch.name)
        api.setVolumeCode(chapterItem, ch.volumeCode)
        api.setIsVip(chapterItem, if (ch.isVip) 1 else 0)
        api.setShowOrder(chapterItem, ch.showOrder)
        api.setChapterIndex(chapterItem, ch.chapterIndex)
        api.setChapterType(chapterItem, ch.chapterType)

        val primary = if (ch.isVip) (api.methodVip ?: api.methodCommon) else api.methodCommon
        val result = invokeLocalReader(primary, bookId, chapterItem, api)
        if (result != null) return result

        // 极少数普通标识与容器不一致的章节，用另一入口再读一次（仍是纯本地文件读取）
        val fallback = if (ch.isVip) api.methodCommon else api.methodVip
        return if (fallback != null && fallback != primary) {
            invokeLocalReader(fallback, bookId, chapterItem, api)
        } else null
    }

    private fun invokeLocalReader(
        method: Method,
        bookId: Long,
        chapterItem: Any,
        api: ReaderApi
    ): Any? {
        val contentItem = runCatching { method.invoke(null, bookId, chapterItem) }.getOrNull() ?: return null
        val errorCode = runCatching { api.getErrorCode.invoke(contentItem) as? Int }.getOrNull() ?: 0
        if (errorCode != 0) return null
        val content = runCatching { api.getChapterContent.invoke(contentItem) as? String }.getOrNull()
        return if (!content.isNullOrBlank()) contentItem else null
    }

    private fun restoreText(api: ReaderApi, text: String, bookId: Long, chapterId: Long): String {
        if (text.isEmpty()) return text
        val restored = runCatching {
            api.restoreShufflingText.invoke(api.fockInstance, text, bookId, chapterId) as? String
        }.getOrNull()
        return if (restored.isNullOrEmpty()) text else restored
    }

    private fun cleanBody(api: ReaderApi, rawText: String, bookId: Long, chapter: LocalChapter): String {
        // 优先复用宿主私有静态清洗方法 D0（处理 document.write、防盗链接与首行缩进），再做字序还原
        var text = rawText
        val cleaner = api.cleanContent
        if (cleaner != null) {
            val cleanedArr = runCatching { cleaner.invoke(null, rawText) as? Array<*> }.getOrNull()
            val first = cleanedArr?.firstOrNull() as? String
            if (!first.isNullOrEmpty()) text = first
        } else {
            text = text.replace("<div style=\"display:none\">www.cmfu.com发布</div>", "")
                .replace("<a href=https://www.qidian.com>", "")
                .replace("</a>", "")
        }

        text = restoreText(api, text, bookId, chapter.id)
        ShelfCopyrightText.format(chapter.name, text)?.let { return it }
        text = text.replace("\r\n", "\n").replace('\r', '\n')
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")

        val out = ArrayList<String>()
        for (line in text.split('\n')) {
            val hasPua = line.any { it in '\uE000'..'\uF8FF' }
            val stripped = line.replace(Regex("[\\uE000-\\uF8FF]"), "").trim()
            if (hasPua && stripped.isEmpty()) {
                if (out.lastOrNull() != "　　[插图]") out.add("　　[插图]")
                continue
            }
            if (stripped.isEmpty()) continue
            val cleanLine = line.replace(Regex("[\\uE000-\\uF8FF]"), "[图]").trim()
            if (cleanLine.isNotEmpty()) out.add("　　$cleanLine")
        }
        return out.joinToString("\n\n")
    }

    // ---------------------------------------------------------------------
    // 存储写入与工具方法
    // ---------------------------------------------------------------------

    private fun writeTxtToDownloads(context: Context, stem: String, content: String): String {
        val displayName = "$stem.txt"
        val appCtx = context.applicationContext ?: context
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = appCtx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/QDReader")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val uri = requireNotNull(resolver.insert(collection, values)) { "insert MediaStore null" }
            try {
                val rawOut = requireNotNull(resolver.openOutputStream(uri, "w"))
                rawOut.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null, null
                )
            } catch (error: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }
            return "Download/QDReader/$displayName"
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "QDReader"
            )
            check(dir.isDirectory || dir.mkdirs()) { "mkdir failed" }
            var target = File(dir, displayName)
            if (target.exists()) {
                val ts = SimpleDateFormat("HHmmss", Locale.US).format(Date())
                target = File(dir, "${stem}_$ts.txt")
            }
            target.writeText(content, Charsets.UTF_8)
            return target.absolutePath
        }
    }

    private fun sanitizeFileName(raw: String, bookId: Long): String {
        val cleaned = raw.replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("\\s+"), " ").trim()
            .trim('.')
            .take(60)
            .ifBlank { "book_$bookId" }
        return cleaned
    }

    private fun readLongField(target: Any, name: String): Long {
        return runCatching { XposedHelpers.getLongField(target, name) }.getOrDefault(0L)
    }

    private fun readIntField(target: Any, name: String): Int {
        return runCatching { XposedHelpers.getIntField(target, name) }.getOrDefault(0)
    }

    private fun readStrField(target: Any, name: String): String? {
        return runCatching { XposedHelpers.getObjectField(target, name) as? String }.getOrNull()
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private fun toastContextFallback(message: String) {
        val ctx = appContext ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
    }

    private fun showMessage(context: Context, title: String, message: String) {
        val activity = context as? Activity ?: lastActivity
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            toastContextFallback("$title：$message")
            return
        }
        val ui = ShelfExportDialog(activity)
        if (message.contains('\n')) {
            val scroll = object : ScrollView(activity) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val limit = resources.displayMetrics.heightPixels * 2 / 5
                    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
                }
            }
            scroll.addView(ui.label(message.trim()).apply { setPadding(ui.dp(24), 0, ui.dp(24), ui.dp(20)) })
            ui.show(title, content = scroll)
        } else {
            ui.show(title, message)
        }
    }
}
