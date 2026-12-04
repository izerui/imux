# Anthropic API 与 Claude Code 缓存研究

研究日期、在线资料取回日期：**2026-12-04，Asia/Shanghai**。

范围：Anthropic 直连 Messages API、Claude Code、Amazon Bedrock 上的 Anthropic、Google Vertex AI 上的 Anthropic。只研究，不修改产品代码，不调用付费推理，不修改 Claude 配置。

**版本证据边界**：主会话提供本机 `claude --version` 为 **2.1.323**。本笔记没有独立运行该命令，没有检查已安装 SDK，没有抓取本机 Claude Code 的真实 API 请求，也没有进行缓存实测。下文版本门槛是官方文档标注；不把文档写着支持，等同本机、账户、网关和指定模型已经验证支持。

## 1. 最重要的结论

1. **恢复聊天记录不等于恢复服务端缓存。** 续聊仍发送上下文；是否命中取决于模型、运行模式、隔离边界、完整前缀、断点以及存活时间。保留终端进程也不等于保住缓存。[A][C]
2. **前缀的精确顺序是 `tools → system → messages`。** 前面变了，后面即使字面相同也不能复用原前缀。不能理解成每个文件、工具或消息各自拥有独立缓存。[A][B]
3. **Claude Code 的自动管理与 API 的 automatic caching 是两回事。** 前者是 CLI 替用户构造缓存请求；后者是请求顶层 `cache_control` 让服务端移动断点。都不能推导成所有 Anthropic 请求在不带缓存控制时自动享受折扣。[A][B][C]
4. **API/云平台默认五分钟；Claude 订阅额度内主会话默认请求一小时。** 使用额外 usage credits 时默认回到五分钟。`2.1.242+` 可分别设置主会话和非主会话 TTL；本机报告的 `2.1.323` 满足文档版本门槛，仍需确认供应商/模型支持。[C][F]
5. **缓存过期后不是只付新增一句话的钱。** 可缓存的旧上下文重新写入时按写价计费；未缓存输入按普通输入价计费。五分钟写入为 `1.25×`、一小时写入为 `2×`；读取通常为 `0.1×`，但 Fable/Mythos 5.1、5.2 为 `0.025×`，Opus/Sonnet 5.5 为 `0.05×`。这些是替代单价，不是普通输入价再叠加一次完整写价。[A][P]
6. **这些 API 单价不能换算为订阅额度节省比例。** 订阅内展示的 API 估算美元数不是账单；官方资料不足以证明缓存命中率提高 90% 就降低 90% 的套餐额度消耗。[D]
7. **保留完整上下文时，优先观测实际读写并评估原生 TTL。** Claude Code 已有符合条件时的 idle compaction，但“趁热压缩”只是在用户接受信息损失时的备选，不是保留全文目标的首选。压缩另有摘要生成费；保活有重复读取费、失败风险和上下文膨胀风险。[C][F]
8. **供应商文档存在实际冲突。** AWS 自己已列出部分 Claude 模型支持顶层自动缓存；Anthropic 总文档仍将 Bedrock runtime 排除。Vertex 的隔离边界按 Google 文档是 Cloud project，不应只套用 Anthropic 总表的 organization 字样。[A][B][G]

## 2. 来源、取回方式与时效

下文 `[A]` 等编号均指本表；**表内所有成功在线来源的取回日期统一为 2026-12-04**，不是网页发布日期。每节给出的编号及锚点可定位证据。英文摘录控制为短证据，其余为中文归纳或明确标注的推导。

| 编号 | 官方 URL | 本次取回与证据定位 |
| --- | --- | --- |
| A | https://platform.claude.com/docs/en/build-with-claude/prompt-caching.md | 最终以主会话于 2026-12-04 成功 curl 下载的 `.reference/cache-research-2026-12-04/anthropic-prompt-caching.md` 全文校正；重点核对价表及脚注、Automatic caching、Cache limitations、回看规则。短证据：`tools`, `system`, `messages`；`cache_creation_input_tokens`；`cache_read_input_tokens`。 |
| B | https://docs.aws.amazon.com/bedrock/latest/userguide/prompt-caching.html | curl 获取官方 HTML，去掉标签阅读正文；类型、模型表、Anthropic automatic caching、Converse usage。短证据：`Requests without cache controls aren't cached.` |
| C | https://code.claude.com/docs/en/prompt-caching.md | curl 获取官方 Markdown；TTL、scope、resume、compaction、MCP、模型与 effort 章节。短证据：`Both settings and both environment variables require Claude Code v2.1.242 or later.` |
| D | https://code.claude.com/docs/en/costs.md | curl 获取官方 Markdown；Using the /usage command、Prompt cache statistics。短证据：`the session cost figure isn't relevant for billing purposes`，指订阅包含的使用量。 |
| E | https://code.claude.com/docs/en/cli-reference.md | curl 获取官方 Markdown；System prompt flags in resumed conversations。短证据：`every later request uses that recorded prompt`。 |
| F | https://code.claude.com/docs/en/settings-reference.md | curl 获取官方 Markdown；promptCacheTtl、subagentPromptCacheTtl、idleCompaction。短证据：`Compacted while idle, before the prompt cache expired`。 |
| G | https://docs.cloud.google.com/vertex-ai/generative-ai/docs/partner-models/claude-prompt-caching | web 获取 Google 官方正文；Supported Claude models、Limitations、Use prompt caching、Response example。短证据：`within your Google Cloud project`；`best-effort`。 |
| H | https://code.claude.com/docs/en/sessions.md | curl 获取官方 Markdown；What a resumed session restores、Flags to pass again when you resume、Where transcripts are stored。短证据：`Extra settings`、`--settings`。 |
| P | https://platform.claude.com/docs/en/about-claude/pricing.md | web 获取官方 Markdown；模型价表、Prompt caching、长上下文及数据驻留计价。短证据：`1.25 times`、`2 times`、`0.1 times`。 |

取回环境记录：

- web 最初为空返回，后可用。直连 curl 的 `platform.claude.com`、旧 `docs.anthropic.com`、`docs.claude.com` 入口曾返回地区不可用 HTML；**没有把那种 HTTP 成功响应当成文档成功**。随后通过 web 取得 [A][P]。
- Google 的 curl 曾持续无响应，已终止本次自己启动的等待进程；[G] 依据成功的 web 读取，不依据空输出。
- 官方 Claude Code Markdown 和 AWS HTML 可正常 curl 读取。
- 没有使用搜索摘要、社区帖子或模型记忆代替以上核心规则。

### 2.1 仓库已有官方镜像

读取了：

- `docs/claude-code/en/prompt-caching.md`
- `docs/claude-code/en/costs.md`

这两份文件相关的最近 Git 提交为：

```text
3caab402f4453288524e62a98a74291103fa0b7c
2026-09-30T11:50:05+08:00
modify
```

这是**仓库提交时间**，不是官方最后更新时间，也不足以确认最初抓取日期。本笔记采用 2026-12-04 在线正文；镜像只作历史对照，没有改镜像。

已看到会影响结论的漂移：

- 镜像称 Claude apps gateway 不支持一小时 TTL；在线 [C] 已改为管理员可在 gateway policy 请求一小时。
- 镜像 [costs] 给 miss 判定列了“超过 5% 且至少 2,000 tokens”；在线 [D] 当前相应段落未保留这个阈值。不能把旧阈值写成稳定 API 协议。
- 在线 effort 例外和按模型禁用缓存的说明比镜像更细。应按实际 CLI 版本核对，不能从镜像推断未来或未安装版本。

## 3. API 的前缀、断点与自动缓存

### 3.1 精确匹配的对象

服务端沿 `tools → system → messages` 构造前缀，缓存覆盖断点及其之前的内容。相同语义、不同文本不算相同前缀；结构、顺序、图片内容和相关模型设置也会影响匹配。[A，How prompt caching works / What invalidates the cache][B，Converse Important]

例如：

```text
tools(v1) -> system(v1) -> history(v1) -> new question
tools(v2) -> system(v1) -> history(v1) -> new question
```

第二行不能复用第一行位于工具变化之后的历史缓存。只更换最后的新问题，则此前已经写入并仍有效的稳定前缀可能复用。这里的箭头表达 API 语义顺序，不是要求 JSON 对象键的序列化顺序必须如此。

**对 imux 的推导**：工具描述、工具 schema、system 注入中的随机 ID/时间戳/不稳定路径若位于稳定前缀前部，会比尾部追加一条消息破坏得多。是否已有这种问题，需要另行核对 imux 实际请求构造，本次没有作代码结论。

### 3.2 显式断点

典型 content block：

```json
{
  "type": "text",
  "text": "稳定上下文",
  "cache_control": {
    "type": "ephemeral",
    "ttl": "1h"
  }
}
```

- `ttl` 不写时为五分钟；可选 `5m` / `1h`，不是任意秒数。[A]
- 最多四个缓存断点；可放在 tools、system、messages 的合适内容边界。[A][B]
- Claude API 每个断点最多检查 20 个回看位置，断点自身算第一个，寻找**以前真正写入过**的最长匹配前缀，不是每一个边界都会自动保存。连续 `tool_use` 块整组算一个位置，连续 `tool_result` 块整组也算一个位置；不能直接按原始内容块数量判断是否超窗。[A，How automatic prefix checking works；本地全文 565 行]
- 按上述分组规则，若新断点距原写入位置达到 20 个位置，原位置便落在窗口外；固定较早断点或增加断点可帮助命中。大量连续并行工具调用本身不必导致超窗。AWS [B] 只描述约 20 个 content blocks，本次未核实其是否采用同样分组，保留供应商区别。
- 四个断点不是四份相互独立的全文副本，也不是四段可以任意拼接的缓存。[A][B]

### 3.3 API automatic caching

顶层：

```json
{
  "cache_control": {"type": "ephemeral", "ttl": "1h"}
}
```

表示让 API 把断点放到最后一个可缓存内容块，并随会话增长移动；使用一个断点名额，可与其他显式断点组合。它仍需达到最低 token 数、遵守 TTL 排列和总断点限制。[A，Automatic caching][B，Automatic caching]

**不能误读为“自动发现任意共同文本”。** 如果每次都带不同尾部，之前从未在共同稳定部分写过一个可命中的边界，自动移动末端断点不保证让那一部分命中。缓存查找与缓存写入是两步。

**供应商适配不能共用一句“支持自动缓存”**：见第 8 节，Bedrock 的不同端点和模型存在不同支持条件，Vertex 不能照抄直连顶层开关。

### 3.4 哪些内容或设置会失效

| 变化 | 应如何判断 |
| --- | --- |
| 工具名称、描述、schema、工具集合 | 前部 tools 变化，后续 system/messages 原缓存不可复用。[A][B] |
| system 文本变化 | tools 可能仍可复用；system 及后续前缀需重建。[A] |
| messages 中途修改、删旧图片/旧工具结果 | 从改变处往后重新处理；不是只付修改的那一小段。[A][C] |
| 只在末尾追加消息 | 前部可复用；新增内容仍付费。[A][C] |
| 模型切换、fast/standard 切换 | 不能把另一模型/速度的缓存当作当前可用缓存。[C] |
| `tool_choice`、图片存在状态、thinking 设置 | API 文档有特定失效规则；不要只比较可见文本来宣布命中。[A] |
| 工具调用中携带 thinking blocks | 不能直接给 thinking block 加显式缓存标记；在后续请求上下文中可随符合条件的历史被缓存，读回计入输入。旧模型遇到非工具结果用户消息时的处理不同；不能套一条跨代规则。[A，Caching with thinking blocks] |

API 文档与 Claude Code 功能行为是两层。比如 Claude Code 进入 plan mode 通常尾部追加指令，所以不必触发 API system 变化；`opusplan` 同时切模型则另当别论。[C]

## 4. TTL：滑动续期、计时与保证边界

**已知**：[A，1-hour cache duration] 与 [B，Explicit Prompt Caching] 指定五分钟/一小时；成功命中刷新有效期，不另收一次缓存写入费。该次读取本身仍收费。[P]

**计时细节**：Anthropic 文档说明 TTL 从请求开始时计时，生成时间包含在内。因此一个生成时间很长的请求，完成后剩余的缓存窗口可能很短。UI 的“最后回复时间”不能无条件视作服务端精确 TTL 起点。[A]

**同一次请求混合 TTL**：一小时断点必须排在五分钟断点前。混合缓存的读取和各 TTL 新写入部分分别计价；不能把整个 input 统一乘某个倍率。[A][B]

**不保证的部分**：

- AWS 明说显式选择可缓存内容不保证命中：请求被其他服务器/Region 处理，或首个请求尚未开始响应时并发请求到达，都可能重新写入。跨 Region inference 在高需求期间可能增加写入。[B]
- Google 明说 best-effort，不能承诺每个 TTL 内的重复请求命中。[G]
- Anthropic 文档给定缓存存活/刷新规则，但本次未找到面向调用方的“每次请求必命中”的 SLA。最低长度、断点窗口、前缀及作用域不匹配都可能导致未命中；不把 AWS 的具体服务器实现擅自套到直连。[A]
- 文档没有支持“进程不退出，缓存永久有效”或“本地恢复记录即可恢复过期缓存”的证据。[A][C]

**产品表述建议，属于推导**：显示“预计仍在 TTL 内/已超过 TTL”和最近响应报告的 read/write tokens；不要显示“已保证保活”。只有新的响应 usage 能证明那一次实际读了缓存。

## 5. 最低 token 数按模型核对

这是**断点之前整个累计前缀**的最低长度，不是每个字段、也不是两个断点之间必须新增这么多。不到门槛时请求通常仍成功，但不建立缓存；不要把这种情况判作 API 异常。[A，Cache limitations][B]

下表是 2026-12-04 官方表列出的模型条件，**不是本机已安装、可调用或实测的模型清单，也不推断模型发布日期**。

| 模型名称（按官方文档） | Anthropic API 最低前缀 tokens [A] | AWS 当前表 [B] | Google 当前表 [G] |
| --- | ---: | ---: | ---: |
| Mythos 5、5.1、5.2；Fable 5、5.1、5.2 | 512 | 表列 512；Mythos 为 gated | Google 此缓存页未列，不能推断不支持 |
| Opus 5、Opus 5.5 | 512 | 512 | 512 |
| Sonnet 5.5、Haiku 5.5 | 512 | 512 | 512 |
| Opus 4.8 | 1,024 | 1,024 | 1,024 |
| Opus 4.7 | 2,048 | 4,096 | 4,096 |
| Opus 4.6、4.5 | 4,096 | 4,096 | 4,096 |
| Sonnet 5、4.6 | 1,024 | 1,024 | 1,024 |
| Haiku 4.5 | 4,096 | 4,096 | 4,096 |

**Opus 4.7 的来源差异**：[A] 当日 curl 全文 618 行明确为 2,048；AWS [B] 与 Google [G] 各自取回表列 4,096，分别保留，不能把原厂数值同步覆盖两家云。需要部署时按指定供应商核实，不推断是哪个页面滞后。

本表不覆盖全部旧型号；如果 imux 用户仍配置 Claude 3.x、Sonnet 4/4.5、Opus 4/4.1 等 ID，应单独核对供应商模型卡与退役状态。不要沿用历史经验中的统一门槛。

`2.1.323` 是 CLI 版本，不是模型版本。CLI 版本满足某个选项门槛，不代表该 CLI 对所有上表模型别名、端点和功能都已验证。

## 6. 费用：普通输入、写入、读取必须分开

### 6.1 标准倍率与算式

Anthropic 按量 API 费率，令 `P` 为该模型/运行模式/地区对应的普通输入单价，`Q` 为输出单价，`r` 为该模型缓存读取倍率。以下按 [A] 当日 curl 全文价表及脚注校正，不把通用倍率当成所有模型统一值。

| 输入类别 | 单价 |
| --- | ---: |
| 不读缓存也不写缓存的输入 | `P` |
| 新建/重建五分钟缓存 | `1.25P` |
| 新建/重建一小时缓存 | `2P` |
| 命中读取 | `rP`，按下面的模型例外取值 |
| 模型输出 | `Q`，缓存不会使新生成输出免费 |

`r = 0.025`：Fable 5.1、5.2 和 Mythos 5.1、5.2；`r = 0.05`：Opus 5.5、Sonnet 5.5；[A] 价表其余型号为 `r = 0.1`。Fable/Mythos 5 不属于 5.1/5.2 的例外。

设 `U` 为普通输入 tokens，`W5`/`W1` 为两种 TTL 写入 tokens，`R` 为读 tokens，`O` 为输出 tokens；价格若按每百万 token 给出，则：

```text
本次费用 = [P * (U + 1.25*W5 + 2*W1 + r*R) + Q*O] / 1,000,000
```

这是按文档费率的推导，不含工具单独收费、fast mode、长上下文档位、数据驻留加价、Batch 折扣、第三方合同或网关加价；这些要使用实际适用价表。[P]

**重建怎么收费**：过期后旧前缀的 R 可能变为 W5 或 W1；没有合格缓存控制、不到门槛等情况则可能计入 U。部分命中时同一请求可同时有 R、W、U。不能一见 miss 就按 `1×` 计算，也不能同时把相同 W tokens 加到 U 再收费。[A][B][P]

### 6.2 绝对价格示例

以下为 [A] 当日 curl 全文价表的 Anthropic API 美元/百万 token，用来交叉核对倍率，**不是订阅价、Bedrock/Vertex 全地区报价或本机账单**：

| 模型 | 普通输入 | 5m 写 | 1h 写 | 读 | 输出 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Sonnet 4.6 | 3 | 3.75 | 6 | 0.30 | 15 |
| Haiku 4.5 | 1 | 1.25 | 2 | 0.10 | 5 |
| Opus 4.5 / 4.6 / 4.7 | 5 | 6.25 | 10 | 0.50 | 25 |
| Opus 4.8 | 5 | 6.25 | 10 | 0.50 | 25 |
| Fable 5.2 / Mythos 5.2 | 8 | 10 | 16 | 0.20 | 40 |
| Fable 5.1 / Mythos 5.1 | 10 | 12.50 | 20 | 0.25 | 50 |
| Opus 5.5 | 4 | 5 | 8 | 0.20 | 20 |
| Sonnet 5.5 | 2 | 2.50 | 4 | 0.10 | 10 |

旧模型或超过特定上下文阈值的请求可能有不同档位；不要使用单一固定模型价算所有会话。[P]

### 6.3 长闲置与保活：独立成本推导

以下数值示例**仅适用于读取倍率 `r = 0.1` 的型号**。只研究已经写好的固定 N-token 前缀，不计尾部增长、输出、工具费及并发失误，统一以 `P*N` 为单位：

- 五分钟缓存冷恢复一次：重写约 `1.25`；若仍热，读约 `0.1`。一次避免冷恢复的最大前缀节省约 `1.15`。
- 如果为避免这一次冷恢复额外发送 k 次必命中的保活请求，仅旧前缀读取就要 `0.1k`。当 k 达到 12 时，读取费已超过上述节省，实际还会有尾部与输出费用。
- 从创建前缀时就选择一小时：初写比五分钟多 `0.75`。若后续确有一次发生在五分钟后、一小时内、且五分钟方案会冷失效的复用，理想化的节省为 `1.15 - 0.75 = 0.40`。若没有这种复用，只多付了初写差价。
- 对整夜闲置，仅把 TTL 调为一小时不能覆盖整夜；频繁读完整长历史保活可能比次日一次冷恢复更贵。

一般型号应改用 `1.25-r` 计算避免一次五分钟冷恢复的前缀节省，k 次保活读取费为 `kr`，初始改用一小时并避免一次冷恢复的净节省为 `0.5-r`。不能把上面的“12 次”门槛套到 `0.025` 或 `0.05` 的型号。

以上是**条件明确的数学推导，不是收益承诺**。实际历史会增长、TTL 可能混合、请求可能不命中；订阅额度也不能套此美元算式。

### 6.4 零输出预热不等于免费保活

[A，Pre-warming the cache] 当前文档提供 `max_tokens: 0` 结合缓存控制的预热办法，不产生输出，但输入/缓存写入和读取仍按规则计费。它仍受模型、端点及参数兼容条件限制，不能直接断言本机 `claude -p` 暴露或实现了同一接口。

**对 imux 的结论**：单独发一条短 “ping” 如果不含原长前缀，只会碰到它自己的前缀；在真实会话中注入 “ping” 又会新增历史、可能触发模型行动和手机回复。即使直接 API 预热，也要掌握与 CLI 一致的请求形状和作用域。本次没有证明 imux 已有这些条件。

## 7. usage、作用域与订阅边界

### 7.1 使用量字段

Anthropic Messages API：[A，Tracking cache performance]

```text
usage.input_tokens
usage.cache_creation_input_tokens
usage.cache_read_input_tokens
usage.output_tokens
usage.cache_creation.ephemeral_5m_input_tokens
usage.cache_creation.ephemeral_1h_input_tokens
```

`input_tokens` 是既非缓存读取也非缓存写入的输入；本次总输入：

```text
input_tokens + cache_creation_input_tokens + cache_read_input_tokens
```

`cache_creation` 下两个 TTL 分项是 creation 的拆分，**不能再加一遍**。字段缺失不应无条件当作零，尤其经过网关或第三方 usage 变换时。

Bedrock Converse 使用 `[B]`：

```text
usage.inputTokens
usage.cacheReadInputTokens
usage.cacheWriteInputTokens
usage.cacheDetails
```

当前 AWS 文档说明 Converse 总输入同样需将普通输入、读、写三项相加；`cacheDetails` 表示写入的 TTL 细分。InvokeModel 的 Anthropic 原生响应与 Converse 字段名不能混用。Vertex 的 Claude 响应示例使用 snake_case 的 `cache_creation_input_tokens` 与 `cache_read_input_tokens`。[G]

**推荐统计口径，推导**：

```text
token 命中占比 = ΣR / Σ(U + W + R)
```

另外记录有读请求占比、每次写入量、按 TTL 的写入量、输出量和估算费用。token 命中占比不等于请求命中率，更不等于账单节省比例。

Claude Code `/usage` 的 `Prompt cache (main)` 和 statusline `prompt_cache` 从 `2.1.251+` 提供；likely cause 从 `2.1.260+` 提供。只覆盖主会话，`/clear` 重置；不能用它代表全部子代理费用。warm/cold 是基于计时的状态说明，不是供应商返回的命中承诺。[C][D]

### 7.2 隔离边界与“同会话”

[A，Cache storage and sharing] 当前表区分：

| 供应方 | 文档边界及本次解释 |
| --- | --- |
| Claude API | workspace 隔离，不能只要求同一个 organization |
| Bedrock | Anthropic 总表使用 organization；AWS 的账号、Region、路由仍须单独核实，不能据此声称跨 AWS 账号共享 |
| Vertex | Anthropic 总表使用 organization；Google 本地官方页明确 Cloud project 内共享，跨项目不能依赖命中 [G] |

API 缓存不以 Claude Code 的本地 session UUID 作为唯一共享条件；相同作用域中满足请求条件的不同会话可能共享前缀。[A][C]

Claude Code 实际还把 auto-memory 路径放入 system，并在会话开始包含目录、平台、shell、OS、Git 启动快照等，所以不同机器/目录通常形成不同前缀；同目录并发会话可能共享部分前缀，顺序启动还受 Git 快照变化影响。[C，Cache scope]

**因此**：同一个 session ID 不是命中保证；不同 session ID 也不是必定 miss。更不能把“共享缓存”理解为可以从供应商读取别人的提示词正文。

### 7.3 订阅不是 API 钱包

已知：[D] 说明订阅包含的使用量与 Session API 估算美元数不同；美元估算通常根据 token 数和标价在本地计算，实际账单以供应商结算为准。

未知：缓存读取与普通输入在每个订阅套餐、模型和时间窗口中的精确额度换算系数。本次官方资料不支持给出固定 `0.1×` 的订阅额度结论。

明确禁止的汇报：

- “API 读取只要十分之一，所以 Max 额度一定省 90%。”
- “显示 $X，说明订阅刚刚扣了 $X。”
- “cache hit rate 达到 95%，就能聊 20 倍久。”

可汇报：真实缓存读写量、API 模式的估算费用、订阅界面实际显示的额度变化，分别展示，不混成一个指标。

## 8. Bedrock、Vertex 与直连的差别

### 8.1 Bedrock

- Claude 支持的是需要 opt-in 的显式缓存体系；AWS 称顶层自动放断点也属于 Explicit Prompt Caching。不能将 AWS 通用页里 OpenAI/Nova 的 implicit 规则套给 Claude。[B]
- InvokeModel/Anthropic Messages 使用 `cache_control`；Converse 使用 `cachePoint`，其 `type` 为 `default`。Converse 的自动方式是经 `additionalModelRequestFields.cache_control` 传入，而不是直接把 Anthropic JSON 当作 Converse 请求。[B]
- 当前 AWS 支持表中本报告列出的 Claude 型号都列有 5m/1h 和最多四个断点；旧型号或表外型号要另查。仅支持 5m 的型号带 `ttl` 可能报 `ValidationException`，不能忽略错误后宣称已启用 1h。[B]
- AWS 当前列出的自动缓存支持包含 Haiku 4.5、Sonnet 4.6、Opus 4.7/4.8、Opus 5/5.5、Sonnet 5/5.5、Haiku 5.5；其他型号按模型卡确认。**表列支持缓存并不自动意味着支持顶层自动模式**。[B]
- 可缓存不保证每次命中；跨区域调度可能增加写入。只支持 on-demand，AWS 此页明确排除 batch inference API。[B]
- 费用以 AWS 的具体模型/Region/模式/合同价为准。Anthropic 直连倍率及绝对美元表不能作为 Bedrock 发票保证。[B][P]

**官方冲突的处理**：

[A] 当日 curl 全文 540 行说明 automatic caching 在除 Amazon Bedrock `bedrock-runtime` 外的所有平台可用；[B] 明确给了 InvokeModel 和 Converse 的自动缓存示例及型号名单。两者均在 2026-12-04 取回。

对于 Bedrock runtime，研究结论写成：**AWS 文档声明按所列模型支持，Anthropic 文档声明不支持，两者有冲突，本次不判定哪方滞后；上线前按精确模型 ID、Region、端点与真实 usage 验证，保留显式断点方案**。不能静默选择一个来源，或写“Bedrock 全部不支持/全部支持”。

### 8.2 Vertex AI / Google 官方页中的 Agent Platform 命名

- Google 当前 Claude 缓存页使用 Agent Platform 品牌文字，但 URL 仍是 Vertex AI 路径。本笔记沿用用户所称 Vertex，不把它和 Gemini 原生 context-cache API 混为一谈。[G]
- Google [G] 的示例使用请求块上的 `cache_control`；[A] 当日 curl 全文明确 automatic caching 在除 `bedrock-runtime` 外的所有平台可用，因此不能写“Vertex 不支持顶层 automatic”。这是原厂文档的支持声明，不是本机请求实测；Google 页示例采用显式块标记也不能作为不支持顶层方式的证据。
- Google 官方页列 5m 默认、可请求 1h；最多四个断点、按模型最低前缀长度，具体表见第 5 节。[G]
- 缓存是 best-effort；同 Google Cloud project 内可共享，不跨项目保证命中。[G]
- 请求仍提交原内容及缓存标记，不能当作上传一次后只传一个 Gemini cache resource name 的接口。[G]
- Google 页描述缓存写入/命中价格差异；具体美元价格按 Google 的模型与地区价表核对，不拿直连价表作发票。[G][P]

### 8.3 Claude Code 经网关

[C，Where the cache lives / Choose the TTL yourself]：

- gateway 原样转发缓存标记时，可以保留供应商侧正常行为。
- 网关返回明确指向 `cache_control` 的 400 时，当前 Claude Code 文档描述了一种回退：把中途系统上下文块的标记移到最后会话消息，并保持到 CLI 退出。该系统块改为未缓存输入，不能据此认为所有缓存都关闭。
- 网关吞掉标记仍返回成功，比明确报错难发现；整个历史可能按未缓存输入计费。
- 某些一小时请求信息通过 `anthropic-beta` header 传递，需要网关正确转发。不能据此推断所有原生 Messages API 的 `ttl: "1h"` 都必须由使用者添加同一 beta header。

**建议验证层次**：CLI 选择的 TTL → 出站标记/header → 网关转换 → 供应商实际 `usage`。仅看本地设置不够。

## 9. Claude Code 2.1.323 应关注的行为

以下以 2026-12-04 的官方说明及主会话提供版本为准；版本门槛低于 2.1.323 的项只说明版本条件满足，不代替运行验证。

### 9.1 TTL 默认和配置优先级

| 请求类别 | 订阅包含的额度内 | usage credits / API Key / 云供应商默认 |
| --- | --- | --- |
| 主会话：交互、`-p`、Agent SDK，以及主流程内 helper | 1h | 5m |
| 非主会话：子代理、fork、workflow、压缩、标题等 | 5m，少量由服务端控制的 helper 例外为 1h | 5m |

来源：[C，Which TTL each request gets]。不要把整场 Claude Code 的每个请求都当作一个 TTL。

设置示例只作说明，本次未写配置：

```json
{
  "promptCacheTtl": "1h",
  "subagentPromptCacheTtl": "5m"
}
```

有效值为 `5m` / `1h`，其他值忽略。两个设置及对应环境变量从 `2.1.242+` 提供。[C][F]

从高到低的优先级：

1. `FORCE_PROMPT_CACHING_5M=1`，覆盖两个请求类别。
2. 对应环境变量：主会话 `CLAUDE_CODE_PROMPT_CACHE_TTL`；非主会话 `CLAUDE_CODE_SUBAGENT_PROMPT_CACHE_TTL`。
3. 对应设置：`promptCacheTtl` / `subagentPromptCacheTtl`。
4. 子代理的 `experimental.cacheTtl` frontmatter，文档门槛 `2.1.248+`；订阅进入 usage credits 时这里的 `1h` 被忽略。
5. `ENABLE_PROMPT_CACHING_1H=1`。
6. 上述默认。

这是 TTL 的特定优先级，不应推导成所有 Claude Code 设置都按这个顺序。[C]

禁用开关有 `DISABLE_PROMPT_CACHING`，以及按默认模型别名的 HAIKU/SONNET/OPUS/FABLE 开关。按家族名字设置不一定覆盖用户手动固定的另一版本模型；需要全关时看总开关。[C]

### 9.2 续聊和 system prompt 快照

[E，System prompt flags in resumed conversations] 当前默认在第一请求构建并记录 system prompt，之后直到 compaction 使用该快照，包括 `--resume` / `--continue`。因此重启时换了 `--append-system-prompt` 文本，也可能要等压缩或新会话才生效。

| 文档门槛 | 行为 |
| --- | --- |
| `2.1.257+` | `--system-prompt-snapshot off` 可要求每次请求重建 |
| `2.1.265` 之前 | 传 system prompt flags 本身会关闭快照，除非显式开 `on` |
| `2.1.268` 之前 | 不获取 feature flags 的部署，包括部分云供应商，快照开关不生效，仍逐请求重建 |
| 当前 bare / `CLAUDE_CODE_SIMPLE=1` | 非 cloud session 默认不记录，除非显式 `on` |

这些规则与升级时 prompt 变化一起解释：**新会话**常在升级后全新建缓存；**旧会话续聊**默认可先保留旧 prompt，压缩后切到当前 prompt。不能笼统说每次升级恢复聊天一定全失效，也不能说升级完全不影响。[C][E]

[H] 说明普通从 transcript 恢复时 `--settings`、`--mcp-config`、`--plugin-dir`、`--add-dir`、工具访问 flags 等一般需再传；正在运行的 background session attach 等有例外。对 imux，恢复逻辑若漏掉启动设置，既可能改变能力，也可能改变缓存。这里是待核对风险，不是已经发现的产品 bug。

### 9.3 MCP、权限与项目文件

- upfront tools 集合变化会损失前缀；启用 tool search 的当前 Claude Code 可保持首请求工具表，把后来 MCP 工具作为 deferred definitions 加载，从而降低连接变化对缓存的影响。[C]
- 无 tool search 时：新工具加入或用户主动移除会失效；服务器意外掉线不一定删除已发送定义。不要把“连接状态变化”一概等同“工具表变化”。[C]
- permission mode 通常追加会话指令；裸工具名称 deny 会移除工具定义，两者缓存影响不同。[C]
- 根目录/用户 CLAUDE.md 在会话开始读取，期间编辑不会改写过去上下文；`/clear`、`/compact` 或重启重新加载。nested CLAUDE.md、路径规则按需加载。[C]
- 编辑已经读过的源码文件，不会追溯修改历史工具结果；因此不等于立即整段 miss。[C]
- 不可为了缓存稳定而隐瞒权限变更或继续向模型暴露已禁止能力；缓存是优化条件，正确行为优先。此句为工程取舍。

### 9.4 压缩到底付哪笔钱

[C，Compacting the conversation]：

1. 先用原 tools/system/history 加摘要指令发一笔总结请求。缓存热时可以读原前缀；冷时会重处理长历史。
2. 生成摘要要付输出费用。
3. 后续主会话改发摘要及保留内容，conversation 层需新建缓存；project context 重载并随会话层重建，即使磁盘文件未变。
4. system 层若仍是当前 prompt 可继续命中；旧快照需升级为当前 prompt 时该层也重建。

因此“离开前趁热压缩”与“隔夜回来再压缩”的第一笔成本不同。但不能无条件自动压缩：摘要会丢失细节，且只再问一次很短问题时，压缩的额外生成费可能不值得。

### 9.5 已有 idle compaction，不要重复做一套

[F，idleCompaction] 当前默认开启，但需同时满足：

- 交互终端、VS Code chat，或在本机/SSH 运行的 Desktop Code 会话；
- auto-compaction 开启；
- 主会话使用一小时缓存；
- 上下文达到阈值，默认 200,000 tokens；
- 自最后请求约一小时，机器仍保持唤醒。

设置 `idleCompaction: false` 可关闭，门槛 `2.1.290+`；`/config` 行为门槛 `2.1.302+`；`2.1.314` 之前无法获取 feature flags 的场景还会受限制。本机报告 `2.1.323` 超过这些门槛。

`CLAUDE_CODE_IDLE_COMPACT_MIN_TOKENS` 可设置阈值，最小按 100,000 处理。官方说明默认 200,000 对 200K context window 可能根本来不及触发，普通 auto-compaction 会先发生。不能以“开了默认项”宣布每个长会话都会在闲置时压缩。

这里不是一直续命，而是在过期前付一次摘要成本、降低以后需要重读的历史长度。睡眠、退出进程、未达阈值都不能保证执行。文档显示执行后会有明确压缩通知；imux 不应掩盖用户原始历史已经被摘要替换的事实。

### 9.6 模型、effort 与子代理

[C] 当前说明：模型切换、fast mode 切换可带来全前缀重建；多数模型更改 effort 也会如此。文档列出直连 API Key/订阅在 Fable 5.1 及以后、Opus 5.5、Sonnet 5.5、Haiku 5.5 上的 effort 保缓存例外，并对云平台、HIPAA、禁用实验 beta 等场景列例外。这里只记录官方声明，不据此声称 `2.1.323` 已实测这些型号。

普通 subagent 有自己的 prompt/tools，不能默认读取父会话全部缓存；fork 继承相同请求前缀时可读父缓存。父会话收到子代理结果是尾部追加，通常不破坏已有父前缀。独立子代理、fork、主会话都要按各自 usage 和 TTL 统计。[C]

## 10. 对 imux 的研究建议与验证方案

本节是**基于以上证据的设计建议**，没有实施。

### 10.1 优先顺序

1. 先把 token 读/写/普通输入和计费方式分清，知道实际损失来自冷恢复、前缀变化还是根本没有缓存。
2. 保持恢复会话所需配置与稳定注入一致；变化的运行状态尽量尾部追加，避免无意义地改变 tools/system。
3. 对 API 按量用户评估主会话 `1h`，保留非主会话 `5m` 作为可比较方案；不向所有供应商无条件注入一小时。
4. 优先复用 Claude Code 已有的快照和缓存统计，确认实际版本、有效 TTL 与读写状态；同时查看原生 idle compaction 是否开启，避免它违背保留完整上下文的目标。
5. 只有用户接受信息损失时，才把趁热压缩作为备选；明确其摘要生成费和无法保留全部细节的代价。保留全文时优先观测、稳定前缀与原生 TTL，超出期限后接受并如实估算冷恢复成本。
6. 只有取得真实前缀、供应商支持和成本数据后，才讨论主动预热；不将其命名为免费保活。

### 10.2 后续最小验证矩阵（本次均未运行）

记录 CLI `2.1.323`、精确模型 ID、端点/Region、鉴权类型、网关及转换、有效 TTL、prompt 快照模式、MCP 工具清单和每次 usage。

| 验证 | 观察什么，能区分什么 |
| --- | --- |
| 同前缀第二次调用 | creation 转为 read，验证真实读缓存，不只看响应变快 |
| 5m 与 1h 分别超时前后 | 用 TTL 分项确认实际写入期限；用 read/write 确认冷恢复，不只看设置 |
| `--resume` / `--continue` 与新会话 | 历史恢复与前缀命中分开，记录是否传回 `--settings` / MCP flags |
| 改 append prompt，快照 on/off | 验证修改何时生效以及 usage 影响，不能以没失效推断指令已生效 |
| 增减 upfront/deferred MCP 工具 | 区分工具集合是否真正改变，不只模拟服务器断开 |
| warm compact / cold compact | 分别统计摘要请求和摘要后首请求，总账包含两者 |
| idle compaction | 阈值、TTL、autoCompact、机器唤醒条件及压缩通知，不能只测配置可保存 |
| API / subscription / usage credits | API dollars、订阅额度、额外计费三列分开 |
| Bedrock runtime / Mantle / Vertex | 按模型验证自动和显式请求，区分“不支持字段报错”和“成功但未达到缓存门槛” |
| 网关保留/拒绝/丢弃标记 | 确认是否回退以及 usage 是否缺失，不把 HTTP 200 当缓存成功 |
| 并发首请求 | 首次响应前后分别发后继请求，识别重复写入成本 |

要观察 usage 的 CLI 示例（**未执行，会产生真实请求和费用**）：

```text
claude -p "hello" --output-format json
```

`hello` 单独很短，不能保证达到门槛；Claude Code 自带 tools/system 可能使总前缀足够。读取 `usage.cache_creation` 可证明这次有写入的 TTL；零写入不证明 TTL 设置无效，因为可能已经命中或未达门槛。[C][A]

## 11. 已知、未知与交付核对

### 11.1 尚不能承诺的事项

- 无真实请求证据，不能承诺本机 2.1.323 的全部请求已使用期望 TTL、网关未改写、具体模型已开通。
- 不能从 API 读取折扣计算订阅额度比例；也不能仅用 `/usage` 本地美元估算替代账单。
- Anthropic 与 AWS 的自动缓存支持口径冲突尚待指定端点验证。
- Google project 与 Anthropic 汇总 organization 字样的映射，以及 AWS account/Region 的精确共享边界，不作跨租户共享承诺。
- 未测本机 idle compaction 的有效阈值、是否会触发；没有宣布已验证保活或省钱。
- [D] 与仓库镜像提过“从摘要续聊”的提示，但本次在线 [H] 没有取得对应完整章节；不据此推断具体门槛、实现或本机必有该 UI。已确认的功能是 `/compact` 与 [F] 的 idle compaction。
- 未确定旧于当前供应商支持表的模型状态；未编造版本号、发布日期或 SDK 功能实测。

### 11.2 仓库交付清单的适用性

| 检查项 | 本次处理 |
| --- | --- |
| 面板、标签图标、终端菜单、消息横线、设置页等入口 | 不涉及产品改动；研究建议未落实为新入口 |
| 说话触发的 session/mobile MCP | 不涉及工具增删；未注册或调用保活动作 |
| Claude Code / Codex / Pi | 本篇只研究 Claude Code；Codex、Pi 交由主会话独立研究，不将 Anthropic API 规则冒充其 CLI 行为 |
| 手机桥接 | 不改绑定、转发和状态；特别指出真实会话保活消息会污染历史/触发回复的风险 |
| macOS / Linux / Windows | 不改路径、进程或命令生成；后续若实现设置注入，必须三平台核对 |
| 多语言 | 不新增产品文案，不涉及语言资源同步 |
| README、guide、plugin.xml、截图、宣传视频 | 未增删产品功能，不涉及同步；只新增本研究笔记 |
| 开关开关、预约取消、解绑、恢复、重试、状态复原 | 不涉及新状态机；建议中的 TTL/压缩若后续实施，必须可查看有效状态并可关闭/恢复，不把研究建议当已交付功能 |
| 测试与平台兼容验证 | 无产品代码/平台 API 变更，不运行编译、JUnit 或 verifyPlugin；本次是文献核对，不是运行验证 |

**唯一写入文件**：`docs/research/2026-12-04-cache/anthropic-claude.md`。没有修改官方镜像、产品代码、用户配置或会话记录。
