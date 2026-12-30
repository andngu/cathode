# /// script
# requires-python = ">=3.11"
# dependencies = ["aiohttp", "androidtvremote2==0.3.3", "cryptography", "pytest"]
# ///
"""Run one Cathode CLI command against a disposable loopback TV and Bridge."""

import asyncio
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile

from aiohttp import web
from aiohttp.test_utils import TestServer

from test_remote import (
    CATHODE_BIN,
    LOOPBACK,
    MockAndroidTV,
    RemoteKeyCode,
    _CathodeGateway,
    _clean_env,
    _run_cathode_pair,
)

YOUTUBE = "com.google.android.youtube.tv"


async def demo(args: list[str], home: Path) -> int:
    scenario = args.pop(0) if args[0].startswith("--") else ""
    asleep = scenario == "--asleep"
    token = secrets.token_hex(32)
    position = 125_000
    screen = "YouTube"

    async def bridge(request):
        nonlocal position, screen
        if request.headers.get("Authorization") != f"Bearer {token}":
            raise web.HTTPUnauthorized()
        if request.path == "/tree":
            if asleep:
                return web.json_response([])
            label = screen
            if screen == "Search":
                for msg in session.wait_for_messages(lambda _: True):
                    for edit in msg.remote_ime_batch_edit.edit_info:
                        label = edit.text_field_status.value
            return web.json_response(
                [
                    dict(
                        id=screen,
                        label=label,
                        visible=True,
                        focused=True,
                        focusable=True,
                        clickable=True,
                        role="textbox" if screen == "Search" else "button",
                        bounds=[0, 0, 300, 100],
                    )
                ]
            )
        if request.path == "/action":
            action = await request.json()
            if action["id"] != screen:
                return web.json_response({"ok": False})
            if action["action"] in ("click", "focus_and_click") and screen == "YouTube":
                screen = "Search"
                tv.send_ime_key_inject(
                    session, app_package=YOUTUBE, counter=2, field_counter=2
                )
            return web.json_response({"ok": True, "focused": True} if action["action"] == "focus_and_click" else {"ok": True})
        if request.path == "/playback":
            if asleep or scenario == "--no-media":
                return web.json_response(
                    dict(
                        available=asleep,
                        state="idle",
                        playing=False,
                        positionMs=0,
                        durationMs=0,
                    )
                )
            state = "playing"
            for msg in session.wait_for_messages(lambda _: True):
                key = msg.remote_key_inject.key_code
                if key == RemoteKeyCode.KEYCODE_MEDIA_PAUSE:
                    state = "paused"
                elif key == RemoteKeyCode.KEYCODE_MEDIA_PLAY:
                    state = "playing"
            return web.json_response(
                dict(
                    available=True,
                    playing=state == "playing",
                    state=state,
                    title="Cathode Demo",
                    packageName=YOUTUBE,
                    positionMs=position,
                    durationMs=600_000,
                )
            )
        if request.path == "/seek":
            if asleep or scenario == "--no-media":
                return web.json_response({"ok": False})
            position = min(600_000, (await request.json())["positionMs"])
            return web.json_response({"ok": True})
        raise web.HTTPNotFound()

    app = web.Application()
    app.router.add_route("*", "/{route}", bridge)
    certs = home / "certs"
    async with TestServer(app) as server:
        with MockAndroidTV(
            initial_app="com.google.android.tvlauncher", initial_power=not asleep
        ) as tv:
            paired, _ = _run_cathode_pair(
                cert_dir=certs,
                mock_tv=tv,
                tmp_home=home,
                pin_provider=lambda s: s.pin,
            )
            if paired.returncode:
                raise RuntimeError(paired.stderr)
            with _CathodeGateway(
                cert_dir=certs,
                mock_tv=tv,
                tmp_home=home,
                CATHODE_INSPECTION_URL=str(server.make_url("/")),
                CATHODE_INSPECTION_TOKEN=token,
                CATHODE_HISTORY="off",
            ) as gw:
                session = tv.wait_for_api_ready()
                gw.wait_state(
                    lambda s: s.get("power") == tv.initial_power
                    and s.get("active_app") == tv.initial_app
                )
                env = _clean_env(
                    home,
                    CATHODE_BIND=LOOPBACK,
                    CATHODE_PORT=str(gw.port),
                    CATHODE_TOKEN=gw.token,
                )
                result = await asyncio.to_thread(
                    subprocess.run, [CATHODE_BIN, *args], env=env
                )
                return result.returncode


if __name__ == "__main__":
    if not CATHODE_BIN.is_file():
        sys.exit("Run make build or install the release binary at build/cathode first.")
    command = 2 if sys.argv[1:2] in (["--asleep"], ["--no-media"]) else 1
    if sys.argv[command : command + 1] not in (["state"], ["eval"], ["doctor"]):
        sys.exit(
            "Usage: uv run tests/demo.py [--asleep|--no-media] {state|doctor|eval} [options] [Lua]"
        )
    print("Simulated TV • isolated loopback session", file=sys.stderr)
    with tempfile.TemporaryDirectory() as directory:
        sys.exit(asyncio.run(demo(sys.argv[1:], Path(directory))))
