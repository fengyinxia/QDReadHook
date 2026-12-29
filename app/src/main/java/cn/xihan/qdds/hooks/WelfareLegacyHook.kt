package cn.xihan.qdds.hooks

import android.os.Handler
import android.os.Looper
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap

/**
 * 福利中心页面内回退 jssdk.versionCode 到 428（1706），让普通激励任务走旧的 showRewardVideo 链路。
 * 只改当前文档的 versionCode，不改 UA、clientVersion、isSupport 等能力表；多段广告不在此范围。
 */
internal object WelfareLegacyHook {
    private const val FEATURE = "福利页版本回退"
    private const val MIN_TARGET_VERSION_CODE = 1917
    private val lastReadbacks = Collections.synchronizedMap(WeakHashMap<Any, String>())

    // Kotlin raw string 中原样保留 \/ 供 JS 正则使用，JS 结尾 $ 锚点用 ${'$'} 转义；返回值仅用于回读校验。
    private const val SCRIPT = """
(function () {
  var href = location.href || '';
  var isWelfare = /\/new\/welfareCenter(?:[\/?#]|${'$'})/i.test(href)
      || document.title === '福利中心';
  var s = window.jssdk;
  if (!isWelfare) return 'other:' + (s && s.versionCode ? String(s.versionCode) : 'none');
  if (!s || !s.versionCode) return 'welfare:no-jssdk';
  if (String(s.versionCode) === '1706') return 'welfare:already-1706';

  var before = String(s.versionCode);
  try {
    s.versionCode = '1706';
    if (String(s.versionCode) !== '1706') {
      Object.defineProperty(s, 'versionCode', {
        configurable: true,
        get: function () { return '1706'; }
      });
    }
  } catch (e) {}
  return 'welfare:' + before + '->' + String(s.versionCode)
      + ',cv=' + String(s.clientVersion) + ',sup=' + String(s.isSupport);
})();
"""

    fun install(scope: OptionHookScope) {
        HookSupport.attempt(FEATURE) {
            val versionCode = runCatching {
                scope.context.packageManager.getPackageInfo(scope.context.packageName, 0).versionCode
            }.getOrDefault(-1)
            if (versionCode < MIN_TARGET_VERSION_CODE) {
                HookSupport.log(FEATURE, "宿主版本=$versionCode 无需回退，跳过")
                return@attempt
            }
            // remove_x5_browser 实验会改用 QDBrowserProxyFragment（不继承 QDBrowserFragment），两者都要覆盖。
            installOnFragment(scope, "com.qidian.QDReader.ui.fragment.QDBrowserFragment")
            installOnFragment(scope, "com.qidian.QDReader.ui.fragment.QDBrowserProxyFragment")
        }
    }

    private fun installOnFragment(scope: OptionHookScope, className: String) {
        val methods: List<Method> = scope.clazz(className)?.declaredMethods?.filter {
            it.name == "onPageFinished" && it.parameterTypes.contentEquals(arrayOf(String::class.java))
        }.orEmpty()
        if (methods.isEmpty()) {
            HookSupport.log(FEATURE, "未定位到 $className.onPageFinished(String)")
            return
        }
        // 不在 Kotlin 侧按 URL 粗筛，避免漏掉服务端下发的非固定入口；脚本内部自行判断路由或标题，幂等执行。
        scope.after(FEATURE, methods) action@{ param ->
            val webView = OptionHookScope.field(param.thisObject, "webView") ?: return@action
            val runnable = Runnable { HookSupport.attempt(FEATURE) { evaluate(webView) } }
            if (Looper.myLooper() == Looper.getMainLooper()) runnable.run()
            else Handler(Looper.getMainLooper()).post(runnable)
        }
    }

    private fun evaluate(webView: Any) {
        // CustomWebView（X5）上是 evaluateJavascript(String, ValueCallback)；
        // ProxyFragment 的 proxy/b 接口上是 cihai(String, Le8/b)。
        val publicMethods = webView.javaClass.methods
        val method = publicMethods.firstOrNull {
            it.name == "evaluateJavascript" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == String::class.java
        } ?: publicMethods.firstOrNull {
            it.name == "cihai" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == String::class.java
        }
        if (method == null) {
            HookSupport.log(FEATURE, "未找到 JS 执行方法：${webView.javaClass.name}")
            return
        }
        val callbackType = method.parameterTypes[1]
        val callback: Any? = if (callbackType.isInterface) {
            Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { proxy, cbMethod, cbArgs ->
                when (cbMethod.name) {
                    "onReceiveValue", "search" -> {
                        // 脚本只返回固定的版本回读状态串，不含 URL、页面内容或账号数据。
                        // 一次加载可能多次触发 onPageFinished，按 WebView 去重，仅记录状态变化。
                        val status = cbArgs?.firstOrNull()?.toString().orEmpty()
                        if (lastReadbacks.put(webView, status) != status) {
                            HookSupport.log(FEATURE, "versionCode 回读=$status")
                        }
                        null
                    }
                    "toString" -> proxy.javaClass.name
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> cbArgs?.firstOrNull() === proxy
                    else -> null
                }
            }
        } else null
        method.invoke(webView, *arrayOf<Any?>(SCRIPT, callback))
    }
}
