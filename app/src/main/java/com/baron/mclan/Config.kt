package com.baron.mclan

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Einstellungen in SharedPreferences: Serverliste, "soll laufen" und Autostart. */
class Config(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    fun servers(): List<ServerEntry> = try {
        val a = JSONArray(p.getString("servers", "[]"))
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            ServerEntry(o.getString("id"), o.getString("name"), o.getString("host"), o.getInt("port"), o.getBoolean("enabled"), o.optBoolean("https", false))
        }
    } catch (_: Exception) { emptyList() }

    fun save(list: List<ServerEntry>) {
        val a = JSONArray()
        list.forEach {
            a.put(JSONObject().put("id", it.id).put("name", it.name).put("host", it.host).put("port", it.port).put("enabled", it.enabled).put("https", it.https))
        }
        p.edit().putString("servers", a.toString()).apply()
    }

    /** true, wenn der Nutzer das Relay gestartet und nicht wieder gestoppt hat (ueberlebt Neustart des Prozesses/Geraets). */
    var active: Boolean
        get() = p.getBoolean("active", false)
        set(v) = p.edit().putBoolean("active", v).apply()

    /** Bildschirm bleibt an, solange die App im Vordergrund ist. */
    var keepScreenOn: Boolean
        get() = p.getBoolean("keepScreenOn", true)
        set(v) = p.edit().putBoolean("keepScreenOn", v).apply()

    /** Konsolen-Modus (NetherNetProxy) an. */
    var console: Boolean
        get() = p.getBoolean("console", true)
        set(v) = p.edit().putBoolean("console", v).apply()

    var autostart: Boolean
        get() = p.getBoolean("autostart", true)
        set(v) = p.edit().putBoolean("autostart", v).apply()
}
