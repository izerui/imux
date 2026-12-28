# 同工程会话互相看见与传话 设计

日期：2026-12-24　状态：已实现（`sessionlink` 包 + `imux_session` 的三个工具）

## 一、需求

同一个工程里常同时开几个会话（Claude Code、Codex、Pi、Freehand 任意组合），各自以为工程里只有自己：不知道对方在干啥，于是重复劳动、同时改同一个文件、提交时带上别人的半成品。要的是会话之间**知道彼此在干啥**，必要时**能互相说话、一起干活**——相当于在会话之间打通一条传话的通道。

## 二、方案：三个 MCP 工具（一次做完，不分版本）

都在 `imux_session` 里，四家都已接这个服务（Pi 走扩展原生注册、Freehand 走注入脚本，工具清单都是向服务实时取的，不用另外登记）。

| 工具 | 作用 |
|---|---|
| `list_project_sessions` | 列出本工程其他会话：哪家、会话编号、标题、状态、最近进度、改过的文件、记录文件位置 |
| `read_session_messages` | 读某个会话最近几轮的用户输入与每轮最终回复（`limit` 默认 10，最多 50） |
| `send_to_session` | 把一段话送进另一个会话，由它的 CLI 当作一条新消息处理 |

**怎么被调用**：工具说明只写它做什么，不写「只在用户要求时调用」，也不在启动时注入引导词、不自动提醒。用户开口要求时会调，AI 自己觉得需要时也可以调。

**刻意不做**（讨论后去掉）：自动提醒（Claude、Pi 虽有钩子、扩展能插，也不做，四家一个用法）；在别的工具回复里顺带消息；留言队列、未读标记、撤回；自动把对方的回复转回来；「协作中」显示、叫停按钮、轮数上限。对方要回话，就自己再调一次 `send_to_session`；两边的来回都在各自终端里看得见，想停在终端里打断即可。

Codex 0.179 有 hook，实测能经 `-c hooks.UserPromptSubmit=…` 挂上，但非托管 hook 必须用户在 `/hooks` 里信任后才运行（未信任直接跳过），按用户决定不用。

## 三、看其他会话

- 状态：`starting`（CLI 还在启动、没有会话编号）、`working`、`waiting_for_user`、`idle`、`exited`（标签开着但 CLI 已退出）。
- 会话编号：取标签的真实会话 id；还没有的不给，绝不把 imux 内部临时编号 `pending-…` 当编号。
- 数据：标签与标题来自 `TerminalHost.openTerminalFiles`，状态与进度来自 `TurnProgressStore`，记录文件来自会话列表 `SessionMonitor.model`，改过的文件复用会话报告的 `transcriptFacts`（Claude、Codex、Pi 认编辑工具；Freehand 只用命令行改文件，读不出，返回空）。每次调用整读一遍记录：只在被问时才读，不做缓存。不替模型算「和你改的文件重叠」：插件按字面比路径，`./src/a.kt` 与 `src/a.kt` 会被当成两个文件而漏报；两份清单都在模型手里，由它自己比（曾做过 `overlaps_with_you`，已去掉）。
- 不含调用者自己；自己的会话编号放在 `you` 里，供对方回话。

## 四、读对方对话

- 插件代读，AI 不用自己去碰工程目录外的记录文件（那多半要授权）。
- 只读用户输入与每轮最终回复，口径与手机桥接一致：最终回复是最后一次工具调用之后的助手正文，过程说明不算；记录明确标为过程说明的助手消息（Codex 的 `phase: commentary`，由 `ConversationRecordFormat.isProgressNote` 认）不论在哪都不算回复，中断时只有过程说明就没有回复。内容可以省略，对话归属不能乱：用户这一轮只发了附件（图片、文件等）、没有文字时照样单独算一轮，提问处写 `[attachment only (image, file or audio); its content is not included]`（`transcriptMessage` 的 `attachmentOnlyPlaceholder`；哪些算附件由各家 `ConversationRecordFormat.hasUserAttachment` 认：用户内容块里文字和工具结果以外的都算，Freehand 只有文字），不丢掉这一轮，免得回答接到上一个问题下面。带图片的记录常超过单行上限（一张截图的 Base64 就几十万字），`transcriptMessage` 先把附件数据换成占位再判断长度（原先只有消息导航这么做，现在各处共用），文字和这一条消息都留下。附件数据所在字段：Claude、Pi 在 `data`；Codex 0.179 的用户消息只有 input_text、input_image（`image_url`）、input_audio（`audio_url`）三种，没有文件附件，文件都是在文字里写路径。读法用会话层的 `ConversationRecordFormat` / `transcriptMessage`（四家各一份，标题、消息导航也在用），不借桥接的解码器——桥接是旁路扩展，别的功能不能依赖它（`BridgeIsolationSourceTest`）。记录里看不出一轮是否结束，最后一轮的 `ongoing` 按对方此刻是否在干活给；正文保留分段与列表，只压行内空白和多余空行（`transcriptMessage` 的 `keepLineBreaks`）；Pi 的分支记录按行顺序读，不区分 `/tree` 的分支。
- 只读记录末尾 8MB，读不全时标 `partial`；单条超过 4000 字只给开头。
- 结果带 `transcript_path`：真要细节，AI 自己去读整个 JSONL，那时 CLI 要授权就由用户授权。
- 会话编号按本工程会话列表找，开着的、关了的都能读。

## 五、发给对方

- 送达复用手机桥接往终端送文字的写法（`submitPromptText`，括号粘贴后回车），四家、三个平台都已走通。
- 送进去的话：开头「[imux] Codex 会话「标题」发来：」，结尾只附「（回复用 send_to_session，会话 xxx）」。会话 ID 只出现一次，放在结尾，回话要用它。不写「只当商量」：本意是让会话之间分工干活，那样写收到的一方就不会动手；也不写「删除、提交、推送须用户同意」：开头已说明来源，各家 CLI 自己的规矩和权限确认照常生效，加了反而卡住用户经另一个会话转达的正当要求。代价：两边都开完全放开的模式时，中间没有确认环节。文案按插件语言，十种语言齐全。
- 不送的情形（如实回报原因，不重试、不排队、不等启动）：对方不在线（`offline`，含还在启动、已退出）、没开着（`not_open`）、发给自己（`self`）、自己还没有会话编号（`sender_unknown`，对方没法回话）、空话。
- 长的正文自动转成文件（只受会话工具入口 16 MB 的请求大小限制）：超过 8000 字的由 imux 存到工程的 `.imux/messages/<日期>/`（不进 Git，超过 7 天的在下次存长内容时清掉），发给对方的是字数、完整路径和开头一段；发送方的结果里带 `sent_as_file`。存不了时不送，回 `file_write_failed`。
- 输入框还收不了（CLI 刚起来）时隔 0.6 秒再试，共 5 次，仍不行回 `not_ready`。
- 不限发送次数：两个会话来回说什么都显示在各自终端里，真停不下来用户按 Esc 打断即可；设上限反而会卡住正常的分工往来（曾做过 10 分钟 10 条的限制，已去掉）。
- 对方正等用户确认或回答（`TurnProgressStore` 的等待状态：Claude 的权限确认、Codex 屏幕上的审批与提问等）时不送，回 `target_waiting_for_user`：送过去会被当成对确认框的回答。等确认与菜单都在每次真正写入终端前当场再看一次（与写入同一次 EDT 调度），重试间隙对方刚弹出确认框也不会送进去。
- 有审查菜单的 CLI（能力开关 `hasReviewMenu`，现为 Codex 的 `/review`）菜单开着时不送，回 `target_menu_open`：看屏幕最后一行是不是菜单底栏，字面与桥接的 `CodexReviewMenu` 同一份（不能引用桥接，Codex 改底栏两处一起改）。

## 六、交付检查（按 AGENTS.md）

- 入口：三个会话工具（四家）；不加菜单和设置项。怎么用靠一次性提示告诉用户：工程里第一次同时开着两个以上会话时，弹平台的 Got It 气泡（`AgentTerminalFileEditor.showSessionLinkGotIt`），指向正看着的那个会话的编辑器标签（标签栏隐藏时指终端顶边；不指光标行，刚打开时 CLI 还没画出界面），点掉后平台按 id 记住不再出现；右上角图标组的说明还没看过时先让它。
- 说话就能触发：三个都是 `imux_session` 工具。
- 各家：四家同一用法；Freehand 看不到改过的文件；Codex 不用 hook。
- 手机：送进终端的话等同电脑上发生的事，按桥接原有规则转告；手机上也能说「看看还有谁在干活」，CLI 自己调工具。
- 三个平台：只复用已跨平台的送文字写法，不涉及进程探测与命令拼接。
- 多语言：消息开头结尾、三个工具的名称说明，十种语言同步。
- 文档：README、`docs/guide.md`、`plugin.xml` 中英描述已加；宣传视频待同步。
- 有进有出：没有持续状态（不是开关、不排队），每次调用当场回报结果，失败可再发。

## 七、测试

- `SessionLinkTest`：按轮取对话（最终回复口径、进行中、插话、CLI 自开的一轮）、读 Claude 记录的末尾与截断、Codex 过程说明不算回复、消息开头结尾。
- `SessionLinkToolsTest`：列表（不含自己、状态逐一、启动中不给编号）、读对话（默认、指定、封顶、找不到）、发送（送达内容、各种不送、收不了时重试）。
- `SessionMcpProtocolTest`：三个工具分派、坏参数不进后端、只读与幂等标注。
- 未做：在真实 IDE 里四家互发的实机验证。

## 八、补充（2026-12-28）：开新会话 `open_session`

**需求**：AI 已能看到其他会话、给它们派活，只差开一个新的，每次都要用户先手动打开。用户定：只做新建，不做关闭；打开后直接切过去。

**规则**

- 参数 `agent`（四家之一，必填）、`text`（第一件事，可省）。能开的取 `ImuxSettings.enabledAgentTypes`。
- 只在用户要求时开，写在工具说明里；不弹确认。
- 用现有的还是新开（写在工具说明里，由模型照着判断）：用户说了新开就新开，指明了现有的、或接着用本次对话里用过且还开着的（「再审一下」）就用 `send_to_session` 交给它，不再问；只点名哪家时不替用户选，先看列表再问用开着的哪一个（带标题和忙不忙）还是新开，只开着一个、一个都没开也问（用户定）。
- 第一件事与 `send_to_session` 同一格式（开头写明来自谁、结尾附回话方式，超过 8000 字存成文件），随启动命令带上（与「交接到…」同一条路 `startNewSession`）：刚打开的终端收不了消息，不用等、不用重试。
- 切到新标签：平台要等终端组件显示出来才启动进程（`initOnShow`），只在后台打开它不会跑；强制提前启动（`deferSessionStartUntilUiShown(false)`）试过会得到永远空白的标签（见 `ImuxLspConfigurable`）。
- 开出来的会话不能再开（`AgentTerminalVirtualFile.openedByAgent`，回 `opened_by_another_session`）。不存档，IDE 重启后恢复的标签按普通标签算，后果很轻，不为此存档。

**结果**：`opened`、`session_id`、`running`、`task_given`、`sent_as_file`。标签开出来后等 CLI 跑起来（最多约 10 秒），再过 2 秒还在才算开成：没装、配置有误的 CLI 会马上退出、标签随之关闭，回 `tab_closed`（用户刚好自己关了也是它，分不清就不说死）。10 秒还没跑起来（例如窗口最小化）回 `running: false`，不算失败。其余失败：`agent_not_enabled`（附可开的几家）、`ide_busy`（开着对话框，15 秒内没轮到，没去开）、`open_failed`、`file_write_failed`、`sender_unknown`。已经在开、15 秒还没开出来的回 `still_opening`，说明里写明别再开一次。

**手机**：手机上也能说；新会话不绑定手机，结论要由它发回原会话才看得到。
**未做**：在真实 IDE 里四家各开一次、窗口最小化时能否启动的实机验证；宣传视频待同步。
