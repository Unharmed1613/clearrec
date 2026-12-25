package eu.clearrec.app.cloud

import eu.clearrec.app.BuildConfig

/**
 * How clearrec is known at the cloud services. The values are in gradle.properties; a service without
 * them is not offered. They are public: Dropbox needs no secret (PKCE), Google Drive tells the app by
 * its signature, and Koofr has no PKCE and lets public apps carry their secret.
 */
internal object CloudConfig {
    const val KOOFR_ID = BuildConfig.KOOFR_CLIENT_ID
    const val KOOFR_SECRET = BuildConfig.KOOFR_CLIENT_SECRET
    const val DROPBOX_KEY = BuildConfig.DROPBOX_APP_KEY

    fun offered(hasPlayServices: Boolean): List<CloudProvider> = buildList {
        if (KOOFR_ID.isNotEmpty() && KOOFR_SECRET.isNotEmpty()) add(CloudProvider.KOOFR)
        if (BuildConfig.GOOGLE_DRIVE && hasPlayServices) add(CloudProvider.GOOGLE_DRIVE)
        if (DROPBOX_KEY.isNotEmpty()) add(CloudProvider.DROPBOX)
    }
}
