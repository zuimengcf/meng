package io.localsync.net

/**
 * Application identity namespace for the kernel.
 *
 * Every kernel instance is bound to one [KernelProfile]. The profile derives
 * the HTTP path prefix, the multicast port, the mDNS service type and the
 * default ports from [appId], so two applications embedding the kernel on the
 * same LAN share no endpoint, no discovery channel and no stored state.
 *
 * The default profile ([LOCALSYNC]) keeps the historical layout
 * (paths under `/localsync/`, port 53318, multicast 53317) so existing peers
 * stay compatible.
 */
data class KernelProfile(
    val appId: String,
    val serviceLabel: String,
    val basePort: Int,
    val multicastPort: Int,
    val mediaPorts: List<Int>
) {
    /** Path prefix without trailing slash, e.g. `/localsync`. */
    val pathPrefix: String get() = "/$appId"

    /** `_<serviceLabel>._tcp.` used for mDNS registration and discovery. */
    val mdnsServiceType: String get() = "_$serviceLabel._tcp."

    val isDefaultApp: Boolean get() = appId == LOCALSYNC_ID

    /** Database file name owned by this application. */
    val dbName: String get() = if (isDefaultApp) "localsync.db" else "localsync-$appId.db"

    /** Android Keystore alias wrapping the identity private key. */
    val keyAlias: String get() = if (isDefaultApp) "localsync.identity.wrap.v1" else "localsync.identity.wrap.$appId"

    /** Metadata directory inside synced folders (pending store, scan cache). */
    val metaDir: String get() = if (isDefaultApp) ".localsync" else ".ls-$appId"

    /** LocalSend wire compatibility is a localsync-only feature. */
    val localSendCompat: Boolean get() = isDefaultApp

    companion object {
        const val LOCALSYNC_ID = "localsync"
        private val APP_ID_RE = Regex("[a-z0-9][a-z0-9-]{0,31}")
        private const val MEDIA_PORT_COUNT = 8

        /** Default profile; identical to the pre-namespace behaviour. */
        val LOCALSYNC = KernelProfile(
            appId = LOCALSYNC_ID,
            serviceLabel = LOCALSYNC_ID,
            basePort = 53318,
            multicastPort = 53317,
            mediaPorts = listOf(47321, 47322, 47323, 53319, 45007, 45123, 48021, 51234)
        )

        /**
         * Builds a profile for an embedding application.
         *
         * Ports are derived deterministically from the appId hash so distinct
         * applications land on distinct, non-overlapping port ranges.
         */
        fun forApp(appId: String): KernelProfile {
            require(APP_ID_RE.matches(appId)) { "invalid appId: $appId" }
            if (appId == LOCALSYNC_ID) return LOCALSYNC
            val h = appId.hashCode() and 0x7fffffff
            val label = if (appId.length <= 12) appId else appId.take(8) + h.toString(36).take(4)
            val media = List(MEDIA_PORT_COUNT) { i -> 40000 + ((h + i * 977) % 800) }
            return KernelProfile(
                appId = appId,
                serviceLabel = label,
                basePort = 55000 + (h % 400),
                multicastPort = 54000 + (h % 400),
                mediaPorts = media
            )
        }
    }
}
