"""Comprehensive unittest suite for XiaoAi Bridge SDK, CLI, Workflow, VLM, and Schema."""

from __future__ import annotations

import base64
import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import parse_qs, urlparse

CLIENT_DIR = Path(__file__).resolve().parent.parent
if str(CLIENT_DIR) not in sys.path:
    sys.path.insert(0, str(CLIENT_DIR))

from xaibridge import (  # noqa: E402
    EXPECTED_HOOKS,
    STAND_IN_PRESETS,
    AiSession,
    BridgeTimeoutError,
    ConnectionAuthError,
    ExitCode,
    InvalidArgsError,
    RemoteExecutionError,
    SessionInterruptedError,
    VLMAgent,
    WorkflowEngine,
    XaiBridge,
    build_schema,
    dispatch_openai_tool,
    resolve_token,
    run_workflow,
    validate_action,
)
from xaibridge.cli import main as cli_main  # noqa: E402

MOCK_TOKEN = "test-secret-token-12345"
FAKE_JPEG = b"\xff\xd8\xff\xe0MOCK_JPEG_BYTES\xff\xd9"
FAKE_PNG = b"\x89PNG\r\n\x1a\nMOCK_PNG_BYTES"


class MockBridgeState:
    def __init__(self) -> None:
        self.reset()

    def reset(self) -> None:
        self.token = MOCK_TOKEN
        self.screen_width = 1440
        self.screen_height = 3200
        self.input_ready = True
        self.hooks = {h: True for h in EXPECTED_HOOKS}
        self.fg_pkg = "com.miui.home"
        self.fg_activity = "com.miui.home.launcher.Launcher"
        self.fg_sequence: List[Tuple[str, str]] = []
        self.mitm: Optional[Dict[str, Any]] = None
        self.running = False
        self.fail_next: Dict[str, int] = {}
        self.delay_next: Dict[str, float] = {}
        self.requests: List[Dict[str, Any]] = []
        self.session_endpoints_enabled = True
        self.session_cond = threading.Condition()
        self.session_counter = 0
        self.session: Dict[str, Any] = {
            "session_id": None,
            "state": "idle",
            "seq": 0,
            "status": "",
            "reason": "",
            "keep_awake": False,
            "overlay_mode": "none",
            "started_at_ms": 0,
            "updated_at_ms": 0,
            "expires_at_ms": 0,
            "ttl_ms": 0,
        }

    def set_session_state(self, new_state: str, *, reason: str = "", status: Optional[str] = None) -> Dict[str, Any]:
        with self.session_cond:
            now_ms = int(time.time() * 1000)
            self.session["state"] = new_state
            self.session["seq"] = int(self.session.get("seq", 0)) + 1
            self.session["updated_at_ms"] = now_ms
            if reason:
                self.session["reason"] = reason
            if status is not None:
                self.session["status"] = status
            self.session_cond.notify_all()
            return dict(self.session)


def make_handler(state: MockBridgeState):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

        def _send_json(self, status: int, payload: Dict[str, Any]) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            try:
                self.wfile.write(raw)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def _check_auth(self) -> bool:
            auth = self.headers.get("Authorization", "")
            x_tok = self.headers.get("X-Bridge-Token", "")
            if auth == f"Bearer {state.token}" or x_tok == state.token:
                return True
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return False

        def _read_json(self) -> Dict[str, Any]:
            length = int(self.headers.get("Content-Length") or 0)
            if length == 0:
                return {}
            raw = self.rfile.read(length)
            return json.loads(raw.decode("utf-8"))

        def _maybe_delay(self, path: str) -> None:
            delay = state.delay_next.pop(path, 0.0)
            if delay > 0:
                time.sleep(delay)

        def _maybe_fail(self, path: str) -> bool:
            remaining = state.fail_next.get(path, 0)
            if remaining > 0:
                state.fail_next[path] = remaining - 1
                self._send_json(500, {"ok": False, "error": f"injected failure on {path}"})
                return True
            return False

        def do_GET(self) -> None:  # noqa: N802
            parsed = urlparse(self.path)
            path = parsed.path
            qs = {k: v[0] for k, v in parse_qs(parsed.query).items()}
            state.requests.append({"method": "GET", "path": path, "query": qs})
            self._maybe_delay(path)

            if path == "/health":
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "service": "xiaoai-bridge",
                        "version": "1.0.0",
                        "pid": 4321,
                        "port": 18321,
                        "screen_width": state.screen_width,
                        "screen_height": state.screen_height,
                        "input_ready": state.input_ready,
                        "hooks": dict(state.hooks),
                    },
                )
                return

            if not self._check_auth():
                return
            if self._maybe_fail(path):
                return

            if path == "/device/foreground":
                if state.fg_sequence:
                    state.fg_pkg, state.fg_activity = state.fg_sequence.pop(0)
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "pkg": state.fg_pkg,
                        "activity": state.fg_activity,
                        "tasks": [
                            {
                                "task_id": 101,
                                "pkg": state.fg_pkg,
                                "activity": state.fg_activity,
                                "base_pkg": state.fg_pkg,
                                "num_activities": 2,
                            }
                        ],
                    },
                )
                return

            if path == "/device/screenshot":
                fmt = qs.get("format", "jpeg")
                body = FAKE_PNG if fmt == "png" else FAKE_JPEG
                ctype = "image/png" if fmt == "png" else "image/jpeg"
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return

            if path == "/session/state":
                if not state.session_endpoints_enabled:
                    self._send_json(404, {"ok": False, "error": f"not found: {path}"})
                    return
                since_seq = int(qs["since_seq"]) if "since_seq" in qs else None
                wait_ms = int(qs.get("wait_change_ms", "0"))
                with state.session_cond:
                    if since_seq is not None and wait_ms > 0 and state.session["seq"] == since_seq:
                        state.session_cond.wait(timeout=wait_ms / 1000.0)
                    snap = dict(state.session)
                self._send_json(200, {"ok": True, "session": snap})
                return

            if path == "/xiaoai/status":
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "running": state.running,
                        "hooks": dict(state.hooks),
                        "mitm": state.mitm,
                    },
                )
                return

            self._send_json(404, {"ok": False, "error": f"not found: {path}"})

        def do_POST(self) -> None:  # noqa: N802
            parsed = urlparse(self.path)
            path = parsed.path
            body = self._read_json()
            state.requests.append({"method": "POST", "path": path, "body": body})
            self._maybe_delay(path)

            if not self._check_auth():
                return
            if self._maybe_fail(path):
                return

            if path == "/session/begin":
                if not state.session_endpoints_enabled:
                    self._send_json(404, {"ok": False, "error": f"not found: {path}"})
                    return
                with state.session_cond:
                    now_ms = int(time.time() * 1000)
                    state.session_counter += 1
                    ttl_ms = int(body.get("ttl_ms", 120000))
                    state.session = {
                        "session_id": f"s_{state.session_counter}",
                        "state": "active",
                        "seq": int(state.session.get("seq", 0)) + 1,
                        "status": str(body.get("status", "AI 正在操作手机")),
                        "reason": "",
                        "keep_awake": bool(body.get("keep_awake", True)),
                        "overlay_mode": "native",
                        "started_at_ms": now_ms,
                        "updated_at_ms": now_ms,
                        "expires_at_ms": now_ms + ttl_ms,
                        "ttl_ms": ttl_ms,
                    }
                    state.session_cond.notify_all()
                    snap = dict(state.session)
                self._send_json(200, {"ok": True, "session": snap})
                return

            if path == "/session/status":
                if not state.session_endpoints_enabled:
                    self._send_json(404, {"ok": False, "error": f"not found: {path}"})
                    return
                with state.session_cond:
                    cur = state.session["state"]
                    if cur == "user_taken_over":
                        self._send_json(409, {"ok": False, "error": "user taken over", "error_code": "USER_TAKEN_OVER", "session": dict(state.session)})
                        return
                    if cur == "user_ended":
                        self._send_json(409, {"ok": False, "error": "user ended", "error_code": "USER_ENDED", "session": dict(state.session)})
                        return
                    if cur != "active":
                        self._send_json(409, {"ok": False, "error": "no active session", "error_code": "NO_ACTIVE_SESSION", "session": dict(state.session)})
                        return
                    now_ms = int(time.time() * 1000)
                    state.session["status"] = str(body.get("status", state.session["status"]))
                    state.session["seq"] += 1
                    state.session["updated_at_ms"] = now_ms
                    if body.get("extend_ttl_ms"):
                        ext = int(body["extend_ttl_ms"])
                        state.session["ttl_ms"] = ext
                        state.session["expires_at_ms"] = now_ms + ext
                    state.session_cond.notify_all()
                    snap = dict(state.session)
                self._send_json(200, {"ok": True, "session": snap})
                return

            if path == "/session/end":
                if not state.session_endpoints_enabled:
                    self._send_json(404, {"ok": False, "error": f"not found: {path}"})
                    return
                with state.session_cond:
                    now_ms = int(time.time() * 1000)
                    state.session["state"] = "idle"
                    state.session["reason"] = str(body.get("reason", "client_end"))
                    state.session["keep_awake"] = False
                    state.session["seq"] += 1
                    state.session["updated_at_ms"] = now_ms
                    state.session_cond.notify_all()
                    snap = dict(state.session)
                self._send_json(200, {"ok": True, "session": snap})
                return

            if path.startswith("/device/") and state.session["state"] in ("user_taken_over", "user_ended"):
                ec = "USER_TAKEN_OVER" if state.session["state"] == "user_taken_over" else "USER_ENDED"
                self._send_json(409, {"ok": False, "error": f"blocked: {ec}", "error_code": ec, "session": dict(state.session)})
                return

            if path == "/device/tap":
                x = body.get("x")
                y = body.get("y")
                if x is None and "nx" in body:
                    x = int(round(body["nx"] * state.screen_width))
                    y = int(round(body["ny"] * state.screen_height))
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "x": x,
                        "y": y,
                        "duration_ms": body.get("duration_ms", 50),
                    },
                )
                return

            if path == "/device/swipe":
                self._send_json(200, {"ok": True})
                return

            if path == "/device/key":
                self._send_json(200, {"ok": True, "keycode": body.get("keycode")})
                return

            if path == "/device/type":
                self._send_json(200, {"ok": True, "mode": "ime"})
                return

            if path == "/device/launch":
                if body.get("pkg"):
                    state.fg_pkg = body["pkg"]
                    state.fg_activity = body.get("activity") or f"{body['pkg']}.MainActivity"
                self._send_json(200, {"ok": True, "intent": body.get("pkg") or body.get("uri")})
                return

            if path == "/xiaoai/stop":
                state.running = False
                self._send_json(200, {"ok": True})
                return

            if path == "/xiaoai/mitm":
                if body.get("clear"):
                    state.mitm = None
                    self._send_json(200, {"ok": True, "cleared": True})
                else:
                    state.mitm = dict(body)
                    self._send_json(200, {"ok": True, "mitm": state.mitm})
                return

            if path == "/xiaoai/run":
                if body.get("target_pkg") and body.get("launch_target_first"):
                    state.fg_pkg = body["target_pkg"]
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "status": "completed",
                        "sent_goal": body.get("goal"),
                        "elapsed_ms": 1234,
                        "ui_agent_entered": True,
                        "last_phase": "finished",
                        "upstream_spoof_count": 3,
                        "downstream_rewrite_count": 2,
                        "redirect_count": 1,
                        "foreground": {"pkg": state.fg_pkg, "activity": state.fg_activity},
                        "instructions": ["tap(500,800)"],
                        "blocked_actions": ["escape_to_standin"],
                    },
                )
                return

            self._send_json(404, {"ok": False, "error": f"not found: {path}"})

    return Handler


def run_cli_capture(argv: List[str]) -> Tuple[int, str, str]:
    out_buf = io.StringIO()
    err_buf = io.StringIO()
    with contextlib.redirect_stdout(out_buf), contextlib.redirect_stderr(err_buf):
        code = cli_main(argv)
    return code, out_buf.getvalue(), err_buf.getvalue()


class TestXaiBridgeSuite(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.state = MockBridgeState()
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(cls.state))
        cls.port = cls.server.server_address[1]
        cls.base_url = f"http://127.0.0.1:{cls.port}"
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self) -> None:
        self.state.reset()
        self.client = XaiBridge(base_url=self.base_url, token=MOCK_TOKEN, timeout=5.0)

    # ------------------------------------------------------------------
    # 1. Token resolution priority & ADB mode
    # ------------------------------------------------------------------

    def test_token_resolution_priority_and_adb(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            cache_file = Path(tmp) / "cache_token"
            device_file = Path(tmp) / "device_token"
            device_file.write_text("from-device\n", encoding="utf-8")
            cache_file.write_text("from-cache\n", encoding="utf-8")

            # Priority 1: explicit arg
            tok, src = resolve_token(
                "from-arg",
                env={"XAIBRIDGE_TOKEN": "from-env"},
                cache_path=cache_file,
                device_token_path=device_file,
            )
            self.assertEqual((tok, src), ("from-arg", "arg"))

            # Priority 2: env var
            tok, src = resolve_token(
                None,
                env={"XAIBRIDGE_TOKEN": "from-env"},
                cache_path=cache_file,
                device_token_path=device_file,
            )
            self.assertEqual((tok, src), ("from-env", "env"))

            # Priority 3: cache file
            tok, src = resolve_token(
                None,
                env={},
                cache_path=cache_file,
                device_token_path=device_file,
            )
            self.assertEqual((tok, src), ("from-cache", "cache"))

            # Priority 4: on-device file
            cache_file.unlink()
            tok, src = resolve_token(
                None,
                env={},
                cache_path=cache_file,
                device_token_path=device_file,
            )
            self.assertEqual((tok, src), ("from-device", "device_file"))

            # Priority 5: ADB mode (mocked runner)
            device_file.unlink()
            adb_calls: List[List[str]] = []

            def fake_runner(cmd: List[str], **kwargs: Any) -> subprocess.CompletedProcess:
                adb_calls.append(cmd)
                if "forward" in cmd:
                    return subprocess.CompletedProcess(cmd, 0, stdout="18321\n", stderr="")
                return subprocess.CompletedProcess(cmd, 0, stdout="from-adb-root\n", stderr="")

            tok, src = resolve_token(
                None,
                env={},
                cache_path=cache_file,
                device_token_path=device_file,
                adb=True,
                adb_serial="SER123",
                port=18321,
                runner=fake_runner,
            )
            self.assertEqual((tok, src), ("from-adb-root", "adb"))
            self.assertEqual(len(adb_calls), 2)
            self.assertEqual(adb_calls[0][:4], ["adb", "-s", "SER123", "forward"])
            self.assertIn("su", adb_calls[1])
            self.assertEqual(cache_file.read_text(encoding="utf-8").strip(), "from-adb-root")

    # ------------------------------------------------------------------
    # 2. All 12 SDK endpoints + auth header modes
    # ------------------------------------------------------------------

    def test_all_sdk_endpoints(self) -> None:
        # /health without token
        anon = XaiBridge(base_url=self.base_url, token=None, env={}, cache_path=Path("/nonexistent/cache"), device_token_path=Path("/nonexistent/dev"))
        h = anon.health()
        self.assertTrue(h["ok"])
        self.assertEqual(h["screen_width"], 1440)
        self.assertEqual(len(h["hooks"]), 8)

        # X-Bridge-Token auth header mode
        x_client = XaiBridge(base_url=self.base_url, token=MOCK_TOKEN, auth_header="x-bridge-token")
        fg = x_client.foreground()
        self.assertEqual(fg["pkg"], "com.miui.home")
        self.assertEqual(len(fg["tasks"]), 1)

        # screenshot jpeg & png + file save
        with tempfile.TemporaryDirectory() as tmp:
            jpg_path = Path(tmp) / "shot.jpg"
            raw_jpg = self.client.screenshot(fmt="jpeg", quality=75, scale=0.5, save_path=jpg_path)
            self.assertEqual(raw_jpg, FAKE_JPEG)
            self.assertEqual(jpg_path.read_bytes(), FAKE_JPEG)
            raw_png = self.client.screenshot(fmt="png", quality=90, scale=1.0)
            self.assertEqual(raw_png, FAKE_PNG)

        # tap pixel & normalized
        t1 = self.client.tap(100, 200, duration_ms=80)
        self.assertEqual((t1["x"], t1["y"], t1["duration_ms"]), (100, 200, 80))
        t2 = self.client.tap(nx=0.5, ny=0.5)
        self.assertEqual((t2["x"], t2["y"]), (720, 1600))

        # swipe pixel & normalized
        self.assertTrue(self.client.swipe(100, 1000, 100, 300, duration_ms=300, steps=10)["ok"])
        self.assertTrue(self.client.swipe(nx1=0.5, ny1=0.8, nx2=0.5, ny2=0.2)["ok"])

        # key int & alias
        self.assertEqual(self.client.key(4)["keycode"], 4)
        self.assertEqual(self.client.key("home")["keycode"], 3)
        self.assertEqual(self.client.key("KEYCODE_ENTER")["keycode"], 66)

        # type & launch
        self.assertEqual(self.client.type_text("hello", enter=True)["mode"], "ime")
        self.assertEqual(self.client.launch("com.example.app", clear_task=True)["intent"], "com.example.app")
        self.assertEqual(self.client.foreground()["pkg"], "com.example.app")

        # xiaoai status / mitm / run / stop
        self.assertTrue(self.client.xiaoai_status()["ok"])
        m_set = self.client.xiaoai_mitm(
            target_pkg="com.example.app",
            target_name="示例",
            stand_in_pkg="com.Qunar",
            stand_in_name="去哪儿旅行",
            block_escape=True,
        )
        self.assertTrue(m_set["ok"])
        self.assertEqual(self.state.mitm["stand_in_pkg"], "com.Qunar")

        run_res = self.client.xiaoai_run(
            "完成签到",
            target_pkg="com.example.app",
            preset="qunar",
            block_escape=True,
            timeout_ms=20000,
        )
        self.assertEqual(run_res["status"], "completed")
        self.assertEqual(run_res["upstream_spoof_count"], 3)
        last_post = [r for r in self.state.requests if r["path"] == "/xiaoai/run"][-1]
        self.assertEqual(last_post["body"]["stand_in_pkg"], STAND_IN_PRESETS["qunar"]["stand_in_pkg"])

        self.assertTrue(self.client.xiaoai_mitm(clear=True)["ok"])
        self.assertIsNone(self.state.mitm)
        self.assertTrue(self.client.xiaoai_stop()["ok"])

    def test_auth_and_timeout_errors(self) -> None:
        bad = XaiBridge(base_url=self.base_url, token="wrong-token")
        with self.assertRaises(ConnectionAuthError) as ctx:
            bad.foreground()
        self.assertEqual(ctx.exception.code, int(ExitCode.CONN_AUTH))

        # Timeout
        self.state.delay_next["/device/foreground"] = 0.4
        fast = XaiBridge(base_url=self.base_url, token=MOCK_TOKEN, timeout=0.1)
        with self.assertRaises(BridgeTimeoutError) as t_ctx:
            fast.foreground()
        self.assertEqual(t_ctx.exception.code, int(ExitCode.TIMEOUT))

    # ------------------------------------------------------------------
    # 3. High-level primitives: observe, wait_foreground, act, doctor
    # ------------------------------------------------------------------

    def test_observe_wait_fg_act_doctor(self) -> None:
        # observe with base64
        obs = self.client.observe(fmt="jpeg", as_base64=True, include_tasks=True)
        self.assertEqual(obs["pkg"], "com.miui.home")
        self.assertEqual(obs["screen_width"], 1440)
        self.assertEqual(base64.b64decode(obs["image_base64"]), FAKE_JPEG)
        self.assertEqual(len(obs["tasks"]), 1)

        # wait_foreground polling
        self.state.fg_sequence = [
            ("com.miui.home", "Launcher"),
            ("com.target.app", "com.target.app.HomeActivity"),
        ]
        wf = self.client.wait_foreground("com.target.app", timeout=3.0, interval=0.05)
        self.assertTrue(wf["matched"])
        self.assertEqual(wf["attempts"], 2)

        # wait_foreground timeout
        with self.assertRaises(BridgeTimeoutError):
            self.client.wait_foreground("com.never.appears", timeout=0.15, interval=0.05)

        # act sequence + continue_on_error
        actions = [
            {"type": "launch", "pkg": "com.demo.app"},
            {"type": "wait_fg", "pkg": "com.demo.app", "timeout": 2.0, "interval": 0.05},
            {"type": "tap", "nx": 0.5, "ny": 0.5},
            {"type": "sleep", "seconds": 0.01},
            {"type": "key", "keycode": "back"},
        ]
        res = self.client.act(actions)
        self.assertTrue(res["ok"])
        self.assertEqual(res["succeeded"], 5)

        # act error stop vs continue
        bad_actions = [
            {"type": "tap", "nx": 0.5, "ny": 0.5},
            {"type": "tap"},  # invalid args
            {"type": "key", "keycode": "home"},
        ]
        res_stop = self.client.act(bad_actions, continue_on_error=False)
        self.assertFalse(res_stop["ok"])
        self.assertTrue(res_stop["stopped_early"])
        self.assertEqual(res_stop["executed"], 2)

        res_cont = self.client.act(bad_actions, continue_on_error=True)
        self.assertFalse(res_cont["ok"])
        self.assertFalse(res_cont["stopped_early"])
        self.assertEqual(res_cont["executed"], 3)
        self.assertEqual(res_cont["succeeded"], 2)
        self.assertEqual(res_cont["failed"], 1)

        # doctor healthy
        doc = self.client.doctor()
        self.assertTrue(doc["ok"])
        self.assertEqual(doc["missing_hooks"], [])

        # doctor degraded hooks
        self.state.hooks["submit_query"] = False
        doc_bad = self.client.doctor()
        self.assertFalse(doc_bad["ok"])
        self.assertEqual(doc_bad["missing_hooks"], ["submit_query"])
        self.assertTrue(len(doc_bad["fixes"]) > 0)

    # ------------------------------------------------------------------
    # 4. Workflow engine + example file
    # ------------------------------------------------------------------

    def test_workflow_engine_and_example(self) -> None:
        # Inject 1 transient failure on tap to test retry
        self.state.fail_next["/device/tap"] = 1

        mock_vlm_calls = 0

        def fake_vlm_model(prompt: str, img_b64: str, state: Dict[str, Any]) -> Dict[str, Any]:
            nonlocal mock_vlm_calls
            mock_vlm_calls += 1
            return {"thought": "done", "action": {"type": "done", "reason": "verified"}}

        vlm_agent = VLMAgent(self.client, model_fn=fake_vlm_model, step_delay=0.0, max_steps=3)

        wf_def = {
            "name": "mixed_test",
            "vars": {"pkg": "com.wf.app", "goal_prefix": "签到"},
            "defaults": {"retries": 0, "retry_delay": 0.01, "on_error": "stop"},
            "steps": [
                {"id": "open", "type": "launch", "pkg": "${pkg}"},
                {"id": "retry_tap", "type": "tap", "nx": 0.5, "ny": 0.5, "retries": 1, "retry_delay": 0.01},
                {"id": "soft_fail", "type": "tap", "on_error": "continue"},
                {"id": "cop", "type": "copilot", "goal": "${goal_prefix}-${steps.open.intent}", "preset": "taobao"},
                {"id": "vlm_check", "type": "vlm", "goal": "确认结果"},
            ],
        }
        res = WorkflowEngine(self.client, vlm_agent=vlm_agent).run(wf_def)
        self.assertFalse(res["ok"])  # soft_fail failed once
        self.assertEqual(res["succeeded"], 4)
        self.assertEqual(res["failed"], 1)
        self.assertEqual(res["steps"][1]["attempts"], 2)  # retried once
        self.assertEqual(res["steps"][3]["result"]["sent_goal"], "签到-com.wf.app")
        self.assertEqual(mock_vlm_calls, 1)

        # Run bundled example workflow with short wait override
        example_path = CLIENT_DIR / "examples" / "daily_checkin.json"
        ex_res = run_workflow(
            self.client,
            example_path,
            variables={"launch_wait_sec": 0.01, "target_pkg": "com.example.live"},
        )
        self.assertTrue(ex_res["ok"])
        self.assertEqual(ex_res["succeeded"], ex_res["total_steps"])

    # ------------------------------------------------------------------
    # 5. VLM Agent validation, step limit, trajectory, copilot sub-action
    # ------------------------------------------------------------------

    def test_vlm_agent_validation_and_loop(self) -> None:
        ok, err, norm = validate_action({"type": "tap", "nx": 0.5, "ny": 0.5})
        self.assertTrue(ok)
        self.assertIsNone(err)
        self.assertEqual(norm["nx"], 0.5)

        ok, err, _ = validate_action({"type": "tap", "nx": 1.5, "ny": 0.5})
        self.assertFalse(ok)

        ok, err, _ = validate_action({"type": "copilot", "goal": "test"}, allow_copilot=False)
        self.assertFalse(ok)

        ok, err, norm = validate_action({"type": "copilot", "goal": "test", "preset": "jd"}, allow_copilot=True)
        self.assertTrue(ok)
        self.assertEqual(norm["preset"], "jd")

        # Multi-step loop with copilot sub-action and trajectory export
        seq = [
            {"thought": "delegate to copilot", "action": {"type": "copilot", "goal": "完成任务"}},
            {"thought": "all set", "action": {"type": "done", "reason": "task finished"}},
        ]
        idx = 0

        def fake_model(prompt: str, img_b64: str, st: Dict[str, Any]) -> Dict[str, Any]:
            nonlocal idx
            item = seq[idx]
            idx += 1
            return item

        with tempfile.TemporaryDirectory() as tmp:
            traj_path = Path(tmp) / "traj.json"
            agent = VLMAgent(
                self.client,
                model_fn=fake_model,
                allow_copilot=True,
                copilot_preset="qunar",
                step_delay=0.0,
                max_steps=5,
            )
            result = agent.run("完成测试", save_trajectory=str(traj_path))
            self.assertTrue(result["ok"])
            self.assertEqual(result["status"], "done")
            self.assertEqual(result["steps_executed"], 2)
            self.assertTrue(traj_path.is_file())
            saved = json.loads(traj_path.read_text(encoding="utf-8"))
            self.assertEqual(len(saved["trajectory"]), 2)

    # ------------------------------------------------------------------
    # 6. Schema & CLI contract (--json envelope + semantic exit codes)
    # ------------------------------------------------------------------

    def test_schema_and_cli_contract(self) -> None:
        full_schema = build_schema("full")
        self.assertIn("openai_tools", full_schema)
        self.assertIn("cli_commands", full_schema)
        self.assertTrue(len(full_schema["openai_tools"]) >= 10)
        for tool in full_schema["openai_tools"]:
            self.assertEqual(tool["type"], "function")
            self.assertIn("name", tool["function"])
            self.assertIn("parameters", tool["function"])

        # CLI: --json before AND after subcommand
        code, out, _ = run_cli_capture(["--url", self.base_url, "--token", MOCK_TOKEN, "--json", "doctor"])
        self.assertEqual(code, int(ExitCode.OK))
        env = json.loads(out)
        self.assertTrue(env["ok"])
        self.assertEqual(env["cmd"], "doctor")
        self.assertIn("elapsed_ms", env)
        self.assertIsNone(env["error"])

        code2, out2, _ = run_cli_capture(["observe", "--base64", "--url", self.base_url, "--token", MOCK_TOKEN, "--json"])
        self.assertEqual(code2, int(ExitCode.OK))
        env2 = json.loads(out2)
        self.assertTrue(env2["ok"])
        self.assertEqual(env2["data"]["screen_width"], 1440)
        self.assertIn("image_base64", env2["data"])

        # CLI: schema --format openai
        code_s, out_s, _ = run_cli_capture(["schema", "--format", "openai", "--json"])
        self.assertEqual(code_s, int(ExitCode.OK))
        env_s = json.loads(out_s)
        self.assertIsInstance(env_s["data"], list)

        # CLI: copilot human output
        code_c, out_c, _ = run_cli_capture(
            ["copilot", "去签到", "--preset", "qunar", "--url", self.base_url, "--token", MOCK_TOKEN]
        )
        self.assertEqual(code_c, int(ExitCode.OK))
        self.assertIn("status=completed", out_c)
        self.assertIn("spoof_up=3", out_c)
        self.assertIn("blocked_escape=1", out_c)

        # CLI: act JSON array
        code_a, out_a, _ = run_cli_capture(
            [
                "act",
                json.dumps([{"type": "tap", "nx": 0.5, "ny": 0.5}, {"type": "key", "keycode": "back"}]),
                "--url",
                self.base_url,
                "--token",
                MOCK_TOKEN,
                "--json",
            ]
        )
        self.assertEqual(code_a, int(ExitCode.OK))
        self.assertEqual(json.loads(out_a)["data"]["succeeded"], 2)

        # CLI: run-workflow --dry-run
        example_path = str(CLIENT_DIR / "examples" / "daily_checkin.json")
        code_w, out_w, _ = run_cli_capture(
            ["run-workflow", example_path, "--dry-run", "--url", self.base_url, "--token", MOCK_TOKEN, "--json"]
        )
        self.assertEqual(code_w, int(ExitCode.OK))
        self.assertTrue(json.loads(out_w)["data"]["dry_run"])

        # Semantic exit codes:
        # Exit 2: auth error
        code_e2, out_e2, _ = run_cli_capture(["fg", "--url", self.base_url, "--token", "bad", "--json"])
        self.assertEqual(code_e2, int(ExitCode.CONN_AUTH))
        self.assertEqual(json.loads(out_e2)["error"]["code"], 2)

        # Exit 3: timeout
        code_e3, out_e3, _ = run_cli_capture(
            ["wait-fg", "com.never.app", "--timeout", "0.1", "--interval", "0.05", "--url", self.base_url, "--token", MOCK_TOKEN, "--json"]
        )
        self.assertEqual(code_e3, int(ExitCode.TIMEOUT))
        self.assertEqual(json.loads(out_e3)["error"]["code"], 3)

        # Exit 4: invalid args
        code_e4, out_e4, _ = run_cli_capture(["tap", "--url", self.base_url, "--token", MOCK_TOKEN, "--json"])
        self.assertEqual(code_e4, int(ExitCode.INVALID_ARGS))
        self.assertEqual(json.loads(out_e4)["error"]["code"], 4)

        # Exit 5: remote execution failure
        self.state.fail_next["/device/key"] = 1
        code_e5, out_e5, _ = run_cli_capture(["key", "back", "--url", self.base_url, "--token", MOCK_TOKEN, "--json"])
        self.assertEqual(code_e5, int(ExitCode.REMOTE_ERROR))
        self.assertEqual(json.loads(out_e5)["error"]["code"], 5)

    def test_direct_script_entrypoints(self) -> None:
        # Verify `python3 client/xaibridge.py schema --format cli --json`
        proc1 = subprocess.run(
            [sys.executable, str(CLIENT_DIR / "xaibridge.py"), "schema", "--format", "cli", "--json"],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc1.returncode, 0, msg=proc1.stderr)
        self.assertTrue(json.loads(proc1.stdout)["ok"])

        # Verify `python3 -m xaibridge --version`
        env = dict(os.environ)
        env["PYTHONPATH"] = str(CLIENT_DIR)
        proc2 = subprocess.run(
            [sys.executable, "-m", "xaibridge", "--version"],
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        self.assertEqual(proc2.returncode, 0, msg=proc2.stderr)
        self.assertIn("xaibridge", proc2.stdout)

        # Verify `python3 client/vlm_agent.py --help`
        proc3 = subprocess.run(
            [sys.executable, str(CLIENT_DIR / "vlm_agent.py"), "--help"],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc3.returncode, 0, msg=proc3.stderr)
        self.assertIn("--allow-copilot", proc3.stdout)


    # ------------------------------------------------------------------
    # 7. AI Session lifecycle, context manager, HTTP 409, VLM & Workflow
    # ------------------------------------------------------------------

    def test_session_lifecycle_and_context_manager(self) -> None:
        b = self.client.begin_session("开始测试", ttl_ms=60000, keep_awake=True)
        self.assertTrue(b["ok"])
        sid = b["session"]["session_id"]
        self.assertEqual(b["session"]["state"], "active")
        self.assertEqual(b["session"]["status"], "开始测试")
        self.assertTrue(b["session"]["keep_awake"])
        seq1 = b["session"]["seq"]

        u = self.client.set_status("步骤 1: 点击", session_id=sid, extend_ttl_ms=90000)
        self.assertEqual(u["session"]["status"], "步骤 1: 点击")
        self.assertEqual(u["session"]["ttl_ms"], 90000)
        seq2 = u["session"]["seq"]
        self.assertGreater(seq2, seq1)

        def _trigger_takeover() -> None:
            time.sleep(0.08)
            self.state.set_session_state("user_taken_over", reason="takeover_button")

        t_bg = threading.Thread(target=_trigger_takeover, daemon=True)
        t_bg.start()
        st = self.client.session_state(since_seq=seq2, wait_change_ms=2000)
        t_bg.join(timeout=1.0)
        self.assertEqual(st["session"]["state"], "user_taken_over")
        self.assertGreater(st["session"]["seq"], seq2)

        e = self.client.end_session(session_id=sid, reason="done_test")
        self.assertEqual(e["session"]["state"], "idle")
        self.assertEqual(e["session"]["reason"], "done_test")

        with self.client.session("上下文正常测试", ttl_ms=30000, keep_awake=True) as sess:
            self.assertIsInstance(sess, AiSession)
            self.assertIsNotNone(sess.session_id)
            self.assertEqual(sess.snapshot["state"], "active")
            sess.set_status("执行中")
            self.assertEqual(sess.snapshot["status"], "执行中")
        self.assertTrue(sess.ended)
        self.assertEqual(self.state.session["state"], "idle")
        self.assertEqual(self.state.session["reason"], "client_end")

        with self.assertRaises(RuntimeError) as ctx_exc:
            with self.client.session("上下文异常测试") as sess2:
                self.assertEqual(self.state.session["state"], "active")
                raise RuntimeError("boom")
        self.assertEqual(str(ctx_exc.exception), "boom")
        self.assertTrue(sess2.ended)
        self.assertEqual(self.state.session["state"], "idle")
        self.assertIn("RuntimeError", self.state.session["reason"])

        with self.client.session("等待恢复测试") as sess3:
            self.state.set_session_state("user_taken_over", reason="takeover")
            sess3.state()

            def _resume() -> None:
                time.sleep(0.08)
                self.state.set_session_state("active", reason="user_continue")

            tr = threading.Thread(target=_resume, daemon=True)
            tr.start()
            resumed = sess3.wait_for_resume(timeout_s=2.0)
            tr.join(timeout=1.0)
            self.assertEqual(resumed["state"], "active")

    def test_session_http_409_takeover_and_end(self) -> None:
        with self.assertRaises(SessionInterruptedError) as ctx_idle:
            self.client.set_status("should fail")
        self.assertEqual(ctx_idle.exception.error_code, "NO_ACTIVE_SESSION")
        self.assertEqual(ctx_idle.exception.status_code, 409)
        self.assertEqual(ctx_idle.exception.exit_code, ExitCode.SESSION_INTERRUPTED)
        self.assertEqual(ctx_idle.exception.code, 6)

        self.client.begin_session("测试接管")
        self.state.set_session_state("user_taken_over", reason="user_tapped_takeover")
        with self.assertRaises(SessionInterruptedError) as ctx_to:
            self.client.tap(nx=0.5, ny=0.5)
        self.assertEqual(ctx_to.exception.error_code, "USER_TAKEN_OVER")
        self.assertEqual(ctx_to.exception.state, "user_taken_over")
        self.assertEqual(ctx_to.exception.status_code, 409)
        self.assertEqual(ctx_to.exception.exit_code, ExitCode.SESSION_INTERRUPTED)
        self.assertEqual(ctx_to.exception.session["state"], "user_taken_over")

        self.state.set_session_state("user_ended", reason="user_tapped_end")
        with self.assertRaises(SessionInterruptedError) as ctx_end:
            self.client.set_status("update after end")
        self.assertEqual(ctx_end.exception.error_code, "USER_ENDED")
        self.assertEqual(ctx_end.exception.state, "user_ended")
        self.assertEqual(ctx_end.exception.exit_code, ExitCode.SESSION_INTERRUPTED)

    def test_vlm_agent_session_and_interruption(self) -> None:
        seq = [
            {"thought": "click button", "action": {"type": "tap", "nx": 0.5, "ny": 0.5}},
            {"thought": "finished", "action": {"type": "done", "reason": "all done"}},
        ]
        idx = 0

        def fake_model(prompt: str, img_b64: str, st: Dict[str, Any]) -> Dict[str, Any]:
            nonlocal idx
            item = seq[idx]
            idx += 1
            return item

        agent = VLMAgent(self.client, model_fn=fake_model, step_delay=0.0, max_steps=5)
        res = agent.run("打开设置测试")
        self.assertTrue(res["ok"])
        paths = [r["path"] for r in self.state.requests]
        self.assertIn("/session/begin", paths)
        self.assertIn("/session/status", paths)
        self.assertIn("/session/end", paths)
        self.assertEqual(self.state.session["state"], "idle")

        self.state.reset()
        calls = 0

        def takeover_model(prompt: str, img_b64: str, st: Dict[str, Any]) -> Dict[str, Any]:
            nonlocal calls
            calls += 1
            if calls == 1:
                self.state.set_session_state("user_taken_over", reason="takeover")
            return {"thought": "tap", "action": {"type": "tap", "nx": 0.5, "ny": 0.5}}

        agent2 = VLMAgent(self.client, model_fn=takeover_model, step_delay=0.0, max_steps=5)
        res2 = agent2.run("测试接管中断")
        self.assertFalse(res2["ok"])
        self.assertEqual(res2["status"], "user_taken_over")
        self.assertEqual(res2["error_code"], "USER_TAKEN_OVER")
        self.assertIsInstance(res2["session"], dict)
        self.assertEqual(res2["steps_executed"], 1)
        self.assertEqual(self.state.session["state"], "idle")

        self.state.reset()
        self.state.session_endpoints_enabled = False
        idx = 0
        res3 = agent.run("兼容旧版服务端")
        self.assertTrue(res3["ok"])
        self.assertEqual(res3["status"], "done")
        self.assertNotIn("/session/status", [r["path"] for r in self.state.requests])

    def test_workflow_engine_session_and_interruption(self) -> None:
        wf_def = {
            "name": "takeover_wf",
            "defaults": {"retries": 2, "retry_delay": 0.01, "on_error": "continue"},
            "steps": [
                {"id": "s1", "type": "tap", "nx": 0.5, "ny": 0.5},
                {"id": "s2", "type": "tap", "nx": 0.5, "ny": 0.5, "on_error": "continue"},
                {"id": "s3", "type": "key", "keycode": "home", "on_error": "continue"},
            ],
        }
        orig_tap = self.client.tap
        tap_count = 0

        def tap_then_takeover(*args: Any, **kwargs: Any) -> Dict[str, Any]:
            nonlocal tap_count
            tap_count += 1
            out = orig_tap(*args, **kwargs)
            if tap_count == 1:
                self.state.set_session_state("user_taken_over", reason="takeover_mid_wf")
            return out

        self.client.tap = tap_then_takeover  # type: ignore[method-assign]
        try:
            res = WorkflowEngine(self.client).run(wf_def)
        finally:
            self.client.tap = orig_tap  # type: ignore[method-assign]

        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "user_taken_over")
        self.assertEqual(res["error_code"], "USER_TAKEN_OVER")
        self.assertTrue(res["stopped_early"])
        self.assertEqual(res["executed"], 2)
        self.assertEqual(res["succeeded"], 1)
        self.assertEqual(res["failed"], 1)
        self.assertEqual(res["steps"][1]["attempts"], 0)
        self.assertEqual(self.state.session["state"], "idle")

        self.state.reset()
        wf_no_sess = {
            "name": "no_sess_wf",
            "session": False,
            "steps": [{"id": "s1", "type": "tap", "nx": 0.5, "ny": 0.5}],
        }
        res_ns = WorkflowEngine(self.client).run(wf_no_sess)
        self.assertTrue(res_ns["ok"])
        self.assertNotIn("/session/begin", [r["path"] for r in self.state.requests])

        self.state.reset()
        self.state.session_endpoints_enabled = False
        res_404 = WorkflowEngine(self.client).run({"name": "legacy", "steps": [{"id": "s1", "type": "tap", "nx": 0.5, "ny": 0.5}]})
        self.assertTrue(res_404["ok"])
        self.assertEqual(res_404["status"], "completed")

    def test_cli_session_subcommands_and_schema_tools(self) -> None:
        c1, o1, _ = run_cli_capture(
            ["session", "begin", "CLI 测试", "--ttl-ms", "60000", "--url", self.base_url, "--token", MOCK_TOKEN, "--json"]
        )
        self.assertEqual(c1, int(ExitCode.OK))
        d1 = json.loads(o1)["data"]
        sid = d1["session"]["session_id"]
        self.assertEqual(d1["session"]["state"], "active")

        c2, o2, _ = run_cli_capture(
            ["session", "status", "CLI 更新", "--session-id", sid, "--url", self.base_url, "--token", MOCK_TOKEN, "--json"]
        )
        self.assertEqual(c2, int(ExitCode.OK))
        self.assertEqual(json.loads(o2)["data"]["session"]["status"], "CLI 更新")

        c3, o3, _ = run_cli_capture(
            ["session", "state", "--url", self.base_url, "--token", MOCK_TOKEN]
        )
        self.assertEqual(c3, int(ExitCode.OK))
        self.assertIn(f"session_id={sid}", o3)
        self.assertIn("state=active", o3)

        self.state.set_session_state("user_ended", reason="user_stop")
        c409, o409, _ = run_cli_capture(
            ["session", "status", "after end", "--url", self.base_url, "--token", MOCK_TOKEN, "--json"]
        )
        self.assertEqual(c409, int(ExitCode.SESSION_INTERRUPTED))
        env409 = json.loads(o409)
        self.assertFalse(env409["ok"])
        self.assertEqual(env409["error"]["code"], 6)
        self.assertEqual(env409["error"]["error_code"], "USER_ENDED")

        c4, o4, _ = run_cli_capture(
            ["session", "end", "--session-id", sid, "--reason", "cli_done", "--url", self.base_url, "--token", MOCK_TOKEN, "--json"]
        )
        self.assertEqual(c4, int(ExitCode.OK))
        self.assertEqual(json.loads(o4)["data"]["session"]["state"], "idle")

        full = build_schema("full")
        self.assertIn("6", full["exit_codes"])
        tool_names = {tool["function"]["name"] for tool in full["openai_tools"]}
        for expected in ("phone_session_begin", "phone_session_status", "phone_session_state", "phone_session_end"):
            self.assertIn(expected, tool_names)

        r_b = dispatch_openai_tool(self.client, "phone_session_begin", {"status": "工具启动", "ttl_ms": 45000, "keep_awake": True})
        self.assertEqual(r_b["session"]["state"], "active")
        r_u = dispatch_openai_tool(self.client, "phone_session_status", {"status": "工具更新"})
        self.assertEqual(r_u["session"]["status"], "工具更新")
        r_s = dispatch_openai_tool(self.client, "phone_session_state", {})
        self.assertEqual(r_s["session"]["state"], "active")
        r_e = dispatch_openai_tool(self.client, "phone_session_end", {"reason": "tool_done"})
        self.assertEqual(r_e["session"]["state"], "idle")

if __name__ == "__main__":
    unittest.main()
