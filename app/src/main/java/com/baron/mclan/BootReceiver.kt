package com.baron.mclan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Startet das Relay nach dem Hochfahren oder einem App-Update, wenn es vorher lief und Autostart an ist. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val cfg = Config(ctx)
        if (cfg.active && cfg.autostart) RelayService.start(ctx)
    }
}
