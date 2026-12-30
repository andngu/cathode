# Cathode Bridge — Native Android TV APK

Native Kotlin Android TV `AccessibilityService` with an embedded Ktor CIO HTTP & WebSocket server, targeting **Onn 4K Pro Google TV** (Android TV 12–14 / API 30+).

## Features

- **Accessibility Tree (`GET /tree`)**: Returns a bounded flat JSON array of screen nodes (`id`, `label`, `role`, `clickable`, `focusable`, `focused`, `visible`, `bounds`, and `range` for sliders).
- **Stale-Safe Actions (`POST /action`)**: Executes `focus` (`ACTION_FOCUS`), `click` (`ACTION_CLICK`), atomic `focus_and_click` (returning `{"ok": ..., "focused": ...}`), or `set_progress` only against live, refreshed, window-verified handles from the active snapshot.
- **App Launch (`POST /launch`)**: Opens an installed app by package ID.
- **Media (`GET /playback`, `POST /seek`)**: Reads and seeks the active media session. This needs notification access.
- **Screenshots (`GET /screenshot?max_width=...`)**: Captures the TV display via `AccessibilityService.takeScreenshot()` (API 30+), optionally downscaling proportionally and encoding as JPEG Base64.
- **Live Events (`WS /events`)**: Streams bounded, real-time JSON events for `TYPE_WINDOW_STATE_CHANGED`, `TYPE_WINDOW_CONTENT_CHANGED`, and `TYPE_VIEW_FOCUSED`.
- **Minimal Foreground Service Notification**: Keeps the active accessibility bridge resilient on Android TV 12–14 using `FOREGROUND_SERVICE_SPECIAL_USE` and a silent, low-priority ongoing notification.
- **TV-Compatible Provisioning**: Complete D-pad-navigable 10-foot `SetupActivity` (Google TV Leanback launcher) plus optional ADB-only headless provisioning (`ProvisionReceiver`).

## Security Defaults & Design

- **Fail-Closed by Default**: Fresh installs do **not** have a Bearer token and do **not** start any network listener until explicitly provisioned and enabled.
- **Bearer authentication** on the configured Bridge port covers every HTTP route and WebSocket upgrade (including unknown paths and `PUT /launcher/feed`). The server checks `Authorization: Bearer <token>` in constant time via SHA-256 + `MessageDigest.isEqual`.
- **Launcher access** uses a separate read-only listener at `127.0.0.1:8766`. Local apps can read titles, progress and artwork without a token. Deep links and macros remain private. Only an app signed with the Bridge certificate can request resume by card ID. See [launcher setup](launcher/README.md).
- **Encrypted Secret Storage**: Bearer tokens (minimum 32 printable ASCII characters; generated tokens are 256-bit `SecureRandom` URL-safe Base64) are encrypted at rest with **AndroidKeyStore AES-256-GCM** and excluded from Android backups (`allowBackup="false"`, `backup_rules.xml`, `data_extraction_rules.xml`). Tokens are never written to logcat.
- **Explicit Private Bind Addresses Only**:
  - Default host is `127.0.0.1` (loopback), default port is `8765`.
  - Allowed bind targets are strictly validated numeric IP literals:
    - Loopback: `127.0.0.0/8`, `::1`
    - Tailscale / CGNAT: `100.64.0.0/10`, `fd7a:115c:a1e0::/48`
    - Private LAN: `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `fc00::/7`
  - **Blocked**: Wildcards (`0.0.0.0`, `::`, `*`), hostnames, public routable IPs, multicast, broadcast, link-local, and IPv4-mapped IPv6 addresses.
  - The server verifies the configured IP is currently assigned to an active local interface before binding and never falls back to a wildcard socket. If the interface is not yet up (e.g., Tailscale starting after TV boot), the service waits and binds automatically when that exact IP appears.
- **ADB Provisioning Isolation**: `ProvisionReceiver` is guarded by `android.permission.DUMP` (`signature|privileged|development`), which is held by `com.android.shell` (ADB) and unavailable to normal third-party apps.

## API Contract

All requests MUST include:

```http
Authorization: Bearer <your-token>
```

Unauthorized requests to any route (including WebSocket upgrades) return `401 Unauthorized` with `WWW-Authenticate: Bearer realm="cathode-bridge"` and `{"error":"unauthorized"}`.

### `GET /tree`

Returns a flat JSON array of accessibility nodes from the current active window (bounded to 500 nodes, depth 32):

```json
[
  {
    "id": "g1-n0",
    "label": "YouTube",
    "role": "button",
    "clickable": true,
    "focusable": true,
    "focused": true,
    "visible": true,
    "bounds": [120, 400, 420, 580]
  }
]
```

### `GET /tree?after_key=true`

Returns the same full tree and replaces the previous snapshot. On Android 13 and newer the hint requests a depth-first batch of descendants before the traversal starts. This helps when the request arrives before the focus event. The Bridge also uses this strategy for 350 ms after a focus or window transition. On a settled screen it uses Android’s normal root lookup. On Android 13 and newer, the Bridge also requests descendants as it reaches each child beyond the initial batch. If a batched lookup fails or returns no child, it retries the ordinary lookup. Neither path reuses a previous response.

### `GET /tree?focus=true`

Read only Android’s current input focus. This returns the same array format with at most one visible node, or an empty array if focus is unavailable. Like a full tree read, it replaces the node registry and expires prior IDs. The Bridge excludes its own provisioning UI. Older versions ignore the query, so clients must still filter for a unique focused node.

### `POST /action`

Request body (max 4 KB):

```json
{
  "id": "g1-n0",
  "action": "focus"
}
```

Valid `action` values: `"focus"`, `"click"`, `"focus_and_click"`, or `"set_progress"` with a numeric `value`. `"focus_and_click"` also returns `"focused": true|false` when enabled.

Response:

```json
{
  "ok": true
}
```

- Returns `{"ok": false}` (HTTP `200`) if the node ID is unknown, expired (>30s TTL), invalidated by a window change, detached (`refresh() == false`), disabled, or fails to execute.
- Returns `{"ok": false}` (HTTP `400`) on malformed JSON, blank `id`, unsupported `action`, or `set_progress` without a finite `value`.
- Returns `{"ok": false}` (HTTP `413`) if the body is over 4 KB. `/launch` and `/seek` have the same limit.

### `POST /launch`

Opens an app by package ID. Deep links aren't accepted. Returns `{"ok": true}` or `{"ok": false}`.

```json
{
  "target": "com.google.android.youtube.tv"
}
```

### `GET /playback`

Returns the active media session. `available` is `false` without notification access. `state` is `playing`, `paused`, `buffering`, `stopped` or `idle`. `title` and `packageName` can be missing.

```json
{
  "available": true,
  "state": "playing",
  "playing": true,
  "positionMs": 90500,
  "durationMs": 3000000,
  "title": "Example title",
  "packageName": "com.example.tv"
}
```

### `POST /seek`

Seeks the active media session to a position of 0 or more. Returns `{"ok": true}` or `{"ok": false}`.

```json
{
  "positionMs": 120000
}
```

### `GET /screenshot?max_width=<int>`

Query parameter:
- `max_width` (optional): positive integer `1..3840`. Downscales proportionally if the capture is wider than `max_width` (never upscales).

Response (`200 OK`):

```json
{
  "data": "<base64-encoded-jpeg>",
  "mimeType": "image/jpeg"
}
```

Error responses:
- `400 Bad Request`: invalid `max_width`
- `429 Too Many Requests`: Android's `takeScreenshot` rate limit (~1 capture/second) triggered
- `503 Service Unavailable`: capture timed out, permission missing, or window cannot be captured

### `WS /events`

Authenticated WebSocket endpoint streaming newline-independent JSON text frames for:
- `TYPE_WINDOW_STATE_CHANGED`
- `TYPE_WINDOW_CONTENT_CHANGED` (coalesced per package/window to at most once per 16ms)
- `TYPE_VIEW_FOCUSED`
- `TYPE_PLAYBACK_CHANGED` (coalesced per package/state to at most once per 50ms)

Example message:

```json
{
  "type": "TYPE_VIEW_FOCUSED",
  "timestampMs": 1735412345678,
  "packageName": "com.google.android.apps.tv.launcherx",
  "className": "android.widget.FrameLayout",
  "windowId": 42,
  "text": "YouTube",
  "contentDescription": "YouTube"
}
```

### Quick Verification with `curl` / `websocat`

```bash
export BRIDGE_URL="http://100.x.y.z:8765"
export BRIDGE_TOKEN="<your-token>"

# Accessibility tree
curl -sS -H "Authorization: Bearer $BRIDGE_TOKEN" "$BRIDGE_URL/tree"

# Focus a node
curl -sS -X POST \
  -H "Authorization: Bearer $BRIDGE_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"id":"g1-n0","action":"focus"}' \
  "$BRIDGE_URL/action"

# Screenshot scaled to max width 960px
curl -sS -H "Authorization: Bearer $BRIDGE_TOKEN" \
  "$BRIDGE_URL/screenshot?max_width=960"

# Event stream
websocat -H="Authorization: Bearer $BRIDGE_TOKEN" "ws://100.x.y.z:8765/events"
```

## Build & Unit Tests

Requirements:
- **JDK 17** (`JAVA_HOME` pointing to a full JDK with `javac`)
- **Android SDK** (`ANDROID_HOME` with `platforms;android-35` and `build-tools;35.0.0`)

From `android/`:

```bash
# Run JVM unit tests (BindAddressValidator, TokenGenerator, BearerAuth, RoleMapper, NodeRegistry, EventHub, BridgeHttpServer)
./gradlew testDebugUnitTest

# Build debug APK
./gradlew assembleDebug
# Output: android/app/build/outputs/apk/debug/app-debug.apk

# Run Android Lint
./gradlew lintDebug
```

## Onn 4K Pro Google TV Installation & Provisioning

### 1. Sideload the APK

```bash
adb connect <ONN_TV_LAN_IP>:5555
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

### 2. Enable the Accessibility Service

**Option A — Using the TV Remote:**
1. Open **Cathode Bridge** from the Google TV Apps row.
2. Select **Accessibility Settings** → **Cathode TV Bridge** → **Enable**.

**Option B — Using ADB:**
```bash
# Preserve any existing accessibility services.
SVC=dev.cathode.bridge/dev.cathode.bridge.accessibility.CathodeAccessibilityService
CURRENT=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
case ":$CURRENT:" in
    *":$SVC:"*) ;;
    ::|:null:) adb shell settings put secure enabled_accessibility_services "$SVC" ;;
    *) adb shell settings put secure enabled_accessibility_services "$CURRENT:$SVC" ;;
esac
adb shell settings put secure accessibility_enabled 1
```

### 3. Allow Playback Control

`/playback` and `/seek` need notification access. `cathode-setup.sh` grants it, or use ADB:

```bash
adb shell cmd notification allow_listener \
  dev.cathode.bridge/dev.cathode.bridge.media.CathodeMediaListenerService
```

### 4. Provision Bind Address & Bearer Token

**Option A — Using the TV Remote (no ADB required):**
1. Open **Cathode Bridge** on the TV.
2. Select **Generate New Token** (256-bit random token), copy it into Cathode, then select **Hide Token**.
3. Pick your explicit **Tailscale** (`100.x.y.z`, recommended) or **Private LAN** (`192.168.x.x` / `10.x.x.x`) interface from the auto-discovered list.
4. Adjust the port if needed (default `8765`).
5. Select **Start Bridge Server**.

**Option B — Headless ADB Provisioning:**
```bash
# Generate a 256-bit token locally on your workstation:
TOKEN=$(openssl rand -hex 32)

# Provision explicit Tailscale or private LAN IP + token + enable server:
adb shell am broadcast \
  -n dev.cathode.bridge/.config.ProvisionReceiver \
  -a dev.cathode.bridge.ACTION_PROVISION \
  --es host 100.x.y.z \
  --ei port 8765 \
  --es token "$TOKEN" \
  --ez enable true
```

To generate a token directly on the TV without passing it on the `adb shell` command line, use `--ez generate_token true` instead of `--es token ...` and reveal it once in `SetupActivity`. To revoke the token and stop the server via ADB, pass `--ez clear_token true`.

## Exact Limitations & Operational Notes

1. **Transport Encryption**: The embedded Ktor server speaks HTTP/WS (not HTTPS/WSS) to avoid self-signed certificate pinning complexity on TVs. **Strongly prefer binding to your Tailscale IP (`100.64.0.0/10`)** so WireGuard encrypts and authenticates transport end-to-end, or bind to `127.0.0.1` and forward over `adb forward tcp:8765 tcp:8765`.
2. **Android `takeScreenshot()` Rate Limit**: Android throttles `AccessibilityService.takeScreenshot()` to roughly 1 request per second; faster polling returns HTTP `429`.
3. **DRM / `FLAG_SECURE` Content**: On Onn 4K Pro Google TV, Widevine L1 video surfaces (Netflix, Disney+, Prime Video, etc.) and `FLAG_SECURE` windows render as black regions or return HTTP `503` from `takeScreenshot()`.
4. **Non-Standard TV UI Toolkits**: Apps using custom OpenGL/Vulkan engines or minimal accessibility semantics may expose partial node trees or ignore `ACTION_FOCUS` / `ACTION_CLICK`.
5. **Bounded Snapshot Semantics**: `NodeRegistry` holds only the latest snapshot (max 500 nodes, depth 32, 30-second TTL) and invalidates immediately on `TYPE_WINDOW_STATE_CHANGED`. Stale IDs safely return `{"ok": false}` — callers should re-fetch `GET /tree` after navigation.
6. **Bounded Event Fan-Out**: Up to 8 concurrent `WS /events` clients are allowed; each client has a 32-message drop-oldest buffer and 15s ping / 30s timeout keepalive, and `TYPE_WINDOW_CONTENT_CHANGED` is coalesced to 16ms per `(packageName, windowId)`.
7. **Onn 4K Pro / Google TV Power Management**: On Android TV 14, disabling battery optimization for `dev.cathode.bridge` (`adb shell dumpsys deviceidle whitelist +dev.cathode.bridge`) can prevent idle doze throttling during long automation sessions.
8. **Hardware Verification**: Automated verification in this repository covers JVM unit tests, full Gradle debug APK compilation, and Android Lint; on-device runtime testing against a physical Onn 4K Pro Google TV must be performed manually after sideloading.
