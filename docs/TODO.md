# 待办

记录日期：2026-12-07。来源：提示词重写（参照 `docs/提示词/` 的官方提示词）与无用文件排查之后剩下的事项。做完一项就勾掉或删掉。

## 需要验证

- [ ] **Windows CI 测试结果**：`.github/workflows/windows-tests.yml` 里 `AgentCommandTest`、`ShellDialectTest` 两个类名已改成正确的包名（`launch`、`shell`）。之前很可能一直被 Gradle 悄悄跳过，下次运行才会真正执行；如果报红，可能是以前就存在、只是没被发现的问题。
- [ ] **副驾驶审查提示词的实际效果**：开一次「审查一次」，看意见是否仍然准确、有没有变啰嗦、没话说时是否只回 PASS。
- [ ] **先聊再做提示词的实际效果**：跑一次「先聊再做」，看是否主动查代码再给建议、该交付时是否交付、交付的需求是否沿用用户口吻。
- [ ] **会话提示词的实际效果**：开几个新会话，看模型改代码前是否先查用法、进度上报是否适度（不白搜工具、不重复报）。对照稿见 `docs/提示词/imux/对比.md`。

## 需要处理

- [ ] **重新渲染宣传视频**：`docs/promo-video/index.html` 里会话转移那行文字已改成新说法，成片仍是旧文字（按 `imux-promo-video` skill 的流程渲染）。
- [ ] **更新三个 CLI 的官方文档快照**：`docs/claude-code/`、`docs/codex/`、`docs/pi/` 停在 2026-09-30，版本已过时（Pi 包名也已更换）。网络通畅时运行 `python3 docs/sync-docs.py`（或只更新一家，如 `python3 docs/sync-docs.py pi`），完成后手动更新三个目录 README 里的快照日期和页数。2026-12-07 尝试同步时卡在请求 `code.claude.com/docs/llms.txt`，原因未查明，已中止，旧快照未改动。
  - 另一种做法：像 JetBrains 资料那样挪到不进版本管理的 `.reference/`（引用它们的 `docs/research/`、`docs/cli-integration-review.md` 需同步改路径）。

## 需要决定

- [ ] **`docs/todo-restore-tab-display.md`**：2026-09 记录的「恢复的标签首次显示不全」，看不出是否已修复。仍能复现就保留；不再出现就删掉或标注已解决。
- [ ] **`docs/cli-integration-review.md`**：2026-09-30 的审查记录（当时 Claude Code 2.1.274、Codex 0.159），所列问题部分可能已修复。建议开头标注「历史记录」。
- [ ] **`docs/task-prototype/`**：一次性交互原型，写着「三个方向等待选择」后没有下文。标注「已搁置」或删除。
- [ ] **`design-demos/voice-settings/`**：语音设置设计稿，只有它放在根目录，其余设计稿都在 `docs/prototypes/`。建议挪过去。

## 等 CLI 支持后再改

受 CLI 自身限制、现在做不了的事。升级对应 CLI 后按「怎么查」试一次，放开了就改。

- [ ] **新开的 Codex 收第一条消息不走输入框**（记于 2026-12-26，Codex 0.180）
  - 现状：四家收 imux 送来的消息（结对审查意见、会话之间传话、手机发来的话、先聊再做的结论）都直接交给 CLI。只有 Codex 刚打开、还没说过话时，第一条要贴进输入框再回车，输入框里没发出去的草稿会被一起发走；之后的消息都直接送。
  - 原因：`codex queue` 要等会话说过第一句话、写出记录文件后才收，此前报 `no rollout found for thread id`。
  - 怎么查：新开一个 `codex --no-daemon`，不说话，从 `$CODEX_HOME/thread-writer-locks/` 里取出它的编号（锁文件名），运行 `codex queue --thread <编号> --message "Reply with just: pong"`。会话里出现回答就是放开了。
  - 怎么改：会话还没有编号时，从它的进程占着的锁文件认出编号，再走 `codex queue`（`MessageDelivery.kt` 的 `deliverMessage`、`CodexQueue`，认进程的办法参照 `LiveSessionLookup.kt`；Windows 读不到别的进程占着的文件，要另找办法）。改完同步 `guide.md` 里「Codex 会话还没有编号」那句和 `CodexQueue` 的注释。
- [ ] **折叠工具调用时，「⎿ Loaded CLAUDE.md」那一行接上连线**（记于 2026-12-26，Claude Code 2.1.352）
  - 现状：Claude Code 自己插的这一行夹在一串调用中间时，左边的 │ 会断一格；命令行的缩进已照着它对齐。
  - 原因：这一行没有开放给插件改（mod 接口的 `RenderComponent` 清单里没有）。
  - 怎么查：看新版 mod 类型定义里 `RenderComponent` 有没有多出对应的部件。
  - 怎么改：在 `imux-tool-fold` 的 `register.ts` 里接管这一行、补上 │；独立仓库 `izerui/imux-tool-fold` 一起改。
- [ ] **子代理保温续上最近一次工具结果**（记于 2026-12-28，Claude Code 2.1.352）
  - 现状：给在跑的子代理续缓存时，它最近一次拿到的工具结果（第一步时是派给它的任务）续不到，过期后这一小段要重写；前面的都保得住。
  - 原因：`$.model.complete({ from: { agentId } })` 重放时只对最后一条模型回复之前的内容查缓存，后面的按未缓存计费；末尾补一个短来回也没用。
  - 怎么查：让子代理先跑 `seq 1 5000` 再跑 `sleep 60`，睡的时候用上面的接口重放，看用量：`cache_read_input_tokens` 接近整个上下文、`input_tokens` 只有几十，就是放开了。
  - 怎么改：保温 mod 的 `register.ts` 里 `warmAgent` 的说明删掉这条限制；`guide.md` 会话保温里「续不到的只有一小段」那句一起删。

## 可选优化（代价提醒，不一定要做）

- [ ] **会话工具按需加载**：`imux_session` 的结对、朗读、听写等低频工具每轮都带着说明（约 6700 字符）。可以只让 `report_progress` 一开始就加载，其余用到时再搜索。难点是三个 CLI 做法不同：Claude 可按工具设 `anthropic/alwaysLoad`，Pi 可按工具注册，Codex 的 `omit_tools_from` 只能整组设置。
- [x] **IDEA MCP 按需加载**。支持分组的 CLI 只提前加载常用工具，详见 `guide.md`。
