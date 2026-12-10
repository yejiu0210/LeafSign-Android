package cn.onetap.checkin.sched

import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.PowerManager
import cn.onetap.checkin.CheckInApp
import cn.onetap.checkin.core.Record
import cn.onetap.checkin.core.Rules
import cn.onetap.checkin.core.Runner
import cn.onetap.checkin.core.TaskStatus
import cn.onetap.checkin.platform.HeyboxAdapter
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val AUTO_RUN_TIMEOUT_MS = 9 * 60_000L
private const val HEYBOX_PENDING_TIMEOUT_MS = 3 * 60_000L
internal const val HEYBOX_PREFS = "sched_heybox"
private const val HEYBOX_ATTEMPT_DATE = "attempt_date"
internal const val HEYBOX_PENDING_DATE = "pending_date"
private const val HEYBOX_PENDING_ACCOUNT = "pending_account"
private const val HEYBOX_PENDING_TARGET = "pending_target"

/** 测试运行（force）不受每天一次的限制，也不占用当天的次数。 */
internal fun shouldAutoOpenHeybox(enabled: Boolean, shizuku: ShizukuState, lastAttemptDate: String?, today: String,
                                  force: Boolean = false): Boolean =
    enabled && shizuku == ShizukuState.READY && (force || lastAttemptDate != today)

/** 亮屏且已解锁才打开小黑盒：锁屏时拉起的界面在锁屏后面，小黑盒不会签到。 */
internal fun screenUnlocked(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java).isInteractive &&
        !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

internal object AutoRun {
    private val running = AtomicBoolean()
    private enum class HeyboxOutcome { SIGNED, UNSIGNED, CANNOT_OPEN, WAIT_UNLOCK }

    /** Shared by the service and workers. The daily claim is persisted immediately before execute(). */
    suspend fun run(app: CheckInApp, source: String): String {
        if (source == HEYBOX_SOURCE) return runPendingHeybox(app)
        val isRetry = source == RETRY_SOURCE
        var owned = !isRetry && running.compareAndSet(false, true)
        var attempt: Int? = null
        var records: List<Record>? = null
        var heyboxOutcome = HeyboxOutcome.UNSIGNED
        var summary = "跳过：正在执行"
        try {
            if (!isRetry && !owned) return summary
            val startedAt = System.nanoTime()
            fun remainingMillis() = AUTO_RUN_TIMEOUT_MS - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            summary = withTimeoutOrNull(AUTO_RUN_TIMEOUT_MS) {
                if (app.storageError.isNotEmpty()) return@withTimeoutOrNull "失败：本地加密数据无法读取"
                val settings = app.store.read().settings
                if (!shouldAutoRun(settings, todayDate(System.currentTimeMillis()), source))
                    return@withTimeoutOrNull autoRunSkipSummary(settings, source)
                if (isRetry) {
                    attempt = app.store.withSettings { app.scheduler.claimRetry(it, System.currentTimeMillis()) }
                        ?: return@withTimeoutOrNull "跳过：重试闹钟已取消或已处理"
                    owned = running.compareAndSet(false, true)
                    if (!owned) return@withTimeoutOrNull "跳过：正在执行"
                }
                if (app.busy.value || Runner.mutex.isLocked) return@withTimeoutOrNull "跳过：正在执行"
                if (!awaitNetwork(app)) return@withTimeoutOrNull if (isRetry) "跳过：90 秒内没有可用网络"
                    else "跳过：90 秒内没有可用网络，稍后由备份任务补跑"
                currentCoroutineContext().ensureActive()
                if (app.busy.value || Runner.mutex.isLocked) return@withTimeoutOrNull "跳过：正在执行"
                // Recheck the current settings/date in the atomic update, including a midnight during network wait.
                if (!claimAutoRun(app.store, todayDate(System.currentTimeMillis()), source))
                    return@withTimeoutOrNull autoRunSkipSummary(app.store.read().settings, source)
                if (!app.execute(failedOnly = isRetry, discoverNewTargets = !isRetry) { records = it })
                    return@withTimeoutOrNull "跳过：正在执行"
                val added = records.orEmpty()
                heyboxReminderRecord(source, added)?.let { record ->
                    heyboxOutcome = autoOpenHeybox(app, source, record, ::remainingMillis)
                }
                val completed = added.count { Rules.completed(it.status) } + if (heyboxOutcome == HeyboxOutcome.SIGNED) 1 else 0
                "完成 $completed 项，待处理 ${added.size - completed} 项"
            } ?: run {
                heyboxOutcome = HeyboxOutcome.UNSIGNED
                "失败：执行超时"
            }
            return summary
        } catch (e: CancellationException) {
            summary = "失败：${e.javaClass.simpleName}"
            throw e
        } catch (e: Exception) {
            summary = "失败：${e.javaClass.simpleName}"
            return summary
        } finally {
            try {
                withContext(NonCancellable) {
                    val loggedSummary = attempt?.let { "第 $it/$MAX_AUTO_RETRIES 次重试：$summary" } ?: summary
                    recordAndSchedule(app, source, loggedSummary)
                    if (records != null || attempt != null) scheduleNextRetry(app, source, records)
                    if (needsHeyboxReminder(source, records.orEmpty())) {
                        finishHeyboxReminder(app, source, heyboxOutcome)
                    }
                    if (owned) {
                        runCatching { app.refresh() }
                    }
                }
            } finally { if (owned) running.set(false) }
        }
    }

    /** 定时签到时手机锁着，解锁后单独跑这一步：只打开小黑盒、复查、回桌面。 */
    private suspend fun runPendingHeybox(app: CheckInApp): String {
        if (!running.compareAndSet(false, true)) return "跳过：正在执行"
        var record: Record? = null
        var outcome = HeyboxOutcome.UNSIGNED
        var summary = "跳过：没有待打开的小黑盒"
        val startedAt = System.nanoTime()
        try {
            summary = withTimeoutOrNull(HEYBOX_PENDING_TIMEOUT_MS) {
                if (app.storageError.isNotEmpty()) return@withTimeoutOrNull "失败：本地加密数据无法读取"
                if (app.busy.value || Runner.mutex.isLocked) return@withTimeoutOrNull "跳过：正在执行"
                val prefs = app.getSharedPreferences(HEYBOX_PREFS, Context.MODE_PRIVATE)
                if (prefs.getString(HEYBOX_PENDING_DATE, null) != todayDate(System.currentTimeMillis()))
                    return@withTimeoutOrNull summary
                val accountId = prefs.getString(HEYBOX_PENDING_ACCOUNT, null)
                val targetId = prefs.getString(HEYBOX_PENDING_TARGET, null)
                clearPendingHeybox(app)
                val state = app.store.read()
                val account = state.accounts.find { it.id == accountId }
                val target = account?.targets?.find { it.id == targetId }
                val latest = if (account != null && target != null) Rules.latest(state, account, target) else null
                record = latest?.takeIf { it.status == TaskStatus.MANUAL && it.diagnostic == HeyboxAdapter.OPEN_APP_DIAGNOSTIC }
                    ?: return@withTimeoutOrNull "跳过：小黑盒已经处理过了"
                if (!awaitNetwork(app)) return@withTimeoutOrNull "跳过：90 秒内没有可用网络"
                outcome = autoOpenHeybox(app, HEYBOX_SOURCE, record!!) {
                    HEYBOX_PENDING_TIMEOUT_MS - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                }
                heyboxOutcomeText(outcome)
            } ?: "失败：执行超时"
            return summary
        } finally {
            withContext(NonCancellable) {
                // 有待处理记录时由 finishHeyboxReminder 记一条日志，否则记下跳过原因。
                if (record != null) finishHeyboxReminder(app, HEYBOX_SOURCE, outcome)
                else runCatching { app.scheduler.record(HEYBOX_SOURCE, summary) }
                runCatching { app.refresh() }
            }
            running.set(false)
        }
    }

    private fun clearPendingHeybox(app: CheckInApp) {
        app.getSharedPreferences(HEYBOX_PREFS, Context.MODE_PRIVATE).edit()
            .remove(HEYBOX_PENDING_DATE).remove(HEYBOX_PENDING_ACCOUNT).remove(HEYBOX_PENDING_TARGET).commit()
    }

    private suspend fun autoOpenHeybox(app: CheckInApp, source: String, record: Record, remainingMillis: () -> Long): HeyboxOutcome {
        val prefs = app.getSharedPreferences(HEYBOX_PREFS, Context.MODE_PRIVATE)
        val today = todayDate(System.currentTimeMillis())
        val enabled = app.store.read().settings.heyboxAutoOpen
        val force = source == "test"
        val lastAttempt = prefs.getString(HEYBOX_ATTEMPT_DATE, null)
        if (!enabled || (!force && lastAttempt == today)) return HeyboxOutcome.UNSIGNED
        if (!shouldAutoOpenHeybox(enabled, ShizukuBridge.currentState(), lastAttempt, today, force)) return HeyboxOutcome.CANNOT_OPEN
        if (!screenUnlocked(app)) {
            // 先记下来，等用户解锁（HeyboxUnlock 收到 USER_PRESENT）再打开；不占用当天的次数。
            val saved = prefs.edit().putString(HEYBOX_PENDING_DATE, today)
                .putString(HEYBOX_PENDING_ACCOUNT, record.accountId).putString(HEYBOX_PENDING_TARGET, record.targetId).commit()
            return if (saved) HeyboxOutcome.WAIT_UNLOCK else HeyboxOutcome.CANNOT_OPEN
        }
        // 复查只能用剩余的时间，拉起和返回桌面各有一个 Shizuku 命令预算。
        if (remainingMillis() <= 2 * SHIZUKU_COMMAND_BUDGET_MS) return HeyboxOutcome.UNSIGNED
        currentCoroutineContext().ensureActive()
        clearPendingHeybox(app)
        // 先持久化当日尝试，避免失败、超时或进程重启后再次拉起。测试运行不占用次数。
        if (!force && !prefs.edit().putString(HEYBOX_ATTEMPT_DATE, today).commit()) return HeyboxOutcome.CANNOT_OPEN

        var opened = false
        try {
            // 已发出的 Binder 命令不能撤回，必须先收下结果，才能在取消时正确补发 Home。
            withContext(NonCancellable) { opened = ShizukuBridge.openHeybox() }
            if (!opened) return HeyboxOutcome.CANNOT_OPEN
            runCatching { app.scheduler.record(source, "已自动打开小黑盒") }
            val signed = withTimeoutOrNull(remainingMillis() - SHIZUKU_COMMAND_BUDGET_MS) {
                delay(15_000L)
                recheckHeybox(app, record) || run {
                    delay(10_000L)
                    recheckHeybox(app, record)
                }
            } == true
            return if (signed) HeyboxOutcome.SIGNED else HeyboxOutcome.UNSIGNED
        } finally {
            try {
                if (opened) withContext(NonCancellable) { ShizukuBridge.returnHome() }
            } finally { ShizukuBridge.refresh() }
        }
    }

    private suspend fun recheckHeybox(app: CheckInApp, record: Record): Boolean = try {
        app.recheck(record.accountId, record.targetId)
        val state = app.store.read()
        val account = state.accounts.find { it.id == record.accountId }
        val target = account?.targets?.find { it.id == record.targetId }
        account != null && target != null && Rules.latest(state, account, target)?.status?.let(Rules::completed) == true
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { false }

    private fun finishHeyboxReminder(app: CheckInApp, source: String, outcome: HeyboxOutcome) {
        runCatching {
            if (outcome == HeyboxOutcome.SIGNED) RunNotifications.cancelHeyboxReminder(app)
            else RunNotifications.showHeyboxReminder(app)
            app.scheduler.record(source, heyboxOutcomeText(outcome))
        }.onFailure { runCatching { app.scheduler.record(source, "通知失败：${it.javaClass.simpleName}") } }
    }

    private fun heyboxOutcomeText(outcome: HeyboxOutcome) = when (outcome) {
        HeyboxOutcome.SIGNED -> "小黑盒签到成功"
        HeyboxOutcome.UNSIGNED -> "小黑盒仍未签到，已发提醒"
        HeyboxOutcome.CANNOT_OPEN -> "无法自动打开小黑盒，已发提醒"
        HeyboxOutcome.WAIT_UNLOCK -> "手机锁着，解锁后再打开小黑盒"
    }

    internal fun recordAndSchedule(app: CheckInApp, source: String, summary: String) {
        runCatching { app.scheduler.record(source, summary) }
        if (source == RETRY_SOURCE) return
        // This also schedules tomorrow after failure/cancellation; no Runner mutex is acquired.
        runCatching { app.scheduler.apply(app.store.read().settings) }.onFailure {
            runCatching { app.scheduler.record(source, "安排失败：${it.javaClass.simpleName}") }
        }
    }

    private fun scheduleNextRetry(app: CheckInApp, source: String, records: List<Record>?) {
        runCatching {
            val items = if (records != null) newRetryableItemCount(source, records) else {
                // A delivered retry can skip before execute() when the network is down or another run is active.
                val state = app.store.read()
                state.accounts.sumOf { account -> account.targets.count { target ->
                    target.bound && target.id in account.enabled && Rules.retryable(Rules.latest(state, account, target)?.status)
                } }
            }
            if (items > 0) app.store.withSettings { app.scheduler.scheduleRetry(it, items) }
        }.onFailure {
            runCatching { app.scheduler.record(RETRY_SOURCE, "安排失败：${it.javaClass.simpleName}") }
        }
    }

    internal fun hasValidatedNetwork(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private suspend fun awaitNetwork(context: Context): Boolean = withTimeoutOrNull(90_000L) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        fun validated(capabilities: NetworkCapabilities?) = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        if (validated(manager.getNetworkCapabilities(manager.activeNetwork))) return@withTimeoutOrNull true
        callbackFlow {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (validated(capabilities)) trySend(Unit)
                }
            }
            manager.registerDefaultNetworkCallback(callback)
            try {
                // Register first, then recheck to avoid losing a network transition between the two.
                if (validated(manager.getNetworkCapabilities(manager.activeNetwork))) trySend(Unit)
                awaitClose { }
            } finally { manager.unregisterNetworkCallback(callback) }
        }.first()
        true
    } ?: false
}
