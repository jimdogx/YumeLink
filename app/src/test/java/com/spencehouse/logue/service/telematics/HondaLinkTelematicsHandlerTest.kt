package com.spencehouse.logue.service.telematics

import android.content.SharedPreferences
import com.spencehouse.logue.service.AuthService
import com.spencehouse.logue.service.SessionManager
import com.spencehouse.logue.service.remote.HondaWscApi
import com.spencehouse.logue.service.remote.IdentityApi
import com.spencehouse.logue.service.remote.dto.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

class HondaLinkTelematicsHandlerTest {

    private val clarityVehicle = Vehicle(
        vin = "JHMZC5F14JC016163",
        modelYear = "2018",
        divisionName = "Honda",
        modelCode = "CLARITY PLUG-IN",
        aliasName = "2018 Clarity Plug-In Hybrid",
        telematicsPlatform = "2ZSPHEV",
    )

    private fun buildPayload(timestamp: String, updTime: String, soc: String = "76.0", evRange: String = "32"): JsonObject {
        val raw = """
            {
              "status": "success",
              "responseBody": {
                "isUploaded": "1",
                "timestamp": "$timestamp",
                "evStatus": {
                  "vehicleInfo": {
                    "soc": {"unit": "%", "valid": true, "value": "$soc"},
                    "evRange": {"unit": "mile", "valid": true, "value": "$evRange"},
                    "petRange": {"unit": "mile", "valid": true, "value": "88"},
                    "plugStatus": {"valid": true, "value": "2"},
                    "chargeStatus": {"valid": true, "value": "0"},
                    "acStatus": {"valid": true, "value": "0"},
                    "updTime": "$updTime"
                  }
                }
              }
            }
        """.trimIndent()
        return Json.parseToJsonElement(raw).jsonObject
    }

    private fun createSessionManager(): SessionManager =
        SessionManager(InMemoryPrefs()).apply {
            username = "user@example.com"
            password = "secret"
            accessToken = "valid-hondalink-token"
            hidasIdent = "hidas-123"
            clientRegKey = "reg-key-123"
            authPlatform = "HONDALINK"
        }

    @Test
    fun clarityForceRefreshTriggersGtcStatusUpdateAndPollsDbdLatestWithoutCallingDbdAsync() = runBlocking {
        val sessionManager = createSessionManager()
        val cachedPayload = buildPayload(timestamp = "2026-12-20T00:19:23+00:00", updTime = "20261220001923", soc = "76.0", evRange = "32")
        val freshPayload = buildPayload(timestamp = "2026-12-20T01:40:05+00:00", updTime = "20261220014005", soc = "82.0", evRange = "36")

        var latestCallIndex = 0
        val wscApi = FakeClarityWscApi(
            latestProvider = {
                latestCallIndex++
                // 1st call: initial cached load; 2nd call: poll 1 still old; 3rd call: poll 2 has fresh data
                val payload = if (latestCallIndex <= 2) cachedPayload else freshPayload
                Response.success(payload)
            },
        )
        val authService = AuthService(DummyIdentityApi(), wscApi, sessionManager)
        val handler = HondaLinkTelematicsHandler(
            wscApi = wscApi,
            authService = authService,
            sessionManager = sessionManager,
            clarityPollIntervalMs = 0L,
            clarityMaxPollAttempts = 4,
        )

        // Initial cached read establishes baseline timestamp
        val initial = handler.requestDashboard(clarityVehicle, forceRefresh = false)
        assertTrue(initial.isSuccess)
        assertTrue(initial.getOrThrow().isCached)
        assertEquals(0, wscApi.registerRemoteCalls)
        assertEquals(0, wscApi.requestDashboardAsyncCalls)

        // User-initiated live refresh must call RegisterRemoteList(status_update) and poll dbd/latest
        val live = handler.requestDashboard(clarityVehicle, forceRefresh = true)
        assertTrue(live.isSuccess)
        val result = live.getOrThrow()
        assertFalse(result.isCached)
        assertEquals("CLARITY_STATUS_UPDATE", result.requestId)
        assertNotNull(result.directPayloadJson)
        assertTrue(result.directPayloadJson!!.contains("2026-12-20T01:40:05+00:00"))

        assertEquals(0, wscApi.requestDashboardAsyncCalls)
        assertEquals(1, wscApi.vinServiceAuthCalls)
        assertEquals(1, wscApi.registerRemoteCalls)
        assertEquals(HondaLinkTelematicsHandler.CLARITY_STATUS_UPDATE_REQUEST_DATA, wscApi.lastRegisterRequestData)
        assertEquals(clarityVehicle.vin, wscApi.lastRegisterVin)
        assertEquals(82, sessionManager.cachedBatteryPercentage)
        assertEquals(36, sessionManager.cachedRange)
    }

    @Test
    fun clarityForceRefreshReturnsPendingCachedResultWhenVehicleDoesNotUpdateInTime() = runBlocking {
        val sessionManager = createSessionManager()
        val stalePayload = buildPayload(timestamp = "2026-12-20T00:19:23+00:00", updTime = "20261220001923")

        val wscApi = FakeClarityWscApi(
            latestProvider = { Response.success(stalePayload) },
        )
        val authService = AuthService(DummyIdentityApi(), wscApi, sessionManager)
        val handler = HondaLinkTelematicsHandler(
            wscApi = wscApi,
            authService = authService,
            sessionManager = sessionManager,
            clarityPollIntervalMs = 0L,
            clarityMaxPollAttempts = 3,
        )

        val res = handler.requestDashboard(clarityVehicle, forceRefresh = true)
        assertTrue(res.isSuccess)
        val refreshResult = res.getOrThrow()
        assertTrue(refreshResult.isCached)
        assertEquals("CLARITY_STATUS_UPDATE_PENDING", refreshResult.requestId)
        assertNotNull(refreshResult.directPayloadJson)
        assertEquals(0, wscApi.requestDashboardAsyncCalls)
        assertEquals(1, wscApi.registerRemoteCalls)
        // 1 baseline pre-fetch + 3 poll attempts
        assertEquals(4, wscApi.latestCalls)
    }

    @Test
    fun clarityCachedRefreshFailureNeverFallsThroughToDbdAsync() = runBlocking {
        val sessionManager = createSessionManager()
        val wscApi = FakeClarityWscApi(
            latestProvider = {
                Response.error(
                    503,
                    """{"status":"failure","errorMessage":"Service Unavailable"}"""
                        .toResponseBody("application/json".toMediaType()),
                )
            },
        )
        val authService = AuthService(DummyIdentityApi(), wscApi, sessionManager)
        val handler = HondaLinkTelematicsHandler(
            wscApi = wscApi,
            authService = authService,
            sessionManager = sessionManager,
            clarityPollIntervalMs = 0L,
            clarityMaxPollAttempts = 2,
        )

        val res = handler.requestDashboard(clarityVehicle, forceRefresh = false)
        assertTrue(res.isFailure)
        assertEquals(0, wscApi.requestDashboardAsyncCalls)
        assertEquals(0, wscApi.registerRemoteCalls)
    }

    @Test
    fun clarityForceRefreshFailsCleanlyWhenGtcRejectsStatusUpdate() = runBlocking {
        val sessionManager = createSessionManager()
        val wscApi = FakeClarityWscApi(
            latestProvider = { Response.success(buildPayload("2026-12-20T00:19:23+00:00", "20261220001923")) },
            registerRemoteProvider = {
                Response.success(
                    """{"rmt_data":{"response":"NG","result_status":"200"}}"""
                        .toResponseBody("application/json".toMediaType()),
                )
            },
        )
        val authService = AuthService(DummyIdentityApi(), wscApi, sessionManager)
        val handler = HondaLinkTelematicsHandler(
            wscApi = wscApi,
            authService = authService,
            sessionManager = sessionManager,
            clarityPollIntervalMs = 0L,
            clarityMaxPollAttempts = 2,
        )

        val res = handler.requestDashboard(clarityVehicle, forceRefresh = true)
        assertTrue(res.isFailure)
        assertEquals(0, wscApi.requestDashboardAsyncCalls)
    }

    private class FakeClarityWscApi(
        private val latestProvider: () -> Response<JsonObject>,
        private val registerRemoteProvider: () -> Response<ResponseBody> = {
            Response.success(
                """{"rmt_data":{"response":"OK","result_status":"001"}}"""
                    .toResponseBody("application/json".toMediaType()),
            )
        },
    ) : HondaWscApi {
        var latestCalls = 0
        var requestDashboardAsyncCalls = 0
        var vinServiceAuthCalls = 0
        var registerRemoteCalls = 0
        var lastRegisterRequestData: String? = null
        var lastRegisterVin: String? = null

        override suspend fun getDashboardLatest(
            vin: String,
            headers: Map<String, String>,
            request: DashboardLatestRequest,
        ): Response<JsonObject> {
            latestCalls++
            return latestProvider()
        }

        override suspend fun requestDashboard(
            headers: Map<String, String>,
            request: DashboardRequest,
        ): Response<DashboardResponse> {
            requestDashboardAsyncCalls++
            return Response.error(
                400,
                """{"status":"failure","responseBody":{"errorCode":"0001-01-1100","errorMessage":"Unauthorized"}}"""
                    .toResponseBody("application/json".toMediaType()),
            )
        }

        override suspend fun getClarityVinServiceAuth(headers: Map<String, String>): Response<ResponseBody> {
            vinServiceAuthCalls++
            return Response.success(
                "".toResponseBody("text/plain".toMediaType()),
                Headers.headersOf("Set-Cookie", "JSESSIONID=test-session; Path=/"),
            )
        }

        override suspend fun registerClarityRemoteList(
            headers: Map<String, String>,
            requestData: String,
            vin: String,
        ): Response<ResponseBody> {
            registerRemoteCalls++
            lastRegisterRequestData = requestData
            lastRegisterVin = vin
            return registerRemoteProvider()
        }

        override suspend fun getVehicles(headers: Map<String, String>): Response<VehicleInfoResponse> = TODO()
        override suspend fun getCigToken(headers: Map<String, String>, request: CigTokenRequest): Response<CigTokenResponse> = TODO()
        override suspend fun startClimate(headers: Map<String, String>, request: ClimateRequest): Response<ClimateResponse> = TODO()
        override suspend fun stopClimate(headers: Map<String, String>, request: ClimateRequest): Response<ClimateResponse> = TODO()
        override suspend fun setTargetChargeLevel(headers: Map<String, String>, request: TargetChargeLevelRequest): Response<RemoteCommandResponse> = TODO()
        override suspend fun requestLightHorn(action: String, headers: Map<String, String>, request: RemoteCommandRequest): Response<RemoteCommandResponse> = TODO()
        override suspend fun requestStopLightHorn(action: String, headers: Map<String, String>, request: RemoteCommandRequest): Response<RemoteCommandResponse> = TODO()
        override suspend fun requestDoorLock(action: String, headers: Map<String, String>, request: RemoteCommandRequest): Response<RemoteCommandResponse> = TODO()
        override suspend fun getClimateStatus(vin: String, headers: Map<String, String>): Response<JsonObject> = TODO()
        override suspend fun requestVehicleLocation(action: String, headers: Map<String, String>, request: RemoteCommandRequest): Response<RemoteCommandResponse> = TODO()
        override suspend fun requestDashboardRaw(headers: Map<String, String>, request: JsonObject): Response<JsonObject> = TODO()
        override suspend fun getCigCommandResult(engine: String, requestId: String, headers: Map<String, String>): Response<JsonObject> = TODO()
        override suspend fun requestChargeAsyncLevel(headers: Map<String, String>, request: CigTokenRequest): Response<JsonObject> = TODO()
        override suspend fun getChargeResult(command: String, requestId: String, headers: Map<String, String>): Response<JsonObject> = TODO()
    }

    private class DummyIdentityApi : IdentityApi {
        override suspend fun registerClient(fields: Map<String, String>): Response<ClientRegistrationResponse> = TODO()
        override suspend fun generateToken(fields: Map<String, String>): Response<TokenResponse> = TODO()
        override suspend fun reissueToken(fields: Map<String, String>): Response<TokenReissueResponse> = TODO()
    }

    private class InMemoryPrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
