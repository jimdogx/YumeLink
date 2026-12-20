package com.spencehouse.logue.ui.model

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.spencehouse.logue.service.AppError
import com.spencehouse.logue.service.AuthService
import com.spencehouse.logue.service.ServerErrorParser
import com.spencehouse.logue.service.VehicleService
import com.spencehouse.logue.service.WearableSyncManager
import com.spencehouse.logue.service.mqtt.AwsMqttClient
import com.spencehouse.logue.service.schedule.ScheduledChargeManager
import com.spencehouse.logue.service.schedule.ScheduledClimateManager
import com.spencehouse.logue.widget.BatteryWidget
import com.spencehouse.logue.widget.ClimateWidget
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

@HiltViewModel
class DashboardViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val authService: AuthService,
    private val vehicleService: VehicleService,
    private val wearableSyncManager: WearableSyncManager,
    private val scheduledChargeManager: ScheduledChargeManager,
    private val scheduledClimateManager: ScheduledClimateManager,
) : ViewModel() {

    private val tag = "DashboardViewModel"
    var uiState by mutableStateOf(DashboardUiState())
        private set

    private var mqttClient: AwsMqttClient? = null
    private var refreshJob: Job? = null
    private var resumeJob: Job? = null
    private var mqttRetryJob: Job? = null
    private var activeCommandJob: Job? = null
    private var cooldownTickerJob: Job? = null
    private var nextCommandId: Long = 0L
    private var activeRefreshCount: Int = 0
    private var pendingDialogRetry: (() -> Unit)? = null
    private var pendingBannerRetry: (() -> Unit)? = null

    @Volatile
    private var isInForeground = true
    private var hasBeenBackgrounded = false

    var isRefreshing by mutableStateOf(value = false)
        private set

    init {
        Log.d(tag, "Initializing DashboardViewModel")
        initializeDashboard()
        startAutoRefresh()
    }

    fun onBackground() {
        Log.d(tag, "App moved to background; pausing auto-refresh")
        isInForeground = false
        hasBeenBackgrounded = true
        refreshJob?.cancel()
        resumeJob?.cancel()
        mqttRetryJob?.cancel()
        cooldownTickerJob?.cancel()
    }

    fun onForeground() {
        isInForeground = true
        syncClarityCooldownTicker()
        if (!hasBeenBackgrounded) {
            if (refreshJob?.isActive != true) {
                startAutoRefresh()
            }
            return
        }

        Log.d(tag, "App returned to foreground; scheduling grace-period refresh")
        // Clear any stale transient connectivity banner before re-checking
        if (uiState.bannerError?.isTransientNetworkError == true) {
            dismissBannerError()
        }

        resumeJob?.cancel()
        resumeJob = viewModelScope.launch {
            // Give Android a brief window to restore network/DNS sockets after wake/resume
            delay(1000.milliseconds)
            if (!isInForeground) return@launch

            if (authService.isSilentAuthPaused()) {
                Log.w(tag, "Skipping automatic foreground auth/refresh because silent sign-in is paused")
                return@launch
            }

            if (authService.vehicles.isEmpty()) {
                initializeDashboard()
            } else if (uiState.isEv) {
                val vin = authService.selectedVin
                val vehicle = vin?.let { vehicleService.resolveVehicle(it) }
                if (vehicle != null && vehicle.isUltiumEv && mqttClient?.isConnected() != true) {
                    connectMqtt(allowTransientRetry = true)
                } else {
                    refreshData(isUserInitiated = false)
                }
            }
            startAutoRefresh()
        }
    }

    private fun initializeDashboard() {
        viewModelScope.launch {
            var loginError: AppError? = null
            if (authService.vehicles.isEmpty()) {
                Log.d(tag, "Vehicles empty, attempting silent login")
                var loginResult = authService.login()
                if (loginResult.isFailure) {
                    val firstError = ServerErrorParser.fromThrowable(
                        throwable = loginResult.exceptionOrNull()!!,
                        actionTitle = "Unable to Connect to HondaLink",
                        fallbackMessage = "Could not load your HondaLink account and vehicles. Please try again or sign out and sign back in.",
                    )
                    if (firstError.isTransientNetworkError && isInForeground) {
                        Log.d(tag, "Silent login hit transient network error; retrying once after brief delay")
                        delay(2000.milliseconds)
                        if (isInForeground) {
                            loginResult = authService.login()
                        }
                    }
                }
                loginResult.onFailure {
                    Log.e(tag, "Silent login failed during initialization", it)
                    loginError = ServerErrorParser.fromThrowable(
                        throwable = it,
                        actionTitle = "Unable to Connect to HondaLink",
                        fallbackMessage = "Could not load your HondaLink account and vehicles. Please try again or sign out and sign back in.",
                    )
                }
            }

            val mappedVehicles = authService.vehicles.map {
                VehicleUiModel(
                    vin = it.vin,
                    modelYear = it.modelYear,
                    divisionName = it.divisionName,
                    modelCode = it.modelCode,
                    aliasName = it.aliasName,
                    asset34FrontPath = it.asset34FrontPath,
                )
            }
            Log.d(tag, "Mapped vehicles in init: $mappedVehicles")

            val vehicleName = authService.getVehicleName()
            val hasVehicleMetadata = mappedVehicles.isNotEmpty() || authService.getSelectedVehicle() != null
            val isEv = if (hasVehicleMetadata) checkIfEv(vehicleName) else true
            uiState = uiState.copy(
                vehicleName = vehicleName,
                vehicles = mappedVehicles,
                selectedVin = authService.selectedVin,
                isEv = isEv,
                useCelsius = authService.sessionManager.useCelsius,
                useKilometers = authService.sessionManager.useKilometers,
                useKpa = authService.sessionManager.useKpa,
                savedPin = authService.sessionManager.pin,
                gasRange = authService.sessionManager.cachedGasRange.takeIf { it >= 0 },
                insideTemp = authService.sessionManager.cachedInsideTemp,
                outsideTemp = authService.sessionManager.cachedOutsideTemp,
                insideTempIsCelsius = authService.sessionManager.cachedInsideTempIsCelsius,
                outsideTempIsCelsius = authService.sessionManager.cachedOutsideTempIsCelsius,
                scheduledChargeSummary = authService.selectedVin?.let { scheduledChargeManager.getScheduleSummary(it) },
                scheduledClimateSummary = authService.selectedVin?.let { scheduledClimateManager.getScheduleSummary(it) },
            )

            if (loginError != null) {
                if (isInForeground) {
                    updateStatus("Connection error")
                    val retryAction: (() -> Unit)? = if (loginError!!.isRetryable) ({ initializeDashboard() }) else null
                    showBannerError(loginError!!, onRetry = retryAction)
                    showDialogError(loginError!!, onRetry = retryAction)
                }
                return@launch
            }

            dismissBannerError()
            syncClarityCooldownTicker()
            if (isEv) {
                connectMqtt()
            } else {
                updateStatus("Not an EV. OnStar must be active.")
            }
        }
    }

    private fun showBannerError(error: AppError, onRetry: (() -> Unit)? = null) {
        pendingBannerRetry = onRetry
        uiState = uiState.copy(bannerError = error)
    }

    private fun showDialogError(error: AppError, onRetry: (() -> Unit)? = null) {
        pendingDialogRetry = onRetry
        uiState = uiState.copy(
            dialogError = error,
            hasDialogRetry = onRetry != null && error.isRetryable,
        )
    }

    fun dismissBannerError() {
        pendingBannerRetry = null
        uiState = uiState.copy(bannerError = null)
    }

    fun retryBannerError() {
        val retry = pendingBannerRetry
        dismissBannerError()
        if (retry != null) {
            retry()
        } else {
            refreshData(isUserInitiated = true)
        }
    }

    fun dismissDialogError() {
        pendingDialogRetry = null
        uiState = uiState.copy(dialogError = null, hasDialogRetry = false)
    }

    fun retryDialogError() {
        val retry = pendingDialogRetry
        dismissDialogError()
        retry?.invoke()
    }

    private fun checkIfEv(name: String): Boolean {
        val evModels = listOf("ZDX", "PROLOGUE", "EV", "CLARITY")
        return evModels.any { name.uppercase().contains(it) }
    }

    private fun connectMqtt(allowTransientRetry: Boolean = true) {
        val vin = authService.selectedVin
        if ((vin == null) || (!uiState.isEv)) return
        val vehicle = vehicleService.resolveVehicle(vin)

        if (!vehicle.isUltiumEv) {
            Log.d(tag, "Vehicle ${vehicle.vin} (${vehicle.modelCode}) uses HondaLink HTTP telematics; skipping MQTT")
            refreshData(isUserInitiated = false)
            return
        }

        if (!isInForeground) {
            Log.d(tag, "Skipping MQTT connect while app is in background")
            return
        }

        viewModelScope.launch {
            try {
                Log.d(tag, "Connecting MQTT for VIN: ${vehicle.vin} (${vehicle.modelCode})")
                updateStatus("Authenticating MQTT...")
                val credsResult = vehicleService.getCigToken(vehicle)
                val creds = credsResult.getOrElse {
                    Log.e(tag, "Failed to get CIG token", it)
                    if (!isInForeground) return@launch
                    val appError = ServerErrorParser.fromThrowable(
                        throwable = it,
                        actionTitle = "Connection Authentication Failed",
                        fallbackMessage = "Could not authenticate with Honda's telemetry servers.",
                    )
                    if (allowTransientRetry && appError.isTransientNetworkError) {
                        Log.d(tag, "Transient error getting CIG token; retrying silently in 2.5s")
                        scheduleSilentMqttRetry()
                        return@launch
                    }
                    val errorMsg = it.message ?: ""
                    if (errorMsg.contains("scope is invalid", ignoreCase = true)) {
                        updateStatus("Not an EV. OnStar must be active.")
                        uiState = uiState.copy(isEv = false)
                        showBannerError(appError)
                    } else {
                        updateStatus("Connection error")
                        showBannerError(appError) { connectMqtt(allowTransientRetry = false) }
                    }
                    return@launch
                }

                Log.d(tag, "CIG Token received, initializing AwsMqttClient")
                updateStatus("Connecting to AWS IoT...")
                mqttClient?.disconnect()
                mqttClient = AwsMqttClient(
                    vin = vehicle.vin,
                    cigToken = creds.token,
                    cigSignature = creds.tokenSignature,
                    onMessageCallback = { topic, payload ->
                        Log.d(tag, "MQTT Message received on $topic")
                        onMqttMessage(topic, payload)
                    },
                    onConnected = {
                        Log.i(tag, "MQTT Connected successfully")
                        mqttRetryJob?.cancel()
                        dismissBannerError()
                        updateStatus("Connected")
                        refreshData(isUserInitiated = false)
                    },
                ) { error ->
                    Log.e(tag, "MQTT Client Error: $error")
                    if (!isInForeground) {
                        Log.d(tag, "Suppressing MQTT disconnect error while app is in background")
                        return@AwsMqttClient
                    }
                    val appError = ServerErrorParser.fromThrowable(
                        throwable = Exception(error),
                        actionTitle = "Live Connection Error",
                        fallbackMessage = "Lost the live connection to Honda's telemetry service. Please try again.",
                    )
                    if (allowTransientRetry && appError.isTransientNetworkError) {
                        Log.d(tag, "Transient MQTT error in foreground; retrying silently in 2.5s")
                        scheduleSilentMqttRetry()
                        return@AwsMqttClient
                    }
                    updateStatus("Connection error")
                    showBannerError(appError) { connectMqtt(allowTransientRetry = false) }
                }
                mqttClient?.connect()
            } catch (e: Exception) {
                Log.e(tag, "connectMqtt exception", e)
                if (!isInForeground) return@launch
                val appError = ServerErrorParser.fromThrowable(
                    throwable = e,
                    actionTitle = "Connection Error",
                    fallbackMessage = "Could not connect to Honda's telemetry service. Please try again.",
                )
                if (allowTransientRetry && appError.isTransientNetworkError) {
                    scheduleSilentMqttRetry()
                    return@launch
                }
                updateStatus("Connection error")
                showBannerError(appError) { connectMqtt(allowTransientRetry = false) }
            }
        }
    }

    private fun scheduleSilentMqttRetry() {
        mqttRetryJob?.cancel()
        mqttRetryJob = viewModelScope.launch {
            delay(2500.milliseconds)
            if (isInForeground && uiState.isEv) {
                connectMqtt(allowTransientRetry = false)
            }
        }
    }

    private fun onMqttMessage(topic: String, payload: String) {
        try {
            val json = JSONObject(payload)
            Log.v(tag, "Processing MQTT payload: $payload")
            if (topic.contains("DASHBOARD_ASYNC")) {
                updateDashboardUi(json)
            } else if (topic.contains("ENGINE_START_STOP_ASYNC")) {
                Log.d(tag, "Engine start/stop update received")
            } else if (topic.contains("CARFINDER_HORN_LIGHT_ASYNC")) {
                updateCarFinderUi(json)
            } else if (topic.contains("CARFINDER_LOCATION_ASYNC")) {
                updateVehicleLocationUi(json)
            }
        } catch (e: Exception) {
            Log.e(tag, "Error parsing MQTT message", e)
        }
    }

    private fun updateVehicleLocationUi(data: JSONObject) {
        val reported = data.optJSONObject("state")?.optJSONObject("reported") ?: data
        val rb = reported.optJSONObject("responseBody") ?: return

        Log.d(tag, "Updating UI with reported vehicle location data")
        val gpsData = rb.optJSONObject("gpsData")
        val coordinate = gpsData?.optJSONObject("coordinate")
        
        val latitude = coordinate?.optDouble("latitude") ?: Double.NaN
        val longitude = coordinate?.optDouble("longitude") ?: Double.NaN
        val timestamp = data.optLong("timestamp", System.currentTimeMillis() / 1000)

        if ((!latitude.isNaN()) && (!longitude.isNaN()) && (latitude != 0.0) && (longitude != 0.0)) {
            uiState = uiState.copy(
                vehicleLocation = VehicleLocation(latitude, longitude, timestamp),
            )
        }
    }

    private fun updateCarFinderUi(data: JSONObject) {
        val reported = data.optJSONObject("state")?.optJSONObject("reported") ?: data
        val rb = reported.optJSONObject("responseBody") ?: return

        Log.d(tag, "Updating UI with reported car finder data")
        val lightStatus = rb.optString("lightStatus", "OFF")
        val hornStatus = rb.optString("hornStatus", "OFF")

        uiState = uiState.copy(
            isFlashing = lightStatus == "ON",
            isHonking = hornStatus == "ON"
        )
    }

    private fun parseDmsOrDecimal(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        trimmed.toDoubleOrNull()?.let { return it }
        val sign = if (trimmed.startsWith("-")) -1.0 else 1.0
        val parts = trimmed.removePrefix("+").removePrefix("-").split(",")
        if (parts.size != 3) return null
        val deg = parts[0].toDoubleOrNull() ?: return null
        val min = parts[1].toDoubleOrNull() ?: return null
        val sec = parts[2].toDoubleOrNull() ?: return null
        return sign * (deg + (min / 60.0) + (sec / 3600.0))
    }

    private fun updateDashboardUi(
        data: JSONObject,
        isClarityVehicle: Boolean = false,
        isCachedData: Boolean = false,
    ) {
        val reported = data.optJSONObject("state")?.optJSONObject("reported") ?: data
        val rb = reported.optJSONObject("responseBody") ?: return

        val keysList = rb.keys().asSequence().toList()
        Log.d(tag, "Updating UI with reported dashboard data. Keys: $keysList")
        val evStatus = rb.optJSONObject("evStatus")
        val vehicleInfo = evStatus?.optJSONObject("vehicleInfo")
        if (isClarityVehicle && vehicleInfo != null) {
            Log.d(tag, "Clarity vehicleInfo keys: ${vehicleInfo.keys().asSequence().toList()}")
        }
        val fuelLevel = rb.optJSONObject("fuelLevel")
        val odometerData = rb.optJSONObject("odometer")
        val tireStatus = rb.optJSONObject("tireStatus")
        val chargeMode = rb.optJSONObject("getChargeMode")
        val chargeTime = rb.optJSONObject("hvBatteryChargeCompleteTime")

        val battery = vehicleInfo?.optJSONObject("soc")?.optString("value")?.toDoubleOrNull()?.roundToInt()
            ?: evStatus?.optDouble("soc")?.takeIf { !it.isNaN() }?.toInt()
            ?: rb.optJSONObject("batteryStatus")?.optDouble("soc")?.takeIf { !it.isNaN() }?.toInt()
            ?: rb.optJSONObject("hvBattery")?.optDouble("soc")?.takeIf { !it.isNaN() }?.toInt()
            ?: fuelLevel?.optJSONObject("currentLevel")?.optDouble("value")?.takeIf { !it.isNaN() }?.toInt()

        val rangeVal = vehicleInfo?.optJSONObject("evRange")?.optString("value")?.toDoubleOrNull()?.roundToInt()
            ?: evStatus?.optDouble("evRange")?.takeIf { !it.isNaN() }?.toInt()
            ?: rb.optJSONObject("evRange")?.optDouble("value")?.takeIf { !it.isNaN() }?.toInt()
            ?: rb.optJSONObject("evDriveRange")?.optDouble("value")?.takeIf { !it.isNaN() }?.toInt()
            ?: fuelLevel?.optJSONObject("driveRange")?.optDouble("value")?.takeIf { !it.isNaN() }?.toInt()

        val gasRangeVal = vehicleInfo?.optJSONObject("petRange")?.optString("value")?.toDoubleOrNull()?.roundToInt()
            ?: fuelLevel?.optJSONObject("driveRange")?.optDouble("value")?.takeIf { !it.isNaN() }?.toInt()

        val odometerUnit = odometerData?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: rb.optJSONObject("energyEfficiency")?.optJSONObject("odometer")?.optString("unit")?.takeIf { it.isNotEmpty() }

        val rangeUnit = vehicleInfo?.optJSONObject("evRange")?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: rb.optJSONObject("evRange")?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: rb.optJSONObject("evDriveRange")?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: rb.optJSONObject("estRangePerTCL")?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: rb.optJSONObject("targetChargeLevelSettings")
                ?.optJSONObject("projectedEVRangeGeneralAwayTargetChargeSet")
                ?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: fuelLevel?.optJSONObject("driveRange")?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: odometerUnit

        val gasRangeUnit = vehicleInfo?.optJSONObject("petRange")?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: fuelLevel?.optJSONObject("driveRange")?.optString("unit")?.takeIf { it.isNotEmpty() }
            ?: rangeUnit

        val chargeStatus = vehicleInfo?.optJSONObject("chargeStatus")?.optString("value")?.takeIf { it.isNotEmpty() }
            ?: evStatus?.optString("chargeStatus")?.takeIf { it.isNotEmpty() && !it.startsWith("{") }
            ?: evStatus?.optString("chgStatus")?.takeIf { it.isNotEmpty() }
        val plugStatus = vehicleInfo?.optJSONObject("plugStatus")?.optString("value")?.takeIf { it.isNotEmpty() }
            ?: evStatus?.optString("plugStatus")?.takeIf { it.isNotEmpty() && !it.startsWith("{") }
            ?: evStatus?.optString("evPlugin")?.takeIf { it.isNotEmpty() }
        val chargeModeValue = vehicleInfo?.optJSONObject("chargeMode")?.takeIf { it.optBoolean("valid", false) }?.optString("value")?.takeIf { it.isNotEmpty() }
            ?: evStatus?.optString("chargeMode")?.takeIf { it.isNotEmpty() && !it.startsWith("{") }
            ?: evStatus?.optString("chargerVoltage")?.takeIf { it.isNotEmpty() }
            ?: rb.optJSONObject("chargerPowerLevel")?.optString("value")?.takeIf { it.isNotEmpty() }
            ?: rb.optJSONObject("chargerVoltage")?.optString("value")?.takeIf { it.isNotEmpty() }
            ?: vehicleInfo?.optJSONObject("chargerPowerLevel")?.optString("value")?.takeIf { it.isNotEmpty() }
            ?: vehicleInfo?.optJSONObject("chargerVoltage")?.optString("value")?.takeIf { it.isNotEmpty() }

        val targetLevel = chargeMode?.optJSONObject("generalAwayTargetChargeLevel")?.optInt("value") ?: 80

        val isPluggedIn = (plugStatus?.lowercase() == "plugged") ||
            (plugStatus == "1") || (plugStatus == "2") || (plugStatus == "3") ||
            (chargeStatus?.lowercase() == "charging") ||
            (chargeStatus == "1")

        val (mainStatus, voltage) = formatChargeStatus(
            chargeStatus = chargeStatus,
            plugStatus = plugStatus,
            chargeMode = chargeModeValue,
            batteryPercentage = battery,
            cachedVoltage = authService.sessionManager.cachedVoltage.takeIf { it > 0 }
        )

        val latRaw = vehicleInfo?.optJSONObject("curPosLat")?.takeIf { it.optBoolean("valid", false) }?.optString("value")
            ?: vehicleInfo?.optJSONObject("naviCurPosLat")?.takeIf { it.optBoolean("valid", false) }?.optString("value")
        val lonRaw = vehicleInfo?.optJSONObject("curPosLon")?.takeIf { it.optBoolean("valid", false) }?.optString("value")
            ?: vehicleInfo?.optJSONObject("naviCurPosLon")?.takeIf { it.optBoolean("valid", false) }?.optString("value")
        val parsedLat = parseDmsOrDecimal(latRaw)
        val parsedLon = parseDmsOrDecimal(lonRaw)
        val updatedLocation = if (parsedLat != null && parsedLon != null && parsedLat != 0.0 && parsedLon != 0.0) {
            VehicleLocation(parsedLat, parsedLon, System.currentTimeMillis() / 1000)
        } else {
            uiState.vehicleLocation
        }

        val acRaw = vehicleInfo?.optJSONObject("acStatus")?.takeIf { it.optBoolean("valid", false) }?.optString("value")
        val updatedClimate = when (acRaw?.lowercase()) {
            "1", "on" -> "ON"
            "0", "off" -> "OFF"
            else -> uiState.climateStatus
        }

        val intTempObj = vehicleInfo?.optJSONObject("intTemp")?.takeIf { it.optBoolean("valid", true) }
            ?: rb.optJSONObject("temperature")?.optJSONObject("cabin")
        val extTempObj = vehicleInfo?.optJSONObject("extTemp")?.takeIf { it.optBoolean("valid", true) }
            ?: rb.optJSONObject("temperature")?.optJSONObject("outside")
            ?: rb.optJSONObject("temperature")?.optJSONObject("exterior")

        val parsedInsideTemp = intTempObj?.optString("value")?.toDoubleOrNull()?.roundToInt()
        val parsedOutsideTemp = extTempObj?.optString("value")?.toDoubleOrNull()?.roundToInt()

        val insideTempIsCelsius = if (parsedInsideTemp != null) {
            isCelsiusUnit(intTempObj.optString("unit")) ?: uiState.insideTempIsCelsius
        } else {
            uiState.insideTempIsCelsius
        }
        val outsideTempIsCelsius = if (parsedOutsideTemp != null) {
            isCelsiusUnit(extTempObj.optString("unit")) ?: uiState.outsideTempIsCelsius
        } else {
            uiState.outsideTempIsCelsius
        }

        val parsedOdometer = odometerData?.optString("value")?.toDoubleOrNull()?.roundToInt()
            ?: odometerData?.optInt("value")?.takeIf { it > 0 }
        val odometerVal = parsedOdometer ?: uiState.odometer

        val odometerIsKm = if (parsedOdometer != null) {
            isKilometersUnit(odometerUnit) ?: uiState.odometerIsKm
        } else {
            uiState.odometerIsKm
        }
        val rangeIsKm = if (rangeVal != null) {
            isKilometersUnit(rangeUnit) ?: uiState.rangeIsKm
        } else {
            uiState.rangeIsKm
        }
        val gasRangeIsKm = if (gasRangeVal != null) {
            isKilometersUnit(gasRangeUnit) ?: rangeIsKm
        } else {
            uiState.gasRangeIsKm
        }

        val rangeInMiles = rangeVal?.let { convertDistance(it, sourceIsKm = rangeIsKm, targetIsKm = false) }
        val gasRangeInMiles = gasRangeVal?.let { convertDistance(it, sourceIsKm = gasRangeIsKm, targetIsKm = false) }

        authService.sessionManager.cachedBatteryPercentage = battery ?: -1
        authService.sessionManager.cachedRange = rangeInMiles ?: -1
        if (gasRangeInMiles != null) {
            authService.sessionManager.cachedGasRange = gasRangeInMiles
        }
        if (parsedInsideTemp != null) {
            authService.sessionManager.cachedInsideTemp = parsedInsideTemp
            authService.sessionManager.cachedInsideTempIsCelsius = insideTempIsCelsius
        }
        if (parsedOutsideTemp != null) {
            authService.sessionManager.cachedOutsideTemp = parsedOutsideTemp
            authService.sessionManager.cachedOutsideTempIsCelsius = outsideTempIsCelsius
        }
        authService.sessionManager.cachedChargeStatus = mainStatus
        authService.sessionManager.cachedIsPluggedIn = isPluggedIn
        authService.sessionManager.targetChargeLevel = targetLevel
        val voltageInt = voltage?.replace(Regex("[^0-9]"), "")?.toIntOrNull()
        authService.sessionManager.cachedVoltage = if (mainStatus == "Charging") {
            voltageInt ?: -1
        } else {
            -1
        }

        val formattedLastUpdated = if (isClarityVehicle) {
            val vehicleTimestampMs = extractVehicleTimestampMillis(data)
            formatVehicleTimestamp(vehicleTimestampMs ?: System.currentTimeMillis())
        } else {
            SimpleDateFormat("hh:mm:ss a", Locale.getDefault()).format(Date())
        }

        val updatedStatusText = if (isClarityVehicle) {
            if (isCachedData) "Cached Data" else "Live Data"
        } else {
            "Data Received"
        }

        uiState = uiState.copy(
            batteryPercentage = battery ?: uiState.batteryPercentage,
            range = rangeVal ?: uiState.range,
            gasRange = gasRangeVal ?: uiState.gasRange,
            rangeIsKm = rangeIsKm,
            gasRangeIsKm = gasRangeIsKm,
            chargeStatus = mainStatus,
            chargeVoltage = voltage,
            chargeCompletionTime = formatTime(chargeTime),
            isPluggedIn = isPluggedIn,
            targetChargeLevel = targetLevel,
            odometer = odometerVal,
            odometerIsKm = odometerIsKm,
            tirePressures = if (tireStatus != null) parseTires(tireStatus) else uiState.tirePressures,
            vehicleLocation = updatedLocation,
            climateStatus = updatedClimate,
            insideTemp = parsedInsideTemp ?: uiState.insideTemp,
            outsideTemp = parsedOutsideTemp ?: uiState.outsideTemp,
            insideTempIsCelsius = insideTempIsCelsius,
            outsideTempIsCelsius = outsideTempIsCelsius,
            lastUpdated = formattedLastUpdated,
            statusText = updatedStatusText,
            isShowingCachedData = if (isClarityVehicle) isCachedData else uiState.isShowingCachedData,
        )

        viewModelScope.launch {
            try {
                BatteryWidget().updateAll(context)
                ClimateWidget().updateAll(context)
            } catch (e: Exception) {
                Log.w(tag, "Failed to update home screen widgets", e)
            }
        }

        val vin = authService.selectedVin
        if ((vin != null) && (battery != null) && (rangeInMiles != null)) {
            wearableSyncManager.syncVehicleTelemetry(
                vin,
                battery,
                rangeInMiles,
                mainStatus,
                targetLevel,
                isPluggedIn,
                authService.sessionManager.useCelsius,
                authService.sessionManager.useKilometers
            )
        }
    }

    private fun formatTime(chargeTime: JSONObject?): String? {
        if (chargeTime == null) return null

        val day = chargeTime.optJSONObject("hvBatteryChargeCompleteDay")?.optString("value")
        val hourStr = chargeTime.optJSONObject("hvBatteryChargeCompleteHour")?.optString("value")
        val minuteStr = chargeTime.optJSONObject("hvBatteryChargeCompleteMinute")?.optString("value")

        if (day.isNullOrEmpty() || hourStr.isNullOrEmpty() || minuteStr.isNullOrEmpty()) {
            return null
        }

        val hour = hourStr.toIntOrNull()
        val minute = minuteStr.toIntOrNull()

        if (hour == null || minute == null) return null

        val calendar = Calendar.getInstance()
        val currentDay = calendar[Calendar.DAY_OF_WEEK]

        val dayOfWeekMap = mapOf(
            "Sunday" to 1, "Monday" to 2, "Tuesday" to 3, "Wednesday" to 4,
            "Thursday" to 5, "Friday" to 6, "Saturday" to 7
        )

        val targetDay = dayOfWeekMap[day] ?: return null
        val daysToAdd = (targetDay - currentDay + 7) % 7

        calendar.add(Calendar.DAY_OF_YEAR, daysToAdd)
        calendar[Calendar.HOUR_OF_DAY] = hour
        calendar[Calendar.MINUTE] = minute
        calendar[Calendar.SECOND] = 0

        // If the calculated time is in the past (and it's the same day), assume it's for the next week
        if (daysToAdd == 0 && calendar.timeInMillis < System.currentTimeMillis()) {
            calendar.add(Calendar.DAY_OF_YEAR, 7)
        }

        val dateFormat = SimpleDateFormat("EEE, h:mm a", Locale.getDefault())
        return dateFormat.format(calendar.time)
    }

    companion object {
        private const val KM_PER_MILE = 1.609344
        const val CLARITY_REFRESH_COOLDOWN_MS = 5 * 60 * 1000L
        private const val MIN_VALID_EPOCH_MS = 946_684_800_000L // 2000-01-01T00:00:00Z

        private val TIMESTAMP_KEYS = listOf(
            "timeStamp",
            "timestamp",
            "infoTime",
            "dataTime",
            "updateTime",
            "dateTime",
            "lastUpdated",
            "lastUpdatedTime",
            "acquisitionDatetime",
            "collectedTimestamp",
            "collectedTimeStamp",
            "serverTime",
        )

        fun calculateCooldownRemainingMs(
            lastForcedRefreshMs: Long,
            nowMs: Long = System.currentTimeMillis(),
            cooldownMs: Long = CLARITY_REFRESH_COOLDOWN_MS,
        ): Long {
            if (lastForcedRefreshMs <= 0L) return 0L
            val elapsed = nowMs - lastForcedRefreshMs
            return if (elapsed < 0L) 0L else (cooldownMs - elapsed).coerceAtLeast(0L)
        }

        fun shouldAllowLiveClarityRefresh(
            hasCachedData: Boolean,
            lastForcedRefreshMs: Long,
            nowMs: Long = System.currentTimeMillis(),
            cooldownMs: Long = CLARITY_REFRESH_COOLDOWN_MS,
        ): Boolean {
            if (!hasCachedData) return true
            return calculateCooldownRemainingMs(lastForcedRefreshMs, nowMs, cooldownMs) == 0L
        }

        fun formatCooldownRemaining(remainingSeconds: Int): String {
            val clamped = remainingSeconds.coerceAtLeast(0)
            val minutes = clamped / 60
            val seconds = clamped % 60
            return when {
                minutes > 0 && seconds > 0 -> "${minutes}m ${seconds}s"
                minutes > 0 -> "${minutes}m"
                else -> "${seconds}s"
            }
        }

        /**
         * Extracts the vehicle/server telemetry timestamp (in epoch milliseconds) from a
         * HondaLink / Clarity dashboard JSON response, checking nested vehicleInfo, evStatus,
         * responseBody, and top-level fields.
         */
        fun extractVehicleTimestampMillis(data: JSONObject): Long? {
            val reported = data.optJSONObject("state")?.optJSONObject("reported") ?: data
            val rb = reported.optJSONObject("responseBody")
            val evStatus = rb?.optJSONObject("evStatus")
            val vehicleInfo = evStatus?.optJSONObject("vehicleInfo")

            val containers = listOfNotNull(vehicleInfo, evStatus, rb, reported, data)
            for (container in containers) {
                for (key in TIMESTAMP_KEYS) {
                    if (!container.has(key) || container.isNull(key)) continue
                    val rawValue = container.opt(key)
                    val parsed = when (rawValue) {
                        is JSONObject -> {
                            val isValid = rawValue.optBoolean("valid", true)
                            if (isValid) {
                                parseTimestampValue(rawValue.opt("value"))
                            } else {
                                null
                            }
                        }
                        else -> parseTimestampValue(rawValue)
                    }
                    if (parsed != null) return parsed
                }
            }
            return null
        }

        private fun parseTimestampValue(value: Any?): Long? {
            return when (value) {
                is Number -> normalizeEpochNumber(value.toLong())
                is String -> parseTimestampMillis(value)
                else -> null
            }
        }

        private fun normalizeEpochNumber(num: Long): Long? {
            return when {
                num >= 1_000_000_000_000L -> num.takeIf { it >= MIN_VALID_EPOCH_MS }
                num >= 1_000_000_000L -> (num * 1000L).takeIf { it >= MIN_VALID_EPOCH_MS }
                else -> null
            }
        }

        fun parseTimestampMillis(raw: String): Long? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            // Pure numeric string: either compact yyyyMMddHHmmss or epoch seconds/millis
            if (trimmed.all { it.isDigit() }) {
                if (trimmed.length == 14 && (trimmed.startsWith("19") || trimmed.startsWith("20"))) {
                    parseWithPattern(trimmed, "yyyyMMddHHmmss", TimeZone.getDefault())?.let { return it }
                }
                trimmed.toLongOrNull()?.let { normalizeEpochNumber(it) }?.let { return it }
            }

            val tzPatterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
                "yyyy-MM-dd'T'HH:mm:ssZ",
            )
            for (pattern in tzPatterns) {
                parseWithPattern(trimmed, pattern, TimeZone.getTimeZone("UTC"))?.let { return it }
            }

            val localPatterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSS",
                "yyyy-MM-dd'T'HH:mm:ss",
                "yyyy-MM-dd HH:mm:ss",
                "yyyy/MM/dd HH:mm:ss",
            )
            for (pattern in localPatterns) {
                parseWithPattern(trimmed, pattern, TimeZone.getDefault())?.let { return it }
            }

            return null
        }

        private fun parseWithPattern(input: String, pattern: String, timeZone: TimeZone): Long? {
            return try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    this.timeZone = timeZone
                }
                val parsed = sdf.parse(input) ?: return null
                parsed.time.takeIf { it >= MIN_VALID_EPOCH_MS }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Formats a telemetry timestamp using locale-aware date/time formatting:
         * short time when on the same calendar day as [nowMs], or short date + time
         * when from a different day.
         */
        fun formatVehicleTimestamp(
            epochMs: Long,
            nowMs: Long = System.currentTimeMillis(),
            locale: Locale = Locale.getDefault(),
            timeZone: TimeZone = TimeZone.getDefault(),
        ): String {
            val targetCal = Calendar.getInstance(timeZone, locale).apply { timeInMillis = epochMs }
            val nowCal = Calendar.getInstance(timeZone, locale).apply { timeInMillis = nowMs }
            val isSameDay = targetCal[Calendar.ERA] == nowCal[Calendar.ERA] &&
                targetCal[Calendar.YEAR] == nowCal[Calendar.YEAR] &&
                targetCal[Calendar.DAY_OF_YEAR] == nowCal[Calendar.DAY_OF_YEAR]

            val formatter = if (isSameDay) {
                DateFormat.getTimeInstance(DateFormat.SHORT, locale)
            } else {
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
            }
            formatter.timeZone = timeZone
            return formatter.format(Date(epochMs))
        }

        /**
         * Determines whether a HondaLink unit string represents kilometers (`true`),
         * miles (`false`), or is unknown/unspecified (`null`).
         */
        fun isKilometersUnit(unit: String?): Boolean? {
            val normalized = unit?.trim()?.lowercase(Locale.US) ?: return null
            return when {
                normalized.startsWith("km") || normalized.startsWith("kilo") -> true
                normalized.startsWith("mi") -> false
                else -> null
            }
        }

        /**
         * Converts a distance [value] from [sourceIsKm] to [targetIsKm] without
         * double-converting when the source and target units already match.
         */
        fun convertDistance(value: Int, sourceIsKm: Boolean, targetIsKm: Boolean): Int {
            return when {
                sourceIsKm == targetIsKm -> value
                targetIsKm -> (value * KM_PER_MILE).roundToInt()
                else -> (value / KM_PER_MILE).roundToInt()
            }
        }

        /**
         * Determines whether a HondaLink temperature unit string represents Celsius (`true`),
         * Fahrenheit (`false`), or is unknown/unspecified (`null`).
         */
        fun isCelsiusUnit(unit: String?): Boolean? {
            val normalized = unit?.trim()?.lowercase(Locale.US) ?: return null
            return when {
                normalized.startsWith("c") -> true
                normalized.startsWith("f") -> false
                else -> null
            }
        }

        /**
         * Converts a temperature [value] from [sourceIsCelsius] to [targetIsCelsius] without
         * double-converting when the source and target units already match.
         */
        fun convertTemperature(value: Int, sourceIsCelsius: Boolean, targetIsCelsius: Boolean): Int {
            return when {
                sourceIsCelsius == targetIsCelsius -> value
                targetIsCelsius -> ((value - 32) * 5.0 / 9.0).roundToInt()
                else -> ((value * 9.0 / 5.0) + 32.0).roundToInt()
            }
        }

        fun formatChargeStatus(
            chargeStatus: String?,
            plugStatus: String?,
            chargeMode: String?,
            batteryPercentage: Int? = null,
            cachedVoltage: Int? = null
        ): Pair<String, String?> {
            val status = chargeStatus?.lowercase()
            val pStatus = plugStatus?.lowercase()

            val isPluggedIn = (pStatus == "plugged") ||
                (pStatus == "1") || (pStatus == "2") || (pStatus == "3") ||
                (status == "charging") || (status == "1")

            if (!isPluggedIn) {
                return "Unplugged" to null
            }

            val mainStatus = when {
                status == "charging" || status == "1" -> "Charging"
                status == "complete" || status == "2" || (batteryPercentage != null && batteryPercentage >= 100) -> "Complete"
                else -> "Plugged In"
            }

            if (mainStatus != "Charging") {
                return mainStatus to null
            }

            val chargeModeInt = chargeMode?.toIntOrNull()
            val voltage = when {
                // HondaLink / Clarity telematics chargeMode:
                // In HondaLink app: 0 = "120 V", 1 = "240 V", 2 = "Rapid"
                chargeModeInt == 0 -> "120V"
                chargeModeInt == 1 -> "240V"
                chargeModeInt == 2 -> "Rapid"
                // Direct voltage numeric levels (e.g. 120, 208, 240, 400, etc.)
                chargeModeInt != null && chargeModeInt >= 100 -> "${chargeModeInt}V"
                chargeMode?.contains("120") == true -> "120V"
                chargeMode?.contains("240") == true -> "240V"
                chargeMode?.contains("rapid", ignoreCase = true) == true -> "Rapid"
                cachedVoltage != null && cachedVoltage > 0 -> "${cachedVoltage}V"
                else -> null
            }

            return mainStatus to voltage
        }
    }

    private fun parseTires(tireStatus: JSONObject?): Map<String, Double?> {
        val tires = mutableMapOf<String, Double?>()
        val positions = listOf("frontLeft", "frontRight", "rearLeft", "rearRight")
        positions.forEach { pos ->
            tires[pos] = tireStatus?.optJSONObject(pos)?.optJSONObject("pressureData")?.optDouble("value")
        }
        return tires
    }

    private fun syncClarityCooldownTicker() {
        cooldownTickerJob?.cancel()
        val vin = authService.selectedVin ?: run {
            uiState = uiState.copy(refreshCooldownRemainingSeconds = 0)
            return
        }
        val vehicle = vehicleService.resolveVehicle(vin)
        if (!vehicle.isClarityPhev) {
            uiState = uiState.copy(
                isShowingCachedData = false,
                refreshCooldownRemainingSeconds = 0,
            )
            return
        }

        val lastForcedMs = authService.sessionManager.getLastForcedRefreshTimestampMs(vin)
        val initialRemainingMs = calculateCooldownRemainingMs(lastForcedMs)
        if (initialRemainingMs <= 0L) {
            uiState = uiState.copy(refreshCooldownRemainingSeconds = 0)
            return
        }

        cooldownTickerJob = viewModelScope.launch {
            while (isActive) {
                val remainingMs = calculateCooldownRemainingMs(
                    authService.sessionManager.getLastForcedRefreshTimestampMs(vin),
                )
                val remainingSec = ceil(remainingMs / 1000.0).toInt().coerceAtLeast(0)
                uiState = uiState.copy(refreshCooldownRemainingSeconds = remainingSec)
                if (remainingSec <= 0) break
                delay(1.seconds)
            }
        }
    }

    fun refreshData(isUserInitiated: Boolean = false): Job {
        if (!isUserInitiated && !isInForeground) {
            Log.d(tag, "Skipping background auto-refresh while app is not in foreground")
            return viewModelScope.launch {}
        }

        if (isUserInitiated && isRefreshing) {
            Log.d(tag, "Refresh already in progress; ignoring duplicate user-initiated refresh")
            return viewModelScope.launch {}
        }

        if (!isUserInitiated && authService.isSilentAuthPaused()) {
            Log.w(tag, "Skipping background auto-refresh because silent sign-in is paused")
            return viewModelScope.launch {}
        }

        val vin = authService.selectedVin
        if (vin == null) {
            if (isUserInitiated) {
                initializeDashboard()
            }
            return viewModelScope.launch {}
        }
        val vehicle = vehicleService.resolveVehicle(vin)
        val isClarity = vehicle.isClarityPhev

        if (!uiState.isEv) return viewModelScope.launch {}

        var forceRefresh = false
        var hitCooldownOnUserRefresh = false

        if (isUserInitiated && isClarity) {
            val hasCachedData = uiState.batteryPercentage != null || uiState.range != null
            val lastForcedMs = authService.sessionManager.getLastForcedRefreshTimestampMs(vehicle.vin)
            if (shouldAllowLiveClarityRefresh(hasCachedData = hasCachedData, lastForcedRefreshMs = lastForcedMs)) {
                forceRefresh = true
            } else {
                hitCooldownOnUserRefresh = true
                val remainingMs = calculateCooldownRemainingMs(lastForcedMs)
                val remainingSec = ceil(remainingMs / 1000.0).toInt().coerceAtLeast(1)
                val formatted = formatCooldownRemaining(remainingSec)
                Log.d(tag, "Clarity refresh within 5-min cooldown (${remainingSec}s left); showing cached data")
                uiState = uiState.copy(
                    isShowingCachedData = true,
                    refreshCooldownRemainingSeconds = remainingSec,
                    cooldownMessage = "Showing cached data. Live refresh available in $formatted to save your car's battery.",
                    cooldownMessageEventId = System.currentTimeMillis(),
                )
                syncClarityCooldownTicker()
            }
        }

        return viewModelScope.launch {
            activeRefreshCount++
            isRefreshing = true
            try {
                Log.d(tag, "Refreshing data and checking connection for VIN: ${vehicle.vin} (${vehicle.modelCode}), forceRefresh=$forceRefresh")

                var dashboardFailed = false
                if (uiState.isEv) {
                    // Reconnect if status or banner indicates an error or disconnect (only for Ultium MQTT vehicles)
                    if (vehicle.isUltiumEv && (uiState.bannerError != null || mqttClient?.isConnected() != true || uiState.statusText.contains("Error", ignoreCase = true) || uiState.statusText.contains("lost", ignoreCase = true))) {
                        connectMqtt(allowTransientRetry = !isUserInitiated)
                    }

                    updateStatus(
                        when {
                            forceRefresh -> "Refreshing from vehicle..."
                            hitCooldownOnUserRefresh -> "Showing cached data"
                            else -> "Requesting update..."
                        },
                    )
                    var result = vehicleService.requestDashboardRefresh(vehicle, forceRefresh = forceRefresh)
                    // For automatic / resume refreshes, silently retry once on transient network glitches
                    // (e.g. Android still restoring network/DNS right after bringing the app to foreground).
                    if (!isUserInitiated && result.isFailure) {
                        val firstError = ServerErrorParser.fromThrowable(
                            throwable = result.exceptionOrNull()!!,
                            actionTitle = "Refresh Failed",
                            fallbackMessage = "Could not refresh your vehicle status from Honda's servers.",
                        )
                        if (firstError.isTransientNetworkError) {
                            if (!isInForeground) {
                                Log.d(tag, "Ignoring transient refresh failure after moving to background")
                                return@launch
                            }
                            Log.d(tag, "Auto-refresh hit transient network error; retrying once in 2.5s")
                            delay(2500.milliseconds)
                            if (!isInForeground) {
                                return@launch
                            }
                            result = vehicleService.requestDashboardRefresh(vehicle, forceRefresh = false)
                        }
                    }

                    result.onSuccess { refreshResult ->
                        dismissBannerError()
                        if (isClarity) {
                            if (forceRefresh) {
                                authService.sessionManager.setLastForcedRefreshTimestampMs(
                                    vehicle.vin,
                                    System.currentTimeMillis(),
                                )
                                syncClarityCooldownTicker()
                            } else {
                                syncClarityCooldownTicker()
                            }
                            uiState = uiState.copy(
                                isShowingCachedData = refreshResult.isCached,
                                cooldownMessage = if (forceRefresh && refreshResult.isCached) {
                                    "Refresh request sent to your vehicle. Updated data will appear once the car responds."
                                } else {
                                    uiState.cooldownMessage
                                },
                                cooldownMessageEventId = if (forceRefresh && refreshResult.isCached) {
                                    System.currentTimeMillis()
                                } else {
                                    uiState.cooldownMessageEventId
                                },
                            )
                        }
                        refreshResult.directPayloadJson?.let { payloadJson ->
                            try {
                                updateDashboardUi(
                                    data = JSONObject(payloadJson),
                                    isClarityVehicle = isClarity,
                                    isCachedData = refreshResult.isCached,
                                )
                            } catch (e: Exception) {
                                Log.e(tag, "Failed to parse direct dashboard JSON", e)
                            }
                        } ?: run {
                            if (isClarity && forceRefresh) {
                                updateStatus("Live refresh sent")
                            }
                        }
                    }.onFailure {
                        dashboardFailed = true
                        Log.e(tag, "Dashboard request failed (userInitiated=$isUserInitiated)", it)
                        if (!isUserInitiated && !isInForeground) {
                            Log.d(tag, "Suppressing background refresh error while app is minimized")
                            return@launch
                        }
                        val appError = ServerErrorParser.fromThrowable(
                            throwable = it,
                            actionTitle = "Refresh Failed",
                            fallbackMessage = "Could not refresh your vehicle status from Honda's servers.",
                        )
                        val errorMsg = it.message ?: ""
                        if (errorMsg.contains("scope is invalid", ignoreCase = true) && vehicle.isUltiumEv) {
                            updateStatus("Not an EV. OnStar must be active.")
                            uiState = uiState.copy(isEv = false)
                            showBannerError(appError)
                            if (isUserInitiated) {
                                showDialogError(appError)
                            }
                        } else {
                            updateStatus("Refresh failed")
                            showBannerError(appError) { refreshData(isUserInitiated = true) }
                            if (isUserInitiated) {
                                showDialogError(appError) { refreshData(isUserInitiated = true) }
                            }
                        }
                    }
                } else {
                    updateStatus("Not an EV. OnStar must be active.")
                }

                if (!isUserInitiated && !isInForeground) {
                    return@launch
                }

                var climateResult = vehicleService.getClimateStatus(vehicle)
                if (!isUserInitiated && !dashboardFailed && climateResult.isFailure) {
                    val firstClimateError = ServerErrorParser.fromThrowable(
                        throwable = climateResult.exceptionOrNull()!!,
                        actionTitle = "Climate Status Error",
                    )
                    if (firstClimateError.isTransientNetworkError && isInForeground) {
                        delay(2500.milliseconds)
                        if (isInForeground) {
                            climateResult = vehicleService.getClimateStatus(vehicle)
                        }
                    }
                }

                climateResult.onSuccess {
                    val status = it.jsonObject["climateStatus"]?.jsonPrimitive?.content ?: "OFF"
                    Log.d(tag, "Climate status received: $status")
                    authService.sessionManager.cachedClimateStatus = status.uppercase()
                    val mappedVehicles = authService.vehicles.map { v ->
                        VehicleUiModel(
                            vin = v.vin,
                            modelYear = v.modelYear,
                            divisionName = v.divisionName,
                            modelCode = v.modelCode,
                            aliasName = v.aliasName,
                            asset34FrontPath = v.asset34FrontPath
                        )
                    }
                    Log.d(tag, "Mapped vehicles in refreshData: $mappedVehicles")
                    uiState = uiState.copy(
                        climateStatus = status.uppercase(),
                        vehicles = mappedVehicles
                    )
                    try {
                        ClimateWidget().updateAll(context)
                    } catch (e: Exception) {
                        Log.w(tag, "Failed to update ClimateWidget", e)
                    }
                }.onFailure {
                    Log.e(tag, "Climate status request failed", it)
                    if (!dashboardFailed && (isUserInitiated || isInForeground)) {
                        val appError = ServerErrorParser.fromThrowable(
                            throwable = it,
                            actionTitle = "Climate Status Error",
                            fallbackMessage = "Could not retrieve the current climate status from Honda's servers.",
                        )
                        showBannerError(appError) { refreshData(isUserInitiated = true) }
                        if (isUserInitiated) {
                            showDialogError(appError) { refreshData(isUserInitiated = true) }
                        }
                    }
                }
            } finally {
                activeRefreshCount = (activeRefreshCount - 1).coerceAtLeast(0)
                isRefreshing = activeRefreshCount > 0
            }
        }
    }

    private fun startAutoRefresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            while (isActive) {
                delay(60.seconds)
                if (isInForeground && !uiState.isCommandInProgress) {
                    Log.d(tag, "Auto-refreshing data")
                    refreshData(isUserInitiated = false)
                }
            }
        }
    }

    fun toggleCelsius(value: Boolean) {
        authService.sessionManager.useCelsius = value
        uiState = uiState.copy(useCelsius = value)
        viewModelScope.launch {
            try {
                ClimateWidget().updateAll(context)
            } catch (_: Exception) {}
        }
    }

    fun toggleKilometers(value: Boolean) {
        authService.sessionManager.useKilometers = value
        uiState = uiState.copy(useKilometers = value)
    }

    fun toggleKpa(value: Boolean) {
        authService.sessionManager.useKpa = value
        uiState = uiState.copy(useKpa = value)
    }

    private fun updateStatus(text: String) {
        uiState = uiState.copy(statusText = text)
    }

    fun onVehicleChange(vin: String) {
        if (vin == authService.selectedVin) return

        Log.i(tag, "Changing vehicle to VIN: $vin")
        mqttClient?.disconnect()
        cooldownTickerJob?.cancel()
        activeCommandJob?.cancel()

        // This was the missing link - update persistent storage!
        authService.updateSelectedVin(vin)
        authService.sessionManager.cachedInsideTemp = null
        authService.sessionManager.cachedOutsideTemp = null
        authService.sessionManager.cachedInsideTempIsCelsius = false
        authService.sessionManager.cachedOutsideTempIsCelsius = false

        val mappedVehicles = authService.vehicles.map {
            VehicleUiModel(
                vin = it.vin,
                modelYear = it.modelYear,
                divisionName = it.divisionName,
                modelCode = it.modelCode,
                aliasName = it.aliasName,
                asset34FrontPath = it.asset34FrontPath
            )
        }
        Log.d(tag, "Mapped vehicles in onVehicleChange: $mappedVehicles")

        val isEv = checkIfEv(authService.getVehicleName())
        pendingBannerRetry = null
        pendingDialogRetry = null
        uiState = uiState.copy(
            selectedVin = vin,
            vehicleName = authService.getVehicleName(),
            isEv = isEv,
            batteryPercentage = null,
            range = null,
            gasRange = null,
            insideTemp = null,
            outsideTemp = null,
            insideTempIsCelsius = false,
            outsideTempIsCelsius = false,
            bannerError = null,
            dialogError = null,
            hasDialogRetry = false,
            vehicleLocation = null,
            vehicleLocationError = null,
            statusText = if (isEv) "Switching vehicles..." else "Not an EV. OnStar must be active.",
            vehicles = mappedVehicles,
            scheduledChargeSummary = scheduledChargeManager.getScheduleSummary(vin),
            scheduledClimateSummary = scheduledClimateManager.getScheduleSummary(vin),
            isShowingCachedData = false,
            refreshCooldownRemainingSeconds = 0,
            cooldownMessage = null,
            activeCommand = null,
            feedbackMessage = null,
        )

        syncClarityCooldownTicker()
        if (isEv) {
            connectMqtt()
        }
    }

    fun refreshScheduleSummary() {
        val vin = authService.selectedVin ?: return
        uiState = uiState.copy(
            scheduledChargeSummary = scheduledChargeManager.getScheduleSummary(vin),
            scheduledClimateSummary = scheduledClimateManager.getScheduleSummary(vin),
        )
    }

    fun logout() {
        Log.i(tag, "User logged out from Dashboard")
        activeCommandJob?.cancel()
        uiState = uiState.copy(activeCommand = null)
        mqttClient?.disconnect()
        authService.logout()
    }

    private fun beginCommand(
        type: RemoteCommandType,
        label: String,
        maxPollAttempts: Int = 0,
    ): Long? {
        if (uiState.activeCommand != null) {
            Log.d(tag, "Ignoring $label because ${uiState.activeCommand?.label} is already in progress")
            return null
        }
        val id = ++nextCommandId
        uiState = uiState.copy(
            activeCommand = ActiveCommandState(
                id = id,
                type = type,
                label = label,
                stage = CommandStage.SENDING,
                pollAttempt = 0,
                maxPollAttempts = maxPollAttempts,
            ),
        )
        return id
    }

    private fun updateCommandStage(
        commandId: Long,
        stage: CommandStage,
        pollAttempt: Int = 0,
    ) {
        val current = uiState.activeCommand ?: return
        if (current.id != commandId) return
        uiState = uiState.copy(
            activeCommand = current.copy(
                stage = stage,
                pollAttempt = pollAttempt,
            ),
        )
    }

    private fun finishCommand(commandId: Long, feedbackMessage: String? = null) {
        val current = uiState.activeCommand
        val updatedActive = if (current?.id == commandId) null else current
        uiState = if (feedbackMessage != null) {
            uiState.copy(
                activeCommand = updatedActive,
                feedbackMessage = feedbackMessage,
                feedbackMessageEventId = System.currentTimeMillis(),
            )
        } else {
            uiState.copy(activeCommand = updatedActive)
        }
    }

    /**
     * Allows the user to stop waiting for vehicle confirmation polling once a command has already
     * been sent, immediately re-enabling dashboard command buttons.
     */
    fun cancelWaitingForCommand() {
        val current = uiState.activeCommand ?: return
        if (current.stage != CommandStage.WAITING_FOR_VEHICLE) return
        Log.i(tag, "User stopped waiting for ${current.label} confirmation")
        activeCommandJob?.cancel()
        finishCommand(
            commandId = current.id,
            feedbackMessage = "${current.label} was sent. Pull to refresh later to check status.",
        )
    }

    fun setTargetChargeLevel(level: Int) {
        val vin = authService.selectedVin ?: return
        if (!uiState.isEv) return
        val vehicle = vehicleService.resolveVehicle(vin)
        val commandId = beginCommand(
            type = RemoteCommandType.SET_CHARGE_LIMIT,
            label = "Update Charge Limit",
        ) ?: return

        activeCommandJob = viewModelScope.launch {
            try {
                Log.d(tag, "Setting target charge level to $level%")
                updateStatus("Updating charge limit...")
                val result = vehicleService.setTargetChargeLevel(vehicle, level)
                result.onSuccess {
                    updateStatus("Target charge level updated!")
                    refreshData().join()
                    finishCommand(commandId, feedbackMessage = "Target charge level updated to $level%.")
                }.onFailure {
                    Log.e(tag, "Failed to set target charge level", it)
                    val appError = ServerErrorParser.fromThrowable(
                        throwable = it,
                        actionTitle = "Update Charge Limit Failed",
                        fallbackMessage = "Unable to update your target charge level. Please try again.",
                    )
                    finishCommand(commandId)
                    updateStatus("Charge limit update failed")
                    showDialogError(appError) { setTargetChargeLevel(level) }
                }
            } finally {
                finishCommand(commandId)
            }
        }
    }

    fun setPin(pin: String?) {
        authService.sessionManager.pin = pin
        uiState = uiState.copy(savedPin = pin)
    }

    private suspend fun sendCommand(
        commandId: Long,
        name: String,
        action: suspend (String) -> Result<String?>,
        pin: String,
        onRetry: (() -> Unit)? = null,
    ): Result<String?> {
        Log.i(tag, "Sending command: $name")
        updateStatus("Sending $name command...")
        val result = action(pin)
        result.onSuccess {
            Log.i(tag, "Command $name sent successfully")
            updateStatus("$name command sent!")
        }.onFailure {
            Log.e(tag, "Command $name failed", it)
            val appError = ServerErrorParser.fromThrowable(
                throwable = it,
                actionTitle = "$name Failed",
                fallbackMessage = "Unable to complete the ${name.lowercase()} command. Please try again.",
            )
            finishCommand(commandId)
            updateStatus("$name failed")
            showDialogError(appError, onRetry = onRetry)
        }
        return result
    }

    fun requestVehicleLocation(pin: String) {
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        val maxAttempts = 12
        val commandId = beginCommand(
            type = RemoteCommandType.FIND_VEHICLE,
            label = "Find Vehicle",
            maxPollAttempts = maxAttempts,
        ) ?: return

        uiState = uiState.copy(vehicleLocationError = null)
        activeCommandJob = viewModelScope.launch {
            try {
                val result = sendCommand(
                    commandId = commandId,
                    name = "Vehicle Location",
                    action = { p -> vehicleService.requestVehicleLocation(vehicle, p) },
                    pin = pin,
                    onRetry = { requestVehicleLocation(pin) },
                )
                result.onSuccess {
                    pollForCarLocation(commandId = commandId, pin = pin, maxAttempts = maxAttempts)
                }.onFailure {
                    val appError = ServerErrorParser.fromThrowable(
                        throwable = it,
                        actionTitle = "Vehicle Location Failed",
                        fallbackMessage = "Unable to locate your vehicle right now. Please try again.",
                    )
                    uiState = uiState.copy(vehicleLocationError = appError)
                }
            } finally {
                finishCommand(commandId)
            }
        }
    }

    private suspend fun pollForCarLocation(commandId: Long, pin: String, maxAttempts: Int) {
        uiState = uiState.copy(vehicleLocationError = null)
        Log.d(tag, "Starting car location polling")
        for (i in 1..maxAttempts) {
            updateCommandStage(commandId, CommandStage.WAITING_FOR_VEHICLE, pollAttempt = i)
            updateStatus("Requesting location... (attempt $i)")

            if (uiState.vehicleLocation != null) {
                Log.i(tag, "Vehicle location found after $i polls")
                updateStatus("Vehicle location found.")
                finishCommand(commandId, feedbackMessage = "Vehicle location found.")
                return
            }
            delay(5.seconds)
            refreshData().join()
        }
        Log.w(tag, "Car location polling timed out")
        val timeoutError = AppError(
            title = "Vehicle Location Timed Out",
            message = "We did not receive a location response from your vehicle in time. Your vehicle may be parked in an area with poor cellular reception.",
            isRetryable = true,
        )
        finishCommand(commandId)
        updateStatus("Vehicle location timed out")
        uiState = uiState.copy(vehicleLocationError = timeoutError)
        showDialogError(timeoutError) { requestVehicleLocation(pin) }
    }

    private fun sendCarFinderCommand(
        type: RemoteCommandType,
        name: String,
        action: suspend (String) -> Result<String?>,
        pin: String,
        targetIsOff: Boolean = false,
        onRetry: (() -> Unit)? = null,
    ) {
        val maxAttempts = 12
        val commandId = beginCommand(
            type = type,
            label = name,
            maxPollAttempts = maxAttempts,
        ) ?: return

        activeCommandJob = viewModelScope.launch {
            try {
                val result = sendCommand(commandId, name, action, pin, onRetry = onRetry)
                result.onSuccess {
                    pollForCarFinderStatus(commandId = commandId, targetIsOff = targetIsOff, maxAttempts = maxAttempts)
                }.onFailure {
                    uiState = uiState.copy(isFlashing = false, isHonking = false)
                }
            } finally {
                finishCommand(commandId)
            }
        }
    }

    private suspend fun pollForCarFinderStatus(commandId: Long, targetIsOff: Boolean, maxAttempts: Int) {
        Log.d(tag, "Starting car finder polling for targetIsOff: $targetIsOff")
        for (i in 1..maxAttempts) {
            updateCommandStage(commandId, CommandStage.WAITING_FOR_VEHICLE, pollAttempt = i)
            updateStatus("Checking status... (attempt $i)")

            val conditionMet = if (targetIsOff) {
                !uiState.isFlashing && !uiState.isHonking
            } else {
                uiState.isFlashing || uiState.isHonking
            }

            if (conditionMet) {
                val message = if (targetIsOff) {
                    Log.i(tag, "Target status (OFF) reached after $i polls")
                    "Lights and Horn are off."
                } else {
                    Log.i(tag, "Target status (ON) reached after $i polls")
                    when {
                        uiState.isFlashing && uiState.isHonking -> "Lights and Horn are on."
                        uiState.isFlashing -> "Lights are turning on."
                        else -> "Horn is turning on."
                    }
                }
                updateStatus(message)
                finishCommand(commandId, feedbackMessage = message)
                return
            }
            delay(5.seconds)
            refreshData().join()
        }
        Log.w(tag, "Car finder polling timed out")
        finishCommand(commandId)
        updateStatus("Status check timed out")
        showDialogError(
            AppError(
                title = "Vehicle Response Timed Out",
                message = "We did not receive confirmation from your vehicle in time. The command may still complete shortly, or your vehicle may have weak cellular signal.",
                isRetryable = false,
            ),
        )
    }

    private fun sendCommandWithPolling(
        type: RemoteCommandType,
        name: String,
        action: suspend (String) -> Result<String?>,
        pin: String,
        targetStatus: String,
        onRetry: (() -> Unit)? = null,
    ) {
        val maxAttempts = 12
        val commandId = beginCommand(
            type = type,
            label = name,
            maxPollAttempts = maxAttempts,
        ) ?: return

        activeCommandJob = viewModelScope.launch {
            try {
                Log.i(tag, "Sending command: $name")
                updateStatus("Sending $name command...")
                val result = action(pin)
                result.onSuccess {
                    Log.i(tag, "Command $name sent successfully")
                    updateStatus("$name command sent!")

                    if (name == "Start Climate") {
                        val intent = Intent(context, com.spencehouse.logue.service.ClimateControlService::class.java)
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            context.startForegroundService(intent)
                        } else {
                            context.startService(intent)
                        }
                    }

                    pollForClimateStatus(
                        commandId = commandId,
                        label = name,
                        targetStatus = targetStatus,
                        maxAttempts = maxAttempts,
                    )
                }.onFailure {
                    Log.e(tag, "Command $name failed", it)
                    val appError = ServerErrorParser.fromThrowable(
                        throwable = it,
                        actionTitle = "$name Failed",
                        fallbackMessage = "Unable to complete the ${name.lowercase()} command. Please try again.",
                    )
                    finishCommand(commandId)
                    updateStatus("$name failed")
                    showDialogError(appError, onRetry = onRetry)
                }
            } finally {
                finishCommand(commandId)
            }
        }
    }

    fun startClimate(pin: String, temp: Int) {
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        sendCommandWithPolling(
            type = RemoteCommandType.START_CLIMATE,
            name = "Start Climate",
            action = { p -> vehicleService.startClimate(vehicle, p, temp) },
            pin = pin,
            targetStatus = "ON",
            onRetry = { startClimate(pin, temp) },
        )
    }

    fun stopClimate(pin: String) {
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        sendCommandWithPolling(
            type = RemoteCommandType.STOP_CLIMATE,
            name = "Stop Climate",
            action = { p -> vehicleService.stopClimate(vehicle, p) },
            pin = pin,
            targetStatus = "OFF",
            onRetry = { stopClimate(pin) },
        )
    }

    fun startCharging(pin: String = "") {
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        val maxAttempts = 12
        val commandId = beginCommand(
            type = RemoteCommandType.START_CHARGING,
            label = "Start Charging",
            maxPollAttempts = maxAttempts,
        ) ?: return

        activeCommandJob = viewModelScope.launch {
            try {
                Log.i(tag, "Sending command: Start Charging")
                updateStatus("Sending Start Charging command...")
                val result = vehicleService.startCharging(vehicle, pin)
                result.onSuccess {
                    Log.i(tag, "Start Charging command sent successfully")
                    updateStatus("Start Charging command sent!")
                    pollForChargeStatus(
                        commandId = commandId,
                        label = "Start Charging",
                        targetIsCharging = true,
                        maxAttempts = maxAttempts,
                    )
                }.onFailure {
                    Log.e(tag, "Start Charging failed", it)
                    val appError = ServerErrorParser.fromThrowable(
                        throwable = it,
                        actionTitle = "Start Charging Failed",
                        fallbackMessage = "Unable to start charging. Make sure your vehicle is plugged in and try again.",
                    )
                    finishCommand(commandId)
                    updateStatus("Start Charging failed")
                    showDialogError(appError) { startCharging(pin) }
                }
            } finally {
                finishCommand(commandId)
            }
        }
    }

    fun stopCharging(pin: String = "") {
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        val maxAttempts = 12
        val commandId = beginCommand(
            type = RemoteCommandType.STOP_CHARGING,
            label = "Stop Charging",
            maxPollAttempts = maxAttempts,
        ) ?: return

        activeCommandJob = viewModelScope.launch {
            try {
                Log.i(tag, "Sending command: Stop Charging")
                updateStatus("Sending Stop Charging command...")
                val result = vehicleService.stopCharging(vehicle, pin)
                result.onSuccess {
                    Log.i(tag, "Stop Charging command sent successfully")
                    updateStatus("Stop Charging command sent!")
                    pollForChargeStatus(
                        commandId = commandId,
                        label = "Stop Charging",
                        targetIsCharging = false,
                        maxAttempts = maxAttempts,
                    )
                }.onFailure {
                    Log.e(tag, "Stop Charging failed", it)
                    val appError = ServerErrorParser.fromThrowable(
                        throwable = it,
                        actionTitle = "Stop Charging Failed",
                        fallbackMessage = "Unable to stop charging. Please try again.",
                    )
                    finishCommand(commandId)
                    updateStatus("Stop Charging failed")
                    showDialogError(appError) { stopCharging(pin) }
                }
            } finally {
                finishCommand(commandId)
            }
        }
    }

    fun toggleFlashLights(pin: String) {
        if (uiState.isFlashing) {
            stopFlashAndHorn(pin, commandType = RemoteCommandType.STOP_LIGHTS)
        } else {
            flashLights(pin)
        }
    }

    fun toggleSoundHorn(pin: String) {
        if (uiState.isHonking) {
            stopFlashAndHorn(pin, commandType = RemoteCommandType.STOP_HORN)
        } else {
            soundHorn(pin)
        }
    }

    fun flashLights(pin: String) {
        if (uiState.isCommandInProgress) return
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        uiState = uiState.copy(isFlashing = true)
        sendCarFinderCommand(
            type = RemoteCommandType.FLASH_LIGHTS,
            name = "Flash Lights",
            action = { p -> vehicleService.requestLightHorn(vehicle, p, "lgt") },
            pin = pin,
            onRetry = { flashLights(pin) },
        )
    }

    fun soundHorn(pin: String) {
        if (uiState.isCommandInProgress) return
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        uiState = uiState.copy(isHonking = true)
        sendCarFinderCommand(
            type = RemoteCommandType.SOUND_HORN,
            name = "Sound Horn",
            action = { p -> vehicleService.requestLightHorn(vehicle, p, "hrn") },
            pin = pin,
            onRetry = { soundHorn(pin) },
        )
    }

    fun stopFlashAndHorn(pin: String, commandType: RemoteCommandType = RemoteCommandType.STOP_LIGHTS) {
        if (uiState.isCommandInProgress) return
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        uiState = uiState.copy(isFlashing = false, isHonking = false)
        sendCarFinderCommand(
            type = commandType,
            name = "Stop Flash and Horn",
            action = { p -> vehicleService.requestStopLightHorn(vehicle, p) },
            pin = pin,
            targetIsOff = true,
            onRetry = { stopFlashAndHorn(pin, commandType) },
        )
    }

    fun lockDoors(pin: String) {
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        val commandId = beginCommand(
            type = RemoteCommandType.LOCK_DOORS,
            label = "Lock Doors",
        ) ?: return

        activeCommandJob = viewModelScope.launch {
            try {
                val result = sendCommand(
                    commandId = commandId,
                    name = "Lock Doors",
                    action = { p -> vehicleService.requestDoorLock(vehicle, p, "alk") },
                    pin = pin,
                    onRetry = { lockDoors(pin) },
                )
                result.onSuccess {
                    finishCommand(commandId, feedbackMessage = "Lock Doors command sent!")
                }
            } finally {
                finishCommand(commandId)
            }
        }
    }

    fun unlockDoors(pin: String) {
        val vehicle = vehicleService.resolveVehicle(authService.selectedVin ?: return)
        val commandId = beginCommand(
            type = RemoteCommandType.UNLOCK_DOORS,
            label = "Unlock Doors",
        ) ?: return

        activeCommandJob = viewModelScope.launch {
            try {
                val result = sendCommand(
                    commandId = commandId,
                    name = "Unlock Doors",
                    action = { p -> vehicleService.requestDoorLock(vehicle, p, "dulk") },
                    pin = pin,
                    onRetry = { unlockDoors(pin) },
                )
                result.onSuccess {
                    finishCommand(commandId, feedbackMessage = "Unlock Doors command sent!")
                }
            } finally {
                finishCommand(commandId)
            }
        }
    }

    override fun onCleared() {
        Log.d(tag, "DashboardViewModel cleared, disconnecting MQTT")
        mqttClient?.disconnect()
        refreshJob?.cancel()
        resumeJob?.cancel()
        mqttRetryJob?.cancel()
        activeCommandJob?.cancel()
        cooldownTickerJob?.cancel()
        super.onCleared()
    }

    private suspend fun pollForChargeStatus(
        commandId: Long,
        label: String,
        targetIsCharging: Boolean,
        maxAttempts: Int,
    ) {
        Log.d(tag, "Starting charge polling for targetIsCharging: $targetIsCharging")
        for (i in 1..maxAttempts) {
            updateCommandStage(commandId, CommandStage.WAITING_FOR_VEHICLE, pollAttempt = i)
            delay(3.seconds)
            refreshData().join()
            val isCharging = uiState.chargeStatus.equals("Charging", ignoreCase = true)
            if (targetIsCharging == isCharging) {
                Log.i(tag, "Target charge status reached after $i polls")
                val msg = if (targetIsCharging) "Charging started." else "Charging stopped."
                updateStatus(msg)
                finishCommand(commandId, feedbackMessage = msg)
                return
            }
        }
        Log.w(tag, "Charge polling timed out")
        updateStatus("Charge status check timed out")
        finishCommand(
            commandId = commandId,
            feedbackMessage = "$label sent, but vehicle hasn't confirmed yet. Pull to refresh shortly.",
        )
    }

    private suspend fun pollForClimateStatus(
        commandId: Long,
        label: String,
        targetStatus: String,
        maxAttempts: Int,
    ) {
        Log.d(tag, "Starting climate polling for target status: $targetStatus")
        for (i in 1..maxAttempts) {
            updateCommandStage(commandId, CommandStage.WAITING_FOR_VEHICLE, pollAttempt = i)
            if (uiState.climateStatus == targetStatus) {
                Log.i(tag, "Target climate status reached after $i polls")
                val msg = "Climate is ${targetStatus.lowercase()}."
                updateStatus(msg)
                finishCommand(commandId, feedbackMessage = msg)
                return
            }
            delay(5.seconds)
            refreshData().join()
        }
        if (uiState.climateStatus == targetStatus) {
            val msg = "Climate is ${targetStatus.lowercase()}."
            updateStatus(msg)
            finishCommand(commandId, feedbackMessage = msg)
            return
        }
        Log.w(tag, "Climate polling timed out")
        updateStatus("Climate status check timed out")
        finishCommand(
            commandId = commandId,
            feedbackMessage = "$label sent, but vehicle hasn't confirmed yet. Pull to refresh shortly.",
        )
    }
}
