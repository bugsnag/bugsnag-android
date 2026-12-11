package com.bugsnag.android.internal.remoteconfig

import android.os.Build
import androidx.annotation.VisibleForTesting
import com.bugsnag.android.Logger
import com.bugsnag.android.Notifier
import com.bugsnag.android.RemoteConfig
import com.bugsnag.android.internal.HEADER_BUGSNAG_API_KEY
import com.bugsnag.android.internal.ImmutableConfig
import com.bugsnag.android.internal.JsonCollectionParser
import com.bugsnag.android.internal.JsonHelper
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Date
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Suppress("LongParameterList", "TooManyFunctions")
internal class RemoteConfigRequest(
    private val baseUrl: String?,
    private val apiKey: String,
    private val notifier: Notifier,
    private val appVersion: String?,
    private val versionCode: Int?,
    private val releaseStage: String?,
    private val packageName: String?,
    private val remoteConfig: RemoteConfig?,
    private val logger: Logger,
    private val clock: RemoteConfigClock = RemoteConfigClock.SYSTEM,
    private val deviceId: String? = null,
    private val requestDeadlineMs: Long = REQUEST_DEADLINE_MS
) {
    constructor(
        config: ImmutableConfig,
        notifier: Notifier,
        currentRemoteConfig: RemoteConfig?,
        clock: RemoteConfigClock = RemoteConfigClock.SYSTEM,
        deviceId: String? = null
    ) : this(
        config.endpoints.configuration,
        config.apiKey,
        notifier,
        config.appVersion ?: config.packageInfo?.versionName,
        config.versionCode,
        config.releaseStage,
        config.packageInfo?.packageName,
        currentRemoteConfig,
        config.logger,
        clock,
        deviceId
    )

    /**
     * How long the server asked us to wait, from the `Retry-After` header of an HTTP error
     * response to the last [requestConfig]; `null` when absent or not a whole number of seconds.
     * The HTTP-date form is not supported.
     */
    @Volatile
    var retryAfterMs: Long? = null
        private set

    /**
     * Set when the last [requestConfig] got an HTTP 304 for the cached config (same ETag, or none
     * sent) but could not renew it because the max-age was unusable. The request still failed
     * (returned null) and starts the backoff, but the server confirmed these rules are current.
     */
    @Volatile
    var notModifiedConfig: RemoteConfig? = null
        private set

    /**
     * True when the last [requestConfig] never sent a request, because every request thread is
     * still stuck on an earlier request. Nothing reached the network, so this is not a failure
     * and must not start the backoff.
     */
    @Volatile
    var notSent: Boolean = false
        private set

    fun requestConfig(): RemoteConfig? {
        retryAfterMs = null
        notModifiedConfig = null
        notSent = false
        if (baseUrl == null) {
            logger.d("Skipping remote config request because the configuration endpoint is not configured")
            return null
        }

        val startedAtNanos = System.nanoTime()
        return try {
            requestNewConfig(startedAtNanos)
        } catch (ex: RemoteConfigNotSentException) {
            notSent = true
            logger.w("Remote config request not sent (${ex.message}); not a failure, no backoff")
            null
        } catch (ex: Exception) {
            // Every exception is a failure that starts the backoff, including the OS blocking the
            // app's network (EACCES / EPERM / SecurityException) and a connection lost mid-request.
            // The cause is spelled out in the message as well: Android logs an empty stack trace
            // for UnknownHostException, so the throwable alone does not show why a request failed.
            logger.w(
                "Remote config request failed after ${elapsedMs(startedAtNanos)}ms " +
                    "(${ex.javaClass.name}: ${ex.message}); returning null",
                ex
            )
            null
        }
    }

    private fun requestNewConfig(startedAtNanos: Long): RemoteConfig? {
        val urlWithParams = buildUrlWithQueryParameters() ?: return null

        logger.i(
            "Requesting remote config from $urlWithParams " +
                "cachedTag=${remoteConfig?.configurationTag ?: "<none>"}"
        )

        val url = URL(urlWithParams)
        val connection = url.openConnection() as HttpURLConnection
        connection.doInput = true
        connection.doOutput = false
        connection.connectTimeout = REQUEST_TIMEOUT_MS
        connection.readTimeout = REQUEST_TIMEOUT_MS

        // Set required headers
        connection.setRequestProperty(HEADER_BUGSNAG_API_KEY, apiKey)
        connection.setRequestProperty(HEADER_BUGSNAG_NOTIFIER_NAME, notifier.name)
        connection.setRequestProperty(HEADER_BUGSNAG_NOTIFIER_VERSION, notifier.version)
        // Sent on any scheme (like device.id in event payloads) so that on-premise installs
        // using http:// config endpoints behave the same as https:// ones.
        if (!deviceId.isNullOrEmpty()) {
            connection.setRequestProperty(HEADER_BUGSNAG_DEVICE_ID, deviceId)
        }

        if (remoteConfig?.configurationTag != null) {
            connection.setRequestProperty(HEADER_IF_NONE_MATCH, remoteConfig.configurationTag)
            logger.d("Sending remote config request with If-None-Match=${remoteConfig.configurationTag}")
        } else {
            logger.d("Sending remote config request without If-None-Match header")
        }
        logger.d(
            "Remote config request headers: $HEADER_BUGSNAG_API_KEY=${redactApiKey(apiKey)} " +
                "$HEADER_BUGSNAG_NOTIFIER_NAME=${notifier.name} " +
                "$HEADER_BUGSNAG_NOTIFIER_VERSION=${notifier.version} " +
                "$HEADER_BUGSNAG_DEVICE_ID=${if (deviceId.isNullOrEmpty()) "<absent>" else "<present>"} " +
                "$HEADER_IF_NONE_MATCH=${remoteConfig?.configurationTag ?: "<absent>"}"
        )

        return exchangeWithDeadline(connection, startedAtNanos)
    }

    /**
     * Runs the blocking part of the request (DNS lookup, connect, TLS handshake, response) on
     * [requestExecutor] and waits at most [requestDeadlineMs] for it.
     *
     * connect/read timeouts do not cover DNS resolution, and are not always honoured during the
     * TLS handshake, and [HttpURLConnection.disconnect] cannot interrupt a blocked DNS lookup
     * either. Waiting on a separate thread is the only way to bound the time this caller (which
     * holds the in-flight request and the cross-process lock) is blocked. A worker that is stuck
     * past the deadline is abandoned: it finishes when the OS gives up and its result is dropped.
     */
    private fun exchangeWithDeadline(connection: HttpURLConnection, startedAtNanos: Long): RemoteConfig? {
        val exchange = submitExchange(connection, startedAtNanos)
        try {
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestDeadlineMs)
            return awaitIgnoringInterrupts(exchange, deadlineNanos)
        } catch (exc: TimeoutException) {
            logger.w("Remote config request exceeded ${requestDeadlineMs}ms; aborting")
            abandon(exchange, connection)
            throw RemoteConfigTimeoutException("Remote config request exceeded ${requestDeadlineMs}ms", exc)
        } catch (exc: ExecutionException) {
            // surface the real failure (e.g. UnknownHostException) rather than the wrapper
            throw (exc.cause as? Exception) ?: exc
        }
    }

    /**
     * Waits for [exchange] until [deadlineNanos], carrying on through interrupts and restoring the
     * interrupt flag afterwards.
     *
     * An interrupt is not a failed request: the SDK's executors are interrupted when the app is
     * crashing or shutting down, often just before the response arrives. Treating that as a failure
     * would drop a good response and start a backoff cooldown. Blocking network I/O, which this
     * request ran on the calling thread before, is not interruptible either.
     */
    private fun awaitIgnoringInterrupts(exchange: Future<RemoteConfig?>, deadlineNanos: Long): RemoteConfig? {
        var interrupted = false
        try {
            while (true) {
                try {
                    // a timeout that has already passed makes get() throw TimeoutException
                    return exchange.get(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS)
                } catch (exc: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) {
                logger.d("Remote config request wait was interrupted; kept waiting for the response")
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun submitExchange(connection: HttpURLConnection, startedAtNanos: Long): Future<RemoteConfig?> {
        try {
            return requestExecutor.submit(Callable { exchange(connection, startedAtNanos) })
        } catch (exc: RejectedExecutionException) {
            // every worker is still stuck on an earlier request that already passed its deadline
            connection.disconnect()
            throw RemoteConfigNotSentException(
                "$MAX_REQUEST_THREADS earlier request(s) are still blocked",
                exc
            )
        }
    }

    private fun abandon(exchange: Future<RemoteConfig?>, connection: HttpURLConnection) {
        exchange.cancel(true)
        try {
            // unblocks a stalled socket read or TLS handshake; a DNS lookup keeps running
            connection.disconnect()
        } catch (ignored: Exception) {
        }
    }

    private fun exchange(connection: HttpURLConnection, startedAtNanos: Long): RemoteConfig? {
        try {
            val responseCode = connection.responseCode
            logger.i(
                "Remote config response received code=$responseCode message=${connection.responseMessage} " +
                    "etag=${connection.getHeaderField(HEADER_ETAG)} " +
                    "cacheControl=${connection.getHeaderField(HEADER_CACHE_CONTROL)} " +
                    "contentLength=${connection.contentLength} " +
                    "elapsedMs=${elapsedMs(startedAtNanos)}"
            )
            return when (responseCode) {
                HttpURLConnection.HTTP_OK -> parseRemoteConfig(connection)
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    val expiry = renewedExpiry(connection)
                    if (expiry == null) {
                        notModifiedConfig = unchangedCachedConfig(connection.getHeaderField(HEADER_ETAG))
                        return null
                    }
                    logger.i(
                        "Remote config not modified; refreshing cached config expiry to ${expiry.date.time} " +
                            "lifetimeMs=${expiry.lifetimeMs}"
                    )
                    renewExistingConfig(expiry, connection.getHeaderField(HEADER_ETAG))
                }

                HttpURLConnection.HTTP_BAD_REQUEST -> {
                    retryAfterMs = parseRetryAfter(connection.getHeaderField(HEADER_RETRY_AFTER))
                    logger.w("Remote config request returned HTTP 400; returning null to start cooldown")
                    null
                }

                else -> {
                    retryAfterMs = parseRetryAfter(connection.getHeaderField(HEADER_RETRY_AFTER))
                    logger.w("Remote config request returned unexpected response code $responseCode")
                    null
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun elapsedMs(startedAtNanos: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)

    /** Only the last few characters, enough to tell which project's key was sent. */
    private fun redactApiKey(key: String): String =
        if (key.length <= API_KEY_VISIBLE_CHARS) "****" else "****" + key.takeLast(API_KEY_VISIBLE_CHARS)

    private fun buildUrlWithQueryParameters(): String? = baseUrl?.let { urlBase ->
        buildString {
            append(errorConfigUrl(urlBase))

            // Add osVersion (required)
            append("?osVersion=")
            append(Build.VERSION.SDK_INT)

            // Add optional parameters
            appVersion?.let { version ->
                append("&version=")
                append(urlEncoded(version))
            }

            versionCode?.let { versionCode ->
                append("&versionCode=")
                append(versionCode)
            }

            releaseStage?.let { releaseStage ->
                append("&releaseStage=")
                append(urlEncoded(releaseStage))
            }

            packageName?.let { appId ->
                append("&appId=")
                append(urlEncoded(appId))
            }
        }
    }

    @Suppress("ReturnCount")
    @VisibleForTesting
    internal fun parseRemoteConfig(connection: HttpURLConnection): RemoteConfig? {
        val tag = connection.getHeaderField(HEADER_ETAG)

        // A 200 without an ETag is treated as invalid: without a tag the config cannot be
        // revalidated with If-None-Match, so it is not applied and null starts the cooldown.
        if (tag.isNullOrBlank()) {
            logger.w("Remote config HTTP 200 response had no usable ETag; treating as invalid and returning null")
            return null
        }

        // No usable max-age (missing, malformed, negative or 0) is a failure: it starts the jittered
        // backoff and the cached config keeps applying until it expires. There is no default lifetime.
        val maxAge = maxAgeMs(connection)
        if (maxAge == null || maxAge == 0L) {
            logger.w(
                "Remote config HTTP 200 had no usable max-age (max-age=${maxAge ?: "<none>"}); " +
                    "treating as failure tag=$tag"
            )
            return null
        }

        val expiry = expiryIn(lifetimeForMaxAge(maxAge))
        val expiryDate = expiry.date

        // we may receive an empty response as a valid "no specific config" value
        if (connection.contentLength == 0) {
            logger.i(
                "Remote config response body was empty; returning empty config " +
                    "tag=$tag expiry=${expiryDate.time}"
            )
            return RemoteConfig(tag, expiryDate, emptyList(), expiry.lifetimeMs, expiryAnchor = expiry.anchor)
        }

        // too large is a failure, like a malformed body
        val body = readBody(connection, tag) ?: return null

        // an empty body without a Content-Length header (e.g. chunked) is still "no rules"
        if (body.all { it.toInt().toChar().isWhitespace() }) {
            logger.i(
                "Remote config response body was empty; returning empty config " +
                    "tag=$tag expiry=${expiryDate.time}"
            )
            return RemoteConfig(tag, expiryDate, emptyList(), expiry.lifetimeMs, expiryAnchor = expiry.anchor)
        }

        // A malformed body is a failure, not "no rules": it starts the backoff and the cached
        // config keeps applying until it expires, rather than every rule being dropped at once
        // while the config service is misbehaving.
        @Suppress("UNCHECKED_CAST")
        val json = try {
            JsonCollectionParser(body.inputStream()).parse() as? LinkedHashMap<String, Any?>
        } catch (ex: Exception) {
            logger.w("Remote config HTTP 200 response body was malformed; treating as failure tag=$tag", ex)
            return null
        }

        if (json == null) {
            logger.w("Remote config HTTP 200 response body was not a JSON object; treating as failure tag=$tag")
            return null
        }

        val remoteConfig =
            RemoteConfig.fromJsonMap(tag, expiryDate, json, expiry.lifetimeMs, expiryAnchor = expiry.anchor)
        logger.d("Fetched RemoteConfig JSON: ${String(JsonHelper.serialize(remoteConfig), Charsets.UTF_8)}")
        logger.i(
            "Parsed remote config response tag=$tag " +
                "discardRules=${remoteConfig.discardRules.size} expiry=${expiryDate.time}"
        )
        return remoteConfig
    }

    /**
     * The response body, or `null` when it is over [MAX_RESPONSE_BODY_BYTES]. The body is read into
     * memory, so a huge or endless one is refused: it would otherwise run the host app out of memory.
     */
    private fun readBody(connection: HttpURLConnection, tag: String): ByteArray? {
        val declaredLength = connection.contentLength.toLong()
        if (declaredLength > MAX_RESPONSE_BODY_BYTES) {
            logger.w(
                "Remote config HTTP 200 Content-Length $declaredLength exceeds the limit of " +
                    "$MAX_RESPONSE_BODY_BYTES bytes; treating as failure tag=$tag"
            )
            return null
        }
        val body = connection.inputStream.use { readBodyWithLimit(it) }
        if (body == null) {
            logger.w(
                "Remote config HTTP 200 response body exceeds the limit of $MAX_RESPONSE_BODY_BYTES bytes; " +
                    "treating as failure tag=$tag"
            )
        }
        return body
    }

    /**
     * Reads at most [MAX_RESPONSE_BODY_BYTES] from [input]; `null` when the body is longer, so a
     * server that keeps sending is never read past the limit.
     */
    private fun readBodyWithLimit(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) {
                return out.toByteArray()
            }
            total += read
            if (total > MAX_RESPONSE_BODY_BYTES) {
                return null
            }
            out.write(buffer, 0, read)
        }
    }

    /** A config's lifetime, decided once per response, and the expiry it gives from now. */
    private class Expiry(val lifetimeMs: Long, val date: Date, val anchor: TimeAnchor)

    /**
     * 200 only: a max-age under [SHORT_MAX_AGE_LIMIT_MS] gets [SHORT_MAX_AGE_EXTENSION_MS] added, so
     * a few seconds' max-age does not make nearly every error a fetch; anything longer is used as sent.
     */
    private fun lifetimeForMaxAge(maxAgeMs: Long): Long {
        if (maxAgeMs in 1 until SHORT_MAX_AGE_LIMIT_MS) {
            val lifetime = maxAgeMs + SHORT_MAX_AGE_EXTENSION_MS
            logger.i("Remote config max-age ${maxAgeMs}ms is under 60 s; using ${lifetime}ms")
            return lifetime
        }
        return maxAgeMs
    }

    /**
     * 304: `max-age=0` is a failure (null), as on a 200: renewing the config as already expired would
     * make every error another fetch. Any other max-age on the 304 wins and is used exactly as sent
     * (the 200-only +60 s rule in [lifetimeForMaxAge] does not apply). Without one the cached config
     * keeps the lifetime it was granted, as HTTP caching does; a config with no recorded lifetime is a
     * failure (null): there is no default lifetime to fall back to.
     */
    @Suppress("ReturnCount")
    private fun renewedExpiry(connection: HttpURLConnection): Expiry? {
        val maxAge = maxAgeMs(connection)
        if (maxAge == 0L) {
            logger.w("Remote config HTTP 304 had max-age=0; treating as failure")
            return null
        }
        if (maxAge != null) return expiryIn(maxAge)

        val previousLifetime = remoteConfig?.configurationLifetimeMs
        if (previousLifetime != null && previousLifetime > 0L) {
            logger.d("HTTP 304 had no usable max-age; keeping the cached config's lifetime ${previousLifetime}ms")
            return expiryIn(previousLifetime)
        }
        logger.w(
            "Remote config HTTP 304 had no usable max-age and the cached config has no lifetime; " +
                "treating as failure"
        )
        return null
    }

    /**
     * No cut, minimum, maximum or default lifetime is applied here. On a 200 a missing max-age or
     * `max-age=0` never reaches this point (both are failures) and a max-age under 60 s has already
     * been extended; a 304's max-age (never 0) arrives as sent.
     */
    private fun expiryIn(lifetimeMs: Long): Expiry {
        val anchor = TimeAnchor.now(clock)
        val now = anchor.wallMs
        // the device clock could be close to Long.MAX_VALUE; never let the expiry overflow
        val lifetime = lifetimeMs.coerceIn(0L, Long.MAX_VALUE - now)
        val expiry = Expiry(lifetime, Date(now + lifetime), anchor)
        logger.d("Remote config lifetime ${lifetime}ms -> expiry ${expiry.date.time}")
        return expiry
    }

    /**
     * The `Cache-Control` max-age in ms, or `null` when the header is missing or its max-age is
     * missing, malformed or negative. A value too large to convert is clamped.
     */
    @Suppress("ReturnCount")
    private fun maxAgeMs(connection: HttpURLConnection): Long? {
        val cacheControl = connection.getHeaderField(HEADER_CACHE_CONTROL)
            ?: return noMaxAge("missing Cache-Control header")

        val maxAgeMatcher = maxAgeRegex.find(cacheControl)
            ?: return noMaxAge("unrecognized Cache-Control header '$cacheControl'")
        val maxAgeSeconds = maxAgeMatcher.groupValues.getOrNull(2)?.toLongOrNull()
            ?: return noMaxAge("invalid max-age value in Cache-Control header '$cacheControl'")

        if (maxAgeSeconds < 0L) {
            return noMaxAge("negative max-age value in Cache-Control header '$cacheControl'")
        }
        if (maxAgeSeconds > Long.MAX_VALUE / SECONDS_MS) {
            logger.w("Remote config max-age is too large to convert; using the longest lifetime possible")
            return Long.MAX_VALUE
        }
        return maxAgeSeconds * SECONDS_MS
    }

    private fun noMaxAge(reason: String): Long? {
        logger.d("No usable remote config max-age because $reason")
        return null
    }

    private fun urlEncoded(value: String): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            URLEncoder.encode(value, StandardCharsets.UTF_8)
        } else {
            URLEncoder.encode(value, "UTF-8")
        }
    }

    /** The cached config a 304 refers to, or null when there is none or the 304's ETag differs. */
    private fun unchangedCachedConfig(responseTag: String?): RemoteConfig? {
        val cached = remoteConfig ?: return null
        return cached.takeIf { responseTag == null || responseTag == it.configurationTag }
    }

    private fun renewExistingConfig(expiry: Expiry, responseTag: String?): RemoteConfig? {
        if (remoteConfig == null) {
            logger.w("Received HTTP 304 but there is no cached remote config to renew")
            return null
        }

        if (responseTag != null && responseTag != remoteConfig.configurationTag) {
            logger.w(
                "Received HTTP 304 with a different ETag; refusing to renew cached remote config " +
                    "cachedTag=${remoteConfig.configurationTag ?: "<null>"} responseTag=$responseTag"
            )
            return null
        }

        logger.d(
            "Renewing cached remote config tag=${remoteConfig.configurationTag ?: "<null>"} " +
                "with new expiry=${expiry.date.time}"
        )
        return RemoteConfig(
            remoteConfig.configurationTag,
            expiry.date,
            remoteConfig.discardRules,
            expiry.lifetimeMs,
            expiryAnchor = expiry.anchor
        )
    }

    /** Parses `Retry-After: <seconds>`; any other form (including an HTTP-date) is ignored. */
    private fun parseRetryAfter(value: String?): Long? {
        if (value.isNullOrBlank()) {
            return null
        }
        val seconds = value.trim().toLongOrNull()
        if (seconds == null || seconds < 0L) {
            logger.d("Ignoring unsupported Retry-After header '$value'")
            return null
        }
        // clamp before converting so a huge value cannot overflow; the cooldown caps it anyway
        val retryAfter = seconds.coerceAtMost(MAX_RETRY_AFTER_SECONDS) * SECONDS_MS
        logger.i("Remote config server sent Retry-After=${seconds}s")
        return retryAfter
    }

    internal companion object {
        /** A max-age below this (but above 0) is extended by [SHORT_MAX_AGE_EXTENSION_MS]. */
        const val SHORT_MAX_AGE_LIMIT_MS = 60_000L

        /** Added to a max-age of 1-59 s. */
        const val SHORT_MAX_AGE_EXTENSION_MS = 60_000L

        private const val ERROR_CONFIG_PATH = "error-config"

        /** Largest HTTP 200 body accepted; a longer one is a failure. Real configs are a few KiB. */
        const val MAX_RESPONSE_BODY_BYTES = 1024L * 1024L

        private const val READ_BUFFER_BYTES = 8 * 1024

        /**
         * The error-config URL for a configuration endpoint. An endpoint that already ends in
         * `/error-config` (the form the iOS SDK takes) is used as it is; otherwise `/error-config`
         * is appended, as before, so existing endpoint settings keep working.
         */
        fun errorConfigUrl(endpoint: String): String {
            val trimmed = endpoint.trimEnd('/')
            return if (trimmed.endsWith("/$ERROR_CONFIG_PATH")) trimmed else "$trimmed/$ERROR_CONFIG_PATH"
        }

        const val HEADER_ETAG = "ETag"
        const val HEADER_CACHE_CONTROL = "Cache-Control"
        const val HEADER_IF_NONE_MATCH = "If-None-Match"
        const val HEADER_RETRY_AFTER = "Retry-After"

        const val HEADER_BUGSNAG_NOTIFIER_NAME = "Bugsnag-Notifier-Name"
        const val HEADER_BUGSNAG_NOTIFIER_VERSION = "Bugsnag-Notifier-Version"
        const val HEADER_BUGSNAG_DEVICE_ID = "Bugsnag-Device-Id"

        const val SECONDS_MS = 1000L

        /** Retry-After never waits beyond the backoff cap; clamping first also stops an overflow. */
        private val MAX_RETRY_AFTER_SECONDS = RemoteConfigState.BACKOFF_CAP_MS / SECONDS_MS

        const val REQUEST_TIMEOUT_MS = 5_000

        /**
         * Hard upper bound on how long the caller waits for a single remote config request,
         * including DNS resolution and the TLS handshake, regardless of whether the socket
         * timeouts are honoured.
         */
        const val REQUEST_DEADLINE_MS = 15_000L

        /**
         * Requests run one at a time (in-flight dedupe plus the cross-process lock), so a second
         * thread is only used when an abandoned request is still blocked. Capping the pool stops
         * repeated DNS stalls from piling up threads; further requests fail fast instead.
         */
        const val MAX_REQUEST_THREADS = 2

        private const val API_KEY_VISIBLE_CHARS = 4

        private const val IDLE_THREAD_KEEP_ALIVE_MS = 30_000L

        internal val requestExecutor: ThreadPoolExecutor by lazy {
            ThreadPoolExecutor(
                0,
                MAX_REQUEST_THREADS,
                IDLE_THREAD_KEEP_ALIVE_MS,
                TimeUnit.MILLISECONDS,
                SynchronousQueue()
            ) { runnable ->
                Thread(runnable, "Bugsnag Remote Config Request").apply { isDaemon = true }
            }
        }
        /**
         * The `max-age` directive of a Cache-Control header, among any others. Directive names are
         * case-insensitive (RFC 9111), and the value may be quoted (`max-age="3600"`), as iOS
         * accepts. Only whole seconds match: `max-age=0.5`, `s-maxage=60` or `x-max-age=60` do not.
         */
        val maxAgeRegex = Regex("""(?:^|,)\s*max-age\s*=\s*("?)(\d+)\1\s*(?:,|$)""", RegexOption.IGNORE_CASE)
    }
}

/** The request did not complete within [RemoteConfigRequest.REQUEST_DEADLINE_MS]. */
internal class RemoteConfigTimeoutException(message: String, cause: Throwable) : Exception(message, cause)

/** The request was never sent: every request thread is still blocked on an earlier request. */
internal class RemoteConfigNotSentException(message: String, cause: Throwable) : Exception(message, cause)
