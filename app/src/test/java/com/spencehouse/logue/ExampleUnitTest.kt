package com.spencehouse.logue

import com.spencehouse.logue.ui.model.DashboardViewModel
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*

class ExampleUnitTest {
    @Test
    fun testClarityChargeStatusAndVoltage() {
        // Clarity PHEV on 240V Level 2 (chargeMode = "1")
        val (status240, voltage240) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "charging",
            plugStatus = "plugged",
            chargeMode = "1"
        )
        assertEquals("Charging", status240)
        assertEquals("240V", voltage240)

        // Clarity PHEV on 120V Level 1 (chargeMode = "0")
        val (status120, voltage120) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "1",
            plugStatus = "1",
            chargeMode = "0"
        )
        assertEquals("Charging", status120)
        assertEquals("120V", voltage120)

        // Clarity PHEV Rapid / DCFC (chargeMode = "2")
        val (statusRapid, voltageRapid) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "charging",
            plugStatus = "plugged",
            chargeMode = "2"
        )
        assertEquals("Charging", statusRapid)
        assertEquals("Rapid", voltageRapid)

        // Ultium EV literal 120 / 240
        val (_, voltUltium120) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "charging",
            plugStatus = "plugged",
            chargeMode = "120"
        )
        assertEquals("120V", voltUltium120)

        val (_, voltUltium240) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "charging",
            plugStatus = "plugged",
            chargeMode = "240"
        )
        assertEquals("240V", voltUltium240)

        // Unplugged state -> null voltage
        val (statusUnplugged, voltageUnplugged) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "0",
            plugStatus = "0",
            chargeMode = "1"
        )
        assertEquals("Unplugged", statusUnplugged)
        assertNull(voltageUnplugged)

        // Plugged in but complete -> no voltage shown when not actively charging
        val (statusComplete, voltageComplete) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "complete",
            plugStatus = "plugged",
            chargeMode = "1"
        )
        assertEquals("Complete", statusComplete)
        assertNull(voltageComplete)

        // Actual Clarity logcat state: plugStatus="2" (locked/connected), chargeStatus="0", soc=100
        val (statusFinished, voltageFinished) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "0",
            plugStatus = "2",
            chargeMode = "1",
            batteryPercentage = 100
        )
        assertEquals("Complete", statusFinished)
        assertNull(voltageFinished)

        // Clarity stopped charging: plugStatus="2", chargeStatus="0", soc=76, even with prior cachedVoltage
        val (statusStopped, voltageStopped) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "0",
            plugStatus = "2",
            chargeMode = null,
            batteryPercentage = 76,
            cachedVoltage = 240
        )
        assertEquals("Plugged In", statusStopped)
        assertNull(voltageStopped)

        // plugStatus = "3"
        val (statusPlug3, voltagePlug3) = DashboardViewModel.formatChargeStatus(
            chargeStatus = "0",
            plugStatus = "3",
            chargeMode = null,
            batteryPercentage = 80
        )
        assertEquals("Plugged In", statusPlug3)
        assertNull(voltagePlug3)
    }

    @Test
    fun testLocationParsing() {
        val payload = """
            {"state":{"reported":{"cigServiceRequestId":"location2276458971781663039345","status":"SUCCESS","responseBody":{"ignition":"unknown","gpsData":{"coordinate":{"latitude":42.757122,"longitude":-73.94447,"datum":"na","format":""},"dtTime":"2026-06-17T02:24:09Z","velocity":{"value":0.0,"unit":"na"},"courseHeading":0.0,"accuracy":{"pdop":0,"hdop":0}}}}}}
        """.trimIndent()

        val data = JSONObject(payload)
        val reported = data.optJSONObject("state")?.optJSONObject("reported")
        assertNotNull("reported object should not be null", reported)
        
        val rb = reported!!.optJSONObject("responseBody")
        assertNotNull("responseBody object should not be null", rb)

        val gpsData = rb!!.optJSONObject("gpsData")
        assertNotNull("gpsData object should not be null", gpsData)
        
        val coordinate = gpsData!!.optJSONObject("coordinate")
        assertNotNull("coordinate object should not be null", coordinate)

        val latitude = coordinate!!.optDouble("latitude")
        val longitude = coordinate!!.optDouble("longitude")

        assertEquals(42.757122, latitude, 0.000001)
        assertEquals(-73.94447, longitude, 0.000001)
    }

    @Test
    fun testDateParsing() {
        val startTimeStr = "2026-04-22T13:23:11.969+0000"
        try {
            val sf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", java.util.Locale.US)
            val date = sf.parse(startTimeStr)
            assertNotNull("Parsed date should not be null", date)
            println("Successfully parsed date: $date, millis: ${date?.time}")
        } catch (e: Exception) {
            fail("Failed to parse date: ${e.message}")
        }
    }

    @Test
    fun testClarityChargeCommandPayloads() {
        val vin = "JHMZC5F14JC016163"
        val startPayload = """{"VIN":"$vin","rmt_request":{"req_type":"start_charge"}}"""
        val stopPayload = """{"VIN":"$vin","rmt_request":{"req_type":"stop_charge"}}"""

        val startJson = JSONObject(startPayload)
        assertEquals(vin, startJson.getString("VIN"))
        val startRmt = startJson.getJSONObject("rmt_request")
        assertEquals("start_charge", startRmt.getString("req_type"))

        val stopJson = JSONObject(stopPayload)
        assertEquals(vin, stopJson.getString("VIN"))
        val stopRmt = stopJson.getJSONObject("rmt_request")
        assertEquals("stop_charge", stopRmt.getString("req_type"))
    }

    @Test
    fun testClarityClimateCommandPayloads() {
        val vin = "JHMZC5F14JC016163"
        val startPayload = """{"VIN":"$vin","rmt_request":{"req_type":"start_acon","set_start_acon":{"acon_type":"force"}}}"""
        val stopPayload = """{"VIN":"$vin","rmt_request":{"req_type":"stop_acon"}}"""

        val startJson = JSONObject(startPayload)
        assertEquals(vin, startJson.getString("VIN"))
        val startRmt = startJson.getJSONObject("rmt_request")
        assertEquals("start_acon", startRmt.getString("req_type"))
        val setStartAcon = startRmt.getJSONObject("set_start_acon")
        assertEquals("force", setStartAcon.getString("acon_type"))

        val stopJson = JSONObject(stopPayload)
        assertEquals(vin, stopJson.getString("VIN"))
        val stopRmt = stopJson.getJSONObject("rmt_request")
        assertEquals("stop_acon", stopRmt.getString("req_type"))
    }

    @Test
    fun testClarityVinServiceAuthHash() {
        val serviceSalt = "DL2mBuVQsT7d54c2xaDf94jYe8D35c2p"
        val dateGmt = "20260927"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((serviceSalt + dateGmt).toByteArray(Charsets.UTF_8))
        val hash = digest.joinToString("") { "%02x".format(it) }

        assertEquals(64, hash.length)
        assertTrue(hash.all { it.isDigit() || it in 'a'..'f' })
    }

    @Test
    fun testClarityCookieParsing() {
        val setCookies = listOf(
            "HICSESSIONKEY=8091B742F644404258448BD2594C8E120AF04E1C-n2; Expires=Mon, 28 Sep 2026 16:11:49 GMT; Path=/",
            "AWSELB=7729135504B3FFFA88FB484F9633F147C1077EC2AE7664;PATH=/;EXPIRES=Mon, 28 Sep 2026 16:11:49 GMT"
        )
        val cookieHeader = setCookies.map { it.substringBefore(";") }.joinToString("; ")
        assertEquals(
            "HICSESSIONKEY=8091B742F644404258448BD2594C8E120AF04E1C-n2; AWSELB=7729135504B3FFFA88FB484F9633F147C1077EC2AE7664",
            cookieHeader
        )
    }

    @Test
    fun testClarityPetRangeParsing() {
        val payload = """
            {
              "status": "success",
              "responseBody": {
                "evStatus": {
                  "vehicleInfo": {
                    "soc": {"unit": "%", "valid": true, "value": "100.0"},
                    "evRange": {"unit": "mile", "valid": true, "value": "49"},
                    "petRange": {"unit": "mile", "valid": true, "value": "62"}
                  }
                },
                "fuelLevel": {
                  "currentLevel": {"value": "30", "unit": "%"}
                }
              }
            }
        """.trimIndent()

        val json = JSONObject(payload)
        val rb = json.getJSONObject("responseBody")
        val vehicleInfo = rb.getJSONObject("evStatus").getJSONObject("vehicleInfo")

        val battery = vehicleInfo.optJSONObject("soc")?.optString("value")?.toDoubleOrNull()?.toInt()
        val evRange = vehicleInfo.optJSONObject("evRange")?.optString("value")?.toDoubleOrNull()?.toInt()
        val gasRange = vehicleInfo.optJSONObject("petRange")?.optString("value")?.toDoubleOrNull()?.toInt()

        assertEquals(100, battery)
        assertEquals(49, evRange)
        assertEquals(62, gasRange)
        assertEquals(111, (evRange ?: 0) + (gasRange ?: 0))
    }

    @Test
    fun testDistanceUnitDetectionAndConversion() {
        assertEquals(false, DashboardViewModel.isKilometersUnit("Miles"))
        assertEquals(false, DashboardViewModel.isKilometersUnit("mile"))
        assertEquals(false, DashboardViewModel.isKilometersUnit("mi"))
        assertEquals(true, DashboardViewModel.isKilometersUnit("Kilometers"))
        assertEquals(true, DashboardViewModel.isKilometersUnit("Kilometres"))
        assertEquals(true, DashboardViewModel.isKilometersUnit("km"))
        assertEquals(true, DashboardViewModel.isKilometersUnit("KM"))
        assertNull(DashboardViewModel.isKilometersUnit("N/A"))
        assertNull(DashboardViewModel.isKilometersUnit(""))
        assertNull(DashboardViewModel.isKilometersUnit(null))

        // Canadian vehicle already reporting in km: when useKilometers=true, value must not be double-converted
        assertEquals(15000, DashboardViewModel.convertDistance(15000, sourceIsKm = true, targetIsKm = true))
        // Canadian vehicle reporting in km: when useKilometers=false, convert km -> miles
        assertEquals(9321, DashboardViewModel.convertDistance(15000, sourceIsKm = true, targetIsKm = false))

        // US vehicle reporting in miles: when useKilometers=false, value must not be converted
        assertEquals(171, DashboardViewModel.convertDistance(171, sourceIsKm = false, targetIsKm = false))
        // US vehicle reporting in miles: when useKilometers=true, convert miles -> km
        assertEquals(275, DashboardViewModel.convertDistance(171, sourceIsKm = false, targetIsKm = true))
    }

    @Test
    fun testTemperatureParsingAndConversion() {
        val payload = """
            {
              "status": "success",
              "responseBody": {
                "evStatus": {
                  "vehicleInfo": {
                    "acStatus": {"valid": true, "value": "0"},
                    "intTemp": {"unit": "F", "valid": true, "value": "75"},
                    "extTemp": {"unit": "F", "valid": true, "value": "66.0"}
                  }
                }
              }
            }
        """.trimIndent()

        val json = JSONObject(payload)
        val vehicleInfo = json.getJSONObject("responseBody")
            .getJSONObject("evStatus")
            .getJSONObject("vehicleInfo")

        val intTempObj = vehicleInfo.optJSONObject("intTemp")?.takeIf { it.optBoolean("valid", true) }
        val extTempObj = vehicleInfo.optJSONObject("extTemp")?.takeIf { it.optBoolean("valid", true) }

        val insideTemp = intTempObj?.optString("value")?.toDoubleOrNull()?.toInt()
        val outsideTemp = extTempObj?.optString("value")?.toDoubleOrNull()?.toInt()

        assertEquals(75, insideTemp)
        assertEquals(66, outsideTemp)
        assertEquals(false, DashboardViewModel.isCelsiusUnit(intTempObj?.optString("unit")))
        assertEquals(false, DashboardViewModel.isCelsiusUnit(extTempObj?.optString("unit")))
        assertEquals(true, DashboardViewModel.isCelsiusUnit("C"))
        assertEquals(true, DashboardViewModel.isCelsiusUnit("Cel"))
        assertEquals(true, DashboardViewModel.isCelsiusUnit("Celsius"))
        assertNull(DashboardViewModel.isCelsiusUnit("N/A"))

        // Fahrenheit -> Fahrenheit (no conversion)
        assertEquals(75, DashboardViewModel.convertTemperature(75, sourceIsCelsius = false, targetIsCelsius = false))
        // Fahrenheit -> Celsius
        assertEquals(24, DashboardViewModel.convertTemperature(75, sourceIsCelsius = false, targetIsCelsius = true))
        assertEquals(19, DashboardViewModel.convertTemperature(66, sourceIsCelsius = false, targetIsCelsius = true))
        // Celsius -> Fahrenheit
        assertEquals(75, DashboardViewModel.convertTemperature(24, sourceIsCelsius = true, targetIsCelsius = false))
        // Celsius -> Celsius (no conversion)
        assertEquals(24, DashboardViewModel.convertTemperature(24, sourceIsCelsius = true, targetIsCelsius = true))
    }

    @Test
    fun testClarityRefreshCooldownRules() {
        val now = 1_771_500_000_000L
        val fiveMin = DashboardViewModel.CLARITY_REFRESH_COOLDOWN_MS

        // Never refreshed before -> allowed even when cached data exists
        assertTrue(
            DashboardViewModel.shouldAllowLiveClarityRefresh(
                hasCachedData = true,
                lastForcedRefreshMs = 0L,
                nowMs = now,
            ),
        )

        // Within 5-min cooldown with cached data -> blocked (show cached data)
        val twoMinAgo = now - (2 * 60 * 1000L)
        assertFalse(
            DashboardViewModel.shouldAllowLiveClarityRefresh(
                hasCachedData = true,
                lastForcedRefreshMs = twoMinAgo,
                nowMs = now,
            ),
        )
        assertEquals(3 * 60 * 1000L, DashboardViewModel.calculateCooldownRemainingMs(twoMinAgo, nowMs = now))

        // Within 5-min cooldown BUT no cached data at all -> allowed
        assertTrue(
            DashboardViewModel.shouldAllowLiveClarityRefresh(
                hasCachedData = false,
                lastForcedRefreshMs = now - 10_000L,
                nowMs = now,
            ),
        )

        // Exactly 5 minutes elapsed -> allowed
        assertTrue(
            DashboardViewModel.shouldAllowLiveClarityRefresh(
                hasCachedData = true,
                lastForcedRefreshMs = now - fiveMin,
                nowMs = now,
            ),
        )
        assertEquals(0L, DashboardViewModel.calculateCooldownRemainingMs(now - fiveMin, nowMs = now))

        // Clock skewed backwards -> fail-open (0 remaining)
        assertEquals(0L, DashboardViewModel.calculateCooldownRemainingMs(now + 60_000L, nowMs = now))

        // Formatting
        assertEquals("4m 30s", DashboardViewModel.formatCooldownRemaining(270))
        assertEquals("5m", DashboardViewModel.formatCooldownRemaining(300))
        assertEquals("45s", DashboardViewModel.formatCooldownRemaining(45))
        assertEquals("0s", DashboardViewModel.formatCooldownRemaining(-5))
    }

    @Test
    fun testVehicleTimestampExtractionAndFormatting() {
        // 1. responseBody.timestamp (ISO-8601 UTC)
        val cigPayload = JSONObject(
            """
            {
              "status": "success",
              "responseBody": {
                "timestamp": "2026-02-19T02:48:52Z",
                "evStatus": { "soc": "80" }
              }
            }
            """.trimIndent(),
        )
        val cigMs = DashboardViewModel.extractVehicleTimestampMillis(cigPayload)
        assertNotNull(cigMs)

        // 2. Clarity nested vehicleInfo.timeStamp object with valid=true
        val clarityNestedPayload = JSONObject(
            """
            {
              "status": "success",
              "responseBody": {
                "timestamp": "2026-02-19T02:48:52Z",
                "evStatus": {
                  "vehicleInfo": {
                    "timeStamp": { "valid": true, "value": "2026-09-27T09:52:29-06:00" },
                    "soc": { "valid": true, "value": "100" }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val nestedMs = DashboardViewModel.extractVehicleTimestampMillis(clarityNestedPayload)
        assertNotNull(nestedMs)
        // vehicleInfo timestamp takes precedence over outer responseBody.timestamp
        assertTrue(nestedMs!! > cigMs!!)

        // 3. Invalid vehicleInfo timestamp falls back to responseBody.timestamp
        val invalidNestedPayload = JSONObject(
            """
            {
              "status": "success",
              "responseBody": {
                "timestamp": "2026-02-19T02:48:52Z",
                "evStatus": {
                  "vehicleInfo": {
                    "timeStamp": { "valid": false, "value": "2026-09-27T09:52:29-06:00" }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        assertEquals(cigMs, DashboardViewModel.extractVehicleTimestampMillis(invalidNestedPayload))

        // 4. Epoch seconds & millis & compact/space formats & invalid strings
        assertNotNull(DashboardViewModel.parseTimestampMillis("2026-04-22T13:23:11.969+0000"))
        assertNotNull(DashboardViewModel.parseTimestampMillis("2026-09-27 09:52:29"))
        assertNotNull(DashboardViewModel.parseTimestampMillis("20260927095229"))
        assertEquals(1_771_469_332_000L, DashboardViewModel.parseTimestampMillis("1771469332"))
        assertEquals(1_771_469_332_000L, DashboardViewModel.parseTimestampMillis("1771469332000"))
        assertNull(DashboardViewModel.parseTimestampMillis(""))
        assertNull(DashboardViewModel.parseTimestampMillis("na"))
        assertNull(DashboardViewModel.parseTimestampMillis("0"))

        // 5. Locale-aware formatting: same day shows time only; earlier day includes date
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val sameDayText = DashboardViewModel.formatVehicleTimestamp(
            epochMs = cigMs,
            nowMs = cigMs + 60_000L,
            locale = java.util.Locale.US,
            timeZone = utc,
        )
        val prevDayText = DashboardViewModel.formatVehicleTimestamp(
            epochMs = cigMs,
            nowMs = cigMs + (24 * 60 * 60 * 1000L),
            locale = java.util.Locale.US,
            timeZone = utc,
        )
        assertFalse("Same-day timestamp should not include date slash: $sameDayText", sameDayText.contains("/"))
        assertTrue("Previous-day timestamp should include date: $prevDayText", prevDayText.contains("/"))
    }

    @Test
    fun testVehiclePlatformDetection() {
        val clarity = com.spencehouse.logue.service.remote.dto.Vehicle(
            vin = "JHMZC5F14JC016163",
            modelYear = "2018",
            divisionName = "Honda",
            modelCode = "CLARITY PLUG-IN",
            telematicsPlatform = "2ZSPHEV",
        )
        val prologue = com.spencehouse.logue.service.remote.dto.Vehicle(
            vin = "3GP00000000000001",
            modelYear = "2024",
            divisionName = "Honda",
            modelCode = "PROLOGUE",
        )
        val zdx = com.spencehouse.logue.service.remote.dto.Vehicle(
            vin = "4W500000000000001",
            modelYear = "2024",
            divisionName = "Acura",
            modelCode = "ZDX",
        )

        assertTrue(clarity.isClarityPhev)
        assertFalse(clarity.isUltiumEv)
        assertTrue(prologue.isUltiumEv)
        assertFalse(prologue.isClarityPhev)
        assertTrue(zdx.isUltiumEv)
        assertFalse(zdx.isClarityPhev)
    }
}