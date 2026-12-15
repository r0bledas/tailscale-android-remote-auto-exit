# Tailscale Android Remote & Auto-Exit

A lightweight, privacy-conscious Android app built for **stock, unrooted GrapheneOS / Android** that combines:
1. **Customizable Auto-Exit Node Automation** — defaults to **Run This Device as Exit Node** (automatically connects/disconnects Tailscale VPN so your Android/GrapheneOS device serves as an exit node when your rules match), with an optional mode to connect to a remote exit node. Trigger on any combination of **Wi-Fi**, **Cellular / Mobile Data**, **Require Charging**, and **Minimum Battery %** (0–100%), with an optional **grace period** (0–120 min).
2. **Tailscale-Only Web Control Panel** (`http://100.x.y.z:8765`) — bound strictly to your Tailscale IPv4 address (`100.64.0.0/10` on `tun0` / `TRANSPORT_VPN`), letting other devices on your tailnet inspect live telemetry and trigger practical Android actions with zero cloud dependencies.
3. **GrapheneOS Quick Settings Tile** — toggle Auto-Exit directly from the pull-down shade.

## Privacy & GrapheneOS Architecture
- **Tailscale-Only Socket Binding**: Although hosting a local HTTP server requires `android.permission.INTERNET`, [`TailscaleWebServer`](app/src/main/java/com/example/tailscaleautoexit/TailscaleWebServer.kt) refuses to bind to `0.0.0.0`, Wi-Fi, or cellular interfaces—it binds exclusively to the Tailscale VPN `100.64.0.0/10` IPv4 address and rejects non-Tailscale peer connections.
- **No Cellular CGNAT Confusion**: [`TailscaleNetworkUtils`](app/src/main/java/com/example/tailscaleautoexit/TailscaleNetworkUtils.kt) verifies `TRANSPORT_VPN` / `tun*` / `tailscale*` interfaces so carrier CGNAT `100.64.0.0/10` interfaces (`rmnet*`, `ccmni*`) are never mistaken for Tailscale.
- **Zero Background Outbound Traffic**: `android:usesCleartextTraffic="false"` is enabled and the self-contained dashboard (`assets/panel.html`) uses zero external CDNs, fonts, or third-party HTTP dependencies. The optional **Check for GitHub Update** button only contacts `api.github.com` over HTTPS when manually tapped.
- **No Location Permission**: Triggers on network transport types (`ACCESS_NETWORK_STATE`) without reading SSIDs or requesting Location access.
- **Event-Driven, Crash-Safe Tailscale Intents**: Communicates with `com.tailscale.ipn.IPNReceiver` (`CONNECT_VPN`, `DISCONNECT_VPN`, `USE_EXIT_NODE`), attaches the exit node as soon as the VPN tunnel comes up, and guards against clearing exit nodes on cold boot or when Tailscale VPN is down.

## Customizable Auto-Exit Trigger Rules
Configure your rules either in the Android app or remotely via the web panel:
- **Require Charging**: On/off (trigger only while plugged in, or on battery too).
- **Trigger on Wi-Fi**: On/off.
- **Trigger on Cellular / Mobile Data**: On/off (enable both Wi-Fi and Cellular to trigger on either; disable both to ignore network type).
- **Minimum Battery %**: `0–100%` (`0` = any level; re-evaluates live as battery percentage changes).
- **Per-Network Exit Node**: Optional Cellular exit node override (falls back to your primary exit node when blank) and auto-switches when transitioning between Wi-Fi and Cellular.
- **Grace Period**: `0–120` minutes before disabling the exit node when conditions end.

## Web Panel Features (`http://100.x.y.z:8765`)
- **Optional PIN Lock**: Constant-time verification (`X-Panel-Pin` / `Authorization: Bearer`) on all `/api/*` routes.
- **Live Telemetry**: Battery %, charge source (AC/USB/Wireless), temperature (°C), voltage (mV), health, Wi-Fi & Cellular state, Tailscale IP, and grace countdown.
- **Auto-Exit & VPN Controls**: Edit all trigger rules, switch exit nodes, set grace period, and trigger manual connect/disconnect.
- **Charge-Target Alert**: Local high-priority notification when battery reaches your target % (e.g., 80%) while charging. *(For hardware charge limiting on GrapheneOS, enable **Settings → Battery → Charging optimization**.)*
- **Find Phone (Ring)**: Plays your alarm tone + vibration with a **Stop Ringing** notification action.
- **Ringer Mode & Media/Volume**: Switch Normal / Vibrate / Silent, control media playback (`Prev`, `Play/Pause`, `Next`, `Stop`), and adjust Media / Ring / Alarm / Notification volumes.
- **Tailnet Clipboard Sync**: Push text or URLs directly into the phone's clipboard.
- **Push Notification / Link**: Send a clickable notification (`http://` or `https://` validated) to your phone.
- **File Drop → Downloads**: Drag-and-drop or upload files (up to 200 MB) straight into Android's `Downloads/` folder via `MediaStore` (no broad storage permission required).
- **Optional Termux SSH Toggle**: Start/stop `sshd` via Termux's `RunCommandService` intent (`com.termux.RUN_COMMAND`).

## Build & Setup
### Automated Builds (GitHub Actions)
Every push to `main` runs unit tests (`gradle testDebugUnitTest`) and builds a downloadable debug APK artifact (`tailscale-android-remote-auto-exit-debug-apk`) under the **Actions** tab.

### Local Build
```bash
gradle assembleDebug --no-daemon
```
Output: `app/build/outputs/apk/debug/app-debug.apk`

### GrapheneOS Setup
1. Install the APK and grant **Network** and **Notifications** permissions when prompted.
2. Set **App battery usage** to **Unrestricted** for both **Tailscale** and **Tailscale Android Remote & Auto-Exit** (**Settings → Apps → [App] → App battery usage**).
3. *(Optional)* Add the **Auto Exit** Quick Settings tile from the pull-down shade.
4. *(Optional for Silent Mode)* Tap **DND Access** in the app to grant Do Not Disturb access so the web panel can toggle Silent mode.
5. *(Optional for Termux SSH)* Install Termux (F-Droid or GitHub Releases), run `pkg install openssh`, add `allow-external-apps=true` to `~/.termux/termux.properties`, grant **Run commands in Termux environment** under **Settings → Apps → Tailscale Android Remote & Auto-Exit → Permissions → Additional permissions**, and set Termux battery usage to **Unrestricted**.
6. **Approve your exit node in Tailscale Admin**: Open `https://login.tailscale.com/admin/machines` → `...` on your exit node → **Edit route settings** → enable **Use as exit node** (and ensure tailnet ACLs allow `autogroup:internet:*`).
7. Connect Tailscale on your phone, enable the Web Panel (and optionally set a PIN), and open the displayed `http://100.x.y.z:8765` URL from another device on your tailnet.
