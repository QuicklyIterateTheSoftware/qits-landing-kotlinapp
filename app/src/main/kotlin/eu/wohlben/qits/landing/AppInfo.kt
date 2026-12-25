package eu.wohlben.qits.landing

/** What the build stamped into the app: the Gradle properties qits.versionName, qits.versionCode and qits.domain. */
data class AppInfo(
    val versionName: String,
    val versionCode: Int,
    val domain: String,
) {
    /** The estate's public host: the redeem of an invitation, and the first APK, with its key. */
    val publicHost: String get() = "public.qits.$domain"

    companion object {
        val current = AppInfo(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            domain = BuildConfig.QITS_DOMAIN,
        )
    }
}
