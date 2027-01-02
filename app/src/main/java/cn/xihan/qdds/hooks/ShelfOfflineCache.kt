package cn.xihan.qdds.hooks

import android.app.Activity
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import cn.xihan.qdds.hooks.ShelfExportHook.ShelfBook
import java.util.concurrent.Executor

/**
 * 导出流程中的单书缓存：仅调度起点官方书架下载任务补齐缺失章节，章节权限、下载都由起点管理。
 * 回调均在主线程执行。
 */
internal class ShelfOfflineCache private constructor(
    private val activity: Activity,
    private val uid: Long,
    private val wifiOnly: Boolean,
    private val worker: Executor,
    private val sameAccount: () -> Boolean,
    private val onProgress: (text: String, percent: Int) -> Unit,
    private val onFinished: (added: Int, error: String?) -> Unit
) {
    companion object {
        private const val TAG = "书架缓存"
        private const val TIMEOUT_MS = 5 * 60_000L

        fun versionSupported(activity: Activity): Boolean = runCatching {
            @Suppress("DEPRECATION")
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionCode == 2046
        }.getOrDefault(false)

        fun create(
            activity: Activity, uid: Long, wifiOnly: Boolean, worker: Executor,
            sameAccount: () -> Boolean,
            onProgress: (text: String, percent: Int) -> Unit,
            onFinished: (added: Int, error: String?) -> Unit
        ): ShelfOfflineCache = ShelfOfflineCache(
            activity, uid, wifiOnly, worker, sameAccount, onProgress, onFinished
        )
    }

    private val host = runCatching { ShelfDownloads(activity.classLoader) }.getOrNull()
    private val main = Handler(Looper.getMainLooper())
    private var activeId = 0L
    private var before = emptySet<Long>()
    private var watchBatchOnly = false
    private var ended = false
    private var deadline = 0L
    private var lastPercent = -2

    fun start(book: ShelfBook) {
        if (ended) return
        val api = host ?: return done(0, "当前版本的书架下载不可用")
        if (!sameAccount()) return done(0, "账号已切换，已停止缓存")
        if (!networkReady()) return
        onProgress("检查缓存状态…", -1)
        scan(api, book.bookId) { ids ->
            if (ended) return@scan
            if (!sameAccount()) return@scan done(0, "账号已切换，已停止缓存")
            runCatching {
                if (!api.supports(book.bookId)) return@scan done(0, "该书类型暂不支持自动缓存")
                before = ids
                activeId = book.bookId
                lastPercent = -2
                deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
                when {
                    api.pending(activeId) -> {
                        // 已在老下载队列中：k() 对非 0 状态任务本就会忽略，直接跟随其进度
                        watchBatchOnly = false
                        onProgress("排队中…", 0)
                        poll()
                    }
                    api.batchDownloading(activeId) -> {
                        // 已在 QDBookBatchDownloadManager 中下载：老任务 a 此时会跳过启动且不回调结束，
                        // 这里直接跟随 QDBatchDownloadStateManager，避免老队列空等超时。
                        watchBatchOnly = true
                        onProgress("跟随起点已有下载…", -1)
                        poll()
                    }
                    else -> {
                        if (api.busy()) return@scan done(0, "起点已有下载任务，请稍后再试")
                        watchBatchOnly = false
                        api.enqueue(activeId, wifiOnly)
                        poll()
                    }
                }
            }.onFailure {
                HookSupport.log(TAG, "提交下载任务失败：$it")
                done(0, "提交下载任务失败")
            }
        }
    }

    /** 停止等待；已交给起点的下载仍会由起点继续。 */
    fun cancel() {
        ended = true
        main.removeCallbacksAndMessages(null)
    }

    private fun networkReady(): Boolean {
        val network = activity.getSystemService(ConnectivityManager::class.java)
        val caps = network?.getNetworkCapabilities(network.activeNetwork)
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            done(0, "网络不可用")
            return false
        }
        if (wifiOnly && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            done(0, "请连接 Wi-Fi 后再缓存")
            return false
        }
        return true
    }

    private fun poll() {
        main.postDelayed({ check() }, 750L)
    }

    private fun check() {
        if (ended) return
        runCatching {
            if (activity.isDestroyed || activity.isFinishing) return done(0, "页面已关闭")
            if (!sameAccount()) return done(0, "账号已切换，已停止缓存")
            val api = host ?: return done(0, "当前版本的书架下载不可用")
            val id = activeId
            if (id == 0L) return
            val running = if (watchBatchOnly) api.batchDownloading(id) || api.pending(id) else api.pending(id)
            if (running) {
                val raw = if (watchBatchOnly) api.batchProgress(id) else api.progress(id)
                val value = raw.coerceIn(0, 100)
                if (value != lastPercent) {
                    lastPercent = value
                    deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
                }
                if (SystemClock.elapsedRealtime() > deadline) {
                    return done(0, "下载进度长时间未更新，请查看起点书架")
                }
                onProgress(if (value > 0) "缓存中 $value%" else "排队中…", value)
                poll()
                return
            }
            activeId = 0L
            scan(api, id) { after ->
                if (ended) return@scan
                done(after.count { it !in before }, null)
            }
        }.onFailure {
            HookSupport.log(TAG, "书架下载异常：$it")
            done(0, "未能确认下载状态")
        }
    }

    private fun scan(api: ShelfDownloads, id: Long, onResult: (Set<Long>) -> Unit) {
        worker.execute {
            val result = runCatching { api.cachedIds(id, uid) }
            main.post {
                if (ended) return@post
                result.fold(
                    onSuccess = { onResult(it) },
                    onFailure = {
                        HookSupport.log(TAG, "读取缓存列表失败：${it.javaClass.simpleName}")
                        done(0, "读取缓存列表失败")
                    }
                )
            }
        }
    }

    private fun done(added: Int, error: String?) {
        if (ended) return
        ended = true
        main.removeCallbacksAndMessages(null)
        onFinished(added, error)
    }
}

/** 7.9.490 书架管理的普通文字书下载队列。整本付费、EPUB 不走此入口。 */
private class ShelfDownloads(loader: ClassLoader) {
    private val managerType = loader.loadClass("com.qidian.QDReader.component.bll.manager.QDBookDownloadManager")
    private val manager = managerType.getMethod("o").invoke(null)
    private val enqueue = managerType.getMethod("k", LongArray::class.java, Boolean::class.java, Boolean::class.java)
    private val busy = managerType.getMethod("r")
    private val pending = managerType.getMethod("t", Long::class.java)
    private val progress = managerType.getMethod("p", Long::class.java)
    private val shelfType = loader.loadClass("com.qidian.QDReader.component.bll.manager.j1")
    private val shelf = shelfType.getMethod("q0").invoke(null)
    private val lookup = shelfType.getMethod("h0", Long::class.java)
    private val bookType = lookup.returnType.getMethod("getBookType")
    private val epub = lookup.returnType.getMethod("isEpubBook")
    private val whole = lookup.returnType.getMethod("isWholeSale")
    private val special = lookup.returnType.getMethod("isJingPai")
    private val cacheType = loader.loadClass("com.qidian.common.lib.util.k0")
    private val cache = cacheType.getField("search").get(null)
    private val chapterIds = cacheType.getMethod("cihai", Long::class.java, Long::class.java)
    private val batchStateType = loader.loadClass(
        "com.qidian.QDReader.component.bll.manager.download.QDBatchDownloadStateManager"
    )
    private val batchState = batchStateType.getField("INSTANCE").get(null)
    private val batchDownloadingMethod = batchStateType.getMethod("isDownloading", Long::class.java)
    private val batchProgressMethod = batchStateType.getMethod("getCurrentProgress", Long::class.java)

    fun supports(id: Long): Boolean {
        val book = lookup.invoke(shelf, id) ?: return false
        return bookType.invoke(book) == 1 && epub.invoke(book) == false &&
            !(special.invoke(book) == true && whole.invoke(book) == true)
    }

    fun busy() = busy.invoke(manager) as Boolean
    fun pending(id: Long) = pending.invoke(manager, id) as Boolean
    fun progress(id: Long) = progress.invoke(manager, id) as Int
    fun batchDownloading(id: Long) = batchDownloadingMethod.invoke(batchState, id) as Boolean
    fun batchProgress(id: Long) = batchProgressMethod.invoke(batchState, id) as Int

    fun enqueue(id: Long, wifiOnly: Boolean) {
        enqueue.invoke(manager, longArrayOf(id), false, !wifiOnly)
    }

    fun cachedIds(id: Long, uid: Long): Set<Long> {
        val ids = chapterIds.invoke(cache, id, uid) as List<*>
        return ids.filterIsInstance<Long>().filterTo(mutableSetOf()) { it > 0 && it != id }
    }
}
