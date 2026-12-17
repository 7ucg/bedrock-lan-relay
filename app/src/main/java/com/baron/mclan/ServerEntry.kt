package com.baron.mclan

data class ServerEntry(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 19132,
    val enabled: Boolean = true,
)
