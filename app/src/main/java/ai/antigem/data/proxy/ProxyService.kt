package ai.antigem.data.proxy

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
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the proxy core alive while the user is doing something else.
 *
 * A plain child process dies with its app when Android freezes it — and the agents run long tasks while the
 * phone is locked, which is exactly when that happens. A foreground service is what stops the freeze; the
 * notification also gives the user the on/off switch without opening the app.
 */
class ProxyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                scope.launch {
                    gate.withLock {
                        MihomoController.stop()
                        ProxyStore.setEnabled(this@ProxyService, false)
                        ProxyStatus.update { it.copy(enabled = false, running = false) }
                    }
                    stopForegroundCompat()
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            else -> {
                startForegroundCompat(buildNotification(ProxyStatus.state.value.selectedNode))
                scope.launch {
                    gate.withLock {
                        val profiles = ProxyStore.profiles(this@ProxyService)
                        val profile = profiles.firstOrNull()
                        if (profile == null) {
                            ProxyStatus.update { it.copy(running = false, error = "没有订阅") }
                            ProxyStatus.appendLog("没有订阅，代理未启动")
                            return@withLock
                        }
                        val selected = ProxyStore.selected(this@ProxyService)
                            ?: profile.nodes.firstOrNull()?.name
                        val r = MihomoController.start(this@ProxyService, profile, selected)
                        ProxyStatus.update {
                            it.copy(
                                running = r.isSuccess,
                                enabled = r.isSuccess,
                                selectedNode = selected,
                                error = r.exceptionOrNull()?.message,
                            )
                        }
                        if (r.isFailure) {
                            ProxyStore.setEnabled(this@ProxyService, false)
                            stopForegroundCompat()
                            stopSelf()
                        } else {
                            updateNotification(selected)
                        }
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ── notifications ──────────────────────────────────────────────────────────────────────────────────────

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "代理", NotificationManager.IMPORTANCE_LOW).apply {
                description = "代理内核运行状态"
                setShowBadge(false)
            }
        )
    }

    private fun buildNotification(node: String?): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("代理运行中")
            .setContentText(node?.let { "节点 · $it" } ?: "已连接")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
    }

    private fun updateNotification(node: String?) {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        runCatching { mgr.notify(NOTIFICATION_ID, buildNotification(node)) }
    }

    private fun startForegroundCompat(n: Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, n)
            }
        }.onFailure { Log.w(TAG, "startForeground failed: ${it.message}") }
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    companion object {
        private const val TAG = "ProxyService"
        private const val CHANNEL_ID = "antigem_proxy"
        private const val NOTIFICATION_ID = 4711
        const val ACTION_START = "ai.antigem.proxy.START"
        const val ACTION_STOP = "ai.antigem.proxy.STOP"

        /** Serialises start/stop: two taps in a row must not leave two cores running. */
        private val gate = Mutex()

        fun start(context: Context) {
            val i = Intent(context, ProxyService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ProxyService::class.java).setAction(ACTION_STOP))
        }
    }
}
