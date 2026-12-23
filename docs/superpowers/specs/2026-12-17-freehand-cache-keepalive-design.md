# Freehand 会话保温：设计

> **2026-12-23 起报文已改**：续问器与 Claude 的 mod 一样每次报完整状态（带编号），不再报 `hello / turn / ask / result / ended` 事件，
> 见 `2026-12-16-cache-keepalive-redesign.md` 第 4.6 节。下文里的事件名按「哪一刻报一份状态」理解；挂点位置不变。

> 状态：用户要求（2026-12-17）「让 Freehand 像 Claude Code 那样支持保温；Claude Code 不受影响，代码互不影响，功能保持一致」。
> 前提：保温的规则、状态、按钮、倒计时各家共用（`keepalive/KeepaliveRules.kt`、`CacheKeepaliveService`），
> 各家只提供一个「续问器」和一份接法（`KeepaliveFormat`），见 2026-12-16-cache-keepalive-redesign.md 与阶段四补漏。
> 本设计取代 2026-12-16-agent-adapter-and-freehand-design.md 第 7.8 节「保温：不做」。

## 一、已核实的事实（freehand 0.1.5，源码 + 本机记录）

| 事实 | 来源 |
|---|---|
| 四种接口：openai-responses、openai-chat、anthropic、copilot；只有 anthropic 给请求打 `cache_control: ephemeral`（5 分钟档，不打 1 小时档） | `runtime/providers.py` |
| anthropic 有「零输出续缓存」`Anthropic.keepalive`（`max_tokens: 0`）；这是 Anthropic 的测试能力，不少模型、网关不认，**不采用**（见第三节续法） | `providers.py` |
| 自带保温只在执行长命令期间（`_wait_command` → `_refresh_cache`，默认第 240 秒），只在停在 tool_use 时留下可重放的请求；一轮结束后不续 | `runtime/agent.py` |
| 本机网关（anthropic 接口）上自带保温成功过：30 万 token、输出 0、全部命中，约 0.06 美元 | `~/.freehand/sessions/*/log/journal.jsonl` 的 `cache_keepalive` |
| 每次请求前调 `agent.sending(params, "messages", points)`，发出的是 `params` 加 `mark_cache_points(messages, points)` | `Anthropic.send` |
| 压缩写摘要时 `provider.send(self._summary_request or self, …)`：替身对象 `SummaryRequest` 转发 `sending` 到正式会话，`_compacting` 为真 | `_send_once`、`compaction.py` |
| 一轮 = `Agent.submit`（交互）；新会话、续聊、分叉都经 `Interactive.open(session_dir)` 换一个新的 `Agent` | `ui.py` |
| 换接口 `Agent.switch_api`；同接口换模型只改 `cfg["model"]` | `ui.py` `/model` |
| 压缩成功 `Agent.compact_context` 返回 True | `agent.py` |
| `_SocketTracker(agent)` 进入时把 `agent._set_abort` 换成自己的；在后台线程里拿正式会话做跟踪器，会把正在进行的一轮的「取消」换掉 | `providers.py` |
| `Agent.account(keepalive=True)` 改 `meta`（会话统计），与它的线程写 `meta.json` 同时发生会出错 | `agent.py` |
| imux 认 freehand 会话用会话文件夹名；记录在 `<FREEHAND_HOME>/sessions/<名>/log/journal.jsonl`，档位按记录读（claude 模型为 5 分钟） | `FreehandSessionReader`、`PromptCacheEstimate` |
| 后台调用（结对审查、需求澄清）也带注入目录，但不经终端，不带终端的环境变量 | `BackgroundCommandFormat`、`TerminalHost` |

## 二、结构：只加，不改 Claude 的路径

```
imux 共用部分（不改行为）           Claude 那份（不动）              Freehand 那份（新增）
规则 / 状态 / 按钮 / 倒计时  ← 同一套报文 →  claude-mods 里的 mod      freehand/imux_keepalive.py
                                       KeepaliveFormat.Claude      KeepaliveFormat.Freehand
```

- 续问器：`src/main/freehand/imux_keepalive.py`，由注入脚本作为第六项装上（`keepalive`），只在 freehand 交互进程、终端带了
  `IMUX_FREEHAND_KEEPALIVE=1`（imux 启动标签时由接法给）且有 `IMUX_SESSION_URL/TOKEN` 时启用。Claude 进程不加载它。
- 报文与 Claude 的 mod 相同（`hello / turn / ask / result / ended`），只多一项可选的 `hello.warmable`（见第四节）。

## 三、续问器怎么做（与 Claude 的 mod 同一套动作）

| 时刻 | 挂点 | 做什么 |
|---|---|---|
| 会话出现（启动、/new、/resume、/fork） | `Interactive.open` 之后 | 旧会话报 `ended(resume)`，新会话报 `hello`（带 `warmable`） |
| 每次主对话请求 | 各接口 `send`，只认正式会话对象（不认摘要替身） | 前后标「正在生成」；anthropic 成功后记下最后一次请求：发出时刻、前缀 token、深拷贝的请求体 |
| 一轮结束（含被打断） | `Agent.submit` 返回或抛出后 | 报 `turn`（最后一次请求的时刻与前缀） |
| 定时 | 后台线程 | 按回复的 `wakeAt` 来问；正在生成报 `ask busy`；回 `warm` 就重放（末尾加一句只回 ok），报 `result` |
| 换接口 | `Agent.switch_api` 之后 | `ended(model)`，再 `hello`（新接口的 `warmable`） |
| 同接口换模型 | 来问前、下一次请求前比对模型 | 变了报 `ended(model)`，丢掉旧请求 |
| 压缩成功 | `compact_context` 返回 True | `ended(compact)`，丢掉旧请求 |
| 退出 | `atexit` | `ended(exit)`（最多等 1 秒） |
| freehand 自带保温续了一次 | `_refresh_cache` 前后看 `meta.cache_keepalives` | 报 `result`（warmed / lost），imux 据此顺延，不会两边各续一次 |

细节：
- 续法与 Claude 的 mod 相同（2026-12-17 用户决定，取代最初的零输出续缓存）：最后一次请求的模型、系统提示、工具、思考设置、缓存标记原样不动
  （一变对话缓存就作废），最后一条用户消息末尾加一句「imux 自动续缓存，只回复 ok」，输出上限 32，按主对话同一种方式（同一个客户端、流式）发出，
  回复丢掉。本机网关实测：10170 token 前缀全部读缓存，新加的一句写入 41 token，思考用满 32 个输出后截断。
- 结果判断与 Claude 一致：读到的缓存不少于前缀一半算 warmed，否则 lost；请求失败算 failed（imux 停下写明「请求失败」，下一轮结束再开始）。
- 自己续上时若一条长命令正在执行（freehand 留着可重放的请求），把它的计时起点改到这次，免得它紧跟着再续。
- 跟踪器用一个不连正式会话的替身，不动正在进行的一轮的取消。
- 费用：续的用量先记在续问器里，等下一轮开始（`submit` 之前，freehand 自己的线程）和退出时再记进会话统计；记账时临时把「上次前缀」换成这次的，
  记完恢复，不影响它自带保温的判断。
- 联系不上 imux：30 秒后重发，最长到最后一次请求后 1 小时（与 mod 相同）。

## 四、imux 这边

1. `AgentType.FREEHAND.supportsCacheKeepalive = true`。
2. `KeepaliveFormat` 增加 Freehand 那份：没有别的保温插件（freehand 没有插件体系）；启动时带 `IMUX_FREEHAND_KEEPALIVE=1`；没有空闲压缩；
   记录位置 `sessions/<会话>/log/journal.jsonl`。
3. 文案按家：`KeepaliveFormat` 给出按钮说明与「续问器没报到」两条提示的文案键；Claude 仍用原来的键（显示不变），Freehand 用新键。
   设置页那句说明是共用的，改成不点名（Claude 用户会看到措辞变化）。
4. 新的不能开原因「当前接口不支持」：`hello` 可带 `warmable: false`，规则记在标签上（`unwarmable`），属持久原因。
   Claude 的 mod 不发这一项，默认可续，走不到这一支。
5. 注入状态多一项 `keepalive`，会话信息里显示是否生效。

## 五、风险与处理

| 风险 | 处理 |
|---|---|
| 依赖 freehand 内部写法，升级可能失效 | 每个挂点单独检查，缺了就整项不装、注入状态显示没生效；本机 freehand 的加载测试钉住 |
| 续的请求被网关拒绝 | 不用零输出（测试能力，常被拒）；改用普通请求只回一个词，失败如实报 failed |
| 非 anthropic 接口续不了 | 报 `warmable=false`，按钮置灰写明 |
| 后台线程与 freehand 抢写统计 | 费用推迟到 freehand 自己的线程记 |
| 同时续两次 | 自带保温的结果报给 imux；自己续后顺延它的计时 |
| 人在两轮之间手改了对话记录 | 续的是旧前缀，白花一次续的钱；下一轮结束报来新前缀后恢复（与 Claude 同样不处理） |
| Claude 受影响 | Claude 的 mod、接法、文案键不动；共用规则只加一个默认不触发的分支；Claude 的保温测试全部保持通过 |

## 六、不做

- 非 anthropic 接口的保温；1 小时档（freehand 不打）；手机、对话里的保温开关（与 Claude 现状一致）；Windows（freehand 不支持）。
