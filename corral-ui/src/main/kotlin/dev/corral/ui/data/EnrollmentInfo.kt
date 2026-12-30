package dev.corral.ui.data

import kotlinx.serialization.Serializable

/** Client mirror of a pending card from `GET /api/enroll/requests`. `role` is the requested role. */
@Serializable
data class EnrollmentInfo(
    val requestId: String,
    val name: String,
    val hostname: String,
    val role: String = "monitor",
    val note: String = "",
    val sourceIp: String,
    val ageSeconds: Long = 0,
    val pendingExpiresAt: String = "",
)
