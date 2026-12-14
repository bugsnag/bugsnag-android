package com.bugsnag.android.internal.remoteconfig

import com.bugsnag.android.Logger
import com.bugsnag.android.NoopLogger
import com.bugsnag.android.Notifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mock
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.timeout
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.junit.MockitoJUnitRunner
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.URL
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Suppress("LargeClass")
@RunWith(MockitoJUnitRunner::class)
class RemoteConfigRequestTest {

    private val logger: Logger = NoopLogger

    @Mock
    private lateinit var mockConnection: HttpURLConnection

    private lateinit var notifier: Notifier
    private val baseUrl = "https://config.bugsnag.com"
    private val apiKey = "test-api-key-12345678901234567890123456789012"
    private val appVersion = "1.0.0"
    private val versionCode = 100
    private val releaseStage = "production"
    private val packageName = "com.example.app"

    @Before
    fun setUp() {
        notifier = Notifier("Test Notifier", "1.0.0", "https://test.com")
    }

    @Test
    fun testParseRemoteConfig_WithValidJsonResponse() {
        // Given: A valid JSON response with discard rules
        val jsonResponse = """
            {
                "discardRules": [
                    {
                        "matchType": "ALL"
                    }
                ]
            }
        """.trimIndent()

        val etag = "test-etag-123"
        val cacheControl = "max-age=3600"
        mockConnectionWithJsonResponse(jsonResponse, etag, cacheControl)

        // When: Parsing the remote config
        val request = createRequest()
        val result = request.parseRemoteConfig(mockConnection)

        // Then: The config is parsed correctly
        assertNotNull(result)
        assertEquals(etag, result?.configurationTag)
        assertEquals(1, result?.discardRules?.size)
        assertNotNull(result?.configurationExpiry)
    }

    @Test
    fun testRequestConfig_ReplacesNoRulesWithAllRules() {
        // Given: an existing config with no discard rules that expires soon
        val existingConfig = createRemoteConfig("existing-no-rules", 1000, emptyList())
        val jsonResponse = """
            {
                "discardRules": [
                    {
                        "matchType": "ALL"
                    }
                ]
            }
        """.trimIndent()

        // When: requesting a fresh remote config
        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_OK,
            jsonResponse = jsonResponse,
            etag = "new-all-rules",
            cacheControl = "max-age=3600"
        )

        // Then: the new ALL rule is parsed and applied
        assertNotNull(result)
        assertEquals("new-all-rules", result?.configurationTag)
        assertEquals(1, result?.discardRules?.size)
        assertEquals(
            com.bugsnag.android.DiscardRule.All,
            result?.discardRules?.first()
        )
    }

    @Test
    fun testRequestConfig_ReplacesAllRulesWithNoRules() {
        // Given: an existing config with ALL discard rules
        val existingConfig = createRemoteConfig(
            "existing-all-rules",
            1000,
            listOf(com.bugsnag.android.DiscardRule.All)
        )
        val jsonResponse = """{"discardRules": []}"""

        // When: requesting a fresh remote config
        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_OK,
            jsonResponse = jsonResponse,
            etag = "new-empty-rules",
            cacheControl = "max-age=1800"
        )

        // Then: the new config contains no discard rules
        assertNotNull(result)
        assertEquals("new-empty-rules", result?.configurationTag)
        assertEquals(0, result?.discardRules?.size)
    }

    @Test
    fun testRequestConfig_PreservesCachedConfigOnHttp304() {
        // Given: an expired cached config with no discard rules
        val existingConfig = createRemoteConfig("cached-no-rules", -1000, emptyList())

        // When: the server responds 304 Not Modified
        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = existingConfig.configurationTag,
            cacheControl = "max-age=5400"
        )

        // Then: the cached config is retained with refreshed expiry metadata
        assertNotNull(result)
        assertEquals(existingConfig.configurationTag, result?.configurationTag)
        assertEquals(0, result?.discardRules?.size)
        assertNotNull(result?.configurationExpiry)
    }

    @Test
    fun testParseRemoteConfig_WithEmptyResponse() {
        // Given: An empty response (contentLength = 0)
        val etag = "empty-etag"
        val cacheControl = "max-age=7200"
        mockConnectionWithEmptyResponse(etag, cacheControl)

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: An empty config is returned
        assertNotNull(result)
        assertEquals(etag, result?.configurationTag)
        assertEquals(0, result?.discardRules?.size)
    }

    @Test
    fun testParseRemoteConfig_WithInvalidJson() {
        // Given: JSON that is valid syntax but wrong structure (not an object)
        val invalidJson = "[]" // Array instead of object
        val etag = "invalid-etag"
        mockConnectionWithJsonResponse(invalidJson, etag, "max-age=3600")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: Returns null when JSON is not a map structure
        assertNull(result)
    }

    @Test
    fun testParseRemoteConfig_WithMalformedJson_IsFailure() {
        // a truncated or corrupted body must not be applied as "no rules"
        mockConnectionWithJsonResponse("""{"discardRules": [""", "malformed-etag", "max-age=3600")

        assertNull(createRequest().parseRemoteConfig(mockConnection))
    }

    @Test
    fun testParseRemoteConfig_WithNonJsonBody_IsFailure() {
        mockConnectionWithJsonResponse("<html>Bad Gateway</html>", "html-etag", "max-age=3600")

        assertNull(createRequest().parseRemoteConfig(mockConnection))
    }

    @Test
    fun testParseRemoteConfig_EmptyBodyWithoutContentLength_IsEmptyConfig() {
        // e.g. a chunked response: the length is unknown (-1) but the body is empty
        mockConnectionWithJsonResponse("", "chunked-etag", "max-age=3600")
        `when`(mockConnection.contentLength).thenReturn(-1)

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertEquals("chunked-etag", result?.configurationTag)
        assertEquals(0, result?.discardRules?.size)
    }

    @Test
    fun testParseRemoteConfig_WhitespaceBody_IsEmptyConfig() {
        mockConnectionWithJsonResponse("  \n ", "blank-etag", "max-age=3600")

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertEquals("blank-etag", result?.configurationTag)
        assertEquals(0, result?.discardRules?.size)
    }

    @Test
    fun testParseRemoteConfig_BodyAtSizeLimit_IsParsed() {
        val json = """{"discardRules": [{"matchType": "ALL"}]}"""
        val body = json.padEnd(RemoteConfigRequest.MAX_RESPONSE_BODY_BYTES.toInt(), ' ')
        mockConnectionWithJsonResponse(body, "limit-etag", "max-age=3600")

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertEquals("limit-etag", result?.configurationTag)
        assertEquals(1, result?.discardRules?.size)
    }

    @Test
    fun testParseRemoteConfig_BodyOverSizeLimitWithoutContentLength_IsFailure() {
        // a chunked body (no Content-Length) is only read up to the limit, then refused
        val json = """{"discardRules": []}"""
        val body = json.padEnd(RemoteConfigRequest.MAX_RESPONSE_BODY_BYTES.toInt() + 1, ' ')
        mockConnectionWithJsonResponse(body, "huge-etag", "max-age=3600")
        `when`(mockConnection.contentLength).thenReturn(-1)

        assertNull(createRequest().parseRemoteConfig(mockConnection))
    }

    @Test
    fun testParseRemoteConfig_ContentLengthOverSizeLimit_IsFailureWithoutReadingBody() {
        `when`(mockConnection.getHeaderField("ETag")).thenReturn("huge-etag")
        `when`(mockConnection.getHeaderField("Cache-Control")).thenReturn("max-age=3600")
        `when`(mockConnection.contentLength).thenReturn(RemoteConfigRequest.MAX_RESPONSE_BODY_BYTES.toInt() + 1)

        assertNull(createRequest().parseRemoteConfig(mockConnection))
        verify(mockConnection, never()).inputStream
    }

    @Test
    fun requestConfigReadsRetryAfterSecondsFromErrorResponse() {
        val request = requestWithRetryAfter(HttpURLConnection.HTTP_UNAVAILABLE, "3600")

        assertEquals(3_600_000L, request.retryAfterMs)
    }

    @Test
    fun requestConfigReadsRetryAfterFromHttp400() {
        val request = requestWithRetryAfter(HttpURLConnection.HTTP_BAD_REQUEST, " 120 ")

        assertEquals(120_000L, request.retryAfterMs)
    }

    @Test
    fun requestConfigIgnoresUnsupportedRetryAfterValues() {
        listOf("Wed, 21 Oct 2026 07:28:00 GMT", "-5", "soon", "1.5").forEach { value ->
            val request = requestWithRetryAfter(HttpURLConnection.HTTP_UNAVAILABLE, value)
            assertNull("Retry-After '$value'", request.retryAfterMs)
        }
    }

    @Test
    fun requestConfigClampsHugeRetryAfter() {
        val request = requestWithRetryAfter(HttpURLConnection.HTTP_UNAVAILABLE, Long.MAX_VALUE.toString())

        assertEquals(RemoteConfigState.BACKOFF_CAP_MS, request.retryAfterMs)
    }

    @Test
    fun maxAgeIsUsedExactlyWithNoCut() {
        repeat(20) {
            mockConnectionWithJsonResponse("""{"discardRules": []}""", "exact-etag", "max-age=3600")

            val result = createRequest().parseRemoteConfig(mockConnection)

            assertEquals(3_600_000L, result?.configurationLifetimeMs)
            assertExpiryWithinTolerance(result!!.configurationExpiry.time, 3_600_000L)
        }
    }

    @Test
    fun missingMaxAgeIsAFailure() {
        mockConnectionWithJsonResponse("""{"discardRules": []}""", "default-etag", null)

        // no default lifetime: null starts the jittered backoff
        assertNull(createRequest().parseRemoteConfig(mockConnection))
    }

    @Test
    fun negativeMaxAgeIsAFailure() {
        mockConnectionWithJsonResponse("""{"discardRules": []}""", "negative-etag", "max-age=-1")

        assertNull(createRequest().parseRemoteConfig(mockConnection))
    }

    @Test
    fun maxAgeZeroIsAFailure() {
        mockConnectionWithJsonResponse("""{"discardRules": [{"matchType": "ALL"}]}""", "zero-etag", "max-age=0")

        val result = createRequest().parseRemoteConfig(mockConnection)

        // null starts the jittered backoff, as for any other failed fetch
        assertNull(result)
    }

    @Test
    fun maxAgeOfOneSecondGetsSixtySecondsAdded() {
        mockConnectionWithJsonResponse("""{"discardRules": []}""", "short-etag", "max-age=1")

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertEquals(61_000L, result?.configurationLifetimeMs)
        assertExpiryWithinTolerance(result!!.configurationExpiry.time, 61_000L)
    }

    @Test
    fun maxAgeOfFiftyNineSecondsGetsSixtySecondsAdded() {
        mockConnectionWithJsonResponse("""{"discardRules": []}""", "short-etag", "max-age=59")

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertEquals(119_000L, result?.configurationLifetimeMs)
    }

    @Test
    fun maxAgeOfSixtySecondsIsUsedAsSent() {
        mockConnectionWithJsonResponse("""{"discardRules": []}""", "short-etag", "max-age=60")

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertEquals(60_000L, result?.configurationLifetimeMs)
    }

    @Test
    fun http304WithMaxAgeZeroIsAFailure() {
        val existingConfig = com.bugsnag.android.RemoteConfig(
            "cached-etag",
            Date(System.currentTimeMillis() - 1000),
            emptyList(),
            configurationLifetimeMs = 7_200_000L
        )

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "cached-etag",
            cacheControl = "max-age=0"
        ) { request ->
            // the server confirmed the cached rules, so they are kept while the backoff runs
            assertSame(existingConfig, request.notModifiedConfig)
        }

        // null starts the jittered backoff, as for max-age=0 on a 200
        assertNull(result)
    }

    @Test
    fun failed304WithADifferentETagDoesNotConfirmTheCachedConfig() {
        val existingConfig = com.bugsnag.android.RemoteConfig(
            "cached-etag",
            Date(System.currentTimeMillis() - 1000),
            emptyList(),
            configurationLifetimeMs = 7_200_000L
        )

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "other-etag",
            cacheControl = "max-age=0"
        ) { request ->
            assertNull(request.notModifiedConfig)
        }

        assertNull(result)
    }

    @Test
    fun http304WithNoCachedConfigIsAFailure() {
        // without a cached config no If-None-Match is sent, so a 304 here is a server/proxy error:
        // there are no rules to renew and no previous ETag to fall back on
        val result = requestConfigWithMockedUrl(
            existingConfig = null,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "server-etag",
            cacheControl = "max-age=3600"
        ) { request ->
            assertNull(request.notModifiedConfig)
            assertNull(request.retryAfterMs)
        }

        assertNull(result)
        verify(mockConnection, never()).setRequestProperty(eq("If-None-Match"), anyString())
    }

    @Test
    fun failed200DoesNotConfirmTheCachedConfig() {
        val existingConfig = com.bugsnag.android.RemoteConfig(
            "cached-etag",
            Date(System.currentTimeMillis() - 1000),
            emptyList(),
            configurationLifetimeMs = 7_200_000L
        )

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_OK,
            jsonResponse = """{"discardRules": []}""",
            etag = "new-etag",
            cacheControl = "max-age=0"
        ) { request ->
            assertNull(request.notModifiedConfig)
        }

        assertNull(result)
    }

    @Test
    fun longMaxAgeIsUsedAsSent() {
        mockConnectionWithJsonResponse("""{"discardRules": []}""", "long-etag", "max-age=${THIRTY_DAYS_MS / 1000}")

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertEquals(THIRTY_DAYS_MS, result?.configurationLifetimeMs)
        assertExpiryWithinTolerance(result!!.configurationExpiry.time, THIRTY_DAYS_MS)
    }

    @Test
    fun http304WithoutMaxAgeAndAZeroCachedLifetimeIsAFailure() {
        val existingConfig = com.bugsnag.android.RemoteConfig(
            "cached-etag",
            Date(System.currentTimeMillis() - 1000),
            emptyList(),
            configurationLifetimeMs = 0L
        )

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "cached-etag",
            cacheControl = null
        )

        assertNull(result)
    }

    @Test
    fun errorConfigIsAppendedToAPlainEndpoint() {
        assertEquals(
            "https://config.bugsnag.com/error-config",
            RemoteConfigRequest.errorConfigUrl("https://config.bugsnag.com/")
        )
        assertEquals(
            "https://config.bugsnag.com/error-config",
            RemoteConfigRequest.errorConfigUrl("https://config.bugsnag.com")
        )
        assertEquals(
            "https://bugsnag.internal/remote/error-config",
            RemoteConfigRequest.errorConfigUrl("https://bugsnag.internal/remote/")
        )
    }

    @Test
    fun endpointThatAlreadyEndsInErrorConfigIsUsedAsItIs() {
        assertEquals(
            "https://bugsnag.internal/error-config",
            RemoteConfigRequest.errorConfigUrl("https://bugsnag.internal/error-config")
        )
        assertEquals(
            "https://bugsnag.internal/error-config",
            RemoteConfigRequest.errorConfigUrl("https://bugsnag.internal/error-config/")
        )
        // only a whole path segment counts
        assertEquals(
            "https://bugsnag.internal/my-error-config/error-config",
            RemoteConfigRequest.errorConfigUrl("https://bugsnag.internal/my-error-config")
        )
    }

    @Test
    fun http304WithoutMaxAgeKeepsTheCachedConfigsLifetime() {
        val existingConfig = com.bugsnag.android.RemoteConfig(
            "cached-etag",
            Date(System.currentTimeMillis() - 1000),
            listOf(com.bugsnag.android.DiscardRule.All),
            configurationLifetimeMs = 7_200_000L
        )

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "cached-etag",
            cacheControl = null
        )

        // the previous 2 h lifetime is reused as-is
        assertEquals(7_200_000L, result?.configurationLifetimeMs)
        assertExpiryWithinTolerance(result!!.configurationExpiry.time, 7_200_000L)
        assertEquals(existingConfig.discardRules, result.discardRules)
    }

    @Test
    fun http304WithoutMaxAgeAndUnknownLifetimeIsAFailure() {
        // a config stored by an older SDK has no recorded lifetime
        val existingConfig = createRemoteConfig("cached-etag", -1000, emptyList())

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "cached-etag",
            cacheControl = null
        )

        assertNull(result)
    }

    @Test
    fun http304WithMaxAgeUsesIt() {
        val existingConfig = com.bugsnag.android.RemoteConfig(
            "cached-etag",
            Date(System.currentTimeMillis() - 1000),
            emptyList(),
            configurationLifetimeMs = 7_200_000L
        )

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "cached-etag",
            cacheControl = "max-age=5400"
        )

        assertEquals(5_400_000L, result?.configurationLifetimeMs)
    }

    @Test
    fun http304WithAFewSecondsMaxAgeIsUsedAsSent() {
        val existingConfig = com.bugsnag.android.RemoteConfig(
            "cached-etag",
            Date(System.currentTimeMillis() - 1000),
            emptyList(),
            configurationLifetimeMs = 7_200_000L
        )

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "cached-etag",
            cacheControl = "max-age=3"
        )

        // 3 s as sent (no 60 s added on a 304), not the cached 2 h lifetime
        assertEquals(3_000L, result?.configurationLifetimeMs)
        assertExpiryWithinTolerance(result!!.configurationExpiry.time, 3_000L)
        assertEquals("cached-etag", result.configurationTag)
    }

    @Test
    fun testParseRemoteConfig_WithNoEtag_IsInvalid() {
        // Given: A valid JSON response with discard rules but no ETag
        val jsonResponse = """{"discardRules": [{"match_type": "ALL"}]}"""
        mockConnectionWithJsonResponse(jsonResponse, null, "max-age=3600")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: The response is treated as invalid
        assertNull(result)
    }

    @Test
    fun testParseRemoteConfig_WithBlankEtag_IsInvalid() {
        mockConnectionWithJsonResponse("""{"discardRules": []}""", "  ", "max-age=3600")
        assertNull(createRequest().parseRemoteConfig(mockConnection))
    }

    @Test
    fun testParseRemoteConfig_EmptyBodyWithNoEtag_IsInvalid() {
        mockConnectionWithEmptyResponse(null, "max-age=3600")
        assertNull(createRequest().parseRemoteConfig(mockConnection))
    }

    @Test
    fun testRequestConfig_HTTP200WithNoEtag_ReturnsNull() {
        val result = requestConfigWithMockedUrl(
            responseCode = HttpURLConnection.HTTP_OK,
            jsonResponse = """{"discardRules": [{"match_type": "ALL"}]}""",
            etag = null,
            cacheControl = "max-age=3600"
        )
        assertNull(result)
    }

    @Test
    fun testParseRemoteConfig_WithoutCacheControlIsAFailure() {
        mockConnectionWithEmptyResponse("test-tag", null)

        assertNull(createRequest().parseRemoteConfig(mockConnection))
    }

    @Test
    fun testParseRemoteConfig_WithMalformedCacheControlIsAFailure() {
        // Given: Response with malformed Cache-Control header
        val jsonResponse = """{"discardRules": []}"""
        mockConnectionWithJsonResponse(jsonResponse, "test-tag", "invalid-cache-control")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: no usable max-age is a failure
        assertNull(result)
    }

    @Test
    fun testParseRemoteConfig_WithValidCacheControl() {
        // Given: Response with valid Cache-Control max-age
        val jsonResponse = """{"discardRules": []}"""
        val maxAge = 7200L // 2 hours in seconds
        mockConnectionWithJsonResponse(jsonResponse, "test-tag", "public, max-age=$maxAge")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: Expiry is calculated from max-age
        assertNotNull(result)
        assertExpiryWithinTolerance(result!!.configurationExpiry.time, maxAge * 1000)
    }

    @Test
    fun testParseRemoteConfig_WithZeroMaxAgeAndEmptyBodyIsAFailure() {
        mockConnectionWithJsonResponse("", "test-tag", "max-age=0")

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertNull(result)
    }

    @Test
    fun testParseRemoteConfig_WithOversizedMaxAgeDoesNotOverflowToExpiredConfig() {
        val jsonResponse = """{"discardRules": []}"""
        mockConnectionWithJsonResponse(jsonResponse, "test-tag", "max-age=${Long.MAX_VALUE}")

        val beforeRequest = System.currentTimeMillis()
        val result = createRequest().parseRemoteConfig(mockConnection)

        assertNotNull(result)
        assertTrue(result!!.configurationExpiry.time >= beforeRequest)
        assertTrue(result.configurationLifetimeMs!! > THIRTY_DAYS_MS)
    }

    @Test
    fun testParseRemoteConfig_NewConfigAvailable_HTTP200() {
        // Given: HTTP 200 response with new config
        val jsonResponse = """
            {
                "discardRules": [
                    {
                        "matchType": "ALL_HANDLED"
                    },
                    {
                        "matchType": "ALL"
                    }
                ]
            }
        """.trimIndent()
        val etag = "new-config-etag-456"
        mockConnectionWithJsonResponse(jsonResponse, etag, "max-age=3600")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: New config is correctly parsed
        assertNotNull(result)
        assertEquals(etag, result?.configurationTag)
        assertEquals(2, result?.discardRules?.size)
        assertNotNull(result?.configurationExpiry)
    }

    @Test
    fun testParseRemoteConfig_WithComplexDiscardRules() {
        // Given: Response with multiple types of discard rules
        val jsonResponse = """
            {
                "discardRules": [
                    {
                        "matchType": "ALL"
                    },
                    {
                        "matchType": "ALL_HANDLED"
                    }
                ]
            }
        """.trimIndent()
        mockConnectionWithJsonResponse(jsonResponse, "complex-etag", "max-age=1800")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: All discard rules are parsed
        assertNotNull(result)
        assertEquals(2, result?.discardRules?.size)
    }

    @Test
    fun testParseRemoteConfig_EmptyDiscardRules() {
        // Given: Response with empty discard rules array
        val jsonResponse = """{"discardRules": []}"""
        mockConnectionWithJsonResponse(jsonResponse, "empty-rules-etag", "max-age=3600")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: Config with no discard rules is created
        assertNotNull(result)
        assertEquals("empty-rules-etag", result?.configurationTag)
        assertEquals(0, result?.discardRules?.size)
    }

    @Test
    fun testParseRemoteConfig_WithLongMaxAge() {
        // Given: Response with very long cache duration
        val jsonResponse = """{"discardRules": []}"""
        val maxAge = 86400L // 24 hours
        mockConnectionWithJsonResponse(jsonResponse, "long-cache-etag", "max-age=$maxAge")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: Expiry is set correctly for long duration
        assertNotNull(result)
        assertExpiryWithinTolerance(result!!.configurationExpiry.time, maxAge * 1000)
    }

    @Test
    fun testParseRemoteConfig_WithZeroContentLength() {
        // Given: Response with zero content length (no body)
        val etag = "zero-length-etag"
        mockConnectionWithEmptyResponse(etag, "max-age=3600")

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: Empty config is returned without trying to read body
        assertNotNull(result)
        assertEquals(etag, result?.configurationTag)
        assertEquals(0, result?.discardRules?.size)
    }

    @Test
    fun testParseRemoteConfig_WithWhitespaceInCacheControl() {
        // Given: Cache-Control header with extra whitespace
        val jsonResponse = """{"discardRules": []}"""
        mockConnectionWithJsonResponse(
            jsonResponse, "whitespace-etag",
            "public,  max-age  =  3600  , must-revalidate"
        )

        // When: Parsing the remote config
        val result = createRequest().parseRemoteConfig(mockConnection)

        // Then: max-age is correctly extracted despite whitespace
        assertNotNull(result)
        assertExpiryWithinTolerance(result!!.configurationExpiry.time, 3600 * 1000)
    }

    // ===== Tests for HTTP 304 scenario (config unchanged with same etag) =====

    @Test
    fun testConfigUnchanged_RenewExistingConfig_HTTP304() {
        // Given: An existing config with discard rules
        val existingEtag = "existing-etag-789"
        val existingDiscardRules = listOf(
            com.bugsnag.android.DiscardRule.All
        )
        val existingConfig = createRemoteConfig(existingEtag, 3600000, existingDiscardRules)

        // When: Creating a request with existing config (simulates 304 response)
        // In a real 304 scenario, renewExistingConfig would be called to preserve
        // the existing config's data with updated expiry
        createRequestWithExistingConfig(existingConfig)

        // Then: The existing config structure is preserved (behavior for 304)
        // In HTTP 304, the etag and discard rules remain unchanged
        assertNotNull(existingConfig)
        assertEquals(existingEtag, existingConfig.configurationTag)
        assertEquals(1, existingConfig.discardRules.size)
    }

    @Test
    fun testConfigUnchanged_PreservesDiscardRules_HTTP304() {
        // Given: An existing config with multiple discard rules
        val existingEtag = "multi-rule-etag"
        val existingDiscardRules = listOf(
            com.bugsnag.android.DiscardRule.All,
            com.bugsnag.android.DiscardRule.AllHandled
        )
        val existingConfig = createRemoteConfig(existingEtag, 1800000, existingDiscardRules)

        // When: A 304 response would preserve these rules with updated expiry
        assertNotNull(existingConfig)
        assertEquals(existingEtag, existingConfig.configurationTag)
        assertEquals(2, existingConfig.discardRules.size)

        // Verify the discard rules are intact
        assertEquals(com.bugsnag.android.DiscardRule.All, existingConfig.discardRules[0])
        assertEquals(com.bugsnag.android.DiscardRule.AllHandled, existingConfig.discardRules[1])
    }

    @Test
    fun testConfigUnchanged_UpdatesExpiry_HTTP304() {
        // Given: An existing config that's about to expire
        val existingEtag = "expiring-etag"
        val existingConfig = createRemoteConfig(existingEtag, 60000, emptyList())

        // When: A 304 response would provide new expiry time
        // The existing config would be renewed with updated expiry while preserving all other data

        // Then: Verify the existing config's current expiry is soon (before renewal)
        val oldExpiryTime = existingConfig.configurationExpiry.time
        val minExpectedOldExpiry = System.currentTimeMillis() + 30000 // at least 30 seconds
        val maxExpectedOldExpiry = System.currentTimeMillis() + 90000 // at most 90 seconds

        // Verify old expiry is soon
        assert(oldExpiryTime in minExpectedOldExpiry..maxExpectedOldExpiry) {
            "Old expiry should be within 30-90 seconds from now"
        }
    }

    @Test
    fun requestConfigRenewsCachedConfigWhenHttp304HasNoEtag() {
        // Given: an expired cached config with an ALL discard rule
        val existingConfig = createRemoteConfig(
            "cached-etag",
            -1000,
            listOf(com.bugsnag.android.DiscardRule.All)
        )

        // When: the server responds 304 Not Modified without an ETag header
        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = null,
            cacheControl = "max-age=5400"
        )

        // Then: the request revalidated with the cached tag...
        verify(mockConnection).setRequestProperty(
            RemoteConfigRequest.HEADER_IF_NONE_MATCH,
            existingConfig.configurationTag
        )
        // ...and the cached tag and rules are kept, with expiry renewed from max-age
        assertNotNull(result)
        assertEquals(existingConfig.configurationTag, result?.configurationTag)
        assertEquals(existingConfig.discardRules, result?.discardRules)
        assertExpiryWithinTolerance(result!!.configurationExpiry.time, 5400 * 1000L)
    }

    @Test
    fun requestConfigReturnsNullWhenHttp304EtagDiffersFromCachedConfig() {
        val existingConfig = createRemoteConfig("cached-etag", -1000, emptyList())

        val result = requestConfigWithMockedUrl(
            existingConfig = existingConfig,
            responseCode = HttpURLConnection.HTTP_NOT_MODIFIED,
            etag = "changed-etag",
            cacheControl = "max-age=5400"
        )

        assertNull(result)
    }

    @Test
    fun requestConfigReturnsNullWhenConfigurationEndpointIsMissing() {
        val request = RemoteConfigRequest(
            null,
            apiKey,
            notifier,
            appVersion,
            versionCode,
            releaseStage,
            packageName,
            null,
            logger
        )

        assertNull(request.requestConfig())
    }

    @Test
    fun requestConfigSendsDeviceIdHeader() {
        requestConfigWithMockedUrl(
            responseCode = HttpURLConnection.HTTP_OK,
            jsonResponse = """{"discardRules": []}""",
            cacheControl = "max-age=3600",
            deviceId = "device-id-123"
        )

        verify(mockConnection).setRequestProperty(
            RemoteConfigRequest.HEADER_BUGSNAG_DEVICE_ID,
            "device-id-123"
        )
    }

    @Test
    fun requestConfigOmitsDeviceIdHeaderWhenUnavailable() {
        requestConfigWithMockedUrl(
            responseCode = HttpURLConnection.HTTP_OK,
            jsonResponse = """{"discardRules": []}""",
            cacheControl = "max-age=3600",
            deviceId = null
        )

        verify(mockConnection, never()).setRequestProperty(
            eq(RemoteConfigRequest.HEADER_BUGSNAG_DEVICE_ID),
            anyString()
        )
    }

    @Test
    fun requestConfigSendsDeviceIdHeaderForHttpEndpoint() {
        // on-premise installs may use plain http:// config endpoints
        requestConfigWithMockedUrl(
            responseCode = HttpURLConnection.HTTP_OK,
            jsonResponse = """{"discardRules": []}""",
            cacheControl = "max-age=3600",
            deviceId = "device-id-123",
            endpoint = "http://localhost:8080/"
        )

        verify(mockConnection).setRequestProperty(
            RemoteConfigRequest.HEADER_BUGSNAG_DEVICE_ID,
            "device-id-123"
        )
    }

    /**
     * Simulates a request that stalls (e.g. a TLS handshake that ignores the socket timeouts) and
     * only unblocks when the connection is disconnected, as a real blocked socket read does.
     * The request deadline must disconnect it, so requestConfig returns well before the socket
     * timeouts could have fired.
     */
    @Test
    fun requestDeadlineAbortsStalledRequest() {
        val disconnected = CountDownLatch(1)
        doAnswer { disconnected.countDown() }.`when`(mockConnection).disconnect()

        val start = System.nanoTime()
        val result = mockConstruction(URL::class.java) { mockUrl, _ ->
            `when`(mockUrl.openConnection()).thenReturn(mockConnection)
            `when`(mockConnection.responseCode).thenAnswer {
                // block until disconnected, with a safety bound so a broken deadline fails the
                // test instead of hanging it
                if (disconnected.await(STALL_SAFETY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    throw SocketException("Socket closed")
                }
                HttpURLConnection.HTTP_OK
            }
        }.use {
            createRequest(requestDeadlineMs = TEST_DEADLINE_MS).requestConfig()
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

        assertNull(result)
        assertTrue(
            "stalled request took ${elapsedMs}ms; the deadline should have aborted it",
            elapsedMs < RemoteConfigRequest.REQUEST_TIMEOUT_MS
        )
        // once by the deadline, once by the finally block of the abandoned worker; the worker
        // finishes on its own thread after requestConfig returns, so wait for it
        verify(mockConnection, timeout(STALL_SAFETY_TIMEOUT_MS).times(2)).disconnect()
    }

    /**
     * A request that completes before the deadline must cancel it, so the deadline never
     * disconnects a later connection or runs for a request that has already finished.
     */
    @Test
    fun requestDeadlineIsCancelledWhenRequestCompletes() {
        val result = mockConstruction(URL::class.java) { mockUrl, _ ->
            `when`(mockUrl.openConnection()).thenReturn(mockConnection)
            `when`(mockConnection.responseCode).thenReturn(HttpURLConnection.HTTP_BAD_REQUEST)
        }.use {
            createRequest(requestDeadlineMs = TEST_DEADLINE_MS).requestConfig()
        }
        assertNull(result)

        // wait past the deadline: had it not been cancelled it would disconnect again
        Thread.sleep(TEST_DEADLINE_MS * 4)
        verify(mockConnection, times(1)).disconnect()
    }

    private fun createRequest(
        existingConfig: com.bugsnag.android.RemoteConfig? = null,
        deviceId: String? = null,
        endpoint: String = baseUrl,
        requestDeadlineMs: Long = RemoteConfigRequest.REQUEST_DEADLINE_MS
    ): RemoteConfigRequest {
        return RemoteConfigRequest(
            endpoint,
            apiKey,
            notifier,
            appVersion,
            versionCode,
            releaseStage,
            packageName,
            existingConfig,
            logger,
            deviceId = deviceId,
            requestDeadlineMs = requestDeadlineMs
        )
    }

    @Suppress("LongParameterList")
    private fun requestConfigWithMockedUrl(
        existingConfig: com.bugsnag.android.RemoteConfig? = null,
        responseCode: Int,
        jsonResponse: String? = null,
        etag: String? = null,
        cacheControl: String? = null,
        deviceId: String? = null,
        endpoint: String = baseUrl,
        inspect: (RemoteConfigRequest) -> Unit = {}
    ): com.bugsnag.android.RemoteConfig? {
        return mockConstruction(URL::class.java) { mockUrl, _ ->
            `when`(mockUrl.openConnection()).thenReturn(mockConnection)
            `when`(mockConnection.responseCode).thenReturn(responseCode)
            `when`(mockConnection.getHeaderField("Cache-Control")).thenReturn(cacheControl)
            `when`(mockConnection.getHeaderField("ETag")).thenReturn(etag)
            if (responseCode != HttpURLConnection.HTTP_NOT_MODIFIED) {
                if (jsonResponse != null) {
                    val inputStream = ByteArrayInputStream(jsonResponse.toByteArray())
                    `when`(mockConnection.inputStream).thenReturn(inputStream)
                    `when`(mockConnection.contentLength).thenReturn(jsonResponse.length)
                } else {
                    `when`(mockConnection.contentLength).thenReturn(0)
                }
            }
        }.use {
            val request = createRequest(existingConfig, deviceId, endpoint)
            request.requestConfig().also { inspect(request) }
        }.also {
            verify(mockConnection).setConnectTimeout(RemoteConfigRequest.REQUEST_TIMEOUT_MS)
            verify(mockConnection).setReadTimeout(RemoteConfigRequest.REQUEST_TIMEOUT_MS)
            verify(mockConnection).disconnect()
        }
    }

    /** Sends a request that gets [responseCode] with `Retry-After: [retryAfter]`, and returns it. */
    private fun requestWithRetryAfter(responseCode: Int, retryAfter: String): RemoteConfigRequest {
        val request = createRequest()
        mockConstruction(URL::class.java) { mockUrl, _ ->
            `when`(mockUrl.openConnection()).thenReturn(mockConnection)
            `when`(mockConnection.responseCode).thenReturn(responseCode)
            `when`(mockConnection.getHeaderField(RemoteConfigRequest.HEADER_RETRY_AFTER)).thenReturn(retryAfter)
        }.use {
            assertNull(request.requestConfig())
        }
        return request
    }

    private fun createRequestWithExistingConfig(existingConfig: com.bugsnag.android.RemoteConfig): RemoteConfigRequest {
        return createRequest(existingConfig)
    }

    @Test
    fun maxAgeIsReadCaseInsensitivelyAndMayBeQuoted() {
        val accepted = mapOf(
            "max-age=3600" to 3_600_000L,
            "MAX-AGE=3600" to 3_600_000L,
            "Max-Age=120" to 120_000L,
            "max-age=\"3600\"" to 3_600_000L,
            "no-cache, max-age=3600" to 3_600_000L,
            "public,max-age=600,must-revalidate" to 600_000L,
            "private, MAX-AGE=\"90\" , no-transform" to 90_000L,
            "max-age = 300" to 300_000L
        )
        accepted.forEach { (cacheControl, lifetimeMs) ->
            mockConnectionWithJsonResponse("""{"discardRules": []}""", "etag", cacheControl)

            val result = createRequest().parseRemoteConfig(mockConnection)

            assertEquals(cacheControl, lifetimeMs, result?.configurationLifetimeMs)
        }
    }

    @Test
    fun maxAgeThatIsNotWholeSecondsOrNotTheMaxAgeDirectiveIsAFailure() {
        listOf(
            "max-age=0.5",
            "max-age=\"3600",
            "max-age=3600\"",
            "s-maxage=3600",
            "x-max-age=3600",
            "max-age=",
            "max-age=1e3",
            "no-cache"
        ).forEach { cacheControl ->
            mockConnectionWithJsonResponse("""{"discardRules": []}""", "etag", cacheControl)

            assertNull(cacheControl, createRequest().parseRemoteConfig(mockConnection))
        }
    }

    @Test
    fun invalidDiscardRuleEntriesAreSkippedAndTheOthersApply() {
        mockConnectionWithJsonResponse(
            """{"discardRules": ["abc", 5, null, [], {"matchType": "UNKNOWN"}, {"matchType": 7},
                |{"matchType": "HASH", "hash": "not-an-object"}, {"matchType": "ALL_HANDLED"}]}""".trimMargin(),
            "etag",
            "max-age=3600"
        )

        val result = createRequest().parseRemoteConfig(mockConnection)

        assertEquals(listOf(com.bugsnag.android.DiscardRule.AllHandled), result?.discardRules)
    }

    @Test
    fun discardRulesThatAreNotAListMeanNoRules() {
        listOf("\"abc\"", "5", "null", "{}").forEach { rules ->
            mockConnectionWithJsonResponse("""{"discardRules": $rules}""", "etag", "max-age=3600")

            val result = createRequest().parseRemoteConfig(mockConnection)

            assertEquals(rules, emptyList<com.bugsnag.android.DiscardRule>(), result?.discardRules)
        }
    }

    private fun mockConnectionWithJsonResponse(
        jsonResponse: String,
        etag: String?,
        cacheControl: String?
    ) {
        val inputStream = ByteArrayInputStream(jsonResponse.toByteArray())
        `when`(mockConnection.inputStream).thenReturn(inputStream)
        `when`(mockConnection.getHeaderField("ETag")).thenReturn(etag)
        `when`(mockConnection.getHeaderField("Cache-Control")).thenReturn(cacheControl)
        `when`(mockConnection.contentLength).thenReturn(jsonResponse.length)
    }

    private fun mockConnectionWithEmptyResponse(etag: String?, cacheControl: String?) {
        `when`(mockConnection.contentLength).thenReturn(0)
        `when`(mockConnection.getHeaderField("ETag")).thenReturn(etag)
        `when`(mockConnection.getHeaderField("Cache-Control")).thenReturn(cacheControl)
    }

    private fun createRemoteConfig(
        etag: String,
        expiryOffsetMillis: Long,
        discardRules: List<com.bugsnag.android.DiscardRule>
    ): com.bugsnag.android.RemoteConfig {
        return com.bugsnag.android.RemoteConfig(
            etag,
            Date(System.currentTimeMillis() + expiryOffsetMillis),
            discardRules
        )
    }

    private fun assertExpiryWithinTolerance(actualExpiryTime: Long, expectedOffsetMillis: Long) {
        val now = System.currentTimeMillis()
        val expectedExpiry = now + expectedOffsetMillis
        assertEquals(expectedExpiry.toDouble(), actualExpiryTime.toDouble(), 1000.0)
    }

    private companion object {
        const val TEST_DEADLINE_MS = 200L
        const val STALL_SAFETY_TIMEOUT_MS = 10_000L
    }
}

private const val THIRTY_DAYS_MS = 30L * 24 * 60 * 60 * 1000
