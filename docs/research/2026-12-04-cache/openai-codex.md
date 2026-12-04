# OpenAI 与 Codex 缓存研究

核查日期：2026-12-04。本文是研究记录，不是已经上线的功能或费用承诺。

## 证据范围

- 本机 `codex --version`：`codex-cli 0.173.0`。
- Codex 源码固定到官方 `rust-v0.173.0` 标签，没有把 main 的行为当成本机行为。
- OpenAI Python SDK 固定到 `43b6ff60b2751dcb25167d6b010e603d31b9b5b0`，提交日期 2026-12-03。
- OpenAI Cookbook 固定到 `dfd760b4de0bd175b51ad05b9b5260c36dfea09c`，提交日期 2026-11-16。
- 官方开发文档最初直连返回 403，先由官方 GitHub API 读取 SDK、Cookbook 和 Codex 原文；随后通过本机已有代理成功取得当日官方缓存指南全文，保存于 `.reference/cache-research-2026-12-04/openai-prompt-caching.md`。没有修改代理设置。规则冲突时以下优先采用当日官方指南，并保留与 SDK/Cookbook 的差异。
- 本次没有向模型 API 发付费测试请求。以下区分官方声明、源码行为和需要运行验证的事项。

## 一、不能用一张旧规则表覆盖所有 OpenAI 模型

官方 `Prompt_Caching_201.ipynb` 开头明确限定：该指南只适用于 GPT-5.6 之前的模型。当日缓存指南进一步细分 GPT-5.6 及之后、GPT-5.5 / Pro、其他旧模型。不能把旧表中的阈值、期限、价格直接套给新模型。[O0][O1][O2]

| 项目 | 旧机制，Cookbook 明确限定 GPT-5.6 之前 | 新机制，当前 SDK 注释写明 GPT-5.6 及之后 |
| --- | --- | --- |
| 主要参数 | `prompt_cache_key`、`prompt_cache_retention` | `prompt_cache_key`、`prompt_cache_options`、内容块的 `prompt_cache_breakpoint` |
| 模式 | 自动前缀缓存 | 默认 implicit；可选择 explicit |
| 长度 | 当前指南：门槛随请求设置变化；GPT-5.5 断点间隔 2048，报告扣除隐藏内容后向下取 128 的倍数；不能把旧 Cookbook 的 1024/128 当成所有型号的内部切块 | 1024 个可见输入 token；OpenAI 隐藏系统内容不计入门槛；按实际可用断点报告 |
| 寿命语义 | retention 是最长保留策略，不是保证一直存在 | SDK 将 `ttl` 描述为写入缓存的最短寿命 |
| 期限参数 | `in_memory` 一般闲置 5–10 分钟、最多一小时；`24h` 通常约 30 分钟、最多24小时。GPT-5.5/Pro 只支持24h；其他型号按支持表 | Responses 中 `30m` 默认，或 `12h`；可在显式断点覆盖当次默认值 |
| 写入计费 | 无额外缓存写入收费；读价依模型 | 30m 写为普通输入的1.25倍；12h写为2.5倍；多数读为0.1倍，GPT-6.2 Astra/Sol、GPT-6.1 Sol/Terra 为0.05倍 |
| 读取能否续期 | 不能把最长保留当作确定倒计时 | 30m读续到至少本次读取后30分钟；若命中尚有效12h覆盖，取原到期与新30m的较晚者，不重置12h时钟 |

SDK 同时保留旧 `prompt_cache_retention`，注明 deprecated，并说明它与新 `prompt_cache_options.ttl` 独立、不互相作用。不要把“最长可保留 24 小时”理解为“最短保证 24 小时”。[O2]

新参数补充：[O2]

- `mode=implicit`：自动设置一个隐式断点，并写入最近三个显式断点。
- `mode=explicit`：不设隐式断点，最多写入最近四个显式断点；没有显式断点时不会使用提示缓存。
- **文档与 SDK 有差异：** SDK 注释写“最近80个断点”，当日指南写显式模式查首2个和最近50个；隐式模式再查隐式断点、最多20个较早合格消息末尾及初始连续developer块末尾。本文按当日指南解释服务端，不据 SDK 注释硬编码80。
- `prewarm=true` 可以准备缓存而不生成输出，但“不生成输出”不等于“没有输入或缓存费用”。
- `comparison_response_id` 请求比较诊断，且注释限定 feature enabled；不能假定每个账号都可用。
- 新模式不能凭相同参数名推定第三方兼容服务也支持。

### 1.1 长期限不是免费升级

30m升级12h会对升级部分重新收12h写费，不抵扣已经付过的30m写费。一次请求中多个断点覆盖同一 token，只按覆盖它的最长写入寿命计一次；后面的12h断点会把它之前的整个前缀纳入12h覆盖，不能把“前面短、后面长”当成只给后面买长缓存。[O0]

TTL 的最短保证是**缓存读取价格的适用资格**，官方明确不保证每个请求都复用物理KV或降低延迟。Imux需要分开“享受读价”与“实际计算加速”，不能用响应变慢断言失去费用优惠。[O0]

### 1.2 保留文本还不够，必须有可匹配的边界

首次隐式缓存到一条消息的末尾，下一次把同一消息内容从A改成A+B，原A末尾可能已不是候选边界，即使前面的token全相同也不能复用该断点。合适时保留原消息并追加新消息，或者在两次请求中都保留A后的显式断点。隐式切显式模式时也应保留原隐式末尾对应的显式边界。[O0]

从GPT-6.2起，Responses顶层`instructions`放在input之后、每轮按普通输入收费，也不随previous_response_id继承。可重复指令要放到input中的初始developer消息才有缓存资格。这是API规则，不表示可以随意替换CLI原有的指令层级或优先级。[O0]

## 二、命中依赖内容和路由，cache key 不是永久存档编号

旧机制官方 Cookbook 的核心要求是前缀一致，工具定义、顺序、输出 schema 和消息内容都会参与。把新消息追加到后面有利于重用；改写历史前部或频繁压缩可能丢掉较长的共同前缀。[O1]

旧模型的`prompt_cache_key`有助于路由稳定；新模型由OpenAI自动优化路由，key主要用于分组缓存复用和归账，也能减少跨用户命中探测。两种情况都不能让不同前缀强行命中，key也不替代应用鉴权。当前指南建议旧模型每key聚合流量约15 RPM以上时稳定分桶，不能把旧Cookbook的“前缀+key”描述当成永久固定限额。[O0][O1]

对 Imux 的含义：

1. 保持插件生成的固定说明和工具定义稳定，比擅自改所有会话的 key 更稳妥。
2. 不把所有用户、所有模型、所有任务统一使用一个 key 当成优化。
3. HTTP 连接复用、WebSocket 预连接、`previous_response_id` 和模型 KV 缓存是不同机制。
4. 本地会话文件保留得再完整，也不能据此证明远端缓存仍在。

## 三、Codex 0.173.0 实际发送什么

### 3.1 会话路由

`core/src/client.rs`：

- `prompt_cache_key()` 按 `SessionDerived`、`Custom` 或 `Omit` 策略决定请求体中的 key（约 784–809 行）。
- 默认策略是 `SessionDerived`。普通情况派生自线程；特殊内部会话和 override 有专门路径。
- 源码注释指出 ChatGPT 接入根据 Responses 的 `session-id` header 派生缓存亲和性；实际会话身份还另外记录在元数据中（约 811–818 行）。
- 官方 `prompt_cache_key.rs` 测试验证了跨 turn 的策略、子智能体继承以及短期 fork 的缓存路由共享，但本次只阅读了测试，没有运行它们。[C1][C2]

因此：原会话恢复、内部 fork、新建会话不是简单的“全部共用”或“全部重建”。而即便保持同一 key，缓存也仍受内容和服务端寿命影响。

### 3.2 TTL 内部存在，但普通终端入口未开放

固定标签源码证据链：

1. `protocol/src/turn_input.rs` 定义 `PromptCacheTtl::{ThirtyMinutes,TwelveHours}`，序列化为 `30m` / `12h`，并放在 `TurnStartOptions.prompt_cache_ttl`。[C3]
2. `core/src/session/turn_input.rs` 把值传到 `NewTurnContextOptions`；`session/turn_context.rs` 保存到当轮上下文。[C4]
3. `core/src/client.rs` 在构造请求时，把它转换为 `prompt_cache_options: { ttl }`；缺省为 `None`。[C1]
4. **普通 app-server 的 `turn_processor.rs` 构造 `TurnStartOptions` 时显式设置 `prompt_cache_ttl: None`（约 737 行）。**[C5]
5. 检查该版本 `core/config.schema.json` 没有发现可设置这个 TTL 的常规配置键。TUI 的用户提交路径走 app-server。[C6]

这支持的结论是：不能给 Imux 写一个未经支持的 `-c prompt_cache_ttl=...` 就宣称已经生效。内部 Rust 接口能传值，不等于终端 CLI、公共 app-server 参数或 ChatGPT 订阅允许用户控制它。

未来版本如开放入口，应重新核对整条传递链，并检查实际请求，而不是只检测参数是否被 CLI 接受。

### 3.3 不要把 prewarm 当作已经实现缓存保活

Codex `client.rs` 顶部及流式请求路径把 WebSocket `generate=false` prewarm 描述为连接准备、路由及增量状态重用。这不能单独证明它延长了模型提示缓存，更不能证明免费保活。SDK 的 `prompt_cache_options.prewarm` 也不能因为名称相似就与之等同。[C1][O2]

## 四、可读取的用量数据

官方 Python SDK `response_usage.py`：[O3]

```text
usage.input_tokens
usage.input_tokens_details.cached_tokens
usage.input_tokens_details.cache_write_tokens
usage.input_tokens_details.cache_write_tokens_details.ttl_30m_tokens
usage.input_tokens_details.cache_write_tokens_details.ttl_12h_tokens
usage.output_tokens
usage.output_tokens_details.reasoning_tokens
```

Codex 0.173.0 `codex-api/src/sse/responses.rs` 把 `cached_tokens` 和 `cache_write_tokens` 映射到：

```text
cached_input_tokens
cache_write_input_tokens
```

该文件中的 `parses_cache_write_token_usage` 测试给出了 `input=100, cached=40, write=60, output=10, total=110` 的例子：这些输入细分不能再叠加到总输入上，否则重复计数。当前查看的这个解析结构没有保留按 30m/12h 分拆的写入量。[C7]

Imux 目前的 `SessionUsage.kt` 只从 Codex 的 `total_token_usage` / `last_token_usage` 读取 `total_tokens`。所以“原始 CLI 已有的缓存读写字段没有被这个统计模型保留”是本轮已确认的问题范围，**不是已经证实缓存命中率低**。

还需用匿名化真实会话样本核实：

- 所用接入渠道是否每次都输出缓存读写字段；
- 当轮、累计字段是否均有这些值；
- 中断和失败请求的用量是否完整；
- 订阅额度与这些字段的关系，不能用 API 美元价格直接换算。

## 五、目前可以充分利用的部分

| 操作 | 证据和边界 |
| --- | --- |
| 保持原会话、模型、服务商及插件固定说明稳定 | 有利于重用；不保证仍在有效期或同一缓存节点 |
| 记录每次请求实际读写量和身份变化 | 可以诊断冷请求；不要仅用进程存活时间代替请求时间 |
| 展示“上次实际命中”和“本次可能冷启动” | 可以做；“现在一定有效、还剩 N 分钟”证据不足 |
| 给 API 接入配置延长期限 | 必须同时有模型、API、CLI 入口支持；当前普通 Codex TUI 路径未证实可配 |
| 用摘要代替旧历史 | 改变上下文，非无损优化；摘要请求本身可能产生费用 |
| 定时发一句话保活 | 不应默认做；可能改历史、产生输出和后台动作。30m续期规则已知，但不等于终端具备无副作用重放入口，也不等于12h免费重新起算 |

## 六、缺口清单

以下不能从本次拿到的源码中推断：

1. 新机制中每个具体模型、地区、服务档位的绝对价格和长上下文价格，不能只用统一倍率算美元。
2. 服务端缓存诊断在不同账号/渠道是否开放；SDK80与官方first2/latest50差异的部署边界。不能据此编造实际服务器的内部状态。
3. ChatGPT 登录的 Codex 是否与直连 API 有相同的期限、价格或额度换算。
4. 第三方 OpenAI 兼容服务是否实现并转发新参数、缓存 key、用量字段。
5. SDK 的 main 与用户部署服务是否已经同步发布。

这些项应保持 unknown，不能落成通用默认值。产品实现前，应补齐所选模型/渠道的官方资料或受控测试。新机制的门槛、写费及30m读取续期已由当日官方全文补齐，不能再把最初网络失败时的“未核实”状态当最终结论。

## 官方来源

下列源码通过 GitHub API 成功读取；O0经本机已有代理取回官方全文。网址保留便于复核，行号依本文固定版本。

- [O0] 2026-12-04当日官方缓存指南：`https://developers.openai.com/api/docs/guides/prompt-caching.md`；本地留档`.reference/cache-research-2026-12-04/openai-prompt-caching.md`。本文件规则优先采用它，SDK说明不一致处已标注。
- [O1] OpenAI Cookbook `examples/Prompt_Caching_201.ipynb`，提交 `dfd760b4de0bd175b51ad05b9b5260c36dfea09c`：`https://github.com/openai/openai-cookbook/blob/dfd760b4de0bd175b51ad05b9b5260c36dfea09c/examples/Prompt_Caching_201.ipynb`
- [O2] OpenAI Python SDK `response_create_params.py`，提交 `43b6ff60b2751dcb25167d6b010e603d31b9b5b0`：`https://github.com/openai/openai-python/blob/43b6ff60b2751dcb25167d6b010e603d31b9b5b0/src/openai/types/responses/response_create_params.py`
- [O3] 同提交 `response_usage.py`：`https://github.com/openai/openai-python/blob/43b6ff60b2751dcb25167d6b010e603d31b9b5b0/src/openai/types/responses/response_usage.py`
- [C1] `https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/core/src/client.rs`
- [C2] `https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/core/tests/suite/prompt_cache_key.rs`
- [C3] `https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/protocol/src/turn_input.rs`
- [C4] `https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/core/src/session/turn_input.rs`；`https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/core/src/session/turn_context.rs`
- [C5] `https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/app-server/src/request_processors/turn_processor.rs`
- [C6] `https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/core/config.schema.json`；`https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/tui/src/app/user_turn_submission.rs`
- [C7] `https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/codex-api/src/sse/responses.rs`
