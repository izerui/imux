# Continuous Progress Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 长任务成功上报后仍可继续收到提醒；界面只显示状态、百分比与当前动作。
**Architecture:** 调整已有纯策略，沿用原有通知与状态订阅。用户后续撤回了更新时间显示。
**Tech Stack:** Kotlin, kotlinx.coroutines, IntelliJ Platform 262+, JUnit 4.
**Spec:** `docs/superpowers/specs/2026-12-06-continuous-progress-design.md`

## Global Constraints

- JUnit 4、中文测试名；所有语言同步；不新增 CLI 信任、手机消息、状态轮询或百分比推算。
- 在当前 IDE 工作区实施，保留可检查的未提交变更；不另建导致 IDE 索引错位的工作区，不自动提交。

## Review Focus

- 没有开始钩子时首次上报必须仍有效。
- 关闭提醒及等待用户不能消耗恢复后的额度。
- 不同会话与下一轮不能沿用旧提醒额度或旧时间。
- 沿用原通知与状态订阅，结束、换会话和释放行为不变。
- 满格上报不代表工作已结束，百分比仍由主会话直接上报。

### Task 1: 提醒策略

**Files:** `progress/ProgressNudgePolicy.kt`, `progress/TurnProgressStore.kt`（注释）, 对应 JUnit 测试。
**Interfaces:** 保留 `reported(Long)`、`toolCompleted(String, Boolean, Long): NudgeReason?`。

- [x] 添加连续多次成功上报后仍提醒、仅一次长命令也提醒、连续未响应仅两次、上报早于开始信号的用例；先运行观察失败。
- [x] 成功上报重置连续次数，移除整轮与 STALE 独立上限，保留冷却与免打扰条件。
- [x] 跑 `./gradlew test --tests '*ProgressNudge*'`，27 个测试通过；补充迟到开始信号用例后观察到预期失败，修复后纳入最终验证。

### Task 2: 时间显示（用户已撤回）

- [x] 移除时间文字、分钟刷新 Flow 及其专用测试，恢复原有显示实现。
- [x] 全部 10 份语言资源移除时间文案；同步 README、guide 与宣传镜头清单。
- [x] 本次仅做 IDE 检查、编译及重新打包，不重跑测试。

### Task 3: 交付核验

- [x] 核对 Codex 官方文档快照的钩子与信任条件；在线页面连接超时，未宣称最新 CLI 验证。更新 README、guide、宣传同步说明，核查 plugin.xml 与 Marketplace。
- [x] 运行完整测试、IDE lint/build；运行 verifyPlugin，网络失败后使用同一验证器离线检查本地 IDE。
- [x] 独立审查未发现实质问题；未验证事项和交付清单见下。

## Execution Notes

- 用户已批准方案，按仓库要求一次完成，当前会话直接实施，不重复请求流程批准。
- Codex 在线官方页面连接超时；参考仓库官方快照，保持当前不自动注入需信任钩子的边界，不宣称完成最新 CLI 实测。
- 宣传技能要求用户确认拍摄范围；先交付软件与一项镜头清单，不把未渲染成片算作完成。
- 独立只读审查未发现实质问题，已核对 IDE 引用/调用链、10 种语言及取消等待；实际 CLI/UI 交互仍未验收。
- 首次全量测试与 IDE 构建并行，出现测试嵌套类缺失（如 PeerCoordinatorDispatchTest）；两者共用构建输出，改为串行 `test --rerun-tasks` 重新验证，不接受该次失败运行作为验收。
- 宣传盘点脚本在末尾 `git log | head -40` 因 `pipefail` 以 141 退出，已读取输出并手工核对实际分镜、Marketplace 与 plugin.xml，未修改无关脚本。

## 交付检查

| 检查项 | 处理 |
| --- | --- |
| 入口 | 进度统一进入终端顶部提示区；面板双击、右键打开及恢复仍使用同一编辑器。标签图标组、终端右键、消息导航不涉及新增入口。设置页原提醒开关立即生效，免打扰用例覆盖关闭再恢复。 |
| 说话触发 | 继续使用 `imux_session.report_progress`，不增加需要独立 MCP 工具的新操作。 |
| 三个 CLI | Claude/Pi 共用新提醒策略；Codex 保留主动上报，不注入需信任的钩子；三端均只显示状态、百分比与当前动作。真实三端操作未验收。 |
| 手机桥接 | 不新增中间进度推送，不复述手机动作，不改变绑定、离线/断开及最终回复转发。 |
| 三个平台 | 纯 Kotlin 状态，不涉及进程探测、路径或命令拼接的新分支；未在 Linux/Windows 实机运行。 |
| 多语言 | 全部 10 份消息资源撤回时间文案，中文及英文提示词不涉及修改。 |
| 文档与宣传 | README、guide 已更新；plugin.xml 和 Marketplace 的通用描述仍有效。视频未重渲染，单项镜头范围见 progress-promo-followup.md。 |
| 开了能关 | 原提醒开关保留，关闭不消耗额度；已通过 store 测试核对。 |
| 预约能取消 | 不涉及审查预约变更。 |
| 绑定能解除 | 不涉及手机绑定变更。 |
| 关闭能恢复 | 沿用原编辑器重开重新订阅最新状态的逻辑，本次不涉及变更。 |
| 失败能重试 | 工具失败不催促不扣额度；恢复成功调用后继续提醒，测试覆盖。启动/连接重试入口不涉及。 |
| 状态可见 | 只显示状态、百分比与当前动作；等待确认保留；结束/失败/中断收起。删除新增的分钟刷新任务，沿用原显示逻辑。 |

## 上一版验证结果（包含已撤回的时间显示）

- `./gradlew test --rerun-tasks --console=plain`：成功，3876 项，3790 通过、86 跳过、0 失败、0 错误。串行重跑未再出现嵌套类缺失。
- IDE `lint_files`：检查全部改动 Kotlin 文件，无错误；存在中文测试名、现有平台实验 API、Long delay 等检查告警。
- IDE `build_project`：成功，有其它文件的既有编译告警。
- `git diff --check`：通过。
- `./gradlew verifyPlugin`：因 Marketplace TLS 握手失败中断，尚未开始实际验证。
- 随后运行同一 `.verify/verifier-cli-1.410-all.jar check-plugin -offline`，针对 `.verify/ides/installed-idea` 和 `.verify/ides/IU-263.6800.24`：两份报告均为 `Compatible`，无依赖缺失；各报告 1 处 Deprecated、435 处 Experimental、2 处 Internal API 用法告警，没有 Critical 兼容问题。
- 离线报告：`/tmp/imux-continuous-progress-verifier-offline/`。测试和构建日志：`/tmp/imux-continuous-progress-full-retry.log`、`/tmp/imux-continuous-progress-verifier.log`。
- 原生组件预览：`build/reports/progress-preview-{light,dark}-{280,800}.png`，已查看浅色宽屏与深色窄屏。
- 安装包已生成：`build/distributions/imux-1.5.7.zip`。未安装到当前运行 IDE，未提交、推送或发布。
- 未验证：三端真实长任务、完整编辑器切换/关闭交互、Linux/Windows 实机。进度“直接消失”的原运行态判据未改；当前仅保留持续提醒改动。

## 用户撤回时间显示后的验证

- 已恢复通知生成、编辑器订阅及原有显示测试；删除新建的时间刷新测试。全部 10 份语言文件恢复，不留时间键或时间刷新函数引用。
- 本次入口、MCP 操作、手机桥接、平台分支及各项开关/退出流程不涉及改动。三端显示共用原实现，持续提醒修复保留。
- README、guide、设计与宣传清单已同步移除时间示例；原宣传片未加入过该显示，本次不涉及成片撤改。
- IDE lint 无错误；IDE build 成功（有其它文件既有告警）；`git diff --check` 通过。
- `./gradlew buildPlugin -x test --console=plain` 成功，已更新 `build/distributions/imux-1.5.7.zip`，未安装或发布。
- 本次未运行测试或重新做兼容验证；上节测试数量与兼容报告属于移除前版本，不能冒充本次验证结果。
