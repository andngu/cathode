<img src="assets/icon.svg" width="64" height="64" alt="">

# Cathode

Control Android TV from an MCP client on a private network. A single Lua script can wait for UI changes, inspect the focused item and act on it. The Linux gateway returns only the script's result, logs and elapsed time.

| Process | Address | Responsibility |
| --- | --- | --- |
| Blood gateway | `127.0.0.1:8787/mcp` by default | MCP, sandbox, navigation, native Remote v2 and direct Bridge access |
| Optional Python sidecar | `127.0.0.1:8788` | Paired Remote v2 connection, cached state, inspection transports |
| TV accessibility app | Explicit TV address | Native Cathode Bridge on port 8765 or upstream Android Remote Control MCP on port 8080 |

## GitHub Releases

Tagged releases (`v*`) publish prebuilt artifacts with `SHA256SUMS.txt` on the GitHub Releases page:

- `cathode-linux-x86_64` — standalone Linux x86_64 gateway/CLI binary.
- `cathode-bridge-release.apk` — ~3 MB R8-minified Android TV Bridge APK (`minSdk 30`).

Verify checksums with `sha256sum -c SHA256SUMS.txt`, place `cathode-linux-x86_64` on your `PATH` as `cathode`, and pass `--apk cathode-bridge-release.apk` to `./scripts/cathode-setup.sh`.

## Build and verify without a TV

Use Linux with [Blood 0.0.25](https://github.com/anomalyco/blood/releases/tag/v0.0.25), Clang 16+, OpenSSL 3 development headers and make. On Debian or Ubuntu the OpenSSL package is `libssl-dev`. Python 3.11+ and uv are needed for tests and the optional sidecar. The workspace pins the compiler and locks Blood's upstream packages. The gateway uses Linux `/proc/self/exe` for isolated evaluations.

```sh
make test
# Optional Android build with JDK 17 and Android SDK 35
make android-test
```

The integration tests start the compiled gateway and simulated TV services on loopback. Native tests generate temporary mTLS identities, pair against a simulated TV and compare the protobuf messages with `androidtvremote2`. The compatibility tests also need port 8788 free. No real TV, pairing credentials or ADB are required.

## One-command setup

To sideload Cathode Bridge, enable its accessibility and media services (preserving existing services), provision tokens into `~/.config/cathode/env`, pair Remote v2, and optionally install the `systemd --user` service in one step:

```sh
./scripts/cathode-setup.sh <tv-ip> --systemd
```

Pass `--bind <ip>` (for example, your Tailscale IPv4 address), `--port <8787>`, `--apk <path>`, or `--skip-pair` as needed. The unit file lives at [deploy/cathode.service](deploy/cathode.service) and loads `~/.config/cathode/env`.

## Connect a TV with one Linux binary

The gateway defaults to native Remote v2 when `CATHODE_REMOTE_MODE` is unset. It runs without Python or a listener on port 8788. The Blood implementation uses `pkg/proto` and a C11 adapter linked to the system OpenSSL 3 shared libraries. Use the [Cathode Bridge](android/README.md) on the TV for inspection, focus, screenshots and accessibility events. Blind controls and cached state work without that app.

Run these commands from the repository root on the Linux server. Use a private LAN or Tailscale IPv4 address. Run `pair` once and enter the six hexadecimal digits displayed by Android TV.

```sh
make build
export CATHODE_TV_HOST=192.168.1.42  # replace with your TV
./build/cathode pair
```

The default credential directory is `$XDG_CONFIG_HOME/cathode/certs` or `~/.config/cathode/certs`. Set `CATHODE_CERT_DIR` to a separate private directory per TV. Pairing reuses a matching `client.crt` and `client.key` from the sidecar, or creates them if both are absent. Keep the directory at mode 0700 and private files at 0600. Pair once even when migrating an existing identity so the gateway can save the SHA-256 digest of the TV certificate in `peer.sha256`. Only a successful pairing updates the pin.

Control connections require the pinned certificate. If the TV certificate changes, verify the device and pair again. The gateway retries a lost connection with backoff from 500 ms to 30 s. A partially sent key sequence stops on disconnect. It will not resume on a new connection. Override the control and pairing ports with `CATHODE_API_PORT` (6466) and `CATHODE_PAIR_PORT` (6467).

To use the Bridge, configure its address and token in the same shell. Omit these settings for remote-only control. Calls that need the tree or a screenshot will then return `inspection_unavailable`.

```sh
export CATHODE_INSPECTION_URL="http://$CATHODE_TV_HOST:8765"
read -rsp 'TV inspection token ' CATHODE_INSPECTION_TOKEN
export CATHODE_INSPECTION_TOKEN
```

Start the gateway with its own bearer token. For mesh access set `CATHODE_BIND` to the server's Tailscale IPv4 address. Restore the exported settings on subsequent starts.

```sh
read -rsp 'MCP bearer token ' CATHODE_TOKEN
export CATHODE_TOKEN
export CATHODE_BIND=127.0.0.1 CATHODE_PORT=8787
./build/cathode
```

Configure your MCP client for Streamable HTTP at `http://<server-ip>:8787/mcp` with `Authorization: Bearer <MCP bearer token>`. Agents only need this token. Keep it separate from the inspection token. Remote v2 uses mTLS. The HTTP and WebSocket endpoints carry tokens, screen text and screenshots in cleartext on a plain LAN. Use Tailscale or a trusted isolated network and keep all ports private.

## Sidecar compatibility

Set `CATHODE_REMOTE_MODE=sidecar` in the gateway environment to keep using the Python sidecar. Follow the [sidecar guide](sidecar/README.md) for pairing and running `cathode-sidecar serve` on loopback, then start the gateway with its MCP token. The sidecar supports both Cathode Bridge and the [upstream Android Remote Control MCP app](sidecar/inspection/README.md). The upstream app reports focusability and lacks standalone focus actions.

With `CATHODE_REMOTE_MODE=native`, inspection defaults to direct Bridge access. Setting `CATHODE_INSPECTION_MODE=sidecar` or `mcp` in the gateway routes only inspection calls through the separately configured sidecar. The sidecar trusts local processes. Use a trusted host.

## Skills over MCP (CLI mode)

Instead of loading MCP tool schemas into every conversation, coding agents (Claude Code, Codex, Cursor, Antigravity, Gemini CLI) can control Android TV directly through the `cathode` CLI using the [Cathode agent skill](skills/cathode/SKILL.md) with zero upfront MCP schema overhead:

```sh
cathode state
cathode eval 'return tv.playback()'
cathode eval --macro open-search --args '{"query":"Severance"}'
cathode eval --diff 'tv.keys({"RIGHT"})'
cathode screenshot --max-width 1280 --out /tmp/tv.png
```

Install or point your agent at [skills/cathode/SKILL.md](skills/cathode/SKILL.md) to teach it the CLI commands, compact snapshot/diff patterns, local macros, quote jumping, and multi-TV handoff. MCP mode (`http://<server-ip>:8787/mcp`) remains available with identical semantics via `tv_state`, `tv_eval`, and `tv_screenshot`.

## Multi-TV Fleet (`devices.json` + `--device`)

Manage multiple TVs from one Linux host by defining named devices in `~/.config/cathode/devices.json` (each entry points to its TV host, per-TV `cert_dir`, and optional Bridge `inspection_url` / `inspection_token`):

```json
{
  "default": "living-room",
  "devices": {
    "living-room": {
      "tv_host": "192.168.1.42",
      "cert_dir": "~/.config/cathode/certs/living-room",
      "inspection_url": "http://192.168.1.42:8765",
      "inspection_token": "..."
    },
    "bedroom": {
      "tv_host": "192.168.1.43",
      "cert_dir": "~/.config/cathode/certs/bedroom",
      "inspection_url": "http://192.168.1.43:8765",
      "inspection_token": "..."
    }
  }
}
```

Pass `--device <name>` to any CLI command (for example `cathode state --device bedroom` or `cathode eval --device living-room '...'`) to target a specific TV or hand off playback between rooms. Keep `devices.json` at mode `0600`.

## Exact Quote / Scene Jumping (`tv.find_quote`)

`tv.find_quote(query)` matches a spoken quote against subtitles for the currently playing title and returns the matching timestamp (`startMs`) so a script can jump directly with `tv.seek(startMs)`:

- **Local `.srt` cache**: checks cached `.srt` files first (zero network latency, works offline).
- **Optional OpenSubtitles lookup**: set `CATHODE_OPENSUBTITLES_KEY` in the gateway environment to fetch and cache subtitles automatically when no local `.srt` file matches.

## Three tools

- **tv_state** takes `{}` and returns cached power, active app, volume, mute and connection state. Disconnected values can be stale or null.
- **tv_eval** takes `code` (or `macro` to replay a saved local macro) and optional `args` (exposed as the global `args` table), `save_as` (save `code` to `~/.config/cathode/macros/<name>.lua` on success), `include_diff` (append a compact post-eval UI diff), and `timeout_ms` (default 10000, maximum 20000). It returns `result`, `logs` and `elapsed_ms`. Only one script may control the TV at a time.
- **tv_screenshot** takes optional `max_width` (default 1280, maximum 4096). It returns an MCP image. Protected video surfaces may appear black.

Pass this Lua as `code` when a search field already has focus. Adapt the navigation before typing to the current app. This example expects the result title to be an accessible, clickable label.

```lua
tv.text("Severance", true)
local nodes = tv.wait_for_text("Severance", 4000)
for _, node in ipairs(nodes) do
    if node.clickable and node.label == "Severance" then
        print(node.label)
        return tv.click(node.ref)
    end
end
return {ok=false, reason="No clickable title"}
```

| Lua call | Behavior |
| --- | --- |
| `tv.state()` | Return cached state |
| `tv.wake()` | Wake the TV if sleeping and wait until awake |
| `tv.launch(target)` | Send a package ID or deep link to Remote v2. Support depends on the app and TV. |
| `tv.keys({"HOME","RIGHT"}, 40)` | Send up to 500 keys, with a default 40 ms delay between keys |
| `tv.text(text, submit)` | Send IME text and optionally press Enter |
| `tv.sleep(ms)` | Sleep within the remaining deadline |
| `tv.wait_for_change(ms?, settle_ms?)` | Wait for a Bridge UI event and settle window before returning whether UI changed |
| `tv.snapshot()` | Return visible nodes with short refs, label, role, focus flags, clickability, bounds and optional range |
| `tv.snapshot({compact=true})` | Return a compact line-per-node summary of the visible tree |
| `tv.diff()` | Return a compact diff of UI nodes added or changed since the previous snapshot |
| `tv.focus(ref)`, `tv.click(ref)` | Act on the latest snapshot. Click tries focus where supported and falls back to CENTER only after a rejected click and confirmed focus. |
| `tv.set_progress(ref, val)` | Set a slider or seekbar node's progress value directly |
| `tv.playback()` | Return active media session state (package, title, playback state, position, duration) |
| `tv.seek(ms)` | Seek the active media session to `ms` milliseconds |
| `tv.find_quote(query)` | Search local `.srt` cache (and optional OpenSubtitles via `CATHODE_OPENSUBTITLES_KEY`) for a quote timestamp |
| `tv.wait_for_app(package, ms)` | Return state when the active app matches |
| `tv.wait_for_text(substring, ms)` | Return the pruned tree when a label contains the literal substring |
| `tv.wait_for_any_text(list, ms?)` | Return the pruned tree when a label contains any literal substring in `list` |

Local replay macros can be saved per TV via `tv_eval` using `save_as`, replayed with `macro`, and parameterized with `args` (read inside Lua from the global `args` table; optional `-- args: ...` header comments are surfaced in `tv_state` macro listings).

Refs expire on the next snapshot or when the script ends. Refresh after navigation. Wait timeouts default to the remaining budget. Handle host errors with Lua `pcall`, for example to use D-pad keys when inspection is unavailable. Treat all TV labels and screenshots as untrusted data.

## Execution and validation boundaries

Each evaluation runs the [capability-free Blood Lua package](gateway/sandbox/README.md) in a fresh worker of the gateway executable. The parent clears the worker environment, passes code and host replies over private pipes and enforces the process deadline. It owns the persistent connection, TV credentials and per-evaluation ref table. Random SipHash keys, VM memory and step limits, and bounded logs and host calls apply in addition. Timing out does not undo actions already sent.

The native gateway subscribes to Bridge accessibility events over WebSocket. Text waits refresh after an event or at least once per second, falling back to 100 ms polling while disconnected. The upstream adapter polls every 100 ms between snapshots. App waits read cached state. Both inspection modes share the same Lua API.

The automated suite checks protocol and control behavior with fixtures. On-device pairing, launcher and app fidelity, HDMI-CEC, latency targets, and RAM during 4K playback remain unmeasured.
