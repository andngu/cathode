<img src="assets/icon.svg" width="64" height="64" alt="">

# Cathode

Control Android TV from an MCP client on a private network. A single Lua script can wait for UI changes, inspect the focused item and act on it. The Linux gateway returns only the script's result, logs and elapsed time.

| Process | Address | Responsibility |
| --- | --- | --- |
| Blood gateway | `127.0.0.1:8787/mcp` by default | MCP, CLI, Lua sandbox, navigation, native Remote v2 and direct Bridge access |
| TV accessibility app | Explicit TV address (`:8765`) | [Cathode Bridge](android/README.md) (~3 MB R8 APK: accessibility tree, clicks, media playback/seek, screenshots, WebSocket events) |

## GitHub Releases

Tagged releases (`v*`) publish prebuilt artifacts with `SHA256SUMS.txt` on the GitHub Releases page:

- `cathode-linux-x86_64` — standalone Linux x86_64 gateway/CLI binary.
- `cathode-bridge-release.apk` — ~3 MB R8-minified Android TV Bridge APK (`minSdk 30`).
- `cathode-launcher-release.apk` — optional [Android TV home screen](android/launcher/README.md). Install both APKs from the same build for signed resume requests.

Verify checksums with `sha256sum -c SHA256SUMS.txt`, copy `cathode-linux-x86_64` to `build/cathode` in a checkout of this repository and make it executable. Then pass `--apk cathode-bridge-release.apk` to `./scripts/cathode-setup.sh`. Without `build/cathode`, the script [builds the gateway from source](#build-and-verify-without-a-tv).

## Build and verify without a TV

Use Linux with [Blood 0.0.25](https://github.com/anomalyco/blood/releases/tag/v0.0.25), Clang 16+, OpenSSL 3 development headers and make. On Debian or Ubuntu the OpenSSL package is `libssl-dev`. Python 3.11+ and `uv` are needed for the optional demo and protocol compatibility test suite (`tests/test_remote.py`). The workspace pins the compiler and locks Blood's upstream packages. The gateway uses Linux `/proc/self/exe` for isolated evaluations.

Download the locked Blood packages once before the first build, and again when `package.lock` changes:

```sh
blood pkg fetch
make test
# Optional Android build with JDK 17 and Android SDK 35
make android-test
```

The integration tests start the compiled gateway and simulated TV services on loopback. Native tests generate temporary mTLS identities, pair against a simulated TV and compare the protobuf messages with `androidtvremote2`. No real TV, pairing credentials or ADB are required.

## Try Cathode without a TV

With `build/cathode` and `uv` installed, each command below starts a fresh loopback TV, Bridge and real MCP gateway with temporary credentials. Your household settings are ignored. Keep related actions in one eval. The demo models one YouTube tile, a focused Search textbox that echoes typed text, and a media session with a fixed clock. It does not fetch results, render screenshots or simulate arbitrary keys.

```sh
uv run tests/demo.py doctor
uv run tests/demo.py --asleep doctor
uv run tests/demo.py --no-media doctor
uv run tests/demo.py eval 'tv.keys({"MEDIA_PAUSE"}); return tv.wait_for_playback({state="paused"})'
uv run tests/demo.py eval '
  for _,n in ipairs(tv.snapshot()) do
    if n.label=="YouTube" and n.clickable then
      if not tv.click(n.ref).ok then return "click rejected" end
      tv.wait_for_app("com.google.android.youtube.tv",2000)
      tv.wait_for_focus("Search","textbox")
      tv.text("Ocean",true)
      return tv.wait_for_text("Ocean",1000)
    end
  end
  return "tile missing"'
uv run tests/demo.py eval '
  local p=tv.playback()
  if not p.available or not p.playing then return "nothing playing" end
  local target=p.positionMs+30000
  if not tv.seek(target).ok then return "seek rejected" end
  return tv.wait_for_playback({title=p.title,packageName=p.packageName,playing=true,positionMs=target})'
```

## Check an existing TV before pairing

Run `./build/cathode doctor` (optionally `--device living-room`) or send `return tv.doctor()` to `tv_eval`. This reads Remote state, the accessibility tree and the media session without sending input. A successful command means the diagnostic ran. Check its JSON result for readiness.

- `connected=true` means the Remote link is up. You do not need to pair again. Power and app are cached, with no freshness timestamp. While asleep or disconnected the app may be stale.
- An empty tree is different from an unreachable Bridge. Check `accessibility`, `visible_nodes` and `focus`. With `media_access=true`, idle means there is no reported playback. With access unavailable, check Bridge notification access.
- If the daemon cannot be reached, check its address and service status. The CLI reads the gateway token from the environment or your Cathode env file. Keep it private.
- `tv.wake()` waits for confirmed power. On `wake_unconfirmed`, stop and check the screen. Some TVs ignore WAKEUP. Only use a single POWER toggle with permission and independent confirmation the TV is still off. Check again afterward. Never retry a toggle blindly.

## One-command setup

To sideload Cathode Bridge, enable its accessibility and media services (preserving existing services), provision tokens into `~/.config/cathode/env`, pair Remote v2, and optionally install the `systemd --user` service in one step:

```sh
./scripts/cathode-setup.sh <tv-ip> --systemd
```

The script needs `adb` and `curl`, and ADB debugging enabled on the TV. Pass `--bind <ip>` (for example, your Tailscale IPv4 address), `--port <8787>`, `--apk <path>`, or `--skip-pair` as needed. The unit file lives at [deploy/cathode.service](deploy/cathode.service) and loads `~/.config/cathode/env`. Running the script again rewrites that file and keeps only its two tokens, so add any other settings back afterwards.

## Update

The service runs a copy of the binary in `~/.local/bin`, so building a new version isn't enough:

```sh
git pull
blood pkg fetch
make build
install -m 0755 build/cathode ~/.local/bin/cathode.new
mv ~/.local/bin/cathode.new ~/.local/bin/cathode
systemctl --user restart cathode
```

## Connect a TV with one Linux binary

The gateway speaks native Remote v2 and direct Cathode Bridge in a single Linux binary with no Python runtime required. The Blood implementation uses `pkg/proto` and a C11 adapter linked to the system OpenSSL 3 shared libraries. Use the [Cathode Bridge](android/README.md) on the TV for inspection, focus, playback/seek, screenshots and accessibility events. Blind controls and cached state work without that app.

Run these commands from the repository root on the Linux server. Use a private LAN or Tailscale IPv4 address. Run `pair` once and enter the six hexadecimal digits displayed by Android TV.

```sh
make build
export CATHODE_TV_HOST=192.168.1.42  # replace with your TV
./build/cathode pair
```

The default credential directory is `$XDG_CONFIG_HOME/cathode/certs` or `~/.config/cathode/certs`. Set `CATHODE_CERT_DIR` to a separate private directory per TV. Pairing creates `client.crt` and `client.key` if absent (or reuses existing ones) and saves the SHA-256 digest of the TV certificate in `peer.sha256`. Keep the directory at mode 0700 and private files at 0600. Only a successful pairing updates the pin.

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

## What the MCP server offers

Besides the [MCP tools](#mcp-tools), the server supports these MCP extensions. Clients that don't support them can still use the tools.

- **Skills** (`io.modelcontextprotocol/skills`): the `cathode` skill teaches an agent the Lua API and lists your saved macros. It needs no installation.
- **Apps** (`io.modelcontextprotocol/ui`): `tv_state` links to a remote control panel that the client can show. Its buttons control the real TV.
- **Tasks** (`io.modelcontextprotocol/tasks`): tool calls sent as tasks run in the background, one at a time. Cancelling a task stops its script. Keys already sent aren't undone.
- **Subscriptions** (`subscriptions/listen`): the connection stays open and reports when a followed resource changes, such as when a macro is saved.

## CLI

`cathode` starts the server and `cathode pair` pairs a TV. The other commands do the same jobs as the MCP tools through the running server. They suit shell scripts, quick checks and agents that can run commands but don't support MCP:

```sh
cathode state
cathode eval 'return tv.playback()'
cathode eval --macro open-search --args '{"query":"Severance"}'
cathode eval --diff 'tv.keys({"RIGHT"})'
cathode screenshot --max-width 1280 -o /tmp/tv.jpg
```

The commands read the server's address and token from the environment or `~/.config/cathode/env`. Agents that use the CLI can learn it from [skills/cathode/SKILL.md](skills/cathode/SKILL.md).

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

Pair each TV with `cathode pair --device <name>`, then restart the server. It starts only if the default TV is paired. Other TVs can be paired later, and return `device_not_paired` until then.

Pass `--device <name>` to `doctor`, `state`, `eval` or `screenshot`, or `device` to an MCP tool, to choose a TV. Leaving it out selects the default. Keep `devices.json` at mode `0600`.

## Exact Quote / Scene Jumping (`tv.find_quote`)

`tv.find_quote(query)` matches a spoken quote against subtitles for the currently playing title and returns `{title, matches}`, best match first. Each match has `start_ms`, `end_ms`, `text` and `score`:

```lua
local hit = tv.find_quote("waffle party").matches[1]
if not hit then return {ok=false, reason="quote not found"} end
local p = tv.playback()
assert(p.title and p.playing and tv.seek(hit.start_ms).ok, "seek rejected")
return tv.wait_for_playback({title=p.title,packageName=p.packageName,playing=true,positionMs=hit.start_ms})
```

Pass `{title="...", year=2022}` as a second argument to search another title. Subtitles come from:

- **Local `.srt` files**: checked first, and work offline. Put them in `~/.cache/cathode/subtitles` with the title in the file name.
- **Optional OpenSubtitles lookup**: set `CATHODE_OPENSUBTITLES_KEY` in the gateway environment to fetch and cache subtitles automatically when no local `.srt` file matches.

## Watch history (`tv.history`)

While the Bridge is connected, the gateway records what plays on each TV, so an agent can resume it later. `tv.history()` returns the newest entries first:

```lua
return tv.history({from="2026-12-27", to="2026-12-27"})
```

Each entry has `title`, `package`, `started_at`, `ended_at`, `position_ms`, `duration_ms` and `watched_ms`. All options can be left out:

- `title`: part of a title, in any case
- `from`, `to`: local dates, or RFC 3339 times
- `limit`: 20 by default, 100 at most

Anything played for less than 30 seconds is left out. Some apps report the series title for every episode. Episodes of different lengths still get their own entries.

By default the history stays on this computer, in `~/.local/share/cathode/history.db`. Set `CATHODE_HISTORY=off` to stop recording, and delete the file to forget everything.

## Sleep timers and bedtimes (`tv.set_timer`)

A timer turns its TV off, once after some minutes or on a [cron schedule](https://en.wikipedia.org/wiki/Cron) in this computer's local time:

```lua
tv.set_timer("sleep", {minutes=45})
tv.set_timer("bedtime", {cron="0 23 * * 0-4"})  -- 11 PM, Sunday to Thursday
```

- `tv.timers()` lists the TV's timers. `tv_state` shows them too.
- `tv.skip_timer("bedtime")` leaves out only the next run, for "not tonight".
- `tv.cancel_timer("sleep")` removes a timer. Setting the same name again replaces it.

A timer pauses what is playing and sends the SLEEP key. If the TV still reports that it is on 10 seconds later, it sends POWER. It never sends a key to a TV that is already off. When the TV can't be reached, the timer tries again for 5 minutes and then gives up until its next run.

Timers are saved in `~/.config/cathode/timers.json` and survive a restart.

## Goodnight and launcher integration

The [Nightly Cartographer](docs/cartographer.md) runs opt-in maintenance jobs on a Goodnight event. It can verify learned routes and recover working macro revisions.

To enable the [Continue Watching and Release Calendar feed](docs/catalog.md), configure a TMDB API read access token in the gateway environment as `CATHODE_TMDB_TOKEN`. This opts in to sending recent playback titles to TMDB and publishing the results to each paired TV with a Bridge. Without the token the watchlist controls stay local. Setting `CATHODE_HISTORY=off` disables both storage and publication. The gateway refreshes on startup, on saved playback or watchlist changes and every six hours.

Set `CATHODE_LAUNCHER_ROUTES` to a JSON array of playback routes. Use the actual deep-link format supported by each app. For example, a custom player might accept the following template.

```sh
export CATHODE_LAUNCHER_ROUTES='[{"package":"com.example.player","uri":"example://play/{media_type}/{tmdb_id}/{season}/{episode}","macro":"resume_show"}]'
export CATHODE_LAUNCHER_MACROS='["resume_show"]'
```

The Bridge accepts an authenticated `PUT /launcher/feed` with `continue_watching`, `upcoming_calendar` and optional base64 JPEG `artwork`. The separate loopback listener at `127.0.0.1:8766` serves the feed and artwork to local TV apps. Other apps on the TV can read the titles and progress. The Bridge keeps deep links and macro names out of those responses. A signature-protected receiver looks up a selected card by ID.

If a deep link fails, the Bridge can request a saved gateway macro via `launcher.resume`. Set `CATHODE_LAUNCHER_MACROS='["resume_show"]'` on the gateway to allow that macro. The default list is empty. The gateway fixes the target to the sending TV and passes the card fields to Lua through `args`, including `args.tmdb_id`, `args.season` and `args.episode` when available. With no event subscriber, the Bridge falls back to opening the installed app.

## MCP tools

All five tools take an optional `device`.

- **tv_upcoming** returns the last published release calendar, its `updated_ms` timestamp (zero until first publication), and saved controls for this TV.
- **tv_watchlist** accepts `action` (`add`, `remove`, `hide`, `unhide`, or `mark_watched`), `media_type` (`tv` or `movie`), a numeric `tmdb_id`, and optionally a playback app `package`. To mark a TV episode watched, include `season` and `episode`.

- **tv_state** returns cached power, active app, volume, mute and connection state, the names of saved macros, and any off timers. Pass `include_screen=true` (or `cathode state --screen`) when awake to also return `playback`, `focus`, and compact `screen` in one call. Disconnected values can be stale or null.
- **tv_eval** takes `code` (or `macro` to replay a saved local macro) and optional `args` (exposed as the global `args` table), `save_as` (save `code` to `~/.config/cathode/macros/<name>.lua` on success), `include_diff` (append a compact post-eval UI diff), and `timeout_ms` (default 10000, maximum 20000). It returns `result`, `logs` and `elapsed_ms`. Only one script can run at a time, across all TVs.
- **tv_screenshot** takes optional `max_width` (default 1280, maximum 4096). It returns an MCP image. Protected video surfaces may appear black.

Pass this Lua as `code` when a search field already has focus. Adapt the navigation before typing to the current app. This example expects the result title to be an accessible, clickable label.

```lua
tv.wait_for_focus("Search","textbox")
tv.text("Severance", true)
local nodes = tv.wait_for_text("Severance", 4000)
for _, node in ipairs(nodes) do
    if node.role ~= "textbox" and node.clickable and node.label == "Severance" then
        print(node.label)
        return tv.click(node.ref)
    end
end
return {ok=false, reason="No clickable title"}
```

| Lua call | Behavior |
| --- | --- |
| `tv.state()` | Return cached state |
| `tv.doctor()` | Read readiness, focus and next action. Refreshes snapshot refs. |
| `tv.wake()` | Wake the TV if sleeping and wait until awake |
| `tv.open(pkg, ms?)` | Wake if needed, skip launch when already in `pkg`, otherwise launch and wait for app |
| `tv.launch(target)` | Requires linked Remote and confirmed power. Verify foreground with `tv.wait_for_app`. Dispatch a package ID through the Bridge, or through Remote v2 if that fails. Deep links always use Remote v2. Support depends on the app and TV. |
| `tv.keys({"HOME","RIGHT"}, 40)` | Send up to 500 keys, with a default 40 ms delay between keys |
| `tv.focus_info()` | Fast single-node focused check via `GET /tree?focus=true` (returns node or `nil`) |
| `tv.move_to(dir, label, opts?)` | Step `RIGHT`/`LEFT`/`UP`/`DOWN` via event-driven focus reads until `label` matches (`max_steps=12`, `exact=false`, `role?`, `click=false`) |
| `tv.wait_for_focus(label, role?)` | Return the freshly focused node matching exactly. Waits up to two seconds within the eval deadline, expires previous refs, and stops on ambiguous focus. |
| `tv.text(text, submit)` | Send IME text and optionally press Enter |
| `tv.sleep(ms)` | Sleep within the remaining deadline |
| `tv.wait_for_change(ms?, settle_ms?)` | Wait for a Bridge UI event and settle window before returning whether UI changed |
| `tv.mark_screen()` | Remember the current picture. Call it before the keys whose effect you want to see |
| `tv.wait_for_visual_change(ms?, min_percent?)` | Compare screenshots with the marked picture and return `{changed, percent, area}`, for apps that expose no useful UI tree. Playing video always counts as a change. |
| `tv.snapshot()` | Return visible nodes with short refs, label, role, focus flags, clickability, bounds and optional range |
| `tv.snapshot({compact=true})` | Return a compact line-per-node summary of the visible tree (includes role tags for interactive inputs) |
| `tv.find(query, opts?)` | Filter `opts.nodes` or a fresh snapshot by text, `exact`, `role`, `clickable`, `focusable`, `focused` |
| `tv.diff()` | Return a compact diff of UI nodes added or changed since the previous snapshot |
| `tv.focus(ref)`, `tv.click(ref)` | Act on the latest snapshot. Click uses atomic `focus_and_click` on newer Bridges (falling back to `focus` + `click` on older ones) and falls back to CENTER only after a rejected click and confirmed focus. |
| `tv.click_text(label, opts?)` | Wait for a matching visible node (`exact=false`, `role?`, `timeout_ms=2000`) and click it |
| `tv.set_progress(ref, val)` | Set a slider or seekbar node's progress value directly |
| `tv.playback()` | Return the active media session: `available`, `state`, `playing`, `positionMs`, `durationMs`, `title` and `packageName` |
| `tv.seek(ms)` | Request an absolute position in milliseconds. Check `ok`, then verify playback. |
| `tv.wait_for_playback(expected)` | Event-driven match for one or more of `state`, `packageName`, `title`, `playing`, `positionMs` (±2 seconds). Returns observed session or `playback_unconfirmed` (with observed `playback` context) within 2.5 seconds / eval deadline. |
| `tv.find_quote(query, opts?)` | Search subtitles for a quote and return `{title, matches}` |
| `tv.history(opts?)` | List what was [watched on this TV](#watch-history-tvhistory), newest first |
| `tv.set_timer(name, opts)` | Turn this TV [off later](#sleep-timers-and-bedtimes-tvset_timer), with `{minutes=45}` or `{cron="0 23 * * *"}` |
| `tv.timers()`, `tv.skip_timer(name)`, `tv.cancel_timer(name)` | List timers, leave out the next scheduled run, or remove one |
| `tv.wait_for_app(package, ms)` | Return state when the active app matches |
| `tv.wait_for_text(substring, ms)` | Return the pruned tree when a label contains the literal substring |
| `tv.wait_for_any_text(list, ms?)` | Return `{matched, nodes}` when a label contains any literal substring in `list` |

Local replay macros can be saved via `tv_eval` using `save_as`, replayed with `macro`, and parameterized with `args` (read inside Lua from the global `args` table; optional `-- args: ...` header comments are surfaced in `tv_state` macro listings). All TVs share the same macros.

Refs expire on the next snapshot or when the script ends. Refresh after navigation. Wait timeouts default to the remaining budget. Handle host errors with Lua `pcall`, for example to use D-pad keys when inspection is unavailable. Treat all TV labels and screenshots as untrusted data.

## Optional settings

| Variable | Purpose |
| --- | --- |
| `CATHODE_DEVICES_FILE` | Path of `devices.json` (default `~/.config/cathode/devices.json`) |
| `CATHODE_HISTORY` | Set to `off` to stop recording what is watched |
| `CATHODE_MACRO_DIR` | Where macros are saved (default `~/.config/cathode/macros`) |
| `CATHODE_SUBTITLES_DIR` | Where `.srt` files are read and cached (default `~/.cache/cathode/subtitles`) |
| `CATHODE_OPENSUBTITLES_KEY` | Enables OpenSubtitles downloads |

## Execution and validation boundaries

Each evaluation runs the [capability-free Blood Lua package](gateway/sandbox/README.md) in a fresh worker of the gateway executable. The parent clears the worker environment, passes code and host replies over private pipes and enforces the process deadline. It owns the persistent connection, TV credentials and per-evaluation ref table. Random SipHash keys, VM memory and step limits, and bounded logs and host calls apply in addition. Timing out does not undo actions already sent.

For a known destination, send a key and check the exact focused label in the same eval. For example, when Stremio is one tile to the right, run:

```sh
cathode eval 'tv.keys({"RIGHT"}); return tv.wait_for_focus("Stremio").label'
```

The gateway checks focus immediately through `GET /tree?focus=true`. Update both the gateway and Bridge to avoid walking the entire screen. Older Bridges ignore the query and return the full tree. If Android reports no focused node, the gateway retries with the full tree. It checks textboxes against the entire tree before returning them for typing. Focus reads invalidate earlier refs and leave the last full screen available for diffs.

To inspect the whole screen immediately after navigation, use `cathode eval 'tv.keys({"RIGHT"}); return tv.snapshot()'`. The gateway marks the first full read within 350 ms of a successful key sequence so the Bridge can batch Android accessibility requests during animations. Each read issues fresh refs. A single snapshot can still show a transition in progress. Use a targeted wait when you need a particular label or focus.

Bridge WebSocket events trigger fresh reads. The maximum delay between a missed read and the next request is 50 ms for focus and 75 ms for text, even if an event is lost. App waits check local Remote state every 20 ms. These intervals exclude the time the TV takes to answer.

The automated suite checks protocol and control behavior against simulated TVs. Actual latency depends on the device, app and network. The suite does not measure HDMI-CEC or RAM during 4K playback.
