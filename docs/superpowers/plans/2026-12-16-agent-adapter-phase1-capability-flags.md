# 智能体适配层 · 阶段一：能力开关 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把上层代码里"是不是某一家智能体"的判断换成 `AgentType` 上有名字的能力开关，三家（Claude Code、Codex、Pi）行为一处不变。

**Architecture:** 沿用 `AgentType` 现有的能力属性写法（`hasRuntimeStatusFile` 等），新增 7 个布尔属性（加上复用已有的 `hasRuntimeStatusFile`，共 8 个开关），**不给默认值**，三家各自显式写出取值——以后加智能体时编译器逼着为每个开关表态。然后逐组把判断条件替换成开关，判断以外的代码一行不动。

**Tech Stack:** Kotlin、IntelliJ Platform 262+、JUnit 4、Gradle。

**Spec:** `docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md`（第三节约束、5.3 能力开关、第六节阶段一）

本计划只覆盖阶段一。阶段二到五各自单独出计划，在前一阶段合入后编写。

## Global Constraints

- `AgentType` 是公开枚举（对外扩展点 `TerminalLaunchContributor.prepare` 的参数）：只**新增**属性，已有常量、已有属性不改名不删除。
- 三家的启动命令逐字不变；已有测试的预期值一律不许改。
- 测试只用 JUnit 4，方法用中文反引号命名；名字里有"三家 / 各 / 都 / 全部"等全称词时，每一支各有一条独立断言。
- 每个任务完成标准：`./gradlew test` 全部通过；阶段收尾再跑 `./gradlew verifyPlugin`。
- 本阶段只改判断条件，不挪代码、不改注释以外的逻辑；顺手发现的问题记下来，不在本阶段修。

## Review Focus

1. **开关取值写反或写错家**（例如把"有审查菜单"写给了 Claude）：三家的界面会直接变样——由 Task 1 的取值测试逐家逐开关钉住。
2. **`!=` 改写成开关时漏了取反**（`agentType != AgentType.CLAUDE` 应写成 `!agentType.supportsCacheKeepalive`）：保温注入会对非 Claude 打开或对 Claude 关闭——每个任务的替换后跑 `CacheKeepalive*`、`AgentCommandTest` 等现有测试，并在 diff 里逐行核对取反。
3. **复合条件被改坏**（`TerminalHost.piExtensionsFor` 里 `agentType != AgentType.PI || ideaScript != null`）：Pi 标签的 IDE 工具端点会丢失——Task 5 加一条测试钉住"非 Pi 标签端点照常记录、Pi 标签脚本缺失时不记录"。
4. **顺手替换了不在清单里的判断**（尤其 `CacheKeepaliveService` 里按 Claude 记录格式读档位的那处、`DriftCoordinator`、`preassignedSessionId`）：这些属于后续阶段，提前改会把"格式"和"能力"混为一谈——Task 7 的源码扫描测试只断言清单内的位置已换，清单外的保持原样由 diff 审阅把关。
5. **新开关有默认值**：以后加智能体会悄悄取 false，失去"逼着表态"的作用——Task 1 要求新属性无默认值，编译即可验证。

---

### Task 1: 在 `AgentType` 上新增 7 个能力开关

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/model/AgentSession.kt`（`enum class AgentType`，约第 11–50 行）
- Create: `src/test/kotlin/com/github/izerui/imux/model/AgentCapabilitiesTest.kt`

**Interfaces:**
- Produces（后续任务全部使用，名称与含义固定）：
  - `AgentType.supportsCacheKeepalive: Boolean` —— imux 的会话保温（按钮、mod、倒计时续期）。CLAUDE=true，CODEX=false，PI=false
  - `AgentType.hasReviewMenu: Boolean` —— Codex 的 `/review` 审查菜单可由手机作答。CLAUDE=false，CODEX=true，PI=false
  - `AgentType.answersPermissionsFromPhone: Boolean` —— 手机能答复权限确认。CLAUDE=true，CODEX=false，PI=false
  - `AgentType.hooksViaSettings: Boolean` —— 通过 `--settings` 注入 http 钩子（生命周期、权限请求）。CLAUDE=true，CODEX=false，PI=false
  - `AgentType.mcpViaExtension: Boolean` —— imux 的 MCP 服务要靠 Pi 扩展脚本登记。CLAUDE=false，CODEX=false，PI=true
  - `AgentType.hasSessionReportChannel: Boolean` —— 有扩展主动上报会话状态（`PiSessionReport`、`agent_settled`）。CLAUDE=false，CODEX=false，PI=true
  - `AgentType.detectsInputWaiting: Boolean` —— 需要从屏幕检测"等待用户输入"。CLAUDE=false，CODEX=true，PI=false
  - 已有、本阶段复用：`AgentType.hasRuntimeStatusFile`（CLAUDE=true）

  以上 7 个均为新增，**均无默认值**。

- [ ] **Step 1: 写失败的测试 `AgentCapabilitiesTest`**

每个开关一个测试方法，方法内对三家各一条断言（名字含"三家"，按仓库规矩逐支断言）：

```kotlin
class AgentCapabilitiesTest {
    @Test fun `三家的缓存保温开关只对 Claude 打开`() {
        assertTrue(AgentType.CLAUDE.supportsCacheKeepalive)
        assertFalse(AgentType.CODEX.supportsCacheKeepalive)
        assertFalse(AgentType.PI.supportsCacheKeepalive)
    }
    // 同样结构，逐个开关：
    // `三家的审查菜单开关只对 Codex 打开`             hasReviewMenu
    // `三家的手机答复权限开关只对 Claude 打开`         answersPermissionsFromPhone
    // `三家的设置文件钩子开关只对 Claude 打开`         hooksViaSettings
    // `三家的扩展脚本登记服务开关只对 Pi 打开`         mcpViaExtension
    // `三家的状态上报通道开关只对 Pi 打开`             hasSessionReportChannel
    // `三家的等待输入检测开关只对 Codex 打开`          detectsInputWaiting
}
```

- [ ] **Step 2: 运行，确认因属性不存在而编译失败**

Run: `./gradlew test --tests 'com.github.izerui.imux.model.AgentCapabilitiesTest'`
Expected: 编译错误 `Unresolved reference: supportsCacheKeepalive` 等。

- [ ] **Step 3: 在 `AgentType` 构造参数末尾加这 7 个 `val ...: Boolean`，无默认值；三家常量按上表显式传入命名参数**

每个属性写一行 KDoc：它决定什么、现在对谁成立。已有的 `hasRuntimeStatusFile`、`preassignsSessionId`、`needsImeCompositionOverlay` 保持原样（含默认值）。

- [ ] **Step 4: 运行，确认通过**

Run: `./gradlew test --tests 'com.github.izerui.imux.model.AgentCapabilitiesTest'`
Expected: 7 tests PASS。

- [ ] **Step 5: 提交**

```bash
git add src/main/kotlin/com/github/izerui/imux/model/AgentSession.kt src/test/kotlin/com/github/izerui/imux/model/AgentCapabilitiesTest.kt
git commit -m "智能体增加能力开关：保温、审查菜单、手机答复权限、设置文件钩子、扩展登记服务、状态上报、等待输入检测"
```

---

### Task 2: 保温相关判断改用 `supportsCacheKeepalive`

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveLaunchContributor.kt:20`、`:34`
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt:137`（`keepaliveMod`）
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/PromptCacheReminder.kt:410`、`:482`
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt:417`、`:587`

**Interfaces:**
- Consumes: `AgentType.supportsCacheKeepalive`（Task 1）

**不改：** `CacheKeepaliveService.kt:160` 的 `takeIf { it.agentType == AgentType.CLAUDE }`——它是按 Claude 记录格式读缓存档位，属于格式而非能力，留给阶段二。

- [ ] **Step 1: 逐处替换**

`agentType == AgentType.CLAUDE` → `agentType.supportsCacheKeepalive`；`!= AgentType.CLAUDE` → `!….supportsCacheKeepalive`。`PromptCacheReminder.kt:410` 是全限定名写法，替换后若 `AgentType` 未 import 则保持全限定访问属性即可。

- [ ] **Step 2: 跑保温与终端相关测试**

Run: `./gradlew test --tests '*Keepalive*' --tests '*PromptCache*' --tests '*AgentTerminalFileEditor*'`
Expected: PASS，预期值未改。

- [ ] **Step 3: 跑全量测试**

Run: `./gradlew test`
Expected: BUILD SUCCESSFUL。

- [ ] **Step 4: 提交**

```bash
git commit -am "保温相关判断改用 supportsCacheKeepalive 能力开关"
```

---

### Task 3: 手机桥接判断改用 `hasReviewMenu`、`answersPermissionsFromPhone`

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/bridge/terminal/ImuxTerminalSessionPort.kt:43`、`:69`、`:72`、`:158`
- Modify: `src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneHelpDialog.kt:145`、`:185`
- Create: `src/test/kotlin/com/github/izerui/imux/bridge/terminal/ImuxTerminalSessionPortCapabilityTest.kt`

**Interfaces:**
- Consumes: `AgentType.hasReviewMenu`、`AgentType.answersPermissionsFromPhone`（Task 1）

`ImuxTerminalSessionPort` 目前没有直接测试（spec 5.2）。本任务只补能脱离 IDE 运行的一条：`supportsReviewMenu` 的取值。

- [ ] **Step 1: 写测试 `三家里只有 Codex 的会话支持手机审查菜单`**

构造三个只差 `agentType` 的 `SessionTarget`，对 `supportsReviewMenu(target)` 逐家断言（Codex 为真，Claude、Pi 为假）。若 `ImuxTerminalSessionPort` 构造需要 Project 等平台对象而无法在 JUnit 4 里实例化，改为把判断提成 `internal fun supportsReviewMenu(agentType: AgentType): Boolean = agentType.hasReviewMenu` 的顶层函数并测它，`supportsReviewMenu(target)` 委托过去。

- [ ] **Step 2: 运行，确认在替换前也通过**（这是钉住现状的测试，不是失败测试）

Run: `./gradlew test --tests '*ImuxTerminalSessionPortCapabilityTest'`
Expected: PASS。

- [ ] **Step 3: 逐处替换**

`ImuxTerminalSessionPort` 四处 `== / != AgentType.CODEX` → `hasReviewMenu`（注意第 69 行是 `!=`）；`PhoneHelpDialog.kt:145` `agent == AgentType.CLAUDE` → `agent.answersPermissionsFromPhone`；`:185` `agent == AgentType.CODEX` → `agent.hasReviewMenu`。`PhoneHelpDialog.kt:160-162` 的三家并列 `when` 不动。

- [ ] **Step 4: 跑相关与全量测试**

Run: `./gradlew test --tests '*ImuxTerminalSessionPort*' --tests '*PhoneHelp*' --tests '*Bridge*'` 然后 `./gradlew test`
Expected: 全部 PASS。

- [ ] **Step 5: 提交**

```bash
git add -A src && git commit -m "手机桥接的审查菜单与权限答复判断改用能力开关，补审查菜单取值测试"
```

---

### Task 4: Claude 钩子相关判断改用 `hooksViaSettings`

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionLaunchContributor.kt:27`
- Modify: `src/main/kotlin/com/github/izerui/imux/bridge/mcp/MobileLaunchContributor.kt:26`
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt:56`（`lifecycle`）

**Interfaces:**
- Consumes: `AgentType.hooksViaSettings`（Task 1）

- [ ] **Step 1: 逐处替换**

`SessionLaunchContributor.kt:27` `if (agentType == AgentType.CLAUDE) progressHookSettings(url) else null` → `if (agentType.hooksViaSettings) …`；`MobileLaunchContributor.kt:26` `val hooked = agentType == AgentType.CLAUDE` → `agentType.hooksViaSettings`；`SessionMcpService.kt:56` `if (agentType != AgentType.CLAUDE) return` → `if (!agentType.hooksViaSettings) return`。

- [ ] **Step 2: 跑相关与全量测试**

Run: `./gradlew test --tests '*SessionLaunch*' --tests '*MobileLaunch*' --tests '*SessionMcp*' --tests '*AgentCommandTest*'` 然后 `./gradlew test`
Expected: 全部 PASS。

- [ ] **Step 3: 提交**

```bash
git commit -am "Claude 钩子注入与生命周期上报判断改用 hooksViaSettings 能力开关"
```

---

### Task 5: Pi 扩展脚本相关判断改用 `mcpViaExtension`

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/bridge/mcp/MobileLaunchContributor.kt:21`
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionLaunchContributor.kt:19`
- Modify: `src/main/kotlin/com/github/izerui/imux/code/CodeToolsLease.kt:52`
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt:935`、`:936`、`:937`（`piExtensionsFor`）
- Modify: `src/main/kotlin/com/github/izerui/imux/peer/PeerCoordinator.kt:207`
- Modify: `src/main/kotlin/com/github/izerui/imux/launch/AgentCommand.kt:449`（`ideaMcpEnvironment`）
- Create（视可测性）: `src/test/kotlin/com/github/izerui/imux/terminal/PiExtensionsForTest.kt`

**Interfaces:**
- Consumes: `AgentType.mcpViaExtension`（Task 1）

`TerminalHost.kt:936` 是复合条件：`ideaMcp?.takeIf { agentType != AgentType.PI || ideaScript != null }`，替换为 `!agentType.mcpViaExtension || ideaScript != null`，取反不能丢。

- [ ] **Step 1: 钉住 `piExtensionsFor` 的端点记录规则**

`piExtensionsFor` 是 `TerminalHost` 的私有方法，依赖平台服务。把其中纯判断部分提成顶层 `internal fun ideaEndpointRecorded(agentType: AgentType, ideaMcpPresent: Boolean, ideaScriptPresent: Boolean): Boolean`，写测试 `IDE 工具端点在三家下的记录规则`：Claude、Codex 有端点即记录（不看脚本）；Pi 有端点且脚本在才记录、脚本缺失不记录。先用**原判断**实现这个函数并让测试通过，再在 Step 2 换成开关。若提取会牵动 `TerminalHost` 其他逻辑，跳过提取，改为在 diff 审阅里专门核对这一行。

- [ ] **Step 2: 逐处替换**

所有 `== AgentType.PI` → `.mcpViaExtension`，`!= AgentType.PI` → `!….mcpViaExtension`。`AgentCommand.kt:102` 起的启动命令 `when` 分支**不动**（阶段三）。

- [ ] **Step 3: 跑相关与全量测试**

Run: `./gradlew test --tests '*AgentCommandTest*' --tests '*PiExtensionsFor*' --tests '*CodeTools*' --tests '*Peer*' --tests '*MobileLaunch*' --tests '*SessionLaunch*'` 然后 `./gradlew test`
Expected: 全部 PASS，`AgentCommandTest` 预期值未改。

- [ ] **Step 4: 提交**

```bash
git add -A src && git commit -m "Pi 扩展脚本登记 MCP 服务的判断改用 mcpViaExtension 能力开关"
```

---

### Task 6: 状态上报、运行状态文件、等待输入检测改用开关

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt:135`、`:814`
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/SessionInfoCapabilities.kt:21`
- Modify: `src/main/kotlin/com/github/izerui/imux/turn/TurnWatcher.kt:211`、`:261`
- Modify: `src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt:848`
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt:590`

**Interfaces:**
- Consumes: `AgentType.hasSessionReportChannel`、`AgentType.detectsInputWaiting`（Task 1）；已有 `AgentType.hasRuntimeStatusFile`

- [ ] **Step 1: 逐处替换**

`TerminalHost:135/814`、`SessionInfoCapabilities:21`、`TurnWatcher:211/261` 的 `AgentType.PI` 判断 → `hasSessionReportChannel`（`TurnWatcher:211` 是 `!=`）；`SessionMonitor:848` `agentType == AgentType.CLAUDE` → `agentType?.hasRuntimeStatusFile == true`（注意原表达式在可空链上）；`AgentTerminalFileEditor:590` `== AgentType.CODEX` → `.detectsInputWaiting`。

- [ ] **Step 2: 跑相关与全量测试**

Run: `./gradlew test --tests '*TurnWatcher*' --tests '*TurnSignal*' --tests '*SessionInfo*' --tests '*SessionMonitor*'` 然后 `./gradlew test`
Expected: 全部 PASS。

- [ ] **Step 3: 提交**

```bash
git commit -am "状态上报、运行状态文件、等待输入检测的判断改用能力开关"
```

---

### Task 7: 收尾——防回退测试、文档、插件验证

**Files:**
- Create: `src/test/kotlin/com/github/izerui/imux/model/CapabilityCallSitesSourceTest.kt`
- Modify: `build.gradle.kts`（`tasks.test` 的 `inputs` 加入被扫描的源文件）
- Modify: `AGENTS.md`（"三个 CLI"那条，补一句能力开关的位置）
- Modify: `docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md`（5.3 表：注明 `CacheKeepaliveService` 那处留给阶段二）

**Interfaces:**
- Consumes: Task 2–6 的结果

- [ ] **Step 1: 写源码扫描测试**

复用仓库的 `SourceCode`（读源文件做结构断言的现有工具）。测试 `能力开关替换过的文件不再按智能体点名做二选一判断`：对 Task 2–6 改过的每个文件各一条断言，断言文件里不再出现 `== AgentType.` / `!= AgentType.` 形式的比较。例外按文件写明：`AgentTerminalFileEditor.kt`、`TerminalHost.kt`、`SessionMcpService.kt`、`ImuxTerminalSessionPort.kt`、`PhoneHelpDialog.kt`、`MobileLaunchContributor.kt`、`SessionLaunchContributor.kt`、`CodeToolsLease.kt`、`CacheKeepaliveLaunchContributor.kt`、`PromptCacheReminder.kt`、`SessionInfoCapabilities.kt`、`TurnWatcher.kt`、`SessionMonitor.kt`、`PeerCoordinator.kt`、`AgentCommand.kt` 中，凡是阶段一**未**处理、仍合法存在的比较（如 `SessionMonitor.kt:105`、`:895`，`AgentCommand.kt` 启动 `when` 里的 `agentType == AgentType.PI ->` 等），在测试里按"文件 + 原文"白名单列出，并注明归属阶段。被扫描文件全部加进 `build.gradle.kts` 的 `tasks.test` `inputs`。

- [ ] **Step 2: 运行确认通过**

Run: `./gradlew test --tests '*CapabilityCallSitesSourceTest'`
Expected: PASS。

- [ ] **Step 3: 更新 `AGENTS.md` 与设计文档**

`AGENTS.md`"三个 CLI"一条末尾补："各家的能力差别优先看 `AgentType` 上的能力开关；新增判断时加开关，不要写 `== AgentType.X`。" 设计文档 5.3 保温行去掉 `CacheKeepaliveService 1 处`，注"按 Claude 记录格式读档位，归阶段二"。

- [ ] **Step 4: 全量测试与插件验证**

Run: `./gradlew test` 然后 `./gradlew verifyPlugin`
Expected: 全部 PASS；`.verify/ides/` 下每个 IDE 无新增 Critical 问题。

- [ ] **Step 5: 提交**

```bash
git add -A && git commit -m "能力开关替换加防回退源码测试，AGENTS.md 与设计文档同步"
```

---

## 阶段一交付检查（按 AGENTS.md）

- 入口、说话触发、手机桥接、多语言、宣传：本阶段只换判断条件，用户可见行为不变，均**不涉及**。
- 三个 CLI：三家行为不变由 Task 1 取值测试 + 现有测试保证。
- 三个平台：不涉及进程、路径、命令拼接的改动，**不涉及**。
- 有进就有出：无新开关可见状态，**不涉及**。
