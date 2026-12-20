package com.spencehouse.logue.service.telematics

import android.util.Log
import com.spencehouse.logue.service.AppError
import com.spencehouse.logue.service.AuthService
import com.spencehouse.logue.service.Config
import com.spencehouse.logue.service.DashboardData
import com.spencehouse.logue.service.ServerApiException
import com.spencehouse.logue.service.ServerErrorParser
import com.spencehouse.logue.service.SessionManager
import com.spencehouse.logue.service.remote.HondaWscApi
import com.spencehouse.logue.service.remote.dto.AcSetting
import com.spencehouse.logue.service.remote.dto.CigTokenRequest
import com.spencehouse.logue.service.remote.dto.CigTokenResponseBody
import com.spencehouse.logue.service.remote.dto.ClimateRequest
import com.spencehouse.logue.service.remote.dto.DashboardLatestRequest
import com.spencehouse.logue.service.remote.dto.DashboardRequest
import com.spencehouse.logue.service.remote.dto.RemoteCommandRequest
import com.spencehouse.logue.service.remote.dto.TargetChargeLevelRequest
import com.spencehouse.logue.service.remote.dto.Vehicle
import com.spencehouse.logue.service.remote.dto.VehicleControl
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

/**
 * Telematics handler for HondaLink Connect vehicles (such as the 2018 Honda Clarity PHEV,
 * TelematicsPlatform `2ZSPHEV`, and other non-Ultium HondaLink vehicles).
 *
 * Uses the `HondaLinkAndroidApp0074` OAuth token and `HONDALINK CONNECT` WSC headers,
 * with fallback across HondaLink Connect's dashboard and charge endpoints.
 */
@Singleton
class HondaLinkTelematicsHandler @Inject constructor(
    private val wscApi: HondaWscApi,
    private val authService: AuthService,
    private val sessionManager: SessionManager,
) : VehicleTelematicsHandler {

    private val tag = "HondaLinkTelematicsHandler"

    companion object {
        private const val CLARITY_DEVICE_ID = "b7a5e8f0-1c2d-4e3f-9a8b-7c6d5e4f3a2b"
    }

    private fun isClarityPhev(vehicle: Vehicle): Boolean = vehicle.isClarityPhev

    private fun serverFailure(
        actionTitle: String,
        httpCode: Int? = null,
        rawBody: String? = null,
        statusHeader: String? = null,
        fallbackMessage: String,
    ): Result<Nothing> = Result.failure(
        ServerApiException(
            ServerErrorParser.fromHttpError(
                actionTitle = actionTitle,
                httpCode = httpCode,
                rawBody = rawBody,
                statusHeader = statusHeader,
                fallbackMessage = fallbackMessage,
            ),
        ),
    )

    private var claritySessionCookies: String? = null
    private var clarityCookiesExpiryTime: Long = 0L

    private suspend fun ensureClaritySessionCookies(): Result<String> {
        val now = System.currentTimeMillis()
        val cached = claritySessionCookies
        if (cached != null && now < clarityCookiesExpiryTime) {
            return Result.success(cached)
        }

        return try {
            val todayGmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }.format(Date())
            val serviceSalt = "DL2mBuVQsT7d54c2xaDf94jYe8D35c2p"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest((serviceSalt + todayGmt).toByteArray(Charsets.UTF_8))
            val serviceKey = digest.joinToString("") { "%02x".format(it) }

            val authHeaders = mapOf(
                "X-Service-Key" to serviceKey,
                "X-App-Id" to "hondalink.android",
                "X-App-Version" to "1.0",
                "X-Device-Id" to CLARITY_DEVICE_ID,
                "User-Agent" to "okhttp/4.12.0",
            )

            val authResp = wscApi.getClarityVinServiceAuth(authHeaders)
            if (!authResp.isSuccessful) {
                val errorBody = authResp.errorBody()?.string()
                return serverFailure(
                    actionTitle = "HondaLink Session Failed",
                    httpCode = authResp.code(),
                    rawBody = errorBody,
                    statusHeader = authResp.headers()["X-Status-Code"],
                    fallbackMessage = "Could not start a remote command session with HondaLink servers.",
                )
            }

            val setCookies = authResp.headers().values("Set-Cookie")
            if (setCookies.isEmpty()) {
                return Result.failure(
                    ServerApiException(
                        AppError(
                            title = "HondaLink Session Failed",
                            message = "Honda's servers did not return a valid session token. Please try again.",
                            errorCode = authResp.headers()["X-Status-Code"],
                        ),
                    ),
                )
            }

            val cookieHeader = setCookies.map { it.substringBefore(";") }.joinToString("; ")
            claritySessionCookies = cookieHeader
            // Cache cookies for 12 hours (valid for 24h on server)
            clarityCookiesExpiryTime = now + (12 * 60 * 60 * 1000L)
            Log.d(tag, "Successfully obtained Clarity session cookies")
            Result.success(cookieHeader)
        } catch (e: Exception) {
            Log.e(tag, "Failed to get Clarity VinServiceAuth cookies", e)
            Result.failure(e)
        }
    }

    private suspend fun getClarityGtcHeaders(vehicle: Vehicle, cookies: String): Result<Map<String, String>> {
        authService.ensureAuthForVehicle(vehicle).onFailure { return Result.failure(it) }
        val accessToken = sessionManager.accessToken ?: return Result.failure(
            ServerApiException(
                AppError(
                    title = "Session Expired",
                    message = "Your HondaLink access token is missing. Please sign out and sign back in.",
                    isRetryable = false,
                ),
            ),
        )
        val authDate = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return Result.success(
            mapOf(
                "X-App-Id" to "com.honda.hondalink.connect",
                "X-App-Version" to "5.5.6",
                "X-Device-Id" to CLARITY_DEVICE_ID,
                "X-Vin-Auth-Date" to authDate,
                "X-Vin" to vehicle.vin,
                "BearerToken" to accessToken,
                "Cookie" to cookies,
                "User-Agent" to "okhttp/4.12.0",
            ),
        )
    }

    private suspend fun sendClarityRemoteCommand(
        vehicle: Vehicle,
        requestDataJson: String,
        actionTitle: String,
        fallbackMessage: String,
    ): Result<String> {
        return try {
            var cookies = ensureClaritySessionCookies().getOrElse { return Result.failure(it) }
            var headers = getClarityGtcHeaders(vehicle, cookies).getOrElse { return Result.failure(it) }
            var resp = wscApi.registerClarityRemoteList(headers, requestDataJson, vehicle.vin)

            // If session expired or rejected (e.g., X-Status-Code: 803 or 401), re-authenticate cookies once
            val statusCodeHeader = resp.headers()["X-Status-Code"]
            if (statusCodeHeader == "803" || resp.code() == 401) {
                Log.w(tag, "Clarity remote command received X-Status-Code $statusCodeHeader (${resp.code()}), re-authenticating cookies...")
                claritySessionCookies = null
                cookies = ensureClaritySessionCookies().getOrElse { return Result.failure(it) }
                headers = getClarityGtcHeaders(vehicle, cookies).getOrElse { return Result.failure(it) }
                resp = wscApi.registerClarityRemoteList(headers, requestDataJson, vehicle.vin)
            }

            val rawBody = resp.body()?.string()
            val errorBody = resp.errorBody()?.string()
            val responseString = rawBody ?: errorBody ?: ""
            val finalStatusHeader = resp.headers()["X-Status-Code"]
            Log.d(tag, "Clarity RegisterRemoteList response: HTTP ${resp.code()}, X-Status-Code=$finalStatusHeader, body=$responseString")

            if (resp.isSuccessful && responseString.isNotEmpty()) {
                val json = try {
                    Json.parseToJsonElement(responseString).jsonObject
                } catch (e: Exception) {
                    null
                }
                val rmtData = json?.get("rmt_data")?.jsonObject
                val responseStatus = rmtData?.get("response")?.jsonPrimitive?.content
                val resultStatus = rmtData?.get("result_status")?.jsonPrimitive?.content

                if (responseStatus == "OK" || (resultStatus != null && resultStatus != "Failure")) {
                    Result.success(resultStatus ?: "CLARITY_REMOTE_OK")
                } else {
                    serverFailure(
                        actionTitle = actionTitle,
                        httpCode = null,
                        rawBody = responseString,
                        statusHeader = finalStatusHeader,
                        fallbackMessage = fallbackMessage,
                    )
                }
            } else {
                serverFailure(
                    actionTitle = actionTitle,
                    httpCode = resp.code(),
                    rawBody = responseString,
                    statusHeader = finalStatusHeader,
                    fallbackMessage = fallbackMessage,
                )
            }
        } catch (e: Exception) {
            Log.e(tag, "Exception sending Clarity remote command", e)
            Result.failure(e)
        }
    }

    private suspend fun getHondaLinkHeaders(
        vehicle: Vehicle,
        siteIdOverride: String? = null,
        version: String = "1.0",
        messageId: String = UUID.randomUUID().toString(),
    ): Result<Map<String, String>> {
        authService.ensureAuthForVehicle(vehicle).onFailure { return Result.failure(it) }
        val accessToken = sessionManager.accessToken ?: return Result.failure(
            ServerApiException(
                AppError(
                    title = "Session Expired",
                    message = "Your HondaLink access token is missing. Please sign out and sign back in.",
                    isRetryable = false,
                ),
            ),
        )
        val hidasIdent = sessionManager.hidasIdent ?: return Result.failure(
            ServerApiException(
                AppError(
                    title = "Session Expired",
                    message = "Your HondaLink account identifier is missing. Please sign out and sign back in.",
                    isRetryable = false,
                ),
            ),
        )
        val effectiveSiteId = siteIdOverride ?: sessionManager.clientRegKey ?: "18d216af12884813987e6b7f75a005a1"
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date())

        return Result.success(
            Config.HONDALINK_COMMON_HEADERS.toMutableMap().apply {
                put("Authorization", "Bearer $accessToken")
                put("bearerToken", accessToken)
                put("hondaHeaderType.version", version)
                put("hondaHeaderType.siteId", effectiveSiteId)
                put("hondaHeaderType.messageId", messageId)
                put("hondaHeaderType.systemId", "com.honda.hondalink.cv_android")
                put("hondaHeaderType.userId", hidasIdent)
                put("hondaHeaderType.hidasId", hidasIdent)
                put("hondaHeaderType.clientType", "Mobile")
                put("hondaHeaderType.deviceID", "b7a5e8f0-1c2d-4e3f-9a8b-7c6d5e4f3a2b")
                put("hondaHeaderType.sessionID", UUID.randomUUID().toString())
                put("hondaHeaderType.collectedTimestamp", timestamp)
                put("Content-Type", "application/json")
                put("Accept", "application/json")
            },
        )
    }

    override suspend fun getCigToken(vehicle: Vehicle): Result<CigTokenResponseBody> {
        val vin = vehicle.vin
        var attempt = 0
        while (attempt < 3) {
            try {
                Log.d(tag, "Fetching HondaLink CIG Token for VIN: $vin, Attempt: ${attempt + 1}")
                val headers = getHondaLinkHeaders(vehicle, siteIdOverride = "b407a3025b374f668475e97d2e750816").getOrElse {
                    return Result.failure(it)
                }
                val resp = wscApi.getCigToken(headers, CigTokenRequest(vin))
                val body = resp.body()
                if (resp.isSuccessful && (body?.status == "Success" || body?.status == "SUCCESS")) {
                    Log.d(tag, "Successfully acquired HondaLink CIG Token")
                    return Result.success(body.responseBody)
                } else {
                    val errorBody = resp.errorBody()?.string()
                    Log.e(tag, "Failed HondaLink CIG Token request. Code: ${resp.code()}, Error: $errorBody")
                    if (resp.code() == 400 && attempt < 2) {
                        delay(1.seconds)
                    } else {
                        return serverFailure(
                            actionTitle = "Connection Authentication Failed",
                            httpCode = resp.code(),
                            rawBody = errorBody ?: body?.status,
                            fallbackMessage = "Could not authenticate with HondaLink telemetry servers.",
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(tag, "Exception during HondaLink getCigToken", e)
                if (attempt >= 2) return Result.failure(e)
            }
            attempt++
        }
        return Result.failure(
            ServerApiException(
                AppError(
                    title = "Connection Authentication Failed",
                    message = "Could not authenticate with HondaLink telemetry servers after multiple attempts. Please try again.",
                ),
            ),
        )
    }

    override suspend fun getDashboardData(vehicle: Vehicle): Result<DashboardData> {
        val vin = vehicle.vin
        return try {
            Log.d(tag, "Requesting HondaLink dashboard data for VIN: $vin")
            val headers = getHondaLinkHeaders(vehicle).getOrElse {
                return Result.failure(it)
            }

            // 1. Fetch latest dashboard state via POST /REST/NGT/CIG/dbd/latest/{vin} with evInfoRequest
            val latestResp = wscApi.getDashboardLatest(
                vin = vin,
                headers = headers,
                request = DashboardLatestRequest.forClarityPhev(),
            )
            if (latestResp.isSuccessful && latestResp.body() != null) {
                val jsonObj = latestResp.body()!!
                Log.d(tag, "HondaLink getDashboardLatest response: $jsonObj")
                parseDashboardMetrics(jsonObj)?.let { return Result.success(it) }
            } else {
                Log.w(tag, "HondaLink getDashboardLatest failed (${latestResp.code()}): ${latestResp.errorBody()?.string()}")
            }

            // 2. Fallback to requestDashboard which triggers async + polls results
            val refreshResult = requestDashboard(vehicle)
            refreshResult.fold(
                onSuccess = {
                    val bat = sessionManager.cachedBatteryPercentage
                    val rng = sessionManager.cachedRange
                    val gasRng = sessionManager.cachedGasRange.takeIf { it >= 0 }
                    if (bat >= 0 && rng >= 0) {
                        Result.success(
                            DashboardData(
                                batteryPercentage = bat,
                                range = rng,
                                gasRange = gasRng,
                                insideTemp = sessionManager.cachedInsideTemp,
                                insideTempIsCelsius = sessionManager.cachedInsideTempIsCelsius,
                                outsideTemp = sessionManager.cachedOutsideTemp,
                                outsideTempIsCelsius = sessionManager.cachedOutsideTempIsCelsius,
                            ),
                        )
                    } else {
                        Result.failure(Exception("Dashboard refresh triggered (${it.requestId}), awaiting telemetry update"))
                    }
                },
                onFailure = { Result.failure(it) },
            )
        } catch (e: Exception) {
            Log.e(tag, "Exception in HondaLink getDashboardData", e)
            Result.failure(e)
        }
    }

    private fun parseTempWithUnit(tempObj: JsonObject?): Pair<Int, Boolean>? {
        if (tempObj == null) return null
        val validStr = tempObj["valid"]?.jsonPrimitive?.content?.lowercase(Locale.US)
        if (validStr != null && validStr != "true" && validStr != "1") return null
        val rawVal = tempObj["value"]?.jsonPrimitive?.doubleOrNull?.roundToInt() ?: return null
        val unit = tempObj["unit"]?.jsonPrimitive?.content?.trim()?.lowercase(Locale.US)
        val isCelsius = unit != null && unit.startsWith("c")
        return rawVal to isCelsius
    }

    private fun parseDashboardMetrics(jsonObject: JsonObject): DashboardData? {
        return try {
            val responseBody = jsonObject["responseBody"]?.jsonObject ?: jsonObject
            val evStatus = responseBody["evStatus"]?.jsonObject ?: responseBody
            val vehicleInfo = evStatus["vehicleInfo"]?.jsonObject
            val fuelLevel = responseBody["fuelLevel"]?.jsonObject

            val battery = vehicleInfo?.get("soc")?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: evStatus["soc"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: evStatus["batteryLevel"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: responseBody["batteryStatus"]?.jsonObject?.get("soc")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: responseBody["hvBattery"]?.jsonObject?.get("soc")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: fuelLevel?.get("currentLevel")?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull?.roundToInt()

            val rawRange = vehicleInfo?.get("evRange")?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: evStatus["evRange"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: evStatus["range"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: responseBody["evRange"]?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: responseBody["evDriveRange"]?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: fuelLevel?.get("driveRange")?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull?.roundToInt()

            val rawGasRange = vehicleInfo?.get("petRange")?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                ?: fuelLevel?.get("driveRange")?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull?.roundToInt()

            val rangeUnit = vehicleInfo?.get("evRange")?.jsonObject?.get("unit")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
                ?: responseBody["evRange"]?.jsonObject?.get("unit")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
                ?: responseBody["evDriveRange"]?.jsonObject?.get("unit")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
                ?: responseBody["estRangePerTCL"]?.jsonObject?.get("unit")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
                ?: fuelLevel?.get("driveRange")?.jsonObject?.get("unit")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
                ?: responseBody["odometer"]?.jsonObject?.get("unit")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }

            val gasRangeUnit = vehicleInfo?.get("petRange")?.jsonObject?.get("unit")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
                ?: fuelLevel?.get("driveRange")?.jsonObject?.get("unit")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
                ?: rangeUnit

            val rangeIsKm = rangeUnit?.trim()?.lowercase(Locale.US)?.let {
                it.startsWith("km") || it.startsWith("kilo")
            } ?: false
            val gasRangeIsKm = gasRangeUnit?.trim()?.lowercase(Locale.US)?.let {
                it.startsWith("km") || it.startsWith("kilo")
            } ?: rangeIsKm

            val range = rawRange?.let { if (rangeIsKm) (it / 1.609344).roundToInt() else it }
            val gasRange = rawGasRange?.let { if (gasRangeIsKm) (it / 1.609344).roundToInt() else it }

            val plugRaw = vehicleInfo?.get("plugStatus")?.jsonObject?.get("value")?.jsonPrimitive?.content
                ?: evStatus["plugStatus"]?.jsonPrimitive?.content
                ?: evStatus["evPlugin"]?.jsonPrimitive?.content
            val chargeRaw = vehicleInfo?.get("chargeStatus")?.jsonObject?.get("value")?.jsonPrimitive?.content
                ?: evStatus["chargeStatus"]?.jsonPrimitive?.content
                ?: evStatus["chgStatus"]?.jsonPrimitive?.content

            val chargeModeRaw = vehicleInfo?.get("chargeMode")?.jsonObject?.takeIf {
                val v = it["valid"]?.jsonPrimitive?.content
                v == "true" || v == "1"
            }?.get("value")?.jsonPrimitive?.content
                ?: evStatus["chargeMode"]?.jsonPrimitive?.content
                ?: evStatus["chargerVoltage"]?.jsonPrimitive?.content
                ?: responseBody["chargerPowerLevel"]?.jsonObject?.get("value")?.jsonPrimitive?.content
                ?: responseBody["chargerVoltage"]?.jsonObject?.get("value")?.jsonPrimitive?.content

            if (plugRaw != null || chargeRaw != null) {
                val isCharging = chargeRaw.equals("charging", ignoreCase = true) || chargeRaw == "1"
                val isPlugged = plugRaw.equals("plugged", ignoreCase = true) ||
                    plugRaw == "1" || plugRaw == "2" || plugRaw == "3" ||
                    isCharging
                sessionManager.cachedIsPluggedIn = isPlugged
                sessionManager.cachedChargeStatus = when {
                    !isPlugged -> "Unplugged"
                    isCharging -> "Charging"
                    chargeRaw.equals("complete", ignoreCase = true) || (battery != null && battery >= 100) -> "Complete"
                    else -> "Plugged In"
                }
                val modeInt = chargeModeRaw?.toIntOrNull()
                val cachedV = when {
                    modeInt == 0 -> 120
                    modeInt == 1 -> 240
                    modeInt != null && modeInt >= 100 -> modeInt
                    chargeModeRaw?.contains("120") == true -> 120
                    chargeModeRaw?.contains("240") == true -> 240
                    else -> null
                }
                sessionManager.cachedVoltage = if (isCharging) (cachedV ?: -1) else -1
            }

            val acRaw = vehicleInfo?.get("acStatus")?.jsonObject?.get("value")?.jsonPrimitive?.content
            if (acRaw != null) {
                sessionManager.cachedClimateStatus = when (acRaw.lowercase(Locale.US)) {
                    "1", "on" -> "ON"
                    else -> "OFF"
                }
            }

            val insideParsed = parseTempWithUnit(vehicleInfo?.get("intTemp")?.jsonObject)
                ?: parseTempWithUnit(responseBody["temperature"]?.jsonObject?.get("cabin")?.jsonObject)
            val outsideParsed = parseTempWithUnit(vehicleInfo?.get("extTemp")?.jsonObject)
                ?: parseTempWithUnit(responseBody["temperature"]?.jsonObject?.get("outside")?.jsonObject)
                ?: parseTempWithUnit(responseBody["temperature"]?.jsonObject?.get("exterior")?.jsonObject)

            if (insideParsed != null) {
                sessionManager.cachedInsideTemp = insideParsed.first
                sessionManager.cachedInsideTempIsCelsius = insideParsed.second
            }
            if (outsideParsed != null) {
                sessionManager.cachedOutsideTemp = outsideParsed.first
                sessionManager.cachedOutsideTempIsCelsius = outsideParsed.second
            }

            if (gasRange != null) {
                sessionManager.cachedGasRange = gasRange
            }

            if (battery != null && range != null) {
                sessionManager.cachedBatteryPercentage = battery
                sessionManager.cachedRange = range
                DashboardData(
                    batteryPercentage = battery,
                    range = range,
                    gasRange = gasRange,
                    insideTemp = insideParsed?.first ?: sessionManager.cachedInsideTemp,
                    insideTempIsCelsius = insideParsed?.second ?: sessionManager.cachedInsideTempIsCelsius,
                    outsideTemp = outsideParsed?.first ?: sessionManager.cachedOutsideTemp,
                    outsideTempIsCelsius = outsideParsed?.second ?: sessionManager.cachedOutsideTempIsCelsius,
                )
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(tag, "Failed to parse HondaLink dashboard metrics", e)
            null
        }
    }

    override suspend fun requestDashboard(vehicle: Vehicle, forceRefresh: Boolean): Result<DashboardRefreshResult> {
        val vin = vehicle.vin
        return try {
            val headers = getHondaLinkHeaders(vehicle).getOrElse {
                return Result.failure(it)
            }
            var lastHttpCode: Int? = null
            var lastErrorBody: String? = null

            val bypassLatestCache = forceRefresh && isClarityPhev(vehicle)

            // Step 1: Unless bypassing cache for a Clarity live refresh, fetch cached state via dbd/latest
            if (!bypassLatestCache) {
                val latestResp = wscApi.getDashboardLatest(
                    vin = vin,
                    headers = headers,
                    request = DashboardLatestRequest.forClarityPhev(),
                )
                if (latestResp.isSuccessful && latestResp.body() != null) {
                    val bodyObj = latestResp.body()!!
                    parseDashboardMetrics(bodyObj)
                    val bodyStr = bodyObj.toString()
                    Log.d(tag, "HondaLink POST dbd/latest response: $bodyStr")
                    if (bodyStr.contains("responseBody")) {
                        Log.i(tag, "Successfully fetched cached HondaLink dashboard payload via dbd/latest for VIN: $vin")
                        return Result.success(
                            DashboardRefreshResult(
                                requestId = "LATEST_CACHED",
                                directPayloadJson = bodyStr,
                                isCached = true,
                            ),
                        )
                    }
                } else {
                    val err = latestResp.errorBody()?.string()
                    Log.w(tag, "HondaLink POST dbd/latest status ${latestResp.code()}: $err")
                    lastHttpCode = latestResp.code()
                    lastErrorBody = err
                }
            } else {
                Log.i(tag, "Bypassing dbd/latest cache for Clarity live refresh (VIN: $vin)")
            }

            // Step 2: Trigger live async dashboard refresh via dbd/async
            for (filterSet in Config.HONDALINK_DASHBOARD_FILTER_SETS) {
                val asyncHeaders = getHondaLinkHeaders(vehicle).getOrElse { headers }
                Log.d(tag, "Triggering HondaLink Dashboard Async for VIN: $vin with filters: $filterSet")
                val resp = wscApi.requestDashboard(asyncHeaders, DashboardRequest(vin, filterSet))
                val body = resp.body()
                if (resp.isSuccessful && (body?.status.equals("success", ignoreCase = true) || body?.status.equals("IN_PROGRESS", ignoreCase = true))) {
                    val reqId = body?.responseBody?.cigServiceRequestId ?: "OK"
                    Log.i(tag, "HondaLink Dashboard request accepted. RequestID: $reqId (filters=$filterSet)")

                    val polledJson = if (reqId != "OK") pollCigResult("dbd", reqId, asyncHeaders) else null
                    val latestAfterAsync: String? = if (polledJson == null) {
                        val refreshLatest = wscApi.getDashboardLatest(
                            vin = vin,
                            headers = getHondaLinkHeaders(vehicle).getOrElse { headers },
                            request = DashboardLatestRequest.forClarityPhev(),
                        )
                        if (refreshLatest.isSuccessful && refreshLatest.body() != null) {
                            val obj = refreshLatest.body()!!
                            parseDashboardMetrics(obj)
                            obj.toString().takeIf { it.contains("responseBody") }
                        } else {
                            null
                        }
                    } else {
                        null
                    }

                    return Result.success(
                        DashboardRefreshResult(
                            requestId = reqId,
                            directPayloadJson = polledJson ?: latestAfterAsync,
                            isCached = false,
                        ),
                    )
                } else {
                    val errorBody = resp.errorBody()?.string() ?: body?.status
                    Log.w(tag, "HondaLink dbd/async with filters=$filterSet returned ${resp.code()}: $errorBody")
                    lastHttpCode = resp.code()
                    lastErrorBody = errorBody
                }
            }

            serverFailure(
                actionTitle = "Refresh Failed",
                httpCode = lastHttpCode,
                rawBody = lastErrorBody,
                fallbackMessage = "Could not refresh your vehicle status from Honda's servers. Please try again.",
            )
        } catch (e: Exception) {
            Log.e(tag, "Exception in HondaLink requestDashboard", e)
            Result.failure(e)
        }
    }

    private suspend fun pollCigResult(engine: String, requestId: String, headers: Map<String, String>): String? {
        for (attempt in 1..6) {
            delay(3.seconds)
            try {
                val resp = wscApi.getCigCommandResult(engine, requestId, headers)
                if (resp.isSuccessful && resp.body() != null) {
                    val bodyObj = resp.body()!!
                    val bodyStr = bodyObj.toString()
                    Log.d(tag, "Polled $engine/results/$requestId (attempt $attempt): $bodyStr")
                    if (bodyStr.contains("evStatus") || bodyStr.contains("odometer") || bodyStr.contains("fuelLevel")) {
                        parseDashboardMetrics(bodyObj)
                        return bodyStr
                    }
                    val status = bodyObj["status"]?.jsonPrimitive?.content
                    if (status.equals("SUCCESS", ignoreCase = true) ||
                        status.equals("COMPLETED", ignoreCase = true) ||
                        status.equals("FAILURE", ignoreCase = true) ||
                        status.equals("FAILED", ignoreCase = true)
                    ) {
                        Log.d(tag, "Poll for $engine/$requestId finished with status: $status")
                        return null
                    }
                }
            } catch (e: Exception) {
                Log.w(tag, "Poll attempt $attempt for $engine/$requestId failed", e)
            }
        }
        return null
    }

    private suspend fun pollChargeResult(requestId: String, headers: Map<String, String>): String? {
        for (attempt in 1..4) {
            delay(2.seconds)
            try {
                val resp = wscApi.getChargeResult("ChargeAsyncLevel", requestId, headers)
                if (resp.isSuccessful && resp.body() != null) {
                    val bodyStr = resp.body()!!.toString()
                    Log.d(tag, "Polled getChargeResult/$requestId (attempt $attempt): $bodyStr")
                    if (bodyStr.contains("responseBody")) {
                        return bodyStr
                    }
                }
            } catch (e: Exception) {
                Log.w(tag, "Charge poll attempt $attempt for $requestId failed", e)
            }
        }
        return null
    }

    override suspend fun startClimate(vehicle: Vehicle, pin: String, temperature: Int): Result<String> {
        val vin = vehicle.vin
        return try {
            Log.d(tag, "Starting HondaLink climate for VIN: $vin")
            if (isClarityPhev(vehicle)) {
                val requestData = """{"VIN":"$vin","rmt_request":{"req_type":"start_acon","set_start_acon":{"acon_type":"force"}}}"""
                val res = sendClarityRemoteCommand(
                    vehicle = vehicle,
                    requestDataJson = requestData,
                    actionTitle = "Start Climate Failed",
                    fallbackMessage = "Honda's servers could not start climate control. Please try again.",
                )
                if (res.isSuccess) {
                    sessionManager.cachedClimateStatus = "ON"
                }
                return res
            }
            val headers = getHondaLinkHeaders(vehicle, messageId = "S-1").getOrElse {
                return Result.failure(it)
            }
            val request = ClimateRequest(
                device = vin,
                extend = false,
                pin = pin,
                vehicleControl = VehicleControl(AcSetting("autoOn", temperature.toString())),
            )
            val resp = wscApi.startClimate(headers, request)
            val body = resp.body()
            if (resp.isSuccessful && (body?.status == "success" || body?.status == "IN_PROGRESS")) {
                Result.success(body.responseBody.cigServiceRequestId)
            } else {
                val errorBody = resp.errorBody()?.string()
                serverFailure(
                    actionTitle = "Start Climate Failed",
                    httpCode = resp.code(),
                    rawBody = errorBody ?: body?.status,
                    fallbackMessage = "Unable to start climate control. Please try again.",
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun stopClimate(vehicle: Vehicle, pin: String): Result<String> {
        val vin = vehicle.vin
        return try {
            Log.d(tag, "Stopping HondaLink climate for VIN: $vin")
            if (isClarityPhev(vehicle)) {
                val requestData = """{"VIN":"$vin","rmt_request":{"req_type":"stop_acon"}}"""
                val res = sendClarityRemoteCommand(
                    vehicle = vehicle,
                    requestDataJson = requestData,
                    actionTitle = "Stop Climate Failed",
                    fallbackMessage = "Honda's servers could not stop climate control. Please try again.",
                )
                if (res.isSuccess) {
                    sessionManager.cachedClimateStatus = "OFF"
                }
                return res
            }
            val headers = getHondaLinkHeaders(vehicle, messageId = "S-1").getOrElse {
                return Result.failure(it)
            }
            val request = ClimateRequest(
                device = vin,
                extend = false,
                pin = pin,
                vehicleControl = VehicleControl(AcSetting("autoOff", "")),
            )
            val resp = wscApi.stopClimate(headers, request)
            val body = resp.body()
            if (resp.isSuccessful && (body?.status == "success" || body?.status == "IN_PROGRESS")) {
                Result.success(body.responseBody.cigServiceRequestId)
            } else {
                val errorBody = resp.errorBody()?.string()
                serverFailure(
                    actionTitle = "Stop Climate Failed",
                    httpCode = resp.code(),
                    rawBody = errorBody ?: body?.status,
                    fallbackMessage = "Unable to stop climate control. Please try again.",
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun startCharging(vehicle: Vehicle, pin: String): Result<String> {
        val vin = vehicle.vin
        return try {
            Log.d(tag, "Starting HondaLink charge for VIN: $vin")
            if (isClarityPhev(vehicle)) {
                val requestData = """{"VIN":"$vin","rmt_request":{"req_type":"start_charge"}}"""
                val res = sendClarityRemoteCommand(
                    vehicle = vehicle,
                    requestDataJson = requestData,
                    actionTitle = "Start Charging Failed",
                    fallbackMessage = "Honda's servers could not start charging. Make sure your vehicle is plugged in and try again.",
                )
                if (res.isSuccess) {
                    sessionManager.cachedChargeStatus = "Charging"
                }
                return res
            }
            Result.failure(
                ServerApiException(
                    AppError(
                        title = "Not Supported",
                        message = "Remote start charging is not supported on this vehicle.",
                        isRetryable = false,
                    ),
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun stopCharging(vehicle: Vehicle, pin: String): Result<String> {
        val vin = vehicle.vin
        return try {
            Log.d(tag, "Stopping HondaLink charge for VIN: $vin")
            if (isClarityPhev(vehicle)) {
                val requestData = """{"VIN":"$vin","rmt_request":{"req_type":"stop_charge"}}"""
                val res = sendClarityRemoteCommand(
                    vehicle = vehicle,
                    requestDataJson = requestData,
                    actionTitle = "Stop Charging Failed",
                    fallbackMessage = "Honda's servers could not stop charging. Please try again.",
                )
                if (res.isSuccess) {
                    sessionManager.cachedChargeStatus = if (sessionManager.cachedIsPluggedIn) "Plugged In" else "Unplugged"
                }
                return res
            }
            Result.failure(
                ServerApiException(
                    AppError(
                        title = "Not Supported",
                        message = "Remote stop charging is not supported on this vehicle.",
                        isRetryable = false,
                    ),
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun setTargetChargeLevel(vehicle: Vehicle, level: Int): Result<String?> {
        if (isClarityPhev(vehicle)) {
            return Result.failure(
                ServerApiException(
                    AppError(
                        title = "Not Supported",
                        message = "Setting a charge target limit is not supported on the Clarity PHEV.",
                        isRetryable = false,
                    ),
                ),
            )
        }
        val vin = vehicle.vin
        return try {
            val headers = getHondaLinkHeaders(vehicle, messageId = "S-1").getOrElse {
                return Result.failure(it)
            }
            val resp = wscApi.setTargetChargeLevel(headers, TargetChargeLevelRequest(vin, level))
            val body = resp.body()
            if (resp.isSuccessful && (body?.status == "success" || body?.status == "IN_PROGRESS")) {
                Result.success(body.responseBody?.cigServiceRequestId)
            } else {
                val errorBody = resp.errorBody()?.string()
                serverFailure(
                    actionTitle = "Update Charge Limit Failed",
                    httpCode = resp.code(),
                    rawBody = errorBody ?: body?.status,
                    fallbackMessage = "Unable to update your target charge level. Please try again.",
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun requestLightHorn(vehicle: Vehicle, pin: String, action: String): Result<String?> {
        if (isClarityPhev(vehicle)) {
            return Result.failure(
                ServerApiException(
                    AppError(
                        title = "Not Supported",
                        message = "Remote lights and horn are not supported on the Clarity PHEV.",
                        isRetryable = false,
                    ),
                ),
            )
        }
        val vin = vehicle.vin
        return try {
            val headers = getHondaLinkHeaders(vehicle, messageId = "S-1").getOrElse {
                return Result.failure(it)
            }
            val resp = wscApi.requestLightHorn(action, headers, RemoteCommandRequest(vin, pin))
            val body = resp.body()
            if (resp.isSuccessful && (body?.status == "success" || body?.status == "IN_PROGRESS")) {
                Result.success(body.responseBody?.cigServiceRequestId)
            } else {
                val errorBody = resp.errorBody()?.string()
                val actionLabel = if (action == "lgt") "Flash Lights" else "Sound Horn"
                serverFailure(
                    actionTitle = "$actionLabel Failed",
                    httpCode = resp.code(),
                    rawBody = errorBody ?: body?.status,
                    fallbackMessage = "Unable to send the ${actionLabel.lowercase()} command. Please try again.",
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun requestStopLightHorn(vehicle: Vehicle, pin: String): Result<String?> {
        if (isClarityPhev(vehicle)) {
            return Result.failure(
                ServerApiException(
                    AppError(
                        title = "Not Supported",
                        message = "Remote lights and horn are not supported on the Clarity PHEV.",
                        isRetryable = false,
                    ),
                ),
            )
        }
        val vin = vehicle.vin
        return try {
            val headers = getHondaLinkHeaders(vehicle, messageId = "S-1").getOrElse {
                return Result.failure(it)
            }
            val resp = wscApi.requestStopLightHorn("sop", headers, RemoteCommandRequest(vin, pin))
            val body = resp.body()
            if (resp.isSuccessful && (body?.status == "success" || body?.status == "IN_PROGRESS")) {
                Result.success(body.responseBody?.cigServiceRequestId)
            } else {
                val errorBody = resp.errorBody()?.string()
                serverFailure(
                    actionTitle = "Stop Lights & Horn Failed",
                    httpCode = resp.code(),
                    rawBody = errorBody ?: body?.status,
                    fallbackMessage = "Unable to stop lights and horn. Please try again.",
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun requestDoorLock(vehicle: Vehicle, pin: String, action: String): Result<String?> {
        if (isClarityPhev(vehicle)) {
            return Result.failure(
                ServerApiException(
                    AppError(
                        title = "Not Supported",
                        message = "Remote door lock and unlock are not supported on the Clarity PHEV.",
                        isRetryable = false,
                    ),
                ),
            )
        }
        val vin = vehicle.vin
        return try {
            val headers = getHondaLinkHeaders(vehicle, messageId = "S-1").getOrElse {
                return Result.failure(it)
            }
            val resp = wscApi.requestDoorLock(action, headers, RemoteCommandRequest(vin, pin))
            val body = resp.body()
            if (resp.isSuccessful && (body?.status == "success" || body?.status == "IN_PROGRESS")) {
                Result.success(body.responseBody?.cigServiceRequestId)
            } else {
                val errorBody = resp.errorBody()?.string()
                val actionLabel = if (action == "alk") "Lock Doors" else "Unlock Doors"
                serverFailure(
                    actionTitle = "$actionLabel Failed",
                    httpCode = resp.code(),
                    rawBody = errorBody ?: body?.status,
                    fallbackMessage = "Unable to ${actionLabel.lowercase()}. Please try again.",
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getClimateStatus(vehicle: Vehicle): Result<JsonObject> {
        if (isClarityPhev(vehicle)) {
            val status = sessionManager.cachedClimateStatus?.takeIf { it.isNotEmpty() } ?: "OFF"
            return Result.success(
                buildJsonObject {
                    put("climateStatus", status)
                },
            )
        }
        val vin = vehicle.vin
        return try {
            val headers = getHondaLinkHeaders(vehicle).getOrElse {
                return Result.failure(it)
            }
            val resp = wscApi.getClimateStatus(vin, headers)
            val body = resp.body()
            if (resp.isSuccessful && body != null) {
                Result.success(body)
            } else {
                val errorBody = resp.errorBody()?.string()
                serverFailure(
                    actionTitle = "Climate Status Unavailable",
                    httpCode = resp.code(),
                    rawBody = errorBody,
                    fallbackMessage = "Could not retrieve the current climate status from Honda's servers.",
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun requestVehicleLocation(vehicle: Vehicle, pin: String): Result<String?> {
        val vin = vehicle.vin
        return try {
            val latestHeaders = getHondaLinkHeaders(vehicle).getOrElse {
                return Result.failure(it)
            }
            val latestResp = wscApi.getDashboardLatest(
                vin = vin,
                headers = latestHeaders,
                request = DashboardLatestRequest.forClarityPhev(),
            )
            if (latestResp.isSuccessful && latestResp.body()?.toString()?.contains("curPosLat") == true) {
                return Result.success("LOCATION_FROM_DBD")
            }

            val headers = getHondaLinkHeaders(vehicle, messageId = "S-1").getOrElse {
                return Result.failure(it)
            }
            val resp = wscApi.requestVehicleLocation("cfl", headers, RemoteCommandRequest(vin, pin))
            val body = resp.body()
            if (resp.isSuccessful && (body?.status == "success" || body?.status == "IN_PROGRESS")) {
                Result.success(body.responseBody?.cigServiceRequestId)
            } else {
                val errorBody = resp.errorBody()?.string()
                serverFailure(
                    actionTitle = "Vehicle Location Failed",
                    httpCode = resp.code(),
                    rawBody = errorBody ?: body?.status,
                    fallbackMessage = "Unable to locate your vehicle right now. Please try again.",
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
