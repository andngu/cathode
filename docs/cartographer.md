# Nightly Cartographer

The gateway listens for a `remote.goodnight` event on each paired TV's authenticated Bridge WebSocket. It reads the configuration on each press. A missing file or an omitted `enabled` setting disables the job. The gateway requires a Bridge that sends both `remote.goodnight` and `user.activity`. See [Android Bridge setup](#android-bridge-setup) to map a physical remote button.

Save this example as `~/.config/cathode/cartographer.json` or set `CATHODE_CARTOGRAPHER_CONFIG` to its location. Replace the sample screen tag and macro with ones you have verified on your TV. Leave sleep disabled while testing.

```json
{
  "enabled": true,
  "devices": ["default"],
  "budget_s": 120,
  "sleep_after": false,
  "routes": [{"target": "Search", "max_hops": 4, "timeout_ms": 6000}],
  "macros": [{"name": "probe_search", "args": "{}", "timeout_ms": 8000}]
}
```

An empty device list includes every paired TV. The job accepts up to 16 routes and 16 macros and clamps the budget to 30–1800 seconds. Only use macros that are safe to repeat, including their previous revisions. A failing macro can run twice. For a display that supports independent panel blanking, set `"blank_webhook": "http://192.168.1.20:8123/api/webhook/your-hook-id"`. The gateway posts `{"device":"default"}` with the actual TV name before navigation. Use a trusted private network and keep any webhook ID private. Only HTTP URLs with an explicit private, loopback or Tailscale IPv4 address and path are accepted. No Bridge credentials are sent. A failed hook does not prevent navigation.

As an alternative to the webhook, `blank_macro` names a local saved macro to run first. Either hook gets up to `blank_timeout_ms` (default 5000), followed by `blank_settle_ms` (default 1000). The macro has the same sandbox restrictions as other macros.

By default (`"overlay": true`), the gateway displays an OLED-black Goodnight constellation progress overlay via `POST /overlay` on the Bridge (`TYPE_ACCESSIBILITY_OVERLAY`) while routes and macros run underneath, updating the status and progress bar at each step and dismissing automatically on completion, cancel, disconnect, or watchdog timeout. Set `"overlay": false` to watch the raw navigation instead.

A busy gateway skips the pass. Otherwise the job holds the shared evaluation lock, checks power, pauses active playback and verifies the pause. It saves the graph beside the original as `navgraph.json.cartographer.bak`. The usual `tv.go_to` drift detection and replanning apply to route probes. Losing at least two usable edges and more than `max_graph_loss_pct` (default 25 percent) restores the pre-pass graph. If a macro fails, the job tests its previous revision and restores it only on success. The displaced revision remains in `.history/<name>.prev.lua`.

By default the gateway sends `KEYCODE_SLEEP` when done or out of time; if the TV ignores `SLEEP` and still reports `connected: true` and `power: true` with no user activity, it falls back to `KEYCODE_POWER` (needed on devices like the Onn 4K Pro whose `virtual-remote.kl` omits `SLEEP`). A physical input event or loss of the event stream cancels the run and suppresses Sleep/Power. Commands already sent cannot be recalled. The gateway logs the result and counts for each pass.

## Android Bridge setup

The Android Bridge supports an opt-in, configurable non-power Goodnight button through `CathodeAccessibilityService` (`flagRequestFilterKeyEvents` in `accessibility_service_config.xml`). Filtering is off by default and is only activated when the Bridge server is running and a valid `goodnight_key_code` is configured.

### Configure via ADB

`ProvisionReceiver` is exported with `android.permission.DUMP`, so only ADB shell (or privileged/system callers) can update it:

```bash
adb shell am broadcast \
  -n dev.cathode.bridge/.config.ProvisionReceiver \
  -a dev.cathode.bridge.ACTION_PROVISION \
  --ei goodnight_key_code 186
```

This updates the running accessibility service without restarting the HTTP/WebSocket server. To disable Goodnight and stop key-event filtering:

```bash
adb shell am broadcast \
  -n dev.cathode.bridge/.config.ProvisionReceiver \
  -a dev.cathode.bridge.ACTION_PROVISION \
  --ez clear_goodnight_key true
```

Disabling the Bridge server or the Cathode Accessibility Service also disables key-event filtering.

### Choosing a key

Pick an unused, non-power button on the physical remote (for example `KEYCODE_PROG_BLUE` = `186`, `KEYCODE_PROG_RED` = `183`, `KEYCODE_BOOKMARK` = `174`, or a vendor-specific shortcut keycode such as a Star/Free TV button). To find the keycode emitted by a physical button on your TV, inspect the remote's input events with `adb shell getevent -l` (or temporarily check Android `KeyEvent` constants for your remote).

The Bridge rejects:

- Values outside `1..1024` (including `KEYCODE_UNKNOWN`).
- Power, sleep, and wake keys: `KEYCODE_POWER` (26), `KEYCODE_TV_POWER` (177), `KEYCODE_STB_POWER` (179), `KEYCODE_AVR_POWER` (181), `KEYCODE_SLEEP` (223), `KEYCODE_WAKEUP` (224), and `KEYCODE_SOFT_SLEEP` (276).
- Core navigation keys: `KEYCODE_HOME` (3), `KEYCODE_BACK` (4), and `KEYCODE_DPAD_UP`/`DOWN`/`LEFT`/`RIGHT`/`CENTER` (19–23).

### Event behavior and privacy

- When enabled and at least one authenticated `/events` WebSocket client is connected:
  - An initial physical keydown (`ACTION_DOWN`, `repeatCount == 0`) matching `goodnight_key_code` emits `{"type":"remote.goodnight","timestampMs":...}` and consumes the press, its repeats, and its matching release. It does not emit `user.activity`.
  - Any other initial physical remote keydown emits `{"type":"user.activity","timestampMs":...}` and is **never** consumed.
  - Neither event carries keycodes, scancodes, device names, window IDs, package names, or screen text.
- Repeats (`repeatCount > 0`) do not emit duplicate events.
- When disabled, unconfigured, disconnected (no `/events` subscribers), or if publishing fails, the Bridge does not emit or swallow any keys.
- Synthetic/virtual inputs (`deviceId <= 0`, missing or `isVirtual` `InputDevice`, `SOURCE_UNKNOWN`, `FLAG_SOFT_KEYBOARD`, `FLAG_CANCELED`, `FLAG_VIRTUAL_HARD_KEY`, and known virtual input device names such as `virtual-remote`, `virtual-search`, and `atvremote`) are ignored so remote commands and on-screen keyboards do not self-cancel or trigger Goodnight.

### Limitations

- **Power button:** On unrooted devices, Android's `PhoneWindowManager` intercepts `KEYCODE_POWER` before `AccessibilityService.onKeyEvent()`. Use a non-power button instead.
- **Virtual remote detection:** Some Google TV firmware exposes `com.google.android.tv.remote.service` via a `uinput` device that reports `isVirtual() == false` and may use a firmware-specific device name. On real hardware, verify with `dumpsys input` and a dry run (`"sleep_after": false`) that Cartographer's own navigation does not self-cancel and that pressing a physical remote key does cancel.
- **Accessibility dependency:** Key filtering only runs while the Cathode Accessibility Service is enabled, the Bridge is enabled, and a WebSocket subscriber is connected.
- **Dynamic flag toggling:** `flagRequestFilterKeyEvents` is declared in XML so Android grants the capability, and the service clears/sets the flag dynamically via `serviceInfo` based on whether a valid Goodnight key is active while the Bridge is running. Some OEM builds may still require toggling the Accessibility Service off and on after the first install.

## Panel-off hardware experiment

Status is unverified. The gateway does not trigger on HDMI disconnect.

1. On the Onn 4K Pro, note the original CEC settings. Disable CEC auto-standby on the box and configure the remote to power the panel via IR. Keep the box independently powered.
2. With the panel on, use a non-protected screen with predictable focus changes. Record the connected and power flags, a fresh accessibility tree, a screenshot and the focused item before and after one D-pad move.
3. Turn only the panel off via IR. At 5, 30 and 60 seconds repeat the reads and focus move. Record whether the HDMI sink actually disconnected, whether the box remained awake and whether **both** the tree and screenshot reflect the new focus. A successful response containing the old frame is a failure.
4. Repeat with an input switch and a short cable interruption as controls. A proposed panel-off trigger should ignore short interruptions and require a stable disconnect for at least 30 seconds. Test cancellation with a physical key before enabling automatic Sleep.
5. Restore the original settings. If focus or rendering freezes, repeat with the display in standby or an EDID-preserving adapter before considering a panel-off trigger. Verify CEC sleep separately.
