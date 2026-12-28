# Cathode v1 Android TV Remote Sidecar

Local-only (`127.0.0.1`) Python HTTP sidecar wrapping pinned `androidtvremote2==0.3.3` for the Cathode v1 fast control plane.

The [gateway](../README.md) defaults to native Remote v2. To use this sidecar for remote control, set `CATHODE_REMOTE_MODE=sidecar` in the gateway's environment.

## Features

- **Pinned runtime dependencies**: `androidtvremote2==0.3.3`, `aiohttp==3.14.5`.
- **Interactive PIN pairing CLI** with private credential storage (`0700` cert directory, `0600` cert and private key files created atomically).
- **Persistent mTLS connection** with automatic exponential backoff reconnect (`0.5s` -> `30s`) across TV sleep/wake cycles and offline startup.
- **Zero-latency cached state** (`GET /state`) updated from protocol callbacks without blocking behind in-flight controls.
- **Serialized controls** (`asyncio.Lock`) with strict input validation, bounded batches/payloads, and `X-Timeout-Ms` remaining-budget enforcement.
- **Loopback-only HTTP server**: strictly refuses any bind address other than `127.0.0.1` (default port `8788`).

## Setup

Using `uv` (recommended):

```bash
cd sidecar
uv venv
uv pip install -e ".[dev]"
source .venv/bin/activate
```

Or with `pip`:

```bash
cd sidecar
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt -e .
source .venv/bin/activate
```

## Initial PIN Pairing

Pair once against the Android TV on your LAN (stores `client.crt` and `client.key` in `~/.config/cathode/certs` by default):

```bash
cathode-sidecar pair --host <TV_IP>
```

You will be prompted for the 6-character hexadecimal PIN displayed on the TV screen.

## Running the Sidecar

```bash
cathode-sidecar serve --host <TV_IP> --port 8788
```

Environment variables (CLI flags override env vars):

| Variable | Default | Description |
| --- | --- | --- |
| `CATHODE_TV_HOST` | *(required)* | Android TV IP/hostname |
| `CATHODE_SIDECAR_HOST` | `127.0.0.1` | Must remain `127.0.0.1` |
| `CATHODE_SIDECAR_PORT` | `8788` | Local HTTP port |
| `CATHODE_API_PORT` | `6466` | Android TV Remote v2 API port |
| `CATHODE_PAIR_PORT` | `6467` | Android TV Remote v2 pairing port |
| `CATHODE_CLIENT_NAME` | `Cathode` | Client name shown during pairing |
| `CATHODE_CERT_DIR` | `~/.config/cathode/certs` | Directory for `client.crt` / `client.key` |
| `CATHODE_CERT_FILE` | `<cert_dir>/client.crt` | Explicit client cert path |
| `CATHODE_KEY_FILE` | `<cert_dir>/client.key` | Explicit client private key path |
| `CATHODE_ENABLE_IME` | `true` | Enable IME feature (required for `active_app` and `/text`) |
| `CATHODE_LOG_LEVEL` | `INFO` | `DEBUG`, `INFO`, `WARNING`, `ERROR` |

## Accessibility

The same listener serves [inspection](inspection/README.md) and an internal `GET /wait` endpoint. Native mode subscribes to the TV's authenticated WebSocket. A disconnect reverts to polling while the sidecar reconnects. Missing inspection credentials leave the four remote routes available.

## HTTP API (`http://127.0.0.1:8788`)

All routes accept an optional `X-Timeout-Ms` integer header specifying the caller's remaining timeout budget (capped at `20000` ms; default `10000` ms). All non-2xx responses return `{"error": "<message>"}`.

- **`GET /state`** -> `200 OK`
  ```json
  {
    "power": true,
    "active_app": "com.google.android.tvlauncher",
    "volume": 12,
    "muted": false,
    "connected": true
  }
  ```
  Fields not yet reported by the TV are `null`. Never blocks behind active control commands.

- **`POST /launch`** -> `200 OK` `{"ok": true}`
  ```json
  {"target": "com.stremio.one"}
  ```
  Accepts an Android package ID (e.g. `com.stremio.one`) or deep-link URI (e.g. `https://www.youtube.com/watch?v=...`, `stremio://...`).

- **`POST /keys`** -> `200 OK` `{"ok": true}`
  ```json
  {"keys": ["DPAD_DOWN", "DPAD_CENTER"], "delay_ms": 40}
  ```
  Accepts canonical `KEYCODE_*` names, short forms (`DPAD_DOWN`, `HOME`, `BACK`), or common aliases (`UP`, `DOWN`, `LEFT`, `RIGHT`, `OK`, `SELECT`, `PLAY_PAUSE`). Defaults `delay_ms` to `40`. Bounds: `1..100` keys, `0..5000` ms delay, total batch delay `<= 20000` ms.

- **`POST /text`** -> `200 OK` `{"ok": true}`
  ```json
  {"text": "Severance", "submit": true}
  ```
  Injects `1..512` characters (no ASCII control characters) via Android TV IME and optionally sends `KEYCODE_ENTER` when `submit` is `true`.

### Error Status Codes

- `400`: Validation error, malformed JSON, invalid `X-Timeout-Ms`.
- `404` / `405`: Unknown path or unsupported HTTP method.
- `413`: Request body exceeds `64 KiB`.
- `503`: TV remote is disconnected, reconnecting, or requires re-pairing.
- `504`: `X-Timeout-Ms` budget exhausted before or during execution.

## Tests

Hardware-free test suite (does not contact any TV or perform pairing):

```bash
cd sidecar
uv run --with ".[dev]" pytest
```

## Notes & Limitations

- `androidtvremote2` `send_text` relies on Android TV's Remote IME protocol (`enable_ime=True`); some apps or virtual keyboards may ignore IME batch edits and require D-pad navigation via `/keys`.
- `volume` and `muted` may remain `null` on devices using fixed-volume / HDMI-CEC audio control where Android TV does not emit `remote_set_volume_level` events.
- `AndroidTVRemoteAdapter` inspects `androidtvremote2==0.3.3` internals (`_remote_message_protocol.on_con_lost`, `_remote_message_protocol.transport`, `_ssl_context`) to detect idle/sleep disconnects and avoid silent drops on closed transports; this is pinned to `0.3.3` and verified by `tests/test_package_api_contract.py`.
