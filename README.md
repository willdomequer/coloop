# Coloop

个人 AI 智能体运行时（Python 3.12+）。核心是一个异步 Agent Loop + 工具系统，目前处于 **M1 阶段**：单进程 CLI 可用，已具备 SQLite 会话持久化、危险命令审批与硬红线拦截、上下文 checkpoint 压缩、Anthropic/Ollama 适配和常用斜杠命令；后续里程碑将加入记忆、Gateway/Web 控制台（Vue 3 + TypeScript）、Cron、子智能体与可观测。

![](docs/coloop-cli.png)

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
export HY_API_KEY=...        # LLM key
export HK_API_BASE=...       # LLM 地址（完整 .../chat/completions URL 或 .../v1）
# 也可换成其他 provider：OPENAI_API_KEY / OPENROUTER_API_KEY / DEEPSEEK_API_KEY

# 3. 交互式对话
uv run coloop chat

# 4. 或执行单次任务
uv run coloop run "列出当前目录的 py 文件并统计行数"

# 5. 继续上次的对话（同一工作目录）
uv run coloop chat -c
```

`coloop init` 会生成 `~/.coloop/coloop.toml`：

```toml
[model]
primary = "hunyuan:hy4"
fallback = []

[permissions]
mode = "auto"              # read_only | ask | auto | full
approval_timeout_s = 300.0 # 审批无人应答时按拒绝处理
allow = []                 # 永不询问的命令前缀，如 ["rm -rf build", "git push"]

[agent]
max_turns = 40

[context]
compact_threshold = 0.75   # 上下文达到窗口的 75% 自动压缩
protect_last_n = 20        # 最近 N 条消息永不压缩
# window = 128000          # 可选：覆盖模型的上下文窗口

[storage]
enabled = true
fts_tokenizer = "trigram"  # 全文检索分词，trigram 支持中文
```

## 命令

| 命令 | 说明 |
|---|---|
| `coloop init [--model SPEC] [--force]` | 创建 `~/.coloop` 与默认配置；`--force` 覆盖已有配置 |
| `coloop chat [-w DIR] [-m SPEC] [-c] [--resume=ID] [-p MODE]` | 交互式 REPL；对话自动保存 |
| `coloop run "任务" [-w DIR] [-m SPEC] [--json] [-y] [-p MODE] [-c] [-s ID]` | 单次执行并打印结果 |
| `coloop sessions [-n N] [-w DIR]` | 列出已保存的会话（最新在前） |
| `coloop audit [-n N]` | 查看审计账本：工具调用、审批结果、策略拒绝（不含命令内容） |
| `coloop version` | 打印版本 |

常用选项：

- `-w, --workspace DIR`：工作目录，默认当前目录。文件工具限制在该目录内，`exec` 以它为 cwd。
- `-m, --model SPEC`：覆盖模型，格式 `provider:model`，如 `openai:gpt-4o`、`openrouter:deepseek/deepseek-chat`、`ollama:qwen2.5`。
- `--json`：供脚本/管道消费，每行一个事件（`run_started`、`tool_started`、`message_delta`、`context_compacted`、`run_finished` 等）。
- `-c, --continue`：继续该工作目录下最近的会话；`-s, --session ID`：按会话 ID（可用前缀）继续。
- `-p, --permission-mode MODE`：本次使用的权限模式（见下文）。
- `-y, --yes`（仅 `run`）：自动批准需要确认的命令；硬红线仍然拒绝。不加时，`run` 遇到需确认的命令一律拒绝。

## 斜杠命令（`coloop chat`）

输入 `/` 弹出命令菜单（↑↓ 选择、Tab/Enter 补全）。

| 命令 | 说明 |
|---|---|
| `/model [名称\|编号\|provider:model] [--default]` | 模型选择器 / 切换模型（见下节） |
| `/permissions [模式] [--default]` | 权限模式选择器 / 切换；`--default` 写入配置 |
| `/resume [会话ID前缀]` | 恢复历史会话（选择器列出最近 20 个），恢复转录、压缩摘要与用量 |
| `/compact [要求]` | 立即把较早的对话压缩成摘要，可附加要求，如 `/compact 保留所有文件路径` |
| `/usage` | 本会话运行次数、轮次、token 用量、上下文占用与压缩次数 |
| `/new` | 开始新会话（旧会话仍保存，可 `/resume`） |
| `/help` · `/exit` | 帮助 · 退出 |

运行中按 **Esc**（或 Ctrl+C）中断当前任务：正在输出的回复立即停止（已输出部分保留在上下文中），正在执行的命令连同子进程一起终止；程序不退出，可以直接输入下一条。方向键不会误触发中断。空输入时按 Ctrl+D，提示行变为 `Press ctrl + D again to exit`，1 秒内再按一次才退出；超时或开始打字则取消。`/exit` 直接退出。

退出时（`/exit`、Ctrl+D）会打印本次运行的统计和恢复方式：

```
Total duration (API):  5.4s
Total duration (wall): 9.8s
Total code changes:    4 lines added, 0 lines removed
Usage by model:
    hunyuan:hy4:  2,725 input, 236 output, 1,728 cache read, 0 cache write

To resume this session: coloop chat --resume=44d99b9dbb9145f48901fcec846a7098
or resume last session: coloop chat -c
```

- API 时长是等待模型响应的累计时间（含自动压缩调用）；wall 是从启动到退出的总时长。
- 代码改动统计 `write_file` / `edit_file` 的增删行数（通过 `exec` 改的文件不计入）。
- token 按实际响应的模型统计（触发回退时记在备用模型上）；cache read/write 来自 provider 返回的缓存用量。
- 统计只覆盖本次运行；恢复会话后从 0 开始计。工作目录不是当前目录时，恢复命令会自动带上 `-w`。

## 安全：权限模式与审批

每次 `exec` 命令先经规则引擎分析（按 `&&` `;` `|` 拆段、`shlex` 解析，并检查 `bash -c`、`$(...)`、反引号、`sudo`/`env` 等包装）：

| 级别 | 例子 | 处理 |
|---|---|---|
| **硬红线** | `rm -rf /`、`rm -rf ~`、`rm -rf ..`、`mkfs`、`dd of=/dev/disk*`、写设备文件、fork 炸弹、`curl … \| sh`、`chmod -R 777 /`、`shutdown`/`reboot` | 任何模式都直接拒绝，不询问 |
| **危险** | `rm`、`mv`、`chmod`/`chown`、`sudo`、`kill`/`pkill`、`git push --force`、`git reset --hard`、`git clean`、`pip install`、`npm -g`、`brew install`、`find -delete`、重定向写到工作区外 | 需人工确认 |
| **普通** | `ls`、`cat`、`grep`、`git status`、`python x.py` 等 | 直接执行 |

权限模式：

| 模式 | 读 | 写文件（工作区内） | 执行命令 |
|---|---|---|---|
| `read_only` | ✅ | ❌ | ❌ |
| `ask` | ✅ | ✅ | 每条都确认 |
| `auto`（默认） | ✅ | ✅ | 普通直接执行，危险需确认 |
| `full` | ✅ | ✅ | 全部放行（硬红线除外） |

确认框提供三个选项：**允许本次** / **本会话内允许同类操作**（按规则记住，如所有 `rm`）/ **拒绝**。拒绝的原因会返回给模型，让它换一种做法；同一会话连续拒绝 3 次后，会明确要求模型停止尝试并向你说明。审批 5 分钟无应答按拒绝处理。权限模式在每次运行开始时冻结，运行过程中无法被改变。

所有工具调用、审批结果、策略拒绝都写入审计账本（`coloop audit` 查看），只记录动作和规则，不记录命令或文件内容。

## 会话持久化与上下文压缩

- 每条消息（含工具调用与结果）实时写入 `~/.coloop/state.db`（SQLite，WAL）。进程崩溃最多丢失正在进行的那一轮。
- `coloop chat -c` / `coloop run -c` 继续上次会话，`/resume` 可选择任意历史会话。
- 当上下文达到窗口的 75%（或模型报上下文超限）时，较早的对话会被模型总结成一份 **checkpoint 摘要**（目标 / 已完成 / 关键决定 / 文件与符号 / 待办 / 用户偏好），之后的请求 = 系统提示 + 摘要 + 未被覆盖的最近消息。原始转录一条不删，仍可全文检索。
- 截断点总是落在用户消息上，工具调用与其结果不会被拆开；摘要长度随窗口缩放；没能缩小上下文的摘要会被丢弃。
- token 估算对中文按约 1 字 1 token 计，并用模型返回的真实 usage 校正。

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

内置三类适配器：OpenAI 兼容（`/chat/completions` 流式）、Anthropic 原生（`/v1/messages`，tool_use 块与系统提示缓存断点）、Ollama（对话走 `/v1`，模型列表走 `/api/tags`）。按 provider 前缀选默认地址与 key 环境变量：

| 前缀 | 默认 base_url | key 环境变量 |
|---|---|---|
| `openai`（默认） | `https://api.openai.com/v1` | `OPENAI_API_KEY` |
| `openrouter` | `https://openrouter.ai/api/v1` | `OPENROUTER_API_KEY` |
| `deepseek` | `https://api.deepseek.com/v1` | `DEEPSEEK_API_KEY` |
| `anthropic` | `https://api.anthropic.com` | `ANTHROPIC_API_KEY` |
| `ollama` | `http://localhost:11434/v1` | 无需 |
| `vllm` | `http://localhost:8000/v1` | 无需 |
| `lmstudio` | `http://localhost:1234/v1` | 无需 |
| `hunyuan`（默认） | `HK_API_BASE` 环境变量 | `HY_API_KEY` |

任一 provider 可用 `<PREFIX>_BASE_URL` 覆盖地址（如 `OPENAI_BASE_URL=http://my-gateway/v1`）；`hunyuan` 固定读 `HK_API_BASE`。`HK_API_BASE` 可以是 `https://host/v1` 也可以是完整的 `https://host/openapi/v1/chat/completions`（两种都识别）。

> 若你的网关与 Python 的 TLS 栈不兼容（表现为 `[SSL] record layer failure`，而 `curl` 可正常访问），Provider 会自动回退用系统 `curl --http1.1` 发流式请求，无需额外配置。回退链写在配置 `model.fallback`（M0 已支持 router 回退，CLI 读取该字段）。

## 内置工具

| 工具 | 能力 | 说明 |
|---|---|---|
| `read_file` | read | 读取工作区内文本文件，支持 `offset`/`limit` |
| `write_file` | write | 写入文件（自动建父目录） |
| `edit_file` | write | 把文件中首个 `old` 替换为 `new` |
| `exec` | exec | 在工作区运行 shell 命令，返回退出码与输出；最小环境变量、超时杀进程组、输出截断 |
| `web_fetch` | network | 抓取公网 URL 文本；阻止内网/回环地址与内网重定向；HTML 转纯文本 |

所有文件路径都经过工作区校验，越界直接拒绝。`exec` 受上文的权限模式与审批约束。

## 配置与状态目录

默认 `~/.coloop/`（可用环境变量 `COLOOP_HOME` 覆盖）：

```
~/.coloop/
├── coloop.toml   # 配置
├── state.db      # 会话、消息（含全文索引）、运行记录、压缩摘要、审计账本
├── history       # chat 输入历史（prompt_toolkit）
└── memory/       # 预留（M2）
```

## 开发

```bash
uv sync
uv run pytest -q              # 293 项测试（全离线，FakeProvider + mock HTTP；自动隔离 COLOOP_HOME）
uv run ruff check src tests
uv run coloop --help
```

项目结构：

```
src/coloop/
├── cli.py            # init / run / chat / sessions / audit
├── config.py paths.py
├── core/             # loop, events, errors, budget, prompt, context, compaction
├── llm/              # base(FakeProvider), openai_compat, anthropic, ollama, providers, router, tokens
├── security/         # rules（命令分析）, policy（模式 × 能力 → 允许/拒绝/询问）
├── sessions/         # db（schema + 迁移）, repo（SessionStore）
├── tools/            # base(@tool), registry, executor, approval, builtin/{files,shell,web}
└── tui/              # repl, banner, widgets（命令菜单 / 选择器）
tests/                # pytest，FakeProvider 驱动，无网络
```

新增工具：用 `@tool(name=..., description=..., capability="read|write|exec|network")` 装饰 `async def fn(ctx: ToolContext, args: BaseModel) -> str`，然后在 `tools/builtin/__init__.py` 的 `register_all()` 里 `registry.register(fn)`。

## 当前阶段与限制（M1）

- 规则引擎只管“写/删/提权”类危险；`exec` **读取**工作区外的文件（如 `cat ~/.zshrc`）在 `auto` 模式下不拦截。需要更严格时用 `ask` 模式。
- 规则是静态模式匹配，不是沙箱：脚本内部的危险操作（如 `python cleanup.py` 里删文件）无法识别。
- 尚无长期记忆、技能、`session_search` 工具（M2）；无 Gateway / Web 控制台（M3）。
- `web_fetch` 为简单 HTML 转文本，无 JS 渲染。

## 许可证

MIT
