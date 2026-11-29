package org.ed22.kiosk

/** One `status.installedApps` entry: {package, label, versionCode, versionName}. versionCode -1 / versionName "" = unknown. */
object InstalledAppPlan {
    fun entry(pkg: String, label: String, versionCode: Long, versionName: String?): Map<String, Any> =
        linkedMapOf("package" to pkg, "label" to label, "versionCode" to versionCode, "versionName" to versionName.orEmpty())
}
