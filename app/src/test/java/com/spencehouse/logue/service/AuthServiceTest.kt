package com.spencehouse.logue.service

import android.content.SharedPreferences
import com.spencehouse.logue.service.remote.HondaWscApi
import com.spencehouse.logue.service.remote.IdentityApi
import com.spencehouse.logue.service.remote.dto.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

class AuthServiceTest {

    @Test
    fun generateTokenIsCalledOnlyOnceOnHidas20009AndPausesSilentAuth() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val sessionManager = SessionManager(prefs)
        val identityApi = FakeIdentityApi(
            tokenResponseProvider = {
                Response.error(
                    400,
                    """{"error_code":"HIDAS20009","error_description":"User authentication failed. An error occurred while authenticating user..","request_status":"failed"}"""
                        .toResponseBody("application/json".toMediaType()),
                )
            },
        )
        val wscApi = FakeHondaWscApi()
        val authService = AuthService(identityApi, wscApi, sessionManager)

        // Interactive login fails with HTTP 400 / HIDAS20009 -> must only attempt once, NOT 3 times
        val interactiveResult = authService.login("user@example.com", "secret", isInteractive = true)
        assertTrue(interactiveResult.isFailure)
        assertEquals(1, identityApi.registerCalls)
        assertEquals(1, identityApi.generateTokenCalls)
        assertTrue(authService.isSilentAuthPaused())

        val error = ServerErrorParser.fromThrowable(interactiveResult.exceptionOrNull()!!, "Sign In Failed")
        assertFalse(error.isRetryable)
        assertTrue(error.isAuthCredentialOrLockoutError)
        assertFalse(error.message.contains("unauthorized", ignoreCase = true))

        // Subsequent silent/background login must be blocked locally with ZERO network calls
        sessionManager.username = "user@example.com"
        sessionManager.password = "secret"
        val silentResult = authService.login(isInteractive = false)
        assertTrue(silentResult.isFailure)
        assertEquals(1, identityApi.registerCalls)
        assertEquals(1, identityApi.generateTokenCalls)

        // Subsequent silent ensureAuthForVehicle must also be blocked locally with ZERO network calls
        val switchResult = authService.ensureAuthForVehicle(
            Vehicle(
                vin = "JHMZC5F30JC000001",
                modelYear = "2018",
                divisionName = "Honda",
                modelCode = "CLARITY",
            ),
            isInteractive = false,
        )
        assertTrue(switchResult.isFailure)
        assertEquals(1, identityApi.generateTokenCalls)
    }

    @Test
    fun silentLoginReusesValidExistingTokenWithoutCallingGenerateToken() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val sessionManager = SessionManager(prefs).apply {
            username = "user@example.com"
            password = "secret"
            accessToken = "existing-token"
            hidasIdent = "hidas-123"
            clientRegKey = "reg-key-123"
            authPlatform = "HONDALINK"
        }
        val identityApi = FakeIdentityApi()
        val clarityVehicle = Vehicle(
            vin = "JHMZC5F30JC000001",
            modelYear = "2018",
            divisionName = "Honda",
            modelCode = "CLARITY",
        )
        val wscApi = FakeHondaWscApi(
            vehiclesResponseProvider = {
                Response.success(VehicleInfoResponse(status = "SUCCESS", vehicleInfo = listOf(clarityVehicle)))
            },
        )
        val authService = AuthService(identityApi, wscApi, sessionManager)

        val result = authService.login(isInteractive = false)
        assertTrue(result.isSuccess)
        assertEquals(0, identityApi.registerCalls)
        assertEquals(0, identityApi.generateTokenCalls)
        assertEquals(1, wscApi.getVehiclesCalls)
        assertEquals("JHMZC5F30JC000001", authService.selectedVin)
    }

    @Test
    fun interactiveLoginSuccessClearsSilentAuthPause() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val sessionManager = SessionManager(prefs).apply {
            isSilentAuthPaused = true
        }
        val identityApi = FakeIdentityApi()
        val prologueVehicle = Vehicle(
            vin = "3GPKHZRJ0RS000001",
            modelYear = "2024",
            divisionName = "Honda",
            modelCode = "PROLOGUE",
        )
        val wscApi = FakeHondaWscApi(
            vehiclesResponseProvider = {
                Response.success(VehicleInfoResponse(status = "SUCCESS", vehicleInfo = listOf(prologueVehicle)))
            },
        )
        val authService = AuthService(identityApi, wscApi, sessionManager)

        val result = authService.login("  user@example.com  ", "secret", isInteractive = true)
        assertTrue(result.isSuccess)
        assertFalse(authService.isSilentAuthPaused())
        assertEquals("user@example.com", sessionManager.username)
        assertEquals("initial-refresh-token", sessionManager.refreshToken)
        assertTrue(sessionManager.accessTokenExpiresAtMs > 0L)
        assertEquals(1, identityApi.generateTokenCalls)
    }

    @Test
    fun ensureAuthForVehicleReissuesExpiredTokenWithoutSubmittingPassword() = runBlocking {
        var nowMs = 1_000_000L
        val prefs = InMemorySharedPreferences()
        val sessionManager = SessionManager(prefs).apply {
            username = "user@example.com"
            password = "secret"
            accessToken = "expired-access-token"
            refreshToken = "valid-refresh-token"
            accessTokenExpiresAtMs = nowMs - 5_000L // already expired
            hidasIdent = "hidas-123"
            clientRegKey = "reg-key-123"
            authPlatform = "HONDALINK"
        }
        val identityApi = FakeIdentityApi()
        val wscApi = FakeHondaWscApi()
        val authService = AuthService(identityApi, wscApi, sessionManager, clock = { nowMs })

        val clarityVehicle = Vehicle(
            vin = "JHMZC5F30JC000001",
            modelYear = "2018",
            divisionName = "Honda",
            modelCode = "CLARITY",
        )

        val result = authService.ensureAuthForVehicle(clarityVehicle, isInteractive = false)
        assertTrue(result.isSuccess)
        assertEquals(1, identityApi.reissueTokenCalls)
        assertEquals(0, identityApi.generateTokenCalls)
        assertEquals(0, identityApi.registerCalls)
        assertEquals("reissued-access-token", sessionManager.accessToken)
        assertEquals("rotated-refresh-token", sessionManager.refreshToken)
        assertEquals(nowMs + 3_600_000L, sessionManager.accessTokenExpiresAtMs)
    }

    @Test
    fun silentLoginReissuesTokenAfter401FromGetVehiclesBeforePasswordFallback() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val sessionManager = SessionManager(prefs).apply {
            username = "user@example.com"
            password = "secret"
            accessToken = "stale-access-token"
            refreshToken = "valid-refresh-token"
            hidasIdent = "hidas-123"
            clientRegKey = "reg-key-123"
            authPlatform = "HONDALINK"
        }
        val clarityVehicle = Vehicle(
            vin = "JHMZC5F30JC000001",
            modelYear = "2018",
            divisionName = "Honda",
            modelCode = "CLARITY",
        )
        val identityApi = FakeIdentityApi()
        var callCount = 0
        val wscApi = FakeHondaWscApi(
            vehiclesResponseProvider = {
                callCount++
                if (callCount == 1) {
                    Response.error(401, """{"error":"expired"}""".toResponseBody("application/json".toMediaType()))
                } else {
                    Response.success(VehicleInfoResponse(status = "SUCCESS", vehicleInfo = listOf(clarityVehicle)))
                }
            },
        )
        val authService = AuthService(identityApi, wscApi, sessionManager)

        val result = authService.login(isInteractive = false)
        assertTrue(result.isSuccess)
        assertEquals(1, identityApi.reissueTokenCalls)
        assertEquals(0, identityApi.generateTokenCalls)
        assertEquals(2, wscApi.getVehiclesCalls)
        assertEquals("reissued-access-token", sessionManager.accessToken)
    }

    @Test
    fun deadRefreshTokenIsClearedAndFallsBackToSinglePasswordAttempt() = runBlocking {
        var nowMs = 2_000_000L
        val prefs = InMemorySharedPreferences()
        val sessionManager = SessionManager(prefs).apply {
            username = "user@example.com"
            password = "secret"
            accessToken = "expired-access-token"
            refreshToken = "dead-refresh-token"
            accessTokenExpiresAtMs = nowMs - 1_000L
            hidasIdent = "hidas-123"
            clientRegKey = "reg-key-123"
            authPlatform = "HONDALINK"
        }
        val identityApi = FakeIdentityApi(
            reissueResponseProvider = {
                Response.error(
                    400,
                    """{"error_code":"HIDAS20020","error_description":"Token validation failed"}"""
                        .toResponseBody("application/json".toMediaType()),
                )
            },
        )
        val wscApi = FakeHondaWscApi()
        val authService = AuthService(identityApi, wscApi, sessionManager, clock = { nowMs })

        val clarityVehicle = Vehicle(
            vin = "JHMZC5F30JC000001",
            modelYear = "2018",
            divisionName = "Honda",
            modelCode = "CLARITY",
        )

        val result = authService.ensureAuthForVehicle(clarityVehicle, isInteractive = false)
        assertTrue(result.isSuccess)
        assertEquals(1, identityApi.reissueTokenCalls)
        assertEquals(1, identityApi.generateTokenCalls)
        assertEquals("new-access-token", sessionManager.accessToken)
        assertEquals("initial-refresh-token", sessionManager.refreshToken)
    }

    private class FakeIdentityApi(
        private val tokenResponseProvider: () -> Response<TokenResponse> = {
            Response.success(
                TokenResponse(
                    requestStatus = "success",
                    token = Token(
                        accessToken = "new-access-token",
                        refreshToken = "initial-refresh-token",
                        expiresIn = 3600L,
                    ),
                    user = User(hidasIdent = "new-hidas-ident"),
                ),
            )
        },
        private val reissueResponseProvider: () -> Response<TokenReissueResponse> = {
            Response.success(
                TokenReissueResponse(
                    requestStatus = "success",
                    token = Token(
                        accessToken = "reissued-access-token",
                        refreshToken = "rotated-refresh-token",
                        expiresIn = 3600L,
                    ),
                ),
            )
        },
    ) : IdentityApi {
        var registerCalls = 0
        var generateTokenCalls = 0
        var reissueTokenCalls = 0

        override suspend fun registerClient(data: Map<String, String>): Response<ClientRegistrationResponse> {
            registerCalls++
            return Response.success(
                ClientRegistrationResponse(
                    clientRegistrationKey = ClientRegistrationKey(clientRegKey = "reg-key-$registerCalls"),
                ),
            )
        }

        override suspend fun generateToken(data: Map<String, String>): Response<TokenResponse> {
            generateTokenCalls++
            return tokenResponseProvider()
        }

        override suspend fun reissueToken(data: Map<String, String>): Response<TokenReissueResponse> {
            reissueTokenCalls++
            return reissueResponseProvider()
        }
    }

    private class FakeHondaWscApi(
        private val vehiclesResponseProvider: () -> Response<VehicleInfoResponse> = {
            Response.success(VehicleInfoResponse(status = "SUCCESS", vehicleInfo = emptyList()))
        },
    ) : HondaWscApi {
        var getVehiclesCalls = 0

        override suspend fun getVehicles(headers: Map<String, String>): Response<VehicleInfoResponse> {
            getVehiclesCalls++
            return vehiclesResponseProvider()
        }

        override suspend fun getCigToken(headers: Map<String, String>, request: CigTokenRequest): Response<CigTokenResponse> =
            throw UnsupportedOperationException()

        override suspend fun requestDashboard(headers: Map<String, String>, request: DashboardRequest): Response<DashboardResponse> =
            throw UnsupportedOperationException()

        override suspend fun startClimate(headers: Map<String, String>, request: ClimateRequest): Response<ClimateResponse> =
            throw UnsupportedOperationException()

        override suspend fun stopClimate(headers: Map<String, String>, request: ClimateRequest): Response<ClimateResponse> =
            throw UnsupportedOperationException()

        override suspend fun setTargetChargeLevel(headers: Map<String, String>, request: TargetChargeLevelRequest): Response<RemoteCommandResponse> =
            throw UnsupportedOperationException()

        override suspend fun requestLightHorn(action: String, headers: Map<String, String>, request: RemoteCommandRequest): Response<RemoteCommandResponse> =
            throw UnsupportedOperationException()

        override suspend fun requestStopLightHorn(action: String, headers: Map<String, String>, request: RemoteCommandRequest): Response<RemoteCommandResponse> =
            throw UnsupportedOperationException()

        override suspend fun requestDoorLock(action: String, headers: Map<String, String>, request: RemoteCommandRequest): Response<RemoteCommandResponse> =
            throw UnsupportedOperationException()

        override suspend fun getClimateStatus(vin: String, headers: Map<String, String>): Response<JsonObject> =
            throw UnsupportedOperationException()

        override suspend fun requestVehicleLocation(action: String, headers: Map<String, String>, request: RemoteCommandRequest): Response<RemoteCommandResponse> =
            throw UnsupportedOperationException()

        override suspend fun getDashboardLatest(vin: String, headers: Map<String, String>, request: DashboardLatestRequest): Response<JsonObject> =
            throw UnsupportedOperationException()

        override suspend fun requestDashboardRaw(headers: Map<String, String>, request: JsonObject): Response<JsonObject> =
            throw UnsupportedOperationException()

        override suspend fun getCigCommandResult(engine: String, requestId: String, headers: Map<String, String>): Response<JsonObject> =
            throw UnsupportedOperationException()

        override suspend fun requestChargeAsyncLevel(headers: Map<String, String>, request: CigTokenRequest): Response<JsonObject> =
            throw UnsupportedOperationException()

        override suspend fun getChargeResult(command: String, requestId: String, headers: Map<String, String>): Response<JsonObject> =
            throw UnsupportedOperationException()

        override suspend fun getClarityVinServiceAuth(headers: Map<String, String>): Response<ResponseBody> =
            throw UnsupportedOperationException()

        override suspend fun registerClarityRemoteList(headers: Map<String, String>, requestData: String, vin: String): Response<ResponseBody> =
            throw UnsupportedOperationException()
    }

    private class InMemorySharedPreferences : SharedPreferences {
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

            override fun apply() {
                commit()
            }
        }
    }
}
