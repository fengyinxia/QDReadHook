package cn.xihan.qdds.hooks

import android.content.Context
import android.os.Bundle
import cn.xihan.qdds.MeTabOptions
import java.util.concurrent.Executors

/** 目录由 Provider 累加。每个进程只发送新增标识，失败后允许再次发现。 */
internal class CatalogReporter(
    private val context: Context,
    private val method: String,
    known: Set<String> = emptySet()
) {
    private val reported = known.toMutableSet()

    @Synchronized
    fun report(items: Set<String>) {
        val fresh = arrayListOf<String>()
        for (item in items) {
            if (reported.size >= MeTabOptions.MAX_ITEMS) break
            if (item !in reported && MeTabOptions.validName(item)) {
                reported.add(item)
                fresh.add(item)
            }
        }
        if (fresh.isEmpty()) return
        executor.execute {
            val success = HookSupport.attempt(method) {
                val extras = Bundle().apply { putStringArrayList(MeTabOptions.ITEMS_KEY, fresh) }
                val result = context.contentResolver.call(MeTabOptions.catalogUri, method, null, extras)
                check(result?.getBoolean("ok") == true)
            }
            if (!success) synchronized(this) { reported.removeAll(fresh.toSet()) }
        }
    }

    private companion object {
        val executor = Executors.newSingleThreadExecutor { action ->
            Thread(action, "QD-Catalog").apply { isDaemon = true }
        }
    }
}
