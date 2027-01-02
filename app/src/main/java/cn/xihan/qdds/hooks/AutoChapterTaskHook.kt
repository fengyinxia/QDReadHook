package cn.xihan.qdds.hooks

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.widget.Toast
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import java.util.Random
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal object AutoChapterTaskHook {
    const val OPTION_KEY = "isEnableAutoChapterTask"
    const val FRAGMENT_OPTION_KEY = "isEnableFragmentExchange"

    private const val TAG = "章节卡激励自动任务"
    private const val HOME_CLS = "com.qidian.QDReader.ui.activity.MainGroupActivity"
    private const val HOST = "https://druidv6.if.qidian.com"
    private const val URL_MAIN = HOST + "/argus/api/v2/video/adv/mainPage"
    private const val URL_FINISH = HOST + "/argus/api/v1/video/adv/finishWatch"
    private const val URL_EXCHANGE_PAGE = HOST + "/argus/api/v3/checkin/checkinexchangepage"
    private const val URL_EXCHANGE_GOODS = HOST + "/argus/api/v3/checkin/exchangegoods"
    private const val STORE = "qd_chapter_task_auto"
    private const val VIDEO_TYPE = 3
    private const val COOLDOWN_MS = 30 * 60 * 1000L
    private const val MAX_PLANNED_PER_TASK = 30
    private const val MAX_RUN_DURATION_MS = 8 * 60 * 1000L
    private const val MAX_QUEUED_REPORTS = 20

    private val handler = Handler(Looper.getMainLooper())
    private val pool: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "QD-ChapterTask").apply { isDaemon = true } }
    }
    private val bindPool: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "QD-ChapterTask-Bind").apply { isDaemon = true } }
    }
    private val running = AtomicBoolean(false)
    private val random = Random()
    private val reflectLock = Any()

    // 仅在主线程绑定本次主界面访问。离开后，之前的异步回调不能再为新页面指定账号。
    private class HomeVisit {
        var reportKey: String? = null
    }
    private var homeVisit: HomeVisit? = null

    // 主线程写入、工作线程读取：离开主界面即置 true，取消尚未发出的请求。
    @Volatile private var cancelRequested = false
    private var pending = false
    private val scheduleRunnable = Runnable { onScheduleFired() }
    @Volatile private var lastActivity: Activity? = null
    private var activeDialog: Dialog? = null
    private var appContext: Context? = null
    private var hostLoader: ClassLoader? = null
    private var adTaskEnabled = true
    private var fragmentExchangeEnabled = false
    @Volatile private var reflectReady = false

    private var fockInstance: Any? = null
    private var mAddSign: Method? = null
    private var mNibKey: Method? = null
    private var mNibGen: Method? = null

    private var cReqBuilder: Constructor<*>? = null
    private var cFormBuilder: Constructor<*>? = null
    private var mReqUrl: Method? = null
    private var mReqPost: Method? = null
    private var mReqBuild: Method? = null
    private var mReqNewBuilder: Method? = null
    private var mReqGetHeader: Method? = null
    private var mReqHeader: Method? = null
    private var mFormAdd: Method? = null
    private var mFormBuild: Method? = null

    private var okHttpClient: Any? = null
    private var mClientNewCall: Method? = null
    private var mCallExecute: Method? = null
    private var mRespCode: Method? = null
    private var mRespBody: Method? = null
    private var mBodyString: Method? = null
    private var mRespClose: Method? = null

    fun install(scope: OptionHookScope) {
        val app = scope.context.applicationContext as Application
        appContext = app
        hostLoader = scope.loader
        adTaskEnabled = scope.enabled(OPTION_KEY)
        fragmentExchangeEnabled = scope.enabled(FRAGMENT_OPTION_KEY)
        // 反射定位、FockUtil 类加载与 OkHttpClient 构建推迟到后台首次执行，避免拖慢启动主线程。
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                lastActivity = activity
                if (activity.javaClass.name == HOME_CLS) {
                    val visit = HomeVisit()
                    homeVisit = visit
                    bindReportKeyAsync(visit)
                    schedule()
                }
            }

            override fun onActivityPaused(activity: Activity) {
                if (lastActivity === activity) {
                    lastActivity = null
                    homeVisit = null
                }
                dismissReport(activity)
                if (activity.javaClass.name == HOME_CLS) {
                    cancelRequested = true
                    cancelPending()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                dismissReport(activity)
            }
        })
        HookSupport.log(TAG, "已启用：广告任务=$adTaskEnabled，碎片兑换=$fragmentExchangeEnabled（进入主界面后自动执行）")
    }

    private fun ensureReflect(loader: ClassLoader): Boolean {
        if (reflectReady) return true
        synchronized(reflectLock) {
            if (reflectReady) return true
            val ok = initReflect(loader)
            reflectReady = ok
            return ok
        }
    }

    private fun initReflect(loader: ClassLoader): Boolean {
        return try {
            val fockCls = XposedHelpers.findClassIfExists(
                "com.qidian.QDReader.component.util.FockUtil", loader
            ) ?: return false
            val inst = fockCls.getField("INSTANCE").get(null) ?: return false
            val reqCls = Class.forName("okhttp3.Request", false, loader)
            val bodyCls = Class.forName("okhttp3.RequestBody", false, loader)
            val builderCls = Class.forName("okhttp3.Request\$Builder", false, loader)
            val formCls = Class.forName("okhttp3.FormBody\$Builder", false, loader)
            val clientCls = Class.forName("okhttp3.OkHttpClient", false, loader)
            val callCls = Class.forName("okhttp3.Call", false, loader)
            val respCls = Class.forName("okhttp3.Response", false, loader)
            val respBodyCls = Class.forName("okhttp3.ResponseBody", false, loader)

            // 独立客户端避免宿主拦截器重复签名/写 Cookie，或鉴权异常时弹宿主的踢下线弹窗。
            okHttpClient = clientCls.getConstructor().newInstance()
            mClientNewCall = clientCls.getMethod("newCall", reqCls)
            mCallExecute = callCls.getMethod("execute")
            mRespCode = respCls.getMethod("code")
            mRespBody = respCls.getMethod("body")
            mBodyString = respBodyCls.getMethod("string")
            mRespClose = respCls.getMethod("close")

            fockInstance = inst
            mAddSign = fockCls.getMethod("addRetrofitH", reqCls).apply { isAccessible = true }
            mNibKey = fockCls.getMethod("getNibKey").apply { isAccessible = true }

            var nibFound: Method? = null
            val names = listOf("com.yuewen.nib.search", "fj.search")
            for (name in names) {
                val cls = XposedHelpers.findClassIfExists(name, loader) ?: continue
                val candidates = cls.declaredMethods.filter { method ->
                    Modifier.isStatic(method.modifiers) &&
                        method.parameterTypes.size == 1 &&
                        Context::class.java.isAssignableFrom(method.parameterTypes[0]) &&
                        method.returnType == String::class.java
                }
                val m = candidates.firstOrNull { it.name == "cihai" } ?: candidates.singleOrNull()
                if (m != null) {
                    m.isAccessible = true
                    nibFound = m
                    break
                }
            }
            if (nibFound == null) return false
            mNibGen = nibFound

            cReqBuilder = builderCls.getDeclaredConstructor()
            cFormBuilder = formCls.getDeclaredConstructor()
            mReqUrl = builderCls.getMethod("url", String::class.java)
            mReqPost = builderCls.getMethod("post", bodyCls)
            mReqBuild = builderCls.getMethod("build")
            mReqNewBuilder = reqCls.getMethod("newBuilder")
            mReqGetHeader = reqCls.getMethod("header", String::class.java)
            mReqHeader = builderCls.getMethod("header", String::class.java, String::class.java)
            mFormAdd = formCls.getMethod("add", String::class.java, String::class.java)
            mFormBuild = formCls.getMethod("build")
            true
        } catch (t: Throwable) {
            logError("反射初始化异常", t)
            false
        }
    }

    private fun schedule() {
        if (running.get() || pending) return
        if (appContext == null) return
        pending = true
        handler.postDelayed(scheduleRunnable, 2000L)
    }

    private fun cancelPending() {
        if (!pending) return
        handler.removeCallbacks(scheduleRunnable)
        pending = false
    }

    private fun onScheduleFired() {
        pending = false
        val ctx = appContext ?: return
        // 延迟期间用户已离开主界面则不启动，避免与福利中心手动领取或阅读冲突。
        if (lastActivity?.javaClass?.name != HOME_CLS) return
        if (homeVisit == null) return
        if (!running.compareAndSet(false, true)) return
        // 与上方页面检查同在主线程执行，不会被 onActivityPaused 的取消穿插覆盖。
        cancelRequested = false
        pool.submit {
            try {
                val loader = hostLoader ?: ctx.classLoader
                if (!ensureReflect(loader)) {
                    HookSupport.log(TAG, "宿主签名或 nib 组件定位失败，本次跳过")
                } else if (!cancelRequested) {
                    val session = readSession(ctx)
                    if (session != null && !cancelRequested) {
                        if (adTaskEnabled && isAdTaskEligible(ctx, session.guid) && !cancelRequested) {
                            notifyTaskStart(ctx)
                            runAll(ctx, session)
                        }
                        if (fragmentExchangeEnabled && !cancelRequested) {
                            runFragmentExchange(ctx, session)
                        }
                    }
                }
            } catch (t: Throwable) {
                logError("执行异常终止", t)
            } finally {
                running.set(false)
            }
        }
    }

    private fun logError(message: String, t: Throwable) {
        HookSupport.log(TAG, "$message：${t.javaClass.simpleName}")
    }

    /** 轻量开始提示：仅通过资格检查、真正开始执行时弹一次，离开主界面后不再补弹。 */
    private fun notifyTaskStart(context: Context) {
        HookSupport.log(TAG, "开始执行自动任务")
        handler.post {
            if (cancelRequested || lastActivity?.javaClass?.name != HOME_CLS) return@post
            runCatching {
                Toast.makeText(context.applicationContext, "开始自动完成章节卡任务…", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun store(context: Context) =
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    private fun today(): String =
        SimpleDateFormat("yyyyMMdd", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
            .format(Date())

    private fun readCookie(): Map<String, String>? {
        return try {
            val cm = CookieManager.getInstance()
            val urls = listOf(
                "https://druidv6.if.qidian.com",
                "https://h5.if.qidian.com/new/welfareCenter",
                "https://h5.if.qidian.com",
                "https://www.qidian.com"
            )
            for (u in urls) {
                val raw = cm.getCookie(u) ?: continue
                val cookies = LinkedHashMap<String, String>()
                for (part in raw.split(';')) {
                    val kv = part.trim().split('=', limit = 2)
                    if (kv.size == 2 && kv[0].isNotEmpty()) {
                        cookies[kv[0]] = kv[1]
                    }
                }
                if (!cookies["ywguid"].isNullOrEmpty() && !cookies["ywkey"].isNullOrEmpty()) {
                    return cookies
                }
            }
            null
        } catch (t: Throwable) {
            logError("读取登录态异常", t)
            null
        }
    }

    /** 服务端 IsFinished / IsReceived 是 0/1 整数（个别接口为布尔），不能直接 optBoolean。 */
    private fun flag(obj: JSONObject?, key: String): Boolean {
        val v = obj?.opt(key) ?: return false
        return when (v) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v == "1" || v.equals("true", ignoreCase = true)
            else -> false
        }
    }

    private fun taskId(obj: JSONObject): String? {
        if (obj.isNull("TaskId")) return null
        return when (val raw = obj.opt("TaskId")) {
            is String -> raw.trim().takeIf { it.isNotEmpty() && it != "null" }
            is Number -> raw.toString()
            else -> null
        }
    }

    private class LoginSession(val guid: String, val cookieHeader: String)

    /** 会话与任务执行共用同一份 Cookie 和 guid，避免检查后再次读取造成账号归属不一致。 */
    private fun readSession(context: Context): LoginSession? {
        if (cancelRequested) return null
        val sp = store(context)
        // 旧版报告没有归属标记，不能交给当前账号展示。
        if (sp.contains("report")) sp.edit().remove("report").apply()
        val cookie = readCookie() ?: return null
        val guid = cookie["ywguid"] ?: return null
        val ywkey = cookie["ywkey"] ?: return null
        return LoginSession(guid, "ywguid=$guid; ywkey=$ywkey")
    }

    private fun isAdTaskEligible(context: Context, guid: String): Boolean {
        val sp = store(context)
        val day = today()
        if (sp.getString("done_" + guid, "") == day) return false
        if (sp.getString("risk_" + guid, "") == day) return false
        val lastTs = sp.getLong("last_ts_" + guid, 0L)
        return System.currentTimeMillis() - lastTs >= COOLDOWN_MS
    }

    /** 页面离开或当前登录账号已变化/退出时，不再继续发出任何有副作用的请求。 */
    private fun accountOrPageInvalid(session: LoginSession): Boolean {
        if (cancelRequested) return true
        val currentGuid = readCookie()?.get("ywguid")
        if (currentGuid != session.guid) {
            cancelRequested = true
            return true
        }
        // 读取 Cookie 期间可能收到离开回调，返回后再确认一次取消标记。
        return cancelRequested
    }

    private class Outcome {
        var claimedRuns = 0
        val rewards = LinkedHashMap<String, Int>()
        var cardPoints = 0L
        var cardCount = 0L
        var completed = false
        var reason = ""
        var hitRisk = false
        var cancelled = false
        /** 已领取/已处理的任务是否都拿到了完成确认（IsReceived 或任务已结束移除）。 */
        var allConfirmed = true
        /** 仅网络/HTTP 等瞬时失败保持 true，允许 30 分钟冷却后再试。 */
        var retryable = false
        /** 风控或业务异常停止时为 true，即使没有领到奖励也弹窗告知原因。 */
        var notifyReason = false
    }

    private class LoadResult(
        val data: JSONObject?,
        val retryable: Boolean,
        val reason: String,
        val cancelled: Boolean = false
    )

    private fun runAll(context: Context, session: LoginSession) {
        val guid = session.guid
        val cookieHeader = session.cookieHeader
        val day = today()
        val sp = store(context)
        sp.edit().putLong("last_ts_" + guid, System.currentTimeMillis()).apply()
        val outcome = Outcome()
        var lastFinishAt = 0L
        var lastHadReward = false
        val deadlineAt = SystemClock.elapsedRealtime() + MAX_RUN_DURATION_MS

        fun outOfBudget(): Boolean =
            cancelRequested || today() != day || SystemClock.elapsedRealtime() >= deadlineAt

        fun markStoppedEarly(message: String) {
            // 提前取消不写 done_，依靠 30 分钟冷却后再试，也不弹错误原因打扰用户。
            outcome.cancelled = true
            outcome.retryable = true
            outcome.notifyReason = false
            if (outcome.reason.isEmpty()) outcome.reason = message
        }

        fun applyLoadFailure(res: LoadResult, retryableMessage: String? = null) {
            if (res.cancelled) {
                markStoppedEarly(res.reason)
            } else {
                outcome.reason = if (res.retryable && retryableMessage != null) retryableMessage else res.reason
                outcome.retryable = res.retryable
                outcome.notifyReason = false
            }
        }

        fun loadMain(): LoadResult {
            if (outOfBudget() || accountOrPageInvalid(session)) {
                return LoadResult(null, true, "本次自动任务已取消或超时", cancelled = true)
            }
            val res = httpCall(context, cookieHeader, URL_MAIN, emptyList(), false)
                ?: return LoadResult(null, true, "网络异常，拉取福利进度失败")
            if (res.first != 200) {
                // 401/403/429 多半是鉴权失效或限频风控，当日不再自动重试，避免每半小时持续撞击。
                val httpRetryable = res.first != 401 && res.first != 403 && res.first != 429
                return LoadResult(null, httpRetryable, "接口请求异常(HTTP ${res.first})")
            }
            val json = runCatching { JSONObject(res.second) }.getOrNull()
                ?: return LoadResult(null, true, "响应格式异常，拉取福利进度失败")
            val result = json.optInt("Result", Int.MIN_VALUE)
            if (result != 0) {
                // 业务拒绝（而非网络瞬时失败）记当日停止，避免每 30 分钟重撞；静默处理不弹窗。
                HookSupport.log(TAG, "mainPage 业务返回异常：Result=$result")
                return LoadResult(null, false, "服务端返回异常($result)，今日已暂停自动领取")
            }
            val data = json.optJSONObject("Data")
                ?: return LoadResult(null, false, "服务端任务数据缺失，今日已暂停自动领取")
            val gridModule = data.optJSONObject("DailyBenefitModule")
            val videoModule = data.optJSONObject("VideoRewardTab")
            val validModules = (gridModule == null || gridModule.optJSONArray("TaskList") != null) &&
                (videoModule == null || videoModule.optJSONArray("TaskList") != null)
            // 每次拉取统一校验结构：模块缺失或 TaskList 非数组视为状态未知，不能按“无任务/已消失”处理。
            if ((gridModule == null && videoModule == null) || !validModules) {
                HookSupport.log(TAG, "mainPage 任务模块结构异常")
                return LoadResult(null, true, "任务模块数据异常，本次已暂停")
            }
            return LoadResult(data, false, "")
        }

        fun doFinish(taskId: String, taskType: Int, allowEmpty: Boolean): Boolean {
            if (lastFinishAt > 0L) {
                // 与脱机实测一致，每次 finish 请求间隔 2.0~3.0 秒，降低频控风险；用单调时钟防系统时间回拨。
                val now = SystemClock.elapsedRealtime()
                val wait = (2000L + random.nextInt(1000) - (now - lastFinishAt)).coerceIn(0L, 5000L)
                var remaining = wait
                while (remaining > 0L) {
                    if (cancelRequested) {
                        markStoppedEarly("已离开主界面，本次自动任务已停止")
                        return false
                    }
                    val step = minOf(remaining, 200L)
                    Thread.sleep(step)
                    remaining -= step
                }
            }
            if (outOfBudget() || accountOrPageInvalid(session)) {
                markStoppedEarly(
                    if (SystemClock.elapsedRealtime() >= deadlineAt) "本次执行超时，已自动停止"
                    else "页面或登录状态已变化，本次自动任务已停止"
                )
                return false
            }
            lastFinishAt = SystemClock.elapsedRealtime()
            val params = ArrayList<Pair<String, String>>(2)
            params.add("taskId" to taskId)
            if (taskType == 400) params.add("type" to "1")
            val res = httpCall(context, cookieHeader, URL_FINISH, params, true)
            if (res == null || res.first != 200) {
                val httpRetryable = res == null || (res.first != 401 && res.first != 403 && res.first != 429)
                outcome.reason = when {
                    res == null -> "网络请求失败，本次已暂停"
                    !httpRetryable -> "接口返回拒绝或限频(HTTP ${res.first})，今日已暂停自动领取"
                    else -> "网络请求失败(HTTP ${res.first})，本次已暂停"
                }
                outcome.retryable = httpRetryable
                outcome.notifyReason = false
                return false
            }
            val json = runCatching { JSONObject(res.second) }.getOrNull()
            if (json == null) {
                outcome.reason = "响应格式异常，本次已暂停"
                outcome.retryable = true
                outcome.notifyReason = false
                return false
            }
            val data = json.optJSONObject("Data")
            val risk = data?.optJSONObject("RiskConf")
            if (risk != null && risk.length() > 0) {
                outcome.hitRisk = true
                outcome.retryable = false
                outcome.notifyReason = true
                val banId = risk.optInt("BanId", 0)
                val banMsg = risk.optString("BanMessage", "").trim()
                outcome.reason = when (banId) {
                    1 -> banMsg.ifEmpty { "触发风控限制，已停止" }
                    2 -> "遇到滑块验证，已安全停止"
                    3 -> "遇到短信验证，已安全停止"
                    else -> banMsg.ifEmpty { "触发风控验证(BanId=$banId)，已安全停止" }
                }
                return false
            }
            val result = json.optInt("Result", Int.MIN_VALUE)
            if (result != 0) {
                outcome.reason = "服务端返回异常(" + result + ")，今日已暂停自动领取"
                outcome.retryable = false
                outcome.notifyReason = true
                return false
            }
            val rl = data?.optJSONArray("RewardList")
            val count = rl?.length() ?: 0
            if (count == 0 && !allowEmpty) {
                outcome.reason = "宫格暂无可领奖励，已停止，可在福利中心手动查看"
                outcome.retryable = false
                outcome.notifyReason = true
                return false
            }
            lastHadReward = count > 0
            if (rl != null && count > 0) collectRewards(rl, outcome)
            return true
        }

        val firstLoad = loadMain()
        if (firstLoad.data == null) {
            HookSupport.log(TAG, "拉取福利进度失败：${firstLoad.reason}，retryable=${firstLoad.retryable}")
            applyLoadFailure(firstLoad)
            outcome.completed = false
            finishRun(context, guid, day, outcome)
            return
        }
        var curData: JSONObject = firstLoad.data

        // 1) 激励宫格：同一 TaskId 下多个格子按未完成数领取
        val gridCounts = LinkedHashMap<String, Int>()
        val gridTypes = LinkedHashMap<String, Int>()
        var invalidTaskId = false
        val dmTasks = curData.optJSONObject("DailyBenefitModule")?.optJSONArray("TaskList")
        if (dmTasks != null) {
            for (i in 0 until dmTasks.length()) {
                val t = dmTasks.optJSONObject(i) ?: continue
                if (flag(t, "IsFinished")) continue
                val tid = taskId(t)
                if (tid == null) {
                    invalidTaskId = true
                    break
                }
                gridCounts[tid] = (gridCounts[tid] ?: 0) + 1
                if (!gridTypes.containsKey(tid)) gridTypes[tid] = t.optInt("TaskType", 0)
            }
        }
        if (invalidTaskId) {
            HookSupport.log(TAG, "宫格任务存在无效 TaskId，本次不执行")
            outcome.reason = "任务标识数据异常，本次未执行"
            outcome.retryable = true
            outcome.notifyReason = false
            finishRun(context, guid, day, outcome)
            return
        }
        for ((tid, count) in gridCounts) {
            if (outcome.reason.isNotEmpty()) break
            val type = gridTypes[tid] ?: 0
            for (i in 1..count) {
                if (!doFinish(tid, type, false)) break
            }
        }

        // 2) 额外广告任务（VideoRewardTab 中 TaskType=3）
        if (outcome.reason.isEmpty()) {
            // 第二阶段开始前必须拿到最新状态；刷新失败直接暂停，不再回退用第一阶段前的旧数据。
            val secondLoad = loadMain()
            if (secondLoad.data == null) {
                applyLoadFailure(secondLoad, "进度刷新失败，本次已暂停")
            } else {
                curData = secondLoad.data
                val videoIds = LinkedHashSet<String>()
                val arr = curData.optJSONObject("VideoRewardTab")?.optJSONArray("TaskList")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val t = arr.optJSONObject(i) ?: continue
                        if (t.optInt("TaskType", 0) != VIDEO_TYPE) continue
                        val tid = taskId(t)
                        if (tid == null) {
                            if (!flag(t, "IsReceived")) outcome.allConfirmed = false
                            continue
                        }
                        videoIds.add(tid)
                    }
                }
                for (tid in videoIds) {
                    if (outcome.reason.isNotEmpty()) break
                    if (outOfBudget()) {
                        markStoppedEarly("本次执行超时或已离开，任务暂停")
                        break
                    }
                    // videoIds 非空说明进入二阶段时存在 VideoRewardTab；后续轮次若整个模块消失属于结构异常，不是任务完成。
                    if (curData.optJSONObject("VideoRewardTab") == null) {
                        outcome.reason = "任务模块数据异常，本次已暂停"
                        outcome.retryable = true
                        outcome.notifyReason = false
                        break
                    }
                    // 始终以最新 curData 中的任务状态为准，不再复用初始快照中的旧任务对象。
                    val initial = findTask(curData, tid)
                    if (initial == null || flag(initial, "IsReceived")) continue
                    val total = initial.optInt("Total", 0)
                    val proc = initial.optInt("Process", 0)
                    val planned = (if (flag(initial, "IsFinished")) 1 else maxOf(1, total - proc))
                        .coerceAtMost(MAX_PLANNED_PER_TASK)
                    var finished = false
                    for (s in 1..planned) {
                        if (outcome.reason.isNotEmpty()) break
                        val cur = findTask(curData, tid)
                        if (cur == null || flag(cur, "IsReceived")) {
                            finished = true
                            break
                        }
                        val prevProc = cur.optInt("Process", 0)
                        if (!doFinish(tid, VIDEO_TYPE, true)) break
                        val gotReward = lastHadReward
                        val fresh = loadMain()
                        if (fresh.data == null) {
                            applyLoadFailure(fresh, "进度复查失败，本次已暂停")
                            break
                        }
                        curData = fresh.data
                        if (curData.optJSONObject("VideoRewardTab") == null) {
                            outcome.reason = "任务模块数据异常，本次已暂停"
                            outcome.retryable = true
                            outcome.notifyReason = false
                            break
                        }
                        val nowTask = findTask(curData, tid)
                        if (nowTask == null) {
                            // 有效任务列表内未找到该任务（且模块仍存在），视为任务结束移除，停止对该 ID 的请求。
                            HookSupport.log(TAG, "复查未找到任务，跳过该任务")
                            finished = true
                            break
                        }
                        val nowRecv = flag(nowTask, "IsReceived")
                        if (nowRecv) {
                            finished = true
                            break
                        }
                        val nowProc = nowTask.optInt("Process", 0)
                        if (nowProc == prevProc && !gotReward) {
                            outcome.reason = "任务进度未推进，已停止，可在福利中心手动查看"
                            outcome.retryable = false
                            outcome.notifyReason = true
                            break
                        }
                    }
                    if (!finished && outcome.reason.isEmpty()) {
                        // 循环次数耗尽但任务仍未确认 IsReceived：不当作全部完成，30 分钟冷却后复核。
                        outcome.allConfirmed = false
                    }
                }
            }
        }

        // 最后一次请求期间也可能收到离开/切号/跨天信号，落盘完成记录前统一再确认一次。
        if (!outcome.hitRisk && outcome.reason.isEmpty() &&
            (outOfBudget() || accountOrPageInvalid(session))) {
            markStoppedEarly("本次自动任务已提前停止")
        }
        finishRun(context, guid, day, outcome)
    }

    private fun finishRun(context: Context, guid: String, day: String, outcome: Outcome) {
        outcome.completed = outcome.reason.isEmpty() && !outcome.hitRisk &&
            !outcome.cancelled && outcome.allConfirmed
        if (!outcome.completed && !outcome.hitRisk && outcome.reason.isEmpty()) {
            outcome.retryable = true
        }
        val sp = store(context)
        val editor = sp.edit()
        val currentDay = today()
        if (outcome.hitRisk) {
            // 按风控实际发生日期记录，跨午夜触发的风控也能拦截新一天的重试。
            editor.putString("risk_" + guid, currentDay)
        } else if (!outcome.retryable && !outcome.cancelled && day == currentDay) {
            // 正常跑完或业务异常停止都记当日已处理，避免每半小时重复撞击同一拒绝响应；
            // 纯网络瞬时失败、提前取消或跨天执行不记 done_，依靠 30 分钟冷却或次日重新调度。
            editor.putString("done_" + guid, day)
        }
        editor.apply()
        HookSupport.log(TAG, if (outcome.completed) "任务执行结束" else "任务已暂停")
        if (!outcome.hitRisk && !outcome.notifyReason && outcome.rewards.isEmpty()) return
        val key = reportKey(guid)
        val report = buildReport(outcome)
        handler.post { deliverReport(context, key, report) }
    }

    private fun findTask(data: JSONObject?, taskId: String): JSONObject? {
        if (data == null) return null
        val arr = data.optJSONObject("VideoRewardTab")?.optJSONArray("TaskList") ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (taskId(o) == taskId) return o
        }
        return null
    }

    private val cardPointRegex = Regex("""(\d+)\s*点章节卡""")
    private val cardPointSuffixRegex = Regex("""章节卡.*?(\d+)\s*点""")

    private fun collectRewards(rl: JSONArray, outcome: Outcome) {
        var received = false
        for (i in 0 until rl.length()) {
            val item = rl.optJSONObject(i) ?: continue
            received = true
            var name = optText(item, "Desc")
            if (name.isEmpty()) name = optText(item, "Explain")
            if (name.isEmpty()) name = "福利奖励"
            var times = 1
            val mult = name.lastIndexOfAny(charArrayOf('×', 'x', 'X', '*'))
            if (mult > 0) {
                val num = name.substring(mult + 1).trim().toIntOrNull()
                if (num != null && num in 1..1000) {
                    times = num
                    name = name.substring(0, mult).trim()
                }
            }
            if (name.isEmpty()) name = "福利奖励"
            outcome.rewards[name] = (outcome.rewards[name] ?: 0) + times
            if (name.contains("章节卡")) {
                outcome.cardCount += times.toLong()
                val pts = parseCardPoints(name)
                if (pts > 0) outcome.cardPoints += pts.toLong() * times
            }
        }
        // 同一批返回多项奖励也只算一次，纯进度更新不计入领奖。
        if (received) outcome.claimedRuns++
    }

    private fun parseCardPoints(name: String): Int {
        val m = cardPointRegex.find(name) ?: cardPointSuffixRegex.find(name) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    private fun optText(obj: JSONObject, key: String): String {
        val v = obj.optString(key, "").trim()
        if (v.isNotEmpty() && v != "null") return v
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k.equals(key, ignoreCase = true)) {
                val w = obj.optString(k, "").trim()
                if (w.isNotEmpty() && w != "null") return w
            }
        }
        return ""
    }

    private fun buildReport(outcome: Outcome): JSONObject {
        val obj = JSONObject()
        obj.put("ts", System.currentTimeMillis())
        obj.put("day", today())
        obj.put("completed", outcome.completed)
        obj.put("hitRisk", outcome.hitRisk)
        obj.put("retryable", outcome.retryable)
        obj.put("reason", outcome.reason)
        obj.put("cardPoints", outcome.cardPoints)
        obj.put("cardCount", outcome.cardCount)
        obj.put("claimedRuns", outcome.claimedRuns)
        val arr = JSONArray()
        val sorted = outcome.rewards.entries.sortedByDescending { it.key.contains("章节卡") }
        for ((name, count) in sorted) {
            arr.put(JSONObject().put("name", name).put("count", count))
        }
        obj.put("items", arr)
        return obj
    }

    private fun reportKey(guid: String) = "reports_$guid"

    // 队列的读写和弹窗回调都在主线程执行，未展示的报告按账号保留。
    private fun pendingReports(context: Context, key: String): JSONArray {
        val raw = runCatching { store(context).getString(key, null) }.getOrNull() ?: return JSONArray()
        return runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
    }

    private fun bindReportKeyAsync(visit: HomeVisit) {
        // 单线程有界执行器避免快速切换页面时积压线程；用 visit 身份保证只绑定当前页面。
        bindPool.execute {
            val guid = readCookie()?.get("ywguid")
            val key = guid?.let { reportKey(it) }
            handler.post {
                if (homeVisit === visit) {
                    visit.reportKey = key
                    showSavedReport()
                }
            }
        }
    }

    private fun deliverReport(context: Context, key: String, report: JSONObject) {
        val queue = pendingReports(context, key)
        queue.put(report)
        val start = maxOf(0, queue.length() - MAX_QUEUED_REPORTS)
        val trimmed = JSONArray()
        for (i in start until queue.length()) {
            queue.optJSONObject(i)?.let { trimmed.put(it) }
        }
        store(context).edit().putString(key, trimmed.toString()).apply()
        if (homeVisit?.reportKey == key) showSavedReport()
    }

    private fun dismissReport(activity: Activity) {
        val dialog = activeDialog ?: return
        if (dialog.ownerActivity !== activity) return
        activeDialog = null
        // 程序化 dismiss 不会触发 OnCancelListener，报告保留在队列里下次回主界面再展示。
        dialog.dismiss()
    }

    private fun removeConfirmedHead(activity: Activity, key: String, expectedHead: String) {
        val queue = pendingReports(activity, key)
        val head = queue.optJSONObject(0) ?: return
        if (head.toString() != expectedHead) return
        queue.remove(0)
        val editor = store(activity).edit()
        if (queue.length() == 0) editor.remove(key) else editor.putString(key, queue.toString())
        editor.apply()
    }

    private fun showSavedReport() {
        val key = homeVisit?.reportKey ?: return
        val activity = lastActivity ?: return
        if (activity.javaClass.name != HOME_CLS || activity.isFinishing || activity.isDestroyed) return
        if (activeDialog != null) return
        val queue = pendingReports(activity, key)
        val report = queue.optJSONObject(0) ?: return
        val expectedHead = report.toString()
        try {
            val dialog = ChapterRewardReporter.show(activity, report) {
                removeConfirmedHead(activity, key, expectedHead)
            }
            if (!dialog.isShowing) return
            activeDialog = dialog
            dialog.setOnDismissListener {
                val wasActive = activeDialog === dialog
                if (wasActive) activeDialog = null
                // 用户确认后出队并继续展示下一条；页面暂停/销毁时 homeVisit 已清空，不会继续弹出。
                if (wasActive) showSavedReport()
            }
        } catch (t: Throwable) {
            logError("收获面板弹出失败", t)
        }
    }

    // ---------- 碎片自动兑换最高档章节卡（独立开关） ----------

    private class FragGood(
        val goodsId: Long,
        val goodsName: String,
        val cardCount: Int,
        val goodsScore: Int,
        val status: Int
    )

    private class FragLoad(
        val goods: List<FragGood>?,
        val balance: Int = 0,
        val stopForDay: Boolean = false,
        val detail: String = ""
    )

    /** 以本周周日日期（Asia/Shanghai）作为碎片兑换周期的 key，使周日至周六的同一兑换窗口归到同一周。 */
    private fun weekSundayKey(): String {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = tz }
        val dayStr = fmt.format(Date())
        val cal = Calendar.getInstance(tz).apply {
            clear()
            set(
                dayStr.substring(0, 4).toInt(),
                dayStr.substring(4, 6).toInt() - 1,
                dayStr.substring(6, 8).toInt(),
                12, 0, 0
            )
        }
        // DAY_OF_WEEK 恒为 1=周日..7=周六，与 firstDayOfWeek 无关；偏移到最近的周日（含当天）。
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val offset = (Calendar.SUNDAY - dow + 7) % 7
        cal.add(Calendar.DAY_OF_MONTH, offset)
        return fmt.format(cal.time)
    }

    private fun optLong(obj: JSONObject, key: String): Long {
        return when (val v = obj.opt(key)) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
    }

    private fun optMessage(obj: JSONObject?, key: String): String {
        val s = obj?.optString(key, "")?.trim().orEmpty()
        return if (s == "null") "" else s
    }

    private fun notifyFragmentStart(context: Context) {
        HookSupport.log(TAG, "碎片兑换：开始兑换最高档章节卡")
        handler.post {
            if (cancelRequested || lastActivity?.javaClass?.name != HOME_CLS) return@post
            runCatching {
                Toast.makeText(context.applicationContext, "开始自动兑换碎片章节卡…", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 分片 sleep 及时响应取消；返回 false 表示已取消，不应继续发请求。 */
    private fun sleepCancellable(ms: Long): Boolean {
        var remaining = ms
        while (remaining > 0L) {
            if (cancelRequested) return false
            val step = minOf(remaining, 200L)
            Thread.sleep(step)
            remaining -= step
        }
        return !cancelRequested
    }

    private fun loadFragmentGoods(context: Context, cookieHeader: String): FragLoad {
        val res = httpCall(context, cookieHeader, URL_EXCHANGE_PAGE, emptyList(), false)
            ?: return FragLoad(null, detail = "网络请求无响应")
        if (res.first != 200) {
            val auth = res.first == 401 || res.first == 403 || res.first == 429
            return FragLoad(null, stopForDay = auth, detail = "HTTP ${res.first}")
        }
        val json = runCatching { JSONObject(res.second) }.getOrNull()
            ?: return FragLoad(null, detail = "响应非 JSON")
        val result = json.optInt("Result", Int.MIN_VALUE)
        if (result != 0) {
            // 业务拒绝（活动未开/鉴权/限频等）当天不再反复拉取。
            return FragLoad(null, stopForDay = true, detail = "Result=$result ${optMessage(json, "Message")}".trim())
        }
        val data = json.optJSONObject("Data") ?: return FragLoad(null, detail = "缺少 Data")
        val balance = data.optInt("Balance", 0)
        val arr = data.optJSONArray("Goods")
        val list = ArrayList<FragGood>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val g = arr.optJSONObject(i) ?: continue
                val id = optLong(g, "GoodsId")
                if (id <= 0L) continue
                list.add(
                    FragGood(
                        goodsId = id,
                        goodsName = optMessage(g, "GoodsName").ifEmpty { "章节卡" },
                        cardCount = g.optInt("ChapterCardCount", 0),
                        goodsScore = g.optInt("GoodsScore", 0),
                        status = g.optInt("Status", 0)
                    )
                )
            }
        }
        return FragLoad(list, balance = balance)
    }

    private fun deliverFragmentReport(
        context: Context,
        guid: String,
        completed: Boolean,
        hitRisk: Boolean,
        reason: String,
        title: String,
        tip: String,
        goods: FragGood? = null
    ) {
        val report = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("day", today())
            .put("completed", completed)
            .put("hitRisk", hitRisk)
            .put("retryable", false)
            .put("reason", reason)
            .put("cardPoints", 0)
            .put("cardCount", 0)
            .put("claimedRuns", 0)
            .put("titleOverride", title)
            .put("tipOverride", tip)
            .put("items", JSONArray())
        if (goods != null) {
            report.put("summaryLabelOverride", "本次兑换章节卡")
                .put("bigTextOverride", "${goods.cardCount}点")
                .put("items", JSONArray().put(JSONObject().put("name", goods.goodsName).put("count", 1)))
        }
        handler.post { deliverReport(context, reportKey(guid), report) }
    }

    private fun runFragmentExchange(context: Context, session: LoginSession) {
        val guid = session.guid
        val sp = store(context)
        val day = today()
        val week = weekSundayKey()
        if (sp.getString("done_frag_" + guid, "") == week) return
        if (sp.getString("risk_frag_" + guid, "") == week) return
        if (sp.getString("frag_check_day_" + guid, "") == day) return
        if (sp.getString("frag_err_day_" + guid, "") == day) return
        if (System.currentTimeMillis() - sp.getLong("frag_ts_" + guid, 0L) < COOLDOWN_MS) return

        if (accountOrPageInvalid(session)) return
        val loaded = loadFragmentGoods(context, session.cookieHeader)
        val goods = loaded.goods
        if (goods == null) {
            val editor = sp.edit().putLong("frag_ts_" + guid, System.currentTimeMillis())
            if (loaded.stopForDay) editor.putString("frag_check_day_" + guid, day)
            editor.apply()
            HookSupport.log(TAG, "碎片兑换：查询兑换页失败（${loaded.detail}）")
            return
        }
        if (goods.isEmpty()) {
            sp.edit().putString("frag_check_day_" + guid, day)
                .putLong("frag_ts_" + guid, System.currentTimeMillis()).apply()
            HookSupport.log(TAG, "碎片兑换：商品列表为空，今日不再检查")
            return
        }

        // 兑换日完全以服务端 Status 为准（1=当前可兑，2=周日可兑/非兑换日），不本地写死星期几。
        if (goods.none { it.status == 1 } && goods.any { it.status == 2 }) {
            sp.edit().putString("frag_check_day_" + guid, day)
                .putLong("frag_ts_" + guid, System.currentTimeMillis()).apply()
            HookSupport.log(TAG, "碎片兑换：非兑换日（Status=2 周日可兑），今日不再检查")
            return
        }

        // 只锁定最高档那一项（GoodsScore 最大，其次 ChapterCardCount 最大），绝不退而换低档。
        val best = goods.maxWithOrNull(compareBy({ it.goodsScore }, { it.cardCount })) ?: return
        if (best.status != 1) {
            // 可兑日但最高档暂不可兑（如碎片还没攒够）：只记 30 分钟冷却，不换低档、不记完成、不弹窗。
            sp.edit().putLong("frag_ts_" + guid, System.currentTimeMillis()).apply()
            HookSupport.log(TAG, "碎片兑换：最高档暂不可兑(Status=${best.status}，碎片 ${loaded.balance}/${best.goodsScore})，稍后重查")
            return
        }

        if (accountOrPageInvalid(session)) return
        if (!sleepCancellable(2000L + random.nextInt(1000))) return
        if (accountOrPageInvalid(session)) return
        notifyFragmentStart(context)

        val res = httpCall(
            context,
            session.cookieHeader,
            URL_EXCHANGE_GOODS,
            listOf("goodId" to best.goodsId.toString()),
            true
        )
        val tsNow = System.currentTimeMillis()
        if (res == null || res.first != 200) {
            val editor = sp.edit().putLong("frag_ts_" + guid, tsNow)
            if (res != null && (res.first == 401 || res.first == 403 || res.first == 429)) {
                editor.putString("frag_err_day_" + guid, day)
            }
            editor.apply()
            HookSupport.log(TAG, "碎片兑换：兑换请求失败（HTTP ${res?.first ?: "无响应"}）")
            return
        }
        val json = runCatching { JSONObject(res.second) }.getOrNull()
        if (json == null) {
            sp.edit().putLong("frag_ts_" + guid, tsNow).apply()
            HookSupport.log(TAG, "碎片兑换：兑换响应解析失败")
            return
        }
        val data = json.optJSONObject("Data")
        val risk = data?.optJSONObject("RiskConf")
        if (risk != null && risk.optInt("BanId", 0) != 0) {
            // 风控：绝不代过滑块/短信验证，绝不带验证参数重试；记本周风控并弹窗请用户手动处理。
            val banId = risk.optInt("BanId", 0)
            val banMsg = optMessage(risk, "BanMessage")
            val reason = when (banId) {
                1 -> banMsg.ifEmpty { "触发风控限制，已停止" }
                2 -> "遇到滑块验证，已安全停止"
                3 -> "遇到短信验证，已安全停止"
                else -> banMsg.ifEmpty { "触发风控验证(BanId=$banId)，已安全停止" }
            }
            sp.edit().putString("risk_frag_" + guid, week).putLong("frag_ts_" + guid, tsNow).apply()
            HookSupport.log(TAG, "碎片兑换：触发风控(BanId=$banId)，本周停止自动兑换")
            deliverFragmentReport(
                context, guid,
                completed = false, hitRisk = true,
                reason = reason,
                title = "碎片兑换已暂停",
                tip = "本周不再自动兑换，请前往福利中心手动完成验证。"
            )
            return
        }

        val result = json.optInt("Result", Int.MIN_VALUE)
        if (result != 0) {
            val msg = optMessage(data, "Message").ifEmpty {
                optMessage(json, "Message").ifEmpty { "服务端返回异常($result)" }
            }
            val editor = sp.edit().putLong("frag_ts_" + guid, tsNow)
            when {
                msg.contains("不足") -> {
                    // 碎片不足：静默等碎片，30 分钟冷却后可再查，不写 done 不弹窗。
                    editor.apply()
                    HookSupport.log(TAG, "碎片兑换：服务端提示碎片不足（$msg），稍后重查")
                    return
                }
                msg.contains("上限") || msg.contains("次数") || msg.contains("已兑") -> {
                    editor.putString("done_frag_" + guid, week).apply()
                    HookSupport.log(TAG, "碎片兑换：已达兑换上限（$msg），本周不再尝试")
                    deliverFragmentReport(
                        context, guid,
                        completed = false, hitRisk = false,
                        reason = msg,
                        title = "碎片兑换提示",
                        tip = "本周不再自动尝试，可在福利中心查看兑换记录。"
                    )
                    return
                }
                else -> {
                    editor.putString("frag_err_day_" + guid, day).apply()
                    HookSupport.log(TAG, "碎片兑换：服务端拒绝（$msg），今日不再重试")
                    deliverFragmentReport(
                        context, guid,
                        completed = false, hitRisk = false,
                        reason = msg,
                        title = "碎片兑换已暂停",
                        tip = "今日不再自动重试，可在福利中心手动兑换。"
                    )
                    return
                }
            }
        }

        // Result == 0：服务端已确认兑换成功，先落盘本周完成标记（即使中途离开主界面也不能重复兑）。
        sp.edit().putString("done_frag_" + guid, week).putLong("frag_ts_" + guid, tsNow).apply()
        HookSupport.log(TAG, "碎片兑换成功：${best.goodsName}（${best.cardCount}点），消耗 ${best.goodsScore} 碎片")
        deliverFragmentReport(
            context, guid,
            completed = true, hitRisk = false,
            reason = "消耗 ${best.goodsScore} 碎片兑换，兑换后 7 天有效",
            title = "碎片兑换成功",
            tip = "",
            goods = best
        )
    }

    private fun httpCall(
        context: Context,
        cookieHeader: String,
        url: String,
        formParams: List<Pair<String, String>>,
        isPost: Boolean
    ): Pair<Int, String>? {
        return try {
            val fock = fockInstance ?: return null

            val rawBody: Any? = if (isPost) {
                val fb = cFormBuilder!!.newInstance()
                for ((k, v) in formParams) mFormAdd!!.invoke(fb, k, v)
                mFormBuild!!.invoke(fb)
            } else null

            val rb = cReqBuilder!!.newInstance()
            mReqUrl!!.invoke(rb, url)
            if (rawBody != null) mReqPost!!.invoke(rb, rawBody)
            val rawReq = mReqBuild!!.invoke(rb)

            val signedReq = mAddSign!!.invoke(fock, rawReq) ?: rawReq
            val reqBuilder = mReqNewBuilder!!.invoke(signedReq) ?: return null

            val nibKey = (mNibKey!!.invoke(fock) as? String).orEmpty().trim()
            val nibVal = runCatching {
                (mNibGen!!.invoke(null, context.applicationContext) as? String).orEmpty().trim()
            }.getOrDefault("")
            if (nibKey.isEmpty() || nibVal.isEmpty()) {
                HookSupport.log(TAG, "ibex 头生成失败，已中止本次请求")
                return null
            }

            mReqHeader!!.invoke(reqBuilder, "Accept", "application/json")
            mReqHeader!!.invoke(reqBuilder, "Accept-Encoding", "identity")
            mReqHeader!!.invoke(reqBuilder, "Cookie", cookieHeader)
            mReqHeader!!.invoke(reqBuilder, nibKey, nibVal)
            // addRetrofitH 若已写入原生 UA 则保留（与 QDInfo 内机型/版本一致），缺失时再补带真实机型的 UA。
            val signedUa = mReqGetHeader!!.invoke(signedReq, "User-Agent") as? String
            if (signedUa.isNullOrBlank()) {
                val pi = context.packageManager.getPackageInfo(context.packageName, 0)
                val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
                val ua = "Mozilla/mobile QDReaderAndroid/" + pi.versionName + "/" + pi.versionCode + "/1000009/" + model
                mReqHeader!!.invoke(reqBuilder, "User-Agent", ua)
            }
            val finalReq = mReqBuild!!.invoke(reqBuilder) ?: return null

            val client = okHttpClient ?: return null
            val call = mClientNewCall!!.invoke(client, finalReq) ?: return null
            val response = mCallExecute!!.invoke(call) ?: return null
            try {
                val code = mRespCode!!.invoke(response) as Int
                val body = mRespBody!!.invoke(response)
                val text = (body?.let { mBodyString!!.invoke(it) } as? String).orEmpty()
                Pair(code, text)
            } finally {
                runCatching { mRespClose!!.invoke(response) }
            }
        } catch (t: Throwable) {
            logError("网络请求异常", t)
            null
        }
    }
}
