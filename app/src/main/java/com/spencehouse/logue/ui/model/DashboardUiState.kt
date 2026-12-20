package com.spencehouse.logue.ui.model

import com.spencehouse.logue.service.AppError

data class VehicleUiModel(
    val vin: String,
    val modelYear: String,
    val divisionName: String,
    val modelCode: String,
    val aliasName: String?,
    val asset34FrontPath: String?,
)

data class VehicleLocation(
    val latitude: Double,
    val longitude: Double,
    val timestamp: Long,
)

enum class RemoteCommandType {
    LOCK_DOORS,
    UNLOCK_DOORS,
    FLASH_LIGHTS,
    STOP_LIGHTS,
    SOUND_HORN,
    STOP_HORN,
    START_CLIMATE,
    STOP_CLIMATE,
    START_CHARGING,
    STOP_CHARGING,
    FIND_VEHICLE,
    SET_CHARGE_LIMIT,
}

enum class CommandStage {
    SENDING,
    WAITING_FOR_VEHICLE,
}

data class ActiveCommandState(
    val id: Long,
    val type: RemoteCommandType,
    val label: String,
    val stage: CommandStage = CommandStage.SENDING,
    val pollAttempt: Int = 0,
    val maxPollAttempts: Int = 0,
) {
    val buttonProgressLabel: String
        get() = when (stage) {
            CommandStage.SENDING -> when (type) {
                RemoteCommandType.LOCK_DOORS -> "Locking..."
                RemoteCommandType.UNLOCK_DOORS -> "Unlocking..."
                RemoteCommandType.FLASH_LIGHTS -> "Flashing..."
                RemoteCommandType.STOP_LIGHTS,
                RemoteCommandType.STOP_HORN -> "Stopping..."
                RemoteCommandType.SOUND_HORN -> "Honking..."
                RemoteCommandType.FIND_VEHICLE -> "SENDING REQUEST..."
                RemoteCommandType.SET_CHARGE_LIMIT -> "UPDATING..."
                RemoteCommandType.START_CLIMATE,
                RemoteCommandType.STOP_CLIMATE,
                RemoteCommandType.START_CHARGING,
                RemoteCommandType.STOP_CHARGING -> "SENDING COMMAND..."
            }
            CommandStage.WAITING_FOR_VEHICLE -> when (type) {
                RemoteCommandType.LOCK_DOORS -> "Locking..."
                RemoteCommandType.UNLOCK_DOORS -> "Unlocking..."
                RemoteCommandType.FLASH_LIGHTS -> "Flashing..."
                RemoteCommandType.STOP_LIGHTS,
                RemoteCommandType.STOP_HORN -> "Stopping..."
                RemoteCommandType.SOUND_HORN -> "Honking..."
                RemoteCommandType.START_CLIMATE -> "STARTING CLIMATE..."
                RemoteCommandType.STOP_CLIMATE -> "STOPPING CLIMATE..."
                RemoteCommandType.START_CHARGING -> "STARTING CHARGING..."
                RemoteCommandType.STOP_CHARGING -> "STOPPING CHARGING..."
                RemoteCommandType.FIND_VEHICLE -> "LOCATING VEHICLE..."
                RemoteCommandType.SET_CHARGE_LIMIT -> "UPDATING..."
            }
        }

    val bannerTitle: String
        get() = when (stage) {
            CommandStage.SENDING -> "Sending $label..."
            CommandStage.WAITING_FOR_VEHICLE -> "$label Sent"
        }

    val detailText: String
        get() = when (stage) {
            CommandStage.SENDING -> "Contacting HondaLink servers. Please wait..."
            CommandStage.WAITING_FOR_VEHICLE -> if (maxPollAttempts > 0 && pollAttempt > 0) {
                "Waiting for vehicle to confirm ($pollAttempt/$maxPollAttempts)..."
            } else {
                "Waiting for vehicle to confirm..."
            }
        }

    val inlineCardText: String
        get() = when (stage) {
            CommandStage.SENDING -> "Sending command to HondaLink..."
            CommandStage.WAITING_FOR_VEHICLE -> if (maxPollAttempts > 0 && pollAttempt > 0) {
                "Command sent · Waiting for vehicle ($pollAttempt/$maxPollAttempts)..."
            } else {
                "Command sent · Waiting for vehicle to confirm..."
            }
        }
}

data class DashboardUiState(
    val vehicleName: String = "",
    val vehicles: List<VehicleUiModel> = emptyList(),
    val selectedVin: String? = null,
    val isEv: Boolean = true,
    val batteryPercentage: Int? = null,
    val range: Int? = null,
    val gasRange: Int? = null,
    val rangeIsKm: Boolean = false,
    val gasRangeIsKm: Boolean = false,
    val chargeStatus: String = "--",
    val chargeVoltage: String? = null,
    val chargeCompletionTime: String? = null,
    val odometer: Int? = null,
    val odometerIsKm: Boolean = false,
    val tirePressures: Map<String, Double?> = emptyMap(),
    val climateStatus: String = "OFF",
    val insideTemp: Int? = null,
    val outsideTemp: Int? = null,
    val insideTempIsCelsius: Boolean = false,
    val outsideTempIsCelsius: Boolean = false,
    val statusText: String = "Connecting...",
    val lastUpdated: String = "Never",
    val useCelsius: Boolean = false,
    val useKilometers: Boolean = false,
    val useKpa: Boolean = false,
    val isPluggedIn: Boolean = false,
    val targetChargeLevel: Int = 80,
    val isLoading: Boolean = false,
    val bannerError: AppError? = null,
    val dialogError: AppError? = null,
    val hasDialogRetry: Boolean = false,
    val savedPin: String? = null,
    val isFlashing: Boolean = false,
    val isHonking: Boolean = false,
    val vehicleLocation: VehicleLocation? = null,
    val vehicleLocationError: AppError? = null,
    val scheduledChargeSummary: String? = null,
    val scheduledClimateSummary: String? = null,
    val isShowingCachedData: Boolean = false,
    val refreshCooldownRemainingSeconds: Int = 0,
    val cooldownMessageEventId: Long = 0L,
    val cooldownMessage: String? = null,
    val activeCommand: ActiveCommandState? = null,
    val feedbackMessageEventId: Long = 0L,
    val feedbackMessage: String? = null,
) {
    val isCommandInProgress: Boolean
        get() = activeCommand != null
}
