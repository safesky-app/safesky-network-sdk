package app.safesky.network

/** Base class of every error of this library. */
open class SafeSkyNetworkException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The API refused the request. [reason] is a stable key you can test in code. */
open class RefusedException(val refusal: Refusal) :
    SafeSkyNetworkException("${refusal.status} ${refusal.reason}: ${refusal.message}") {
    val reason: String get() = refusal.reason
    val status: Int get() = refusal.status
    val field: String? get() = refusal.field
}

/** The API still answered 429 after the library waited as asked. [retryAfter] is in seconds, when given. */
class RateLimitedException(refusal: Refusal, val retryAfter: Double?) : RefusedException(refusal)

/** The API could not be reached, after the retries. */
class TransportException(message: String, cause: Throwable? = null) : SafeSkyNetworkException(message, cause)
