# Coloop

个人 AI 智能体运行时（Python 3.12+）。核心是一个异步 Agent Loop + 工具系统，目前处于 **M4 阶段**：CLI 可内嵌运行，也可连接常驻 Gateway（WebSocket 协议 + Vue 3 Web 控制台，多客户端共享会话、会话队列四模式）；已具备 SQLite 会话持久化、危险命令审批与硬红线拦截、上下文 checkpoint 压缩、Anthropic/Ollama 适配、跨会话长期记忆（带来源标记）、Skills、历史会话检索、任务清单与向用户提问；定时任务（Cron）、并行子智能体、插件系统（工具/Provider/通道/钩子）、Telegram 与 Webhook 通道；后续里程碑将加入可观测与沙箱。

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
uv sync --extra gateway    # FastAPI/uvicorn/websockets：coloop gateway / chat --remote 需要（uv sync 的 dev 组已包含）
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

[memory]
enabled = true
memory_chars = 8000        # MEMORY.md 上限
user_chars = 4000          # USER.md 上限
recall_max = 3             # 每轮按触发词附带的记忆条数上限

[skills]
enabled = true
workshop = false           # 允许 agent 用 skill_manage 在 ~/.coloop/skills/learned 创建/修改技能
```

## 命令

| 命令 | 说明 |
|---|---|
| `coloop init [--model SPEC] [--force]` | 创建 `~/.coloop` 与默认配置；`--force` 覆盖已有配置 |
| `coloop chat [-w DIR] [-m SPEC] [-c] [--resume=ID] [-p MODE]` | 交互式 REPL；对话自动保存 |
| `coloop run "任务" [-w DIR] [-m SPEC] [--json] [-y] [-p MODE] [-c] [-s ID]` | 单次执行并打印结果 |
| `coloop gateway start [-w DIR] [--host H] [--port P] [--open]` | 前台运行常驻 Gateway（WS + Web 控制台），Ctrl+C 优雅退出 |
| `coloop gateway status` / `coloop gateway stop` | 查看状态（在线客户端、运行中的会话）/ 停止 |
| `coloop dashboard [--no-open]` | 打印并打开带 token 的控制台链接 |
| `coloop chat --remote [--url WS] [--resume=ID]` | 用同样的终端界面连接 Gateway |
| `coloop sessions [-n N] [-w DIR]` | 列出已保存的会话（最新在前） |
| `coloop audit [-n N]` | 查看审计账本：工具调用、审批结果、策略拒绝（不含命令内容） |
| `coloop cron list` / `add SCHEDULE PROMPT [-n NAME] [--tz TZ] [-d channel:peer] [-m SPEC] [--skill S] [--persistent]` | 管理定时任务（由运行中的 Gateway 执行） |
| `coloop cron remove ID` / `enable ID [--off]` / `run ID` / `logs ID` | 删除、启停、立即在本进程跑一次、查看最近运行 |
| `coloop plugin list [-w DIR]` | 发现并加载插件，显示每个插件注册的工具 / Provider / 通道 / 钩子 |
| `coloop channels list` / `coloop channels pair CODE` | 查看 Gateway 的通道与待批准的 Telegram 配对码 / 批准配对 |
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
| `/memory` | 查看长期记忆（USER.md / MEMORY.md / 每日笔记数）与来源统计 |
| `/memory forget <untrusted\|agent\|owner>` | 删除某一来源的全部记忆 |
| `/skills` | 重新扫描并列出技能（含来源、不可用原因、被覆盖的同名技能） |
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

## Gateway 与 Web 控制台

```bash
coloop gateway start -w ~/coloop-play          # 终端 1：常驻网关，默认 127.0.0.1:18790
coloop dashboard                               # 打开浏览器控制台（链接带一次性 token）
coloop chat --remote                           # 终端 2：命令行也连到同一个网关
```

- **单一权威**：会话、运行、审批、存储都在 Gateway 进程里；浏览器和 CLI 都只是客户端。多个客户端打开同一会话时收到**完全相同**的事件流；审批卡片在所有客户端同时出现，任一端回答即生效。
- **控制台页面**：对话（流式回复、工具卡片可展开参数/结果、审批与 clarify 卡片、停止按钮、队列模式选择）、会话（打开/压缩/删除）、记忆（列表 + 检索）、技能（索引 + 正文）、定时（M4）、设置（切换模型与权限模式，可选写入配置）。原生 CSS，暗色主题。
- **会话队列**：会话忙时新消息的处理方式（控制台输入框下拉选择）：

  | 模式 | 行为 |
  |---|---|
  | `followup`（默认） | 排队，当前任务结束后按顺序执行 |
  | `steer` | 在当前任务下一个安全点（下一次调用模型前）注入，改变方向 |
  | `collect` | 暂存，点“合并发送”或 4 秒无新消息后合并成一条 |
  | `interrupt` | 中止当前任务，立即处理这条 |

  同一会话内严格串行；不同会话并发，全局上限 `[gateway] max_concurrent_runs = 4`。
- **鉴权**：`coloop init`（或首次 `gateway start`）生成随机 token 写入 `coloop.toml`（权限 0600）。WS 首帧必须是带 token 的 `connect`，用 `hmac.compare_digest` 校验，错误 token 返回 `unauthorized` 并以 4401 关闭。控制台链接把 token 放在 URL **片段**（`#token=…`，不会发给服务器或写进日志），页面加载后立即移入 sessionStorage 并从地址栏删除。默认只监听回环地址；绑定其他地址会给出警告。
- **断线重连**：事件不重放；控制台自动指数退避重连，连上后重新拉取会话列表与当前会话状态（含待处理审批）。
- **优雅关闭**：停止接受新消息，正在跑的任务最多再给 10 秒，然后中止；等待审批中的任务按拒绝处理。
- **协议**：JSON 文本帧 `req` / `res` / `event`（v1），定义在 `src/coloop/gateway/protocol.py`，前端镜像在 `frontend/src/api/protocol.ts`，测试会检查两边方法名一致。

前端开发：

```bash
coloop gateway start                     # 后端 :18790
cd frontend && npm install && npm run dev  # Vite :5173，/ws 与 /api 代理到 18790（COLOOP_GATEWAY 可改）
npm run typecheck && npm test            # vue-tsc + vitest
npm run build                            # 产物写入 src/coloop/web/dist，由 Gateway 同源托管并打进 wheel
```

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

## 长期记忆

记忆是 `~/.coloop/memory/` 下人类可读的 Markdown 文件，可以直接编辑（按修改时间自动重新读取）：

| 文件 | 内容 | 何时给模型 |
|---|---|---|
| `USER.md` | 你的偏好与画像（≤ 4000 字符） | 每个会话开始时注入系统提示 |
| `MEMORY.md` | 项目事实、决定、环境信息（≤ 8000 字符） | 每个会话开始时注入系统提示 |
| `daily/YYYY-MM-DD.md` | 当天的工作笔记 | 不注入，模型用 `memory_search` 检索 |

- 对它说“记住……”，模型会调用 `memory_write` 保存；**下一个会话**自动带上（同一会话内注入的快照保持不变，利于提示缓存；压缩后刷新）。
- 每条记忆是一行列表项，元数据写在行尾的 HTML 注释里：

  ```
  - 偏好黑色主题（dark theme） <!-- origin: owner --> <!-- importance: 7 --> <!-- trigger: 主题, theme --> <!-- created: 2026-12-26 -->
  ```
- **来源（provenance）由运行时决定，不由文本决定**：`owner` = 你亲口说的；`agent` = 模型推断；`untrusted` = 本轮用过网络工具（如 `web_fetch`）后写入的。`untrusted` 条目在提示里标注「（来源：不可信内容）」、检索降权，不会被当作指令。内容里的 `<!-- -->` 会被剥掉，无法伪造来源。
- 文件满了会拒绝写入，并要求模型先合并或删除旧条目。
- 触发词：你的消息命中某条记忆的 trigger 时（英文整词、中文子串），该条会作为隐藏上下文附在本轮消息后（每轮最多 3 条，只附加未在快照里的条目，不写入对话记录）。
- `memory_search` 打分 = BM25 相关度（中文按二字切词）× 时效（30 天半衰期）× 重要度/5，`untrusted` ×0.5。

## Skills

技能是一个含 `SKILL.md` 的目录（可带 `scripts/`、`references/`）：

```markdown
---
name: commit-msg
description: 按团队规范撰写 git 提交信息。用户要求写 commit message 时使用。
requires_tools: [exec]     # 可选：缺少这些工具时隐藏该技能
---
# 正文：步骤、规范、示例……
```

- 加载位置（优先级从高到低，同名高优先级覆盖低优先级）：`<工作区>/.coloop/skills/`、`<工作区>/skills/` → `~/.coloop/skills/` → `~/.coloop/skills/learned/` → 内置（目前有 `write-skill`，说明如何写技能）。
- 渐进披露：系统提示里只放 `- 名称: 描述` 索引；模型需要时调用 `skill_view(name)` 读全文，`skill_view(name, file=...)` 读附带文件。
- 新放进去的技能从**下一个会话**生效；在 chat 里输入 `/skills` 可立即重新扫描。
- `skill_manage`（创建/修改/删除 learned 技能，每次变更留历史版本）默认关闭，需在配置里设 `[skills] workshop = true`；本轮用过网络工具时拒绝创建/修改。

## 其他 agent 工具

| 工具 | 说明 |
|---|---|
| `session_search` | 检索所有历史会话的原始记录（含已被压缩的部分）；多个关键词同时命中；自动排除当前这条提问 |
| `todo` | 多步任务的清单，chat 中显示为 ☐ / ◐ / ☑ |
| `clarify` | 向你提问并等待回答（有选项时弹选择器，可选“其他…”自己输入）；`coloop run` 非交互时让模型自行假设并说明 |

## 定时任务（Cron）

- 调度表达式：5 段 cron（`*/5 * * * *`）、`@daily` / `@hourly` 等别名、`every 30m` / `every 2h`、一次性 `@once 2026-12-31T09:00`；可加 `--tz Asia/Shanghai`。
- 可在对话里让 agent 自己建（工具 `cron_add` / `cron_list` / `cron_remove`；本轮读过网络内容时拒绝建任务，防注入），或用 `coloop cron add`。
- 任务只在 `coloop gateway start` 运行时执行：每 15 s 检查一次；Gateway 停机期间错过的多次只补跑一次；上一次没跑完不会重入；单次超时 900 s。
- 每次运行默认用新会话（`--persistent` 则沿用同一会话），结果记录在 `cron_runs`，`-d webhook:default` / `-d telegram:<chat>` 把结果推送到通道。Web 控制台“定时”页可新建、启停、删除、立即运行并查看最近结果。

## 子智能体（`delegate_task`）

- 模型可用 `delegate_task` 把多个独立子任务交给子智能体并行完成，每个子智能体有独立会话（`kind=subagent`）和精简上下文，只把最终结论交回父任务。
- 限制：嵌套深度 2、单次并行 4、全局并发 8、每个子任务最多 15 轮、超时 600 s；子智能体的权限模式不会比父任务更宽。
- 子智能体的工具调用以子卡片流式显示在父对话中；子任务触发的审批会出现在**父会话**（摘要前缀 `[子任务]`），由你在原对话里批准。

## 插件

插件是一个目录 `<name>/plugin.py`，声明 `NAME`、`VERSION`、`REQUIRES_COLOOP`，实现 `setup(api)`。加载顺序：Python entry points（组 `coloop.plugins`）→ `~/.coloop/plugins/` → `<workspace>/.coloop/plugins/`，同名以先加载者为准；单个插件出错不影响其他插件，半注册的工具会回滚。

- `api.register_tool` / `register_provider` / `register_channel` / `register_web_search`，`api.on(hook, fn)` 挂钩子：`before_model_resolve`、`before_prompt_build`、`before_tool_call`（可拦截或改参数）、`after_tool_call`、`message_received`、`message_sending`、`agent_end`、`session_start/end`、`gateway_start/stop`。
- 未列入 `[plugins] trusted` 的插件工具一律按 `external` 能力处理（需审批）；默认不允许覆盖内置工具。
- 示例：`cp -r examples/plugins/hello-time ~/.coloop/plugins/`（`world_clock` 工具、提示词钩子、命令拦截钩子），再 `coloop plugin list` 查看。

```toml
[plugins]
trusted = ["hello-time"]
# only = ["hello-time"]  disabled = []  allow_tool_override = false

[plugins.config.hello-time]
block_commands = ["shutdown"]
```

## 通道（Telegram / Webhook / 企业微信）

通道随 Gateway 启动，每个对端一个独立会话（`ch-<channel>-<peer>`），回复流式编辑（Telegram）或在结束时推送（Webhook）。需要审批时，Telegram 弹出按钮；其他通道用文字回答：“允许”“允许执行”“同意”“ok”等（忽略标点）放行，含否定词或意思不明确的一律视为拒绝，并回一条“已允许 / 已拒绝（收到的回复：…）”确认。

```toml
[channels.telegram]
enabled = true
token_env = "TELEGRAM_BOT_TOKEN"
allow_from = ["123456789"]   # 允许的 chat id；为空时新会话会收到 6 位配对码，用 `coloop channels pair CODE` 批准

[channels.webhook]
enabled = true
secret_env = "COLOOP_WEBHOOK_SECRET"          # HMAC-SHA256 密钥（入站校验 + 出站签名）
outbound_url = "https://example.com/coloop"   # 回复与定时结果推送地址
# targets = { ops = "https://example.com/ops" }   # 按 peer 覆盖
```

- 入站：`POST /api/channels/webhook`，body `{"peer_id": "...", "text": "..."}`，头 `X-Coloop-Signature: sha256=<hex>`，返回 202。
- 出站：POST `{"peer_id", "text", "kind", "ts"}`，同样带签名头。
- Telegram 使用长轮询（无需公网地址），网络错误自动退避重试；超过 4096 字自动分段。

### 企业微信（插件 `examples/plugins/wecom`）

走企业微信“智能机器人”的**长连接**模式：Coloop 主动连 `wss://openws.work.weixin.qq.com`，不需要公网地址，也不用处理消息加解密。

1. 企业微信管理后台创建智能机器人 → 开启「API 模式」→ 连接方式选「长连接」，拿到 Bot ID 与 Secret（切到长连接后原来的回调 URL 会失效）。
2. 安装并配置：

```bash
cp -r examples/plugins/wecom ~/.coloop/plugins/
export WECOM_BOT_ID=... WECOM_BOT_SECRET=...
coloop plugin list            # 应显示 wecom loaded · channels: wecom
coloop gateway start
```

```toml
[plugins.config.wecom]
allow_from = ["zhangsan"]     # 允许的 userid；["*"] = 所有能看到机器人的人；为空时新用户收到配对码
welcome = "你好，我是 Coloop"   # 用户打开单聊时的欢迎语（可选）
edit_interval_s = 2.5          # 流式刷新最小间隔（平台限制每个会话 30 条/分钟）
```

- 单聊的会话键是 `ch-wecom-<userid>`，群聊（@机器人）是 `ch-wecom-<chatid>`，群里的 @ 前缀会去掉；引用的消息以 `>` 引文附在前面；语音按转写文字处理，图片/文件暂不支持。
- 模型的思考过程放在 `<think>` 块里随流式滚动显示（只显示最近约 600 字节，使思考区保持在 300px 左右高度，可用 `thinking_tail_bytes` 调整，`show_thinking = false` 关闭）；答完后思考块折叠，并附“已完成思考，用时 N 秒”。有工具调用时只保留最后一轮的思考。
- 收到消息先显示“思考中…”，回答在同一条消息里流式更新，结束时只发一次 `finish`；超过 20480 字节自动分条；单条流超过平台的 10 分钟上限时，最终答案另起一条发送。
- 新用户的配对码用 `coloop channels pair CODE --channel wecom` 批准；审批用文字回答（同上）。
- 定时任务推送：`coloop cron add ... -d wecom:<userid>`（或 `wecom:<chatid>`），走主动推送 `aibot_send_msg`。
- 心跳每 30 秒一次，断线指数退避重连；凭证错误或同一机器人在别处登录（被挤下线）时停止重连，避免与另一个实例互踢。

其他相关配置（括号内为默认值）：`[cron] enabled tick_s(15) run_timeout_s(900)`，`[subagents] enabled max_depth(2) max_parallel(4) max_global(8) max_turns(15) timeout_s(600)`。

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

## 内置工具（文件 / 命令 / 网络）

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
├── coloop.toml   # 配置（含 gateway token，权限 0600）
├── gateway.json  # 运行中 Gateway 的 pid / 地址
├── state.db      # 会话、消息（含全文索引）、运行记录、压缩摘要、审计账本、定时任务与运行记录
├── history       # chat 输入历史（prompt_toolkit）
├── memory/       # USER.md、MEMORY.md、daily/YYYY-MM-DD.md
├── skills/       # 个人技能；learned/ 为 skill_manage 写入（含 .history 版本）
└── plugins/      # 个人插件：<name>/plugin.py
```

## 开发

```bash
uv sync
uv run pytest -q              # 439 项测试（全离线，FakeProvider + mock HTTP + 本地 uvicorn；自动隔离 COLOOP_HOME）
uv run ruff check src tests
uv run coloop --help
```

项目结构：

```
src/coloop/
├── cli.py            # init / run / chat / gateway / dashboard / sessions / audit / cron / plugin / channels
├── gateway/          # protocol（帧/事件映射）, runtime（会话队列、审批路由、广播）, app（FastAPI WS + 静态）, server, client
├── config.py paths.py
├── core/             # loop, events, errors, budget, prompt, context, compaction, usage
├── cron/             # schedule（表达式解析）, store, scheduler
├── subagents/        # spawn（delegate_task、SubagentManager 限额）
├── plugins/          # hooks（HookBus）, api（PluginAPI）, loader（发现 / 版本 / 隔离）
├── channels/         # base, webhook（HMAC）, telegram（长轮询 / 配对）, router（对端会话 / 审批 / 推送）
├── llm/              # base(FakeProvider), openai_compat, anthropic, ollama, providers, router, tokens
├── memory/           # store（MEMORY/USER/daily、来源、检索、触发词）
├── skills/           # loader（SKILL.md、多来源优先级）, builtin/
├── security/         # rules（命令分析）, policy（模式 × 能力 → 允许/拒绝/询问）
├── sessions/         # db（schema + 迁移）, repo（SessionStore）
├── tools/            # base(@tool), registry, executor, approval, builtin/{files,shell,web,memory,skills,agent,cron_tool}
├── tui/              # repl, remote（--remote 客户端）, banner, widgets（命令菜单 / 选择器）
└── web/dist/         # 构建好的 Vue 控制台（npm run build 生成）
frontend/             # Vue 3 + TypeScript + Vite + Pinia + vue-router 源码与 vitest 测试
tests/                # pytest，FakeProvider 驱动，无网络
```

新增工具：用 `@tool(name=..., description=..., capability="read|write|exec|network")` 装饰 `async def fn(ctx: ToolContext, args: BaseModel) -> str`，然后在 `tools/builtin/__init__.py` 的 `register_all()` 里 `registry.register(fn)`。

## 当前阶段与限制（M4）

- 规则引擎只管“写/删/提权”类危险；`exec` **读取**工作区外的文件（如 `cat ~/.zshrc`）在 `auto` 模式下不拦截。需要更严格时用 `ask` 模式。
- 规则是静态模式匹配，不是沙箱：脚本内部的危险操作（如 `python cleanup.py` 里删文件）无法识别。
- “不可信”只按本轮是否调用了 network 能力的工具判断；用 `exec` 跑 `curl` 取回的内容不会被识别为网络来源。
- 记忆检索是关键词打分，没有向量语义检索；“回溯词触发的 LLM 检索”留到后续阶段。
- Gateway 只服务一个工作区（`-w`），所有会话共用它；多工作区、远程访问的 TLS/可信代理留到后续阶段。
- 权限模式与模型是 Gateway 级设置（权限可按会话覆盖，下一次运行生效）；`/model` 在远程模式下会影响所有客户端。
- Web 控制台的 Markdown 只支持常用子集（标题、列表、代码、粗斜体、链接），表格等按普通文本显示。
- Telegram / 企业微信的配对批准只保存在内存中，Gateway 重启后需重新配对；长期允许请写进 `allow_from`。
- 企业微信插件已在真实账号上验证过单聊（配对、欢迎语、流式回复、文字审批、定时推送）；群聊 @、超长分条和断线重连只在本地模拟服务端测试过。审批暂用文字回复，没有用模板卡片按钮。
- 插件与 Gateway 同进程运行，没有沙箱；“不可信插件工具需审批”只约束工具调用，不约束插件自身的 `setup` 代码。只安装你信任的插件。
- Webhook 回复在整轮结束后一次性推送，不做流式。
- 子智能体与父任务共用同一个工作区，并行写同一文件时没有锁。
- `web_fetch` 为简单 HTML 转文本，无 JS 渲染。

## 许可证

MIT
