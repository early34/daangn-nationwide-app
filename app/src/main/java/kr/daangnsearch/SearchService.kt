package kr.daangnsearch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 검색하는 동안 앱이 꺼지지 않게 붙잡아 두는 서비스.
 *  - 알림창에 "검색 중 123/256곳"을 띄워요 (안드로이드 규칙상 꼭 필요)
 *  - 화면이 꺼져도 CPU가 잠들지 않게 해요 (부분 wake lock)
 * 검색 자체는 SearchSession 이 하고, 이 서비스는 살아 있게만 해요.
 */
class SearchService : Service() {
    companion object {
        private const val CH_RUN = "search_running"
        private const val CH_DONE = "search_done"
        private const val ID_RUN = 1
        private const val ID_DONE = 2
        private const val ACTION_STOP = "kr.daangnsearch.STOP"

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, SearchService::class.java))
        }

        private var lastUpdate = 0L
        /** 진행 알림 새로 고침 (너무 자주 바꾸지 않게 2초 간격) */
        fun update(ctx: Context, force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && now - lastUpdate < 2000) return
            lastUpdate = now
            val nm = ctx.getSystemService(NotificationManager::class.java)
            try { nm.notify(ID_RUN, running(ctx)) } catch (e: SecurityException) { }
        }

        /** 검색이 끝나면 서비스를 내리고, 완료 알림을 하나 남겨요 */
        fun finish(ctx: Context, summary: String, finished: Boolean) {
            ctx.stopService(Intent(ctx, SearchService::class.java))
            channels(ctx)
            val n = NotificationCompat.Builder(ctx, CH_DONE)
                .setSmallIcon(R.drawable.ic_search)
                .setContentTitle(if (finished) "검색이 끝났어요" else "검색이 멈췄어요")
                .setContentText(summary)
                .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
                .setContentIntent(openApp(ctx))
                .setAutoCancel(true)
                .build()
            try { ctx.getSystemService(NotificationManager::class.java).notify(ID_DONE, n) } catch (e: SecurityException) { }
        }

        private fun channels(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_RUN, "검색 진행", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "검색하는 동안 진행 상황을 보여 줘요" })
            nm.createNotificationChannel(NotificationChannel(CH_DONE, "검색 완료", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "검색이 끝나면 알려 줘요" })
        }

        private fun openApp(ctx: Context): PendingIntent =
            PendingIntent.getActivity(ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun running(ctx: Context): Notification {
            channels(ctx)
            val stop = PendingIntent.getService(ctx, 1,
                Intent(ctx, SearchService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val total = SearchSession.progTotal.coerceAtLeast(1)
            return NotificationCompat.Builder(ctx, CH_RUN)
                .setSmallIcon(R.drawable.ic_search)
                .setContentTitle("당근레이더 검색 중")
                .setContentText(SearchSession.notificationText())
                .setProgress(total, SearchSession.progDone.coerceAtMost(total), false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp(ctx))
                .addAction(0, "중지", stop)
                .build()
        }
    }

    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            SearchSession.stop()
            return START_NOT_STICKY
        }
        val n = running(this)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(ID_RUN, n)
        }
        if (wake == null) {
            wake = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "daangnradar:search").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)     // 최대 6시간
                }
        }
        // 검색이 이미 끝난 뒤에 늦게 불렸으면 바로 내려가요
        if (!SearchSession.running) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { wake?.let { if (it.isHeld) it.release() } } catch (e: Exception) { }
        wake = null
        super.onDestroy()
    }
}
