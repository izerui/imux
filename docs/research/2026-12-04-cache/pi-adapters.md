# Pi 缓存适配与可观测性研究

研究日期：2026-12-04。只研究 Pi 适配层，不修改产品代码、模型、工具或用户配置。

## 结论

1. **本机 Pi 1.7.0 已内置缓存保温，默认 `idle`，不是缺一个通用 keepalive。** 但有模型寿命元数据、可重放性、收益和时限约束；不能保证隔夜续聊仍命中。Imux 不宜再叠加一个发送用户消息的定时器。
2. **`PI_CACHE_RETENTION=long` 不是跨模型统一的“长缓存开关”。** Anthropic 映射为 `cache_control.ttl: "1h"`；OpenAI Responses 按兼容标记在旧 `prompt_cache_retention: "24h"` 和新 `prompt_cache_options: {ttl:"30m"}` 间选择。Google 两个适配器没有把它变成显式缓存字段。
3. **Pi 1.7.0 已部分跟进 OpenAI 新协议，但没有通过 `long` 请求 `12h`。** 独立读取 OpenAI 当前官方 Python SDK 后确认，新字段是嵌套的 `prompt_cache_options.ttl`，不能写成顶层 `prompt_cache_ttl`，也不能把旧 `24h` 当成所有 OpenAI 模型通用的寿命保证。
4. **可观测性先行，比强制保温更可控。** 保留 Pi 会话 ID；观察每次请求实际发送的缓存配置、归一化 usage、独立 `cache_warm` 支出和保温停止原因。计费统计必须包括普通消息以外的 usage、压缩与分支摘要。
5. **能力以实际 provider/API/模型兼容配置为准。** Pi 的兼容默认值、模型目录注释和客户端发出的字段，均不等于代理服务已接受、实际续期或已省钱的证明。

## 版本与证据边界

先读的本地来源说明：`docs/pi/README.md:3-15`。文档站为 <https://pi.dev/docs/latest>，仓库为 `earendil-works/pi`，旧名 `badlogic/pi-mono`；本地只保存 coding-agent 文档和示例，没有 ai/agent 实现源码。

| 证据 | 固定版本与用途 |
| --- | --- |
| 本地快照 | `docs/pi/COMMIT:1` = `1b347794e2a630e4359f2584f4eea388145d0ddf`；README 标记 2026-09-30。用于发现文档入口，不能直接代表本机默认值 |
| 本机版本 | 主会话真实命令输出确认 `pi --version = 1.7.0`；本研究未执行或读取认证配置 |
| **Pi 基线** | 官方 `v1.7.0` → `fb0fe823539f6d04850f6e34748c01f01f212e1f`，提交时间 2026-11-27T16:34:59Z，提交说明 `Release v1.7.0` |
| 当前源码交叉核对 | 2026-12-04 查询 main 得到 `203feefb97725c489576acdab3669b173778442d`，提交时间 03:14:30Z，coding-agent/package.json 版本 `1.8.0`；不是据此宣称本机已升级 |
| OpenAI 官方协议类型 | `openai/openai-python` main 固定到 `43b6ff60b2751dcb25167d6b010e603d31b9b5b0`，2026-12-03T14:46:04Z；实际获取并解码官方文件正文，见 [O1] |

后文 Pi 源码行号默认对应 **v1.7.0**；明确写 main 的除外。通过 GitHub Contents API 获取源码并按原文件编号，源码只在进程内解码，未另写工作区副本。原始 raw 域名连接失败、公开 GitHub API 随后限流，后改用 `gh api` 读取公开仓库；没有读取或输出凭证。web 工具未返回可见正文，不作为证据。本 Pi 子调研直接请求 OpenAI 文档站时返回 403，当时未据此补写未读取的费率、最小 token 数或“读取是否续期”规则。主会话后续已成功取回官方全文，保存于 `.reference/cache-research-2026-12-04/openai-prompt-caching.md`；当日指南核对结论见 [openai-codex.md](openai-codex.md)，主站不可达不再是本次整体研究的最终缺口。

本地初读覆盖：

- `docs/pi/repo/coding-agent/docs/environment-variables.md:87`：缓存环境变量。
- `message-types.md:67-90`：usage 与子集字段；`session-format.md:113-121`：独立 usage 条目。
- `models.md:91-99`、`custom-provider.md:93-97`：`promptCache` 寿命声明与代理验证要求。
- `sessions.md:14-16,38-42`：恢复、会话身份、压缩。
- `settings.md:18-21`、`extensions.md:107-121,183-186`：提示、保温、事件与前缀变更。

**快照与本机不同：** 快照写 `cacheWarming="streaming"`，1.7.0 的 `settings-defaults.ts:55-65` 实际为 `"idle"`；旧 `showCacheMissNotices` 已在 `settings-manager.ts:412-424` 迁移成 `notices.cacheMisses/cacheWarming/compactionCosts/reasoningDrops`，各提示默认 false。[P7]

## 缓存参数如何落到请求

共同前提：`cacheRetention` 是库级请求选项，取值 `none/short/long`。Anthropic、OpenAI Responses、Chat Completions 的解析顺序是显式选项优先，否则环境值**严格等于** `"long"` 才用 long，其余默认 short。因此设置环境变量为 `none` 不等于禁用；也没有证据支持任意数字 TTL 环境变量。Google 与 Codex 后端不能仅凭继承同一选项类型推断支持同一映射。[P1-P4]

| 实际 API 路径 | Pi 1.7.0 发出的内容及条件 |
| --- | --- |
| `anthropic-messages` | 默认 `{type:"ephemeral"}`；`none` 不加标记；long 且 `compat.supportsLongCacheRetention` 才加 `ttl:"1h"`，该兼容项默认 true。系统文本、末尾工具声明可带标记；会话末尾是 user/system 且内容类型允许时加会话标记，并非给所有历史消息都加。[P1] |
| `openai-responses`，旧协议分支 | 缓存未禁用、`promptCacheKeyMode !== "disabled"` 时以 sessionId 为 `prompt_cache_key`；long + supportsLongCacheRetention + **不支持显式新缓存模式**时发 `prompt_cache_retention:"24h"`；short 不显式发 `"in_memory"`。[P2] |
| `openai-responses`，新协议分支 | `supportsExplicitPromptCacheMode=true` 时，none 发 `{mode:"explicit"}`；long 且允许 long 发 `prompt_cache_options:{ttl:"30m"}`；short 省略该 options。这里没有 `12h`、`prewarm:true` 或显式 breakpoint 的自动配置。[P2] |
| `openai-responses`，ChatGPT 登录特例 | Pi 检测到其定义的直接 OpenAI ChatGPT 登录路径时，省略 `prompt_cache_retention` 和 `prompt_cache_options`；key 仍按前述规则处理。不能把 API-key 路径推导成订阅路径。[P2:44-50,356-367] |
| `openai-completions` 及兼容服务 | key 的 auto 模式仅对包含 `api.openai.com` 的 base URL，或 long 且 supportsLongCacheRetention 时发送；enabled/disabled 可覆盖。long 且兼容项允许时发旧 `"24h"`。`cacheControlFormat:"anthropic"` 时另给首个 system/developer、最后工具及最后可标记会话文本加 Anthropic 标记，long 映射 `"1h"`。[P3] |
| `openai-codex-responses` | 非显式 none 时把 sessionId 截断后作为 key；构造请求没有 retention/options 的相同映射。long 环境变量不是该后端的长 TTL 保证。其 WebSocket 缓存是另一种资源。[P4] |
| `google-generative-ai`、`google-vertex` | 默认构造的是 model/contents/config，未设置 `cachedContent`，没有缓存创建/更新流程，也没有 sessionId、cacheRetention 到 Google 缓存字段的映射。能读取返回的 `cachedContentTokenCount`，不等于主动管理显式缓存。扩展自行改 payload 不在这一默认行为结论内。[P5] |

**兼容服务限制：** Chat Completions 的 `supportsLongCacheRetention` 自动检测不是严格白名单：排除 Together、Cloudflare Workers/Gateway、Nvidia、AntLing 等后，其余可能默认 true；Responses 默认 true。Anthropic 的默认 true 同样不能证明任意代理支持 1h。应记录实际 API 与 compat，不按服务商名字或“OpenAI-compatible”标签强塞字段。[P1:234-241；P2:86-98；P3:1585-1633,1679-1684]

### OpenAI 当前官方源码的独立复核

[O1] 的 183-215、456-490 行实际声明：

- `prompt_cache_options` 支持 GPT-5.6 及以后，`mode` 为 implicit/explicit，`ttl` 为 `"30m" | "12h"`，默认 30m，含义是写入断点的**最短寿命**，后台可能保留更久。
- `prewarm:true` 用来准备缓存、不生成输出；默认 false。
- 旧 `prompt_cache_retention` 已标记 deprecated，其 maximum retention 与新 ttl 的 minimum lifetime 是独立概念，互不作用。
- `comparison_response_id` 是功能启用时请求复用诊断的字段。

Pi 1.7.0 的目录生成器 `catalog/providers/openai.ts:119-126` 在 `model.cost.cacheWrite > 0` 时设置 `supportsExplicitPromptCacheMode=true`。这是**根据目录费用元数据选择协议的实现**，不是运行时探测；模型目录覆盖、代理元数据或陈旧数据可能影响分支。

由实际请求构造可得：Pi 已支持新 options 的一个子集；`PI_CACHE_RETENTION=long` 不能要求 12 小时，也不会调用 prewarm。当前 main 的相同 Responses 构造逻辑仍然如此。未来若 Imux 提供这类配置，应严格限于验证过的实际模型/API，通过现有请求扩展点或上游支持处理，保留 tools/model 不变；不能改错字段、复制 Codex CLI 配置，或以“24h > 12h”比较两个不同协议概念。

不采用会话中已撤回的“GPT6 顶层新字段、费率、token 门槛、读取不续期”等描述。Pi 目录注释里对服务端续期/经济性的解释也只作为维护者设计依据，不升级成独立验证的服务端承诺。

## sessionId：复用身份，不是安全隔离保证

- `sdk.ts:419-427` 把 `sessionManager.getSessionId()` 传入 Agent；只有同一主会话 ID 的请求才启动该会话的 warmer，摘要等其他路由 ID 不替换它。[P8]
- `session-manager.ts:264-265,1073,1102,1692-1703`：新会话产生 UUIDv7；载入已有 session 使用 header.id；fork 到新文件产生新 ID。因此继续同一会话应保留 Pi ID，不能把一次 Imux 标签重建当成新缓存身份。[P9]
- OpenAI key 被 `clampOpenAIPromptCacheKey` 限制为最多 64 个 Unicode 字符，**是截断而非哈希**。普通 Pi UUID 不受影响；外部扩展拼长前缀会有截断碰撞风险。key 与 provider 内容匹配、账号范围等不能混成同一概念。[P10]
- Anthropic sessionId 用于客户端线程状态，并可按 compat 发 OpenRouter `x-session-id` 或其他 affinity header；默认 Anthropic 缓存标记里没有 sessionId 字段。Google 适配器忽略这个缓存路由身份。[P1:295-307,728-733,1201-1206；P5]
- Codex 后端按 sessionId 和 accountId 保存 WebSocket 连接，闲置清理常量为 5 分钟，连接最大年龄策略为 45 分钟；这是连接复用，不是 prompt cache 的服务器 TTL。[P4:884-887,1082-1092,1196-1266]

所以不能宣称“Pi 用 sessionId 保证所有 provider 会话缓存严格隔离”，也不应为追求命中强行跨会话共享一个 key。

## 内置保温的范围与成本

1.7.0 的 `CacheWarmer` 已接进 SDK 创建流程，不需要安装另一个工具。模式从 **global settings** 读取，项目 settings 不生效；`off/streaming/idle` 可选，默认 idle。[P6-P8]

实际条件和退出路径：

- 从 `model.promptCache[有效 retention]` 读寿命，缺该档则不调度；none 禁止。Anthropic 目录生成器声明 short=300 秒、long=3600 秒。OpenAI 目录生成器明确不声明 `promptCache`，因此标准生成路径不保温 OpenAI。Google 目录生成器未发现该声明；不能替自定义或在线目录保证它永远缺失。[P6；P11]
- 当 Anthropic 启用 reasoning 而模型没有 `forceAdaptiveThinking=true` 时，拒绝低输出额度重放，避免改变 thinking budget 和缓存键。[P6:64-72]
- 调度间隔 `min(TTL*0.9, TTL-10秒)`；TTL ≤10 秒不调度。运行中最多从原请求开始 1 小时，idle 最多从**该原请求开始**30 分钟，不是每次 warm 后重置，也不是总能从完成时再续30分钟。[P6；P12:163,172-183,211-225]
- 经济判断：`预期节省 = 续聊概率 * (miss价格-hit价格) - warm价格`，至少 $0.05 才默认 warm；运行中概率 1，idle 为固定 0.15。warm 估算按缓存读完整 prompt 加 1 输出 token。它是目录价格模型，不是实际节省承诺。[P6:83-105]
- 重放原 model/context/options，覆盖 `maxTokens:1, disableContinuation:true, maxRetries:0`；结果仅记 `usage(kind:"cache_warm")`，不会追加一条用户消息或模型上下文。OpenAI Responses/Codex 适配层在适用时会把输出上限抬到至少16；不能把统一的“一 token”描述成所有请求最终上限。[P6:78-79；P2:370-371；P4:605-606]
- 改模式 off、会话/上下文不再匹配、到时限或错过刷新截止时间均停止；dispose 取消 timer/请求。睡眠恢复太晚会停止，避免把已经过期的重放误当廉价命中。关闭 CLI 后不存在后台保温承诺。[P12；P8；main `agent-session.ts:1519-1523`]
- `cache_warming_decision` 可由扩展返回 warm/stop，发生在重放前；它不能绕过寿命缺失、不可重放和时限等前置条件。失败不影响主对话；请求错误/中断不写成功 warm usage，后续可继续按调度重试。[P12:228-277]

**长会话的实际意义：** Anthropic long=1h 可减少某些短离开后的重新写入，但其 54 分钟左右的首次计划刷新晚于30分钟 idle 上限，idle 时可能根本不执行 warm。这是时限与 TTL 的组合结果，不是计时器故障。不能承诺长期无人值守都保持缓存。

**统计盲区：** warmer 只在结果不是 error/aborted 且仍为当前 run 时持久化成功用量；失败、取消或状态改变期间服务端是否已经计费，不能从 `cache_warm` 列表穷尽。经济模型没有读取新的服务端余额，也不等于账单。

## usage 归一化与 Imux 可观测性

| 来源 | Pi 归一化规则 |
| --- | --- |
| Anthropic | input=input_tokens；cacheRead=cache_read_input_tokens；cacheWrite=cache_creation_input_tokens；cacheWrite1h=ephemeral_1h_input_tokens。初始事件与后续 delta 更新；total 为 input+output+read+write。[P1:853-863,989-1016] |
| OpenAI Responses / 共享结果处理 | read=input_tokens_details.cached_tokens；write=cache_write_tokens（缺省0）；input=max(0,input_tokens-read-write)；total 使用 provider total_tokens。[P13:675-690] |
| Chat Completions | read 依序取 nested cached_tokens、prompt_cache_hit_tokens、顶层 cached_tokens；write 取 nested cache_write_tokens；input=max(0,prompt_tokens-read-write)，总数加回四项。[P3:1456-1502] |
| Google / Vertex | input=promptTokenCount-cachedContentTokenCount；output=candidatesTokenCount+thoughtsTokenCount；read=cachedContentTokenCount；write=0；total 使用 totalTokenCount。write=0 表示该适配器没有记此项，不是所有 Google 缓存服务无写入/存储收费的证明。[P5] |

`reasoning` 已在 output 内，`cacheWrite1h` 是 cacheWrite 子集，都不能再加一次。成本通常按模型目录每百万价格、输入量档位计算；Pi 对 1h write 子集按 input rate 的2倍计算，并标 `totalFromProvider=false`。这是 Pi 实现的估价规则，不是本报告独立核实的现行价目表；兼容服务可能提供并覆盖实际账单成本。[P14]

建议 Imux 的观察记录保持不改变模型与工具：

- 每次 assistant 完成时采集 sessionId、provider、api、model、时间及完整 usage；缓存命中比例用 `cacheRead/(input+cacheRead+cacheWrite)`，分母0时不报百分比。这是建议的请求级指标，别把历史 token 总数当本轮上下文。
- 单独分类 ordinary/cache_warm/compaction/branch_summary/tool-nested 支出；按 entry ID 去重。会话总支出需要所有历史 entries，包含压缩前部分；判断当前上下文与命中趋势则跟当前分支。`getSessionStats()` 在 1.7.0 `agent-session.ts:4363-4413` 已体现多类 usage 汇总。[P15]
- 通过 `before_provider_request` 观察最终缓存参数的白名单字段；`after_provider_response` 观察状态与允许公开的请求标识；`provider_stream_event` 是归一化前结构化事件，不能默认持久化整个 payload/headers/正文。回调被 await，慢上报会拖慢流。SDK `entry_appended` 不应未经确认就当成扩展 `pi.on` 同名公开事件。[P8；本地 extensions.md:107-111]
- warmer 提供 inactive/scheduled/refreshing、reason、nextWarmAt、decision，`/session` 可显示；建议 UI 分清未启用、不满足条件、已停止与正在刷新，不用“已暖”承诺未来命中。[P12:49-59,113-128,335-348]
- 本仓库 `src/main/js/pi-imux-reporter.js:173-215,234-239` 只上报会话/进度及工具、contextPercent 等信息；其 message_end handler 只接受 user，没有上报 assistant usage 或 warm 支出。这里只确认此 reporter 的缺口，没有据此断言整个 Imux 都不统计缓存。

Pi 自带 miss 判断也只是启发式：`cache-stats.ts:56-89` 比较前一请求 prompt 与当前 read，忽略 ≤1024 token 噪声；之前从未报告缓存活动时，不把全0当 miss。压缩/摘要会重置基线，warm 条目更新基线；文件中的5分钟常量是提示原因的启发式，不能当所有 provider 的 TTL。[P16]

## 未知与验证建议

- 未向任何模型发送付费请求；未验证代理是否接收字段、真实命中、重启后的服务器状态、实际写费或预算节省。没有读取用户 auth.json、API key、环境凭证或真实会话正文。
- 本机版本号由主会话确认，未逐字比对已安装包与 release tag；自定义扩展、在线目录覆盖和 models.json 能改变实际行为。下一步应观察最终请求白名单字段与返回 usage，而不是只查环境变量。
- 本 Pi 子调研独立核实到 OpenAI 官方 SDK 的字段及默认语义，当时未独立取得文档站当前价表、最小缓存 token 数、读命中是否续期的正文；主会话后续对官方全文的核对见 [openai-codex.md](openai-codex.md)。更长 TTL 配置和 prewarm 是否对当前具体模型、订阅后端可用也待验证。
- upstream 源码为远程临时读取，不在 IDE 索引中，无法用 IDE 对其做 outline/调用链验证；相关请求构造、warmer 与统计实现按源码阅读。Imux reporter 已先做 outline；匿名 default export 的引用查询返回 no_symbol，因此未宣称完成其全调用链审查。
- 建议后续验证固定同一 model/tools：同会话短间隔、跨 TTL、CLI resume、fork、保温off/idle、无寿命模型、代理拒绝字段、warm失败/取消。应同时观察请求参数、返回 read/write/input 与总成本，不能只看“保温请求成功”。

## 交付检查

- 入口：不涉及产品入口修改；本研究只指出 reporter 与 SDK/会话文件观察点。
- 说话触发：不涉及新增能力或 MCP 工具。
- 三 CLI：仅 Pi 为研究对象；Claude Code、Codex CLI 的适配不涉及。Pi 的 `openai-codex-responses` 是 Pi 内部 provider，不能等同 Codex CLI。
- 手机桥接：不涉及消息转发、连接语义或回执变化。
- 三平台：不涉及进程、命令拼接或路径行为修改；未做三平台运行验证。
- 多语言：不涉及产品文案；唯一交付为中文研究笔记。
- 文档与宣传：未改变功能，README、guide、plugin.xml、市场截图和宣传视频不涉及。
- 有进有出：未新增开关、预约或绑定；对上游保温的off、取消、到期、失效及状态已核对，未修改其生命周期。
- 测试：未修改产品代码，不增加测试或运行模型计费测试；文件检查不能替代运行时命中验证。
- 文件验证：`git diff --no-index --check /dev/null <本文件>` 未输出空白错误（新文件差异退出码1）；IDE `lint_files` 仅报告三处 Markdown 表格对齐弱提示，无其他问题。未运行产品构建或插件验证器，本次没有产品代码或平台 API 改动。

## 源码索引

下列链接固定版本；正文的 `文件:行号` 可在链接中定位。P1-P16 均为 Pi v1.7.0：

- [P1 Anthropic 请求/归一化](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/api/anthropic-messages.ts)
- [P2 OpenAI Responses 请求](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/api/openai-responses.ts)
- [P3 Chat Completions 请求/归一化](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/api/openai-completions.ts)
- [P4 Pi Codex 后端适配](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/api/openai-codex-responses.ts)
- [P5 Gemini](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/api/google-generative-ai.ts#L378)；[Vertex](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/api/google-vertex.ts#L488)
- [P6 保温策略](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/cache-warming.ts)
- [P7 默认设置](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/settings-defaults.ts#L55)；[迁移及全局读取](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/settings-manager.ts#L958)
- [P8 SDK 接线/请求观察](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/sdk.ts#L334)
- [P9 会话身份](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/session-manager.ts)
- [P10 key 截断](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/api/openai-prompt-cache.ts)
- [P11 Anthropic 元数据](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/catalog/providers/anthropic.ts#L60)；[OpenAI 元数据与不保温决定](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/catalog/providers/openai.ts#L119)
- [P12 保温调度/持久化](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/cache-warmer.ts)
- [P13 Responses 用量](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/api/openai-responses-shared.ts#L675)
- [P14 估价](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/models.ts#L1289)
- [P15 会话统计](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/agent-session.ts#L4363)
- [P16 miss 启发式](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/coding-agent/src/core/cache-stats.ts)
- [兼容 schema](https://github.com/earendil-works/pi/blob/fb0fe823539f6d04850f6e34748c01f01f212e1f/packages/ai/src/providers/compat-schema.ts#L390)
- [O1 OpenAI 官方 SDK 当前协议类型](https://github.com/openai/openai-python/blob/43b6ff60b2751dcb25167d6b010e603d31b9b5b0/src/openai/types/responses/response_create_params.py#L183)
- [main 交叉核对：Responses](https://github.com/earendil-works/pi/blob/203feefb97725c489576acdab3669b173778442d/packages/ai/src/api/openai-responses.ts#L120)；[main 生命周期清理](https://github.com/earendil-works/pi/blob/203feefb97725c489576acdab3669b173778442d/packages/coding-agent/src/core/agent-session.ts#L1519)
