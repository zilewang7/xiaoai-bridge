# XiaoAi Bridge Python SDK & AI-Friendly CLI

纯 Python 3 标准库（零第三方依赖）构建的 XiaoAi Bridge 外部 SDK 与 CLI 工具包，面向 AI Agent 与自动化脚本设计。

## 安装与零安装运行

```bash
# 可编辑安装（注册 `xaibridge` 和 `xaibridge-vlm` 命令）
pip install -e ./client

# 或零安装直接运行
python3 client/xaibridge.py doctor
python3 client/vlm_agent.py --help
```

## 零配置 Token 与连接管理

Token 按以下优先级自动解析：
1. `--token <TOKEN>`
2. 环境变量 `XAIBRIDGE_TOKEN`
3. 缓存文件 `~/.cache/xaibridge/token`
4. 手机本机路径 `/data/user/0/com.miui.voiceassist/files/xaibridge_token.txt`（Termux/本机运行）
5. `--adb` 模式：自动执行 `adb forward tcp:18321 tcp:18321` 并通过 `adb shell su -c cat ...` 拉取 Token 写入缓存

首次在 PC / WSL 上使用时，一条命令即可完成端口转发、拉取 Token 和全链路自检：

```bash
xaibridge --adb doctor
```

## AI Agent 快速上手

### 1. 一站式自检与发现能力

```bash
xaibridge doctor --json
xaibridge schema --format openai   # 直接导出 OpenAI Tool-Calling JSON Schema
xaibridge schema --format full     # 完整 CLI + SDK + 退出码契约
```

### 2. 标准 `--json` 信封与语义化退出码

任意子命令加 `--json`（前后位置均可）都返回统一信封：

```json
{
  "ok": true,
  "cmd": "observe",
  "elapsed_ms": 84,
  "data": { ... },
  "error": null,
  "hint": null
}
```

| 退出码 | 含义 |
| --- | --- |
| `0` | 成功 |
| `2` | 连接失败或鉴权失败（含缺少 Token / 401） |
| `3` | 超时（HTTP 超时或 `wait-fg` 超时） |
| `4` | 参数错误或 JSON 格式错误 |
| `5` | 远端执行失败或 Hook 异常 |

### 3. 高层组合原语（减少 Agent 交互轮次）

```bash
# 一次调用拿前台包名/Activity + 屏幕尺寸 + 截图（路径或 base64）
xaibridge observe --json
xaibridge observe --base64 --scale 0.5 --json

# 顺序执行一串原子动作（tap/swipe/key/type/launch/sleep/wait_fg）
xaibridge act '[{"type":"launch","pkg":"com.example.app"},{"type":"wait_fg","pkg":"com.example.app","timeout":10},{"type":"tap","nx":0.5,"ny":0.8}]' --json
xaibridge act --file actions.json --continue-on-error --json

# 轮询等待前台切到目标包
xaibridge wait-fg com.example.app --timeout 15 --interval 0.5 --json

# 小爱 Copilot（内置垫背预设：qunar / taobao / jd / meituan / ctrip）
xaibridge copilot "完成今日签到" --preset qunar --target-pkg com.example.app --target-name "示例应用" --block-escape
```

### 4. 声明式工作流引擎

支持 `launch` / `wait` / `tap` / `swipe` / `key` / `type` / `wait_fg` / `observe` / `copilot` / `vlm` / `mitm` / `stop` 混合步骤，支持 `${var}` / `${steps.<id>.<field>}` 变量插值、`retries`、`on_error: stop|continue` 与 `--dry-run`：

```bash
xaibridge run-workflow client/examples/daily_checkin.json --var target_pkg=com.example.app --json
```

### 5. VLM GUI Agent

```bash
export VLM_API_KEY="sk-..."
export VLM_API_BASE="https://api.openai.com/v1"
export VLM_MODEL="gpt-4o-mini"

xaibridge vlm "打开设置并进入 WLAN" --max-steps 8 --allow-copilot --preset qunar --trajectory-out /tmp/traj.json --json
# 或兼容入口
python3 client/vlm_agent.py "打开设置并进入 WLAN" --max-steps 8
```

## Python SDK 示例

```python
from xaibridge import XaiBridge, run_workflow

client = XaiBridge(adb=True)  # 自动解析 Token
print(client.doctor())

snap = client.observe(as_base64=True)
client.act([
    {"type": "launch", "pkg": "com.example.app"},
    {"type": "wait_fg", "pkg": "com.example.app", "timeout": 10},
    {"type": "tap", "nx": 0.5, "ny": 0.8},
])
res = client.xiaoai_run("完成今日签到", preset="qunar", target_pkg="com.example.app", block_escape=True)
```

## 运行单元测试

```bash
python3 -m unittest discover -s client/tests -v
```
