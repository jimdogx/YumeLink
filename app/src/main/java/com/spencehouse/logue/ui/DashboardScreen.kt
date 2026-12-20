package com.spencehouse.logue.ui

import android.annotation.SuppressLint
import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.MarkerState
import com.google.maps.android.compose.rememberCameraPositionState
import com.spencehouse.logue.BuildConfig
import com.spencehouse.logue.R
import com.spencehouse.logue.di.ImageLoaderEntryPoint
import com.spencehouse.logue.service.AppError
import com.spencehouse.logue.ui.components.ProminentErrorCard
import com.spencehouse.logue.ui.components.ProminentErrorDialog
import com.spencehouse.logue.ui.model.ActiveCommandState
import com.spencehouse.logue.ui.model.CommandStage
import com.spencehouse.logue.ui.model.DashboardViewModel
import com.spencehouse.logue.ui.model.RemoteCommandType
import com.spencehouse.logue.ui.model.VehicleLocation
import dagger.hilt.android.EntryPointAccessors
import kotlin.math.cos
import kotlin.math.sin

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    onLogout: () -> Unit,
    onNavigateToScheduleCharging: () -> Unit = {},
    onNavigateToScheduleClimate: () -> Unit = {},
    viewModel: DashboardViewModel = hiltViewModel()
) {
    val uiState = viewModel.uiState
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onForeground()
                Lifecycle.Event.ON_RESUME -> viewModel.refreshScheduleSummary()
                Lifecycle.Event.ON_STOP -> viewModel.onBackground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    val selectedVehicle = uiState.vehicles.find { it.vin == uiState.selectedVin }
    val isClarityPhev = selectedVehicle?.modelCode?.uppercase()?.contains("CLARITY") == true ||
        selectedVehicle?.modelCode?.uppercase()?.contains("PHEV") == true ||
        uiState.vehicleName.uppercase().contains("CLARITY")
    var showPinDialog by remember { mutableStateOf<Pair<String, (String) -> Unit>?>(null) }
    var showChargeDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showLogoutConfirmDialog by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val imageLoader = EntryPointAccessors.fromApplication(context, ImageLoaderEntryPoint::class.java).imageLoader()

    LaunchedEffect(uiState.cooldownMessageEventId) {
        val message = uiState.cooldownMessage
        if (uiState.cooldownMessageEventId > 0L && !message.isNullOrEmpty()) {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Short,
            )
        }
    }

    LaunchedEffect(uiState.feedbackMessageEventId) {
        val message = uiState.feedbackMessage
        if (uiState.feedbackMessageEventId > 0L && !message.isNullOrEmpty()) {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Short,
            )
        }
    }

    val areCommandButtonsDisabled = uiState.isCommandInProgress || viewModel.isRefreshing

    val executeOrShowPin = { actionName: String, onConfirm: (String) -> Unit ->
        if (!areCommandButtonsDisabled) {
            if (isClarityPhev) {
                onConfirm(uiState.savedPin ?: "")
            } else if (uiState.savedPin?.isNotEmpty() == true) {
                onConfirm(uiState.savedPin)
            } else {
                showPinDialog = actionName to onConfirm
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Column(modifier = Modifier.statusBarsPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable { expanded = true }
                        ) {
                            Log.d("DashboardScreen", "Selected vehicle image URL: ${selectedVehicle?.asset34FrontPath}")
                            if (selectedVehicle?.asset34FrontPath != null) {
                                AsyncImage(
                                    model = ImageRequest.Builder(LocalContext.current)
                                        .data(selectedVehicle.asset34FrontPath)
                                        .error(R.drawable.ic_launcher_foreground)
                                        .listener(onError = { _, result ->
                                            Log.e("DashboardScreen", "Coil error: ${result.throwable}")
                                        })
                                        .build(),
                                    contentDescription = "Vehicle Image",
                                    imageLoader = imageLoader,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape),
                                    contentScale = ContentScale.Crop
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                            }
                            Text(
                                text = uiState.vehicleName,
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Icon(
                                Icons.Default.ArrowDropDown,
                                contentDescription = "Select Vehicle",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }

                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                        ) {
                            uiState.vehicles.forEach { vehicle ->
                                DropdownMenuItem(
                                    text = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (vehicle.asset34FrontPath != null) {
                                                AsyncImage(
                                                    model = ImageRequest.Builder(LocalContext.current)
                                                        .data(vehicle.asset34FrontPath)
                                                        .build(),
                                                    contentDescription = "Vehicle Image",
                                                    imageLoader = imageLoader,
                                                    modifier = Modifier
                                                        .size(40.dp)
                                                        .clip(CircleShape),
                                                    contentScale = ContentScale.Crop,
                                                    placeholder = painterResource(id = R.drawable.ic_launcher_foreground),
                                                    onError = { error ->
                                                        Log.e("DashboardScreen", "Coil error: ${error.result.throwable}")
                                                    }
                                                )
                                                Spacer(modifier = Modifier.width(12.dp))
                                            }
                                            Text(
                                                vehicle.aliasName ?: "${vehicle.modelYear} ${vehicle.divisionName} ${vehicle.modelCode}",
                                                color = if (vehicle.vin == uiState.selectedVin) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    },
                                    onClick = {
                                        viewModel.onVehicleChange(vehicle.vin)
                                        expanded = false
                                    }
                                 )
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val isInClarityCooldown = isClarityPhev && uiState.refreshCooldownRemainingSeconds > 0
                        IconButton(
                            onClick = { viewModel.refreshData(isUserInitiated = true) },
                            enabled = !areCommandButtonsDisabled
                        ) {
                            if (viewModel.isRefreshing && !uiState.isCommandInProgress) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = if (isInClarityCooldown) "Refresh (cooldown active)" else "Refresh",
                                    tint = if (areCommandButtonsDisabled || isInClarityCooldown) {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }
                        }
                        IconButton(onClick = { showSettingsDialog = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "Settings", tint = MaterialTheme.colorScheme.onSurface)
                        }
                        IconButton(onClick = { showLogoutConfirmDialog = true }) {
                            Icon(Icons.AutoMirrored.Filled.ExitToApp, contentDescription = "Sign Out", tint = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            AnimatedVisibility(
                visible = uiState.bannerError != null,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                uiState.bannerError?.let { error ->
                    ProminentErrorCard(
                        error = error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        onRetry = if (error.isRetryable) ({ viewModel.retryBannerError() }) else null,
                        onDismiss = { viewModel.dismissBannerError() },
                    )
                }
            }

            AnimatedVisibility(
                visible = uiState.activeCommand != null,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                uiState.activeCommand?.let { activeCommand ->
                    CommandStatusBanner(
                        activeCommand = activeCommand,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        onCancelWaiting = { viewModel.cancelWaitingForCommand() },
                    )
                }
            }

            PullToRefreshBox(
                isRefreshing = viewModel.isRefreshing && !uiState.isCommandInProgress,
                onRefresh = {
                    if (!uiState.isCommandInProgress) {
                        viewModel.refreshData(isUserInitiated = true)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
            if (!uiState.isEv) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        Icon(
                            Icons.Default.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Selected vehicle is not an EV",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Please select an electric vehicle to view detailed dashboard information.",
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Note: OnStar must also be activated for vehicle integration.",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(24.dp))
                        OutlinedButton(
                            onClick = { showLogoutConfirmDialog = true },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.ExitToApp,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Sign Out")
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Status Row
                    item {
                        if (isClarityPhev) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        uiState.statusText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        "Last Updated: ${uiState.lastUpdated}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                if (uiState.isShowingCachedData || uiState.refreshCooldownRemainingSeconds > 0) {
                                    val cooldownActive = uiState.refreshCooldownRemainingSeconds > 0
                                    val noticeText = when {
                                        cooldownActive && uiState.isShowingCachedData -> {
                                            val remaining = DashboardViewModel.formatCooldownRemaining(uiState.refreshCooldownRemainingSeconds)
                                            "Showing cached data · Live refresh in $remaining (saves car battery)"
                                        }
                                        cooldownActive -> {
                                            val remaining = DashboardViewModel.formatCooldownRemaining(uiState.refreshCooldownRemainingSeconds)
                                            "Live refresh available again in $remaining (saves car battery)"
                                        }
                                        else -> "Showing cached data · Pull or tap refresh for live update"
                                    }
                                    Surface(
                                        shape = MaterialTheme.shapes.medium,
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.Center
                                        ) {
                                            Icon(
                                                imageVector = if (cooldownActive) Icons.Default.BatterySaver else Icons.Default.Info,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = noticeText,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                textAlign = TextAlign.Center
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    uiState.statusText,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    "Last Updated: ${uiState.lastUpdated}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // Vehicle Status Section
                    item {
                        VehicleStatusCard(
                            percentage = uiState.batteryPercentage ?: 0,
                            range = uiState.range ?: 0,
                            gasRange = uiState.gasRange,
                            rangeIsKm = uiState.rangeIsKm,
                            gasRangeIsKm = uiState.gasRangeIsKm,
                            odometer = uiState.odometer ?: 0,
                            odometerIsKm = uiState.odometerIsKm,
                            targetLimit = uiState.targetChargeLevel,
                            useKilometers = uiState.useKilometers,
                            chargeStatus = uiState.chargeStatus,
                            chargeVoltage = uiState.chargeVoltage,
                            chargeCompletionTime = uiState.chargeCompletionTime,
                            isPluggedIn = uiState.isPluggedIn,
                            showTargetLimit = !isClarityPhev,
                            isBusy = areCommandButtonsDisabled,
                            onSettingsClick = { showChargeDialog = true }
                        )
                    }

                    // Remote Commands (Not supported on Clarity PHEV hardware)
                    if (!isClarityPhev) {
                        item {
                            RemoteCommands(
                                isFlashing = uiState.isFlashing,
                                isHonking = uiState.isHonking,
                                isBusy = areCommandButtonsDisabled,
                                activeCommand = uiState.activeCommand,
                                onLock = { executeOrShowPin("Lock Doors") { pin -> viewModel.lockDoors(pin) } },
                                onUnlock = { executeOrShowPin("Unlock Doors") { pin -> viewModel.unlockDoors(pin) } },
                                onLights = {
                                    val action = if (uiState.isFlashing) "Stop Lights" else "Flash Lights"
                                    executeOrShowPin(action) { pin -> viewModel.toggleFlashLights(pin) }
                                },
                                onHorn = {
                                    val action = if (uiState.isHonking) "Stop Horn" else "Sound Horn"
                                    executeOrShowPin(action) { pin -> viewModel.toggleSoundHorn(pin) }
                                }
                            )
                        }
                    }

                    // Climate Section
                    item {
                        ClimateControl(
                            status = uiState.climateStatus,
                            useCelsius = uiState.useCelsius,
                            insideTemp = uiState.insideTemp,
                            outsideTemp = uiState.outsideTemp,
                            insideTempIsCelsius = uiState.insideTempIsCelsius,
                            outsideTempIsCelsius = uiState.outsideTempIsCelsius,
                            showTemperaturePicker = !isClarityPhev,
                            scheduleSummary = uiState.scheduledClimateSummary,
                            isBusy = areCommandButtonsDisabled,
                            activeCommand = uiState.activeCommand,
                            onStart = { temp ->
                                executeOrShowPin("Start Climate") { pin -> viewModel.startClimate(pin, temp) }
                            },
                            onStop = {
                                executeOrShowPin("Stop Climate") { pin -> viewModel.stopClimate(pin) }
                            },
                            onScheduleClimate = onNavigateToScheduleClimate,
                        )
                    }

                    // Charge Control Section (Clarity PHEV)
                    if (isClarityPhev) {
                        item {
                            ChargeControl(
                                chargeStatus = uiState.chargeStatus,
                                isPluggedIn = uiState.isPluggedIn,
                                scheduleSummary = uiState.scheduledChargeSummary,
                                isBusy = areCommandButtonsDisabled,
                                activeCommand = uiState.activeCommand,
                                onStartCharge = {
                                    executeOrShowPin("Start Charging") { pin -> viewModel.startCharging(pin) }
                                },
                                onStopCharge = {
                                    executeOrShowPin("Stop Charging") { pin -> viewModel.stopCharging(pin) }
                                },
                                onScheduleCharge = onNavigateToScheduleCharging,
                            )
                        }
                    }

                    // Vehicle Location
                    item {
                        VehicleLocationCard(
                            vehicleLocation = uiState.vehicleLocation,
                            vehicleLocationError = uiState.vehicleLocationError,
                            isBusy = areCommandButtonsDisabled,
                            activeCommand = uiState.activeCommand,
                            onFindVehicle = {
                                executeOrShowPin("Find Vehicle") { pin ->
                                    viewModel.requestVehicleLocation(
                                        pin
                                    )
                                }
                            }
                        )
                    }

                    // Tire Pressure (Not supported on Clarity PHEV hardware)
                    if (!isClarityPhev) {
                        item {
                            TirePressureSection(uiState.tirePressures, uiState.useKpa)
                        }
                    }

                    item {
                        OutlinedButton(
                            onClick = { showLogoutConfirmDialog = true },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.ExitToApp,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Sign Out")
                        }
                    }

                    item {
                        Spacer(modifier = Modifier.height(24.dp))
                    }
                }
            }
        }
        }
    }

    // Prominent Error Dialog for user-initiated failures
    uiState.dialogError?.let { error ->
        ProminentErrorDialog(
            error = error,
            onDismiss = { viewModel.dismissDialogError() },
            onRetry = if (uiState.hasDialogRetry) ({ viewModel.retryDialogError() }) else null,
        )
    }

    // Dialogs
    showPinDialog?.let { (name, onConfirm) ->
        PinDialog(
            title = "Confirm $name",
            savedPin = uiState.savedPin,
            onDismiss = { showPinDialog = null },
            onConfirm = { pin, savePin ->
                viewModel.setPin(if (savePin) pin else null)
                onConfirm(pin)
                showPinDialog = null
            }
        )
    }

    if (showChargeDialog) {
        ChargeLimitDialog(
            currentLimit = uiState.targetChargeLevel,
            onDismiss = { showChargeDialog = false },
            onConfirm = { limit ->
                viewModel.setTargetChargeLevel(limit)
                showChargeDialog = false
            }
        )
    }

    if (showSettingsDialog) {
        SettingsDialog(
            useCelsius = uiState.useCelsius,
            useKilometers = uiState.useKilometers,
            useKpa = uiState.useKpa,
            isPinSaved = !uiState.savedPin.isNullOrEmpty(),
            onUseCelsiusChange = { viewModel.toggleCelsius(it) },
            onUseKilometersChange = { viewModel.toggleKilometers(it) },
            onUseKpaChange = { viewModel.toggleKpa(it) },
            onDeletePin = { viewModel.setPin(null) },
            onLogout = {
                showSettingsDialog = false
                showLogoutConfirmDialog = true
            },
            onDismiss = { showSettingsDialog = false }
        )
    }

    if (showLogoutConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirmDialog = false },
            title = { Text("Sign Out") },
            text = { Text("Are you sure you want to sign out? You will need to re-enter your HondaLink credentials to sign back in.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showLogoutConfirmDialog = false
                        viewModel.logout()
                        onLogout()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Sign Out")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirmDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun CommandStatusBanner(
    activeCommand: ActiveCommandState,
    modifier: Modifier = Modifier,
    onCancelWaiting: () -> Unit,
) {
    val isWaiting = activeCommand.stage == CommandStage.WAITING_FOR_VEHICLE
    val hasDeterminateProgress = isWaiting && activeCommand.maxPollAttempts > 0 && activeCommand.pollAttempt > 0
    val targetProgress = if (hasDeterminateProgress) {
        (activeCommand.pollAttempt.toFloat() / activeCommand.maxPollAttempts.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val animatedProgress by animateFloatAsState(
        targetValue = targetProgress,
        label = "CommandPollProgress",
    )

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.5.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = activeCommand.bannerTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        text = activeCommand.detailText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                    )
                }
                if (isWaiting) {
                    TextButton(
                        onClick = onCancelWaiting,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.primary,
                        ),
                    ) {
                        Text(
                            text = "Stop waiting",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            if (hasDeterminateProgress) {
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                )
            }
        }
    }
}

@Composable
private fun InlineCommandStatusCaption(
    activeCommand: ActiveCommandState?,
    visible: Boolean,
) {
    AnimatedVisibility(
        visible = visible && activeCommand != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        activeCommand?.let { cmd ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.HourglassTop,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = cmd.inlineCardText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@SuppressLint("UnusedBoxWithConstraintsScope")
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VehicleStatusCard(
    percentage: Int,
    range: Int,
    gasRange: Int? = null,
    rangeIsKm: Boolean = false,
    gasRangeIsKm: Boolean = false,
    odometer: Int,
    odometerIsKm: Boolean = false,
    targetLimit: Int,
    useKilometers: Boolean,
    chargeStatus: String,
    chargeVoltage: String?,
    chargeCompletionTime: String?,
    isPluggedIn: Boolean,
    showTargetLimit: Boolean = true,
    isBusy: Boolean = false,
    onSettingsClick: () -> Unit
) {
    val batteryColor = when {
        percentage > 70 -> MaterialTheme.colorScheme.primary
        percentage > 30 -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }
    val chargeColor = if (isPluggedIn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    progress = { percentage / 100f },
                    modifier = Modifier.size(150.dp),
                    strokeWidth = 8.dp,
                    color = batteryColor,
                    trackColor = MaterialTheme.colorScheme.surfaceContainer,
                )
                Text(
                    text = "$percentage%",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold
                )

                if (showTargetLimit) {
                    val angle = (targetLimit / 100f) * 360f
                    val radians = Math.toRadians(angle.toDouble() - 90)
                    val radius = 71
                    val x = (radius * cos(radians)).toFloat()
                    val y = (radius * sin(radians)).toFloat()

                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier
                            .size(24.dp)
                            .offset(x.dp, y.dp)
                            .border(
                                2.dp,
                                MaterialTheme.colorScheme.onSurface,
                                CircleShape
                            )
                    ) {
                        Icon(
                            Icons.Default.Bolt,
                            contentDescription = "Charge Target",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .size(20.dp)
                                .padding(2.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            val displayRange = DashboardViewModel.convertDistance(range, sourceIsKm = rangeIsKm, targetIsKm = useKilometers)
            val displayOdometer = DashboardViewModel.convertDistance(odometer, sourceIsKm = odometerIsKm, targetIsKm = useKilometers)

            if (gasRange != null && gasRange > 0) {
                val displayGasRange = DashboardViewModel.convertDistance(gasRange, sourceIsKm = gasRangeIsKm, targetIsKm = useKilometers)
                val totalRange = displayRange + displayGasRange
                val totalText = if (useKilometers) "$totalRange km total range" else "$totalRange miles total range"
                val evText = if (useKilometers) "$displayRange km electric" else "$displayRange mi electric"
                val gasText = if (useKilometers) "$displayGasRange km gas" else "$displayGasRange mi gas"

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = totalText,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "$evText · $gasText",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Text(
                    text = "${if (useKilometers) "$displayRange km" else "$displayRange miles"} range",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Odometer", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        if (useKilometers) "$displayOdometer km" else "$displayOdometer miles",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (showTargetLimit) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Target", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "$targetLimit%",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            IconButton(
                                onClick = onSettingsClick,
                                enabled = !isBusy,
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(Icons.Default.Settings, contentDescription = "Charge Settings", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Power, contentDescription = null, tint = chargeColor)
                Spacer(modifier = Modifier.width(8.dp))
                Text(chargeStatus, style = MaterialTheme.typography.bodyMedium, color = chargeColor, fontWeight = FontWeight.SemiBold)
                if (isPluggedIn && chargeStatus == "Charging") {
                    if (chargeVoltage != null) {
                        Text(" · $chargeVoltage", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (chargeCompletionTime != null) {
                        Text(" · $chargeCompletionTime", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
fun RemoteCommands(
    isFlashing: Boolean,
    isHonking: Boolean,
    isBusy: Boolean = false,
    activeCommand: ActiveCommandState? = null,
    onLock: () -> Unit,
    onUnlock: () -> Unit,
    onLights: () -> Unit,
    onHorn: () -> Unit
) {
    val isLockLoading = activeCommand?.type == RemoteCommandType.LOCK_DOORS
    val isUnlockLoading = activeCommand?.type == RemoteCommandType.UNLOCK_DOORS
    val isLightsLoading = activeCommand?.type == RemoteCommandType.FLASH_LIGHTS ||
        activeCommand?.type == RemoteCommandType.STOP_LIGHTS
    val isHornLoading = activeCommand?.type == RemoteCommandType.SOUND_HORN ||
        activeCommand?.type == RemoteCommandType.STOP_HORN
    val isAnyRemoteCommandActive = isLockLoading || isUnlockLoading || isLightsLoading || isHornLoading

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("REMOTE COMMANDS", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CommandButton(
                    text = "Lock",
                    icon = Icons.Default.Lock,
                    modifier = Modifier.weight(1f),
                    enabled = !isBusy,
                    isLoading = isLockLoading,
                    loadingText = activeCommand?.buttonProgressLabel ?: "Please wait...",
                ) { onLock() }
                CommandButton(
                    text = "Unlock",
                    icon = Icons.Default.LockOpen,
                    modifier = Modifier.weight(1f),
                    enabled = !isBusy,
                    isLoading = isUnlockLoading,
                    loadingText = activeCommand?.buttonProgressLabel ?: "Please wait...",
                ) { onUnlock() }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val lightsButtonText = if (isFlashing) "Stop Lights" else "Lights"
                val lightsButtonColors = if (isFlashing) {
                    ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)
                } else {
                    ButtonDefaults.filledTonalButtonColors()
                }
                CommandButton(
                    text = lightsButtonText,
                    icon = Icons.Default.Highlight,
                    modifier = Modifier.weight(1f),
                    colors = lightsButtonColors,
                    enabled = !isBusy,
                    isLoading = isLightsLoading,
                    loadingText = activeCommand?.buttonProgressLabel ?: "Please wait...",
                ) { onLights() }

                val hornButtonText = if (isHonking) "Stop Horn" else "Horn"
                val hornButtonColors = if (isHonking) {
                    ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)
                } else {
                    ButtonDefaults.filledTonalButtonColors()
                }
                CommandButton(
                    text = hornButtonText,
                    icon = Icons.Default.Campaign,
                    modifier = Modifier.weight(1f),
                    colors = hornButtonColors,
                    enabled = !isBusy,
                    isLoading = isHornLoading,
                    loadingText = activeCommand?.buttonProgressLabel ?: "Please wait...",
                ) { onHorn() }
            }

            InlineCommandStatusCaption(
                activeCommand = activeCommand,
                visible = isAnyRemoteCommandActive,
            )
        }
    }
}

@Composable
fun CommandButton(
    text: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
    enabled: Boolean = true,
    isLoading: Boolean = false,
    loadingText: String = "Please wait...",
    onClick: () -> Unit
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.defaultMinSize(minHeight = 56.dp),
        shape = MaterialTheme.shapes.medium,
        colors = colors
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(vertical = 4.dp)
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
            } else {
                Icon(icon, contentDescription = null)
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (isLoading) loadingText else text,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                maxLines = 2
            )
        }
    }
}

@Composable
fun ClimateControl(
    status: String,
    useCelsius: Boolean,
    insideTemp: Int? = null,
    outsideTemp: Int? = null,
    insideTempIsCelsius: Boolean = false,
    outsideTempIsCelsius: Boolean = false,
    showTemperaturePicker: Boolean = true,
    scheduleSummary: String? = null,
    isBusy: Boolean = false,
    activeCommand: ActiveCommandState? = null,
    onStart: (Int) -> Unit,
    onStop: () -> Unit,
    onScheduleClimate: () -> Unit = {}
) {
    var temp by remember(useCelsius) { mutableIntStateOf(if (useCelsius) 22 else 72) }
    val isOn = status != "OFF"
    val isClimateCommandActive = activeCommand?.type == RemoteCommandType.START_CLIMATE ||
        activeCommand?.type == RemoteCommandType.STOP_CLIMATE
    val unitSuffix = if (useCelsius) "°C" else "°F"
    val displayInsideTemp = insideTemp?.let {
        DashboardViewModel.convertTemperature(it, sourceIsCelsius = insideTempIsCelsius, targetIsCelsius = useCelsius)
    }
    val displayOutsideTemp = outsideTemp?.let {
        DashboardViewModel.convertTemperature(it, sourceIsCelsius = outsideTempIsCelsius, targetIsCelsius = useCelsius)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Thermostat, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("CLIMATE", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            if (displayInsideTemp != null || displayOutsideTemp != null) {
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (displayInsideTemp != null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "Inside",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "$displayInsideTemp$unitSuffix",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    if (displayOutsideTemp != null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "Outside",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "$displayOutsideTemp$unitSuffix",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            if (showTemperaturePicker) {
                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { temp-- }, enabled = !isBusy) {
                        Icon(Icons.Default.Remove, contentDescription = "Decrease temperature")
                    }
                    Text("$temp$unitSuffix", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                    IconButton(onClick = { temp++ }, enabled = !isBusy) {
                        Icon(Icons.Default.Add, contentDescription = "Increase temperature")
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = { if (isOn) onStop() else onStart(temp) },
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isOn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
            ) {
                if (isClimateCommandActive) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(activeCommand?.buttonProgressLabel ?: "PLEASE WAIT...")
                } else {
                    Icon(Icons.Default.PowerSettingsNew, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (isOn) "STOP CLIMATE" else "START CLIMATE")
                }
            }

            InlineCommandStatusCaption(
                activeCommand = activeCommand,
                visible = isClimateCommandActive,
            )

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = onScheduleClimate,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    Icons.Default.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("SCHEDULE CLIMATE")
            }

            if (!scheduleSummary.isNullOrEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.AccessTime,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = scheduleSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
fun ChargeControl(
    chargeStatus: String,
    isPluggedIn: Boolean,
    scheduleSummary: String? = null,
    isBusy: Boolean = false,
    activeCommand: ActiveCommandState? = null,
    onStartCharge: () -> Unit,
    onStopCharge: () -> Unit,
    onScheduleCharge: () -> Unit = {}
) {
    val isCharging = chargeStatus.equals("Charging", ignoreCase = true)
    val isChargeCommandActive = activeCommand?.type == RemoteCommandType.START_CHARGING ||
        activeCommand?.type == RemoteCommandType.STOP_CHARGING

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Bolt,
                        contentDescription = null,
                        tint = if (isCharging) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        "CHARGING",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Text(
                    text = chargeStatus,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isCharging) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = { if (isCharging) onStopCharge() else onStartCharge() },
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isCharging) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
            ) {
                if (isChargeCommandActive) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(activeCommand?.buttonProgressLabel ?: "PLEASE WAIT...")
                } else {
                    Icon(
                        if (isCharging) Icons.Default.PowerSettingsNew else Icons.Default.Bolt,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (isCharging) "STOP CHARGING" else "START CHARGING")
                }
            }

            InlineCommandStatusCaption(
                activeCommand = activeCommand,
                visible = isChargeCommandActive,
            )

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = onScheduleCharge,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    Icons.Default.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("SCHEDULE CHARGING")
            }

            if (!scheduleSummary.isNullOrEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.AccessTime,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = scheduleSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
fun VehicleLocationCard(
    vehicleLocation: VehicleLocation?,
    vehicleLocationError: AppError?,
    isBusy: Boolean = false,
    activeCommand: ActiveCommandState? = null,
    onFindVehicle: () -> Unit
) {
    val isLocating = activeCommand?.type == RemoteCommandType.FIND_VEHICLE

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("VEHICLE LOCATION", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (vehicleLocation != null) {
                val vehicleLatLng = LatLng(vehicleLocation.latitude, vehicleLocation.longitude)
                val cameraPositionState = rememberCameraPositionState {
                    position = CameraPosition.fromLatLngZoom(vehicleLatLng, 15f)
                }

                GoogleMap(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(MaterialTheme.shapes.medium),
                    cameraPositionState = cameraPositionState
                ) {
                    Marker(
                        state = remember { MarkerState(position = vehicleLatLng) },
                        title = "Vehicle Location"
                    )
                }
            } else {
                if (vehicleLocationError != null) {
                    ProminentErrorCard(
                        error = vehicleLocationError,
                        onRetry = if (isBusy) null else onFindVehicle,
                    )
                } else {
                    Button(
                        onClick = onFindVehicle,
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isLocating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(activeCommand?.buttonProgressLabel ?: "PLEASE WAIT...")
                        } else {
                            Icon(Icons.Default.Search, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("FIND VEHICLE")
                        }
                    }

                    InlineCommandStatusCaption(
                        activeCommand = activeCommand,
                        visible = isLocating,
                    )
                }
            }
        }
    }
}

@Composable
fun TirePressureSection(pressures: Map<String, Double?>, useKpa: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("TIRE PRESSURE", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(10.dp))

            val labels = mapOf(
                "frontLeft" to "Front Left",
                "frontRight" to "Front Right",
                "rearLeft" to "Rear Left",
                "rearRight" to "Rear Right"
            )

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf("front" to listOf("frontLeft", "frontRight"), "rear" to listOf("rearLeft", "rearRight")).forEach { (_, positions) ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        positions.forEach { pos ->
                            val pressure = pressures[pos]
                            OutlinedCard(
                                modifier = Modifier.weight(1f),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(labels[pos] ?: "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(modifier = Modifier.height(4.dp))
                                    val displayPressure = if (pressure != null) {
                                        if (useKpa) "${pressure.toInt()} kPa" else "${(pressure * 0.145038).toInt()} PSI"
                                    } else "--"
                                    Text(displayPressure, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyLarge)
                                 }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PinDialog(
    title: String,
    savedPin: String?,
    onDismiss: () -> Unit,
    onConfirm: (String, Boolean) -> Unit
) {
    var pin by remember { mutableStateOf(savedPin ?: "") }
    var savePin by remember { mutableStateOf(savedPin != null) }
    val focusRequester = remember { FocusRequester() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column {
                OutlinedTextField(
                    value = pin,
                    onValueChange = {
                        if (it.length <= 4 && it.all { char -> char.isDigit() }) {
                            pin = it
                        }
                    },
                    label = { Text("Enter PIN") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    keyboardActions = KeyboardActions(onDone = { onConfirm(pin, savePin) }),
                    singleLine = true
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = savePin,
                        onCheckedChange = { savePin = it }
                    )
                    Text("Save PIN", modifier = Modifier.padding(start = 8.dp))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(pin, savePin) }) { Text("Execute") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }
}

@Composable
fun ChargeLimitDialog(currentLimit: Int, onDismiss: () -> Unit, onConfirm: (Int) -> Unit) {
    var limit by remember { mutableFloatStateOf(currentLimit.toFloat()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set Charge Limit", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column {
                Text("${limit.toInt()}%", style = MaterialTheme.typography.titleLarge, modifier = Modifier.align(Alignment.CenterHorizontally))
                Slider(
                    value = limit,
                    onValueChange = { limit = it },
                    valueRange = 50f..100f,
                    steps = 4
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(limit.toInt()) }) { Text("Update") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun SettingsDialog(
    useCelsius: Boolean,
    useKilometers: Boolean,
    useKpa: Boolean,
    isPinSaved: Boolean,
    onUseCelsiusChange: (Boolean) -> Unit,
    onUseKilometersChange: (Boolean) -> Unit,
    onUseKpaChange: (Boolean) -> Unit,
    onDeletePin: () -> Unit,
    onLogout: () -> Unit,
    onDismiss: () -> Unit
) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings & Info") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Use Celsius")
                    Switch(checked = useCelsius, onCheckedChange = onUseCelsiusChange)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Use Kilometers")
                    Switch(checked = useKilometers, onCheckedChange = onUseKilometersChange)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Use kPa for Tire Pressure")
                    Switch(checked = useKpa, onCheckedChange = onUseKpaChange)
                }

                if (isPinSaved) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
                    Button(
                        onClick = onDeletePin,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer)
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Delete Saved PIN")
                    }
                }
                
                HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
                
                Text("YumeLink", style = MaterialTheme.typography.titleMedium)
                Text("Version ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.height(8.dp))
                Text("YumeLink is an open-source alternative client for Honda and Acura connected vehicles.")
                Spacer(modifier = Modifier.height(8.dp))
                Text("Please note that some commands and statuses may take up to 30 seconds to update, as the vehicle checks for new commands periodically.", style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "JimDogX",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { 
                        uriHandler.openUri("https://github.com/jimdogx/yumelink")
                    }
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))

                Button(
                    onClick = onLogout,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer)
                ) {
                    Icon(Icons.AutoMirrored.Filled.ExitToApp, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Logout")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
