# HondaLink API Commands Reference

Verified against HondaLink Android APK **v5.5.6** (`versionCode 487`) via DEX bytecode and Retrofit annotation analysis (originally extracted from v5.0.54).

All generic CIG remote commands use the Retrofit endpoint:
```
POST /REST/NGT/CIG/{eng}/async/{command}
```

## Remote Vehicle Commands

All commands are sent via `POST` to `wsc.hondaweb.com` with CIG auth headers.
Body format: `{"device": "<VIN>", "pin": "<PIN>", ...}`

### Door Lock/Unlock

| Action | Path Param (`eng`) | Command | Full Path | MQTT Shadow |
|---|---|---|---|---|
| Lock | `lk` | `alk` | `/REST/NGT/CIG/lk/async/alk` | (no dedicated shadow) |
| Unlock | `lk` | `dulk` | `/REST/NGT/CIG/lk/async/dulk` | (no dedicated shadow) |

### Climate (Engine Start/Stop)

| Action | Path Param (`eng`) | Command | Full Path | MQTT Shadow |
|---|---|---|---|---|
| Start Climate | `eng` | `srt` | `/REST/NGT/CIG/eng/async/srt` | `ENGINE_START_STOP_ASYNC` |
| Stop Climate | `eng` | `sop` | `/REST/NGT/CIG/eng/async/sop` | `ENGINE_START_STOP_ASYNC` |

Additional body fields for climate start:
```json
{
  "device": "<VIN>",
  "pin": "<PIN>",
  "extend": false,
  "vehicleControl": {
    "acSetting": {
      "acDefSetting": "autoOn",
      "acTempVal": "72"
    }
  }
}
```

Climate stop uses `"acDefSetting": "autoOff"`.

### Car Finder (Light Flash / Horn Honk)

| Action | Path Param (`eng`) | Command | Full Path | MQTT Shadow |
|---|---|---|---|---|
| Flash Lights | `cfhl` | `lgt` | `/REST/NGT/CIG/cfhl/async/lgt` | `CARFINDER_HORN_LIGHT_ASYNC` |
| Honk Horn | `cfhl` | `hrn` | `/REST/NGT/CIG/cfhl/async/hrn` | `CARFINDER_HORN_LIGHT_ASYNC` |
| **Stop Both** | `cfhl` | `sop` | `/REST/NGT/CIG/cfhl/async/sop` | `CARFINDER_HORN_LIGHT_ASYNC` |

Note: The stop command (`sop`) cancels both lights and horn. There is no separate stop per feature.

### Vehicle Locator

| Action | Method | Path Param (`eng`) | Command | Full Path |
|---|---|---|---|---|
| Locate Vehicle (Direct) | POST | - | - | `/REST/NGT/vehiclelocaterAsync/1.0` |
| Locate Vehicle (CIG) | POST | `vehiclelocaterAsync` | (empty) | `/REST/NGT/CIG/vehiclelocaterAsync/async/` |
| Locate Vehicle (Find My Car) | POST | `cfl` | (empty) | `/REST/NGT/CIG/cfl/async/` |

Note: `cfl` is used by "Find My Car" / Agero integration. The app also supports the direct `POST /REST/NGT/{eng}/1.0` pattern (e.g., `vehiclelocaterAsync`).

### Dashboard

| Action | Method | Path Param (`eng`) | Command | Full Path | MQTT Shadow |
|---|---|---|---|---|---|
| Request Dashboard | POST | `dbd` | (empty) | `/REST/NGT/CIG/dbd/async` | `DASHBOARD_ASYNC` |
| Latest Dashboard | POST | - | - | `/REST/NGT/CIG/dbd/latest/{device}` | - |
| Dashboard Results | GET | `dbd` | - | `/REST/NGT/CIG/dbd/results/{cigServiceRequestId}` | - |

### Dashboard (Geofence)

| Action | Method | Path Param (`eng`) | Full Path | MQTT Shadow |
|---|---|---|---|---|
| Geofence | POST | `gefe` | `/REST/NGT/CIG/gefe/async` | `GEOFENCE_ASYNC` |
| Geofence Results | GET | - | `/REST/NGT/CIG/gefe/results/{device}` | - |

### Stolen Vehicle Locator

| Action | Method | Full Path |
|---|---|---|
| Report Stolen | POST | `/REST/NGT/SVLReportStolenVehicle/1.0` |
| Get SVL Status | GET | `/REST/NGT/SVLGetStatus/1.0/{device}` |

### Speed Alert (SPAL)

| Action | Method | Full Path | MQTT Shadow |
|---|---|---|---|
| Set Alert | POST | `/REST/NGT/CIG/spal/async` | `SPEED_ALERT_ASYNC` |
| Get Results | GET | `/REST/NGT/CIG/spal/results/{device}` | - |

### WiFi Hotspot & Parked In

| Action | Method | Full Path |
|---|---|---|
| Manage Hotspot (Direct) | POST | `/REST/NGT/WifiHotspotAsync/1.0` |
| Manage Hotspot (CIG) | POST | `/REST/NGT/CIG/wph/async` |
| Parked In (Location) | POST | `/REST/NGT/CIG/pi/async` |

### Cabin Temperature (Idle)

Used internally before starting engine to fetch cabin temperature:
```
Path Param: IdleCabinTemperature (/IdleCabinTemperature/async/)
```

---

## Non-CIG REST APIs (Direct)

### Charge Management & Home Location

| Action | Method | Full Path | MQTT Shadow |
|---|---|---|---|
| Set Target Charge | POST | `/REST/NGT/TargetChargeLevel/1.0` | `CHARGEMANAGEMENT_TARGETCHARGELEVEL_ASYNC` |
| Manage Charge (Stop / Prep Fast Charge) | POST | `/REST/NGT/ManageCharge/1.0` | `CHARGEMANAGEMENT_STOPFASTCHARGE_ASYNC`, `CHARGEMANAGEMENT_PREPFASTCHARGE_ASYNC`, `CHARGEMANAGEMENT_CANCELPREPFASTCHARGE_ASYNC` |
| Charge Async Level | POST | `/REST/CIG/ChargeAsyncLevel/1.0` | `CHARGE_LEVEL_ASYNC` |
| Charge Schedule | POST | `/REST/CIG/ChargeSchedule/1.0` | `CHARGE_SCHEDULE_ASYNC` |
| Charge Start/Stop | POST | `/REST/CIG/ChargeStartStop/1.0/{command}` | `CHARGE_ASYNC` |
| Charger Power Level | POST | `/REST/NGT/ChargerPowerLevel/1.0` | `CHARGEMANAGEMENT_SETCHARGEPOWERLEVEL_ASYNC` |
| Get Charge Power Level | POST | `/REST/NGT/ChargerPowerLevel/1.0` | `CHARGEMANAGEMENT_GETCHARGEPOWERLEVEL_ASYNC` |
| Set Home Location | POST | `/REST/NGT/setHomeLocation/1.0` | `HOMELOCATION_SET_ASYNC` |
| Remove Home Location | POST | `/REST/NGT/removeHomeLocation/1.0` | `HOMELOCATION_REMOVE_ASYNC` |

### Smart Charge (SCPM) & Public Charging (EVgo / CPO)

| Action | Method | Full Path |
|---|---|---|
| Get Smart Charge Locations | GET | `/REST/NGT/SCPM/Locations/{deviceId}` |
| Add / Update Smart Charge Location | POST / PUT | `/REST/NGT/SCPM/Location`, `/REST/NGT/SCPM/Location/{location_id}` |
| Enroll / Unenroll Smart Charge | POST / PUT | `/REST/NGT/SCPM/Enroll`, `/REST/NGT/SCPM/Enroll/{location_id}`, `/REST/NGT/SCPM/UnEnroll` |
| Override Smart Charge Session | POST | `/REST/NGT/SSM/DRI/session/override/{event}` |
| CPO / EVgo Charge Control | POST | `/REST/NGT/CPOChargeControl/1.0/{event}` |
| CPO Session History | POST | `/REST/NGT/CPOSessionHistory/1.0` |
| Rewards History / Details | GET | `/REST/NGT/RAH/rewards/{deviceId}`, `/REST/NGT/RAH/session/history/{device_id}` |

### Climate (Alternative CIG endpoints)

| Action | Method | Full Path | MQTT Shadow |
|---|---|---|---|
| Climate Setting | POST | `/REST/CIG/ClimateSetting/1.0` | `CLIMATE_SETTING_ASYNC` |
| Climate Async | POST | `/REST/CIG/ClimateAsync/1.0/{command}` | `CLIMATE_ASYNC` |
| Get Climate Result | GET | `/REST/NGT/getClimateResult/1.0/{command}/{cigServiceRequestId}` | - |
| Get Climate Status | GET | `/REST/NGT/getClimateStatus/1.0/{vin}` | - |

### Commute Schedule

| Action | Method | Full Path | MQTT Shadow |
|---|---|---|---|
| Set Schedule | POST | `/REST/NGT/setCommuteSchedule/1.0` | `COMMUTESCHEDULE_SET_ASYNC` |

### Garage Door Opener (GDO)

| Action | Method | Full Path | MQTT Shadow |
|---|---|---|---|
| List GDO Devices | GET | `/REST/GDO/devices/1.0` | `GDO_DEVICE_STATE_ASYNC` |
| GDO Enrollment | POST | `/REST/GDO/enrollment/1.0` | `GDO_SUBSCRIPTION_ASYNC` |
| GDO Remote Command | POST | `/REST/GDO/remoteCommand_async/1.0` | `GDO_DEVICE_STATE_ASYNC` |

### Vehicle Information & Health

| Action | Method | Full Path |
|---|---|---|
| Get Vehicles | GET | `/REST/NGT/MyVehicle/1.0` |
| Get Single Vehicle | GET | `/REST/NGT/MyVehicle/1.0/{VIN}` |
| Add/Update Vehicle | POST | `/REST/NGT/MyVehicle/1.0` |
| Remove Vehicle | POST | `/REST/NGT/RemoveVehicle/2.0` |
| VIN Lookup | GET | `/REST/NGT/VinLookUp/1.0/{VIN}` |
| Feature List | GET | `/REST/NGT/FeatureList/1.0/{VIN}` |
| Vehicle Profile | GET | `/REST/NGT/myProfile/1.0/{VIN}` |
| Activity Log | GET | `/REST/NGT/ActivityLog/1.0/{device}` |
| Vehicle Messages | GET | `/REST/NGT/VehicleMessage/Details/1.0/{VIN}` |
| Message Status | POST | `/REST/NGT/VehicleMessage/Status/1.0` |
| Vehicle Parts Health | POST | `/REST/SPT/VehiclePartsHealth/1.0` |
| FOTA Campaigns | GET | `/REST/NGT/FOTAvehiclesGetVincampaigns/1.0/{vin}/campaigns` |
| FOTA Update | POST | `/REST/NGT/vehiclesFotaUpdate/1.0` |

### Clarity PHEV / GTC Legacy API (`https://www.jp.hondalink.com`)

Used by Honda Clarity PHEV (`TelematicsPlatform = 2ZSPHEV`) for remote commands and vehicle data. Note that Clarity PHEV is **not** authorized for `POST /REST/NGT/CIG/dbd/async` (returns HTTP 400 `0001-01-1100: Unauthorized`); live refreshes must trigger `status_update` via `RegisterRemoteList` and then poll `POST /REST/NGT/CIG/dbd/latest/{VIN}` until the vehicle uploads fresh telemetry.

| Action | Method | Full Path | Form Fields |
|---|---|---|---|
| Session Cookie Auth | GET | `/api/VinServiceAuth` | (Headers: `X-Service-Key`, `X-App-Id`, `X-App-Version`, `X-Device-Id`) |
| Register Remote Command | POST | `/api/GW/VinService/RegisterRemoteList` | `requestdata`, `VIN` |
| Get Latest Vehicle Data | POST | `/api/GW/VinService/GetLatestVehicleData` | `startTime`, `endTime`, `type` |
| AC Timer Setting Update | POST | `/api/GW/VinService/AconTimerSettingUpdate` | - |
| Server Notifications | POST | `/api/GW/VinService/GetServerNotification`, `RegisterServerNotification`, `DeleteServerNotification` | - |
| Message Delivery Settings | GET / POST | `/api/GW/VinService/MessageDeliverySettingRequest`, `MessageDeliverySettingUpdate` | - |

Known `RegisterRemoteList` `requestdata` payloads (`rmt_request.req_type`):
- Live status refresh / vehicle wake-up: `{"rmt_request":{"req_type":"status_update","set_notice":{"delivery":"on"}}}`
- Start climate: `{"VIN":"<VIN>","rmt_request":{"req_type":"start_acon","set_start_acon":{"acon_type":"force"}}}`
- Stop climate: `{"VIN":"<VIN>","rmt_request":{"req_type":"stop_acon"}}`
- Start charging: `{"VIN":"<VIN>","rmt_request":{"req_type":"start_charge"}}`
- Stop charging: `{"VIN":"<VIN>","rmt_request":{"req_type":"stop_charge"}}`

### Authentication & Token (HIDAS: `https://identity.services.honda.com`)

| Action | Method | Full Path | Form Fields |
|---|---|---|---|
| Register Client | POST | `/hidas/rs/client/register` | `client_id`, `client_secret` |
| Generate Token | POST | `/hidas/rs/token/generate` | `username`, `password`, `device_description`, `client_reg_key` |
| Reissue (Refresh) Token | POST | `/hidas/rs/token/reissue` | `client_reg_key`, `refresh_token` |
| Revoke Token (Sign Out) | POST | `/hidas/rs/token/revoke` | `client_reg_key`, `access_token` |
| Short-Lived Token | POST | `/hidas/rs/token/generate/shortlive` | `client_reg_key`, `thirdparty_client_id`, `access_token` |
| Change Password | POST | `/hidas/rs/user/password/change` | `client_reg_key`, `access_token`, `password`, `new_password` |
| Update User Profile | POST | `/hidas/rs/user/update` | `firstname`, `lastname`, `email`, `client_reg_key`, `access_token` |
| CIG Token (MQTT) | POST | `/REST/CIG/services/1.0/token` | JSON body `{"device": "<VIN>"}` |
| Auth Challenge | POST | `/REST/NGT/AuthChallenge/1.0` | - |
| SSO Access Token | POST | `/REST/SSO/GetAccessToken/1.0` | - |

**HIDAS Token Response Fields:** `access_token`, `refresh_token`, `expires_in`, `token_type`, `scopes`.

**Known HIDAS Error Codes (seen in v5.5.6 & live responses):**
- `HIDAS20000` — Invalid/missing parameters (e.g., `client_reg_key`)
- `HIDAS20009` — User authentication failed (HTTP 400; returned for both bad credentials and temporary account lockouts)
- `HIDAS20015` — Invalid password change error
- `HIDAS20020` — Token validation failed
- `HIDAS20049` — Invalid current password (Canada)
- `HIDAS20101` — Invalid password change error
- `HIDAS20102` — Invalid current password

**Client IDs (unchanged in v5.5.6):**
- HondaLink Android: `HondaLinkAndroidApp0074` (`businessId: HONDALINK CONNECT`, `systemId: com.honda.hondalink.cv_android`)
- MQTT Broker: `am7ptks1rwalc-ats.iot.us-east-2.amazonaws.com` (Authorizer: `CPSD-IOT-CustAuthorizer-prod`)

### PIN Management

| Action | Method | Full Path |
|---|---|---|
| Update PIN | PUT | `/REST/NGT/PinManagement/UpdatePinService/1.0/` |
| Enrollment PIN | POST | `/REST/NGT/EnrollmentPIN/1.0/{VIN}` |

### CIG Command Results (Polling)

| Action | Method | Full Path |
|---|---|---|
| Get CIG Results | GET | `/REST/NGT/CIG/{eng}/results/{cigServiceRequestId}` |
| Get Dashboard Results | GET | `/REST/NGT/CIG/dbd/results/{cigServiceRequestId}` |
| Get Charge Result | GET | `/REST/NGT/getChargeResult/1.0/{command}/{cigServiceRequestId}` |
| Get Climate Result | GET | `/REST/NGT/getClimateResult/1.0/{command}/{cigServiceRequestId}` |

### Notifications

| Action | Method | Full Path |
|---|---|---|
| Register Push Token | POST | `/REST/NGT/NE/pushToken/2.0/` |
| Update Push Token | PUT | `/REST/NGT/NE/pushToken/2.0/` |
| CIG Notification | POST | `/REST/NGT/CIGNotification/1.0/{sxmId}/{device}` |
| Get Preferences | GET | `/REST/NGT/NS/preference/{device_id}` |
| Update Preferences | PUT | `/REST/NGT/NS/preference/{preference_id}` |

---

## MQTT Shadow Topics

All topics follow the pattern:
```
$aws/things/thing_{VIN}/shadow/name/{SHADOW_NAME}/{action}
```

| Shadow Name | Used For |
|---|---|
| `DASHBOARD_ASYNC` | Dashboard data updates |
| `ENGINE_START_STOP_ASYNC` | Climate / engine start & stop confirmation |
| `CHARGEMANAGEMENT_TARGETCHARGELEVEL_ASYNC` | Charge target confirmation |
| `CARFINDER_HORN_LIGHT_ASYNC` | Light/horn command confirmation |
| `CARFINDER_LOCATION_ASYNC` | Vehicle locator results |
| `CHARGEMANAGEMENT_STOPFASTCHARGE_ASYNC` | Stop fast charge confirmation |
| `CHARGEMANAGEMENT_PREPFASTCHARGE_ASYNC` | Battery fast-charge preconditioning start |
| `CHARGEMANAGEMENT_CANCELPREPFASTCHARGE_ASYNC` | Battery fast-charge preconditioning cancel |
| `CHARGEMANAGEMENT_SETCHARGEPOWERLEVEL_ASYNC` | Set charge power level |
| `CHARGEMANAGEMENT_GETCHARGEPOWERLEVEL_ASYNC` | Get charge power level |
| `CHARGEMANAGEMENT_GETPROFILE_ASYNC` | Get charge profile |
| `CHARGEMANAGEMENT_UPDATEPROFILE_ASYNC` | Update charge profile |
| `CHARGEMANAGEMENT_PREFERREDCHARGETIMES_ASYNC` | Preferred charge times |
| `CHARGE_ASYNC` | Charge start/stop confirmation |
| `CHARGE_LEVEL_ASYNC` | Charge level confirmation |
| `CHARGE_SCHEDULE_ASYNC` | Charge schedule confirmation |
| `COMMUTESCHEDULE_GET_ASYNC` | Get commute schedule |
| `COMMUTESCHEDULE_SET_ASYNC` | Set commute schedule |
| `HOMELOCATION_SET_ASYNC` | Set home charging location |
| `HOMELOCATION_REMOVE_ASYNC` | Remove home charging location |
| `HOMELOCATION_STATUS_ASYNC` | Home charging location status |
| `CLIMATE_ASYNC` | Climate setting changes |
| `CLIMATE_SETTING_ASYNC` | Climate setting preferences |
| `TEMPERATURE_ASYNC` | Idle cabin temperature query |
| `GEOFENCE_ASYNC` | Geofence updates |
| `SPEED_ALERT_ASYNC` | Speed alert updates |
| `POI_ASYNC` | Send destination / POI |
| `GDO_DEVICE_STATE_ASYNC` | Garage door opener state |
| `GDO_SUBSCRIPTION_ASYNC` | Garage door opener subscription |
| `DATA_WIPE_ASYNC` | Remote data wipe |
| `ENROLLMENT_PROVISIONING_STATUS_ASYNC` | Vehicle enrollment provisioning status |
| `PPP_INIT_ASYNC` | Provisioning / pairing init |

Actions: `/update`, `/update/documents`, `/get`, `/get/accepted`

---

## CIG Polling Manager

The core command execution path uses:
```
POST /REST/NGT/CIG/{pathParam}/async/{command}
GET  /REST/NGT/CIG/{pathParam}/results/{cigServiceRequestId}
```

Known `pathParam` + `command` combinations:

| pathParam | command | Description |
|---|---|---|
| `eng` | `srt` | Engine/Climate Start |
| `eng` | `sop` | Engine/Climate Stop |
| `lk` | `alk` | Door Lock (All Lock) |
| `lk` | `dulk` | Door Unlock |
| `cfhl` | `lgt` | Flash Lights |
| `cfhl` | `hrn` | Honk Horn |
| `cfhl` | `sop` | Stop Light/Horn |
| `cfl` | (empty) | Car Finder / Locate |
| `dbd` | (empty) | Dashboard Request |
| `gefe` | (async) | Geofence |
| `vehiclelocaterAsync` | (empty) | Vehicle Locator (async) |
| `IdleCabinTemperature` | (empty) | Cabin Temperature Query |
| `spal` | (async) | Speed Alert |
| `wph` | (async) | WiFi Hotspot |
| `pi` | (async) | Parked In (location) |

---

*Verified and updated from HondaLink v5.5.6 (versionCode 487) APK analysis on 2026-12-19 (originally generated from v5.0.54 on 2026-02-24).*
