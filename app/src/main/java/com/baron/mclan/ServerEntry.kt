package com.baron.mclan

data class ServerEntry(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 19132,
    val enabled: Boolean = true,
    /** Der Server spricht HTTPS (aktuelle Konsolen verlangen es seit 26.70). Nur fuer den Konsolen-Modus. */
    val https: Boolean = false,
)
