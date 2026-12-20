package com.spencehouse.logue.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ServerErrorParserTest {

    @Test
    fun parsesHondaCigErrorResponseWithCodeAndMessage() {
        val rawBody = """
            {
              "status": "FAILURE",
              "responseBody": {
                "cigServiceRequestId": "abc-123",
                "errorCode": "0001-01-2026",
                "errorMessage": "Vehicle is moving and cannot be located"
              }
            }
        """.trimIndent()

        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Vehicle Location Failed",
            httpCode = 400,
            rawBody = rawBody,
        )

        assertEquals("Vehicle Location Failed", error.title)
        assertTrue(error.message.contains("moving", ignoreCase = true))
        assertEquals("Vehicle is moving and cannot be located", error.serverDetails)
        assertEquals("0001-01-2026", error.errorCode)
        assertEquals(400, error.httpStatusCode)
        assertTrue(error.hasServerInfo)
    }

    @Test
    fun parsesInvalidPinErrorIntoUserFriendlyMessage() {
        val rawBody = """
            {
              "status": "FAILURE",
              "responseBody": {
                "errorCode": "PIN_ERR_01",
                "errorMessage": "Invalid PIN provided"
              }
            }
        """.trimIndent()

        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Lock Doors Failed",
            httpCode = 400,
            rawBody = rawBody,
        )

        assertTrue(error.message.contains("4-digit PIN", ignoreCase = true))
        assertEquals("Invalid PIN provided", error.serverDetails)
        assertEquals("PIN_ERR_01", error.errorCode)
    }

    @Test
    fun parsesHidasOAuthErrorDuringLogin() {
        val rawBody = """
            {
              "error": "invalid_grant",
              "error_description": "Invalid username or password"
            }
        """.trimIndent()

        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Sign In Failed",
            httpCode = 401,
            rawBody = rawBody,
        )

        assertTrue(error.message.contains("email or password", ignoreCase = true))
        assertEquals("Invalid username or password", error.serverDetails)
        assertEquals(401, error.httpStatusCode)
    }

    @Test
    fun parsesClarityGtcErrorAndStatusHeader() {
        val rawBody = """
            {
              "rmt_data": {
                "response": "NG",
                "result_status": "Failure",
                "err_code": "E204",
                "err_msg": "Vehicle is not plugged in"
              }
            }
        """.trimIndent()

        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Start Charging Failed",
            httpCode = 200,
            rawBody = rawBody,
            statusHeader = "803",
        )

        assertTrue(error.message.contains("plugged in", ignoreCase = true))
        assertEquals("Vehicle is not plugged in", error.serverDetails)
        assertEquals("E204", error.errorCode)
        // HTTP 200 should not be surfaced as an HTTP error badge
        assertNull(error.httpStatusCode)
    }

    @Test
    fun parsesClaritySessionExpiredStatusHeader() {
        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Start Climate Failed",
            httpCode = 200,
            rawBody = """{"rmt_data":{"response":"NG","result_status":"Failure"}}""",
            statusHeader = "803",
        )

        assertTrue(error.message.contains("session has expired", ignoreCase = true))
        assertNull(error.serverDetails)
        assertEquals("803", error.errorCode)
    }

    @Test
    fun ignoresHtmlErrorPagesAndProvidesFriendlyServerUnavailableMessage() {
        val htmlBody = "<html><head><title>503 Service Unavailable</title></head><body><h1>503 Service Unavailable</h1></body></html>"

        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Refresh Failed",
            httpCode = 503,
            rawBody = htmlBody,
        )

        assertTrue(error.message.contains("experiencing an issue", ignoreCase = true))
        assertNull(error.serverDetails)
        assertEquals(503, error.httpStatusCode)
    }

    @Test
    fun parsesApigeeFaultPayload() {
        val rawBody = """
            {
              "fault": {
                "faultstring": "Invalid Access Token",
                "detail": {
                  "errorcode": "oauth.v2.InvalidAccessToken"
                }
              }
            }
        """.trimIndent()

        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Refresh Failed",
            httpCode = 401,
            rawBody = rawBody,
        )

        assertTrue(error.message.contains("session has expired", ignoreCase = true))
        assertEquals("Invalid Access Token", error.serverDetails)
        assertEquals("oauth.v2.InvalidAccessToken", error.errorCode)
        assertEquals(401, error.httpStatusCode)
    }

    @Test
    fun handlesUnknownHostExceptionWithOfflineMessage() {
        val error = ServerErrorParser.fromThrowable(
            throwable = UnknownHostException("Unable to resolve host \"wsc.hondaweb.com\": No address associated with hostname"),
            actionTitle = "Refresh Failed",
        )

        assertEquals("No Internet Connection", error.title)
        assertTrue(error.message.contains("Wi-Fi or cellular", ignoreCase = true))
        assertFalse(error.hasServerInfo)
        assertTrue(error.isTransientNetworkError)
    }

    @Test
    fun handlesSocketTimeoutException() {
        val error = ServerErrorParser.fromThrowable(
            throwable = SocketTimeoutException("Read timed out"),
            actionTitle = "Start Climate Failed",
        )

        assertEquals("Request Timed Out", error.title)
        assertTrue(error.message.contains("took too long", ignoreCase = true))
        assertTrue(error.isTransientNetworkError)
    }

    @Test
    fun marksServerHttpErrorsAsNonTransient() {
        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Start Climate Failed",
            httpCode = 400,
            rawBody = """{"status":"FAILURE","responseBody":{"errorCode":"E1","errorMessage":"Invalid PIN"}}""",
        )

        assertFalse(error.isTransientNetworkError)
    }

    @Test
    fun unwrapsServerApiExceptionWithoutLosingDetails() {
        val original = AppError(
            title = "Start Climate Failed",
            message = "Honda's servers rejected this request.",
            serverDetails = "Battery level too low for remote climate",
            errorCode = "EV-LOW-BAT",
            httpStatusCode = 400,
        )

        val unwrapped = ServerErrorParser.fromThrowable(
            throwable = ServerApiException(original),
            actionTitle = "Ignored Fallback Title",
        )

        assertEquals(original, unwrapped)
        val summary = unwrapped.toSummary()
        assertTrue(summary.contains("Battery level too low"))
        assertTrue(summary.contains("EV-LOW-BAT"))
        assertTrue(summary.contains("HTTP 400"))
    }

    @Test
    fun extractsEmbeddedJsonFromLegacyExceptionMessage() {
        val legacyException = Exception("""Command failed (400): {"status":"FAILURE","responseBody":{"errorCode":"E-99","errorMessage":"Door ajar"}}""")

        val error = ServerErrorParser.fromThrowable(
            throwable = legacyException,
            actionTitle = "Lock Doors Failed",
        )

        assertEquals("Door ajar", error.serverDetails)
        assertEquals("E-99", error.errorCode)
        assertEquals(400, error.httpStatusCode)
    }

    @Test
    fun parsesHidas20009Http400WithLockoutGuidanceAndNoUnauthorizedWording() {
        val rawBody = """
            {
               "error_code": "HIDAS20009",
               "error_description": "User authentication failed. An error occurred while authenticating user..",
               "request_status": "failed"
            }
        """.trimIndent()

        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Sign In Failed",
            httpCode = 400,
            rawBody = rawBody,
        )

        assertEquals("Sign In Failed", error.title)
        assertEquals("HIDAS20009", error.errorCode)
        assertEquals(400, error.httpStatusCode)
        assertTrue(error.message.contains("temporarily locked", ignoreCase = true))
        assertFalse(error.message.contains("unauthorized", ignoreCase = true))
        assertFalse(error.title.contains("unauthorized", ignoreCase = true))
        assertFalse(error.isRetryable)
        assertTrue(error.isAuthCredentialOrLockoutError)
    }

    @Test
    fun parsesExplicitLockoutHttp400WithAccountLockedTitleAndNotUnauthorized() {
        val rawBody = """
            {
               "error_code": "HIDAS20009",
               "error_description": "User authentication failed. Account is locked for 20 minutes."
            }
        """.trimIndent()

        val error = ServerErrorParser.fromHttpError(
            actionTitle = "Sign In Failed",
            httpCode = 400,
            rawBody = rawBody,
        )

        assertEquals("Account Temporarily Locked", error.title)
        assertTrue(error.message.contains("temporarily locked", ignoreCase = true))
        assertFalse(error.message.contains("unauthorized", ignoreCase = true))
        assertFalse(error.isRetryable)
        assertTrue(error.isAuthCredentialOrLockoutError)
    }
}
