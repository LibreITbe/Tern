package dev.tern.core.jmap

/** Everything that can go wrong talking to a JMAP server. */
sealed class JmapException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** No connection, timeout, 5xx, 429: try again later. */
    class Network(message: String, cause: Throwable? = null) : JmapException(message, cause)

    /** Wrong password or expired token (401/403 on the session). */
    class Unauthorized(message: String = "the server refused the sign-in") : JmapException(message)

    /** Stalwart: basic auth on an account with two-factor sign-in (402). */
    class TwoFactorRequired : JmapException("this account uses two-factor sign-in: use an app password or the browser sign-in")

    /** The server answered a method call with an error (`error` response or a SetError). */
    class Rejected(val type: String, val description: String?) :
        JmapException(if (description.isNullOrBlank()) "the server refused: $type" else "the server refused: $type: $description")

    /** A blob is gone (download 404). */
    class BlobNotFound : JmapException("the file is no longer on the server")

    /** The response doesn't look like JMAP. */
    class Protocol(message: String) : JmapException(message)
}
