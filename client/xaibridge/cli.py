"""AI-friendly CLI for XiaoAi Bridge."""

from __future__ import annotations

import argparse
import base64
import json
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

from .schema import build_schema
from .sdk import (
    DEFAULT_BASE_URL,
    EXPECTED_HOOKS,
    SESSION_INTERRUPTED_CODES,
    STAND_IN_PRESETS,
    ExitCode,
    InvalidArgsError,
    SessionInterruptedError,
    XaiBridge,
    XaiBridgeError,
)
from .vlm import VLMAgent
from .workflow import run_workflow

CLI_VERSION = "0.2.0"


class _BridgeArgumentParser(argparse.ArgumentParser):
    """ArgumentParser that raises InvalidArgsError (exit code 4) on usage errors."""

    def error(self, message: str) -> None:  # type: ignore[override]
        raise InvalidArgsError(message, hint=f"Run `{self.prog} --help` for usage.")


def _add_global_flags(parser: argparse.ArgumentParser, *, suppress_defaults: bool = False, include_timeout: bool = True) -> None:
    def _kw(default: Any) -> Dict[str, Any]:
        return {"default": argparse.SUPPRESS} if suppress_defaults else {"default": default}

    parser.add_argument("--url", help=f"Bridge base URL (default: {DEFAULT_BASE_URL})", **_kw(None))
    parser.add_argument("--token", help="Bearer token (overrides env/cache/device)", **_kw(None))
    parser.add_argument("--adb", action="store_true", help="Auto `adb forward` and pull/cache token", **_kw(False))
    parser.add_argument("--serial", help="ADB device serial for --adb", **_kw(None))
    if include_timeout:
        parser.add_argument("--timeout", type=float, help="HTTP request timeout in seconds (default: 30)", **_kw(30.0))
    parser.add_argument(
        "--auth-header",
        choices=["bearer", "x-bridge-token"],
        help="Auth header format (default: bearer)",
        **_kw("bearer"),
    )
    parser.add_argument("--json", dest="json_output", action="store_true", help="Emit machine-readable JSON envelope", **_kw(False))
    parser.add_argument("--quiet", action="store_true", help="Suppress non-essential human output", **_kw(False))


def _build_parser() -> _BridgeArgumentParser:
    shared = _BridgeArgumentParser(add_help=False)
    _add_global_flags(shared, suppress_defaults=True)

    root = _BridgeArgumentParser(
        prog="xaibridge",
        description="Zero-dependency AI-friendly CLI for XiaoAi Bridge local HTTP RPC.",
    )
    _add_global_flags(root, suppress_defaults=False)
    root.add_argument("--version", action="version", version=f"xaibridge {CLI_VERSION}")

    sub = root.add_subparsers(dest="cmd", metavar="<command>")

    # doctor
    sub.add_parser("doctor", parents=[shared], help="One-stop health, auth, 8-hook, screen, and foreground check")

    # schema
    p_schema = sub.add_parser("schema", parents=[shared], help="Output CLI/SDK JSON Schema & OpenAI Tool-Calling specs")
    p_schema.add_argument(
        "--format",
        dest="schema_format",
        choices=["full", "openai", "cli", "sdk"],
        default="full",
        help="Schema output subset (default: full)",
    )

    # health
    sub.add_parser("health", parents=[shared], help="GET /health (no auth)")

    # fg / foreground
    sub.add_parser("fg", aliases=["foreground"], parents=[shared], help="GET /device/foreground")
    sub.add_parser("dual-apps", parents=[shared], help="GET /device/dual_apps (Xiaomi XSpace User 999 apps)")

    # screenshot
    p_ss = sub.add_parser("screenshot", parents=[shared], help="Capture device screenshot")
    p_ss.add_argument("-o", "--out", default=None, help="Output file path")
    p_ss.add_argument("--format", dest="img_format", choices=["jpeg", "png"], default="jpeg")
    p_ss.add_argument("--quality", type=int, default=80)
    p_ss.add_argument("--scale", type=float, default=0.5)
    p_ss.add_argument("--base64", dest="as_base64", action="store_true", help="Include base64-encoded image")

    # observe
    p_obs = sub.add_parser("observe", parents=[shared], help="One-call foreground + screen dimensions + screenshot")
    p_obs.add_argument("-o", "--out", default=None, help="Save screenshot to path")
    p_obs.add_argument("--format", dest="img_format", choices=["jpeg", "png"], default="jpeg")
    p_obs.add_argument("--quality", type=int, default=80)
    p_obs.add_argument("--scale", type=float, default=0.5)
    p_obs.add_argument("--base64", dest="as_base64", action="store_true", help="Return base64 image inline")
    p_obs.add_argument("--tasks", action="store_true", help="Include full running tasks list")

    # tap
    p_tap = sub.add_parser("tap", parents=[shared], help="Tap pixel (x y) or normalized (--nx --ny)")
    p_tap.add_argument("x", nargs="?", type=float, default=None)
    p_tap.add_argument("y", nargs="?", type=float, default=None)
    p_tap.add_argument("--nx", type=float, default=None)
    p_tap.add_argument("--ny", type=float, default=None)
    p_tap.add_argument("--duration", dest="duration_ms", type=int, default=None, help="Press duration in ms")

    # swipe
    p_sw = sub.add_parser("swipe", parents=[shared], help="Swipe pixel (x1 y1 x2 y2) or normalized (--nx1..--ny2)")
    p_sw.add_argument("x1", nargs="?", type=float, default=None)
    p_sw.add_argument("y1", nargs="?", type=float, default=None)
    p_sw.add_argument("x2", nargs="?", type=float, default=None)
    p_sw.add_argument("y2", nargs="?", type=float, default=None)
    p_sw.add_argument("--nx1", type=float, default=None)
    p_sw.add_argument("--ny1", type=float, default=None)
    p_sw.add_argument("--nx2", type=float, default=None)
    p_sw.add_argument("--ny2", type=float, default=None)
    p_sw.add_argument("--duration", dest="duration_ms", type=int, default=None)
    p_sw.add_argument("--steps", type=int, default=None)

    # key
    p_key = sub.add_parser("key", parents=[shared], help="Send keycode or alias (back, home, enter, recent)")
    p_key.add_argument("keycode", help="Android keycode int or alias")
    p_key.add_argument("--meta", type=int, default=0)

    # type
    p_type = sub.add_parser("type", parents=[shared], help="Type text into focused input")
    p_type.add_argument("text", help="Text to input")
    p_type.add_argument("--enter", action="store_true", help="Press Enter after typing")

    # launch
    p_launch = sub.add_parser("launch", parents=[shared], help="Launch an app by package or URI")
    p_launch.add_argument("pkg", nargs="?", default=None, help="Android package name")
    p_launch.add_argument("--activity", default=None)
    p_launch.add_argument("--uri", default=None)
    p_launch.add_argument("--clear-task", action="store_true")
    p_launch.add_argument("--user-id", type=int, default=None, help="Android user ID (0=main, 999=Xiaomi dual app)")

    # wait-fg
    p_wfg = sub.add_parser("wait-fg", help="Wait until foreground matches target package")
    _add_global_flags(p_wfg, suppress_defaults=True, include_timeout=False)
    p_wfg.add_argument("pkg", help="Target package name")
    p_wfg.add_argument("--timeout", dest="wait_timeout", type=float, default=15.0, help="Max wait seconds (default: 15)")
    p_wfg.add_argument("--interval", type=float, default=0.5, help="Poll interval seconds (default: 0.5)")
    p_wfg.add_argument("--activity", default=None, help="Optional activity substring filter")

    # act
    p_act = sub.add_parser("act", parents=[shared], help="Execute sequential atomic actions from JSON array or file")
    p_act.add_argument("actions", nargs="?", default=None, help="JSON array string, file path, or '-' for stdin")
    p_act.add_argument("-f", "--file", dest="actions_file", default=None, help="Path to JSON file containing action array")
    p_act.add_argument("--continue-on-error", action="store_true", help="Continue remaining actions if one fails")

    # copilot
    p_cop = sub.add_parser("copilot", parents=[shared], help="Run XiaoAi Copilot with optional stand-in preset")
    p_cop.add_argument("goal", help="Natural-language goal for XiaoAi Copilot")
    p_cop.add_argument(
        "--preset",
        choices=sorted(STAND_IN_PRESETS.keys()),
        default=None,
        help="Built-in stand-in app preset",
    )
    p_cop.add_argument("--target-pkg", default=None)
    p_cop.add_argument("--target-name", default=None)
    p_cop.add_argument("--stand-in-pkg", default=None)
    p_cop.add_argument("--stand-in-name", default=None)
    p_cop.add_argument("--direct", action="store_true", help="Native direct mode without stand-in MITM")
    p_cop.add_argument("--prompt-template", default=None, help="Prompt template (e.g. '打开{app}，{goal}')")
    p_cop.add_argument("--user-id", type=int, default=None, help="Android user ID (0=main, 999=Xiaomi dual app)")
    p_cop.add_argument("--redirect-to", default=None)
    p_cop.add_argument("--block-escape", dest="block_escape", action="store_true", default=None)
    p_cop.add_argument("--no-block-escape", dest="block_escape", action="store_false")
    p_cop.add_argument("--launch-target-first", dest="launch_target_first", action="store_true", default=None)
    p_cop.add_argument("--no-launch-target-first", dest="launch_target_first", action="store_false")
    p_cop.add_argument("--timeout-ms", type=int, default=None)

    # status / stop / mitm
    sub.add_parser("status", parents=[shared], help="GET /xiaoai/status")
    sub.add_parser("stop", parents=[shared], help="POST /xiaoai/stop")

    p_mitm = sub.add_parser("mitm", parents=[shared], help="Configure or clear XiaoAi MITM")
    p_mitm.add_argument("--clear", action="store_true")
    p_mitm.add_argument("--target-pkg", default=None)
    p_mitm.add_argument("--target-name", default=None)
    p_mitm.add_argument("--stand-in-pkg", default=None)
    p_mitm.add_argument("--stand-in-name", default=None)
    p_mitm.add_argument("--redirect-to", default=None)
    p_mitm.add_argument("--max-wait", type=int, default=None)
    p_mitm.add_argument("--block-escape", dest="block_escape", action="store_true", default=None)
    p_mitm.add_argument("--no-block-escape", dest="block_escape", action="store_false")
    p_mitm.add_argument("--drop-launch", dest="drop_launch", action="store_true", default=None)
    p_mitm.add_argument("--no-drop-launch", dest="drop_launch", action="store_false")

    # session
    p_sess = sub.add_parser("session", parents=[shared], help="Manage AI operation session lifecycle (begin|status|state|end)")
    sess_sub = p_sess.add_subparsers(dest="session_cmd", metavar="<action>")

    p_sb = sess_sub.add_parser("begin", parents=[shared], help="POST /session/begin")
    p_sb.add_argument("status_text", nargs="?", default="AI 正在操作手机", help="Initial status text")
    p_sb.add_argument("--status", dest="status_opt", default=None, help="Initial status text (alternative to positional)")
    p_sb.add_argument("--ttl-ms", type=int, default=120000, help="Session TTL in ms (default: 120000)")
    p_sb.add_argument("--keep-awake", dest="keep_awake", action="store_true", default=True, help="Keep screen awake (default: true)")
    p_sb.add_argument("--no-keep-awake", dest="keep_awake", action="store_false", help="Do not keep screen awake")

    p_su = sess_sub.add_parser("status", parents=[shared], help="POST /session/status")
    p_su.add_argument("status_text", nargs="?", default=None, help="Updated status text")
    p_su.add_argument("--status", dest="status_opt", default=None, help="Updated status text (alternative to positional)")
    p_su.add_argument("--session-id", default=None, help="Optional session_id")
    p_su.add_argument("--extend-ttl-ms", type=int, default=None, help="Optional TTL extension in ms")

    p_sst = sess_sub.add_parser("state", parents=[shared], help="GET /session/state")
    p_sst.add_argument("--since-seq", type=int, default=None, help="Wait for change if seq matches since_seq")
    p_sst.add_argument("--wait-change-ms", type=int, default=0, help="Long-poll wait time in ms (default: 0)")

    p_se = sess_sub.add_parser("end", parents=[shared], help="POST /session/end")
    p_se.add_argument("--session-id", default=None, help="Optional session_id to end")
    p_se.add_argument("--reason", default="client_end", help="End reason (default: client_end)")

    # run-workflow
    p_wf = sub.add_parser("run-workflow", parents=[shared], help="Execute a declarative JSON workflow file")
    p_wf.add_argument("file", help="Path to workflow JSON file")
    p_wf.add_argument("--var", action="append", default=[], metavar="KEY=VALUE", help="Override workflow variable")
    p_wf.add_argument("--dry-run", action="store_true", help="Interpolate and validate without executing")
    p_wf.add_argument("--no-session", dest="use_session", action="store_false", default=True, help="Disable auto AI session")
    p_wf.add_argument("--no-keep-awake", dest="keep_awake", action="store_false", default=True, help="Disable keep-awake in session")

    # vlm
    p_vlm = sub.add_parser("vlm", parents=[shared], help="Run VLM GUI agent loop")
    p_vlm.add_argument("goal", help="Natural-language goal for VLM agent")
    p_vlm.add_argument("--max-steps", type=int, default=12)
    p_vlm.add_argument("--model", default=None)
    p_vlm.add_argument("--api-base", default=None)
    p_vlm.add_argument("--api-key", default=None)
    p_vlm.add_argument("--allow-copilot", action="store_true")
    p_vlm.add_argument("--preset", choices=sorted(STAND_IN_PRESETS.keys()), default=None)
    p_vlm.add_argument("--step-delay", type=float, default=0.8)
    p_vlm.add_argument("--trajectory-out", default=None)
    p_vlm.add_argument("--screenshots-dir", default=None)
    p_vlm.add_argument("--no-session", dest="use_session", action="store_false", default=True, help="Disable auto AI session")
    p_vlm.add_argument("--no-keep-awake", dest="keep_awake", action="store_false", default=True, help="Disable keep-awake in session")

    return root


def _parse_var_overrides(items: Sequence[str]) -> Dict[str, Any]:
    out: Dict[str, Any] = {}
    for raw in items:
        if "=" not in raw:
            raise InvalidArgsError(
                f"Invalid --var entry {raw!r}; expected KEY=VALUE"
            )
        k, v = raw.split("=", 1)
        k = k.strip()
        if not k:
            raise InvalidArgsError(f"Empty variable name in --var {raw!r}")
        # Parse JSON literals (numbers, booleans) if valid, else keep string
        try:
            parsed = json.loads(v)
            if isinstance(parsed, (int, float, bool)):
                out[k] = parsed
            else:
                out[k] = v
        except json.JSONDecodeError:
            out[k] = v
    return out


def _load_actions_input(actions_arg: Optional[str], actions_file: Optional[str]) -> List[Dict[str, Any]]:
    raw_text: Optional[str] = None
    if actions_file:
        p = Path(actions_file)
        if not p.is_file():
            raise InvalidArgsError(f"Actions file not found: {p}")
        raw_text = p.read_text(encoding="utf-8")
    elif actions_arg == "-":
        raw_text = sys.stdin.read()
    elif actions_arg:
        maybe_path = Path(actions_arg)
        if not actions_arg.lstrip().startswith("[") and maybe_path.is_file():
            raw_text = maybe_path.read_text(encoding="utf-8")
        else:
            raw_text = actions_arg
    else:
        raise InvalidArgsError(
            "act requires a JSON array string, a JSON file path, --file, or '-' for stdin"
        )

    try:
        parsed = json.loads(raw_text)
    except json.JSONDecodeError as exc:
        raise InvalidArgsError(f"Invalid actions JSON: {exc}") from exc
    if not isinstance(parsed, list):
        raise InvalidArgsError("Actions payload must be a JSON array")
    return parsed


def _make_client(args: argparse.Namespace) -> XaiBridge:
    return XaiBridge(
        base_url=args.url,
        token=args.token,
        timeout=args.timeout,
        adb=args.adb,
        adb_serial=args.serial,
        auth_header=args.auth_header,
    )


def _format_human(cmd: str, data: Any) -> str:
    if cmd == "doctor":
        status = "HEALTHY" if data.get("ok") else "ISSUES FOUND"
        lines = [f"XiaoAi Bridge Doctor: {status} ({data.get('base_url')})"]
        svc = data.get("service")
        if svc:
            lines.append(
                f"  Service: {svc.get('name')} v{svc.get('version')} pid={svc.get('pid')} port={svc.get('port')}"
            )
        scr = data.get("screen") or {}
        if scr.get("width") and scr.get("height"):
            lines.append(f"  Screen:  {scr['width']}x{scr['height']}")
        lines.append(f"  Token:   source={data.get('token_source')} auth={'ok' if data['checks']['auth'] else 'FAIL'}")
        hooks = data.get("hooks") or {}
        ok_hooks = sum(1 for h in EXPECTED_HOOKS if hooks.get(h))
        lines.append(f"  Hooks:   {ok_hooks}/{len(EXPECTED_HOOKS)} active")
        fg = data.get("foreground") or {}
        if fg.get("pkg"):
            lines.append(f"  FG:      {fg.get('pkg')} / {fg.get('activity')}")
        if data.get("issues"):
            lines.append("  Issues:")
            for issue in data["issues"]:
                lines.append(f"    - {issue}")
        if data.get("fixes"):
            lines.append("  Suggested fixes:")
            for fix in data["fixes"]:
                lines.append(f"    $ {fix}")
        return "\n".join(lines)

    if cmd == "schema":
        return json.dumps(data, ensure_ascii=False, indent=2)

    if cmd == "observe":
        parts = [
            f"fg={data.get('pkg')}/{data.get('activity')}",
            f"screen={data.get('screen_width')}x{data.get('screen_height')}",
            f"image={data.get('format')}({data.get('bytes_len')}B)",
        ]
        if data.get("screenshot_path"):
            parts.append(f"path={data['screenshot_path']}")
        if data.get("image_base64"):
            parts.append(f"base64_len={len(data['image_base64'])}")
        return " ".join(parts)

    if cmd == "copilot":
        fg = data.get("foreground")
        fg_str = fg.get("pkg") if isinstance(fg, dict) else fg
        blocked = data.get("blocked_actions")
        blocked_n = len(blocked) if isinstance(blocked, list) else (blocked or 0)
        return (
            f"status={data.get('status')} "
            f"elapsed={data.get('elapsed_ms')}ms "
            f"ui_agent={data.get('ui_agent_entered')} "
            f"phase={data.get('last_phase')} "
            f"spoof_up={data.get('upstream_spoof_count', 0)} "
            f"rewrite_down={data.get('downstream_rewrite_count', 0)} "
            f"redirects={data.get('redirect_count', 0)} "
            f"blocked_escape={blocked_n} "
            f"fg={fg_str}"
        )

    if cmd == "act":
        status = "OK" if data.get("ok") else "PARTIAL/FAILED"
        lines = [
            f"[{status}] executed={data.get('executed')}/{data.get('total')} "
            f"succeeded={data.get('succeeded')} failed={data.get('failed')}"
        ]
        for s in data.get("steps", []):
            mark = "ok" if s.get("ok") else "FAIL"
            extra = f" err={s['error']['message']}" if not s.get("ok") and s.get("error") else ""
            lines.append(f"  #{s['index']} {s['type']}: {mark} ({s['elapsed_ms']}ms){extra}")
        return "\n".join(lines)

    if cmd == "run-workflow":
        status = "DRY-RUN" if data.get("dry_run") else ("OK" if data.get("ok") else "FAILED")
        lines = [
            f"[{status}] workflow={data.get('name')} "
            f"steps={data.get('succeeded')}/{data.get('total_steps')} "
            f"failed={data.get('failed')} elapsed={data.get('elapsed_ms')}ms"
        ]
        for s in data.get("steps", []):
            mark = "skip" if s.get("dry_run") else ("ok" if s.get("ok") else "FAIL")
            extra = f" err={s['error']['message']}" if not s.get("ok") and s.get("error") else ""
            lines.append(f"  - {s['id']} ({s['type']}): {mark}{extra}")
        return "\n".join(lines)

    if cmd == "wait-fg":
        return f"matched={data.get('pkg')}/{data.get('activity')} attempts={data.get('attempts')} elapsed={data.get('elapsed_ms')}ms"

    if cmd == "session":
        sess = data.get("session") if isinstance(data, dict) else None
        if isinstance(sess, dict):
            return (
                f"session_id={sess.get('session_id')} "
                f"state={sess.get('state')} "
                f"seq={sess.get('seq')} "
                f"status={sess.get('status')!r} "
                f"keep_awake={sess.get('keep_awake')}"
            )

    if cmd in ("fg", "foreground"):
        return f"{data.get('pkg')} / {data.get('activity')} (tasks={len(data.get('tasks') or [])})"

    if isinstance(data, (dict, list)):
        return json.dumps(data, ensure_ascii=False, indent=2)
    return str(data)


def _dispatch(args: argparse.Namespace) -> Tuple[Any, int, Optional[str]]:
    cmd = args.cmd

    if cmd == "schema":
        return build_schema(args.schema_format), int(ExitCode.OK), None

    client = _make_client(args)

    if cmd == "doctor":
        report = client.doctor()
        if report["ok"]:
            return report, int(ExitCode.OK), None
        if not report["checks"]["connectivity"] or not report["checks"]["auth"]:
            hint = report["fixes"][0] if report["fixes"] else None
            return report, int(ExitCode.CONN_AUTH), hint
        hint = report["fixes"][0] if report["fixes"] else None
        return report, int(ExitCode.REMOTE_ERROR), hint

    if cmd == "health":
        return client.health(), int(ExitCode.OK), None

    if cmd in ("fg", "foreground"):
        return client.foreground(), int(ExitCode.OK), None

    if cmd == "dual-apps":
        return client.dual_apps(), int(ExitCode.OK), None

    if cmd == "screenshot":
        raw = client.screenshot(
            fmt=args.img_format,
            quality=args.quality,
            scale=args.scale,
            save_path=args.out,
        )
        res: Dict[str, Any] = {
            "ok": True,
            "format": args.img_format,
            "bytes_len": len(raw),
        }
        if args.out:
            res["path"] = str(args.out)
        if args.as_base64 or not args.out:
            res["image_base64"] = base64.b64encode(raw).decode("ascii")
        return res, int(ExitCode.OK), None

    if cmd == "observe":
        res = client.observe(
            fmt=args.img_format,
            quality=args.quality,
            scale=args.scale,
            save_path=args.out,
            as_base64=args.as_base64,
            include_tasks=args.tasks,
        )
        return res, int(ExitCode.OK), None

    if cmd == "tap":
        return (
            client.tap(args.x, args.y, nx=args.nx, ny=args.ny, duration_ms=args.duration_ms),
            int(ExitCode.OK),
            None,
        )

    if cmd == "swipe":
        return (
            client.swipe(
                args.x1,
                args.y1,
                args.x2,
                args.y2,
                nx1=args.nx1,
                ny1=args.ny1,
                nx2=args.nx2,
                ny2=args.ny2,
                duration_ms=args.duration_ms,
                steps=args.steps,
            ),
            int(ExitCode.OK),
            None,
        )

    if cmd == "key":
        return client.key(args.keycode, meta=args.meta), int(ExitCode.OK), None

    if cmd == "type":
        return client.type_text(args.text, enter=args.enter), int(ExitCode.OK), None

    if cmd == "launch":
        return (
            client.launch(
                args.pkg,
                activity=args.activity,
                uri=args.uri,
                clear_task=args.clear_task,
                user_id=args.user_id,
            ),
            int(ExitCode.OK),
            None,
        )

    if cmd == "wait-fg":
        return (
            client.wait_foreground(
                args.pkg,
                timeout=args.wait_timeout,
                interval=args.interval,
                activity_contains=args.activity,
            ),
            int(ExitCode.OK),
            None,
        )

    if cmd == "act":
        actions = _load_actions_input(args.actions, args.actions_file)
        res = client.act(actions, continue_on_error=args.continue_on_error)
        if res["ok"]:
            return res, int(ExitCode.OK), None
        first_fail = next((s for s in res["steps"] if not s["ok"]), None)
        code = int(first_fail["error"]["code"]) if first_fail and first_fail.get("error") else int(ExitCode.REMOTE_ERROR)
        hint = first_fail.get("hint") if first_fail else None
        return res, code, hint

    if cmd == "copilot":
        res = client.xiaoai_run(
            args.goal,
            target_pkg=args.target_pkg,
            target_name=args.target_name,
            stand_in_pkg=args.stand_in_pkg,
            stand_in_name=args.stand_in_name,
            preset=args.preset,
            direct=args.direct,
            prompt_template=args.prompt_template,
            user_id=args.user_id,
            redirect_to=args.redirect_to,
            block_escape=args.block_escape,
            launch_target_first=args.launch_target_first,
            timeout_ms=args.timeout_ms,
        )
        return res, int(ExitCode.OK), None

    if cmd == "status":
        return client.xiaoai_status(), int(ExitCode.OK), None

    if cmd == "stop":
        return client.xiaoai_stop(), int(ExitCode.OK), None

    if cmd == "mitm":
        return (
            client.xiaoai_mitm(
                clear=args.clear,
                target_pkg=args.target_pkg,
                target_name=args.target_name,
                stand_in_pkg=args.stand_in_pkg,
                stand_in_name=args.stand_in_name,
                redirect_to=args.redirect_to,
                max_wait=args.max_wait,
                block_escape=args.block_escape,
                drop_launch=args.drop_launch,
            ),
            int(ExitCode.OK),
            None,
        )

    if cmd == "session":
        scmd = getattr(args, "session_cmd", None)
        if scmd == "begin":
            status_val = args.status_opt if args.status_opt is not None else args.status_text
            return (
                client.begin_session(status=status_val, ttl_ms=args.ttl_ms, keep_awake=args.keep_awake),
                int(ExitCode.OK),
                None,
            )
        if scmd == "status":
            status_val = args.status_opt if args.status_opt is not None else args.status_text
            if status_val is None:
                raise InvalidArgsError("session status requires a status text argument or --status")
            return (
                client.set_status(status_val, session_id=args.session_id, extend_ttl_ms=args.extend_ttl_ms),
                int(ExitCode.OK),
                None,
            )
        if scmd == "state":
            return (
                client.session_state(since_seq=args.since_seq, wait_change_ms=args.wait_change_ms),
                int(ExitCode.OK),
                None,
            )
        if scmd == "end":
            return (
                client.end_session(session_id=args.session_id, reason=args.reason),
                int(ExitCode.OK),
                None,
            )
        raise InvalidArgsError(
            "session requires a subcommand: begin, status, state, or end",
            hint="Run `xaibridge session --help` for usage.",
        )

    if cmd == "run-workflow":
        var_map = _parse_var_overrides(args.var)
        res = run_workflow(
            client,
            args.file,
            variables=var_map,
            dry_run=args.dry_run,
            use_session=args.use_session,
            keep_awake=args.keep_awake,
        )
        if res["ok"]:
            return res, int(ExitCode.OK), None
        if res.get("error_code") in SESSION_INTERRUPTED_CODES:
            return res, int(ExitCode.SESSION_INTERRUPTED), None
        first_fail = next((s for s in res["steps"] if not s["ok"]), None)
        code = int(first_fail["error"]["code"]) if first_fail and first_fail.get("error") else int(ExitCode.REMOTE_ERROR)
        hint = first_fail.get("hint") if first_fail else None
        return res, code, hint

    if cmd == "vlm":
        agent = VLMAgent(
            client,
            api_base=args.api_base,
            api_key=args.api_key,
            model=args.model,
            max_steps=args.max_steps,
            allow_copilot=args.allow_copilot,
            copilot_preset=args.preset,
            step_delay=args.step_delay,
        )
        res = agent.run(
            args.goal,
            save_trajectory=args.trajectory_out,
            screenshots_dir=args.screenshots_dir,
            use_session=args.use_session,
            keep_awake=args.keep_awake,
        )
        if res["ok"]:
            code = int(ExitCode.OK)
        elif res.get("error_code") in SESSION_INTERRUPTED_CODES:
            code = int(ExitCode.SESSION_INTERRUPTED)
        else:
            code = int(ExitCode.REMOTE_ERROR)
        return res, code, None

    raise InvalidArgsError(f"Unknown command: {cmd!r}")


def main(argv: Optional[List[str]] = None) -> int:
    raw_argv = list(sys.argv[1:] if argv is None else argv)
    wants_json = "--json" in raw_argv
    parser = _build_parser()
    t0 = time.monotonic()

    try:
        args = parser.parse_args(raw_argv)
        if not args.cmd:
            if wants_json:
                raise InvalidArgsError("No command specified", hint="Run `xaibridge --help` or `xaibridge schema`.")
            parser.print_help()
            return int(ExitCode.OK)

        wants_json = bool(args.json_output)
        data, exit_code, hint = _dispatch(args)
        elapsed_ms = int((time.monotonic() - t0) * 1000)

        if wants_json:
            ok = exit_code == int(ExitCode.OK)
            err_obj = None
            if not ok:
                err_msg = "Command completed with errors"
                if isinstance(data, dict) and data.get("issues"):
                    err_msg = "; ".join(str(x) for x in data["issues"])
                err_obj = {"code": exit_code, "type": "CommandFailed", "message": err_msg}
            envelope = {
                "ok": ok,
                "cmd": args.cmd,
                "elapsed_ms": elapsed_ms,
                "data": data,
                "error": err_obj,
                "hint": hint,
            }
            print(json.dumps(envelope, ensure_ascii=False))
        elif not args.quiet:
            print(_format_human(args.cmd, data))

        return exit_code

    except SystemExit as exc:
        return int(exc.code) if isinstance(exc.code, int) else 0
    except XaiBridgeError as exc:
        elapsed_ms = int((time.monotonic() - t0) * 1000)
        cmd_name = next((a for a in raw_argv if not a.startswith("-")), "")
        if wants_json:
            envelope = {
                "ok": False,
                "cmd": cmd_name,
                "elapsed_ms": elapsed_ms,
                "data": None,
                "error": exc.to_dict(),
                "hint": exc.hint,
            }
            print(json.dumps(envelope, ensure_ascii=False))
        else:
            print(f"Error ({exc.code}): {exc.message}", file=sys.stderr)
            if exc.hint:
                print(f"Hint: {exc.hint}", file=sys.stderr)
        return int(exc.code)


if __name__ == "__main__":
    sys.exit(main())
