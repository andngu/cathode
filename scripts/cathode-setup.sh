#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "${SCRIPT_DIR}/.." && pwd)"

TV_IP=""
BIND_IP="127.0.0.1"
PORT="8787"
BRIDGE_PORT="8765"
APK_PATH=""
USE_SYSTEMD=false
SKIP_PAIR=false

A11Y_SERVICE="dev.cathode.bridge/dev.cathode.bridge.accessibility.CathodeAccessibilityService"
MEDIA_LISTENER="dev.cathode.bridge/dev.cathode.bridge.media.CathodeMediaListenerService"

usage() {
    cat <<'EOF'
Usage: ./scripts/cathode-setup.sh <tv-ip> [options]

Options:
  --bind <gateway-bind-ip>  Address for the MCP gateway to bind (default: 127.0.0.1)
  --port <8787>             Port for the MCP gateway (default: 8787)
  --apk <path>              Path to Cathode Bridge APK (default: release or debug APK in android/)
  --systemd                 Install ~/.local/bin/cathode and enable systemd --user unit
  --skip-pair               Skip Remote v2 pairing
  -h, --help                Show this help message
EOF
}

die() {
    printf 'error: %s\n' "$*" >&2
    exit 1
}

info() {
    printf '==> %s\n' "$*"
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --bind)
            [[ $# -ge 2 ]] || die "--bind requires a value"
            BIND_IP="$2"
            shift 2
            ;;
        --port)
            [[ $# -ge 2 ]] || die "--port requires a value"
            PORT="$2"
            shift 2
            ;;
        --apk)
            [[ $# -ge 2 ]] || die "--apk requires a value"
            APK_PATH="$2"
            shift 2
            ;;
        --systemd)
            USE_SYSTEMD=true
            shift
            ;;
        --skip-pair)
            SKIP_PAIR=true
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        -*)
            die "unknown option: $1"
            ;;
        *)
            if [[ -z "$TV_IP" ]]; then
                TV_IP="$1"
                shift
            else
                die "unexpected positional argument: $1"
            fi
            ;;
    esac
done

[[ -n "$TV_IP" ]] || { usage >&2; die "missing required <tv-ip> argument"; }
[[ "$PORT" =~ ^[0-9]+$ ]] && (( PORT >= 1 && PORT <= 65535 )) || die "invalid --port: $PORT"

# 1. Locate adb and build/cathode
find_adb() {
    if command -v adb >/dev/null 2>&1; then
        command -v adb
        return 0
    fi
    local fallback="/tmp/cathode-android-toolchain/android-sdk/platform-tools/adb"
    if [[ -x "$fallback" ]]; then
        printf '%s\n' "$fallback"
        return 0
    fi
    return 1
}

ADB="$(find_adb)" || die "adb not found in PATH or /tmp/cathode-android-toolchain/android-sdk/platform-tools/adb"
command -v curl >/dev/null 2>&1 || die "curl is required"

GATEWAY_BIN="${REPO_ROOT}/build/cathode"
if [[ ! -x "$GATEWAY_BIN" ]]; then
    info "Building gateway binary (${GATEWAY_BIN})"
    (cd "$REPO_ROOT" && make build)
fi
[[ -x "$GATEWAY_BIN" ]] || die "failed to build ${GATEWAY_BIN}"

# 2. Locate Bridge APK
if [[ -n "$APK_PATH" ]]; then
    [[ -f "$APK_PATH" ]] || die "APK not found: $APK_PATH"
else
    RELEASE_APK="${REPO_ROOT}/android/app/build/outputs/apk/release/app-release.apk"
    DEBUG_APK="${REPO_ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"
    if [[ -f "$RELEASE_APK" ]]; then
        APK_PATH="$RELEASE_APK"
    elif [[ -f "$DEBUG_APK" ]]; then
        APK_PATH="$DEBUG_APK"
    else
        die "Bridge APK not found (checked ${RELEASE_APK} and ${DEBUG_APK}); build with 'make android-test' or pass --apk <path>"
    fi
fi

# 3. Connect ADB and sideload APK
ADB_SERIAL="${TV_IP}:5555"
info "Connecting ADB to ${ADB_SERIAL}"
"$ADB" connect "$ADB_SERIAL" >/dev/null
"$ADB" -s "$ADB_SERIAL" get-state >/dev/null 2>&1 || die "ADB could not reach ${ADB_SERIAL}"

info "Installing Cathode Bridge APK (${APK_PATH})"
"$ADB" -s "$ADB_SERIAL" install -r "$APK_PATH" >/dev/null

# Helper to append a component to a colon-separated secure setting without clobbering existing entries
append_secure_setting() {
    local key="$1"
    local component="$2"
    local current updated

    current="$("$ADB" -s "$ADB_SERIAL" shell settings get secure "$key" | tr -d '\r\n')"
    case ":$current:" in
        *":$component:"*)
            return 0
            ;;
        ::|:null:)
            updated="$component"
            ;;
        *)
            updated="${current}:${component}"
            ;;
    esac
    "$ADB" -s "$ADB_SERIAL" shell settings put secure "$key" "$updated"
}

# 4. Enable Accessibility Service (preserving existing services)
info "Enabling CathodeAccessibilityService"
append_secure_setting enabled_accessibility_services "$A11Y_SERVICE"
"$ADB" -s "$ADB_SERIAL" shell settings put secure accessibility_enabled 1

# 5. Enable Media Notification Listener (preserving existing listeners)
info "Enabling CathodeMediaListenerService"
append_secure_setting enabled_notification_listeners "$MEDIA_LISTENER"
"$ADB" -s "$ADB_SERIAL" shell cmd notification allow_listener "$MEDIA_LISTENER" >/dev/null 2>&1 || true

# 5b. Keep Cathode Bridge exempt from idle Doze throttling
info "Whitelisting Cathode Bridge from Doze"
"$ADB" -s "$ADB_SERIAL" shell dumpsys deviceidle whitelist +dev.cathode.bridge >/dev/null 2>&1 || true
"$ADB" -s "$ADB_SERIAL" shell appops set dev.cathode.bridge RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true

# 6. Prepare ~/.config/cathode/certs (0700) and ~/.config/cathode/env (0600)
CONFIG_DIR="${HOME}/.config/cathode"
CERT_DIR="${CONFIG_DIR}/certs"
ENV_FILE="${CONFIG_DIR}/env"

mkdir -p "$CONFIG_DIR" "$CERT_DIR"
chmod 0700 "$CONFIG_DIR" "$CERT_DIR"

read_env_var() {
    local file="$1"
    local key="$2"
    local line val=""
    [[ -f "$file" ]] || return 0
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line%$'\r'}"
        case "$line" in
            "${key}="*)
                val="${line#*=}"
                ;;
        esac
    done < "$file"
    # Strip optional surrounding single or double quotes
    if [[ "$val" == \"*\" && "$val" == *\" && ${#val} -ge 2 ]]; then
        val="${val:1:${#val}-2}"
    elif [[ "$val" == \'*\' && "$val" == *\' && ${#val} -ge 2 ]]; then
        val="${val:1:${#val}-2}"
    fi
    printf '%s' "$val"
}

generate_token() {
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -hex 32
    elif command -v python3 >/dev/null 2>&1; then
        python3 -c 'import secrets; print(secrets.token_hex(32))'
    else
        od -An -tx1 -N32 /dev/urandom | tr -d ' \n'
        printf '\n'
    fi
}

CATHODE_INSPECTION_TOKEN="$(read_env_var "$ENV_FILE" "CATHODE_INSPECTION_TOKEN")"
CATHODE_TOKEN="$(read_env_var "$ENV_FILE" "CATHODE_TOKEN")"

if [[ -z "$CATHODE_INSPECTION_TOKEN" ]]; then
    CATHODE_INSPECTION_TOKEN="$(generate_token)"
fi
if [[ -z "$CATHODE_TOKEN" ]]; then
    CATHODE_TOKEN="$(generate_token)"
fi

info "Writing ${ENV_FILE} (mode 0600)"
(
    umask 077
    tmp_env="$(mktemp "${CONFIG_DIR}/env.XXXXXX")"
    cat > "$tmp_env" <<EOF
CATHODE_TV_HOST=${TV_IP}
CATHODE_CERT_DIR=${CERT_DIR}
CATHODE_INSPECTION_URL=http://${TV_IP}:${BRIDGE_PORT}
CATHODE_INSPECTION_TOKEN=${CATHODE_INSPECTION_TOKEN}
CATHODE_TOKEN=${CATHODE_TOKEN}
CATHODE_BIND=${BIND_IP}
CATHODE_PORT=${PORT}
EOF
    chmod 0600 "$tmp_env"
    mv "$tmp_env" "$ENV_FILE"
)

# 7. Provision Cathode Bridge via ADB broadcast
info "Provisioning Cathode Bridge on ${TV_IP}:${BRIDGE_PORT}"
"$ADB" -s "$ADB_SERIAL" shell am broadcast \
    -n dev.cathode.bridge/.config.ProvisionReceiver \
    -a dev.cathode.bridge.ACTION_PROVISION \
    --es host "$TV_IP" \
    --ei port "$BRIDGE_PORT" \
    --es token "$CATHODE_INSPECTION_TOKEN" \
    --ez enable true >/dev/null

# 8. Wait up to 10s for http://<tv-ip>:8765/tree to return HTTP 200
info "Waiting for Cathode Bridge at http://${TV_IP}:${BRIDGE_PORT}/tree"
BRIDGE_READY=false
for _ in $(seq 1 10); do
    http_code="$(
        printf 'header = "Authorization: Bearer %s"\n' "$CATHODE_INSPECTION_TOKEN" \
            | curl -sS -o /dev/null -w '%{http_code}' --connect-timeout 2 --max-time 3 -K - \
                "http://${TV_IP}:${BRIDGE_PORT}/tree" 2>/dev/null || printf '000'
    )"
    if [[ "$http_code" == "200" ]]; then
        BRIDGE_READY=true
        break
    fi
    sleep 1
done

if [[ "$BRIDGE_READY" != true ]]; then
    die "Cathode Bridge did not return HTTP 200 at http://${TV_IP}:${BRIDGE_PORT}/tree within 10s"
fi
info "Cathode Bridge is ready (HTTP 200)"

# 9. Pair Remote v2 unless --skip-pair or peer.sha256 already exists
PEER_PIN="${CERT_DIR}/peer.sha256"
if [[ "$SKIP_PAIR" == true ]]; then
    info "Skipping Remote v2 pairing (--skip-pair)"
elif [[ -f "$PEER_PIN" ]]; then
    info "Existing Remote v2 pin found at ${PEER_PIN}; skipping pairing"
else
    info "Starting Remote v2 pairing (enter the 6-digit hex code shown on your TV)"
    CATHODE_TV_HOST="$TV_IP" CATHODE_CERT_DIR="$CERT_DIR" "$GATEWAY_BIN" pair
fi

# 10. Optional systemd --user installation
if [[ "$USE_SYSTEMD" == true ]]; then
    info "Installing cathode binary and systemd --user unit"
    mkdir -p "${HOME}/.local/bin" "${HOME}/.config/systemd/user"
    install -m 0755 "$GATEWAY_BIN" "${HOME}/.local/bin/cathode"
    cp "${REPO_ROOT}/deploy/cathode.service" "${HOME}/.config/systemd/user/cathode.service"
    systemctl --user daemon-reload
    systemctl --user enable --now cathode
fi

# 11. Summary (never print raw tokens)
cat <<EOF

Cathode setup complete.
  TV host:          ${TV_IP}
  Bridge endpoint:  http://${TV_IP}:${BRIDGE_PORT}
  MCP endpoint:     http://${BIND_IP}:${PORT}/mcp
  Config & tokens:  ${ENV_FILE} (mode 0600)
  Certificates:     ${CERT_DIR} (mode 0700)
EOF

if [[ "$USE_SYSTEMD" == true ]]; then
    printf '  Service:          systemd --user unit "cathode" enabled and started\n'
else
    printf '  Next step:        set -a && source %s && set +a && %s\n' "$ENV_FILE" "$GATEWAY_BIN"
fi
