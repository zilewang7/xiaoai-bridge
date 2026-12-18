# XiaoAi Bridge

XiaoAi Bridge is an Xposed/LSPosed module and AI automation workbench for Xiaomi HyperOS devices. It exposes the system-level screen control capabilities inside `com.miui.voiceassist` as a local authenticated HTTP RPC service (`http://127.0.0.1:18321`), paired with an on-device CLI (`xaibridge`), a Python AI SDK, and an AI operation overlay reusing XiaoAi's native edge glow.

## Key Features

- **System-Level Device Control (`/device/*`)**
  - Reuses `com.miui.voiceassist` system permissions (`INJECT_EVENTS`, `READ_FRAME_BUFFER`, `CAPTURE_SECURE_VIDEO_OUTPUT`, `REAL_GET_TASKS`, `START_ACTIVITIES_FROM_BACKGROUND`) with zero obfuscated-method dependencies.
  - Endpoints: `GET /device/foreground`, `GET /device/screenshot`, `GET /device/dual_apps`, `POST /device/tap`, `POST /device/swipe`, `POST /device/key`, `POST /device/type`, `POST /device/launch`.
- **AI Operation Session Overlay (`/v1/session/*`)**
  - Displays XiaoAi's native PAG edge glow (`UIAgentScreenMask`) and a bottom translucent status card (`UIAgentTakeoverBar`) with a dynamic, state-reactive flowing ring indicator (`AgentStatusOrbView`) that pulses and shifts accent on live agent actions (`touch`, `input`, `launch`, `observe`, `act`).
  - Full-screen touch shield during `ACTIVE` mode prevents accidental user taps while keeping the "接管" (Takeover) and "结束" (End) controls responsive; AI taps pass through deterministically via frame-synced pass-through + synchronous input injection.
  - Keeps the screen awake (`FLAG_KEEP_SCREEN_ON` + `PARTIAL_WAKE_LOCK`) and enforces a TTL watchdog (`ttl_ms`) so the overlay never gets stuck if an external agent crashes.
  - User takeover or stop immediately transitions the session state and returns HTTP `409` (`USER_TAKEN_OVER` / `USER_ENDED`) on subsequent mutating requests.
- **Composite Single-Command CLI (`xaibridge`)**
  - Action commands (`tap`, `swipe`, `type`, `text`, `key`, `back`, `home`, `recent`, `launch`, `wait-fg`, `act`) and standalone `snap` support post-action composite flags:
    - `--wait-ms <ms>`: wait for UI settle after the action succeeds.
    - `--snap <path> [--scale 0.5] [--quality 75] [--format jpeg|png]`: capture a lightweight scaled screenshot (excluding the AI overlay).
    - `--dump-ui`: append up to 60 compact clickable/labeled UI nodes (`text`, `desc`, `id`, `cx`, `cy`, `bounds`) directly in JSON so routine steps need zero screenshots.
- **Headless XiaoAi Copilot Engine (`/xiaoai/*`)**
  - Upstream context spoofing and downstream escape guard (`block_escape: true`) with live `UIAgentPhaseStatus` monitoring.
- **Python AI SDK (`client/xaibridge/`)**
  - Typed client, `ai_session()` context manager, VLM loop (`vlm_agent.py`), and JSON workflow runner.

## Installation & Setup

1. Download the latest signed APK from [GitHub Releases](https://github.com/zilewang7/xiaoai-bridge/releases) and install it (`pm install -r xiaoai-bridge-v*.apk`).
2. Enable **XiaoAi Bridge** in **LSPosed Manager** with scope set to **超级小爱 (`com.miui.voiceassist`)**.
3. Restart `com.miui.voiceassist`:
   ```sh
   am force-stop com.miui.voiceassist
   am start-service -n com.miui.voiceassist/com.xiaomi.voiceassistant.VoiceService
   ```
4. Read the auto-generated Bearer token (root):
   ```sh
   su -c 'cat /data/user/0/com.miui.voiceassist/files/xaibridge_token.txt'
   ```

## Usage Examples

### On-Device CLI (`xaibridge`)

```sh
# Health check
/data/local/tmp/xaibridge --compact health

# Declare AI operation session (shows glow + touch shield + keeps screen awake)
/data/local/tmp/xaibridge --compact session begin "检查系统设置" --ttl-ms 120000

# Single-command action + settle wait + scaled screenshot + compact UI tree
/data/local/tmp/xaibridge --compact tap 540 1200 --wait-ms 600 --snap /data/local/tmp/s.jpg --scale 0.5 --dump-ui

# Update status & end session
/data/local/tmp/xaibridge --compact session status "已完成检查"
/data/local/tmp/xaibridge --compact session end
```

### Python SDK (PC via ADB forward)

```bash
adb forward tcp:18321 tcp:18321
export XAIBRIDGE_TOKEN="<your-token>"

./client/xaibridge.py health
./client/xaibridge.py shot -o screen.jpg
./client/xaibridge.py tap 0.5 0.4 --norm
```

## Building from Source

```bash
./gradlew assembleRelease
```

By default, local builds fall back to debug signing when no keystore is configured. For signed release builds, set `SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, and `SIGNING_KEY_PASSWORD` (or place `xiaoai.jks` at the project root).

Run Python SDK unit tests:

```bash
cd client && python3 -m unittest discover -s tests -v
```

## License

[MIT](LICENSE)
