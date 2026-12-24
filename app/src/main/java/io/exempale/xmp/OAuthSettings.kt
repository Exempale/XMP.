package io.exempale.xmp

import java.net.URI

internal fun validOAuthSettings(id: String, url: String): Boolean {
    if (!id.matches(Regex("[a-zA-Z0-9_-]{8,128}"))) return false
    val endpoint = runCatching { URI(url) }.getOrNull() ?: return false
    return endpoint.scheme == "https" && !endpoint.host.isNullOrBlank() &&
        endpoint.userInfo == null && endpoint.query == null && endpoint.fragment == null &&
        (endpoint.port == -1 || endpoint.port in 1..65535)
}
