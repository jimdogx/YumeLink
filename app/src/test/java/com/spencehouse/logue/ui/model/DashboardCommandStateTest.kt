package com.spencehouse.logue.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardCommandStateTest {

    @Test
    fun uiStateTracksCommandInProgressFromActiveCommand() {
        val idleState = DashboardUiState()
        assertFalse(idleState.isCommandInProgress)

        val busyState = idleState.copy(
            activeCommand = ActiveCommandState(
                id = 1L,
                type = RemoteCommandType.START_CHARGING,
                label = "Start Charging",
            ),
        )
        assertTrue(busyState.isCommandInProgress)

        val clearedState = busyState.copy(activeCommand = null)
        assertFalse(clearedState.isCommandInProgress)
    }

    @Test
    fun sendingStageShowsClearActionLabelsAndBannerText() {
        val startCharge = ActiveCommandState(
            id = 1L,
            type = RemoteCommandType.START_CHARGING,
            label = "Start Charging",
            stage = CommandStage.SENDING,
        )
        assertEquals("SENDING COMMAND...", startCharge.buttonProgressLabel)
        assertEquals("Sending Start Charging...", startCharge.bannerTitle)
        assertTrue(startCharge.detailText.contains("Please wait", ignoreCase = true))
        assertTrue(startCharge.inlineCardText.contains("Sending", ignoreCase = true))

        val lock = ActiveCommandState(
            id = 2L,
            type = RemoteCommandType.LOCK_DOORS,
            label = "Lock Doors",
            stage = CommandStage.SENDING,
        )
        assertEquals("Locking...", lock.buttonProgressLabel)

        val find = ActiveCommandState(
            id = 3L,
            type = RemoteCommandType.FIND_VEHICLE,
            label = "Find Vehicle",
            stage = CommandStage.SENDING,
        )
        assertEquals("SENDING REQUEST...", find.buttonProgressLabel)
    }

    @Test
    fun waitingStageShowsSpecificProgressAndPollAttemptCounts() {
        val waitingCharge = ActiveCommandState(
            id = 4L,
            type = RemoteCommandType.START_CHARGING,
            label = "Start Charging",
            stage = CommandStage.WAITING_FOR_VEHICLE,
            pollAttempt = 3,
            maxPollAttempts = 12,
        )
        assertEquals("STARTING CHARGING...", waitingCharge.buttonProgressLabel)
        assertEquals("Start Charging Sent", waitingCharge.bannerTitle)
        assertEquals("Waiting for vehicle to confirm (3/12)...", waitingCharge.detailText)
        assertEquals("Command sent · Waiting for vehicle (3/12)...", waitingCharge.inlineCardText)

        val waitingStopClimate = ActiveCommandState(
            id = 5L,
            type = RemoteCommandType.STOP_CLIMATE,
            label = "Stop Climate",
            stage = CommandStage.WAITING_FOR_VEHICLE,
            pollAttempt = 1,
            maxPollAttempts = 12,
        )
        assertEquals("STOPPING CLIMATE...", waitingStopClimate.buttonProgressLabel)
        assertEquals("Stop Climate Sent", waitingStopClimate.bannerTitle)

        val waitingWithoutMax = ActiveCommandState(
            id = 6L,
            type = RemoteCommandType.START_CLIMATE,
            label = "Start Climate",
            stage = CommandStage.WAITING_FOR_VEHICLE,
            pollAttempt = 0,
            maxPollAttempts = 0,
        )
        assertEquals("STARTING CLIMATE...", waitingWithoutMax.buttonProgressLabel)
        assertEquals("Waiting for vehicle to confirm...", waitingWithoutMax.detailText)
        assertEquals("Command sent · Waiting for vehicle to confirm...", waitingWithoutMax.inlineCardText)
    }

    @Test
    fun allRemoteCommandTypesProvideNonBlankLabelsInBothStages() {
        for (type in RemoteCommandType.entries) {
            val sending = ActiveCommandState(id = 1L, type = type, label = type.name, stage = CommandStage.SENDING)
            val waiting = ActiveCommandState(id = 1L, type = type, label = type.name, stage = CommandStage.WAITING_FOR_VEHICLE)

            assertTrue("Sending label blank for $type", sending.buttonProgressLabel.isNotBlank())
            assertTrue("Waiting label blank for $type", waiting.buttonProgressLabel.isNotBlank())
        }
    }
}
