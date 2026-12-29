package dev.corral.ui.data

import kotlinx.serialization.Serializable

/** Client mirror of the daemon's `BuildProvenanceResponse` from `/api/devices/{serial}/build-provenance`. */
@Serializable
data class BuildProvenanceInfo(
    val serial: String = "",
    val checkedAt: Long = 0,
    val stale: Boolean = false,
    val trackedPackages: Int = 0,
    val packages: List<PackageProvenanceInfo> = emptyList(),
)

/** One tracked package's live comparison; `status` is "match", "stale" or "unreadable". */
@Serializable
data class PackageProvenanceInfo(
    val packageName: String = "",
    val expected: ExpectedInstallInfo? = null,
    val installedVersionName: String? = null,
    val installedVersionCode: String? = null,
    val status: String = "",
    val detail: String = "",
)

/** The install record the wrapper wrote when it installed the package. */
@Serializable
data class ExpectedInstallInfo(
    val packageName: String = "",
    val versionName: String? = null,
    val versionCode: String? = null,
    val installedAt: Long = 0,
    val owner: String = "",
    val source: String = "adb-wrapper",
    val apk: String = "",
)
