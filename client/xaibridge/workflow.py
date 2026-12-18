"""Declarative JSON workflow engine for XiaoAi Bridge."""

from __future__ import annotations

import json
import os
import re
import time
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Tuple, Union

from .sdk import (
    SESSION_INTERRUPTED_CODES,
    InvalidArgsError,
    RemoteExecutionError,
    SessionInterruptedError,
    XaiBridge,
    XaiBridgeError,
)


def _is_session_unsupported_error(exc: XaiBridgeError) -> bool:
    return isinstance(exc, RemoteExecutionError) and exc.details.get("http_status") == 404
from .vlm import VLMAgent

_SINGLE_VAR_RE = re.compile(r"^(?:\$\{([a-zA-Z0-9_.-]+)\}|\{\{([a-zA-Z0-9_.-]+)\}\})$")
_INLINE_VAR_RE = re.compile(r"(?:\$\{([a-zA-Z0-9_.-]+)\}|\{\{([a-zA-Z0-9_.-]+)\}\})")

SUPPORTED_STEP_TYPES = (
    "launch",
    "wait",
    "sleep",
    "tap",
    "swipe",
    "key",
    "type",
    "wait_fg",
    "wait_foreground",
    "observe",
    "copilot",
    "xiaoai",
    "vlm",
    "mitm",
    "stop",
)


def _lookup_path(context: Mapping[str, Any], path: str) -> Tuple[bool, Any]:
    """Resolve dotted lookup like `pkg`, `env.HOME`, or `steps.open_app.pkg`."""
    parts = path.split(".")
    cur: Any = context
    for part in parts:
        if isinstance(cur, Mapping) and part in cur:
            cur = cur[part]
        else:
            return False, None
    return True, cur


def interpolate(value: Any, context: Mapping[str, Any]) -> Any:
    """Recursively interpolate `${var}` / `{{var}}` expressions in dicts/lists/strings."""
    if isinstance(value, str):
        m = _SINGLE_VAR_RE.match(value)
        if m:
            expr = m.group(1) or m.group(2)
            found, resolved = _lookup_path(context, expr)
            if found:
                return resolved
            return value

        def _repl(match: re.Match) -> str:
            expr = match.group(1) or match.group(2)
            found, resolved = _lookup_path(context, expr)
            if not found:
                return match.group(0)
            return str(resolved)

        return _INLINE_VAR_RE.sub(_repl, value)

    if isinstance(value, list):
        return [interpolate(item, context) for item in value]
    if isinstance(value, dict):
        return {k: interpolate(v, context) for k, v in value.items()}
    return value


def load_workflow(source: Union[str, Path, Mapping[str, Any]]) -> Dict[str, Any]:
    """Load and validate a workflow definition from a JSON file path or dict."""
    if isinstance(source, Mapping):
        data = dict(source)
    else:
        path = Path(source)
        if not path.is_file():
            raise InvalidArgsError(
                f"Workflow file not found: {path}",
                hint="Check the workflow JSON path.",
            )
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            raise InvalidArgsError(f"Invalid workflow JSON in {path}: {exc}") from exc

    if not isinstance(data, dict):
        raise InvalidArgsError("Workflow definition must be a JSON object")
    steps = data.get("steps")
    if not isinstance(steps, list) or not steps:
        raise InvalidArgsError("Workflow must define a non-empty 'steps' array")
    for idx, step in enumerate(steps):
        if not isinstance(step, dict) or not step.get("type"):
            raise InvalidArgsError(f"Workflow step #{idx} must be an object with a 'type' field")
        stype = str(step["type"]).strip().lower()
        if stype not in SUPPORTED_STEP_TYPES:
            raise InvalidArgsError(
                f"Unsupported workflow step type {stype!r} at index {idx}",
                hint=f"Supported step types: {', '.join(SUPPORTED_STEP_TYPES)}",
            )
    return data


class WorkflowEngine:
    """Executes declarative multi-step workflows across atomic, Copilot, and VLM steps."""

    def __init__(
        self,
        client: XaiBridge,
        *,
        vlm_agent: Optional[VLMAgent] = None,
    ) -> None:
        self.client = client
        self.vlm_agent = vlm_agent

    def _run_step_once(self, step: Dict[str, Any], *, parent_session_active: bool = False) -> Dict[str, Any]:
        stype = str(step["type"]).strip().lower()

        if stype in ("tap", "swipe", "key", "type", "launch", "wait", "sleep", "wait_fg", "wait_foreground"):
            return self.client.execute_atomic_action(step)

        if stype == "observe":
            return self.client.observe(
                fmt=str(step.get("format", "jpeg")),
                quality=int(step.get("quality", 80)),
                scale=float(step.get("scale", 0.5)),
                save_path=step.get("save_path"),
                as_base64=bool(step.get("as_base64", False)),
                include_tasks=bool(step.get("include_tasks", False)),
            )

        if stype in ("copilot", "xiaoai"):
            goal = step.get("goal")
            if not goal:
                raise InvalidArgsError("copilot step requires 'goal'")
            return self.client.xiaoai_run(
                str(goal),
                target_pkg=step.get("target_pkg"),
                target_name=step.get("target_name"),
                stand_in_pkg=step.get("stand_in_pkg"),
                stand_in_name=step.get("stand_in_name"),
                preset=step.get("preset"),
                redirect_to=step.get("redirect_to"),
                block_escape=step.get("block_escape"),
                launch_target_first=step.get("launch_target_first"),
                timeout_ms=step.get("timeout_ms"),
            )

        if stype == "mitm":
            return self.client.xiaoai_mitm(
                clear=bool(step.get("clear", False)),
                target_pkg=step.get("target_pkg"),
                target_name=step.get("target_name"),
                stand_in_pkg=step.get("stand_in_pkg"),
                stand_in_name=step.get("stand_in_name"),
                redirect_to=step.get("redirect_to"),
                max_wait=step.get("max_wait"),
                block_escape=step.get("block_escape"),
                drop_launch=step.get("drop_launch"),
            )

        if stype == "stop":
            return self.client.xiaoai_stop()

        if stype == "vlm":
            goal = step.get("goal")
            if not goal:
                raise InvalidArgsError("vlm step requires 'goal'")
            agent = self.vlm_agent or VLMAgent(
                self.client,
                api_base=step.get("api_base"),
                api_key=step.get("api_key"),
                model=step.get("model"),
                max_steps=int(step.get("max_steps", 10)),
                allow_copilot=bool(step.get("allow_copilot", False)),
                copilot_preset=step.get("preset"),
            )
            res = agent.run(
                str(goal),
                max_steps=int(step["max_steps"]) if "max_steps" in step else None,
                save_trajectory=step.get("save_trajectory"),
                screenshots_dir=step.get("screenshots_dir"),
                use_session=not parent_session_active,
            )
            if not res.get("ok"):
                if res.get("error_code") in SESSION_INTERRUPTED_CODES:
                    raise SessionInterruptedError(
                        f"VLM step interrupted: {res.get('reason', res.get('status'))}",
                        error_code=str(res["error_code"]),
                        session=res.get("session"),
                        state=res.get("status"),
                        details=res,
                    )
                raise XaiBridgeError(
                    f"VLM step did not complete: {res.get('reason', res.get('status'))}",
                    details=res,
                )
            return res

        raise InvalidArgsError(f"Unsupported step type: {stype!r}")

    def run(
        self,
        workflow: Union[str, Path, Mapping[str, Any]],
        *,
        variables: Optional[Mapping[str, Any]] = None,
        dry_run: bool = False,
        use_session: bool = True,
        keep_awake: bool = True,
        session_ttl_ms: int = 120000,
    ) -> Dict[str, Any]:
        """Execute a workflow definition and return structured results."""
        wf = load_workflow(workflow)
        name = str(wf.get("name") or "unnamed_workflow")
        defaults = wf.get("defaults") or {}
        default_retries = int(defaults.get("retries", 0))
        default_retry_delay = float(defaults.get("retry_delay", 1.0))
        default_on_error = str(defaults.get("on_error", "stop")).lower()

        ctx: Dict[str, Any] = {}
        ctx.update(wf.get("vars") or {})
        if variables:
            ctx.update(variables)
        ctx["env"] = dict(os.environ)
        ctx["steps"] = {}

        t_start = time.monotonic()
        step_results: List[Dict[str, Any]] = []
        succeeded = 0
        failed = 0
        skipped = 0
        stopped_early = False
        interrupted_err: Optional[SessionInterruptedError] = None

        effective_use_session = (not dry_run) and bool(use_session) and (wf.get("session") is not False)
        effective_keep_awake = bool(wf["keep_awake"]) if "keep_awake" in wf else bool(keep_awake)
        effective_ttl_ms = int(wf["session_ttl_ms"]) if "session_ttl_ms" in wf else int(session_ttl_ms)

        session_active = False
        session_id: Optional[str] = None
        if effective_use_session:
            try:
                sess_resp = self.client.begin_session(
                    status=f"工作流: {name[:40]}",
                    ttl_ms=effective_ttl_ms,
                    keep_awake=effective_keep_awake,
                )
                session_active = True
                sess_obj = sess_resp.get("session") if isinstance(sess_resp, Mapping) else None
                if isinstance(sess_obj, Mapping) and sess_obj.get("session_id"):
                    session_id = str(sess_obj["session_id"])
            except XaiBridgeError as exc:
                if not _is_session_unsupported_error(exc):
                    raise

        total_steps = len(wf["steps"])
        try:
            for idx, raw_step in enumerate(wf["steps"]):
                step = interpolate(raw_step, ctx)
                step_id = str(step.get("id") or f"step_{idx + 1}")
                stype = str(step["type"]).strip().lower()
                retries = int(step.get("retries", default_retries))
                retry_delay = float(step.get("retry_delay", default_retry_delay))
                on_error = str(step.get("on_error", default_on_error)).strip().lower()
                if on_error not in ("stop", "continue"):
                    raise InvalidArgsError(
                        f"Invalid on_error={on_error!r} on step {step_id!r}; expected 'stop' or 'continue'"
                    )

                if dry_run:
                    skipped += 1
                    step_results.append(
                        {
                            "index": idx,
                            "id": step_id,
                            "type": stype,
                            "ok": True,
                            "dry_run": True,
                            "resolved_step": step,
                        }
                    )
                    continue

                step_t0 = time.monotonic()
                attempts = 0
                last_err: Optional[XaiBridgeError] = None
                res: Optional[Dict[str, Any]] = None

                if session_active:
                    step_label = str(
                        step.get("label")
                        or step.get("name")
                        or f"[{idx + 1}/{total_steps}] {step_id} ({stype})"
                    )[:60]
                    try:
                        self.client.set_status(step_label, session_id=session_id)
                    except SessionInterruptedError as exc:
                        last_err = exc
                        interrupted_err = exc
                    except XaiBridgeError as exc:
                        if _is_session_unsupported_error(exc):
                            session_active = False
                        else:
                            raise

                if last_err is None:
                    for attempt in range(retries + 1):
                        attempts = attempt + 1
                        try:
                            res = self._run_step_once(step, parent_session_active=session_active)
                            last_err = None
                            break
                        except SessionInterruptedError as exc:
                            last_err = exc
                            interrupted_err = exc
                            break
                        except XaiBridgeError as exc:
                            last_err = exc
                            if attempt < retries and retry_delay > 0:
                                time.sleep(retry_delay)

                elapsed_ms = int((time.monotonic() - step_t0) * 1000)
                if last_err is None:
                    succeeded += 1
                    ctx["steps"][step_id] = res or {}
                    step_results.append(
                        {
                            "index": idx,
                            "id": step_id,
                            "type": stype,
                            "ok": True,
                            "attempts": attempts,
                            "elapsed_ms": elapsed_ms,
                            "result": res,
                        }
                    )
                else:
                    failed += 1
                    ctx["steps"][step_id] = {"ok": False, "error": last_err.message}
                    step_results.append(
                        {
                            "index": idx,
                            "id": step_id,
                            "type": stype,
                            "ok": False,
                            "attempts": attempts,
                            "elapsed_ms": elapsed_ms,
                            "on_error": on_error,
                            "error": last_err.to_dict(),
                            "hint": last_err.hint,
                        }
                    )
                    if interrupted_err is not None or on_error == "stop":
                        stopped_early = True
                        break
        finally:
            if session_active:
                end_reason = (
                    interrupted_err.state
                    if interrupted_err is not None
                    else ("workflow_completed" if failed == 0 else "workflow_failed")
                )
                try:
                    self.client.end_session(session_id=session_id, reason=end_reason)
                except Exception:
                    pass

        if interrupted_err is not None:
            status = interrupted_err.state
        elif dry_run:
            status = "dry_run"
        elif failed == 0:
            status = "completed"
        else:
            status = "failed"

        result: Dict[str, Any] = {
            "ok": failed == 0 and interrupted_err is None,
            "status": status,
            "name": name,
            "dry_run": dry_run,
            "elapsed_ms": int((time.monotonic() - t_start) * 1000),
            "total_steps": total_steps,
            "executed": len(step_results),
            "succeeded": succeeded,
            "failed": failed,
            "skipped": skipped,
            "stopped_early": stopped_early,
            "steps": step_results,
        }
        if interrupted_err is not None:
            result["error_code"] = interrupted_err.error_code
            result["session"] = interrupted_err.session
        return result


def run_workflow(
    client: XaiBridge,
    workflow: Union[str, Path, Mapping[str, Any]],
    *,
    variables: Optional[Mapping[str, Any]] = None,
    vlm_agent: Optional[VLMAgent] = None,
    dry_run: bool = False,
    use_session: bool = True,
    keep_awake: bool = True,
    session_ttl_ms: int = 120000,
) -> Dict[str, Any]:
    """Convenience wrapper to execute a workflow with `WorkflowEngine`."""
    return WorkflowEngine(client, vlm_agent=vlm_agent).run(
        workflow,
        variables=variables,
        dry_run=dry_run,
        use_session=use_session,
        keep_awake=keep_awake,
        session_ttl_ms=session_ttl_ms,
    )
