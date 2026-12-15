# Tailscale Auto Exit (GrapheneOS / Android)

A lightweight, privacy-conscious Android app built specifically for **stock, unrooted GrapheneOS** that:
1. **Automatically enables a Tailscale exit node** based on customizable trigger rules — choose any combination of **Wi-Fi**, **Cellular / Mobile Data**, **Require Charging**, and **Minimum Battery %** (0–100%), with an optional grace period (0–120 min) so brief disconnects don't flap your connection.
2. **Hosts a web control panel strictly on your Tailscale IPv4 address** (`100.64.0.0/10` on `tun0` / `TRANSPORT_VPN`), letting other devices on your tailnet inspect telemetry and trigger practical Android actions.

## Privacy & GrapheneOS Architecture
- **Tailscale-Only Socket Binding**: Although hosting a local HTTP server requires `android.permission.INTERNET`, [`TailscaleWebServer`](app/src/main/java/com/example/tailscaleautoexit/TailscaleWebServer.kt) refuses to bind to `0.0.0.0`, Wi-Fi, or cellular interfaces—it binds exclusively to the Tailscale VPN `100.64.0.0/10` IPv4 address and rejects non-Tailscale peer connections.
- **No Cellular CGNAT Confusion**: [`TailscaleNetworkUtils`](app/src/main/java/com/example/tailscaleautoexit/TailscaleNetworkUtils.kt) verifies `TRANSPORT_VPN` / `tun*` / `tailscale*` interfaces so carrier CGNAT `100.64.0.0/10` interfaces (`rmnet*`, `ccmni*`) are never mistaken for Tailscale.
- **Zero Outbound Traffic**: `android:usesCleartextTraffic="false"` is enabled and the self-contained dashboard (`assets/panel.html`) uses zero external CDNs, fonts, or third-party HTTP dependencies.
- **No Location Permission**: Triggers on *any* Wi-Fi transport (`ACCESS_NETWORK_STATE`) without reading SSIDs or requesting Location access.
- **Crash-Safe Tailscale Intents**: Communicates with `com.tailscale.ipn.IPNReceiver` (`CONNECT_VPN`, `DISCONNECT_VPN`, `USE_EXIT_NODE`) and guards against clearing exit nodes on cold boot or when Tailscale VPN is down.

## Web Panel Features (`http://100.x.y.z:8765`)
- **Optional PIN Lock**: Constant-time verification (`X-Panel-Pin` / `Authorization: Bearer`) on all `/api/*` routes.
- **Live Telemetry**: Battery %, charge source (AC/USB/Wireless), temperature (°C), voltage (mV), health, Wi-Fi state, Tailscale IP, and grace countdown.
- **Auto Exit & VPN Controls**: Toggle auto-exit, change target exit node, set grace period (0–120 min), and trigger manual connect/disconnect.
- **Charge-Target Alert**: Local high-priority notification when battery reaches your target % (e.g., 80%) while charging. *(For hardware charge limiting on GrapheneOS, enable **Settings → Battery → Charging optimization**.)*
- **Find Phone (Ring)**: Plays your alarm tone + vibration with a **Stop Ringing** notification action.
- **Ringer Mode & Media/Volume**: Switch Normal / Vibrate / Silent, control media playback (`Prev`, `Play/Pause`, `Next`, `Stop`), and adjust Media / Ring / Alarm / Notification volumes.
- **Tailnet Clipboard Sync**: Push text or URLs directly into the phone's clipboard.
- **Push Notification / Link**: Send a clickable notification (`http://` or `https://` validated) to your phone.
- **File Drop → Downloads**: Drag-and-drop or upload files (up to 200 MB) straight into Android's `Downloads/` folder via `MediaStore` (no broad storage permission required).
- **Optional Termux SSH Toggle**: Start/stop `sshd` via Termux's `RunCommandService` intent (`com.termux.RUN_COMMAND`).

## GrapheneOS Setup
1. **Build the APK**:
   ```bash
   gradle assembleDebug --no-daemon
   ```
   Output: `app/build/outputs/apk/debug/app-debug.apk`
2. **Install & Configure**:
   - Install the APK on your GrapheneOS device and grant the **Network** and **Notifications** permissions when prompted.
   - Set **App battery usage** to **Unrestricted** for both **Tailscale** and **Tailscale Auto Exit** (**Settings → Apps → [App] → App battery usage**).
   - *(Optional for Silent Mode)* Tap **DND Access** in the app to grant Do Not Disturb access so the web panel can toggle Silent mode.
   - *(Optional for Termux SSH)* Install Termux (F-Droid or GitHub Releases), run `pkg install openssh`, add `allow-external-apps=true` to `~/.termux/termux.properties`, grant **Run commands in Termux environment** under **Settings → Apps → Tailscale Auto Exit → Permissions → Additional permissions**, and set Termux battery usage to **Unrestricted**.
3. **Connect**:
   - Connect Tailscale on your phone, enable the Web Panel (and optionally set a PIN), and open the displayed `http://100.x.y.z:8765` URL from another device on your tailnet.
