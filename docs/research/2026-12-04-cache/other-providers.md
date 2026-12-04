# Gemini / Vertex、DeepSeek、Qwen、Kimi、GLM 缓存规则核实

研究日期与在线抓取日期：**2026-12-04（Asia/Shanghai）**。目标：Imux 在不换低档模型、不删除或压缩上下文的前提下减少缓存相关费用。仅研究，未修改产品代码，未使用付费 API 实测。

## 结论与证据边界

- 优先保持实际请求的稳定前缀、完整历史和工具定义一致，再根据具体提供商、模型、接口观察缓存用量。自动缓存通常不要求客户端保存缓存 ID，但也不代表确定命中。
- **Google 显式 `cachedContent` 过期不能当成服务端自动回退。** 客户端必须保留可重建的原始内容，重建缓存后重试，或移除缓存引用并补回完整内容。只去掉缓存 ID、仍只发新问题，会丢上下文。详见第 1 节。
- API 格式兼容不等于缓存协议兼容。阿里内容块上的 `cache_control`、Kimi 顶层 TTL 配置、Google 缓存资源引用，不能互换；usage 的包含关系也不同。
- 不建议为“保温”额外发请求：隐式缓存可能提前淘汰，读请求本身也计费。显式缓存需核算写入与存储成本，不能只展示命中折扣。
- 规则必须绑定日期和版本。本次已发现 DeepSeek 前缀匹配规则、Kimi 写入收费、Google 型号与接口限制发生变化；不得沿用旧文章中的统一门槛、统一 TTL 或“写入永久免费”。

**获取方法与局限：** `web` 搜索及打开多次返回空内容，用户提示恢复后再次打开官方 Markdown 仍为空；随后用 `curl -L` 读取官方正文，优先 `.md`。Google 直连多次超时；通过 `scutil --proxy` 查到本机已有代理 `127.0.0.1:7890` 后取得正文，未修改网络配置。Moonshot 旧路径返回的是 Quickstart，不能作为缓存证据；通过官方 `llms.txt` 找到新页面。GLM 初始猜测路径返回 404，随后同样通过官方索引定位。

以下 [G1] 等编号对应末尾官方 URL、抓取日期和短证据。它们是**当日在线页面快照的研究记录，不是所有历史版本的保证**；未下载完整原文归档。未做带鉴权的命中、过期、跨账号隔离实验。未知项明确保留。

## 1. Google Gemini API 与 Vertex AI

### Gemini API：按接口和模型拆开

依据 [G1–G5]。旧 `ai.google.dev` 文档本次重定向到 `aistudio.google.com`，表中记录的是重定向后的官方规则。

| 项目 | 隐式缓存 | 显式缓存对象 |
| --- | --- | --- |
| 启用与对象 | Gemini 2.5 及以后默认启用，不必创建对象 | `generateContent` 下创建 `cachedContents`，随后引用资源名；当前文档限定 Gemini 3 / 2.5，Gemini 4 与 Interactions API 不支持 |
| 命中条件 | 从首 token 开始匹配，变化位置之后无法复用；不是任意相同段落 | 缓存内容作为请求前缀；使用同模型的有效缓存资源，追加新内容 |
| 最低长度例子 | `gemini-3.8-flash`、`gemini-3.1-pro-preview`、`gemini-4-neon`：4,096 tokens | 文档明确随型号变化；本次未取得足以逐型号确认的显式最低长度表，不能把隐式表直接当显式契约 |
| TTL | RAM 最长约 24 小时，best-effort；Gemini 4 还可能将淘汰前缀保存在加密 SSD，最长约 12 小时；均可能更早淘汰 | 默认 1 小时；创建时设 `ttl`，可更新 `ttl` 或 `expire_time`；Gemini API 指南称 TTL 无上下界 |
| 是否保证/刷新 | 不保证保留窗口或节省金额；定期请求不能保证留存，也未承诺“命中后重新计满 24 小时” | 已创建对象在 TTL 内有保留语义；未见访问自动延长承诺，续期应调用更新 API |
| 写、读、存储 | 无独立写入附加费、无存储费；未命中输入正常收费，命中部分按模型和服务档位折扣收费 | 命中输入收费，另按 token 数和保存时长收费；本次 Gemini API 文档未明确单列创建计算费，不能套用 Vertex 的创建收费规则 |
| usage | GenerateContent REST：`usageMetadata.cachedContentTokenCount`；Python：`usage_metadata.cached_content_token_count` | 同左；缓存 create/get/list 的 usage metadata 另提供缓存大小，不等于发生了一次生成读命中 |

Interactions API 则读取 `usage.total_cached_tokens`，不能沿用 GenerateContent 字段。缓存 token 仍占模型上下文和常规 TPM 配额，不会扩大窗口。[G1–G2]

**型号特定规则：** Gemini 4 的请求还涉及末尾 2,050-token 重算窗口，短后续轮次可能重新处理上一轮末尾；不能将“前缀一致”解释为“全部历史均享折扣”，也不能把这条规则推广到 Gemini 3 / 2.5。[G1]

**收费例子，仅 Gemini API Standard 付费档：** `gemini-3.8-flash` 在截至 2026-12-31 的价格是普通输入 $0.75 / 百万 tokens、缓存读 $0.075 / 百万 tokens、显式存储 $0.50 / 百万 tokens·小时。页面已列出 2027-01-01 的新价格，那是未来规则，不用于本报告当天成本计算。不能据此推算 Vertex、Priority、音频或其他模型价格。[G3]

**隔离与参数：** 隐式缓存按项目隔离，不跨项目共享；这不等于同一项目内每个终端用户独立隔离。[G1] 显式对象用 Gemini 原生缓存 API 创建，生成时带 `cachedContent` / SDK `cached_content`。OpenAI 库适配也需提供 Google 扩展；[G5] 的 Python 示例是：

```python
extra_body={
    "extra_body": {
        "google": {"cached_content": "cachedContents/<id>"}
    }
}
```

这是官方 OpenAI SDK 示例的参数层级，不能据此将相同嵌套直接复制到任意代理或原始 REST 请求。当前 Interactions 与 Gemini 4 不支持显式缓存，不能为省缓存费自动切换模型去套这条路径。[G1–G2, G5]

### Vertex AI：不能照抄 Gemini Developer API

依据 [V1–V3]。旧 Vertex 文档本次重定向到 Google Cloud 的 `gemini-enterprise-agent-platform/models/` 路径。这里仍用 Vertex 表示用户指定的 Google Cloud 接入路径。

- **机制：** 项目默认启用隐式缓存，支持的模型可创建显式缓存；资源名包含 `projects/{project}/locations/{location}/cachedContents/{id}`。两种模式均以响应 `usageMetadata.cachedContentTokenCount` 观测命中。
- **最低长度：** 当前限制表对 Gemini 2 family 列 2,048；对 Gemini 3 的部分型号列 4,096，但明确将 **Gemini 3.8 Flash 隐式缓存**等例外列为 **6,144**。这与 Gemini API 的 4,096 不同；选择端点时必须一起选择其规则。
- **TTL 与刷新：** 隐式前缀创建后不晚于 24 小时失效，多数更早被淘汰；不能推导为滑动 24 小时保证。显式默认 60 分钟，最短 1 分钟，无最大保存时长；通过更新 TTL / 绝对到期时间续期，访问不是文档规定的续期操作。
- **费用：** 当日适用的一般规则是创建隐式或显式缓存的输入按普通输入价收费；显式另收存储费，隐式不收独立存储费。Gemini 3 / 2.5 显式命中部分的折扣为 90%；输出与未缓存输入另计。完整区域/型号价格未在本报告铺开。
- **边界：** 显式创建可能与隐式缓存交互，产生声明内容以外的额外缓存；Gemini API [G2] 却写明显式请求不叠加隐式折扣。二者不能合并成统一结论。
- **隔离：** 按 Google Cloud project number 隔离，不跨项目共享。项目内多用户的权限边界仍需应用维护；显式对象还需正确项目、位置与访问权限。
- **日期警告：** [V1] 已预告 **2027-01-12** 起 Gemini 4 Hydrogen 等支持 TTL cache control 与默认 1.25 倍写入价。该日期晚于研究日，**不当成 2026-12-04 已生效能力**。

### 显式缓存过期：错误边界与客户端恢复

**已核实：** Gemini API [G2] 说明 TTL 后自动删除，且缓存 API 只能读回元数据，不能取回原内容。Vertex [V2–V3] 明确过期缓存不能继续使用或更新，需要重新创建。官方 Python SDK 测试 [G6] 对错误资源名、错误后端缓存引用分别记录 `INVALID_ARGUMENT`、`PERMISSION_DENIED` 或 `NOT_FOUND`，并注明这些资源有过期和权限问题。

**尚未核实：** 本次没有用付费账号实际创建短 TTL 缓存并等到过期；未找到“单纯过期在所有 Gemini/Vertex 端点固定返回哪一个 HTTP 状态码”的官方契约。[G6] 不是专门断言过期状态码的测试，不能拿它证明“过期一定 404”或“过期一定 403”。更不能声称带失效引用的请求会自动按完整原文继续生成。

**客户端要求（研究建议，不是已实施功能）：**

1. 保存原模型、完整缓存源内容、系统指令、工具定义、文件引用及必要权限信息；缓存 ID 不能替代持久会话。文件引用本身过期时，也必须有重新上传/读取的来源。
2. 未过期且继续使用时，可显式更新 TTL；到期后创建新对象，不能对已过期对象无限续期。
3. 对请求失败，结合 `expireTime`、响应错误详情、模型/项目/区域核查缓存是否失效；不能把所有权限错误都当过期并自动重试。
4. 确认失效后，选择同模型重建缓存再请求，或者移除缓存引用并把原本缓存的全部内容补回普通请求。若原文无法恢复，应明确失败，不能悄悄用残缺上下文回答。
5. 只在确认生成未成功时做受控重试；不能重复执行已成功的工具副作用。UI 应能呈现恢复、失败和普通计费状态。

## 2. DeepSeek 原生 API

依据 [D1–D3]，特别区分当前指南和 2024 年发布公告。

| 项目 | 2026-12-04 核实结果 |
| --- | --- |
| 自动 / 显式 | 默认自动磁盘缓存，无需改请求或主动创建对象；本次未见显式对象/TTL 管理 API |
| 前缀命中 | 当前 SWA 规则要求完整匹配已经持久化的前缀单元。请求输入末尾、输出末尾、检测到公共前缀时、长文本固定间隔都可能产生单元 |
| 例子 | `A+B` 后发 `A+C` 不必然立即命中 A；指南示例在系统识别并持久化 A 后，第三次 `A+D` 才命中。不是只要共同开头就保证第二次命中 |
| 最低长度 | 2024-08-02 公告写 64-token 存储单元、小于 64 不缓存；当前指南已更改匹配机制且未给出固定间隔数值。**不能将 64 当作当前 V4.1 全型号门槛**，现行数值未知 |
| TTL / 刷新 | 构建需数秒；闲置后通常数小时至数天清理；best-effort，不保证命中。无客户端可设 TTL，未明确每次命中按何时长重置 |
| 写 / 读 / 存储 | 当前价目表区分输入 hit、miss 与输出，未列独立写费。旧官方公告称无额外缓存费、存储免费；当前指南未重新承诺此项，长期存储免费政策应保留日期边界 |
| usage | `usage.prompt_cache_hit_tokens`、`usage.prompt_cache_miss_tokens`；不要只认 OpenAI 的 `cached_tokens` |
| 隔离 | 官方 2024 公告称按用户隔离、互不可见；当前页未细化同用户多个 API key、组织、项目之间的边界 |
| 客户端 | 保留完整 messages 和真实前缀；无需 `cache_control`。OpenAI/Anthropic/Responses 格式支持不能证明其缓存字段、断点、TTL 跟对应原厂相同 |

价格只举当前表中一个例子：`deepseek-flash` 对应 `DeepSeek-V4.1-Flash-1017`；每百万输入 tokens 峰时 miss $0.30、hit $0.006，非峰时各减半。旧模型别名可能被服务端映射到新模型；要记录实际型号，不能用历史 `deepseek-chat` 或 V3 报价计算今天节省额。[D2]

**未知与风险：** 当前数值门槛、固定持久化间隔、跨 API 协议是否共享同一缓存、精确淘汰/刷新策略、用户内 key 级隔离未取得现行官方承诺。隐式未命中时完整请求仍可计算，这是客户端保留上下文的前提，不是保留窗口保证。

## 3. 阿里 Qwen / DashScope（Model Studio）

依据 [A1]，页面标注更新时间 2026-12-04。以下 Qwen 示例选当前支持列表中的 `qwen-plus` / `qwen3-coder-flash`；**型号和部署地域必须同时匹配支持表**。阿里托管的 Kimi、GLM、DeepSeek 不自动继承原厂规则。

| 项目 | 隐式 | 显式 |
| --- | --- | --- |
| 开启 / 对象 | 支持型号自动开启、不能禁用 | messages 的 content 块加 `cache_control: {"type":"ephemeral"}`；是断点标记，不是 Google 式可按 ID 引用的独立对象 |
| 命中 | 重复前缀，概率不保证 | 自标记向前查最多 20 个 content blocks，取最长匹配前缀；最多 4 个有效标记，超出时只有最后 4 个生效 |
| 最低长度 | 所述 Qwen 模型 1,024 tokens，仅达到技术条件，不保证命中 | 1,024 tokens；模型生成响应后才建好，后续命中应等创建请求完成 |
| TTL | 无确定 TTL，平台清理长期未用缓存；无已核实自设或精确刷新规则 | Qwen 默认 5 分钟，每次命中重置 5 分钟。页面的可设 1 小时明确用于 `kimi-k3.1-pro` / `kimi-k3`，不能推广给 Qwen |
| 费用 | 所选非例外 Qwen：miss 普通输入价，hit 20%；无开启附加费 | 所选非例外 Qwen：新写 125%、读 10%、其余输入 100%；只对新增缓存部分收写费。页面未列独立按小时存储费 |
| 保证边界 | best-effort | 页面称有效期内确定性命中，但须满足前缀、模型、账号、回看窗口等条件；不是所有带标记请求都成功命中 |

隐式与显式互斥。`qwen4-max`、`qwen3.8-max`、`qwen3.8-flash` 等存在读写价格例外，不能将 125% / 10% / 20% 当作全 Qwen 常量。Batch 文件输入方式不享该隐式缓存折扣，Responses 还有单独 Session cache 设置，不应沿用本表。

**用量与参数：**

- OpenAI-compatible：`usage.prompt_tokens_details.cached_tokens`、显式 `cache_creation_input_tokens`；均是 `prompt_tokens` 内的部分，不能加一次总输入再加一次读写。
- DashScope 文本接口示例也用 `usage.prompt_tokens_details`，总输入为 `usage.input_tokens`；部分视觉模型/地区仍用顶层 `usage.cached_tokens`，须按实际接口适配。
- Anthropic-compatible：`usage.cache_read_input_tokens`、`cache_creation_input_tokens` 独立于 `input_tokens`。
- tools 纳入系统提示词的缓存计算，工具顺序、字段顺序、字段结构应保持一致；标记放在 message content，不是 tools 定义上。

**隔离与恢复：** 官方 FAQ 明确显式、隐式均按账号隔离，模型间也隔离；workspace/API key 级别是否进一步隔离未说明。因为标记式请求仍发送完整内容，失效后可以创建新块并收写费，不涉及“恢复被缓存 ID 替代的原文”。当前文档未提供单独删除某个标记缓存块的 API，等待 TTL 失效；停止添加标记并不等于关闭隐式缓存。

**适用于 Imux 的判断：** 5 分钟内真实复用才可能摊薄写费；不要通过删除历史满足 20-block 窗口。先选择稳定位置的断点，并验证 CLI 能完整传递内容块扩展。对于并行工具结果，不应照抄文档合并示例而破坏 `tool_call_id` 对应关系。

## 4. Moonshot / Kimi 原生平台

依据 [K1–K3]。本次旧 Moonshot 文档重定向到 Kimi 官方站。以下新写入语义针对 `kimi-k3` / `kimi-k3.1-pro`；[K2] 另列 highspeed 变体，本报告不展开。**不把 K2 时代“自动缓存无需配置”的旧说明当完整现行规则。**

| 项目 | 核实结果 |
| --- | --- |
| 隐式 / 显式 | 自动前缀缓存，`mode` 目前只支持 `implicit`。当前 Chat API 不支持显式断点，content 中出现 `prompt_cache_breakpoint` 会 HTTP 400；未核实旧 `/v1/caching` 对象接口的现行可用性 |
| 匹配与最低长度 | 精确前缀，变化位置之后不能复用；缓存按块存，余下不足一块正常计费。文档未给统一最小块尺寸；示例写入 256 tokens 不等于正式最低门槛 |
| TTL 默认 / 可设 | 默认 `5m`，可选 `1h`；不是任意时长 |
| 刷新 / 保证 | 命中免费续原 TTL，不重复收原段写费。首次写入后 TTL 锁定，不能通过后续请求改掉现有条目的 TTL；须完全失效后重写。未见 100% 命中或可用性 SLA |
| 隔离 / 删除 | 按组织隔离，组织内共享，不跨组织。5m / 1h 档条目不共享；不支持手工清理，闲置超过相应 TTL 自动失效 |
| 写 / 读 / 存储 | `kimi-k3` 每百万 tokens：miss $3、5m 写 $3、1h 写 $6、读 $0.30。新账单将写费单列；读、写、未缓存是互斥输入部分，不能对写入 token 再加一次 miss 价；未列独立按小时存储费 |

**客户端配置与兼容性：**

```json
{
  "prompt_cache_options": {"mode": "implicit", "ttl": "1h"}
}
```

以上用于 Chat Completions / Responses；省略则默认 5m 自动写入并计费。Anthropic Messages 接口使用**顶层** `cache_control: {"type":"ephemeral","ttl":"1h"}`；放进 messages 内容块的同名标记会被忽略。不能照搬阿里或 Anthropic 原厂的内容块断点。[K1–K2]

Chat API 还列 `prompt_cache_key`：建议为 coding agent 使用稳定的会话/任务标识，恢复同一会话时保持一致；Kimi Code Plan 有专门要求。该字段不是正文前缀的替代品，也不能仅凭名称套用 OpenAI 的路由或缓存隔离语义。本报告费用针对 API token 计费，未把套餐额度当现金折扣。[K2]

**usage：**

| 接口 | 总输入 | 读 | 写 |
| --- | --- | --- | --- |
| Chat Completions | `usage.prompt_tokens` | `prompt_tokens_details.cached_tokens` | `prompt_tokens_details.cache_write_tokens` |
| Responses | `usage.input_tokens` | `input_tokens_details.cached_tokens` | `input_tokens_details.cache_write_tokens` |
| Messages | `input_tokens + cache_read_input_tokens + cache_creation_input_tokens` | `usage.cache_read_input_tokens` | `usage.cache_creation_input_tokens` |

表中 Chat / Responses 的详情字段均在 `usage` 下；读写已包含于总输入。Messages 可由 `usage.cache_creation.ephemeral_5m_input_tokens` / `ephemeral_1h_input_tokens` 分 TTL；Chat 流式应设 `stream_options.include_usage=true` 并处理最后一块。Chat 不回显实际 mode/ttl，须保留请求配置，也可看写入量响应头。[K1–K2]

**未知与选择：** 官方同时描述“5m/1h 档独立”和“已写条目 TTL 锁定”；不能推断中途改参数就能升级既有条目，跨 TTL 路由细节未实测。连续真实调用间隔低于 5 分钟时，免费续期可能使 1h 写费没有收益。原厂 TTL 锁定规则与阿里托管 Kimi 的“按当前请求 TTL 续期”描述不同，应分别实现。[K1, A1]

## 5. Zhipu GLM / BigModel 原生平台

依据 [Z1–Z2]。以下仅标准按量 API，不包括资源包、GLM Coding Plan，也不套用阿里托管 GLM。

| 项目 | 核实结果 |
| --- | --- |
| 自动 / 显式 | 官方能力页描述隐式自动识别，无需手工参数；本次未找到可创建/更新/删除的独立缓存对象契约 |
| 前缀 | 保持完全一致的长系统提示词/历史在前，不同问题在后；不能把任意重复片段当命中 |
| 最低长度 | 页面建议重复前缀“500 Token 以上”，这是建议，不是严格保证门槛。`glm-5.4` 示例输入 1,075、命中 1,024，不能据此宣布块长或最低长度为 1,024 |
| TTL / 刷新 / 保证 | 本次能力页及价目页未给出默认 TTL、可设时长、命中刷新规则、保留保证；均未知，不填成 5 分钟或 1 小时 |
| 写 / 读 | 新内容普通输入价，命中部分优惠，输出正常收费；未列独立写入附加费。能力页“通常 50%”不能替代型号价格 |
| 存储 | 定价页单列缓存存储：**限时免费**，免费期后标准价未公开，不能写永久免费 |
| usage | `usage.prompt_tokens_details.cached_tokens`；缓存命中是输入的一部分 |
| 隔离 / 参数 | 未在本次官方材料核实账号、组织、API key 的缓存共享边界。标准 Chat 请求不需缓存参数；其他兼容接口的断点、TTL、usage 映射未核实 |

当前价目例子：`GLM-5.4` 输入 8 元 / 百万 tokens、缓存命中 2 元、输出 28 元，命中输入实际为普通输入的 25%，不是能力页泛称的 50%。存储仍标“限时免费”。[Z2]

适用于 Imux 的结论：可以保持完整请求以利用隐式缓存，并展示真实返回的命中数；目前不能承诺可控保温、确定时长或跨会话共享。能力页示例中嵌入的长“知识库提示词”只是示例输入，其中的断言不单独作为平台正式契约。

## 6. 对 Imux 的适用条件与交付核对

以下是研究建议，不表示现有产品或 CLI 已支持：

1. 按“提供商 + 端点/协议 + 模型版本 + 服务档位 + 区域 + 账号/项目 + 抓取日期”保存能力与价格。未知值应显示未知；模型别名映射变化后重新核实。
2. 优先在实际拥有模型请求构造权的 CLI/适配层优化前缀。不能因为 Imux 启动了一个 CLI，就认为它能控制其 HTTP 参数或读到完整 usage。
3. 不改模型、思考配置或有效上下文来制造缓存命中；不在每轮稳定前缀中注入时间戳、随机 ID、变化的工具排列。必要动态信息仍须传递，调整位置前要验证语义。
4. 对显式对象保留源内容及失效恢复能力；对隐式缓存保留完整输入。缓存不替代历史存储，也不会自动解除上下文长度限制。
5. 成本核算应拆分未缓存输入、读、写、存储、输出，并按各 API 的 usage 包含关系去重。没有收到 usage 不等于 0 费用；命中率也不等于总账单节省率。

| 仓库交付检查项 | 本次处理 |
| --- | --- |
| 会话面板、标签图标、终端菜单、导航、设置入口 | 不涉及产品修改，仅交付研究文件 |
| 对话 / 手机可触发的 MCP 能力 | 不涉及新能力，本次没有新增工具或发送手机消息 |
| Claude Code、Codex、Pi | 三者均未验证请求字段透传、usage 读取或原生缓存对象恢复；对三者都不能承诺“Imux 开关即生效”，后续需分别验证对应适配器 |
| 手机桥接 | 不涉及连接、转发、消息回执和状态定义变更 |
| macOS、Linux、Windows | 不涉及产品进程/路径/命令拼接；本次只在 macOS 研究环境取文档，未做跨平台产品验证 |
| 多语言 | 不涉及用户可见产品文案；指定交付为中文研究文档 |
| README、guide、plugin.xml、市场截图、宣传视频 | 不涉及功能增删改，未修改宣传；本研究不能作为已经实现省费能力的宣传证据 |
| 开关能关、预约能取消、绑定能解绑、关闭能恢复、失败能重试、状态可见 | 本次不新增状态，不涉及运行行为；Google 缓存失效恢复要求已在第 1 节列出，尚未实现 |

## 7. 官方来源与关键短证据

本表**所有来源抓取日期均为 2026-12-04**。短引文只用于定位，完整条件以正文分析及源页面为准。URL 使用官方原始入口；有重定向的同时记录最终地址。未用搜索摘要或第三方博客填补规则。

| 编号 | 官方 URL / 版本边界 | 关键短证据 |
| --- | --- | --- |
| G1 | <https://ai.google.dev/gemini-api/docs/caching> → <https://aistudio.google.com/docs/caching> | “Implicit caching is opportunistic”; “never served to another project” |
| G2 | <https://ai.google.dev/gemini-api/docs/caching?generate-content=true> → <https://aistudio.google.com/docs/caching?generate-content=true> | “TTL defaults to 1 hour”; “Implicit caching doesn't apply when a request uses an explicit cache.” |
| G3 | <https://ai.google.dev/gemini-api/docs/pricing>，Gemini 3.8 Flash / Standard 段 | “through December 31, 2026”; “starting January 1, 2027” |
| G4 | <https://ai.google.dev/api/caching> → <https://aistudio.google.com/api-reference/caching> | “only expiration is updatable”; contents 为 “Input only. Immutable.” |
| G5 | <https://ai.google.dev/gemini-api/docs/openai>，extra_body 示例 | `google.cached_content` 扩展；示例保留额外 `extra_body` 层 |
| G6 | <https://raw.githubusercontent.com/googleapis/python-genai/main/google/genai/tests/models/test_generate_content_cached_content.py>，当日 main，非发布版承诺 | “CachedContent API has expiration and permission issues”; `PERMISSION_DENIED` / `NOT_FOUND` 测试分支 |
| V1 | <https://cloud.google.com/vertex-ai/generative-ai/docs/context-cache/context-cache-overview> → <https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/context-cache/context-cache-overview> | “6,144 tokens”; “Starting on January 12, 2027”; “never shared across projects” |
| V2 | <https://docs.cloud.google.com/vertex-ai/generative-ai/docs/context-cache/context-cache-use>，同系列新路径重定向 | “you need to recreate it with an appropriate expiration time” |
| V3 | <https://docs.cloud.google.com/vertex-ai/generative-ai/docs/context-cache/context-cache-update>，同系列新路径重定向 | “can't be used or updated” |
| D1 | <https://api-docs.deepseek.com/guides/kv_cache.md> | “fully matches”; “cache prefix unit”; “best-effort” |
| D2 | <https://api-docs.deepseek.com/quick_start/pricing> | `DeepSeek-V4.1-Flash-1017`；分别列 CACHE HIT / CACHE MISS |
| D3 | <https://api-docs.deepseek.com/news/news0802>，**2024-08-02 历史公告** | “Each user's cache is isolated”; “storage usage for the cache is free”; “64 tokens as a storage unit” |
| A1 | <https://www.alibabacloud.com/help/en/model-studio/context-cache>，页面更新 2026-12-04 | “resets on hit”; “20 preceding content blocks”; “isolated at the account level” |
| K1 | <https://platform.kimi.ai/docs/guide/context-caching.md> | “TTL is locked at first write”; “shared within an organization, not across organizations” |
| K2 | <https://platform.kimi.ai/docs/api/chat.md> | “Explicit cache breakpoints are not supported”; “HTTP 400” |
| K3 | <https://platform.kimi.ai/docs/pricing/chat.md> | “cache writes are billed separately by TTL” |
| Z1 | <https://docs.bigmodel.cn/cn/guide/capabilities/cache.md> | “建议 500 Token 以上”；“不包括资源包和 GLM Coding Plan 套餐” |
| Z2 | <https://docs.bigmodel.cn/cn/guide/start/pricing.md> | “缓存存储当前限时免费”；“暂不展示免费期结束后的标准价格” |

### 仍需进一步核实的事项

- Gemini 显式缓存自然过期后的实际 HTTP 状态、错误体、SDK 异常映射；Google 显式最低长度的逐型号契约，以及 Gemini API 创建计算的独立计费口径。
- DeepSeek 当前模型最小可缓存长度、固定持久化间隔；2024 存储免费和隔离说明是否有更细的现行替代契约。
- Qwen workspace/key 级隔离、Responses Session cache 与本文机制的关系；新型号/区域的例外读写单价。
- Kimi 统一最小块尺寸、跨 TTL 档查找细节、旧显式对象接口现状；本次不推断其仍可用于新型号。
- GLM TTL、刷新、命中保证、账号边界、兼容协议扩展；限免结束后的存储价。
- 五家在 Claude Code、Codex、Pi 中的实际端到端行为，以及真实账单的节省额。本文完成的是官方资料研究，不是这些集成已通过测试的证明。
