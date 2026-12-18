"""Machine-readable CLI/SDK JSON Schema & OpenAI Tool-Calling definitions."""

from __future__ import annotations

from typing import Any, Dict, List, Mapping, Optional

from .sdk import (
    DEFAULT_BASE_URL,
    EXPECTED_HOOKS,
    KEYCODES,
    STAND_IN_PRESETS,
    ExitCode,
    InvalidArgsError,
    XaiBridge,
)


def _openai_tool(name: str, description: str, properties: Dict[str, Any], required: List[str]) -> Dict[str, Any]:
    return {
        "type": "function",
        "function": {
            "name": name,
            "description": description,
            "parameters": {
                "type": "object",
                "properties": properties,
                "required": required,
                "additionalProperties": False,
            },
        },
    }


def build_openai_tools() -> List[Dict[str, Any]]:
    """Return OpenAI tool-calling JSON Schema definitions for XiaoAi Bridge."""
    return [
        _openai_tool(
            "xaibridge_doctor",
            "Run one-stop diagnostics on XiaoAi Bridge connectivity, auth, 8 hooks, screen size, and foreground app.",
            {},
            [],
        ),
        _openai_tool(
            "xaibridge_observe",
            "Capture current foreground package/activity, screen dimensions, and screenshot in a single call.",
            {
                "format": {"type": "string", "enum": ["jpeg", "png"], "default": "jpeg"},
                "quality": {"type": "integer", "minimum": 1, "maximum": 100, "default": 80},
                "scale": {"type": "number", "minimum": 0.05, "maximum": 2.0, "default": 0.5},
                "as_base64": {"type": "boolean", "default": False},
                "save_path": {"type": "string"},
                "include_tasks": {"type": "boolean", "default": False},
            },
            [],
        ),
        _openai_tool(
            "xaibridge_act",
            "Execute a sequence of atomic device actions (tap, swipe, key, type, launch, sleep, wait_fg) in one call.",
            {
                "actions": {
                    "type": "array",
                    "description": "Ordered list of atomic action objects with 'type' field.",
                    "items": {"type": "object"},
                },
                "continue_on_error": {"type": "boolean", "default": False},
            },
            ["actions"],
        ),
        _openai_tool(
            "xaibridge_tap",
            "Tap the screen using pixel (x, y) or normalized (nx, ny in [0,1]) coordinates.",
            {
                "x": {"type": "integer"},
                "y": {"type": "integer"},
                "nx": {"type": "number", "minimum": 0.0, "maximum": 1.0},
                "ny": {"type": "number", "minimum": 0.0, "maximum": 1.0},
                "duration_ms": {"type": "integer", "minimum": 0},
            },
            [],
        ),
        _openai_tool(
            "xaibridge_swipe",
            "Swipe across the screen using pixel (x1,y1,x2,y2) or normalized (nx1,ny1,nx2,ny2) coordinates.",
            {
                "x1": {"type": "integer"},
                "y1": {"type": "integer"},
                "x2": {"type": "integer"},
                "y2": {"type": "integer"},
                "nx1": {"type": "number", "minimum": 0.0, "maximum": 1.0},
                "ny1": {"type": "number", "minimum": 0.0, "maximum": 1.0},
                "nx2": {"type": "number", "minimum": 0.0, "maximum": 1.0},
                "ny2": {"type": "number", "minimum": 0.0, "maximum": 1.0},
                "duration_ms": {"type": "integer", "minimum": 1},
                "steps": {"type": "integer", "minimum": 1},
            },
            [],
        ),
        _openai_tool(
            "xaibridge_key",
            "Send an Android KeyEvent by integer keycode or alias (home, back, enter, recent, esc, del).",
            {
                "keycode": {"oneOf": [{"type": "integer"}, {"type": "string"}]},
                "meta": {"type": "integer", "default": 0},
            },
            ["keycode"],
        ),
        _openai_tool(
            "xaibridge_type",
            "Type text into the currently focused Android input field.",
            {
                "text": {"type": "string"},
                "enter": {"type": "boolean", "default": False},
            },
            ["text"],
        ),
        _openai_tool(
            "xaibridge_launch",
            "Launch an Android app by package name, optional activity, or deep-link URI.",
            {
                "pkg": {"type": "string"},
                "activity": {"type": "string"},
                "uri": {"type": "string"},
                "clear_task": {"type": "boolean", "default": False},
                "user_id": {"type": "integer", "description": "0=main user, 999=Xiaomi dual app (XSpace)"},
            },
            [],
        ),
        _openai_tool(
            "xaibridge_wait_fg",
            "Poll foreground until the target package (and optional activity substring) is active.",
            {
                "pkg": {"type": "string"},
                "timeout": {"type": "number", "default": 15.0},
                "interval": {"type": "number", "default": 0.5},
                "activity_contains": {"type": "string"},
            },
            ["pkg"],
        ),
        _openai_tool(
            "xaibridge_copilot",
            "Run XiaoAi UI Agent Copilot with optional stand-in MITM preset (qunar, taobao, jd, meituan, ctrip).",
            {
                "goal": {"type": "string"},
                "preset": {"type": "string", "enum": sorted(STAND_IN_PRESETS.keys())},
                "target_pkg": {"type": "string"},
                "target_name": {"type": "string"},
                "stand_in_pkg": {"type": "string"},
                "stand_in_name": {"type": "string"},
                "direct": {"type": "boolean", "description": "Disable stand-in MITM and use native XiaoAi direct mode"},
                "prompt_template": {"type": "string", "description": "Template for sent prompt (default '打开{app}，{goal}')"},
                "user_id": {"type": "integer", "description": "0=main user, 999=Xiaomi dual app (XSpace)"},
                "redirect_to": {"type": "string"},
                "block_escape": {"type": "boolean"},
                "launch_target_first": {"type": "boolean"},
                "timeout_ms": {"type": "integer", "minimum": 1000},
            },
            ["goal"],
        ),
        _openai_tool(
            "xaibridge_xiaoai_status",
            "Get current XiaoAi Copilot running state, hooks, active MITM config, and session info.",
            {},
            [],
        ),
        _openai_tool(
            "xaibridge_xiaoai_stop",
            "Stop the currently running XiaoAi Copilot session.",
            {},
            [],
        ),
        _openai_tool(
            "xaibridge_xiaoai_mitm",
            "Configure or clear XiaoAi MITM stand-in interception parameters.",
            {
                "clear": {"type": "boolean", "default": False},
                "target_pkg": {"type": "string"},
                "target_name": {"type": "string"},
                "stand_in_pkg": {"type": "string"},
                "stand_in_name": {"type": "string"},
                "redirect_to": {"type": "string"},
                "max_wait": {"type": "integer"},
                "block_escape": {"type": "boolean"},
                "drop_launch": {"type": "boolean"},
            },
            [],
        ),
        _openai_tool(
            "xaibridge_run_workflow",
            "Execute a declarative multi-step workflow JSON file with retries, error policy, and variable interpolation.",
            {
                "file": {"type": "string"},
                "vars": {"type": "object"},
                "dry_run": {"type": "boolean", "default": False},
            },
            ["file"],
        ),
        _openai_tool(
            "phone_session_begin",
            "Begin an AI phone-operation session (shows native overlay, enables keep-awake, tracks user takeover/end).",
            {
                "status": {"type": "string", "default": "AI 正在操作手机"},
                "ttl_ms": {"type": "integer", "minimum": 1000, "default": 120000},
                "keep_awake": {"type": "boolean", "default": True},
            },
            [],
        ),
        _openai_tool(
            "phone_session_status",
            "Update the status text (and optionally extend TTL) of the active AI phone-operation session.",
            {
                "status": {"type": "string"},
                "session_id": {"type": "string"},
                "extend_ttl_ms": {"type": "integer", "minimum": 1000},
            },
            ["status"],
        ),
        _openai_tool(
            "phone_session_state",
            "Query current AI phone-operation session state, optionally long-polling for state changes.",
            {
                "since_seq": {"type": "integer", "minimum": 0},
                "wait_change_ms": {"type": "integer", "minimum": 0, "default": 0},
            },
            [],
        ),
        _openai_tool(
            "phone_session_end",
            "End the active AI phone-operation session and dismiss the overlay / release keep-awake.",
            {
                "session_id": {"type": "string"},
                "reason": {"type": "string", "default": "client_end"},
            },
            [],
        ),
    ]


def dispatch_openai_tool(
    client: XaiBridge,
    name: str,
    arguments: Optional[Mapping[str, Any]] = None,
) -> Any:
    """Dispatch an OpenAI tool call by name against an `XaiBridge` client."""
    args: Dict[str, Any] = dict(arguments) if isinstance(arguments, Mapping) else {}
    if name == "phone_session_begin":
        return client.begin_session(
            status=str(args.get("status", "AI 正在操作手机")),
            ttl_ms=int(args.get("ttl_ms", 120000)),
            keep_awake=bool(args.get("keep_awake", True)),
        )
    if name == "phone_session_status":
        if "status" not in args:
            raise InvalidArgsError("phone_session_status requires 'status'")
        return client.set_status(
            str(args["status"]),
            session_id=args.get("session_id"),
            extend_ttl_ms=args.get("extend_ttl_ms"),
        )
    if name == "phone_session_state":
        return client.session_state(
            since_seq=args.get("since_seq"),
            wait_change_ms=int(args.get("wait_change_ms", 0)),
        )
    if name == "phone_session_end":
        return client.end_session(
            session_id=args.get("session_id"),
            reason=str(args.get("reason", "client_end")),
        )
    if name == "xaibridge_doctor":
        return client.doctor()
    if name == "xaibridge_observe":
        return client.observe(
            fmt=str(args.get("format", "jpeg")),
            quality=int(args.get("quality", 80)),
            scale=float(args.get("scale", 0.5)),
            save_path=args.get("save_path"),
            as_base64=bool(args.get("as_base64", False)),
            include_tasks=bool(args.get("include_tasks", False)),
        )
    if name == "xaibridge_act":
        return client.act(
            args.get("actions", []),
            continue_on_error=bool(args.get("continue_on_error", False)),
        )
    if name == "xaibridge_tap":
        return client.tap(
            args.get("x"),
            args.get("y"),
            nx=args.get("nx"),
            ny=args.get("ny"),
            duration_ms=args.get("duration_ms"),
        )
    if name == "xaibridge_swipe":
        return client.swipe(
            args.get("x1"),
            args.get("y1"),
            args.get("x2"),
            args.get("y2"),
            nx1=args.get("nx1"),
            ny1=args.get("ny1"),
            nx2=args.get("nx2"),
            ny2=args.get("ny2"),
            duration_ms=args.get("duration_ms"),
            steps=args.get("steps"),
        )
    if name == "xaibridge_key":
        if "keycode" not in args:
            raise InvalidArgsError("xaibridge_key requires 'keycode'")
        return client.key(args["keycode"], meta=int(args.get("meta", 0)))
    if name == "xaibridge_type":
        if "text" not in args:
            raise InvalidArgsError("xaibridge_type requires 'text'")
        return client.type_text(str(args["text"]), enter=bool(args.get("enter", False)))
    if name == "xaibridge_launch":
        return client.launch(
            args.get("pkg"),
            activity=args.get("activity"),
            uri=args.get("uri"),
            clear_task=bool(args.get("clear_task", False)),
            user_id=args.get("user_id"),
        )
    if name == "xaibridge_wait_fg":
        if "pkg" not in args:
            raise InvalidArgsError("xaibridge_wait_fg requires 'pkg'")
        return client.wait_foreground(
            str(args["pkg"]),
            timeout=float(args.get("timeout", 15.0)),
            interval=float(args.get("interval", 0.5)),
            activity_contains=args.get("activity_contains"),
        )
    if name == "xaibridge_copilot":
        if "goal" not in args:
            raise InvalidArgsError("xaibridge_copilot requires 'goal'")
        return client.xiaoai_run(
            str(args["goal"]),
            preset=args.get("preset"),
            target_pkg=args.get("target_pkg"),
            target_name=args.get("target_name"),
            stand_in_pkg=args.get("stand_in_pkg"),
            stand_in_name=args.get("stand_in_name"),
            direct=bool(args.get("direct", False)),
            prompt_template=args.get("prompt_template"),
            user_id=args.get("user_id"),
            redirect_to=args.get("redirect_to"),
            block_escape=args.get("block_escape"),
            launch_target_first=args.get("launch_target_first"),
            timeout_ms=args.get("timeout_ms"),
        )
    if name == "xaibridge_xiaoai_status":
        return client.xiaoai_status()
    if name == "xaibridge_xiaoai_stop":
        return client.xiaoai_stop()
    if name == "xaibridge_xiaoai_mitm":
        return client.xiaoai_mitm(
            clear=bool(args.get("clear", False)),
            target_pkg=args.get("target_pkg"),
            target_name=args.get("target_name"),
            stand_in_pkg=args.get("stand_in_pkg"),
            stand_in_name=args.get("stand_in_name"),
            redirect_to=args.get("redirect_to"),
            max_wait=args.get("max_wait"),
            block_escape=args.get("block_escape"),
            drop_launch=args.get("drop_launch"),
        )
    if name == "xaibridge_run_workflow":
        if "file" not in args:
            raise InvalidArgsError("xaibridge_run_workflow requires 'file'")
        from .workflow import run_workflow

        return run_workflow(
            client,
            args["file"],
            variables=args.get("vars"),
            dry_run=bool(args.get("dry_run", False)),
        )
    raise InvalidArgsError(f"Unknown OpenAI tool: {name!r}")


def build_cli_commands() -> List[Dict[str, Any]]:
    """Return structured metadata for all CLI subcommands."""
    return [
        {"name": "doctor", "summary": "One-stop health, auth, 8-hook, screen, and foreground diagnostics", "example": "xaibridge doctor --json"},
        {"name": "schema", "summary": "Output CLI/SDK JSON Schema and OpenAI Tool-Calling specs", "args": ["--format full|openai|cli|sdk"], "example": "xaibridge schema --format openai"},
        {"name": "health", "summary": "GET /health (no auth required)", "example": "xaibridge health --json"},
        {"name": "fg", "aliases": ["foreground"], "summary": "GET /device/foreground", "example": "xaibridge fg --json"},
        {"name": "screenshot", "summary": "Capture screenshot to file or base64", "args": ["-o/--out", "--format jpeg|png", "--quality", "--scale", "--base64"], "example": "xaibridge screenshot -o screen.jpg"},
        {"name": "observe", "summary": "One-call foreground + screen size + screenshot", "args": ["-o/--out", "--format", "--quality", "--scale", "--base64", "--tasks"], "example": "xaibridge observe --base64 --json"},
        {"name": "tap", "summary": "Tap by pixel (x y) or normalized (--nx --ny)", "args": ["x", "y", "--nx", "--ny", "--duration"], "example": "xaibridge tap --nx 0.5 --ny 0.8"},
        {"name": "swipe", "summary": "Swipe by pixel or normalized coordinates", "args": ["x1", "y1", "x2", "y2", "--nx1", "--ny1", "--nx2", "--ny2", "--duration", "--steps"], "example": "xaibridge swipe --nx1 0.5 --ny1 0.8 --nx2 0.5 --ny2 0.2"},
        {"name": "key", "summary": "Send Android keycode or alias (back, home, enter, recent)", "args": ["keycode", "--meta"], "example": "xaibridge key back"},
        {"name": "type", "summary": "Type text into focused input", "args": ["text", "--enter"], "example": "xaibridge type 'hello' --enter"},
        {"name": "launch", "summary": "Launch app by package, activity, or URI", "args": ["pkg", "--activity", "--uri", "--clear-task"], "example": "xaibridge launch com.tencent.mm"},
        {"name": "wait-fg", "summary": "Poll until foreground matches target package", "args": ["pkg", "--timeout", "--interval", "--activity"], "example": "xaibridge wait-fg com.tencent.mm --timeout 10"},
        {"name": "act", "summary": "Run sequential atomic actions from JSON array, file, or stdin", "args": ["actions", "--file", "--continue-on-error"], "example": "xaibridge act '[{\"type\":\"tap\",\"nx\":0.5,\"ny\":0.5},{\"type\":\"sleep\",\"seconds\":1}]' --json"},
        {"name": "copilot", "summary": "Run XiaoAi Copilot with optional stand-in preset", "args": ["goal", "--preset", "--target-pkg", "--target-name", "--stand-in-pkg", "--stand-in-name", "--redirect-to", "--block-escape", "--launch-target-first", "--timeout-ms"], "example": "xaibridge copilot '点击签到' --preset qunar --target-pkg com.example.app"},
        {"name": "status", "summary": "GET /xiaoai/status", "example": "xaibridge status --json"},
        {"name": "stop", "summary": "POST /xiaoai/stop", "example": "xaibridge stop --json"},
        {"name": "mitm", "summary": "Configure or clear XiaoAi MITM interception", "args": ["--clear", "--target-pkg", "--target-name", "--stand-in-pkg", "--stand-in-name", "--redirect-to", "--max-wait", "--block-escape", "--drop-launch"], "example": "xaibridge mitm --clear"},
        {"name": "run-workflow", "summary": "Run declarative JSON workflow file", "args": ["file", "--var KEY=VALUE", "--dry-run"], "example": "xaibridge run-workflow client/examples/daily_checkin.json --var target_pkg=com.example.app"},
        {"name": "session", "summary": "Manage AI operation session lifecycle (begin|status|state|end)", "args": ["begin|status|state|end", "--status", "--ttl-ms", "--keep-awake/--no-keep-awake", "--session-id", "--extend-ttl-ms", "--since-seq", "--wait-change-ms", "--reason"], "example": "xaibridge session begin 'AI 正在操作手机' --json"},
        {"name": "vlm", "summary": "Run VLM GUI agent loop", "args": ["goal", "--max-steps", "--model", "--api-base", "--api-key", "--allow-copilot", "--preset", "--trajectory-out"], "example": "xaibridge vlm '打开设置并进入WLAN' --max-steps 8 --json"},
    ]


def build_sdk_methods() -> List[Dict[str, Any]]:
    """Return structured metadata for `XaiBridge` Python SDK methods."""
    return [
        {"name": "health", "endpoint": "GET /health", "auth": False},
        {"name": "foreground", "endpoint": "GET /device/foreground", "auth": True},
        {"name": "dual_apps", "endpoint": "GET /device/dual_apps", "auth": True},
        {"name": "screenshot", "endpoint": "GET /device/screenshot", "auth": True},
        {"name": "tap", "endpoint": "POST /device/tap", "auth": True},
        {"name": "swipe", "endpoint": "POST /device/swipe", "auth": True},
        {"name": "key", "endpoint": "POST /device/key", "auth": True},
        {"name": "type_text", "endpoint": "POST /device/type", "auth": True},
        {"name": "launch", "endpoint": "POST /device/launch", "auth": True},
        {"name": "xiaoai_status", "endpoint": "GET /xiaoai/status", "auth": True},
        {"name": "xiaoai_stop", "endpoint": "POST /xiaoai/stop", "auth": True},
        {"name": "xiaoai_mitm", "endpoint": "POST /xiaoai/mitm", "auth": True},
        {"name": "xiaoai_run", "endpoint": "POST /xiaoai/run", "auth": True},
        {"name": "observe", "endpoint": "composite(health+foreground+screenshot)", "auth": True},
        {"name": "wait_foreground", "endpoint": "composite(poll foreground)", "auth": True},
        {"name": "act", "endpoint": "composite(batch atomic actions)", "auth": True},
        {"name": "begin_session", "endpoint": "POST /session/begin", "auth": True},
        {"name": "set_status", "endpoint": "POST /session/status", "auth": True},
        {"name": "session_state", "endpoint": "GET /session/state", "auth": True},
        {"name": "end_session", "endpoint": "POST /session/end", "auth": True},
        {"name": "session", "endpoint": "context_manager(begin_session+end_session)", "auth": True},
        {"name": "doctor", "endpoint": "composite(health+foreground+xiaoai_status)", "auth": False},
    ]


def build_schema(fmt: str = "full") -> Any:
    """Build machine-readable schema in 'full', 'openai', 'cli', or 'sdk' format."""
    key = fmt.lower().strip()
    if key == "openai":
        return build_openai_tools()
    if key == "cli":
        return build_cli_commands()
    if key == "sdk":
        return build_sdk_methods()
    return {
        "name": "xaibridge",
        "version": "0.2.0",
        "base_url_default": DEFAULT_BASE_URL,
        "token_resolution_order": [
            "--token",
            "XAIBRIDGE_TOKEN",
            "~/.cache/xaibridge/token",
            "/data/user/0/com.miui.voiceassist/files/xaibridge_token.txt",
            "--adb (adb forward + adb shell su -c cat + cache)",
        ],
        "exit_codes": {
            str(int(ExitCode.OK)): "Success",
            str(int(ExitCode.CONN_AUTH)): "Connection or authentication failure",
            str(int(ExitCode.TIMEOUT)): "Timeout",
            str(int(ExitCode.INVALID_ARGS)): "Invalid arguments or input",
            str(int(ExitCode.REMOTE_ERROR)): "Remote execution failure",
            str(int(ExitCode.SESSION_INTERRUPTED)): "AI session interrupted by user (takeover or end)",
        },
        "json_envelope": {
            "ok": "boolean",
            "cmd": "string",
            "elapsed_ms": "integer",
            "data": "object|array|null",
            "error": "{code, type, message, details?}|null",
            "hint": "string|null",
        },
        "expected_hooks": list(EXPECTED_HOOKS),
        "stand_in_presets": STAND_IN_PRESETS,
        "keycodes": KEYCODES,
        "cli_commands": build_cli_commands(),
        "sdk_methods": build_sdk_methods(),
        "openai_tools": build_openai_tools(),
    }
