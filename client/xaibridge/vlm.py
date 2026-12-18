"""Zero-dependency Vision-Language Model (VLM) GUI agent for XiaoAi Bridge."""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Tuple

from .sdk import (
    DEFAULT_BASE_URL,
    SESSION_INTERRUPTED_CODES,
    ExitCode,
    InvalidArgsError,
    RemoteExecutionError,
    SessionInterruptedError,
    XaiBridge,
    XaiBridgeError,
    parse_keycode,
)


def _is_session_unsupported_error(exc: XaiBridgeError) -> bool:
    return isinstance(exc, RemoteExecutionError) and exc.details.get("http_status") == 404


def _format_step_status(step_idx: int, limit: int, action: Mapping[str, Any], thought: str) -> str:
    atype = str(action.get("type") or "act")
    detail = ""
    if atype == "launch":
        detail = str(action.get("pkg") or action.get("uri") or "")
    elif atype == "type":
        detail = str(action.get("text") or "")[:16]
    elif atype == "key":
        detail = str(action.get("keycode") or "")
    elif atype == "copilot":
        detail = str(action.get("goal") or "")[:20]
    elif thought:
        detail = thought.strip()[:24]
    suffix = f" {detail}" if detail else ""
    return f"步骤 {step_idx}/{limit}: {atype}{suffix}"[:60]

DEFAULT_SYSTEM_PROMPT = """You are an Android GUI automation agent controlling a Xiaomi phone via XiaoAi Bridge.
At each step you receive the current screenshot, foreground package/activity, screen size, and recent step history.
Respond with ONLY a single JSON object (no extra prose) matching:
{
  "thought": "brief reasoning",
  "action": {
    "type": "tap|swipe|type|key|launch|wait|copilot|done|fail",
    ...parameters...
  }
}

Action parameter schemas:
- tap: {"type": "tap", "nx": 0.5, "ny": 0.5} (preferred normalized [0,1]) or {"type": "tap", "x": 540, "y": 1200}
- swipe: {"type": "swipe", "nx1": 0.5, "ny1": 0.8, "nx2": 0.5, "ny2": 0.2, "duration_ms": 300}
- type: {"type": "type", "text": "hello", "enter": true}
- key: {"type": "key", "keycode": "back"} (home|back|enter|recent|esc|del or integer)
- launch: {"type": "launch", "pkg": "com.example.app"} (or "uri")
- wait: {"type": "wait", "seconds": 2.0}
- copilot (only when enabled): {"type": "copilot", "goal": "subtask description", "preset": "qunar"}
- done: {"type": "done", "reason": "goal achieved"}
- fail: {"type": "fail", "reason": "why goal cannot be completed"}
"""

_JSON_BLOCK_RE = re.compile(r"```(?:json)?\s*(\{.*?\})\s*```", re.DOTALL)


def extract_json_object(text: str) -> Dict[str, Any]:
    """Extract a JSON object from raw model output or fenced markdown."""
    cleaned = text.strip()
    if not cleaned:
        raise InvalidArgsError("VLM returned empty response")
    m = _JSON_BLOCK_RE.search(cleaned)
    if m:
        cleaned = m.group(1).strip()
    else:
        start = cleaned.find("{")
        end = cleaned.rfind("}")
        if start != -1 and end > start:
            cleaned = cleaned[start : end + 1]
    try:
        obj = json.loads(cleaned)
    except json.JSONDecodeError as exc:
        raise InvalidArgsError(f"VLM output is not valid JSON: {exc}") from exc
    if not isinstance(obj, dict):
        raise InvalidArgsError("VLM output JSON must be an object")
    return obj


def _is_num(val: Any) -> bool:
    return isinstance(val, (int, float)) and not isinstance(val, bool)


def validate_action(
    action: Any,
    *,
    allow_copilot: bool = False,
) -> Tuple[bool, Optional[str], Dict[str, Any]]:
    """Validate and normalize a VLM-proposed action dict."""
    if not isinstance(action, Mapping):
        return False, "action must be a JSON object", {}
    atype = str(action.get("type") or "").strip().lower()
    if not atype:
        return False, "action.type is required", {}

    norm: Dict[str, Any] = {"type": atype}

    if atype == "tap":
        if "nx" in action or "ny" in action:
            nx, ny = action.get("nx"), action.get("ny")
            if not (_is_num(nx) and _is_num(ny)):
                return False, "tap requires numeric nx and ny", {}
            if not (0.0 <= float(nx) <= 1.0 and 0.0 <= float(ny) <= 1.0):
                return False, "tap nx/ny must be within [0.0, 1.0]", {}
            norm["nx"] = float(nx)
            norm["ny"] = float(ny)
        elif "x" in action or "y" in action:
            x, y = action.get("x"), action.get("y")
            if not (_is_num(x) and _is_num(y)):
                return False, "tap requires numeric x and y", {}
            if float(x) < 0 or float(y) < 0:
                return False, "tap x/y must be >= 0", {}
            norm["x"] = int(round(float(x)))
            norm["y"] = int(round(float(y)))
        else:
            return False, "tap requires (nx, ny) or (x, y)", {}
        if action.get("duration_ms") is not None:
            if not _is_num(action["duration_ms"]) or float(action["duration_ms"]) < 0:
                return False, "tap duration_ms must be >= 0", {}
            norm["duration_ms"] = int(action["duration_ms"])
        return True, None, norm

    if atype == "swipe":
        if any(k in action for k in ("nx1", "ny1", "nx2", "ny2")):
            vals = [action.get(k) for k in ("nx1", "ny1", "nx2", "ny2")]
            if not all(_is_num(v) for v in vals):
                return False, "swipe requires numeric nx1, ny1, nx2, ny2", {}
            if not all(0.0 <= float(v) <= 1.0 for v in vals):
                return False, "swipe normalized coordinates must be in [0.0, 1.0]", {}
            norm.update(
                {
                    "nx1": float(vals[0]),
                    "ny1": float(vals[1]),
                    "nx2": float(vals[2]),
                    "ny2": float(vals[3]),
                }
            )
        elif any(k in action for k in ("x1", "y1", "x2", "y2")):
            vals = [action.get(k) for k in ("x1", "y1", "x2", "y2")]
            if not all(_is_num(v) for v in vals):
                return False, "swipe requires numeric x1, y1, x2, y2", {}
            norm.update(
                {
                    "x1": int(round(float(vals[0]))),
                    "y1": int(round(float(vals[1]))),
                    "x2": int(round(float(vals[2]))),
                    "y2": int(round(float(vals[3]))),
                }
            )
        else:
            return False, "swipe requires (nx1..ny2) or (x1..y2)", {}
        if action.get("duration_ms") is not None:
            if not _is_num(action["duration_ms"]) or float(action["duration_ms"]) <= 0:
                return False, "swipe duration_ms must be > 0", {}
            norm["duration_ms"] = int(action["duration_ms"])
        if action.get("steps") is not None:
            if not _is_num(action["steps"]) or int(action["steps"]) <= 0:
                return False, "swipe steps must be > 0", {}
            norm["steps"] = int(action["steps"])
        return True, None, norm

    if atype == "type":
        if "text" not in action or not isinstance(action["text"], str):
            return False, "type requires string 'text'", {}
        norm["text"] = action["text"]
        norm["enter"] = bool(action.get("enter", False))
        return True, None, norm

    if atype == "key":
        if "keycode" not in action and "key" not in action:
            return False, "key requires 'keycode'", {}
        try:
            norm["keycode"] = parse_keycode(action.get("keycode", action.get("key")))
        except XaiBridgeError as exc:
            return False, exc.message, {}
        if action.get("meta") is not None:
            norm["meta"] = int(action["meta"])
        return True, None, norm

    if atype == "launch":
        pkg = action.get("pkg")
        uri = action.get("uri")
        if not pkg and not uri:
            return False, "launch requires 'pkg' or 'uri'", {}
        if pkg:
            norm["pkg"] = str(pkg)
        if action.get("activity"):
            norm["activity"] = str(action["activity"])
        if uri:
            norm["uri"] = str(uri)
        if "clear_task" in action:
            norm["clear_task"] = bool(action["clear_task"])
        return True, None, norm

    if atype in ("wait", "sleep"):
        secs = action.get("seconds", 1.0)
        if not _is_num(secs) or float(secs) < 0 or float(secs) > 60:
            return False, "wait seconds must be in [0, 60]", {}
        norm["type"] = "wait"
        norm["seconds"] = float(secs)
        return True, None, norm

    if atype == "copilot":
        if not allow_copilot:
            return False, "copilot sub-action is disabled (pass allow_copilot=True)", {}
        goal = str(action.get("goal") or "").strip()
        if not goal:
            return False, "copilot requires non-empty 'goal'", {}
        norm["goal"] = goal
        for opt in (
            "preset",
            "target_pkg",
            "target_name",
            "stand_in_pkg",
            "stand_in_name",
            "redirect_to",
            "block_escape",
            "launch_target_first",
            "timeout_ms",
        ):
            if action.get(opt) is not None:
                norm[opt] = action[opt]
        return True, None, norm

    if atype in ("done", "fail"):
        norm["reason"] = str(action.get("reason") or "")
        return True, None, norm

    return False, f"unsupported action type {atype!r}", {}


ModelCallable = Callable[[str, str, Dict[str, Any]], Any]


class VLMAgent:
    """Vision-Language Model agent loop built on XiaoAi Bridge."""

    def __init__(
        self,
        client: XaiBridge,
        *,
        api_base: Optional[str] = None,
        api_key: Optional[str] = None,
        model: Optional[str] = None,
        max_steps: int = 12,
        allow_copilot: bool = False,
        copilot_preset: Optional[str] = None,
        step_delay: float = 0.8,
        screenshot_scale: float = 0.5,
        screenshot_quality: int = 75,
        vlm_timeout: float = 60.0,
        system_prompt: str = DEFAULT_SYSTEM_PROMPT,
        model_fn: Optional[ModelCallable] = None,
    ) -> None:
        self.client = client
        self.api_base = (
            api_base
            or os.environ.get("VLM_API_BASE")
            or os.environ.get("OPENAI_BASE_URL")
            or "https://api.openai.com/v1"
        ).rstrip("/")
        self.api_key = (
            api_key
            or os.environ.get("VLM_API_KEY")
            or os.environ.get("OPENAI_API_KEY")
            or ""
        )
        self.model = model or os.environ.get("VLM_MODEL") or "gpt-4o-mini"
        self.max_steps = int(max_steps)
        if self.max_steps <= 0:
            raise InvalidArgsError("max_steps must be > 0")
        self.allow_copilot = bool(allow_copilot)
        self.copilot_preset = copilot_preset
        self.step_delay = float(step_delay)
        self.screenshot_scale = float(screenshot_scale)
        self.screenshot_quality = int(screenshot_quality)
        self.vlm_timeout = float(vlm_timeout)
        self.system_prompt = system_prompt
        self.model_fn = model_fn

    def _call_openai_compat(
        self,
        user_prompt: str,
        image_b64: str,
        mime_type: str = "image/jpeg",
    ) -> str:
        if not self.api_key:
            raise InvalidArgsError(
                "No VLM API key configured",
                hint="Set VLM_API_KEY or OPENAI_API_KEY, or pass --api-key.",
            )
        url = f"{self.api_base}/chat/completions"
        payload = {
            "model": self.model,
            "temperature": 0.1,
            "messages": [
                {"role": "system", "content": self.system_prompt},
                {
                    "role": "user",
                    "content": [
                        {"type": "text", "text": user_prompt},
                        {
                            "type": "image_url",
                            "image_url": {"url": f"data:{mime_type};base64,{image_b64}"},
                        },
                    ],
                },
            ],
        }
        req = urllib.request.Request(
            url,
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {self.api_key}",
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=self.vlm_timeout) as resp:
                body = json.loads(resp.read().decode("utf-8", errors="replace"))
        except urllib.error.HTTPError as exc:
            err_body = exc.read().decode("utf-8", errors="replace")[:300]
            raise RemoteExecutionError(
                f"VLM API HTTP {exc.code}: {err_body}",
                hint="Check VLM_API_BASE, VLM_API_KEY, and VLM_MODEL.",
            ) from exc
        except urllib.error.URLError as exc:
            raise RemoteExecutionError(f"VLM API network error: {exc.reason}") from exc

        try:
            content = body["choices"][0]["message"]["content"]
            if isinstance(content, list):
                return "".join(
                    part.get("text", "") for part in content if isinstance(part, dict)
                )
            return str(content)
        except (KeyError, IndexError, TypeError) as exc:
            raise RemoteExecutionError(f"Unexpected VLM API response format: {body}") from exc

    def _query_model(
        self,
        goal: str,
        step_idx: int,
        obs: Dict[str, Any],
        history: List[Dict[str, Any]],
    ) -> Dict[str, Any]:
        recent = [
            {
                "step": h["step"],
                "action": h.get("action"),
                "ok": h.get("ok"),
                "error": h.get("error"),
            }
            for h in history[-5:]
        ]
        user_prompt = (
            f"Goal: {goal}\n"
            f"Step: {step_idx}/{self.max_steps}\n"
            f"Foreground: pkg={obs.get('pkg')} activity={obs.get('activity')}\n"
            f"Screen: {obs.get('screen_width')}x{obs.get('screen_height')}\n"
            f"Copilot enabled: {self.allow_copilot}\n"
            f"Recent history: {json.dumps(recent, ensure_ascii=False)}"
        )
        image_b64 = obs.get("image_base64", "")
        if self.model_fn is not None:
            raw = self.model_fn(user_prompt, image_b64, {"goal": goal, "step": step_idx, "obs": obs, "history": history})
            if isinstance(raw, dict):
                return raw
            return extract_json_object(str(raw))
        raw_text = self._call_openai_compat(
            user_prompt,
            image_b64,
            obs.get("mime_type", "image/jpeg"),
        )
        return extract_json_object(raw_text)

    def _dispatch_action(self, action: Dict[str, Any]) -> Dict[str, Any]:
        atype = action["type"]
        if atype == "copilot":
            kwargs = {k: v for k, v in action.items() if k not in ("type", "goal")}
            if self.copilot_preset and not kwargs.get("preset") and not kwargs.get("stand_in_pkg"):
                kwargs["preset"] = self.copilot_preset
            return self.client.xiaoai_run(action["goal"], **kwargs)
        return self.client.execute_atomic_action(action)

    def run(
        self,
        goal: str,
        *,
        max_steps: Optional[int] = None,
        save_trajectory: Optional[str] = None,
        screenshots_dir: Optional[str] = None,
        use_session: bool = True,
        keep_awake: bool = True,
        session_ttl_ms: int = 120000,
    ) -> Dict[str, Any]:
        """Execute the observe -> think -> validate -> act loop up to `max_steps`."""
        if not goal or not str(goal).strip():
            raise InvalidArgsError("goal must be a non-empty string")
        limit = self.max_steps if max_steps is None else int(max_steps)
        if limit <= 0:
            raise InvalidArgsError("max_steps must be > 0")

        start_all = time.monotonic()
        trajectory: List[Dict[str, Any]] = []
        status = "max_steps_reached"
        reason = f"Reached step limit ({limit}) without completion"
        interrupted_err: Optional[SessionInterruptedError] = None
        session_active = False
        session_id: Optional[str] = None

        shot_dir = Path(screenshots_dir) if screenshots_dir else None
        if shot_dir is not None:
            shot_dir.mkdir(parents=True, exist_ok=True)

        if use_session:
            try:
                sess_resp = self.client.begin_session(
                    status=f"AI: {goal[:40]}",
                    ttl_ms=session_ttl_ms,
                    keep_awake=keep_awake,
                )
                session_active = True
                sess_obj = sess_resp.get("session") if isinstance(sess_resp, Mapping) else None
                if isinstance(sess_obj, Mapping) and sess_obj.get("session_id"):
                    session_id = str(sess_obj["session_id"])
            except XaiBridgeError as exc:
                if not _is_session_unsupported_error(exc):
                    raise

        try:
            for step_idx in range(1, limit + 1):
                t0 = time.monotonic()
                save_path = str(shot_dir / f"step_{step_idx:02d}.jpg") if shot_dir else None
                try:
                    obs = self.client.observe(
                        fmt="jpeg",
                        quality=self.screenshot_quality,
                        scale=self.screenshot_scale,
                        save_path=save_path,
                        as_base64=True,
                    )
                except SessionInterruptedError as exc:
                    interrupted_err = exc
                    trajectory.append({
                        "step": step_idx,
                        "observation": None,
                        "thought": "",
                        "action": None,
                        "valid": False,
                        "ok": False,
                        "result": None,
                        "error": exc.message,
                        "elapsed_ms": int((time.monotonic() - t0) * 1000),
                    })
                    status = exc.state
                    reason = exc.message
                    break

                obs_summary = {
                    "pkg": obs.get("pkg"),
                    "activity": obs.get("activity"),
                    "screen_width": obs.get("screen_width"),
                    "screen_height": obs.get("screen_height"),
                    "bytes_len": obs.get("bytes_len"),
                }
                if save_path:
                    obs_summary["screenshot_path"] = save_path

                record: Dict[str, Any] = {
                    "step": step_idx,
                    "observation": obs_summary,
                    "thought": "",
                    "action": None,
                    "valid": False,
                    "ok": False,
                    "result": None,
                    "error": None,
                }

                try:
                    proposal = self._query_model(goal, step_idx, obs, trajectory)
                except XaiBridgeError as exc:
                    record["error"] = exc.message
                    record["elapsed_ms"] = int((time.monotonic() - t0) * 1000)
                    trajectory.append(record)
                    status = "error"
                    reason = exc.message
                    break

                record["thought"] = str(proposal.get("thought") or "")
                raw_action = proposal.get("action")
                valid, val_err, norm_action = validate_action(
                    raw_action,
                    allow_copilot=self.allow_copilot,
                )
                record["action"] = norm_action if valid else raw_action
                record["valid"] = valid

                if not valid:
                    record["error"] = f"Action validation failed: {val_err}"
                    record["elapsed_ms"] = int((time.monotonic() - t0) * 1000)
                    trajectory.append(record)
                    continue

                atype = norm_action["type"]
                if atype == "done":
                    record["ok"] = True
                    record["result"] = {"done": True, "reason": norm_action.get("reason", "")}
                    record["elapsed_ms"] = int((time.monotonic() - t0) * 1000)
                    trajectory.append(record)
                    status = "done"
                    reason = norm_action.get("reason", "completed")
                    break

                if atype == "fail":
                    record["ok"] = False
                    record["error"] = norm_action.get("reason", "agent reported failure")
                    record["elapsed_ms"] = int((time.monotonic() - t0) * 1000)
                    trajectory.append(record)
                    status = "failed"
                    reason = norm_action.get("reason", "agent reported failure")
                    break

                if session_active:
                    try:
                        self.client.set_status(
                            _format_step_status(step_idx, limit, norm_action, record["thought"]),
                            session_id=session_id,
                        )
                    except SessionInterruptedError as exc:
                        interrupted_err = exc
                        record["ok"] = False
                        record["error"] = exc.message
                        record["elapsed_ms"] = int((time.monotonic() - t0) * 1000)
                        trajectory.append(record)
                        status = exc.state
                        reason = exc.message
                        break
                    except XaiBridgeError as exc:
                        if _is_session_unsupported_error(exc):
                            session_active = False
                        else:
                            raise

                try:
                    res = self._dispatch_action(norm_action)
                    record["ok"] = True
                    record["result"] = res
                except SessionInterruptedError as exc:
                    interrupted_err = exc
                    record["ok"] = False
                    record["error"] = exc.message
                    record["elapsed_ms"] = int((time.monotonic() - t0) * 1000)
                    trajectory.append(record)
                    status = exc.state
                    reason = exc.message
                    break
                except XaiBridgeError as exc:
                    record["ok"] = False
                    record["error"] = exc.message

                record["elapsed_ms"] = int((time.monotonic() - t0) * 1000)
                trajectory.append(record)

                if self.step_delay > 0 and step_idx < limit and atype != "wait":
                    time.sleep(self.step_delay)
        finally:
            if session_active:
                end_reason = interrupted_err.state if interrupted_err is not None else f"vlm_{status}"
                try:
                    self.client.end_session(session_id=session_id, reason=end_reason)
                except Exception:
                    pass

        summary: Dict[str, Any] = {
            "ok": status == "done",
            "status": status,
            "goal": goal,
            "reason": reason,
            "steps_executed": len(trajectory),
            "max_steps": limit,
            "elapsed_ms": int((time.monotonic() - start_all) * 1000),
            "trajectory": trajectory,
        }
        if interrupted_err is not None:
            summary["error_code"] = interrupted_err.error_code
            summary["session"] = interrupted_err.session
        if save_trajectory:
            out_file = Path(save_trajectory)
            out_file.parent.mkdir(parents=True, exist_ok=True)
            out_file.write_text(
                json.dumps(summary, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
            summary["trajectory_path"] = str(out_file)

        return summary


def main(argv: Optional[List[str]] = None) -> int:
    """Standalone CLI entrypoint for `vlm_agent.py` / `xaibridge-vlm`."""
    parser = argparse.ArgumentParser(
        prog="xaibridge-vlm",
        description="Vision-Language Model GUI agent for XiaoAi Bridge",
    )
    parser.add_argument("goal", help="Natural-language task goal for the VLM agent")
    parser.add_argument("--url", default=None, help=f"Bridge URL (default: {DEFAULT_BASE_URL})")
    parser.add_argument("--token", default=None, help="Bearer token")
    parser.add_argument("--adb", action="store_true", help="Auto adb forward & pull token")
    parser.add_argument("--serial", default=None, help="ADB device serial")
    parser.add_argument("--max-steps", type=int, default=12, help="Maximum VLM steps (default: 12)")
    parser.add_argument("--model", default=None, help="VLM model name (or VLM_MODEL)")
    parser.add_argument("--api-base", default=None, help="OpenAI-compatible API base URL")
    parser.add_argument("--api-key", default=None, help="VLM API key (or VLM_API_KEY / OPENAI_API_KEY)")
    parser.add_argument("--allow-copilot", action="store_true", help="Allow VLM to invoke XiaoAi Copilot")
    parser.add_argument("--preset", default=None, help="Default stand-in preset for copilot sub-actions")
    parser.add_argument("--step-delay", type=float, default=0.8, help="Delay between steps in seconds")
    parser.add_argument("--trajectory-out", default=None, help="Write structured trajectory JSON to path")
    parser.add_argument("--screenshots-dir", default=None, help="Directory to save per-step screenshots")
    parser.add_argument("--json", dest="json_output", action="store_true", help="Output JSON envelope")
    args = parser.parse_args(argv)

    t0 = time.monotonic()
    try:
        client = XaiBridge(
            base_url=args.url,
            token=args.token,
            adb=args.adb,
            adb_serial=args.serial,
        )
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
        result = agent.run(
            args.goal,
            save_trajectory=args.trajectory_out,
            screenshots_dir=args.screenshots_dir,
        )
        elapsed_ms = int((time.monotonic() - t0) * 1000)
        if args.json_output:
            print(
                json.dumps(
                    {
                        "ok": result["ok"],
                        "cmd": "vlm",
                        "elapsed_ms": elapsed_ms,
                        "data": result,
                        "error": None if result["ok"] else {"code": int(ExitCode.REMOTE_ERROR), "message": result["reason"]},
                        "hint": None,
                    },
                    ensure_ascii=False,
                )
            )
        else:
            status_tag = "OK" if result["ok"] else "FAILED"
            print(f"[{status_tag}] status={result['status']} steps={result['steps_executed']}/{result['max_steps']} elapsed={elapsed_ms}ms")
            print(f"Reason: {result['reason']}")
            for item in result["trajectory"]:
                act = item.get("action") or {}
                atype = act.get("type") if isinstance(act, dict) else act
                mark = "ok" if item["ok"] else "err"
                print(f"  step {item['step']}: [{mark}] {atype} ({item.get('elapsed_ms', 0)}ms) - {item.get('thought', '')}")
        if result["ok"]:
            return int(ExitCode.OK)
        if result.get("error_code") in SESSION_INTERRUPTED_CODES:
            return int(ExitCode.SESSION_INTERRUPTED)
        return int(ExitCode.REMOTE_ERROR)
    except XaiBridgeError as exc:
        elapsed_ms = int((time.monotonic() - t0) * 1000)
        if args.json_output:
            print(
                json.dumps(
                    {
                        "ok": False,
                        "cmd": "vlm",
                        "elapsed_ms": elapsed_ms,
                        "data": None,
                        "error": exc.to_dict(),
                        "hint": exc.hint,
                    },
                    ensure_ascii=False,
                )
            )
        else:
            print(f"Error ({exc.code}): {exc.message}", file=sys.stderr)
            if exc.hint:
                print(f"Hint: {exc.hint}", file=sys.stderr)
        return int(exc.code)


if __name__ == "__main__":
    sys.exit(main())
