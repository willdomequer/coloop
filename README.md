# Coloop

Coloop 是一个个人 AI 智能体运行时

![](docs/img/welcome.png)
![](docs/img/2027-new-year.png)

核心是一个 Agent Loop + 工具系统：CLI 可内嵌运行，也可连接常驻 Gateway（WebSocket 协议 + Vue 3 Web 控制台，多客户端共享会话、会话队列四模式）；SQLite 会话持久化、危险命令审批与硬红线拦截、上下文 checkpoint 压缩、Anthropic/Ollama/OpenAI 兼容适配、跨会话长期记忆（带来源标记）、Skills、历史会话检索、任务清单与向用户提问；定时任务（Cron）、并行子智能体、插件系统（工具 / Provider / 通道 / 钩子）、Telegram / Webhook / 企业微信通道。

## 环境要求

- JDK **25**（开发用 TencentKona 25.0.5.1；需要 `java.net.http.WebSocket`、虚拟线程、FFM）
- Maven 由项目自带的 `./mvnw`（3.9.11）提供；`.mvn/settings.xml` 固定从 Maven Central 解析依赖（在根目录或 `backend/` 下执行都可以）
- 一个模型 API key（默认模型为混元 hy4；本地 Ollama 无需 key）

## 目录结构

```
coloop-java/
├── pom.xml          根聚合工程（modules: backend）
├── mvnw, .mvn/      Maven Wrapper 与项目级 settings
├── backend/         Spring Boot 后端 + 终端 CLI（pom.xml、src/main、src/test）
├── frontend/        Vue 3 Web 控制台（构建产物输出到 backend/src/main/resources/static）
├── plugins/         示例插件（hello-time）
└── docs/img/        品牌图片：coloop-logo.svg（横版主标，浅色背景）、coloop-logo-reversed.svg（反白主标，深色背景）、coloop-icon.svg（应用图标）、coloop-favicon.svg（32px 站点图标）
```

## 构建与运行

```bash
./mvnw -B package            # 运行 218 个测试并打出 backend/target/coloop.jar（约 39 MB，可执行 jar）
./mvnw -B -o test            # 仅跑测试（离线）
java -jar backend/target/coloop.jar --help
```

也可以 `./mvnw -pl backend spring-boot:run`，但 CLI 参数需用 `-Dspring-boot.run.arguments` 传；直接用 `java -jar` 更简单。jar 的 `MANIFEST.MF` 已声明 `Enable-Native-Access: ALL-UNNAMED`（JLine 访问终端需要），无需额外 `--enable-native-access`。

Web 控制台（Vue 3 + TypeScript）源码在 `frontend/`（从 python 分支复制，协议兼容）：

```bash
cd frontend && npm ci && npm run build     # 产物输出到 backend/src/main/resources/static（不提交，打包时打进 jar）
npm test                                   # vitest，20 个用例
```

## 快速开始

```bash
# 1. 初始化：创建 ~/.coloop-java 与默认配置（含随机 gateway token）
java -jar backend/target/coloop.jar init

# 2. 配置模型 key（默认混元 hy4；key 只放在环境变量里）
export HY_API_KEY=...
export HK_API_BASE=...
# 也可换成其他 provider：OPENAI_API_KEY / OPENROUTER_API_KEY / DEEPSEEK_API_KEY

# 3. 交互式对话
java -jar backend/target/coloop.jar chat

# 4. 单次任务
java -jar backend/target/coloop.jar run "列出当前目录的 java 文件并统计行数"

# 5. 继续上次的对话（同一工作目录）
java -jar backend/target/coloop.jar chat -c
```

`coloop init` 生成的 `~/.coloop-java/coloop.toml`（权限 0600，因为里面有 gateway token）：

```toml
[model]
primary = "hunyuan:hy4"
fallback = []

[permissions]
mode = "auto"              # read_only | ask | auto | full
approval_timeout_s = 300.0
allow = []                 # 永不询问的命令前缀，如 ["rm -rf build", "git push"]

[agent]
max_turns = 100

[context]
compact_threshold = 0.75   # 上下文达到窗口 75% 自动压缩
protect_last_n = 20

[storage]
enabled = true
fts_tokenizer = "trigram"  # FTS5 分词：trigram 支持中文

[memory]
enabled = true
memory_chars = 8000
user_chars = 4000
recall_max = 3

[skills]
enabled = true
workshop = false

[gateway]
bind = "127.0.0.1"
port = 18790
token = "..."              # init 时生成
max_concurrent_runs = 4
collect_window_s = 4.0

[cron]
enabled = true
tick_s = 15.0
run_timeout_s = 900.0

[subagents]
enabled = true
max_depth = 2
max_parallel = 4
max_global = 8
max_turns = 15
timeout_s = 600.0

[plugins]
enabled = true
only = []                  # 只加载这些插件（空 = 全部）
disabled = []
allow_tool_override = false
trusted = []               # 受信任的插件：其工具保留声明的能力；否则一律按 external（需审批）

[plugins.config.hello-time]
# 每个插件自己的配置表

[channels.telegram]
enabled = false
token_env = "TELEGRAM_BOT_TOKEN"
allow_from = []
edit_interval_s = 1.2

[channels.webhook]
enabled = false
secret_env = "COLOOP_WEBHOOK_SECRET"
outbound_url = ""
[channels.webhook.targets]
# ops = "https://example.com/ops"

[channels.wecom]
enabled = false
bot_id_env = "WECOM_BOT_ID"
secret_env = "WECOM_BOT_SECRET"
allow_from = []            # userid；["*"] = 所有人；空 = 配对码
welcome = ""
edit_interval_s = 2.5
thinking_text = "思考中…"
show_thinking = true
thinking_tail_bytes = 600
```

## 命令

| 命令 | 说明 |
|---|---|
| `coloop init [--model SPEC] [--force]` | 创建 `~/.coloop-java` 与默认配置；`--force` 覆盖 |
| `coloop chat [-w DIR] [-m SPEC] [-c] [--resume=ID] [-p MODE]` | 交互式 REPL；对话自动保存 |
| `coloop run "任务" [-w DIR] [-m SPEC] [--json] [-y] [-p MODE] [-c] [-s ID]` | 单次执行并打印结果 |
| `coloop gateway start [-w DIR] [--host H] [--port P] [--model SPEC] [--open] [-v]` | 前台运行常驻网关（WS + Web 控制台），Ctrl+C/SIGTERM 优雅退出（先排空正在运行的轮次） |
| `coloop gateway status` / `coloop gateway stop` | 查看状态（在线客户端、运行中的会话）/ 停止（SIGTERM，最多等 20 秒） |
| `coloop dashboard [--no-open]` | 打印并打开带 token 的控制台链接 |
| `coloop chat --remote [--url WS] [--resume=ID]` | 同样的终端界面，经 Gateway 的 WebSocket 驱动 |
| `coloop sessions [-n N] [-w DIR]` | 列出已保存的会话（最新在前） |
| `coloop audit [-n N]` | 审计账本：工具调用、审批结果、策略拒绝（不含命令内容） |
| `coloop cron list` / `add SCHEDULE PROMPT [-n NAME] [--tz TZ] [-d channel:peer] [-m SPEC] [--skill S] [--persistent]` | 管理定时任务（由运行中的网关执行） |
| `coloop cron remove ID` / `enable ID [--off]` / `run ID` / `logs ID` | 删除、启停、立即在本进程跑一次、查看最近运行 |
| `coloop plugin list [-w DIR]` | 发现并加载插件，显示注册的工具 / Provider / 通道 / 钩子 |
| `coloop channels list` / `coloop channels pair CODE [--channel wecom]` | 查看运行中网关的通道与待批准配对码 / 批准配对 |
| `coloop version` | 打印版本 |

常用选项：

- `-w, --workspace DIR`：工作目录，默认当前目录。文件工具限制在该目录内，`exec` 以它为 cwd。
- `-m, --model SPEC`：覆盖模型，`provider:model`，如 `openai:gpt-4o`、`openrouter:deepseek/deepseek-chat`、`ollama:qwen2.5`。
- `--json`：每行一个事件 JSON（`kind` 为 snake_case 事件名：`run_started`、`tool_started`、`tool_finished`、`message_delta`、`context_compacted`、`run_finished`、`subagent_event` 等）。
- `-c, --continue`：继续该工作目录下最近的会话；`-s, --session ID`：按会话 ID（可用前缀）继续。
- `-p, --permission-mode MODE`：本次的权限模式。
- `-y, --yes`（仅 `run`）：自动批准需确认的命令；硬红线仍拒绝。不加时 `run` 遇到需确认的命令一律拒绝并提示。

## 斜杠命令（`coloop chat`）

输入 `/` 立即弹出命令菜单（Tab 补全、Tab/Enter 接受）；`/mo` 这类前缀回车会解析为第一个匹配的命令。

| 命令 | 说明 |
|---|---|
| `/model [名称\|编号\|provider:model] [--default]` | 模型选择器 / 切换模型；`--default` 写入配置 |
| `/permissions [模式] [--default]` | 权限模式选择器 / 切换 |
| `/resume [会话ID前缀]` | 恢复历史会话（选择器列出最近 20 个），恢复转录、压缩摘要与用量 |
| `/compact [要求]` | 手动压缩上下文，可附加摘要要求 |
| `/usage` | 模型、会话、权限模式、运行/轮次、token 用量、上下文占用、压缩次数 |
| `/memory [forget untrusted\|agent\|owner]` | 查看长期记忆与来源统计 / 按来源删除 |
| `/skills` | 重新扫描并列出技能（新增技能从下一条消息起可用） |
| `/new`、`/help`、`/exit` | 新会话、帮助、退出 |

交互细节：输入框上下各一条分隔线，提示（模型 · 权限模式 · 按键）嵌在分隔线上方；回车后输入框擦除并回显消息。空行按一次 Ctrl+D 提示 `Press ctrl + D again to exit`，再按一次退出；运行中按 **Esc** 或 **Ctrl+C** 中断当前任务；危险命令弹出行内选择器（↑↓ / j k / 1–9，Enter 确认，Esc 取消）。退出时打印 CodeBuddy 风格汇总（API/墙钟耗时、代码增删行数、按模型的 token 用量、恢复会话的命令）。输入历史保存到 `~/.coloop-java/history`（JLine 格式）。

## Gateway 与 Web 控制台

```bash
java -jar backend/target/coloop.jar gateway start -w ~/proj --open
#  WebSocket: ws://127.0.0.1:18790/ws    健康检查: GET /api/health
#  Web 控制台: http://127.0.0.1:18790/#token=<gateway token>
```

- 运行信息（pid/host/port）写在 `~/.coloop-java/gateway.json`，`status`/`stop`/`dashboard`/`channels`/`chat --remote` 靠它找到网关；优雅退出时自动清理。
- `chat --remote` 的 token 取 `COLOOP_GATEWAY_TOKEN` 环境变量或配置文件。
- 协议 v1：JSON 帧 `connect / req / res / event`，方法与事件名与 Python 版相同（`chat.send`、`chat.history`、`sessions.list`、`agent.wait`、`approval.respond`、`clarify.respond`、`config.get/set`、`models.list`、`cron.*`、`memory.*`、`skills.*`、`plugins.list`、`channels.list/pair`、`status` 等）。
- 会话队列模式：`followup`（排队）、`collect`（窗口内合并）、`steer`（注入当前运行的下一个安全点；若已在最后一轮之后到达，会成为下一轮而不是丢失）、`interrupt`（中断当前并优先执行）。
- 非回环地址监听时给出告警；`--open` 用系统浏览器打开带 token 的控制台链接。
- 路由均为薄 controller，业务逻辑在 `gateway.service` / `gateway.rpc` 中。

## 安全：权限模式与审批

| 模式 | 说明 |
|---|---|
| `read_only` | 只读：禁止写文件与执行命令 |
| `ask` | 每条命令都需确认 |
| `auto`（默认） | 普通命令直接执行，危险命令需确认 |
| `full` | 除硬红线外全部放行 |

- 命令规则（`security.CommandRules`）按同样的规则集判定允许 / 需确认 / 拒绝（硬红线如 `rm -rf /`、`mkfs`、`dd of=/dev/sd*`、`shutdown` 等在任何模式下都拒绝，不可被 `--yes` 覆盖）。
- 审批选项：允许本次（`allow_once`）、本会话内允许同类（`allow_session`，按规则去重）、拒绝（`deny`）。无人应答超过 `approval_timeout_s` 按拒绝处理；连续拒绝有熔断。
- 通道（Telegram / Webhook / 企业微信）里的审批：Telegram 用内联按钮；文字通道回复“允许 / 同意 / OK …”即允许（取反或含糊的回复一律拒绝）。
- 所有工具调用与审批结果写入 `audit` 表（`coloop audit`）。
- 子智能体的权限取父级与 `ask` 中更严者（`PermissionPolicy.stricter`），其审批在根会话上弹出。

## 长期记忆

- 文件存储：`~/.coloop-java/memory/USER.md`（用户画像）、`MEMORY.md`（长期知识）、`daily/YYYY-MM-DD.md`（当日笔记）；元数据写在行尾 HTML 注释里（`origin`、`importance`、`trigger`、`created`）。
- 来源（provenance）：`owner`（用户明说）、`agent`（模型推断）、`untrusted`（本轮用过网络工具后写入的，提示词中标为不可信并降权）。
- 搜索：BM25 × 时间衰减（30 天半衰期）× 重要度，untrusted × 0.5；中文按 bigram 分词。
- 触发词召回：消息命中触发词（英文整词、中文子串）时，把对应记忆作为隐藏上下文附在消息后（不写入转录）。
- 工具：`memory_write`（add/replace/remove）、`memory_read`、`memory_search`；`/memory forget <来源>` 按来源清理。
- 每个会话首次运行时拍快照注入系统提示词，压缩后刷新。

## Skills

- 目录：`<工作区>/.coloop/skills/`、`<工作区>/skills/` → `~/.coloop-java/skills/` → `~/.coloop-java/skills/learned/` → 内置（classpath `skills/*/SKILL.md`，含 `write-skill`）→ 插件目录；先找到的同名技能遮蔽后面的。
- `SKILL.md` 前置元数据：`name`、`description`、`version`、`requires_tools`（缺少所需工具时不可用并从索引隐藏）、`triggers`。
- 渐进式披露：提示词里只放索引；模型用 `skill_view(name[, file])` 读正文和附带文件（禁止路径穿越）。
- `[skills] workshop = true` 时开放 `skill_manage`（create / patch / delete，历史版本保存在 `learned/.history/<name>/`）；用过网络工具的那一轮拒绝创建 / 修改。

## 其他 agent 工具

- `session_search`：检索历史会话（FTS5 trigram + LIKE 兜底，命中词用 `« »` 高亮），可按 `scope=all|current|others`。
- `todo`：任务清单（提示词中可见，REPL 中渲染为 ☐ / ◐ / ☑）。
- `clarify`：向用户提问并给选项（CLI 选择器 / 网关事件 / 通道回复“无答案”）。
- `delegate_task`：并行子智能体（见下节）。

## 定时任务（Cron）

- 表达式：5 段 cron（`0 9 * * 1-5`，支持 `sat`、`7=周日`）、`@daily` / `@hourly` / `@weekly` / `@monthly`、`@once 2026-12-31T09:00+08:00`、`every 30m`（最小 1 分钟）。
- 支持 `timezone`；在独立会话 `cron-<jobId>-<随机>`（`session_mode=persistent` 时为固定会话，跨运行保留历史）中执行，`kind=cron`。
- 调度器每 `tick_s` 检查一次：错过多次（如休眠）合并为一次补跑并记录 `missed`；同一任务不会重叠运行；单次任务跑完后自动停用。
- 结果保存在 `cron_runs`（`coloop cron logs ID`），可 `delivery = {channel, peer_id}` 投递到通道（或 agent 用 `deliver_to="webhook:ops"`）。
- agent 工具：`cron_add`、`cron_list`、`cron_remove`（用过网络工具的那一轮拒绝创建）。

## 子智能体（`delegate_task`）

- 每个子任务一个隔离会话（`kind=subagent`，`key=parent:<父会话>`），空历史、独立预算，共享父级的路由器 / 存储 / 记忆 / 审批。
- 限制：深度 `max_depth`（到达后移除 `delegate_task`；始终移除 `clarify`）、每次调用并发 `max_parallel`、进程级 `max_global`、单任务超时 `timeout_s`。
- 子事件以 `SubagentEvent` 转发（带 `depth`、`task_index`、`parent_run_id`），CLI 渲染为缩进树；用量汇总到父级。

## 插件

- SPI：`com.coloop.plugin.ColoopPlugin`（`name/version/description/requires_coloop/setup(PluginApi)`），用 `ServiceLoader` 发现：
  - classpath 上的实现；
  - `~/.coloop-java/plugins/*.jar`、`<工作区>/.coloop/plugins/*.jar`（jar 内 `META-INF/services/com.coloop.plugin.ColoopPlugin`）。同名时私人目录优先于工作区。
- `PluginApi`：`registerTool`（未列入 `trusted` 的插件，其工具一律包装为 `external` 能力——需审批；`allow_tool_override` 控制能否覆盖已有工具名）、`registerProvider`（`<prefix>:<model>`）、`registerChannel`、`on(hook, handler)`、`config`、`log`。
- 钩子：`before_model_resolve`、`before_prompt_build`、`before_tool_call`（可 block 或改参数）、`after_tool_call`（可改结果）、`message_received` / `message_sending`、`agent_end`、`session_start/end`、`gateway_start/stop`。钩子抛异常只记录，不影响运行。
- 插件加载失败（版本不符、setup 抛异常、工具名冲突）只影响它自己，半注册的工具会回滚。
- 示例：`plugins/hello-time` —— 一个 `world_clock` 工具、一个提示词追加钩子和一个命令拦截钩子：

```bash
plugins/hello-time/build.sh                   # 未编译过后端时会先执行 ./mvnw -pl backend compile；产物装到 ~/.coloop-java/plugins/hello-time.jar
# coloop.toml:
# [plugins] trusted = ["hello-time"]
# [plugins.config.hello-time] default_zones = ["Asia/Shanghai"]  block_commands = ["shutdown"]
java -jar backend/target/coloop.jar plugin list
```

## 通道（Telegram / Webhook / 企业微信）

网关启动时按 `[channels]` 配置加载已启用的通道（凭据从环境变量读，缺失则给出警告并跳过）：

| 通道 | 配置 | 说明 |
|---|---|---|
| Telegram | `TELEGRAM_BOT_TOKEN` | 长轮询；`allow_from` 之外的人收到 6 位配对码，`coloop channels pair CODE` 批准；流式回复原地编辑（4096 字符分段）；审批用内联按钮 |
| Webhook | `COLOOP_WEBHOOK_SECRET` | `POST /api/channels/webhook`，请求体 `{"peer_id","text"}`，头 `X-Coloop-Signature: sha256=<hex>`（HMAC-SHA256）；回复 `POST` 到 `outbound_url`（或 `targets[peer]`）；审批用文字回复 |
| 企业微信 | `WECOM_BOT_ID` + `WECOM_BOT_SECRET` | 内置的智能机器人长连接（`aibot_subscribe`），心跳、断线重连、凭据错误停止重试、被其他连接顶替后停止；群聊 @ 提及去掉、`msgid` 去重；流式回复显示 `<think>` 思考过程（滚动、完成后折叠并显示耗时，高度由 `thinking_tail_bytes` 控制）；主动推送 `aibot_send_msg` 按字节分段；`allow_from` 可填 userid 或 `["*"]`，空则配对 |

- 每个外部会话映射到一个网关会话 `ch-<channel>-<peer>`；每个 run 的回复用一条消息流式更新（支持编辑的通道），不支持编辑的通道在结束时发送一次。
- 通道里发送 `/new`（重置会话）、`/stop`（中断当前运行）。
- 同一企业微信机器人只允许一个长连接，本地测试网关用完请 `gateway stop`。

## 会话持久化与上下文压缩

- SQLite `~/.coloop-java/state.db`（WAL、外键、`busy_timeout=5000`），表：`sessions`、`messages`（+ FTS5）、`runs`、`compactions`、`runs_audit`、`cron_jobs`、`cron_runs`。schema 由 `SchemaService` 启动时迁移（`db/schema-v1.sql`、`schema-v2.sql`），FTS 分词器优先 trigram（探测后回退 unicode61）。
- 持久化层为 MyBatis + XML mapper（`backend/src/main/resources/mapper/*.xml`）。
- 连接池为单连接 HikariCP（`maximumPoolSize=1`）：SQLite 单写者；不同线程 / 事务独占借用连接，语句不会交错；WAL + busy_timeout 让 CLI 与网关可同时访问同一文件。
- 上下文接近窗口阈值时自动压缩：较早的消息经模型总结为 checkpoint（覆盖到某个序号），最近 `protect_last_n` 条保留；摘要不缩小上下文则放弃；超限时再用裁剪兜底；`/compact` 可手动触发。
- 启动/恢复会话时按会话恢复转录、最新 checkpoint 与用量汇总。

## 切换模型（`/model`）

- `/model` 列出当前 provider 的模型（在线获取，失败回退内置目录；合并 `fallback`），交互式下用行内选择器挑选。
- `/model <编号>`、`/model <模型名>`（同 provider）、`/model provider:model`（可跨 provider）；加 `--default` 写入配置。
- 切换只替换主模型，备用模型与当前会话上下文保留；补全菜单里 `/model <前缀>` 会提示该 provider 的模型 id。

## 模型 Provider

| 前缀 | 说明 | 环境变量 |
|---|---|---|
| `hunyuan:` | 混元（OpenAI 兼容 SSE；默认 `hy4`） | `HY_API_KEY`、`HK_API_BASE` |
| `openai:` / `openrouter:` / `deepseek:` | OpenAI 兼容 | `OPENAI_API_KEY` / `OPENROUTER_API_KEY` / `DEEPSEEK_API_KEY`（及对应 `*_BASE_URL`） |
| `anthropic:` | Messages API | `ANTHROPIC_API_KEY` |
| `ollama:` | 本地 Ollama（`/api/chat`） | 无（`OLLAMA_HOST` 可选） |
| `fake:` | 脚本化的离线 provider（测试用） | — |

- 路由（`ModelRouter`）带重试 / 退避 / 备用模型回退；错误的 API key 不重试，可重试错误（429/5xx/网络）按指数退避，主模型全部失败后依次尝试 `fallback`。
- 插件可注册新前缀。

## 内置工具（文件 / 命令 / 网络）

- `read_file`、`write_file`、`edit_file`（工作区内，按行号 / 文本替换；写操作记录增删行数用于退出汇总）。
- `exec`（`/bin/sh -c`，工作区为 cwd，清理环境变量，超时后连同子进程一起终止；输出截断）。
- `web_fetch`（SSRF 防护：只允许 http/https，拒绝内网 / 回环 / 链路本地地址；超时与大小限制）。
- 可并行的只读 / 网络工具按批并行（虚拟线程），写 / 执行类串行；每个工具声明 `capability`、超时、最大结果长度。

## 配置与状态目录

`~/.coloop-java/`（`COLOOP_HOME` 可覆盖）：

```
coloop.toml          配置（0600）
state.db             SQLite（+ -wal / -shm）
gateway.json         运行中网关的 pid/host/port
history              REPL 输入历史（JLine 格式）
memory/USER.md       用户画像
memory/MEMORY.md     长期知识
memory/daily/*.md    每日笔记
skills/<name>/SKILL.md   个人技能（learned/ 下为 agent 学到的）
plugins/*.jar        个人插件
```

系统属性：`-Dcoloop.home=...`（同 `COLOOP_HOME`）、`-Dcoloop.db=...`（覆盖 state.db 路径）。

## 代码结构

```
com.coloop
├── ColoopApplication        入口 → ColoopCli
├── cli                      picocli 命令 + JLine REPL
│   ├── command/             run / chat / gateway / cron / plugin / channels / sessions / audit / init
│   ├── repl/                Repl、RemoteRepl、InputBox、Picker、EscWatcher、Banner、ExitSummary、Screen
│   └── term/Ansi            颜色与 CJK 宽度
├── config                   ColoopConfig、ConfigService(TOML)、PersistenceConfig(SQLite/Hikari)、GatewayConfiguration
├── llm/{model,provider}     LlmEvent、ChatRequest、Provider 实现、ModelRouter、ModelSpec、ProviderFactory
├── agent/{event,model,service}  RunEvent、RunContext、UsageMeter、PromptBuilder、CompactionService、AgentLoop
├── tool/{core,builtin}      Tool、ToolSpec、Schemas、ToolRegistry、ToolExecutor；FileTools、ShellTool、WebFetchTool、AgentTools
├── security                 CommandRules、PermissionPolicy、ApprovalService、ApprovalRequest
├── session/{model,mapper,service,tool}  SessionService、SchemaService、SessionSearchTool
├── audit/{model,mapper,service}
├── memory/{model,service,tool}
├── skill/{model,service,tool}
├── cron/{model,mapper,service,tool}     Schedule、CronService、CronScheduler、CronTools
├── subagent                 SubagentService、DelegateTaskTool
├── plugin                   ColoopPlugin SPI、PluginApi、HookBus、PluginService
├── channel/{core,webhook,telegram,wecom}  ChannelRouter、WebhookChannel、TelegramChannel、WecomChannel
├── gateway
│   ├── protocol             Protocol v1（方法与事件名、agentPayload）
│   ├── service              GatewayService（会话队列 / 审批 / 状态）、GatewayProcess（pid / token / stop）、GatewayHttpService、ConsoleService
│   ├── rpc                  RpcDispatcher、ChatRpc、KnowledgeRpc、CronRpc、ExtensionRpc
│   ├── ws / controller      GatewaySocketHandler、GatewayController、ConsoleController
│   └── client               GatewayClient
└── app                      AgentRuntime（装配 AgentLoop）、GatewayRuntime（网关 + RPC + 通道 + 调度器）
```

分层约定：controller / RPC handler 只做协议转换，逻辑在 service 层；数据访问一律走 MyBatis XML mapper。

## 开发

```bash
./mvnw -B -o test                          # 218 个测试：规则、循环、记忆、技能、cron、子代理、插件、通道(含假企业微信 WS 服务)、网关(含真实 Tomcat + WebSocket)、CLI 纯函数
./mvnw -B -o test -pl backend -Dtest=WecomChannelTest  # 单个测试类
cd frontend && npm test                    # 控制台 20 个测试
```

- 测试内容：`CommandRulesTest`（71 个规则用例，与 Python 版一致）、`AgentLoopTest`（工具调用 / 审批 / 中断 / 压缩 / 重试 / 回退）、`MemoryServiceTest`、`SkillServiceTest`、`CronTest`、`SubagentTest`、`PluginServiceTest`（运行时编译插件 jar 并加载）、`ChannelsTest`（webhook / Telegram 假 Bot API）、`WecomChannelTest`（嵌入式 Tomcat 模拟企业微信长连接）、`GatewayServiceTest`、`GatewayWebSocketTest`（真实 Spring Boot + Tomcat + 客户端）、`CliHelpersTest`。
- 默认 `main` 方法始终走 CLI；`coloop.mode=gateway` 属性开启网关模式（Spring Boot 的 Servlet Web 应用）。
- 示例插件构建：`plugins/hello-time/build.sh`（`javac --release 25` + `jar`）。

## 与 Python 版的差异

- 运行时：Python 3.12 + uv + FastAPI/uvicorn → Java 25 + Spring Boot 4（Tomcat）+ MyBatis + SQLite JDBC（Hikari 单连接）+ JLine + picocli。
- 数据目录：`~/.coloop` → `~/.coloop-java`（两者数据不互通）。
- 插件：Python 模块 → Java jar + `ServiceLoader`（`ColoopPlugin` SPI）；企业微信通道从 Python 插件改为内置通道。
- 控制台：`frontend/` 原样复制，协议 v1 兼容，可继续用 python 分支的构建方式（仅 `vite.config.ts` 的 `outDir` 改为 `backend/src/main/resources/static`）。
- REPL 界面、命令、斜杠命令、配置文件结构与字段名与 Python 版保持一致。

## 许可证

MIT
