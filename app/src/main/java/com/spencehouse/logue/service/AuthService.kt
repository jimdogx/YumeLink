package com.spencehouse.logue.service

import android.util.Log
import com.spencehouse.logue.service.remote.HondaWscApi
import com.spencehouse.logue.service.remote.IdentityApi
import com.spencehouse.logue.service.remote.dto.Vehicle
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthService internal constructor(
    private val identityApi: IdentityApi,
    private val wscApi: HondaWscApi,
    val sessionManager: SessionManager,
    private val clock: () -> Long,
) {
    @Inject
    constructor(
        identityApi: IdentityApi,
        wscApi: HondaWscApi,
        sessionManager: SessionManager,
    ) : this(identityApi, wscApi, sessionManager, System::currentTimeMillis)

    private val tag = "AuthService"
    private val authMutex = Mutex()
    var vehicles: List<Vehicle> = emptyList()
    var selectedVin: String? = sessionManager.vin

    fun isSilentAuthPaused(): Boolean = sessionManager.isSilentAuthPaused

    suspend fun login(
        username: String? = null,
        password: String? = null,
        vin: String? = null,
        isInteractive: Boolean = (username != null || password != null),
    ): Result<Unit> {
        val finalUsername = (username ?: sessionManager.username)?.trim()
        val finalPassword = password ?: sessionManager.password

        if (finalUsername.isNullOrEmpty() || finalPassword.isNullOrEmpty()) {
            return Result.failure(
                ServerApiException(
                    AppError(
                        title = "Sign In Required",
                        message = "No HondaLink credentials are saved. Please sign in with your email and password.",
                        isRetryable = false,
                        isAuthCredentialOrLockoutError = true,
                    ),
                ),
            )
        }

        if (!isInteractive && sessionManager.isSilentAuthPaused) {
            logW("Skipping silent login because automatic sign-in is paused after a previous auth failure")
            return Result.failure(ServerApiException(silentAuthPausedError()))
        }

        return try {
            logD("Starting ${if (isInteractive) "interactive" else "silent"} login for $finalUsername")

            var vehiclesResp = if (!isInteractive && hasReusableToken()) {
                if (isAccessTokenExpiredOrExpiringSoon()) {
                    logD("Existing access token expired or expiring soon; attempting token reissue before loading vehicles")
                    tryReissueCurrentToken()
                }
                val useHondaLinkHeaders = sessionManager.authPlatform == "HONDALINK"
                logD("Attempting to load vehicles using existing session token before re-authenticating")
                var resp = wscApi.getVehicles(buildVehicleHeaders(useHondaLinkHeaders = useHondaLinkHeaders))
                if ((resp.code() == 401 || resp.code() == 403) && tryReissueCurrentToken()) {
                    logD("Token reissued after ${resp.code()} from getVehicles; retrying getVehicles with refreshed token")
                    resp = wscApi.getVehicles(buildVehicleHeaders(useHondaLinkHeaders = useHondaLinkHeaders))
                }
                resp
            } else {
                null
            }

            val existingTokenSucceeded = vehiclesResp != null &&
                vehiclesResp.isSuccessful &&
                vehiclesResp.body()?.status == "SUCCESS"

            if (!existingTokenSucceeded) {
                val shouldAuthenticate = vehiclesResp == null ||
                    vehiclesResp.code() == 401 ||
                    vehiclesResp.code() == 403 ||
                    (sessionManager.authPlatform == "HONDALINK" && vehiclesResp.code() == 400)

                if (shouldAuthenticate) {
                    authenticateWithClient(
                        username = finalUsername,
                        password = finalPassword,
                        useUltiumClient = true,
                        isInteractive = isInteractive,
                    ).getOrElse { return Result.failure(it) }

                    vehiclesResp = wscApi.getVehicles(buildVehicleHeaders(useHondaLinkHeaders = false))
                }
            }

            val finalVehiclesResp = vehiclesResp!!
            val vehicleData = finalVehiclesResp.body()
            if (!finalVehiclesResp.isSuccessful || vehicleData == null) {
                val errorBody = finalVehiclesResp.errorBody()?.string()
                logE("Failed to get vehicles. Code: ${finalVehiclesResp.code()}, Error: $errorBody")
                return Result.failure(
                    ServerApiException(
                        ServerErrorParser.fromHttpError(
                            actionTitle = "Unable to Load Vehicles",
                            httpCode = finalVehiclesResp.code(),
                            rawBody = errorBody,
                            fallbackMessage = "Could not load the vehicles on your HondaLink account. Please try again.",
                        ),
                    ),
                )
            }

            if (vehicleData.status != "SUCCESS") {
                return Result.failure(
                    ServerApiException(
                        ServerErrorParser.fromHttpError(
                            actionTitle = "Unable to Load Vehicles",
                            rawBody = vehicleData.status,
                            fallbackMessage = "Honda's servers returned an unexpected status while loading your vehicles.",
                        ),
                    ),
                )
            }

            this.vehicles = vehicleData.vehicleInfo
            logD("Fetched ${vehicles.size} vehicles")
            if (vehicles.isEmpty()) {
                return Result.failure(
                    ServerApiException(
                        AppError(
                            title = "No Vehicles Found",
                            message = "No vehicles were found on your HondaLink account. Please verify your vehicle is linked in the official HondaLink app.",
                            isRetryable = false,
                        ),
                    ),
                )
            }

            val savedVin = sessionManager.vin
            this.selectedVin = vin ?: savedVin ?: vehicles.first().vin
            sessionManager.vin = selectedVin
            logD("Selected VIN: $selectedVin")

            val currentVehicle = getSelectedVehicle()
            if (currentVehicle != null) {
                sessionManager.saveSelectedVehicle(currentVehicle)
                ensureAuthForVehicle(currentVehicle, isInteractive = isInteractive)
                    .onFailure { return Result.failure(it) }
            }

            Result.success(Unit)
        } catch (e: Exception) {
            logE("Login exception", e)
            Result.failure(
                if (e is ServerApiException) e
                else ServerApiException(
                    ServerErrorParser.fromThrowable(
                        throwable = e,
                        actionTitle = "Sign In Failed",
                        fallbackMessage = "Unable to sign in to HondaLink right now. Please try again.",
                    ),
                    cause = e,
                ),
            )
        }
    }

    suspend fun ensureAuthForVehicle(
        vehicle: Vehicle,
        isInteractive: Boolean = false,
    ): Result<Unit> {
        val targetPlatform = if (vehicle.isUltiumEv) "ULTIUM" else "HONDALINK"
        if (hasValidSessionForPlatform(targetPlatform, vehicle.isUltiumEv)) {
            if (!isAccessTokenExpiredOrExpiringSoon()) {
                return Result.success(Unit)
            }
            logD("Access token for $targetPlatform expired or expiring soon; attempting /hidas/rs/token/reissue")
            if (tryReissueCurrentToken()) {
                return Result.success(Unit)
            }
        }

        if (!isInteractive && sessionManager.isSilentAuthPaused) {
            logW("Skipping silent auth switch to $targetPlatform because automatic sign-in is paused")
            return Result.failure(ServerApiException(silentAuthPausedError()))
        }

        val finalUsername = sessionManager.username?.trim() ?: return Result.failure(
            ServerApiException(
                AppError(
                    title = "Sign In Required",
                    message = "Your saved HondaLink username is missing. Please sign out and sign back in.",
                    isRetryable = false,
                    isAuthCredentialOrLockoutError = true,
                ),
            ),
        )
        val finalPassword = sessionManager.password ?: return Result.failure(
            ServerApiException(
                AppError(
                    title = "Sign In Required",
                    message = "Your saved HondaLink password is missing. Please sign out and sign back in.",
                    isRetryable = false,
                    isAuthCredentialOrLockoutError = true,
                ),
            ),
        )

        logD("Switching auth token to platform $targetPlatform for VIN ${vehicle.vin} (${vehicle.modelCode})")
        return authenticateWithClient(
            username = finalUsername,
            password = finalPassword,
            useUltiumClient = vehicle.isUltiumEv,
            isInteractive = isInteractive,
            reuseIfPlatformMatches = true,
        )
    }

    private fun hasReusableToken(): Boolean =
        !sessionManager.accessToken.isNullOrEmpty() && !sessionManager.hidasIdent.isNullOrEmpty()

    private fun isAccessTokenExpiredOrExpiringSoon(): Boolean {
        val expiresAt = sessionManager.accessTokenExpiresAtMs
        return expiresAt > 0L && (clock() + TOKEN_EXPIRY_BUFFER_MS) >= expiresAt
    }

    private fun hasValidSessionForPlatform(targetPlatform: String, isUltiumEv: Boolean): Boolean =
        !sessionManager.accessToken.isNullOrEmpty() &&
            !sessionManager.hidasIdent.isNullOrEmpty() &&
            sessionManager.authPlatform == targetPlatform &&
            (isUltiumEv || !sessionManager.clientRegKey.isNullOrEmpty())

    /**
     * Attempts to refresh the current access token via `/hidas/rs/token/reissue` using the stored
     * `client_reg_key` and `refresh_token`. Never submits username/password, so it cannot trigger
     * a password lockout.
     */
    private suspend fun tryReissueCurrentToken(): Boolean = authMutex.withLock {
        val regKey = sessionManager.clientRegKey?.takeIf { it.isNotBlank() } ?: return@withLock false
        val refreshToken = sessionManager.refreshToken?.takeIf { it.isNotBlank() } ?: return@withLock false

        return@withLock try {
            logD("Attempting token reissue for platform ${sessionManager.authPlatform ?: "UNKNOWN"}")
            val resp = identityApi.reissueToken(
                mapOf(
                    "client_reg_key" to regKey,
                    "refresh_token" to refreshToken,
                ),
            )
            val body = if (resp.isSuccessful) resp.body() else null
            val newToken = body?.token
            if (resp.isSuccessful && body?.requestStatus == "success" && newToken != null) {
                sessionManager.accessToken = newToken.accessToken
                sessionManager.refreshToken = newToken.refreshToken ?: refreshToken
                sessionManager.accessTokenExpiresAtMs = computeExpiresAtMs(newToken.expiresIn)
                sessionManager.isSilentAuthPaused = false
                logD("Token reissued successfully without password authentication")
                true
            } else {
                val errorBody = resp.errorBody()?.string()
                logW("Token reissue failed. Code: ${resp.code()}, Error: $errorBody")
                if (resp.code() in NON_RETRYABLE_AUTH_HTTP_CODES) {
                    // Clear dead refresh token so we don't keep retrying it
                    sessionManager.refreshToken = null
                }
                false
            }
        } catch (e: Exception) {
            logW("Token reissue exception: ${e.message}")
            false
        }
    }

    private fun computeExpiresAtMs(expiresInSeconds: Long?): Long {
        val seconds = expiresInSeconds?.takeIf { it > 0L } ?: return 0L
        return clock() + (seconds * 1000L)
    }

    private fun buildVehicleHeaders(useHondaLinkHeaders: Boolean): Map<String, String> {
        val baseHeaders = if (useHondaLinkHeaders) Config.HONDALINK_COMMON_HEADERS else Config.COMMON_HEADERS
        return baseHeaders.toMutableMap().apply {
            put("Authorization", "Bearer ${sessionManager.accessToken}")
            put("hondaHeaderType.version", "2.0")
            put("hondaHeaderType.siteId", "00e0e97f0fb543208a918fc946dea334")
            put("hondaHeaderType.messageId", UUID.randomUUID().toString())
            put("hondaHeaderType.systemId", "com.honda.dealer.cv_android")
            put("hondaHeaderType.userId", sessionManager.hidasIdent!!)
            put("hondaHeaderType.clientType", "Mobile")
            put(
                "hondaHeaderType.collectedTimeStamp",
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date()),
            )
            put("Content-Type", "application/json")
            put("Accept", "application/json")
        }
    }

    private suspend fun authenticateWithClient(
        username: String,
        password: String,
        useUltiumClient: Boolean,
        isInteractive: Boolean,
        reuseIfPlatformMatches: Boolean = false,
    ): Result<Unit> = authMutex.withLock {
        val clientId = if (useUltiumClient) Config.CLIENT_ID else Config.HONDALINK_CLIENT_ID
        val clientSecret = if (useUltiumClient) Config.CLIENT_SECRET else Config.HONDALINK_CLIENT_SECRET
        val description = if (useUltiumClient) "Android_Logue_Client" else "Android"
        val platformName = if (useUltiumClient) "ULTIUM" else "HONDALINK"

        if (reuseIfPlatformMatches &&
            hasValidSessionForPlatform(platformName, useUltiumClient) &&
            !isAccessTokenExpiredOrExpiringSoon()
        ) {
            return@withLock Result.success(Unit)
        }

        if (!isInteractive && sessionManager.isSilentAuthPaused) {
            logW("Blocked silent token generation ($platformName): automatic sign-in is paused")
            return@withLock Result.failure(ServerApiException(silentAuthPausedError()))
        }

        // 1. Register Client (single attempt)
        val regResp = identityApi.registerClient(
            mapOf(
                "client_id" to clientId,
                "client_secret" to clientSecret,
            ),
        )
        val clientRegKey = if (regResp.isSuccessful) {
            regResp.body()?.clientRegistrationKey?.clientRegKey
        } else {
            null
        }
        if (clientRegKey == null) {
            val regErrorBody = regResp.errorBody()?.string()
            logE("Failed to register client ($platformName). Code: ${regResp.code()}, Error: $regErrorBody")
            return@withLock Result.failure(
                ServerApiException(
                    ServerErrorParser.fromHttpError(
                        actionTitle = "Sign In Failed",
                        httpCode = regResp.code(),
                        rawBody = regErrorBody,
                        fallbackMessage = "Unable to register this device with Honda's servers. Please try again.",
                    ),
                ),
            )
        }
        logD("Client registered successfully ($platformName)")

        // 2. Generate Token — NEVER automatically retry credential submission so we do not trigger
        // or extend HondaLink's account lockout (HIDAS returns HTTP 400 / HIDAS20009 on lockouts and bad passwords).
        logD("Attempting to generate token ($platformName)")
        val tokenFields = if (useUltiumClient) {
            mapOf(
                "client_reg_key" to clientRegKey,
                "device_description" to description,
                "username" to username,
                "password" to password,
            )
        } else {
            mapOf(
                "client_reg_key" to clientRegKey,
                "description" to description,
                "device_description" to description,
                "username" to username,
                "password" to password,
            )
        }

        val tokenResp = identityApi.generateToken(tokenFields)
        if (!tokenResp.isSuccessful) {
            val errorBody = tokenResp.errorBody()?.string()
            logW("Token generation failed ($platformName) with code: ${tokenResp.code()}, error: $errorBody")
            val parsedError = ServerErrorParser.fromHttpError(
                actionTitle = "Sign In Failed",
                httpCode = tokenResp.code(),
                rawBody = errorBody,
                fallbackMessage = "HondaLink could not complete sign-in. Your account may be temporarily locked or your email and password could not be verified.",
            )
            if (parsedError.isAuthCredentialOrLockoutError || tokenResp.code() in NON_RETRYABLE_AUTH_HTTP_CODES) {
                sessionManager.isSilentAuthPaused = true
                logW("Paused automatic/background sign-in after auth failure (HTTP ${tokenResp.code()}, code=${parsedError.errorCode})")
            }
            return@withLock Result.failure(ServerApiException(parsedError))
        }

        val tokenData = tokenResp.body()
        if (tokenData == null || tokenData.requestStatus != "success") {
            sessionManager.isSilentAuthPaused = true
            return@withLock Result.failure(
                ServerApiException(
                    ServerErrorParser.fromHttpError(
                        actionTitle = "Sign In Failed",
                        rawBody = tokenData?.requestStatus,
                        fallbackMessage = "Honda's servers did not approve sign-in. Your account may be temporarily locked or your credentials could not be verified.",
                        isRetryable = false,
                    ).copy(isAuthCredentialOrLockoutError = true),
                ),
            )
        }

        sessionManager.accessToken = tokenData.token.accessToken
        sessionManager.refreshToken = tokenData.token.refreshToken
        sessionManager.accessTokenExpiresAtMs = computeExpiresAtMs(tokenData.token.expiresIn)
        sessionManager.hidasIdent = tokenData.user.hidasIdent
        sessionManager.clientRegKey = clientRegKey
        sessionManager.authPlatform = platformName
        sessionManager.username = username
        sessionManager.password = password
        sessionManager.isSilentAuthPaused = false
        logD("Token generated and session saved for $platformName")
        Result.success(Unit)
    }

    private fun silentAuthPausedError(): AppError = AppError(
        title = "Sign In Paused",
        message = "Automatic sign-in is paused after a previous HondaLink authentication failure so your account isn't locked out. If your account is locked (typically about 20 minutes), wait before signing in again, or sign out and sign in manually.",
        isRetryable = false,
        isAuthCredentialOrLockoutError = true,
    )

    fun updateSelectedVin(vin: String) {
        this.selectedVin = vin
        sessionManager.vin = vin
        vehicles.find { it.vin == vin }?.let { sessionManager.saveSelectedVehicle(it) }
        logD("Persistence updated for VIN: $vin")
    }

    fun getSelectedVehicle(vinOverride: String? = null): Vehicle? {
        val targetVin = vinOverride ?: selectedVin ?: sessionManager.vin
        val inMemory = vehicles.find { it.vin == targetVin } ?: vehicles.firstOrNull()
        if (inMemory != null) {
            return inMemory
        }
        return sessionManager.getSelectedVehicle(targetVin)
    }

    fun logout() {
        logD("Logging out")
        sessionManager.logout()
        vehicles = emptyList()
        selectedVin = null
    }

    fun getVehicleName(): String {
        val vehicle = getSelectedVehicle()
        val name = vehicle?.aliasName ?: vehicle?.let { "${it.modelYear} ${it.divisionName} ${it.modelCode}" } ?: "Unknown Vehicle"
        logD("getVehicleName: $name (selectedVin: $selectedVin, vehicleCount: ${vehicles.size})")
        return name
    }

    fun isLoggedIn(): Boolean {
        return (sessionManager.username != null) && (sessionManager.password != null)
    }

    private fun logD(message: String) {
        runCatching { Log.d(tag, message) }
    }

    private fun logW(message: String) {
        runCatching { Log.w(tag, message) }
    }

    private fun logE(message: String, throwable: Throwable? = null) {
        runCatching {
            if (throwable != null) Log.e(tag, message, throwable) else Log.e(tag, message)
        }
    }

    companion object {
        private val NON_RETRYABLE_AUTH_HTTP_CODES = setOf(400, 401, 403, 429)
        private const val TOKEN_EXPIRY_BUFFER_MS = 60_000L
    }
}
