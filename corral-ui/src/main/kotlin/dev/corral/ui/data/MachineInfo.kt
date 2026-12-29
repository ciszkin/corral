package dev.corral.ui.data

import kotlinx.serialization.Serializable

/** Client mirror of the daemon's `MachineResponse` row from `/api/machines`. */
@Serializable
data class MachineInfo(
    val name: String,
    val ip: String = "",
    val role: String = "monitor",
    val enabled: Boolean = true,
    val created: String = "",
    val hostname: String = "",
    val note: String = "",
)
