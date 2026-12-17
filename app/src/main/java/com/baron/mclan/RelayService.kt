package com.baron.mclan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlin.concurrent.thread

/**
 * Vordergrunddienst: haelt das Relay am Leben, auch bei dunklem Bildschirm (Wake-Lock, WLAN-Sperre,
 * Multicast-Sperre). START_STICKY plus Config.active bringen ihn nach einem Prozess-Ende zurueck;
 * ein Watchdog baut das Relay neu auf, falls ein Socket stirbt.
 */
class RelayService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var wifi: WifiManager.WifiLock? = null
    @Volatile private var alive = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = Config(this)
        if (intent?.action == STOP || (intent == null && !cfg.active)) {
            cfg.active = false
            teardown()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        cfg.active = true
        startForegroundNow(0, 0)
        if (!alive) {
            alive = true
            acquireLocks()
            relay = LanRelay().also { it.start(cfg.servers()) }
            if (cfg.console && NnProxy.available(this)) nn = NnProxy(this).also { it.start(cfg.servers()) }
            thread(isDaemon = true, name = "watchdog") { watch(cfg) }
        }
        return START_STICKY
    }

    private fun watch(cfg: Config) {
        var lastText = ""
        while (alive) {
            Thread.sleep(10_000)
            val r = relay
            if (r == null || !r.healthy()) {
                r?.stop()
                relay = LanRelay().also { it.start(cfg.servers()) }
            }
            if (cfg.console && NnProxy.available(this)) {
                val n = nn
                if (n == null || !n.healthy()) { n?.stop(); nn = NnProxy(this).also { it.start(cfg.servers()) } }
            }
            if (wake?.isHeld != true || wifi?.isHeld != true) acquireLocks()
            val st = relay?.status().orEmpty()
            val text = getString(R.string.notif_text, st.count { it.online }, st.sumOf { it.clients })
            if (text != lastText) { lastText = text; startForegroundNow(st.count { it.online }, st.sumOf { it.clients }) }
        }
    }

    private fun startForegroundNow(visible: Int, clients: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("relay", getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RelayService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, "relay")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text, visible, clients))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, getString(R.string.notif_stop), stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    private fun acquireLocks() {
        releaseLocks()
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicast = wm.createMulticastLock("mclan:multicast").apply { setReferenceCounted(false); acquire() } // Broadcast-Pings
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mclan:wifi").apply { setReferenceCounted(false); acquire() }
        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mclan:relay").apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseLocks() {
        multicast?.takeIf { it.isHeld }?.release()
        wifi?.takeIf { it.isHeld }?.release()
        wake?.takeIf { it.isHeld }?.release()
    }

    private fun teardown() {
        alive = false
        relay?.stop(); relay = null
        nn?.stop(); nn = null
        releaseLocks()
    }

    override fun onDestroy() = teardown()
    override fun onBind(i: Intent?): IBinder? = null

    companion object {
        private const val STOP = "stop"
        @Volatile var relay: LanRelay? = null
        @Volatile var nn: NnProxy? = null

        fun start(ctx: Context) {
            Config(ctx).active = true
            ctx.startForegroundService(Intent(ctx, RelayService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, RelayService::class.java).setAction(STOP))
        }

        /** Serverliste wurde geaendert: laufende Verbindungen bleiben, nur Neues/Entferntes wird angepasst. */
        fun apply(servers: List<ServerEntry>) { relay?.update(servers); nn?.update(servers) }

        /** Konsolen-Modus ein-/ausschalten, auch waehrend das Relay laeuft. */
        fun setConsole(ctx: Context, on: Boolean) {
            val cfg = Config(ctx)
            cfg.console = on
            if (relay == null) return
            if (on && nn == null && NnProxy.available(ctx)) nn = NnProxy(ctx).also { it.start(cfg.servers()) }
            if (!on) { nn?.stop(); nn = null }
        }
    }
}
