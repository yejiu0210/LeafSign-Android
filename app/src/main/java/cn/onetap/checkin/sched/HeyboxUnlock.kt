package cn.onetap.checkin.sched

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import cn.onetap.checkin.CheckInApp

/** 定时签到时手机锁着的话，小黑盒留到用户解锁后再打开（见 AutoRun.runPendingHeybox）。 */
internal object HeyboxUnlock {
    /** USER_PRESENT 不能写在清单里，只能在进程活着时动态注册；进程没活着时由每小时的兜底任务补上。 */
    fun register(app: CheckInApp) {
        ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_USER_PRESENT) return
                runCatching { if (pending(app)) app.scheduler.start(HEYBOX_SOURCE) }
                    .onFailure { runCatching { app.scheduler.record(HEYBOX_SOURCE, "失败：${it.javaClass.simpleName}") } }
            }
        }, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** 今天有等着解锁的小黑盒，并且开关还开着。 */
    fun pending(app: CheckInApp): Boolean {
        if (app.storageError.isNotEmpty()) return false
        val date = app.getSharedPreferences(HEYBOX_PREFS, Context.MODE_PRIVATE).getString(HEYBOX_PENDING_DATE, null)
        return date == todayDate(System.currentTimeMillis()) && app.store.read().settings.heyboxAutoOpen
    }
}
