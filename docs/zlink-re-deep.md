# Deep Z-Link (`com.zjinnova.zlink` 5.5.8) Reverse Engineering

Written 2026-12-10. Companion to [docs/zlink.md](zlink.md) and [docs/nav-integration-research.md](nav-integration-research.md).

**Sources inspected (static analysis only, no live device/adb):**
- `dump/src/zlink/resources/lib/armeabi-v7a/libzjL10001.so` (unstripped `.dynsym` ARMv7 native engine)
- `dump/src/zlink/resources/lib/armeabi-v7a/libzlink_core.so` (JNI config/property bridge `ZlinkCore`)
- `dump/src/zlink/resources/AndroidManifest.xml` & `assets/cnf_vendor_nuoweida.yaml`
- `dump/device/dumpsys_activity.txt` & `dump/device/getprop.txt` (live runtime BroadcastReceivers & properties)
- `dump/src/services/sources/android/net/ip/IpServer.java` (head unit's Android 10 SoftAP IP allocator)
- `dump/src/{kernel,btphone,com.nwd.setting.service}/` (vendor broadcast callers)

---

## 1. All `REQ_SPEC_FUNC_CMD` / `specFuncCode` Values

Broadcast format: action `com.zjinnova.zlink`, package `com.zjinnova.zlink`, extras `command="REQ_SPEC_FUNC_CMD"`, `specFuncCode=<int>`.

The Java APK serializes the key event into `zj__key__key_event` over its local control socket (`127.0.0.1:1777`) -> `0x097224` -> `hal_key_event` (`0x07b320`), which dispatches by active `link_type`:
- `link_type == 4 || 8` (Android Auto wired/wireless) -> **`0x07ab60`**
- `link_type == 1 || 2` (CarPlay wired/wireless) -> **`0x07a908`**

### 1.1 Special Z-Link Codes (`1500+`)

| `specFuncCode` | Hex | Android Auto (`0x07ab60`) | CarPlay (`0x07a908`) | Launcher Use |
|---|---|---|---|---|
| **1500** | `0x5dc` | `AA_key_event(84 = KEYCODE_SEARCH)` | Siri (`0x7a500`) | **Trigger Google Assistant / Voice** |
| **1501** | `0x5dd` | `Send_InputReport_Relative(-1)` (on press) | Knob CCW (`0x7a520`) | **Rotary / scroll wheel left/up** |
| **1502** | `0x5de` | `Send_InputReport_Relative(+1)` (on press) | Knob CW (`0x7a58c`) | **Rotary / scroll wheel right/down** |
| **1504** | `0x5e0` | `AA_key_event(0x10002 = AA_KEYCODE_NAVIGATION)` | `CarPlayRequestUI_map` (`0xd8fc0`) | **Jump to AA Navigation screen** |
| **1505** | `0x5e1` | `AA_key_event(0x10004 = AA_KEYCODE_TEL)` | `CarPlayRequestUI_mobilephone` (`0xd9014`) | **Jump to AA Phone screen** |
| **1506** | `0x5e2` | `AA_key_event(0x10001 = AA_KEYCODE_MEDIA)` | `CarPlayRequestUI_music` (`0xd9068`) | **Jump to AA Media screen** |
| **1507** | `0x5e3` | `AA_key_event(0x10001 = AA_KEYCODE_MEDIA)` | `CarPlayRequestUI_nowplaying` (`0xd90bc`) | **Jump to AA Media / Now Playing** |
| **1509** | `0x5e5` | `AA_key_event(3 = KEYCODE_HOME)` | *(not handled)* | **Jump to AA Home screen** |

*(Note: on the `zonghengtd` platform only, `hal_key_event` remaps `21/22` to `1501/1502` and `71/72` to `21/22`; this unit's channel is `nuoweida` (`ro.board.platform=ceres`), so no remapping occurs.)*

### 1.2 Pass-Through Android KeyCodes (Android Auto)

In `0x07ab60` (at `0x07ac9c`), **every `specFuncCode` not in the table above is passed directly to `AA_key_event(keycode, action)`** -> `Send_InputReport_key` (`0x0afeec`).

In `send_ServiceDiscoveryResponse`, `InputSourceService` (`0x0ad614`) advertises **279 supported keycodes** (array at `0x2dcd70`, length `0x117`):
- All standard Android `KeyEvent` codes **`1..271`**, including:
  - `3` (`HOME`), `4` (`BACK`), `5` (`CALL` — answer), `6` (`ENDCALL` — hang up/reject)
  - `19`/`20`/`21`/`22`/`23` (`DPAD_UP`/`DOWN`/`LEFT`/`RIGHT`/`CENTER`), `66` (`ENTER`)
  - `84` (`SEARCH` — voice), `85` (`MEDIA_PLAY_PAUSE`), `87` (`MEDIA_NEXT`), `88` (`MEDIA_PREVIOUS`), `126` (`MEDIA_PLAY`), `127` (`MEDIA_PAUSE`)
- AA extended keycodes **`0x10000..0x10007`** (`65536..65543`: `MEDIA=0x10001`, `NAVIGATION=0x10002`, `RADIO=0x10003`, `TEL=0x10004`, etc.).

**What is NOT a `specFuncCode`:** Night mode sync, disconnect, reverse-camera hide, and show/hide app are handled by **dedicated broadcast actions** (Section 4), not `REQ_SPEC_FUNC_CMD`.

---

## 2. Android Auto Protocol (AAP) Channels & Local IPC in `libzjL10001.so`

### 2.1 Complete AAP Service Discovery Table (`send_ServiceDiscoveryResponse` @ `0x0adcd8`)

Z-Link advertises head unit `"Desktop Head Unit"` / `"ZJ"` / `"zlink3"` and registers **11 channels** (9 unconditionally + 2 gated on `is_hud_enable()` @ `0x09c580`):

| Ch | Builder | AAP Service | Registered | Notes / Disassembly Evidence |
|---|---|---|---|---|
| 0 | *(control)* | Control (`AA_control_message_handle` @ `0x0b4750` -> `0x0b4294`) | Always | Handles `VERSION_RESPONSE`, `ENCAPSULATED_SSL`, `SERVICE_DISCOVERY_REQUEST`, `AUDIO_FOCUS_REQUEST_NOTIFICATION` (tracks ducking via `AA_duck_state_set`), `VOICE_SESSION_NOTIFICATION` (re-emitted as `SIRI_ON`/`SIRI_OFF`), `NAVI_FOCUS_REQUEST_NOTIFICATION` (log only), `PING_REQUEST`, `BYEBYE_REQUEST`. |
| 1 | `0x0ad614` | `InputSourceService` | Always | Touchscreen + 279 keycodes (`1..271`, `0x10000..0x10007`) + relative rotary events (`Send_InputReport_Relative` @ `0x0afd54`). |
| 2 | `0x0acf00` | `SensorSourceService` | Always | Registers **3 sensors** (`0x0ace38`): `13` (`DRIVING_STATUS_DATA`), `3` (`SPEED`), `10` (`NIGHT_MODE`). `AA_sensor_message_handle` (`0x0b657c`) replies with: driving status (`0x0af104`), **hardcoded `speed=0`** (`Send_Sensor_speed` @ `0x0af2a4`), and `get_night_mode()` (`Send_Sensor_night_mode` @ `0x0af418`). **No GPS, compass, RPM, or gear sensor.** |
| 3 | `0x0ad0ac` | `MediaSinkService` (Video) | Always | Video projection (`AA_video_message_handle` @ `0x0b4e24`). |
| 4 | `0x0ad688` | `MediaSourceService` (Mic) | Always | Microphone input (`AA_mic_message_handle` @ `0x0b6af4`). |
| 5 | `0x0ad1dc` | `MediaSinkService` (Main Audio) | Always | Media audio (`AA_main_audio_message_handle` @ `0x0b58d4`). |
| 6 | `0x0ad4c8` | `MediaSinkService` (Guidance Audio) | Always | Nav TTS / voice prompts (`AA_navi_audio_message_handle` @ `0x0b60b8`). |
| 7 | `0x0ad388` | `MediaSinkService` (System Audio) | Always | UI/notification sounds (`AA_system_audio_message_handle` @ `0x0b64a0`). |
| 8 | `0x0ad7c0` | `BluetoothService` | Always | Pairing/auth (`AA_bluetooth_message_handle` @ `0x0b6f2c`). |
| 9 | `0x0adc48` | `MediaPlaybackStatusService` | **`is_hud_enable()`** | Sends types `4` & `5` to port 1555 (`AA_media_status_message_handle` @ `0x0b74dc`). |
| 10 | `0x0adbe8` | `NavigationStatusService` | **`is_hud_enable()`** | `minimum_interval_ms = 500` (`0x1f4`), `type = ENUM (2)`. Sends types `2`, `3`, `32` to port 1555 (`AA_navi_status_message_handle` @ `0x0b73a8`). |
| 11 | `0x0adc90` | `PhoneStatusService` | **Always** | Registered even **without** the HUD patch! Sends type `1` (`PhoneStatus`: call state, caller name/number/thumbnail, signal) to port 1555 (`AA_phone_state_message_handle` @ `0x0b71a4` -> `PhoneStatus_handle` @ `0x0b1e24`). |

**Unregistered AAP services:** Protobuf descriptors for `VendorExtensionService`, `MediaBrowserService`, `RadioService`, `GenericNotificationService`, and `WifiProjectionService` are compiled into `libzjL10001.so` (from the standard AAP `.proto`), but **none of them are instantiated in `send_ServiceDiscoveryResponse` or have message handlers**.

### 2.2 Complete Local Socket & Provider Audit

Every `FoxServerInit` (`0x0a7148`) and `FoxClientConnect` (`0x0a7754`) call in `libzjL10001.so`:

| Endpoint | Direction | Address / Port | Purpose & Queryability |
|---|---|---|---|
| `Metadata_loop` (`0x09ff5c`) | Server (`0.0.0.0`) | TCP **`1555`** (`0x613`) | **Strictly one-way push.** `0x09ff00` loops `RecvFromClient(fd, buf, 256)` and **discards all incoming bytes**, using `ret <= 0` solely to detect disconnect. No query or subscription protocol exists. |
| `dashboard_loop` (`0x0a0230`) | Server (`0.0.0.0`) | TCP **`7722`** (`0x1e2a`) | CarPlay instrument-cluster video stream only (`libzlink_dashboard_video_data_send`). |
| `AA_transfer_start` (`0x0a9334`) | Server (`0.0.0.0`) | TCP **`10980`** (`0x2ae4`) | Wireless Android Auto AAP transport (phone connects here). |
| `ControlPthread` (`0x09a524`) | Client -> APK | TCP `127.0.0.1:1777` (`0x6f1`) | Internal APK <-> native control channel (key events, night mode, AP info, focus, stop). |
| Video / Audio / BT sockets | Client -> APK / BT | Local TCP & Unix sockets | Internal media/BT plumbing (`StartVideoPthread`, `StartAudioPthread`, `HU_BT`, `Apk_BT`, `zbt`). |
| ContentProviders (`AndroidManifest.xml`) | — | — | `FileProvider` and `InitContentProvider` are `exported=false`. Only `com.tencent.mid.api.MidProvider` is exported (analytics). **No queryable metadata provider exists.** |

---

## 3. Wireless Android Auto Hotspot & Phone Reachability

### 3.1 How Wireless AA Establishes the Wi-Fi Link

1. **SoftAP IP allocation on this head unit (`dump/src/services/sources/android/net/ip/IpServer.java:69, 327-388`):**
   - When Z-Link brings up SoftAP (`mInterfaceType == 0`), Android 10's `IpServer.getRandomWifiIPv4Address()` takes `WIFI_HOST_IFACE_ADDR` (`"192.168.43.1"`) and **randomizes the 4th octet** (excluding `0`, `1`, `255`; fallback `42`), configuring **`192.168.43.<random>/24`** and starting DHCP on `192.168.43.0/24`.
   - **Important:** The head unit's SoftAP IP is **not** fixed to `192.168.43.1` — it changes on every SoftAP start within `192.168.43.2..254`.
2. **Z-Link IP discovery (`0x0b36f0` called by `AA_wait_wifi_ready` @ `0x0b3b48`):**
   - Queries `zlink_get_ap_NIC_name()`, or falls back to probing `ap0`, `wlan1`, `wlan0` in order via `ioctl(SIOCGIFADDR)`.
3. **AAP TCP listener (`AA_transfer_start` @ `0x0a9330`):**
   - Calls `FoxServerInit(0x2ae4)` -> TCP **port `10980`**, bound to **`0.0.0.0`** (`INADDR_ANY`, verified at `0x0a721c`).
4. **Bluetooth RFCOMM bootstrap (`wireless_AA_auth_loop` @ `0x0b3d4c`):**
   - Sends `WifiVersionRequest` -> receives `WifiVersionResponse` -> sends `WifiStartRequest(ip="192.168.43.X", port=10980)` (`0x0b2858`) and `WifiInfoRespond(ssid, passphrase, bssid, ap_type=1, security=5/WPA2_PERSONAL)` (`0x0b2abc`).
   - Phone joins the head unit's SoftAP (`192.168.43.0/24`) and connects to `192.168.43.X:10980`.

### 3.2 Direct Phone Companion App Reachability

- **Yes, the phone can reach a `ServerSocket` in our launcher over the existing wireless AA Wi-Fi link** while keeping cellular data active for internet (because the SoftAP has no upstream internet, Android routes only `192.168.43.0/24` over Wi-Fi).
- **Zero-config IP discovery for the companion app:** Even though the head unit's last octet is randomized, the head unit is the phone's Wi-Fi **DHCP default gateway** (`ConnectivityManager.getLinkProperties(wifiNet).getRoutes()` -> default gateway = `192.168.43.X`, or `WifiManager.getDhcpInfo().gateway`). No mDNS or manual IP entry is needed.
- **No Z-Link firewall block on SoftAP:** Disassembling `add_iptables_protect` (`0x079038`) shows it **only** adds:
  ```sh
  /system/bin/iptables -I OUTPUT -p tcp --dport <z-link-port> -d 127.0.0.1 -j DROP
  ```
  It does **not** filter inbound traffic on the SoftAP interface (`ap0`/`wlan0`). (Still verify Android's default `netd` tether `INPUT` chain with a 30-second live `nc` test on the unit.)

---

## 4. Silent Background Connection Without UI Flash

### 4.1 Complete Broadcast & Service Interface (`dumpsys_activity.txt` + `AndroidManifest.xml`)

**Static Manifest Receivers (`AndroidManifest.xml:339-382`):**
- `StartupBroadcastReceiver` (`exported=true`, `directBootAware=true`):
  - `zjinnova.android.intent.action.START_DAEMON_SERVICE`
  - `zjinnova.intent.action.START_ZLINK_SERVICE`
  - `com.zjinnova.zlink`
  - `android.intent.action.LOCKED_BOOT_COMPLETED`
- `DaemonService` (`exported=true`, `stopWithTask=false`, foreground service):
  - Action: `zjinnova.android.intent.action.ZLINK_SERVICE`
  - Permission: `zjinnova.android.permission.ZLINK_SERVICE` (declared with **no `protectionLevel`**, i.e. normal permission — any app can declare `<uses-permission>` for it).
- `MediaButtonReceiver` (`android.intent.action.MEDIA_BUTTON`), `PhoneStateReceiver` (`android.intent.action.PHONE_STATE`).

**Dynamically Registered Receivers at Runtime (`dumpsys_activity.txt:1293-1311, 1519, 2686, 4058, 4431, 4660`):**

| Action | Purpose |
|---|---|
| `com.zjinnova.zlink` | Main command/status bus (`REQ_SPEC_FUNC_CMD`, etc.) |
| `com.zjinnova.zlink.action.OUT_DARK_START` / `OUT_DARK_STOP` | **Night mode sync!** Triggers `MESSAGE_START_NIGHT` / `MESSAGE_STOP_NIGHT` (`0x09aa64`/`0x09aa84`) -> `set_night_mode` (`0x099628`) -> `Send_Sensor_night_mode(1/0)` to Android Auto. |
| `com.zjinnova.zlink.action.DISCONNECT` | **Dedicated disconnect broadcast** registered on Z-Link's main receiver (untested live — candidate cleaner replacement for `stopTethering(0)`). |
| `com.zjinnova.zlink.action.ACTION_APP_SHOW` / `ACTION_APP_HIDE` | Show / hide Z-Link UI without killing the daemon. |
| `com.zjinnova.zlink.action.BACKCAR_START` / `BACKCAR_STOP` | Reverse-camera overlay hook (hides Z-Link video focus while keeping AA session alive). |
| `com.zjinnova.zlink.action.POWER_ON` / `POWER_OFF` | ACC sleep/wake (paired with `rw.zlink.hu.acc`: `"true"` = ACC OFF, `"false"` = ACC ON — verified in `BTManager.java:2865` and `ZlinkCore.isAccOn` @ `0x00afa4`). |
| `com.zjinnova.zlink.action.USB_IDLE` / `USB_OCCUPIED` | USB OTG arbitration. |
| `com.zjinnova.zlink.action.AA_PHONECALL_ON` / `AA_PHONECALL_OFF` | HFP call state sync from BT app. |
| `android.net.wifi.{WIFI_AP_STATE_CHANGED, WIFI_STATE_CHANGED, STATE_CHANGE}` | Hotspot & Wi-Fi state tracking. |

### 4.2 Keeping Wireless AA Silent in the Background

1. **Silent startup (no `MainActivity` flash):**
   - `wake_up_apk_server` (`0x096848`..`0x096ce4`) in `libzjL10001.so` itself wakes the APK via:
     `am broadcast -a zjinnova.android.intent.action.START_DAEMON_SERVICE --include-stopped-packages`
     (or `startForegroundService` on `zjinnova.android.intent.action.ZLINK_SERVICE`).
   - Sending `zjinnova.android.intent.action.START_DAEMON_SERVICE` explicitly to `com.zjinnova.zlink` ensures `DaemonService` + `BluetoothService` are running in the background **without ever starting `MainActivity`**.
2. **Why `Settings.System ZLINK_CONN_BG` didn't toggle Background Connection:**
   - Disassembling `ZlinkCore.isAllowBgConn` (`libzlink_core.so` @ `0x00b174`) proves Z-Link reads the system property **`rw.zlink.conn.bg`** (not `ZLINK_CONN_BG` or `persist.zlink.bgconn.state`), falling back to its private MMKV `AppPrefs` if `rw.zlink.conn.bg` is unset.
   - Similarly, `ZlinkCore.getDarkMode` (`0x00aa98`) reads **`rw.out.dark`** (currently `0` on this unit).
3. **What causes Z-Link to steal foreground focus:**
   - In `AA_video_cmd_handle` (`0x0b4c94`), whenever the phone sends `AA_VIDEO_FOCUS_REQUEST_NOTIFICATION` requesting projected focus (`VideoFocusRequestNotification_handle` returns `0`), `libzjL10001.so` calls `request_video_focus_on()` (`0x09ae58`, control message `0x304`), which tells the Java APK to bring `MainActivity` to the front.
   - When the user exits AA on the phone side (`VideoFocusRequestNotification_handle` returns `1`), it calls `request_background_send()` (`0x09b6a8`, control message `0x501`) to background Z-Link.
   - Because `ACTION_APP_HIDE` is registered directly on Z-Link's main receiver (`dumpsys_activity.txt:1309`), and `CONNECTED` / `MAIN_PAGE_SHOW` broadcasts are emitted immediately when Z-Link surfaces, the launcher can either send `com.zjinnova.zlink.action.ACTION_APP_HIDE` (needs one live test) or bring `HomeActivity` back to front if Z-Link auto-foregrounds when Background Connection is off.
