package com.spencehouse.logue.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Structured, user-friendly representation of an application or server error.
 */
data class AppError(
    val title: String,
    val message: String,
    val serverDetails: String? = null,
    val errorCode: String? = null,
    val httpStatusCode: Int? = null,
    val isRetryable: Boolean = true,
    val isTransientNetworkError: Boolean = false,
    val isAuthCredentialOrLockoutError: Boolean = false,
) {
    val hasServerInfo: Boolean
        get() = !serverDetails.isNullOrBlank() || !errorCode.isNullOrBlank() || httpStatusCode != null

    /**
     * Concise single-string summary suitable for notifications or exception messages.
     */
    fun toSummary(): String = buildString {
        append(message)
        val details = serverDetails?.trim()?.takeIf { it.isNotEmpty() }
        val code = errorCode?.trim()?.takeIf { it.isNotEmpty() }
        if (details != null && !message.contains(details, ignoreCase = true)) {
            append(" Server details: ")
            append(details)
        }
        val metaParts = buildList {
            if (code != null) add("Code: $code")
            if (httpStatusCode != null) add("HTTP $httpStatusCode")
        }
        if (metaParts.isNotEmpty()) {
            append(" (")
            append(metaParts.joinToString(" · "))
            append(")")
        }
    }
}

/**
 * Exception carrying a parsed [AppError] so service layers can preserve rich server
 * details while keeping standard Kotlin [Result] return types.
 */
class ServerApiException(
    val appError: AppError,
    cause: Throwable? = null,
) : Exception(appError.toSummary(), cause)

/**
 * Parses HTTP error bodies (Honda WSC/CIG, HIDAS OAuth, Clarity GTC, Apigee, plain text, HTML)
 * and runtime/network exceptions into user-friendly [AppError] instances.
 */
object ServerErrorParser {

    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

    private val messageKeys = listOf(
        "errorMessage",
        "error_message",
        "error_description",
        "errorDescription",
        "errorDesc",
        "error_desc",
        "errorMsg",
        "errMsg",
        "err_msg",
        "errMessage",
        "err_message",
        "errorText",
        "error_text",
        "faultstring",
        "statusMessage",
        "status_message",
        "statusDescription",
        "statusDesc",
        "resultMessage",
        "result_message",
        "message",
        "msg",
        "detail",
        "details",
        "reason",
        "description",
        "cause",
    )

    private val secondaryMessageKeys = listOf(
        "error",
        "result_status",
        "request_status",
        "status",
    )

    private val codeKeys = listOf(
        "errorCode",
        "error_code",
        "err_code",
        "errCode",
        "errorcode",
        "code",
        "statusCode",
        "status_code",
    )

    private val nestedContainerKeys = listOf(
        "responseBody",
        "rmt_data",
        "fault",
        "error",
        "detail",
        "errors",
        "header",
        "status",
    )

    private val genericStatusTokens = setOf(
        "failure",
        "fail",
        "failed",
        "error",
        "ng",
        "false",
        "true",
        "unknown",
        "null",
    )

    data class ExtractedServerInfo(
        val message: String? = null,
        val errorCode: String? = null,
    )

    fun fromHttpError(
        actionTitle: String,
        httpCode: Int? = null,
        rawBody: String? = null,
        statusHeader: String? = null,
        fallbackMessage: String? = null,
        isRetryable: Boolean = true,
    ): AppError {
        val extracted = extractServerInfo(rawBody, statusHeader)
        val serverMessage = extracted.message
        val errorCode = extracted.errorCode

        val combinedForMatching = buildString {
            if (!serverMessage.isNullOrBlank()) append(serverMessage).append(' ')
            if (!errorCode.isNullOrBlank()) append(errorCode).append(' ')
            if (!rawBody.isNullOrBlank() && !isHtml(rawBody)) append(rawBody)
        }.lowercase()

        val isAuthAction = actionTitle.contains("sign in", ignoreCase = true) ||
            actionTitle.contains("login", ignoreCase = true) ||
            actionTitle.contains("auth", ignoreCase = true)

        val isCredentialOrLockoutError = isAuthCredentialOrLockoutCondition(
            combinedLower = combinedForMatching,
            errorCode = errorCode,
            httpCode = httpCode,
            isAuthAction = isAuthAction,
        )

        val friendlyMessage = matchKnownServerCondition(
            combinedLower = combinedForMatching,
            errorCode = errorCode,
            statusHeader = statusHeader,
            httpCode = httpCode,
            isAuthAction = isAuthAction,
        ) ?: messageForHttpStatus(httpCode, isAuthAction)
            ?: fallbackMessage
            ?: "Unable to complete this request. Please try again."

        val isExplicitLockout = (combinedForMatching.contains("account") && combinedForMatching.contains("lock")) ||
            combinedForMatching.contains("locked out") ||
            combinedForMatching.contains("too many failed")

        val resolvedTitle = if (isExplicitLockout && isAuthAction) {
            "Account Temporarily Locked"
        } else {
            actionTitle
        }

        return AppError(
            title = resolvedTitle,
            message = friendlyMessage,
            serverDetails = serverMessage,
            errorCode = errorCode,
            httpStatusCode = httpCode?.takeIf { it >= 400 },
            isRetryable = isRetryable && !isCredentialOrLockoutError,
            isAuthCredentialOrLockoutError = isCredentialOrLockoutError,
        )
    }

    fun fromThrowable(
        throwable: Throwable,
        actionTitle: String,
        fallbackMessage: String? = null,
        isRetryable: Boolean = true,
    ): AppError {
        if (throwable is ServerApiException) {
            return throwable.appError
        }

        // Inspect cause chain for known network / connectivity exceptions first
        val causes = generateSequence(throwable) { it.cause }.take(6).toList()

        val unknownHost = causes.firstOrNull {
            it is UnknownHostException ||
                it.message?.contains("Unable to resolve host", ignoreCase = true) == true ||
                it.message?.contains("No address associated with hostname", ignoreCase = true) == true
        }
        if (unknownHost != null) {
            return AppError(
                title = "No Internet Connection",
                message = "Unable to reach Honda's servers. Please check your Wi-Fi or cellular connection and try again.",
                isRetryable = true,
                isTransientNetworkError = true,
            )
        }

        val timeout = causes.firstOrNull {
            it is SocketTimeoutException ||
                it.message?.contains("timed out", ignoreCase = true) == true ||
                it.message?.contains("timeout", ignoreCase = true) == true
        }
        if (timeout != null) {
            return AppError(
                title = "Request Timed Out",
                message = "Honda's servers took too long to respond. Your vehicle may be in an area with weak cellular signal, or the server is busy. Please try again.",
                serverDetails = cleanNonTrivialMessage(timeout.message),
                isRetryable = true,
                isTransientNetworkError = true,
            )
        }

        val sslError = causes.firstOrNull { it is SSLException }
        if (sslError != null) {
            return AppError(
                title = "Secure Connection Error",
                message = "Could not establish a secure connection to Honda's servers. Please check your network or device date and time, then try again.",
                serverDetails = cleanNonTrivialMessage(sslError.message),
                isRetryable = true,
            )
        }

        val connectError = causes.firstOrNull { it is ConnectException }
        if (connectError != null) {
            return AppError(
                title = "Server Unreachable",
                message = "Could not connect to Honda's servers right now. Please check your connection and try again shortly.",
                serverDetails = cleanNonTrivialMessage(connectError.message),
                isRetryable = true,
                isTransientNetworkError = true,
            )
        }

        val ioError = causes.firstOrNull { it is IOException }
        if (ioError != null) {
            return AppError(
                title = "Network Error",
                message = "A network problem interrupted communication with Honda's servers. Please try again.",
                serverDetails = cleanNonTrivialMessage(ioError.message),
                isRetryable = true,
                isTransientNetworkError = true,
            )
        }

        val rawMsg = throwable.message?.trim().orEmpty()

        // If an exception message contains embedded JSON from a server, parse it cleanly
        val jsonStart = rawMsg.indexOf('{')
        val jsonEnd = rawMsg.lastIndexOf('}')
        if (jsonStart >= 0 && jsonEnd > jsonStart) {
            val embeddedJson = rawMsg.substring(jsonStart, jsonEnd + 1)
            val parsed = extractServerInfo(embeddedJson, null)
            if (parsed.message != null || parsed.errorCode != null) {
                return fromHttpError(
                    actionTitle = actionTitle,
                    httpCode = extractHttpCodeFromText(rawMsg),
                    rawBody = embeddedJson,
                    fallbackMessage = fallbackMessage,
                    isRetryable = isRetryable,
                )
            }
        }

        // Check known patterns even in plain exception messages
        val isAuthAction = actionTitle.contains("sign in", ignoreCase = true) ||
            actionTitle.contains("login", ignoreCase = true) ||
            actionTitle.contains("auth", ignoreCase = true)
        val extractedHttpCode = extractHttpCodeFromText(rawMsg)
        val isCredentialOrLockoutError = isAuthCredentialOrLockoutCondition(
            combinedLower = rawMsg.lowercase(),
            errorCode = null,
            httpCode = extractedHttpCode,
            isAuthAction = isAuthAction,
        )
        val knownMatch = matchKnownServerCondition(
            combinedLower = rawMsg.lowercase(),
            errorCode = null,
            statusHeader = null,
            httpCode = extractedHttpCode,
            isAuthAction = isAuthAction,
        )
        if (knownMatch != null) {
            return AppError(
                title = actionTitle,
                message = knownMatch,
                serverDetails = cleanNonTrivialMessage(rawMsg),
                httpStatusCode = extractedHttpCode,
                isRetryable = isRetryable && !isCredentialOrLockoutError,
                isAuthCredentialOrLockoutError = isCredentialOrLockoutError,
            )
        }

        // MQTT / live connection errors
        if (causes.any { it.javaClass.name.contains("Mqtt", ignoreCase = true) } ||
            rawMsg.startsWith("Connection lost", ignoreCase = true) ||
            rawMsg.startsWith("Connect failed", ignoreCase = true)
        ) {
            return AppError(
                title = "Live Connection Interrupted",
                message = "The live connection to your vehicle's telemetry service was interrupted. Pull down to refresh and reconnect.",
                serverDetails = cleanNonTrivialMessage(rawMsg),
                isRetryable = true,
                isTransientNetworkError = true,
            )
        }

        return AppError(
            title = actionTitle,
            message = fallbackMessage ?: "Something went wrong while completing your request. Please try again.",
            serverDetails = cleanNonTrivialMessage(rawMsg),
            httpStatusCode = extractHttpCodeFromText(rawMsg),
            isRetryable = isRetryable,
        )
    }

    fun extractServerInfo(rawBody: String?, statusHeader: String? = null): ExtractedServerInfo {
        val cleanedHeaderCode = statusHeader?.trim()
            ?.takeIf { it.isNotEmpty() && it != "0" && it != "200" && !it.equals("null", ignoreCase = true) }

        val trimmed = rawBody?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) {
            return ExtractedServerInfo(message = null, errorCode = cleanedHeaderCode)
        }

        if (isHtml(trimmed)) {
            return ExtractedServerInfo(message = null, errorCode = cleanedHeaderCode)
        }

        // Try parsing as JSON
        val jsonElement: JsonElement? = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                lenientJson.parseToJsonElement(trimmed)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

        if (jsonElement != null) {
            val message = findFirstString(jsonElement, messageKeys, allowGeneric = false)
                ?: findFirstString(jsonElement, secondaryMessageKeys, allowGeneric = false)
            val code = findFirstString(jsonElement, codeKeys, allowGeneric = true)
                ?: cleanedHeaderCode
            return ExtractedServerInfo(
                message = message?.take(400),
                errorCode = code?.take(80),
            )
        }

        // Plain non-JSON, non-HTML server text
        val plain = trimmed.take(300).takeUnless { it.lowercase() in genericStatusTokens }
        return ExtractedServerInfo(
            message = plain,
            errorCode = cleanedHeaderCode,
        )
    }

    private fun findFirstString(
        element: JsonElement,
        keys: List<String>,
        allowGeneric: Boolean,
        depth: Int = 0,
    ): String? {
        if (depth > 5) return null
        return when (element) {
            is JsonObject -> {
                // 1. Check direct keys at this level in priority order
                for (key in keys) {
                    val value = element[key]
                    if (value is JsonPrimitive) {
                        val content = value.content.trim()
                        if (isUsableValue(content, allowGeneric)) {
                            return content
                        }
                    }
                }
                // 2. Check known nested containers in priority order
                for (containerKey in nestedContainerKeys) {
                    val nested = element[containerKey] ?: continue
                    val found = findFirstString(nested, keys, allowGeneric, depth + 1)
                    if (found != null) return found
                }
                // 3. Check any remaining object/array values
                for ((k, v) in element) {
                    if (k in nestedContainerKeys) continue
                    if (v is JsonObject || v is JsonArray) {
                        val found = findFirstString(v, keys, allowGeneric, depth + 1)
                        if (found != null) return found
                    }
                }
                null
            }
            is JsonArray -> {
                for (item in element) {
                    val found = findFirstString(item, keys, allowGeneric, depth + 1)
                    if (found != null) return found
                }
                null
            }
            else -> null
        }
    }

    private fun isUsableValue(value: String, allowGeneric: Boolean): Boolean {
        if (value.isEmpty() || value.equals("null", ignoreCase = true)) return false
        if (!allowGeneric && value.lowercase() in genericStatusTokens) return false
        return true
    }

    private fun isHtml(text: String): Boolean {
        val sample = text.trimStart().take(200).lowercase()
        return sample.startsWith("<!doctype") ||
            sample.startsWith("<html") ||
            sample.contains("<html") ||
            sample.contains("<body")
    }

    private fun isAuthCredentialOrLockoutCondition(
        combinedLower: String,
        errorCode: String?,
        httpCode: Int?,
        isAuthAction: Boolean,
    ): Boolean {
        val normalizedCode = errorCode?.trim()?.uppercase().orEmpty()
        if (normalizedCode == "HIDAS20009" || combinedLower.contains("hidas20009")) return true
        if (combinedLower.contains("account") && combinedLower.contains("lock")) return true
        if (combinedLower.contains("locked out") || combinedLower.contains("too many failed")) return true
        if (combinedLower.contains("invalid_grant") ||
            combinedLower.contains("invalid credentials") ||
            combinedLower.contains("invalid username") ||
            combinedLower.contains("invalid password") ||
            combinedLower.contains("bad credentials") ||
            combinedLower.contains("incorrect password") ||
            combinedLower.contains("authentication failed")
        ) {
            return true
        }
        if (isAuthAction && (httpCode == 400 || httpCode == 401 || httpCode == 403 || httpCode == 429)) {
            return true
        }
        return false
    }

    private fun matchKnownServerCondition(
        combinedLower: String,
        errorCode: String?,
        statusHeader: String?,
        httpCode: Int?,
        isAuthAction: Boolean,
    ): String? {
        if (combinedLower.isEmpty() && statusHeader.isNullOrBlank() && errorCode.isNullOrBlank()) return null

        val normalizedCode = errorCode?.trim()?.uppercase().orEmpty()

        return when {
            combinedLower.contains("scope is invalid") ->
                "Honda's servers indicated this vehicle does not have an active EV / OnStar connected services plan."

            (combinedLower.contains("account") && combinedLower.contains("lock")) ||
                combinedLower.contains("locked out") ||
                combinedLower.contains("too many failed") ->
                "Your HondaLink account appears to be temporarily locked. Please wait before trying again (lockouts typically last about 20 minutes) or reset your password on HondaLink."

            normalizedCode == "HIDAS20009" ||
                combinedLower.contains("hidas20009") ||
                (httpCode == 400 && combinedLower.contains("authentication failed")) ->
                "HondaLink could not complete sign-in. Your account may be temporarily locked (lockouts typically last about 20 minutes after repeated attempts), or your email and password may not match. Please wait before trying again or verify your account on HondaLink."

            combinedLower.contains("invalid_grant") ||
                combinedLower.contains("invalid credentials") ||
                combinedLower.contains("invalid username") ||
                combinedLower.contains("invalid password") ||
                combinedLower.contains("bad credentials") ||
                combinedLower.contains("incorrect password") ||
                combinedLower.contains("authentication failed") ->
                "Your HondaLink email or password was not accepted. Please verify your credentials carefully—repeated failed attempts can temporarily lock your HondaLink account."

            combinedLower.contains("pin") && (
                combinedLower.contains("invalid") ||
                    combinedLower.contains("incorrect") ||
                    combinedLower.contains("wrong") ||
                    combinedLower.contains("mismatch") ||
                    combinedLower.contains("lock")
                ) ->
                "Your 4-digit PIN was rejected by Honda's servers. Please verify your PIN and try again."

            combinedLower.contains("token") && (combinedLower.contains("expired") || combinedLower.contains("invalid")) ->
                "Your HondaLink session has expired. Please try again, or sign out and sign back in."

            combinedLower.contains("in progress") || combinedLower.contains("already running") ->
                "Another command is already in progress on your vehicle. Please wait a moment and try again."

            combinedLower.contains("ignition") || combinedLower.contains("vehicle is moving") || combinedLower.contains("while driving") ->
                "Your vehicle cannot perform this action right now because the ignition is on or the vehicle is moving."

            combinedLower.contains("not plugged") || combinedLower.contains("unplugged") ->
                "Your vehicle must be plugged in before charging can start."

            combinedLower.contains("not supported") ->
                "This feature is not supported for your selected vehicle."

            combinedLower.contains("no vehicles found") ->
                "No vehicles were found on your HondaLink account. Please verify your vehicle is linked in the official HondaLink app."

            statusHeader == "803" ->
                "Your HondaLink session has expired. Please try again, or sign out and sign back in."

            isAuthAction && httpCode == 400 ->
                "HondaLink could not complete sign-in. Your account may be temporarily locked (typically about 20 minutes after repeated attempts), or your email and password could not be verified. Please wait before trying again."

            else -> null
        }
    }

    private fun messageForHttpStatus(httpCode: Int?, isAuthAction: Boolean): String? = when (httpCode) {
        400 -> if (isAuthAction) {
            "HondaLink could not complete sign-in. Your account may be temporarily locked, or your email and password could not be verified. Please wait before trying again."
        } else {
            "Honda's servers rejected this request. Please check your settings and try again."
        }
        401 -> if (isAuthAction) {
            "Your HondaLink email or password was not accepted. Please double-check your credentials before trying again."
        } else {
            "Your HondaLink session is no longer valid. Please try again, or sign out and sign back in."
        }
        403 -> "Access was denied by Honda's servers. Please confirm your HondaLink subscription and permissions are active."
        404 -> "The requested service could not be found on Honda's servers. This feature may not be supported for your vehicle."
        408, 504 -> "Honda's servers took too long to respond. Your vehicle may have weak cellular reception. Please try again."
        429 -> "Too many requests were sent to Honda's servers. Please wait before trying again."
        in 500..599 -> "Honda's servers are currently experiencing an issue. Please try again in a few moments."
        else -> null
    }

    private fun extractHttpCodeFromText(text: String): Int? {
        val match = Regex("""\b([45]\d{2})\b""").find(text)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun cleanNonTrivialMessage(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null
        if (isHtml(trimmed)) return null
        return trimmed.take(300)
    }
}
