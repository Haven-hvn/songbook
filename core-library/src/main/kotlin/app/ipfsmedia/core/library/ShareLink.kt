package app.ipfsmedia.core.library

/** Haven dapps share by Arkiv entity id as the URL param (standardized across haven dapps). */
object ShareLink {
    const val PARAM = "entity"
    const val BASE = "https://haven-dapp.pages.dev/watch"
    fun urlFor(entityId: String?): String? =
        entityId?.takeIf { it.isNotBlank() }?.let { "$BASE?$PARAM=$it" }
    fun entityIdFrom(url: String?): String? =
        url?.substringAfter("?$PARAM=", "")?.substringBefore("&")?.takeIf { it.isNotBlank() }
            ?: url?.substringAfter("&$PARAM=", "")?.substringBefore("&")?.takeIf { it.isNotBlank() }
}
