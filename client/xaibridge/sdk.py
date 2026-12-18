"""Core zero-dependency Python SDK for XiaoAi Bridge local HTTP RPC."""

from __future__ import annotations

import base64
import enum
import json
import os
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Tuple, Union

DEFAULT_PORT = 18321
DEFAULT_BASE_URL = f"http://127.0.0.1:{DEFAULT_PORT}"
DEFAULT_CACHE_PATH = Path.home() / ".cache" / "xaibridge" / "token"
DEVICE_TOKEN_PATH = Path("/data/user/0/com.miui.voiceassist/files/xaibridge_token.txt")

EXPECTED_HOOKS: Tuple[str, ...] = (
    "processed",
    "upstream_context",
    "get_running_tasks",
    "check_dependence",
    "start_activity_redirect",
    "intent_parse_uri",
    "ui_agent_meta",
    "submit_query",
)

STAND_IN_PRESETS: Dict[str, Dict[str, str]] = {
    "qunar": {"stand_in_pkg": "com.Qunar", "stand_in_name": "去哪儿旅行"},
    "taobao": {"stand_in_pkg": "com.taobao.taobao", "stand_in_name": "淘宝"},
    "jd": {"stand_in_pkg": "com.jingdong.app.mall", "stand_in_name": "京东"},
    "meituan": {"stand_in_pkg": "com.sankuai.meituan", "stand_in_name": "美团"},
    "ctrip": {"stand_in_pkg": "ctrip.android.view", "stand_in_name": "携程旅行"},
}

KEYCODES: Dict[str, int] = {
    "home": 3,
    "back": 4,
    "call": 5,
    "endcall": 6,
    "up": 19,
    "down": 20,
    "left": 21,
    "right": 22,
    "center": 23,
    "volume_up": 24,
    "volume_down": 25,
    "power": 26,
    "camera": 27,
    "tab": 61,
    "space": 62,
    "enter": 66,
    "del": 67,
    "delete": 67,
    "backspace": 67,
    "menu": 82,
    "search": 84,
    "esc": 111,
    "escape": 111,
    "recent": 187,
    "app_switch": 187,
}


class ExitCode(enum.IntEnum):
    """Semantic CLI exit codes."""

    OK = 0
    CONN_AUTH = 2
    TIMEOUT = 3
    INVALID_ARGS = 4
    REMOTE_ERROR = 5
    SESSION_INTERRUPTED = 6


SESSION_INTERRUPTED_CODES: Tuple[str, ...] = (
    "USER_TAKEN_OVER",
    "USER_ENDED",
    "NO_ACTIVE_SESSION",
)


class XaiBridgeError(Exception):
    """Base exception for all XiaoAi Bridge errors."""

    code: int = int(ExitCode.REMOTE_ERROR)

    def __init__(
        self,
        message: str,
        *,
        code: Optional[int] = None,
        hint: Optional[str] = None,
        details: Optional[Dict[str, Any]] = None,
    ) -> None:
        super().__init__(message)
        self.message = message
        if code is not None:
            self.code = int(code)
        self.hint = hint
        self.details = details or {}

    def to_dict(self) -> Dict[str, Any]:
        payload: Dict[str, Any] = {
            "code": self.code,
            "type": type(self).__name__,
            "message": self.message,
        }
        if self.details:
            payload["details"] = self.details
        return payload


class ConnectionAuthError(XaiBridgeError):
    code: int = int(ExitCode.CONN_AUTH)


class BridgeTimeoutError(XaiBridgeError):
    code: int = int(ExitCode.TIMEOUT)


class InvalidArgsError(XaiBridgeError):
    code: int = int(ExitCode.INVALID_ARGS)


class RemoteExecutionError(XaiBridgeError):
    code: int = int(ExitCode.REMOTE_ERROR)


class SessionInterruptedError(XaiBridgeError):
    """Raised when the user takes over or ends an active AI session (HTTP 409)."""

    code: int = int(ExitCode.SESSION_INTERRUPTED)
    exit_code: ExitCode = ExitCode.SESSION_INTERRUPTED

    def __init__(
        self,
        message: str,
        *,
        error_code: str = "USER_TAKEN_OVER",
        session: Optional[Mapping[str, Any]] = None,
        state: Optional[str] = None,
        status_code: int = 409,
        hint: Optional[str] = None,
        details: Optional[Mapping[str, Any]] = None,
    ) -> None:
        self.error_code = str(error_code or "")
        self.session: Dict[str, Any] = dict(session) if isinstance(session, Mapping) else {}
        if state is not None:
            self.state = str(state)
        elif self.session.get("state"):
            self.state = str(self.session["state"])
        else:
            state_map = {
                "USER_TAKEN_OVER": "user_taken_over",
                "USER_ENDED": "user_ended",
                "NO_ACTIVE_SESSION": "idle",
            }
            self.state = state_map.get(self.error_code, "interrupted")
        self.status_code = int(status_code)
        self.exit_code = ExitCode.SESSION_INTERRUPTED
        merged_details: Dict[str, Any] = dict(details) if isinstance(details, Mapping) else {}
        merged_details.setdefault("http_status", self.status_code)
        merged_details.setdefault("error_code", self.error_code)
        merged_details.setdefault("state", self.state)
        if self.session:
            merged_details.setdefault("session", self.session)
        if hint is None:
            if self.error_code == "USER_TAKEN_OVER":
                hint = "User tapped Takeover. Wait for user to tap Continue or end the session."
            elif self.error_code == "USER_ENDED":
                hint = "User tapped End. Stop automation immediately."
            elif self.error_code == "NO_ACTIVE_SESSION":
                hint = "No active AI session. Call begin_session() first."
        super().__init__(
            message,
            code=int(ExitCode.SESSION_INTERRUPTED),
            hint=hint,
            details=merged_details,
        )

    def to_dict(self) -> Dict[str, Any]:
        payload = super().to_dict()
        payload["error_code"] = self.error_code
        payload["state"] = self.state
        payload["status_code"] = self.status_code
        if self.session:
            payload["session"] = self.session
        return payload


SubprocessRunner = Callable[..., subprocess.CompletedProcess]


def _run_adb(
    args: Sequence[str],
    *,
    serial: Optional[str] = None,
    timeout: float = 10.0,
    runner: Optional[SubprocessRunner] = None,
) -> subprocess.CompletedProcess:
    cmd = ["adb"]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    exec_fn = runner or subprocess.run
    try:
        return exec_fn(
            cmd,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except FileNotFoundError as exc:
        raise ConnectionAuthError(
            "adb binary not found in PATH",
            hint="Install Android platform-tools (adb) or pass --token / XAIBRIDGE_TOKEN directly.",
        ) from exc
    except subprocess.TimeoutExpired as exc:
        raise BridgeTimeoutError(
            f"adb command timed out: {' '.join(cmd)}",
            hint="Check USB/wireless ADB connection with `adb devices`.",
        ) from exc


def setup_adb_forward(
    port: int = DEFAULT_PORT,
    *,
    remote_port: int = DEFAULT_PORT,
    serial: Optional[str] = None,
    runner: Optional[SubprocessRunner] = None,
) -> None:
    """Run `adb forward tcp:<port> tcp:<remote_port>`."""
    proc = _run_adb(
        ["forward", f"tcp:{port}", f"tcp:{remote_port}"],
        serial=serial,
        runner=runner,
    )
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "").strip()
        raise ConnectionAuthError(
            f"adb forward failed: {err or f'exit {proc.returncode}'}",
            hint="Verify device is connected and authorized via `adb devices`.",
        )


def fetch_token_via_adb(
    *,
    serial: Optional[str] = None,
    device_token_path: Path = DEVICE_TOKEN_PATH,
    cache_path: Optional[Path] = DEFAULT_CACHE_PATH,
    runner: Optional[SubprocessRunner] = None,
) -> str:
    """Pull Bearer token from device via `adb shell su -c cat ...` and cache it."""
    proc = _run_adb(
        ["shell", "su", "-c", f"cat {device_token_path}"],
        serial=serial,
        runner=runner,
    )
    token = (proc.stdout or "").strip()
    if proc.returncode != 0 or not token:
        err = (proc.stderr or proc.stdout or "").strip()
        raise ConnectionAuthError(
            f"Failed to read token via adb root shell: {err or 'empty token'}",
            hint=(
                "Ensure root shell (`su`) is granted to ADB and XiaoAi Bridge has initialized "
                f"{device_token_path}."
            ),
        )
    if cache_path is not None:
        try:
            cache_path.parent.mkdir(parents=True, exist_ok=True)
            cache_path.write_text(token + "\n", encoding="utf-8")
            try:
                os.chmod(cache_path, 0o600)
            except OSError:
                pass
        except OSError:
            pass
    return token


def _read_token_file(path: Path) -> Optional[str]:
    try:
        if path.is_file():
            val = path.read_text(encoding="utf-8").strip()
            return val or None
    except OSError:
        return None
    return None


def resolve_token(
    token: Optional[str] = None,
    *,
    env: Optional[Mapping[str, str]] = None,
    cache_path: Optional[Path] = None,
    device_token_path: Optional[Path] = None,
    adb: bool = False,
    adb_serial: Optional[str] = None,
    port: int = DEFAULT_PORT,
    runner: Optional[SubprocessRunner] = None,
) -> Tuple[Optional[str], str]:
    """Resolve Bearer token by priority:
    1. Explicit `token` (--token)
    2. `XAIBRIDGE_TOKEN` environment variable
    3. `~/.cache/xaibridge/token`
    4. `/data/user/0/com.miui.voiceassist/files/xaibridge_token.txt` (on-device/Termux)
    5. ADB mode (`--adb`): `adb forward` + `adb shell su -c cat ...` + cache
    """
    env_map = os.environ if env is None else env
    c_path = DEFAULT_CACHE_PATH if cache_path is None else Path(cache_path)
    d_path = DEVICE_TOKEN_PATH if device_token_path is None else Path(device_token_path)

    if adb:
        setup_adb_forward(port=port, serial=adb_serial, runner=runner)

    if token and token.strip():
        return token.strip(), "arg"

    env_token = env_map.get("XAIBRIDGE_TOKEN", "").strip()
    if env_token:
        return env_token, "env"

    cached = _read_token_file(c_path)
    if cached:
        return cached, "cache"

    on_device = _read_token_file(d_path)
    if on_device:
        return on_device, "device_file"

    if adb:
        pulled = fetch_token_via_adb(
            serial=adb_serial,
            device_token_path=d_path,
            cache_path=c_path,
            runner=runner,
        )
        return pulled, "adb"

    return None, "none"


def parse_keycode(keycode: Union[int, str]) -> int:
    """Resolve an integer keycode or friendly key alias (e.g. 'back', 'home')."""
    if isinstance(keycode, bool):
        raise InvalidArgsError(f"Invalid keycode: {keycode!r}")
    if isinstance(keycode, int):
        return keycode
    raw = str(keycode).strip()
    if not raw:
        raise InvalidArgsError("Keycode cannot be empty")
    low = raw.lower()
    if low in KEYCODES:
        return KEYCODES[low]
    if low.startswith("keycode_"):
        short = low[len("keycode_") :]
        if short in KEYCODES:
            return KEYCODES[short]
    try:
        return int(raw)
    except ValueError as exc:
        known = ", ".join(sorted(KEYCODES.keys()))
        raise InvalidArgsError(
            f"Unknown keycode {keycode!r}",
            hint=f"Pass an Android KeyEvent integer or one of: {known}",
        ) from exc


def _extract_port(base_url: str) -> int:
    parsed = urllib.parse.urlparse(base_url)
    if parsed.port is not None:
        return parsed.port
    return 443 if parsed.scheme == "https" else DEFAULT_PORT


class AiSession:
    """Typed context manager and handle for an active AI phone-operation session."""

    def __init__(
        self,
        client: "XaiBridge",
        *,
        status: str = "AI 正在操作手机",
        ttl_ms: int = 120000,
        keep_awake: bool = True,
    ) -> None:
        self.client = client
        self.initial_status = str(status)
        self.ttl_ms = int(ttl_ms)
        self.keep_awake = bool(keep_awake)
        self.session_id: Optional[str] = None
        self.snapshot: Dict[str, Any] = {}
        self.ended: bool = False

    def _update_snapshot(self, resp: Any) -> None:
        if isinstance(resp, Mapping):
            sess = resp.get("session")
            if isinstance(sess, Mapping):
                self.snapshot = dict(sess)
                if self.snapshot.get("session_id"):
                    self.session_id = str(self.snapshot["session_id"])

    def __enter__(self) -> "AiSession":
        res = self.client.begin_session(
            status=self.initial_status,
            ttl_ms=self.ttl_ms,
            keep_awake=self.keep_awake,
        )
        self.ended = False
        self._update_snapshot(res)
        return self

    def set_status(self, status: str, extend_ttl_ms: Optional[int] = None) -> Dict[str, Any]:
        res = self.client.set_status(
            status,
            session_id=self.session_id,
            extend_ttl_ms=extend_ttl_ms,
        )
        self._update_snapshot(res)
        return res

    def state(self, since_seq: Optional[int] = None, wait_change_ms: int = 0) -> Dict[str, Any]:
        res = self.client.session_state(
            since_seq=since_seq,
            wait_change_ms=wait_change_ms,
        )
        self._update_snapshot(res)
        return res

    def wait_for_resume(self, timeout_s: float = 60.0) -> Dict[str, Any]:
        if float(timeout_s) <= 0:
            raise InvalidArgsError("timeout_s must be > 0")
        deadline = time.monotonic() + float(timeout_s)
        if not self.snapshot or "seq" not in self.snapshot:
            self.state(since_seq=None, wait_change_ms=0)
        while True:
            cur_state = str(self.snapshot.get("state") or "")
            if cur_state == "active":
                return dict(self.snapshot)
            if cur_state == "user_ended":
                raise SessionInterruptedError(
                    "User ended AI session while waiting for resume",
                    error_code="USER_ENDED",
                    session=self.snapshot,
                )
            if cur_state == "idle":
                raise SessionInterruptedError(
                    "AI session became idle while waiting for resume",
                    error_code="NO_ACTIVE_SESSION",
                    session=self.snapshot,
                )
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise BridgeTimeoutError(
                    f"Timed out after {float(timeout_s):.1f}s waiting for AI session resume",
                    hint="User has not tapped Continue yet.",
                    details={"session": dict(self.snapshot)},
                )
            wait_ms = max(50, min(int(remaining * 1000), 15000))
            since_seq = self.snapshot.get("seq")
            self.state(
                since_seq=int(since_seq) if since_seq is not None else None,
                wait_change_ms=wait_ms,
            )

    def end(self, reason: str = "client_end") -> Optional[Dict[str, Any]]:
        if self.ended:
            return None
        self.ended = True
        res = self.client.end_session(session_id=self.session_id, reason=reason)
        self._update_snapshot(res)
        return res

    def __exit__(self, exc_type: Any, exc_val: Any, exc_tb: Any) -> None:
        if self.ended:
            return None
        if exc_type is None:
            reason = "client_end"
        elif isinstance(exc_val, SessionInterruptedError):
            reason = exc_val.state or "interrupted"
        else:
            reason = f"client_error:{exc_type.__name__}"
        try:
            self.end(reason=reason)
        except Exception:
            pass
        return None


class XaiBridge:
    """Zero-dependency HTTP RPC client for XiaoAi Bridge."""

    def __init__(
        self,
        base_url: Optional[str] = None,
        token: Optional[str] = None,
        *,
        timeout: float = 30.0,
        adb: bool = False,
        adb_serial: Optional[str] = None,
        auth_header: str = "bearer",
        cache_path: Optional[Path] = None,
        device_token_path: Optional[Path] = None,
        env: Optional[Mapping[str, str]] = None,
        adb_runner: Optional[SubprocessRunner] = None,
    ) -> None:
        env_map = os.environ if env is None else env
        resolved_url = base_url or env_map.get("XAIBRIDGE_URL") or DEFAULT_BASE_URL
        self.base_url = resolved_url.rstrip("/")
        self.timeout = float(timeout)
        self.adb = adb
        self.adb_serial = adb_serial
        self.auth_header = auth_header.lower()
        if self.auth_header not in ("bearer", "x-bridge-token"):
            raise InvalidArgsError(
                f"Unsupported auth_header {auth_header!r}",
                hint="Use 'bearer' or 'x-bridge-token'.",
            )
        self.cache_path = DEFAULT_CACHE_PATH if cache_path is None else Path(cache_path)
        self.device_token_path = (
            DEVICE_TOKEN_PATH if device_token_path is None else Path(device_token_path)
        )
        self._env = env_map
        self._adb_runner = adb_runner

        self.token, self.token_source = resolve_token(
            token,
            env=self._env,
            cache_path=self.cache_path,
            device_token_path=self.device_token_path,
            adb=self.adb,
            adb_serial=self.adb_serial,
            port=_extract_port(self.base_url),
            runner=self._adb_runner,
        )

    def _build_headers(self, *, auth: bool, has_json: bool) -> Dict[str, str]:
        headers: Dict[str, str] = {"Accept": "application/json, image/*"}
        if has_json:
            headers["Content-Type"] = "application/json; charset=utf-8"
        if auth:
            if not self.token:
                raise ConnectionAuthError(
                    "No XiaoAi Bridge token available",
                    hint=(
                        "Provide --token, set XAIBRIDGE_TOKEN, cache token at "
                        f"{self.cache_path}, or pass --adb to pull automatically."
                    ),
                )
            if self.auth_header == "x-bridge-token":
                headers["X-Bridge-Token"] = self.token
            else:
                headers["Authorization"] = f"Bearer {self.token}"
        return headers

    def _request(
        self,
        method: str,
        path: str,
        *,
        params: Optional[Dict[str, Any]] = None,
        json_body: Optional[Dict[str, Any]] = None,
        auth: bool = True,
        timeout: Optional[float] = None,
        expect_bytes: bool = False,
    ) -> Any:
        url = f"{self.base_url}{path}"
        if params:
            clean_params = {k: v for k, v in params.items() if v is not None}
            if clean_params:
                url = f"{url}?{urllib.parse.urlencode(clean_params)}"

        data_bytes: Optional[bytes] = None
        if json_body is not None:
            data_bytes = json.dumps(json_body, ensure_ascii=False).encode("utf-8")

        headers = self._build_headers(auth=auth, has_json=data_bytes is not None)
        req = urllib.request.Request(url, data=data_bytes, headers=headers, method=method.upper())
        eff_timeout = self.timeout if timeout is None else float(timeout)

        try:
            with urllib.request.urlopen(req, timeout=eff_timeout) as resp:
                raw = resp.read()
                if expect_bytes:
                    return raw, resp.headers.get("Content-Type", "")
                text = raw.decode("utf-8", errors="replace").strip()
                if not text:
                    return {"ok": True}
                try:
                    parsed = json.loads(text)
                except json.JSONDecodeError as exc:
                    raise RemoteExecutionError(
                        f"Server returned non-JSON response on {method} {path}: {text[:200]}",
                    ) from exc
                if isinstance(parsed, dict) and parsed.get("ok") is False:
                    err_msg = (
                        parsed.get("error")
                        or parsed.get("message")
                        or f"Remote call {method} {path} returned ok=false"
                    )
                    raise RemoteExecutionError(str(err_msg), details=parsed)
                return parsed
        except urllib.error.HTTPError as exc:
            body_text = ""
            body_json: Optional[Dict[str, Any]] = None
            try:
                body_text = exc.read().decode("utf-8", errors="replace").strip()
                if body_text:
                    maybe = json.loads(body_text)
                    if isinstance(maybe, dict):
                        body_json = maybe
            except Exception:
                pass
            detail_msg = (
                (body_json or {}).get("error")
                or (body_json or {}).get("message")
                or body_text
                or exc.reason
            )
            if exc.code in (401, 403):
                raise ConnectionAuthError(
                    f"Authentication failed (HTTP {exc.code}): {detail_msg}",
                    hint=(
                        "Token rejected by bridge. Refresh via `xaibridge --adb doctor` "
                        "or verify XAIBRIDGE_TOKEN matches device xaibridge_token.txt."
                    ),
                    details={"http_status": exc.code, "body": body_json or body_text},
                ) from exc
            if exc.code in (408, 504):
                raise BridgeTimeoutError(
                    f"Bridge request timed out (HTTP {exc.code}): {detail_msg}",
                    details={"http_status": exc.code},
                ) from exc
            if exc.code == 409:
                err_code = str((body_json or {}).get("error_code") or "").strip()
                if err_code in SESSION_INTERRUPTED_CODES:
                    sess = (body_json or {}).get("session")
                    sess_dict = dict(sess) if isinstance(sess, Mapping) else {}
                    raise SessionInterruptedError(
                        f"AI session interrupted ({err_code}): {detail_msg}",
                        error_code=err_code,
                        session=sess_dict,
                        status_code=409,
                        details={"http_status": 409, "body": body_json or body_text},
                    ) from exc
            if exc.code in (400, 422):
                raise InvalidArgsError(
                    f"Invalid request (HTTP {exc.code}): {detail_msg}",
                    details={"http_status": exc.code, "body": body_json or body_text},
                ) from exc
            raise RemoteExecutionError(
                f"HTTP {exc.code} on {method} {path}: {detail_msg}",
                details={"http_status": exc.code, "body": body_json or body_text},
            ) from exc
        except (socket.timeout, TimeoutError) as exc:
            raise BridgeTimeoutError(
                f"Request timed out after {eff_timeout:.1f}s: {method} {path}",
                hint="Increase --timeout or check if device/XiaoAi is stalled.",
            ) from exc
        except urllib.error.URLError as exc:
            reason = exc.reason
            if isinstance(reason, (socket.timeout, TimeoutError)):
                raise BridgeTimeoutError(
                    f"Request timed out after {eff_timeout:.1f}s: {method} {path}",
                    hint="Increase --timeout or check if device/XiaoAi is stalled.",
                ) from exc
            port = _extract_port(self.base_url)
            raise ConnectionAuthError(
                f"Cannot connect to {self.base_url}: {reason}",
                hint=(
                    f"Run `adb forward tcp:{port} tcp:{DEFAULT_PORT}` (or pass --adb) "
                    "and verify com.miui.voiceassist is running."
                ),
            ) from exc

    # ------------------------------------------------------------------
    # Low-level HTTP endpoints
    # ------------------------------------------------------------------

    def health(self) -> Dict[str, Any]:
        """GET /health (no auth required)."""
        return self._request("GET", "/health", auth=False)

    def foreground(self) -> Dict[str, Any]:
        """GET /device/foreground."""
        return self._request("GET", "/device/foreground")

    def dual_apps(self) -> Dict[str, Any]:
        """GET /device/dual_apps (Xiaomi XSpace User 999 cloned packages)."""
        return self._request("GET", "/device/dual_apps")

    def screenshot(
        self,
        *,
        fmt: str = "jpeg",
        quality: int = 80,
        scale: float = 0.5,
        save_path: Optional[Union[str, Path]] = None,
    ) -> bytes:
        """GET /device/screenshot. Optionally writes raw bytes to `save_path`."""
        fmt_clean = fmt.lower()
        if fmt_clean not in ("jpeg", "png"):
            raise InvalidArgsError(
                f"Unsupported screenshot format {fmt!r}",
                hint="Use 'jpeg' or 'png'.",
            )
        if not (1 <= int(quality) <= 100):
            raise InvalidArgsError("quality must be between 1 and 100")
        if not (0.05 <= float(scale) <= 2.0):
            raise InvalidArgsError("scale must be between 0.05 and 2.0")

        raw, _ = self._request(
            "GET",
            "/device/screenshot",
            params={"format": fmt_clean, "quality": int(quality), "scale": float(scale)},
            expect_bytes=True,
        )
        if save_path is not None:
            dest = Path(save_path)
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(raw)
        return raw

    def tap(
        self,
        x: Optional[float] = None,
        y: Optional[float] = None,
        *,
        nx: Optional[float] = None,
        ny: Optional[float] = None,
        duration_ms: Optional[int] = None,
    ) -> Dict[str, Any]:
        """POST /device/tap with pixel (x, y) or normalized (nx, ny) coordinates."""
        body: Dict[str, Any] = {}
        if nx is not None or ny is not None:
            if nx is None or ny is None:
                raise InvalidArgsError("Both nx and ny must be provided together")
            if not (0.0 <= float(nx) <= 1.0 and 0.0 <= float(ny) <= 1.0):
                raise InvalidArgsError("Normalized coordinates nx, ny must be in [0.0, 1.0]")
            body["nx"] = float(nx)
            body["ny"] = float(ny)
        elif x is not None or y is not None:
            if x is None or y is None:
                raise InvalidArgsError("Both x and y must be provided together")
            body["x"] = int(round(float(x)))
            body["y"] = int(round(float(y)))
        else:
            raise InvalidArgsError(
                "tap requires either (x, y) or (nx, ny)",
                hint="Example: tap(540, 1200) or tap(nx=0.5, ny=0.5)",
            )
        if duration_ms is not None:
            body["duration_ms"] = int(duration_ms)
        return self._request("POST", "/device/tap", json_body=body)

    def swipe(
        self,
        x1: Optional[float] = None,
        y1: Optional[float] = None,
        x2: Optional[float] = None,
        y2: Optional[float] = None,
        *,
        nx1: Optional[float] = None,
        ny1: Optional[float] = None,
        nx2: Optional[float] = None,
        ny2: Optional[float] = None,
        duration_ms: Optional[int] = None,
        steps: Optional[int] = None,
    ) -> Dict[str, Any]:
        """POST /device/swipe with pixel or normalized coordinates."""
        body: Dict[str, Any] = {}
        norm_vals = (nx1, ny1, nx2, ny2)
        abs_vals = (x1, y1, x2, y2)
        if any(v is not None for v in norm_vals):
            if not all(v is not None for v in norm_vals):
                raise InvalidArgsError("All of nx1, ny1, nx2, ny2 must be provided together")
            if not all(0.0 <= float(v) <= 1.0 for v in norm_vals):  # type: ignore[arg-type]
                raise InvalidArgsError("Normalized swipe coordinates must be in [0.0, 1.0]")
            body.update(
                {
                    "nx1": float(nx1),  # type: ignore[arg-type]
                    "ny1": float(ny1),  # type: ignore[arg-type]
                    "nx2": float(nx2),  # type: ignore[arg-type]
                    "ny2": float(ny2),  # type: ignore[arg-type]
                }
            )
        elif any(v is not None for v in abs_vals):
            if not all(v is not None for v in abs_vals):
                raise InvalidArgsError("All of x1, y1, x2, y2 must be provided together")
            body.update(
                {
                    "x1": int(round(float(x1))),  # type: ignore[arg-type]
                    "y1": int(round(float(y1))),  # type: ignore[arg-type]
                    "x2": int(round(float(x2))),  # type: ignore[arg-type]
                    "y2": int(round(float(y2))),  # type: ignore[arg-type]
                }
            )
        else:
            raise InvalidArgsError(
                "swipe requires either (x1, y1, x2, y2) or (nx1, ny1, nx2, ny2)"
            )
        if duration_ms is not None:
            body["duration_ms"] = int(duration_ms)
        if steps is not None:
            body["steps"] = int(steps)
        return self._request("POST", "/device/swipe", json_body=body)

    def key(self, keycode: Union[int, str], *, meta: int = 0) -> Dict[str, Any]:
        """POST /device/key."""
        code_int = parse_keycode(keycode)
        body: Dict[str, Any] = {"keycode": code_int}
        if meta:
            body["meta"] = int(meta)
        return self._request("POST", "/device/key", json_body=body)

    def type_text(self, text: str, *, enter: bool = False) -> Dict[str, Any]:
        """POST /device/type."""
        if text is None:
            raise InvalidArgsError("text cannot be None")
        return self._request("POST", "/device/type", json_body={"text": str(text), "enter": bool(enter)})

    def launch(
        self,
        pkg: Optional[str] = None,
        *,
        activity: Optional[str] = None,
        uri: Optional[str] = None,
        clear_task: bool = False,
        user_id: Optional[int] = None,
    ) -> Dict[str, Any]:
        """POST /device/launch."""
        if not pkg and not uri:
            raise InvalidArgsError(
                "launch requires at least `pkg` or `uri`",
                hint="Example: launch('com.tencent.mm') or launch(uri='https://example.com')",
            )
        body: Dict[str, Any] = {"clear_task": bool(clear_task)}
        if pkg:
            body["pkg"] = pkg
        if activity:
            body["activity"] = activity
        if uri:
            body["uri"] = uri
        if user_id is not None:
            body["user_id"] = int(user_id)
        return self._request("POST", "/device/launch", json_body=body)

    def xiaoai_status(self) -> Dict[str, Any]:
        """GET /xiaoai/status."""
        return self._request("GET", "/xiaoai/status")

    def xiaoai_stop(self) -> Dict[str, Any]:
        """POST /xiaoai/stop."""
        return self._request("POST", "/xiaoai/stop", json_body={})

    def xiaoai_mitm(
        self,
        *,
        clear: bool = False,
        target_pkg: Optional[str] = None,
        target_name: Optional[str] = None,
        stand_in_pkg: Optional[str] = None,
        stand_in_name: Optional[str] = None,
        redirect_to: Optional[str] = None,
        max_wait: Optional[int] = None,
        block_escape: Optional[bool] = None,
        drop_launch: Optional[bool] = None,
    ) -> Dict[str, Any]:
        """POST /xiaoai/mitm."""
        if clear:
            return self._request("POST", "/xiaoai/mitm", json_body={"clear": True})
        body: Dict[str, Any] = {}
        mapping = {
            "target_pkg": target_pkg,
            "target_name": target_name,
            "stand_in_pkg": stand_in_pkg,
            "stand_in_name": stand_in_name,
            "redirect_to": redirect_to,
            "max_wait": max_wait,
            "block_escape": block_escape,
            "drop_launch": drop_launch,
        }
        for k, v in mapping.items():
            if v is not None:
                body[k] = v
        if not body:
            raise InvalidArgsError(
                "xiaoai_mitm requires clear=True or at least one MITM parameter"
            )
        return self._request("POST", "/xiaoai/mitm", json_body=body)

    def xiaoai_run(
        self,
        goal: str,
        *,
        target_pkg: Optional[str] = None,
        target_name: Optional[str] = None,
        stand_in_pkg: Optional[str] = None,
        stand_in_name: Optional[str] = None,
        preset: Optional[str] = None,
        direct: bool = False,
        prompt_template: Optional[str] = None,
        user_id: Optional[int] = None,
        redirect_to: Optional[str] = None,
        block_escape: Optional[bool] = None,
        launch_target_first: Optional[bool] = None,
        timeout_ms: Optional[int] = None,
    ) -> Dict[str, Any]:
        """POST /xiaoai/run (Copilot execution)."""
        if not goal or not str(goal).strip():
            raise InvalidArgsError("goal must be a non-empty string")
        body: Dict[str, Any] = {"goal": str(goal)}

        if direct:
            stand_in_pkg = ""
            stand_in_name = ""
        elif preset:
            key = preset.lower().strip()
            if key not in STAND_IN_PRESETS:
                known = ", ".join(sorted(STAND_IN_PRESETS.keys()))
                raise InvalidArgsError(
                    f"Unknown stand-in preset {preset!r}",
                    hint=f"Available presets: {known}",
                )
            p_cfg = STAND_IN_PRESETS[key]
            stand_in_pkg = stand_in_pkg or p_cfg["stand_in_pkg"]
            stand_in_name = stand_in_name or p_cfg["stand_in_name"]

        optional_fields = {
            "target_pkg": target_pkg,
            "target_name": target_name,
            "stand_in_pkg": stand_in_pkg,
            "stand_in_name": stand_in_name,
            "prompt_template": prompt_template,
            "user_id": int(user_id) if user_id is not None else None,
            "redirect_to": redirect_to,
            "block_escape": block_escape,
            "launch_target_first": launch_target_first,
            "timeout_ms": int(timeout_ms) if timeout_ms is not None else None,
        }
        for k, v in optional_fields.items():
            if v is not None:
                body[k] = v

        http_timeout = self.timeout
        if timeout_ms is not None:
            http_timeout = max(http_timeout, (int(timeout_ms) / 1000.0) + 15.0)

        return self._request("POST", "/xiaoai/run", json_body=body, timeout=http_timeout)

    # ------------------------------------------------------------------
    # AI Session lifecycle endpoints
    # ------------------------------------------------------------------

    def begin_session(
        self,
        status: str = "AI 正在操作手机",
        ttl_ms: int = 120000,
        keep_awake: bool = True,
    ) -> Dict[str, Any]:
        """POST /session/begin."""
        if int(ttl_ms) <= 0:
            raise InvalidArgsError("ttl_ms must be > 0")
        body = {
            "status": str(status),
            "ttl_ms": int(ttl_ms),
            "keep_awake": bool(keep_awake),
        }
        return self._request("POST", "/session/begin", json_body=body)

    def set_status(
        self,
        status: str,
        session_id: Optional[str] = None,
        extend_ttl_ms: Optional[int] = None,
    ) -> Dict[str, Any]:
        """POST /session/status."""
        body: Dict[str, Any] = {"status": str(status)}
        if session_id is not None:
            body["session_id"] = str(session_id)
        if extend_ttl_ms is not None:
            if int(extend_ttl_ms) <= 0:
                raise InvalidArgsError("extend_ttl_ms must be > 0")
            body["extend_ttl_ms"] = int(extend_ttl_ms)
        return self._request("POST", "/session/status", json_body=body)

    def session_state(
        self,
        since_seq: Optional[int] = None,
        wait_change_ms: int = 0,
    ) -> Dict[str, Any]:
        """GET /session/state with optional long-poll parameters."""
        params: Dict[str, Any] = {}
        if since_seq is not None:
            params["since_seq"] = int(since_seq)
        wait_ms = int(wait_change_ms)
        if wait_ms < 0:
            raise InvalidArgsError("wait_change_ms must be >= 0")
        if wait_ms > 0:
            params["wait_change_ms"] = wait_ms
        http_timeout = self.timeout
        if wait_ms > 0:
            http_timeout = max(http_timeout, (wait_ms / 1000.0) + 10.0)
        return self._request("GET", "/session/state", params=params or None, timeout=http_timeout)

    def end_session(
        self,
        session_id: Optional[str] = None,
        reason: str = "client_end",
    ) -> Dict[str, Any]:
        """POST /session/end."""
        body: Dict[str, Any] = {}
        if session_id is not None:
            body["session_id"] = str(session_id)
        if reason is not None:
            body["reason"] = str(reason)
        return self._request("POST", "/session/end", json_body=body)

    def session(
        self,
        status: str = "AI 正在操作手机",
        ttl_ms: int = 120000,
        keep_awake: bool = True,
    ) -> AiSession:
        """Return an `AiSession` context manager for automatic begin/end lifecycle."""
        return AiSession(
            self,
            status=status,
            ttl_ms=ttl_ms,
            keep_awake=keep_awake,
        )

    # ------------------------------------------------------------------
    # High-level composable primitives
    # ------------------------------------------------------------------

    def observe(
        self,
        *,
        fmt: str = "jpeg",
        quality: int = 80,
        scale: float = 0.5,
        save_path: Optional[Union[str, Path]] = None,
        as_base64: bool = False,
        include_tasks: bool = False,
    ) -> Dict[str, Any]:
        """Single-call device snapshot: foreground + screen dimensions + screenshot."""
        health_info = self.health()
        fg = self.foreground()

        out_path: Optional[Path] = None
        if save_path is not None:
            out_path = Path(save_path)
        elif not as_base64:
            ext = "jpg" if fmt.lower() == "jpeg" else "png"
            tmp_dir = Path(tempfile.gettempdir()) / "xaibridge"
            tmp_dir.mkdir(parents=True, exist_ok=True)
            out_path = tmp_dir / f"observe_{int(time.time() * 1000)}.{ext}"

        img_bytes = self.screenshot(fmt=fmt, quality=quality, scale=scale, save_path=out_path)
        result: Dict[str, Any] = {
            "pkg": fg.get("pkg"),
            "activity": fg.get("activity"),
            "screen_width": health_info.get("screen_width"),
            "screen_height": health_info.get("screen_height"),
            "format": fmt.lower(),
            "mime_type": f"image/{fmt.lower()}",
            "bytes_len": len(img_bytes),
        }
        if out_path is not None:
            result["screenshot_path"] = str(out_path)
        if as_base64:
            result["image_base64"] = base64.b64encode(img_bytes).decode("ascii")
        if include_tasks:
            result["tasks"] = fg.get("tasks", [])
        return result

    def wait_foreground(
        self,
        target_pkg: str,
        *,
        timeout: float = 15.0,
        interval: float = 0.5,
        activity_contains: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Poll `/device/foreground` until foreground matches `target_pkg`."""
        if not target_pkg:
            raise InvalidArgsError("target_pkg must be a non-empty string")
        if timeout <= 0:
            raise InvalidArgsError("timeout must be > 0")
        if interval <= 0:
            raise InvalidArgsError("interval must be > 0")

        start = time.monotonic()
        deadline = start + float(timeout)
        attempts = 0
        last_fg: Dict[str, Any] = {}

        while True:
            attempts += 1
            last_fg = self.foreground()
            cur_pkg = last_fg.get("pkg")
            cur_act = last_fg.get("activity") or ""
            pkg_ok = cur_pkg == target_pkg
            act_ok = (activity_contains is None) or (activity_contains in cur_act)
            if pkg_ok and act_ok:
                return {
                    "matched": True,
                    "pkg": cur_pkg,
                    "activity": cur_act,
                    "attempts": attempts,
                    "elapsed_ms": int((time.monotonic() - start) * 1000),
                }
            now = time.monotonic()
            if now >= deadline:
                raise BridgeTimeoutError(
                    f"Timed out after {timeout:.1f}s waiting for foreground {target_pkg!r} "
                    f"(last seen: {cur_pkg!r} / {cur_act!r})",
                    hint="Verify the app is installed and not blocked by a permission dialog.",
                    details={
                        "target_pkg": target_pkg,
                        "last_pkg": cur_pkg,
                        "last_activity": cur_act,
                        "attempts": attempts,
                    },
                )
            time.sleep(min(float(interval), max(0.0, deadline - now)))

    def execute_atomic_action(self, action: Mapping[str, Any]) -> Dict[str, Any]:
        """Execute one atomic action dict: tap/swipe/key/type/launch/sleep/wait_fg."""
        if not isinstance(action, Mapping):
            raise InvalidArgsError(f"Action must be a JSON object, got {type(action).__name__}")
        atype = str(action.get("type") or action.get("action") or "").strip().lower()
        if not atype:
            raise InvalidArgsError("Action object must include a 'type' field")

        if atype == "tap":
            return self.tap(
                action.get("x"),
                action.get("y"),
                nx=action.get("nx"),
                ny=action.get("ny"),
                duration_ms=action.get("duration_ms"),
            )
        if atype == "swipe":
            return self.swipe(
                action.get("x1"),
                action.get("y1"),
                action.get("x2"),
                action.get("y2"),
                nx1=action.get("nx1"),
                ny1=action.get("ny1"),
                nx2=action.get("nx2"),
                ny2=action.get("ny2"),
                duration_ms=action.get("duration_ms"),
                steps=action.get("steps"),
            )
        if atype == "key":
            if "keycode" not in action and "key" not in action:
                raise InvalidArgsError("key action requires 'keycode'")
            kc = action.get("keycode", action.get("key"))
            return self.key(kc, meta=int(action.get("meta", 0)))
        if atype == "type":
            if "text" not in action:
                raise InvalidArgsError("type action requires 'text'")
            return self.type_text(str(action["text"]), enter=bool(action.get("enter", False)))
        if atype == "launch":
            return self.launch(
                action.get("pkg"),
                activity=action.get("activity"),
                uri=action.get("uri"),
                clear_task=bool(action.get("clear_task", False)),
                user_id=action.get("user_id"),
            )
        if atype in ("sleep", "wait"):
            secs = action.get("seconds")
            if secs is None and "ms" in action:
                secs = float(action["ms"]) / 1000.0
            if secs is None:
                secs = 1.0
            secs_f = float(secs)
            if secs_f < 0:
                raise InvalidArgsError("sleep/wait duration must be >= 0")
            time.sleep(secs_f)
            return {"ok": True, "slept_seconds": secs_f}
        if atype in ("wait_fg", "wait_foreground"):
            pkg = action.get("pkg") or action.get("target_pkg")
            if not pkg:
                raise InvalidArgsError("wait_fg action requires 'pkg'")
            return self.wait_foreground(
                str(pkg),
                timeout=float(action.get("timeout", 15.0)),
                interval=float(action.get("interval", 0.5)),
                activity_contains=action.get("activity_contains"),
            )
        raise InvalidArgsError(
            f"Unsupported atomic action type {atype!r}",
            hint="Supported types: tap, swipe, key, type, launch, sleep, wait_fg",
        )

    def act(
        self,
        actions: Sequence[Mapping[str, Any]],
        *,
        continue_on_error: bool = False,
    ) -> Dict[str, Any]:
        """Execute a sequence of atomic actions, returning per-step results."""
        if not isinstance(actions, Sequence) or isinstance(actions, (str, bytes)):
            raise InvalidArgsError("actions must be a JSON array of action objects")
        results: List[Dict[str, Any]] = []
        succeeded = 0
        failed = 0
        stopped_early = False

        for idx, action in enumerate(actions):
            t0 = time.monotonic()
            atype = (
                str(action.get("type") or action.get("action") or "unknown")
                if isinstance(action, Mapping)
                else "invalid"
            )
            try:
                res = self.execute_atomic_action(action)
                succeeded += 1
                results.append(
                    {
                        "index": idx,
                        "type": atype,
                        "ok": True,
                        "elapsed_ms": int((time.monotonic() - t0) * 1000),
                        "result": res,
                    }
                )
            except XaiBridgeError as exc:
                failed += 1
                results.append(
                    {
                        "index": idx,
                        "type": atype,
                        "ok": False,
                        "elapsed_ms": int((time.monotonic() - t0) * 1000),
                        "error": exc.to_dict(),
                        "hint": exc.hint,
                    }
                )
                if isinstance(exc, SessionInterruptedError) or not continue_on_error:
                    stopped_early = True
                    break

        return {
            "ok": failed == 0,
            "total": len(actions),
            "executed": len(results),
            "succeeded": succeeded,
            "failed": failed,
            "stopped_early": stopped_early,
            "steps": results,
        }

    def doctor(self) -> Dict[str, Any]:
        """One-stop health, auth, hook, screen, and foreground diagnostics."""
        port = _extract_port(self.base_url)
        checks: Dict[str, Any] = {
            "connectivity": False,
            "hooks": False,
            "auth": False,
            "input_ready": False,
            "xiaoai_status": False,
        }
        issues: List[str] = []
        fixes: List[str] = []
        health_data: Optional[Dict[str, Any]] = None
        hooks_map: Dict[str, bool] = {}
        missing_hooks: List[str] = []
        screen_info: Dict[str, Any] = {}
        fg_info: Dict[str, Any] = {}
        xiaoai_info: Dict[str, Any] = {}

        # 1. Connectivity + /health
        try:
            health_data = self.health()
            checks["connectivity"] = True
            checks["input_ready"] = bool(health_data.get("input_ready"))
            screen_info = {
                "width": health_data.get("screen_width"),
                "height": health_data.get("screen_height"),
            }
            if not checks["input_ready"]:
                issues.append("input_ready is false on bridge server")
                fixes.append("Check LSPosed logs for com.miui.voiceassist input injector initialization.")
            raw_hooks = health_data.get("hooks") or {}
            for h in EXPECTED_HOOKS:
                ok_h = bool(raw_hooks.get(h))
                hooks_map[h] = ok_h
                if not ok_h:
                    missing_hooks.append(h)
            checks["hooks"] = len(missing_hooks) == 0
            if missing_hooks:
                issues.append(f"Inactive or missing hooks: {', '.join(missing_hooks)}")
                fixes.append(
                    "Verify XiaoAi Bridge module is enabled in LSPosed for com.miui.voiceassist "
                    "and force-stop + relaunch com.miui.voiceassist."
                )
        except XaiBridgeError as exc:
            issues.append(f"Connectivity failed: {exc.message}")
            fixes.append(f"adb forward tcp:{port} tcp:{DEFAULT_PORT}")
            fixes.append("xaibridge --adb doctor")
            return {
                "ok": False,
                "base_url": self.base_url,
                "token_source": self.token_source,
                "checks": checks,
                "service": None,
                "screen": screen_info,
                "hooks": hooks_map,
                "missing_hooks": missing_hooks,
                "foreground": fg_info,
                "xiaoai": xiaoai_info,
                "issues": issues,
                "fixes": fixes,
            }

        # 2. Auth + /device/foreground
        if not self.token:
            issues.append("No authentication token found")
            fixes.append("xaibridge --adb doctor  # pulls and caches token automatically")
            fixes.append(
                f"adb shell su -c 'cat {DEVICE_TOKEN_PATH}' > {self.cache_path}"
            )
        else:
            try:
                fg = self.foreground()
                checks["auth"] = True
                fg_info = {
                    "pkg": fg.get("pkg"),
                    "activity": fg.get("activity"),
                    "task_count": len(fg.get("tasks") or []),
                }
            except ConnectionAuthError as exc:
                issues.append(f"Auth check failed: {exc.message}")
                fixes.append("rm -f ~/.cache/xaibridge/token && xaibridge --adb doctor")
            except XaiBridgeError as exc:
                issues.append(f"Foreground check failed: {exc.message}")

        # 3. /xiaoai/status
        if checks["auth"]:
            try:
                st = self.xiaoai_status()
                checks["xiaoai_status"] = True
                xiaoai_info = {
                    "running": bool(st.get("running")),
                    "mitm_active": bool(st.get("mitm")),
                }
            except XaiBridgeError as exc:
                issues.append(f"XiaoAi status check failed: {exc.message}")

        overall_ok = (
            checks["connectivity"]
            and checks["hooks"]
            and checks["auth"]
            and checks["input_ready"]
        )
        return {
            "ok": overall_ok,
            "base_url": self.base_url,
            "token_source": self.token_source,
            "checks": checks,
            "service": {
                "name": health_data.get("service"),
                "version": health_data.get("version"),
                "pid": health_data.get("pid"),
                "port": health_data.get("port"),
            },
            "screen": screen_info,
            "hooks": hooks_map,
            "missing_hooks": missing_hooks,
            "foreground": fg_info,
            "xiaoai": xiaoai_info,
            "issues": issues,
            "fixes": fixes,
        }
