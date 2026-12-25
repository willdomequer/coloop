# Coloop

本地优先的个人 AI 智能体运行时（Python 3.12+）。核心是一个异步 Agent Loop + 工具系统，目前处于 **M0 阶段**：单进程 CLI 可用，后续里程碑将加入 SQLite 持久化、审批、压缩、记忆、Gateway/Web 控制台（Vue 3 + TypeScript）、Cron、子智能体与可观测。

完整设计见 [`coloop-disign.html`](./coloop-disign.html)。

## 环境要求

- Python **3.12+**（项目用 [uv](https://docs.astral.sh/uv/) 管理，自动使用 `.python-version` 指定的版本）
- 一个模型 API key（OpenAI 兼容即可；本地 Ollama 无需 key）

## 安装

```bash
cd coloop
uv sync
```

`uv sync` 会创建 `.venv`、安装依赖并把 `coloop` 以可编辑方式装进环境。

可选依赖（按需）：

```bash
uv sync --extra gateway    # FastAPI/uvicorn/websockets（M3 控制台用）
uv sync --extra langfuse   # Langfuse 可观测（M5 可选）
```

## 快速开始

```bash
# 1. 初始化：创建 ~/.coloop 与默认配置
uv run coloop init

# 2. 配置模型 key（默认模型为混元 hy4）
export HY_API_KEY=...        # 混元 key
export HK_API_BASE=...       # 混元地址（完整 .../chat/completions URL 或 .../v1）
# 也可换成其他 provider：OPENAI_API_KEY / OPENROUTER_API_KEY / DEEPSEEK_API_KEY

# 3. 交互式对话
uv run coloop chat

# 4. 或执行单次任务
uv run coloop run "列出当前目录的 py 文件并统计行数"
```

`coloop init` 会生成 `~/.coloop/coloop.toml`：

```toml
[model]
primary = "hunyuan:hy4"
fallback = []

[permissions]
mode = "auto"

[agent]
max_turns = 40
```

## 命令

| 命令 | 说明 |
|---|---|
| `coloop init [--model SPEC] [--force]` | 创建 `~/.coloop` 与默认配置；`--force` 覆盖已有配置 |
| `coloop chat [-w DIR] [-m SPEC]` | 交互式 REPL（内嵌模式）。`/model` 切换模型、`/new` 开新会话、`/help`、`/exit` |
| `coloop run "任务" [-w DIR] [-m SPEC] [--json]` | 单次执行并打印结果；`--json` 输出 JSON Lines 事件流 |
| `coloop version` | 打印版本 |

常用选项：

- `-w, --workspace DIR`：工作目录，默认当前目录。文件工具限制在该目录内，`exec` 以它为 cwd。
- `-m, --model SPEC`：覆盖模型，格式 `provider:model`，如 `openai:gpt-4o`、`openrouter:deepseek/deepseek-chat`、`ollama:qwen2.5`。
- `--json`：供脚本/管道消费，每行一个事件（`run_started`、`tool_started`、`message_delta`、`run_finished` 等）。

## 切换模型（`/model`）

在 `coloop chat` 中输入 `/` 会在输入框下方弹出命令菜单（↑↓ 选择、Tab/Enter 补全），输入 `/model ` 后会补全模型名。

| 命令 | 说明 |
|---|---|
| `/model` | 打开模型选择器：↑↓ 或 j/k 移动、数字键直接选、Enter 确认、Esc 取消（列表来自 provider 的 `/models` 接口，失败时用内置清单） |
| `/model hy4-flash` 或 `/model 2` | 按名称或列表编号切换（同一 provider） |
| `/model openai:gpt-4o` | 切换到其他 provider（需对应 key） |
| `/model hy4-flash --default` | 切换并写入 `~/.coloop/coloop.toml` 作为默认模型 |

切换只替换主模型，当前会话上下文保留。混元内置两个模型：`hy4`（默认）与 `hy4-flash`（轻量快速），上下文均为 1M。

## 模型 Provider

内置 OpenAI 兼容适配器（`/chat/completions` 流式），按 provider 前缀选默认地址与 key 环境变量：

| 前缀 | 默认 base_url | key 环境变量 |
|---|---|---|
| `openai`（默认） | `https://api.openai.com/v1` | `OPENAI_API_KEY` |
| `openrouter` | `https://openrouter.ai/api/v1` | `OPENROUTER_API_KEY` |
| `deepseek` | `https://api.deepseek.com/v1` | `DEEPSEEK_API_KEY` |
| `ollama` | `http://localhost:11434/v1` | 无需 |
| `vllm` | `http://localhost:8000/v1` | 无需 |
| `lmstudio` | `http://localhost:1234/v1` | 无需 |
| `hunyuan`（默认） | `HK_API_BASE` 环境变量 | `HY_API_KEY` |

任一 provider 可用 `<PREFIX>_BASE_URL` 覆盖地址（如 `OPENAI_BASE_URL=http://my-gateway/v1`）；`hunyuan` 固定读 `HK_API_BASE`。`HK_API_BASE` 可以是 `https://host/v1` 也可以是完整的 `https://host/openapi/v1/chat/completions`（两种都识别）。

> 若你的网关与 Python 的 TLS 栈不兼容（表现为 `[SSL] record layer failure`，而 `curl` 可正常访问），Provider 会自动回退用系统 `curl --http1.1` 发流式请求，无需额外配置。回退链写在配置 `model.fallback`（M0 已支持 router 回退，CLI 读取该字段）。

## 内置工具（M0）

| 工具 | 能力 | 说明 |
|---|---|---|
| `read_file` | read | 读取工作区内文本文件，支持 `offset`/`limit` |
| `write_file` | write | 写入文件（自动建父目录） |
| `edit_file` | write | 把文件中首个 `old` 替换为 `new` |
| `exec` | exec | 在工作区运行 shell 命令，返回退出码与输出；最小环境变量、超时杀进程组、输出截断 |
| `web_fetch` | network | 抓取公网 URL 文本；阻止内网/回环地址与内网重定向；HTML 转纯文本 |

所有文件路径都经过工作区校验，越界直接拒绝。

## 配置与状态目录

默认 `~/.coloop/`（可用环境变量 `COLOOP_HOME` 覆盖）：

```
~/.coloop/
├── coloop.toml   # 配置
├── history       # chat 输入历史（prompt_toolkit）
└── memory/       # 预留（M2）
```

## 开发

```bash
uv sync
uv run pytest -q              # 83 项测试（全离线，用 FakeProvider）
uv run ruff check src tests
uv run coloop --help
```

项目结构：

```
src/coloop/
├── cli.py            # init / run / chat
├── config.py paths.py
├── core/             # loop, events, errors, budget, prompt, context
├── llm/              # base(FakeProvider), openai_compat, router, tokens
├── tools/            # base(@tool), registry, executor, builtin/{files,shell,web}
└── tui/repl.py       # 交互式 REPL
tests/                # pytest，FakeProvider 驱动，无网络
```

新增工具：用 `@tool(name=..., description=..., capability="read|write|exec|network")` 装饰 `async def fn(ctx: ToolContext, args: BaseModel) -> str`，然后在 `tools/builtin/__init__.py` 的 `register_all()` 里 `registry.register(fn)`。

## 当前阶段与限制（M0）

- 会话仅存内存（`/new` 清空）；SQLite 持久化在 M1。
- 无审批环节（全部放行）；权限模式与规则引擎在 M1。
- 无自动压缩（仅按窗口裁剪旧消息）；checkpoint 压缩在 M1。
- 仅 OpenAI 兼容 provider 与基础 REPL；Anthropic/Ollama 原生适配、斜杠命令在 M1。
- `web_fetch` 为简单 HTML 转文本，无 JS 渲染。

## 许可证

MIT
