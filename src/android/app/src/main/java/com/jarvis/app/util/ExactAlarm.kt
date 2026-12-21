package com.jarvis.app.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.os.Build

/**
 * [T-play-store] Play 包没有 SCHEDULE_EXACT_ALARM（政策只批给闹钟/日历类应用）。
 *
 * 有权限走精确闹钟，没有就退到 setAndAllowWhileIdle——可能晚几十秒，
 * 但不会抛 SecurityException。官网包系统里有权限，行为不变。
 */
fun AlarmManager.setExactOrInexact(type: Int, triggerAt: Long, pi: PendingIntent) {
    if (Build.VERSION.SDK_INT >= 31 && !canScheduleExactAlarms()) {
        setAndAllowWhileIdle(type, triggerAt, pi)
    } else {
        setExactAndAllowWhileIdle(type, triggerAt, pi)
    }
}
