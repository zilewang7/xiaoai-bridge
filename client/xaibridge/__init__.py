"""XiaoAi Bridge external Python SDK and AI-friendly CLI."""

from .schema import build_schema, dispatch_openai_tool
from .sdk import (
    DEFAULT_BASE_URL,
    DEFAULT_CACHE_PATH,
    DEFAULT_PORT,
    DEVICE_TOKEN_PATH,
    EXPECTED_HOOKS,
    KEYCODES,
    STAND_IN_PRESETS,
    BridgeTimeoutError,
    ConnectionAuthError,
    ExitCode,
    InvalidArgsError,
    AiSession,
    RemoteExecutionError,
    SessionInterruptedError,
    XaiBridge,
    XaiBridgeError,
    resolve_token,
)
from .vlm import VLMAgent, validate_action
from .workflow import WorkflowEngine, load_workflow, run_workflow

__version__ = "0.2.0"

__all__ = [
    "__version__",
    "DEFAULT_BASE_URL",
    "DEFAULT_CACHE_PATH",
    "DEFAULT_PORT",
    "DEVICE_TOKEN_PATH",
    "EXPECTED_HOOKS",
    "KEYCODES",
    "STAND_IN_PRESETS",
    "ExitCode",
    "XaiBridgeError",
    "ConnectionAuthError",
    "BridgeTimeoutError",
    "InvalidArgsError",
    "RemoteExecutionError",
    "SessionInterruptedError",
    "AiSession",
    "resolve_token",
    "XaiBridge",
    "WorkflowEngine",
    "load_workflow",
    "run_workflow",
    "VLMAgent",
    "validate_action",
    "build_schema",
    "dispatch_openai_tool",
]
