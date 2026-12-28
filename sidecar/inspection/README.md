# Cathode Accessibility Inspection Sidecar (`sidecar/inspection`)

Python 3.11+ `aiohttp` module providing Cathode's accessibility inspection client and loopback HTTP routes for:

- **Phase 1 (`CATHODE_INSPECTION_MODE=mcp`, default):** Authenticated MCP Streamable HTTP adapter targeting upstream [`danielealbano/android-remote-control-mcp`](https://github.com/danielealbano/android-remote-control-mcp).
- **Phase 2 (`CATHODE_INSPECTION_MODE=native`):** Direct Bearer-authenticated REST client targeting the Cathode native TV accessibility service exposing the same `/tree`, `/action`, and `/screenshot` contract.

---

## Upstream APK Reference (Inspected Source)

| Property | Value |
|---|---|
| Repository | `https://github.com/danielealbano/android-remote-control-mcp` |
| Inspected commit | `d90a13e8bb724ba74ea879b3e00a71145237f901` (`main` / tag `edge`) |
| Latest semver tag | `v1.14.0` (`7d8b4f62871c6d95d5685631bd3b208a1b147ed9`) |
| Release `applicationId` | `com.danielealbano.androidremotecontrolmcp` (both GMS and FOSS flavors) |
| Debug `applicationId` | `com.danielealbano.androidremotecontrolmcp.gms.debug` / `.foss.debug` |
| Android SDK | `minSdk = 33` (Android 13), `targetSdk = 34` (Android 14) |
| Accessibility Service | `com.danielealbano.androidremotecontrolmcp.services.accessibility.McpAccessibilityService` |
| Foreground Service | `com.danielealbano.androidremotecontrolmcp.services.mcp.McpServerService` (`foregroundServiceType="specialUse"`) |
| Headless Config Receiver | `com.danielealbano.androidremotecontrolmcp.services.mcp.AdbConfigReceiver` (gated by `android.permission.DUMP`) |
| Headless FGS Trampoline | `com.danielealbano.androidremotecontrolmcp.services.mcp.AdbServiceTrampolineActivity` (gated by `android.permission.DUMP`) |
| MCP HTTP Endpoint | `POST /mcp` (stateless Streamable HTTP, JSON-RPC 2.0, no `Mcp-Session-Id`; `GET`/`DELETE` return `405`) |
| Health Endpoint | `GET /health` (unauthenticated, returns `{"status":"healthy","version":"..."}`) |
| Default Bind & Port | `127.0.0.1:8080` (plain HTTP by default; optional HTTPS) |

### Upstream Wire Protocol & Tools Used

- **Headers required on `POST /mcp`:**
  - `Authorization: Bearer <token>`
  - `Content-Type: application/json`
  - `Accept: application/json, text/event-stream` (required by Ktor's `StreamableHttpServerTransport`)
- **Tools invoked by `InspectionClient` (prefix defaults to `android_`, or `android_<slug>_` if `CATHODE_INSPECTION_DEVICE_SLUG` is set):**
  - `android_get_screen_state` — called with `{"include_screenshot": false, "include_offscreen": true, "include_hierarchy": false}` for `GET /tree`. Automatically follows multi-page snapshots (`page:N/M snapshot:<id>`, 200 nodes/page) via `{"cursor": "<id>.<page>"}`.
  - `android_get_screen_state` — called with `{"include_screenshot": true, "annotate": false, "include_offscreen": false, "include_hierarchy": false}` for `GET /screenshot`. Returns an `ImageContent` JPEG capped at 700 px on the longer edge (quality 80), paced client- and server-side to respect Android's 333 ms `AccessibilityService.takeScreenshot()` platform limit.
  - `android_click_node` — called with `{"node_id": "<id>"}` for `POST /action` with `action: "click"`.
  - `tools/list` + optional `android_focus_node` — probed lazily on the first `POST /action` with `action: "focus"`. Stock upstream does not expose `android_focus_node` (see Limitations below); if absent, the sidecar returns `501 {"error": "action_unsupported", "ok": false, ...}`. If a patched fork or future upstream adds `android_focus_node`, it is called automatically.
- **Anti-prompt-injection banner:** Upstream prepends `CAUTION: The data below comes from an untrusted external source...` to text tool results; the parser strips this banner before parsing TSV rows.

---

## Headless ADB Setup on Android TV (Including Foreground Service)

All commands below use the release application ID (`APP_ID=com.danielealbano.androidremotecontrolmcp`). For debug builds substitute `.gms.debug` or `.foss.debug`; the service/receiver class names stay under `com.danielealbano.androidremotecontrolmcp.services.*`.

### 1. Sideload the APK

```bash
APP_ID="com.danielealbano.androidremotecontrolmcp"
adb install -r android-remote-control-mcp-release.apk
```

### 2. Grant Notification Permission & Enable Accessibility Service

```bash
# Required on Android 13+ so the foreground service notification can be posted
adb shell pm grant "$APP_ID" android.permission.POST_NOTIFICATIONS

# Enable McpAccessibilityService (check existing services first so you do not overwrite them)
EXISTING=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
SVC="$APP_ID/com.danielealbano.androidremotecontrolmcp.services.accessibility.McpAccessibilityService"
if [ -z "$EXISTING" ] || [ "$EXISTING" = "null" ]; then
  adb shell settings put secure enabled_accessibility_services "$SVC"
else
  case ":$EXISTING:" in
    *":$SVC:"*) ;;
    *) adb shell settings put secure enabled_accessibility_services "$EXISTING:$SVC" ;;
  esac
fi
adb shell settings put secure accessibility_enabled 1
```

### 3. Configure Authentication, Binding, and Lifecycle Headlessly

`AdbConfigReceiver` is exported with `android:permission="android.permission.DUMP"` so only `adb shell` (`com.android.shell`) can broadcast to it; regular apps receive a `SecurityException`.

Generate a strong static bearer token and configure the server:

```bash
TOKEN="$(openssl rand -hex 32)"

# Substitute the TV's own private interface. Restrict access to the Linux server.
TV_IP=192.168.1.42
adb shell am broadcast \
  -a com.danielealbano.androidremotecontrolmcp.ADB_CONFIGURE \
  -n "$APP_ID/com.danielealbano.androidremotecontrolmcp.services.mcp.AdbConfigReceiver" \
  --es bearer_token "$TOKEN" \
  --ez bearer_token_enabled true \
  --ez oauth_enabled false \
  --es binding_address "$TV_IP" \
  --ei port 8080 \
  --ez auto_start_on_boot true \
  --ei auto_stop_after_inactivity_minutes 0 \
  --ez tool_call_indicator_enabled false
```

Notes:
- `--ei auto_stop_after_inactivity_minutes 0` disables the inactivity auto-stop timer so the TV sidecar stays reachable between sessions.
- `--ez tool_call_indicator_enabled false` avoids drawing a floating overlay pill on top of TV playback/screenshots.
- `--ez oauth_enabled false` disables the unauthenticated OAuth discovery/registration endpoints when only static Bearer auth is desired.

### 4. Start the Foreground Service (`McpServerService`) via Trampoline Activity

On Android 12+ (API 31+), calling `startForegroundService()` from a background `BroadcastReceiver` is rejected by OS background FGS restrictions. Upstream provides `AdbServiceTrampolineActivity` (`Theme.NoDisplay`, `excludeFromRecents="true"`, `noHistory="true"`, gated on `android.permission.DUMP`), which receives a foreground exemption via `am start`, calls `startForegroundService(ACTION_START)` on `McpServerService`, and finishes immediately:

```bash
adb shell am start \
  -n "$APP_ID/com.danielealbano.androidremotecontrolmcp.services.mcp.AdbServiceTrampolineActivity" \
  --es action start
```

To stop the foreground service:

```bash
adb shell am start \
  -n "$APP_ID/com.danielealbano.androidremotecontrolmcp.services.mcp.AdbServiceTrampolineActivity" \
  --es action stop
```

### 5. Verify from the Linux server

Use the same TV address and token as above. The upstream health check is public, so verify the authenticated route too.

```bash
export CATHODE_INSPECTION_URL="http://$TV_IP:8080"
export CATHODE_INSPECTION_TOKEN="$TOKEN"
export CATHODE_INSPECTION_MODE=mcp
curl -fsS "$CATHODE_INSPECTION_URL/mcp" \
  -H "Authorization: Bearer $CATHODE_INSPECTION_TOKEN" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}'
```

---

## Authentication & Fail-Closed Security

- **Upstream (`McpAuthPlugin`):** Compares `Authorization: Bearer <token>` in constant time (SHA-256 + `MessageDigest.isEqual`). When `bearer_token_enabled=true` and the token is empty/wrong/missing, every `/mcp` request fails closed with HTTP `401 {"error":"unauthorized","message":"Authentication required"}`.
- **Cathode Sidecar (`InspectionConfig` / `InspectionClient`):**
  - Strictly requires **both** `CATHODE_INSPECTION_URL` (valid `http://` or `https://` URL) and `CATHODE_INSPECTION_TOKEN` (non-empty).
  - Never falls back to unauthenticated requests.
  - Mounting `setup(app)` when unconfigured does **not** crash the shared sidecar process (so remote control continues working), but every inspection endpoint immediately fails closed with `503 {"error": "inspection_unavailable", ...}` without opening a socket.
  - Upstream HTTP `401`/`403` responses also fail closed as `503 {"error": "inspection_unavailable", ...}`.
  - The bearer token is excluded from `repr(InspectionConfig)` and never included in HTTP error payloads or logs.

---

## Known Limitations (Phase 1 Upstream APK)

1. **Android 13+ (`minSdk = 33`) required:** Upstream `app/build.gradle.kts` sets `minSdk = 33` and relies on API 33+ `AccessibilityService.clearCache()` and `onCreateInputMethod()`. Devices running Android TV 11/12 (API 30–32) cannot install the stock APK without a backport or Phase 2 native APK.
2. **No `LEANBACK_LAUNCHER` manifest category:** `MainActivity` only declares `android.intent.category.LAUNCHER`; the app is sideloadable and fully manageable via ADB headless commands, but does not appear in the standard Android TV Leanback launcher drawer.
3. **No per-node `focused` state in tree output:** Upstream `AccessibilityTreeParser` does not capture `AccessibilityNodeInfo.isFocused` / `isAccessibilityFocused`, and `CompactTreeFormatter` emits `foc` for `isFocusable` (not `isFocused`); only the window header carries `focused:true|false`. Consequently, `focused` is `false` on Phase 1 nodes unless upstream adds a per-node focused flag (the parser already honors `focused`/`fcsd` if added in the future).
4. **No standalone `android_focus_node` MCP tool:** While `ActionExecutorImpl.focusNode()` exists internally for text-input tools, upstream does not register a standalone `focus_node` MCP tool. In Phase 1, `POST /action {"action": "focus"}` probes `tools/list` once and returns `501 {"error": "action_unsupported", "ok": false, ...}` unless a fork/future release exposes `<prefix>focus_node`. Full D-pad focus inspection and `ACTION_FOCUS` are motivation for Phase 2 (`CATHODE_INSPECTION_MODE=native`).
5. **Screenshot resolution cap:** `android_get_screen_state` hard-caps captured screenshots at `700 px` on the longer edge (`SCREENSHOT_MAX_SIZE = 700`, JPEG quality 80). Requests with `max_width < 700` are downscaled proportionally via Pillow; requests with `max_width >= 700` are returned unmodified without upscaling.
6. **Screenshot rate limit:** Android rejects `AccessibilityService.takeScreenshot()` calls spaced ≤ 333 ms apart (`ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`). Both upstream (`ScreenshotPacer`, 334 ms) and `InspectionClient` (335 ms) serialize and pace screenshot requests.
7. **Ephemeral node IDs & structural omission:** Upstream hashes `resourceId|className|bounds|depth|index|parentId` into `node_<hex>` IDs, so IDs invalidate whenever layout shifts/scrolls. Structural-only containers with no text, description, resource ID, actions, or interactive flags are omitted upstream; text/desc values longer than 100 chars are truncated with `...truncated`.
8. **DRM / `FLAG_SECURE` video surfaces:** Protected media playback surfaces render black in `AccessibilityService.takeScreenshot()`.

---

## Sidecar HTTP API (`setup(app)`)

Mount on a loopback `aiohttp.web.Application`:

```python
from aiohttp import web
from inspection import setup

app = web.Application()
setup(app)
```

### Endpoints

| Method & Path | Request | 200 Response |
|---|---|---|
| `GET /tree` | Optional `X-Timeout-Ms` header | JSON array of normalized nodes: `[{id, label, role, clickable, focusable, focused, visible, bounds: [l,t,r,b]}, ...]` |
| `POST /action` | JSON `{"id": "<string>", "action": "focus" \| "click"}`, optional `X-Timeout-Ms` | `{"ok": true \| false}` |
| `GET /screenshot` | Optional query `?max_width=<int>`, optional `X-Timeout-Ms` | `{"data": "<base64>", "mimeType": "image/jpeg" \| "image/png"}` |

### Error Responses (Non-2xx JSON)

| HTTP Status | `error` Code | Cause |
|---|---|---|
| `400` | `invalid_request` | Malformed JSON/body, invalid `action`, empty `id`, non-positive/non-integer `max_width` or `X-Timeout-Ms` |
| `501` | `action_unsupported` | `focus` requested against Phase 1 stock ARC MCP (also includes `"ok": false`) |
| `502` | `inspection_upstream_error` | Malformed upstream payload, JSON-RPC error, unexpected HTTP 5xx, invalid image bytes |
| `503` | `inspection_unavailable` | Missing/invalid env config (fail closed), unreachable TV, HTTP 401/403 from TV, accessibility service disabled/not ready |
| `504` | `inspection_timeout` | Operation exceeded `X-Timeout-Ms` or default timeout |

---

## Environment Variables

| Variable | Required | Default | Description |
|---|---|---|---|
| `CATHODE_INSPECTION_URL` | Yes | *(unset — fail closed)* | Base URL of upstream ARC MCP (e.g. `http://127.0.0.1:8080`) or Phase 2 native TV REST server |
| `CATHODE_INSPECTION_TOKEN` | Yes | *(unset — fail closed)* | Static Bearer token sent as `Authorization: Bearer <token>` |
| `CATHODE_INSPECTION_MODE` | No | `mcp` | `mcp` (Phase 1 ARC MCP) or `native` (Phase 2 native REST endpoints on TV) |
| `CATHODE_INSPECTION_DEVICE_SLUG` | No | `""` | Optional ARC MCP device slug (`android_<slug>_*` tool prefix) |
| `CATHODE_INSPECTION_TIMEOUT_MS` | No | `10000` | Default per-request timeout in ms when `X-Timeout-Ms` is omitted |
| `CATHODE_INSPECTION_MAX_PAGES` | No | `20` | Safety cap on `android_get_screen_state` pagination pages fetched per `GET /tree` |

---

## Phase 2 Native TV Mode (`CATHODE_INSPECTION_MODE=native`)

When `CATHODE_INSPECTION_MODE=native`, `InspectionClient` targets a native Cathode Android TV REST service exposing the same contract over HTTP/HTTPS with `Authorization: Bearer <CATHODE_INSPECTION_TOKEN>` and `X-Timeout-Ms` forwarding:

- `GET <CATHODE_INSPECTION_URL>/tree` -> JSON array of normalized nodes (accepts `bounds` as `[l,t,r,b]` or `{left,top,right,bottom}`)
- `POST <CATHODE_INSPECTION_URL>/action` -> `{"id": "...", "action": "focus" | "click"}` -> `{"ok": bool}`
- `GET <CATHODE_INSPECTION_URL>/screenshot?max_width=...` -> `{"data": "<base64>", "mimeType": "..."}` (also defensively downscaled client-side if wider than `max_width`)

---

## Dependencies & Running Tests

### Dependencies

- **Runtime:**
  - `aiohttp` (>= 3.9)
  - `Pillow` (>= 10.0) — used solely for proportional `max_width` downscaling in `imaging.py`
- **Tests (hardware-free):**
  - `pytest`
  - `pytest-asyncio`

### Run Tests

```bash
uv run --with aiohttp --with pillow --with pytest --with pytest-asyncio \
  pytest sidecar/inspection/tests -v
```
