package com.blelcd.remote

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * 휴대폰이 켜지면 앱 자동 실행
 *
 * - Android 9 이하: 부팅 알림을 받으면 바로 앱 화면을 띄움
 * - Android 10 이상: 앱이 스스로 화면을 띄우는 것이 막혀 있어서
 *     · "다른 앱 위에 표시" 권한을 허용했으면 바로 띄움
 *     · 아니면 "탭해서 열기" 알림을 띄움
 */
object AutoStart {
    private const val PREFS = "app"
    private const val KEY = "auto_start"
    private const val CHANNEL = "auto_start"
    private const val NOTI_ID = 1001
    const val EXTRA_FROM_BOOT = "from_boot"

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
    }

    /** 부팅 때 화면을 바로 띄울 수 있는지 */
    fun canLaunchDirectly(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(ctx)

    /** 화면 설정에 보여줄 상태: off / ok / need_overlay */
    fun status(ctx: Context): String = when {
        !isEnabled(ctx) -> "off"
        canLaunchDirectly(ctx) -> "ok"
        else -> "need_overlay"
    }

    fun launch(ctx: Context) {
        val open = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_FROM_BOOT, true)
        if (canLaunchDirectly(ctx)) {
            try {
                ctx.startActivity(open)
                return
            } catch (e: Exception) {
                // 제조사 정책으로 막히면 알림으로
            }
        }
        showNotification(ctx, open)
    }

    private fun showNotification(ctx: Context, open: Intent) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "자동 실행", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "휴대폰이 켜졌을 때 앱을 여는 알림"
                }
            )
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = PendingIntent.getActivity(ctx, 0, open, flags)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_lcd)
            .setContentTitle(ctx.getString(R.string.app_name))
            .setContentText("탭하면 리모컨을 열고 장치에 연결해요")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(NOTI_ID, n)
        } catch (e: SecurityException) {
        }
    }

    fun cancelNotification(ctx: Context) {
        NotificationManagerCompat.from(ctx).cancel(NOTI_ID)
    }
}

/** 부팅 완료 알림을 받는 곳 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val action = intent.action ?: return
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        if (!isBoot || !AutoStart.isEnabled(ctx)) return
        AutoStart.launch(ctx)
    }
}
