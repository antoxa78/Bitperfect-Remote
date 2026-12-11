package com.antoxa78.bitperfectremote.ui

/** Returns a URI with `userinfo@` removed only from the authority component. */
internal fun withoutUriCredentials(path: String): String {
    val schemeSeparator = path.indexOf("://")
    if (schemeSeparator < 0) return path
    val schemeEnd = schemeSeparator + 3
    val rest = path.substring(schemeEnd)
    val authorityEnd = rest.indexOfFirst { it == '/' || it == '\\' || it == '?' || it == '#' }
        .let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, authorityEnd)
    val remainder = rest.substring(authorityEnd)
    val hostPort = authority.substringAfterLast('@')
    return path.substring(0, schemeEnd) + hostPort + remainder
}

// A share root looks like: smb://user:pass@host/share/...
// Strip credentials when showing a label to avoid leaking it into the UI.
fun smbLabel(path: String): String {
    val withoutCreds = withoutUriCredentials(path).substringAfter("://")
    val share = withoutCreds.trimEnd('/').substringAfterLast('/')
    return share.ifBlank { withoutCreds }
}

// Extract the host (hostname or IP) from an smb:// URI, stripping credentials
// and an optional port so the root network-shares list can show the server.
fun smbHost(path: String): String {
    val withoutCreds = withoutUriCredentials(path).substringAfter("://")
    val authority = withoutCreds.substringBefore('/').substringBefore('\\')
    if (authority.startsWith("[")) return authority.substringAfter('[').substringBefore(']')
    return authority.substringBefore(':')
}
