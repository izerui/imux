# 保温时长一律顺延 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Claude Code 会话保温只有一个时长（默认取设置，会话里可改），每轮结束都从这一刻顺延；下拉只列比缓存档位更长的时长。

**Architecture:** `KeepaliveTab` 去掉 `auto`，加 `chosen: Duration?`（这个会话里选的时长）。有效时长由一个纯函数 `keepaliveSpan(tab, env)` 算出：`chosen ?: env.auto`，`closedByUser` 时为空，不超过档位保留时间时为空。一轮结束、到点暂停、设置变化都只看它。界面从 `KeepaliveView` 拿到时长，下拉按档位过滤候选时长。

**Tech Stack:** Kotlin，IntelliJ Platform 262，JUnit 4。

**Spec:** `docs/superpowers/specs/2026-12-16-keepalive-sliding-duration-design.md`

## Global Constraints

- 测试只用 JUnit 4，方法名用中文反引号；名字里的全称词每一支都要有独立断言。
- 用户可见文案同步 10 个 `src/main/resources/messages/ImuxBundle*.properties`。
- 候选时长：15 分钟、30 分钟、1 小时、2 小时、3 小时、5 小时，只列比档位更长的（1 小时档只有 2 / 3 / 5 小时）。
- 不动 mod 协议、续命时机、过期判断、失败、中转站、压缩、换模型等规则。
- 另一个会话在同一仓库工作：开工前和提交前各 `git status` 一次，只提交本计划涉及的文件。

## Review Focus

- 会话里选了 15 分钟，之后缓存变成 1 小时档：不保温，也不报错（`keepaliveSpan` 为空）。
- 保温中改选更短的时长：截止立刻按「现在 + 新时长」缩短，不保留旧的更晚截止。
- 设置里关掉默认保温：没选过的会话立即停，选过的不受影响。
- 到点暂停后用户点关：不再显示「下一轮恢复」，下一轮也不打开。
- 清空或切换会话：选过的时长不带到新会话。

---

### Task 1: 规则层：会话时长与顺延

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/keepalive/KeepaliveRules.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/keepalive/KeepaliveRulesTest.kt`

**Interfaces:**
- Produces:
  - `KeepaliveTab.chosen: Duration?`（删掉 `auto`）
  - `internal fun keepaliveSpan(tab: KeepaliveTab, env: KeepaliveEnv): Duration?`
  - `KeepaliveView.On(until: Instant, span: Duration)`
  - `KeepaliveView.Off(stopReason: String?, closedByUser: Boolean, resumeSpan: Duration? = null)`，到点暂停、能在下一轮恢复时 `resumeSpan` 非空
  - `KeepaliveEnv.auto` 语义改为「设置里的默认时长，关着为 null」，字段名不变

- [ ] **Step 1: 改写失败测试**：删掉「手动开的较短保温被延长时仍算手动」「不缩短手动选的更长时长」「1 小时档不自动开」三条，新增：
  - `会话里选的时长每轮结束都从这一刻顺延`：选 1 小时（t=10s），在 t=3000s 一轮结束 → `until == at(3000)+1h`
  - `没选过时按设置里的默认时长顺延`
  - `会话里选的比默认值短时以选的为准`：默认 30 分，选 15 分 → 一轮结束 `until == now+15m`
  - `保温中改选更短的时长：截止按现在加新时长`
  - `保温时长不超过档位保留时间时不保温：1 小时档上默认 30 分钟不开，选 2 小时照常`
  - `到点暂停后下一轮结束按原时长恢复，悬停可知会恢复`：view 为 `Off(null,false,resumeSpan=1h)`，下一轮 `until` 非空
  - `点关后没有时长：下一轮不打开，也不显示会恢复`
  - `设置里关掉默认保温：没选过的立即关掉，选过的不受影响`（替换原同名测试）
  - `清空或切换会话后选过的时长不带过去`
  - 其他测试里的 `auto` 断言、`View.On(..., auto=…)` 改成新签名。
- [ ] **Step 2: 运行** `./gradlew test --tests '*KeepaliveRulesTest*'`，预期编译失败或断言失败。
- [ ] **Step 3: 实现**：`enabled` 设 `chosen`、`until = now + d`；`disabled` 清 `chosen`；`Turn` 里 `keepaliveSpan` 非空且能开时 `until = now + span`；`keepaliveSettle` 中 `tab.auto && env.auto == null` 换成 `keepaliveSpan(tab, env) == null`；`off()` 不清 `chosen`；`keepaliveView` 填 `span` / `resumeSpan`（`stopReason == null && !closedByUser` 且 span 非空时）。
- [ ] **Step 4: 运行同一命令**，预期全部通过。

### Task 2: 选项、按钮、文案、服务测试

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepalive.kt`（`keepaliveOptions(tier)` → `KEEPALIVE_SPANS: List<Duration>` 与 `fun keepaliveSpanUseful(span: Duration, tier: KeepaliveTier?): Boolean`，即 `span > (tier ?: FIVE_MINUTES).ttl`；Task 1 的 `keepaliveSpan` 也用它）
- Modify: `src/main/kotlin/com/github/izerui/imux/keepalive/KeepaliveTool.kt`
- Modify: 10 个 `ImuxBundle*.properties`
- Test: `KeepaliveToolTest.kt`、`CacheKeepaliveTest.kt`、`CacheKeepaliveServiceTest.kt`

**Interfaces:**
- Produces: `KeepaliveMenuItem.Choose(span: Duration, checked: Boolean)`、`KeepaliveMenuItem.Off`；`keepaliveMenuItems(view, tier)`（去掉 `now`）

- [ ] **Step 1: 失败测试**：
  - `下拉：5 分钟档列六项，当前时长打勾，保温中末尾有关闭`
  - `下拉：1 小时档只列 2、3、5 小时`
  - `下拉：暂停时勾着会恢复的时长，没有关闭`
  - `悬停：保温中写每轮结束后保温多久和截止`，期望 `keepalive.status.on(30 分钟文本,10:28)`
  - `悬停：暂停时写闲置多久、下一轮恢复`，期望 `keepalive.status.paused(...)`
  - `CacheKeepaliveTest` 的「时长选项跟随档位」改期望：5 分钟档六项、1 小时档 2/3/5 小时
  - 服务测试里 `View.On(..., auto = true)` 改成新签名
- [ ] **Step 2: 运行** `./gradlew test --tests '*keepalive*'`，预期失败。
- [ ] **Step 3: 实现**：下拉用 `DumbAwareToggleAction`（打勾）。文案：
  - `keepalive.status.on` = `Keeping warm for {0} after each turn, until {1}`
  - 删 `keepalive.status.auto`、`keepalive.menu.extend`
  - 新增 `keepalive.status.paused` = `Idle for {0}, keepalive paused; it resumes after the next turn`
  - 设置页说明 `settings.keepalive.auto.comment` 改成「默认值，可在每个会话的保温按钮里改」，同步 10 种语言
- [ ] **Step 4: 运行同一命令**，预期通过；再跑 `lint_files` 检查改过的文件。

### Task 3: 文档并提交

**Files:** `docs/guide.md`（会话保温一节）、`README.md`（保温那句）

- [ ] **Step 1:** guide 改成：一个保温时长（默认取设置，会话里可改），每轮结束顺延；选项只列比缓存档位更长的；到点暂停、下一轮恢复；点关才真关。README 那句同步。
- [ ] **Step 2:** `./gradlew test`（全量）通过。
- [ ] **Step 3:** `git status` 确认只提交本计划涉及的文件，提交。
