# 设计交底（design brief）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 插件凭 IDE 索引认出"这段代码属于哪套设计"，以 `imux_code` 的新工具 `design_brief` 交给 AI；Claude 和 Pi 在 AI 改了属于某套设计的文件、却没领交底时悄悄提醒。

**Architecture:** 识别核心是纯逻辑（`code/design/`），通过 `DesignIndex` 接口读索引，测试用假索引；`PsiDesignIndex` 用平台搜索 API 实现它并接进 `CodeNavigator`。提醒是一个按（会话、代理）记账的纯状态机，由 `imux_session` 的钩子入口驱动；识别在后台做，结果在下一次工具完成时随 `additionalContext` 送出，和进度提醒拼成一段。

**Tech Stack:** Kotlin、IntelliJ Platform 262（`DefinitionsScopedSearch`、`ReferencesSearch`、`ReadAction`）、Gson、JUnit 4、node（Pi 扩展行为测试）。

**Spec:** `docs/superpowers/specs/2026-12-05-design-brief-design.md`

## Global Constraints

- 只支持 IntelliJ Platform 262+，不加旧版兼容分支；不用反射。
- 测试只用 JUnit 4，方法名用中文反引号；含"任何/都/两/一律/全部/各"的用例名，每一支各有独立断言。
- 运行期读源码的结构断言复用 `SourceCode`（`src/test/kotlin/com/github/izerui/imux/SourceCode.kt`）。
- 交底单只给位置和名字，不给代码正文。
- 认不出就写 `status: "none"`，不硬编；命名推测标 `"by_naming"`；超时标 `status: "incomplete"`。
- 钩子回复不能等识别：Claude 钩子 1 秒、Pi 300 ms。识别一律在后台做。
- 钩子后端任何异常只当"不提醒"，不能让 CLI 收到报错（沿用 `SessionMcpProtocol` 的 `runCatching`）。
- Codex 不做提醒（外部钩子要用户授权信任），要写进代码注释与文档。
- 新开关 `designBriefNudgeEnabled` 默认 `true`；工具开关 `injectCodeTools` 关闭时新开关置灰。
- 文案改动同步 `src/main/resources/messages/` 下全部 10 个语言文件。
- 固定排除的通用父类型（全名）：`java.lang.Object`、`kotlin.Any`、`java.lang.Enum`、`kotlin.Enum`、`java.lang.Record`、`java.lang.Runnable`、`java.util.concurrent.Callable`、`java.lang.AutoCloseable`、`java.io.Closeable`、`java.io.Serializable`、`java.lang.Cloneable`、`java.lang.Comparable`、`kotlin.Comparable`、`java.lang.Iterable`、`kotlin.collections.Iterable`、`com.intellij.openapi.Disposable`；另外 `kotlin.Function*`、`kotlin.jvm.functions.Function*` 按前缀排除。

## Review Focus

1. **改的是非代码文件**（plugin.xml、README、properties）：不应触发识别，也不应提醒 → Task 5 加 `编辑非代码文件不触发识别`。
2. **一个类同时属于两套设计**（实现了两个工程接口）：交底单两套都列；提醒只针对还没领过的那套，领了其中一套，另一套照常提醒 → Task 4 加 `领过一套设计不压住同一文件所属的另一套`。
3. **AI 在同一批里先改文件再领交底**（并行工具调用，识别结果晚于领单到达）：领过的设计不能再挂起提醒 → Task 4 加 `识别结果晚于领单到达时不再挂起`。
4. **新建的文件还没进索引**（`Write` 刚创建）：识别得等索引看到文件；看不到就当"不属于"，不报错、不提醒 → Task 5 加 `识别失败时不挂起提醒也不抛出`。
5. **会话中途关掉开关**：已挂起的提醒不再送出；关掉"代码查询工具"开关后启动的会话一律不提醒 → Task 5 加 `开关关闭后挂起的提醒不送出` 与 `未挂代码工具的会话不提醒`。

---

## File Structure

| 文件 | 职责 |
|---|---|
| Create `src/main/kotlin/com/github/izerui/imux/code/design/DesignModel.kt` | `TypeRef`、`Design`、`Registry`、`DesignBrief`、`DesignIndex` 接口、通用父类型名单 |
| Create `src/main/kotlin/com/github/izerui/imux/code/design/DesignRecognizer.kt` | 纯识别逻辑：所属设计、登记处、参照例子、命名回退 |
| Create `src/main/kotlin/com/github/izerui/imux/code/design/DesignBriefJson.kt` | 交底单转 JSON |
| Create `src/main/kotlin/com/github/izerui/imux/code/design/PsiDesignIndex.kt` | 用平台搜索 API 实现 `DesignIndex` |
| Modify `src/main/kotlin/com/github/izerui/imux/code/CodeNavigator.kt` | 新增 `designBrief(query)`、`designHitsOfFile(path)`、`designKeysAt(query)` |
| Modify `src/main/kotlin/com/github/izerui/imux/code/CodeMcpProtocol.kt`、`CodeMcpService.kt` | 注册 `design_brief` 工具 |
| Create `src/main/kotlin/com/github/izerui/imux/code/design/DesignNudgePolicy.kt` | 提醒状态机 |
| Create `src/main/kotlin/com/github/izerui/imux/code/design/DesignNudgeText.kt` | 提醒文字（中英） |
| Create `src/main/kotlin/com/github/izerui/imux/code/design/DesignHookInput.kt` | 从钩子参数里认出"改了哪个文件""领了哪处交底" |
| Create `src/main/kotlin/com/github/izerui/imux/code/design/DesignNudgeTracker.kt` | 一个终端一份：持有状态机、调度后台识别 |
| Modify `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpProtocol.kt`、`SessionMcpService.kt`、`SessionLaunchContributor.kt` | 钩子接线、和进度提醒合并 |
| Modify `src/main/js/pi-imux-mcp.js` | 带上工具参数；一轮结束时发 `Stop` |
| Modify `src/main/kotlin/com/github/izerui/imux/settings/ImuxSettings.kt`、`settings/ui/ImuxIdeaMcpConfigurable.kt`、10 个 `messages/ImuxBundle*.properties` | 设置项 |
| Modify `src/main/kotlin/com/github/izerui/imux/settings/AgentGuidance.kt` | 引导词 |
| Modify `README.md`、`docs/guide.md` | 文档 |

---

### Task 1: 识别核心（纯逻辑）

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/code/design/DesignModel.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/code/design/DesignRecognizer.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/code/design/DesignRecognizerTest.kt`

**Interfaces:**
- Produces:
```kotlin
internal data class TypeRef(
    val qualifiedName: String, val name: String,
    val file: String, val line: Int,          // file：工程相对路径
    val inProject: Boolean, val inTest: Boolean, val isAbstract: Boolean,
)
internal data class Registry(val file: String, val covers: Int)   // covers：被多少个同类引用
internal data class Design(
    val key: String,                // 契约全名；命名推测为 "naming:<目录>/*<后缀>"
    val contract: TypeRef?,         // 命名推测为 null
    val namingSuffix: String?,      // 命名推测时的后缀，否则 null
    val members: List<TypeRef>,     // 同类实现，已排序
    val registries: List<Registry>, // 按 covers 降序
    val reference: TypeRef?,        // 最值得参照
    val tests: List<String>,        // 参照例子的测试文件
)
internal data class DesignBrief(val target: TypeRef, val designs: List<Design>, val complete: Boolean)
/** 提醒用的精简结果：设计键、显示名（契约短名或 *后缀）、同类数、触发它的文件。 */
internal data class DesignHit(val key: String, val label: String, val memberCount: Int, val file: String)
internal interface DesignIndex {
    fun supertypes(type: TypeRef): List<TypeRef>      // 全部祖先（不含自身）
    fun implementations(contract: TypeRef): List<TypeRef>  // 工程范围
    fun referencingFiles(type: TypeRef): Set<String>  // 引用它的文件，不含它自己的文件
    fun testFilesReferencing(type: TypeRef): List<String>
    fun typesInDirectory(type: TypeRef): List<TypeRef> // 与 type 同目录的工程类型
    fun timeLeft(): Boolean
}
internal val UNIVERSAL_SUPERTYPES: Set<String>
internal val UNIVERSAL_SUPERTYPE_PREFIXES: List<String>  // "kotlin.Function", "kotlin.jvm.functions.Function"
internal class DesignRecognizer(private val index: DesignIndex) {
    /** full=false 为轻量模式：认设计、找登记处（库契约判定要用），跳过参照例子和测试。 */
    fun brief(target: TypeRef, full: Boolean = true): DesignBrief
}
internal fun Design.hit(file: String): DesignHit   // label 取 contract 短名；命名推测取 "*" + namingSuffix
```

- [ ] **Step 1: 写失败的测试**（假索引 `FakeIndex` 用 map 描述类型图，`timeLeft` 可由测试控制）

```kotlin
@Test fun `工程接口有两个以上实现就算一套设计`()  // Handler 接口，A、B 两个实现 → designs.single().key == "app.Handler"，members 名字 == ["A","B"]
@Test fun `工程接口只有一个实现不算设计`()          // → designs 为空
@Test fun `通用父类型一律排除`()                    // 对 UNIVERSAL_SUPERTYPES 里的 java.lang.Runnable、com.intellij.openapi.Disposable 各断言一次 designs 为空；kotlin.jvm.functions.Function1 按前缀断言一次
@Test fun `库契约要有共同登记处才算设计`()          // 库接口 Configurable（inProject=false），A、B、C 实现都被 plugin.xml 引用 → 算，registries.first() == Registry("plugin.xml", 3)
@Test fun `库契约没有共同登记处不算设计`()          // 三个实现各被不同文件引用 → designs 为空
@Test fun `测试代码里的父类型不算设计`()            // contract.inTest = true → designs 为空
@Test fun `登记处要被至少一半且至少两个同类引用`()  // 4 个同类：X.kt 引用 2 个 → 算；Y.kt 引用 1 个 → 不算；同类自身文件与测试文件不计
@Test fun `参照例子按非测试、非抽象、有测试、同目录的顺序挑`() // 构造四个候选各缺一项，断言选中满足全部条件的那个；再去掉它，断言退到"有测试"优先于"同目录"
@Test fun `没有所属设计时按同目录同后缀至少三个推测`() // FooHandler、BarHandler、BazHandler 同目录 → key == "naming:<dir>/*Handler"，namingSuffix == "Handler"，contract == null
@Test fun `同后缀只有两个不推测`()
@Test fun `一个类属于两套设计时两套都列出`()        // 实现 Handler 与 Plugin 两个工程接口 → keys == ["app.Handler","app.Plugin"]
@Test fun `超时返回已认出的部分并标未查完`()        // timeLeft 在第一套设计后变 false → complete == false，designs.size == 1
@Test fun `轻量判断与完整交底认出的设计一致`()      // 同一张图：brief(t, full=false) 与 brief(t) 的 designs.map { it.key } 相等，对工程契约、库契约、命名推测三种图各断言一次；轻量模式下 reference 为 null、tests 为空
```

- [ ] **Step 2: 运行确认失败**

Run: `./gradlew test --tests 'com.github.izerui.imux.code.design.DesignRecognizerTest'`
Expected: FAIL（`DesignRecognizer` 未定义）

- [ ] **Step 3: 实现 `DesignModel.kt` 与 `DesignRecognizer`**

规则照 spec 4.3：契约 = 祖先中去掉通用名单与 `inTest` 的；工程契约要求 `implementations` 中 `inProject && !inTest` ≥ 2；库契约另需非空 `registries`。登记处：对每个同类取 `referencingFiles`，去掉同类自身文件与 `testFilesReferencing` 里的文件，覆盖数 ≥ max(2, ceil(n/2)) 的入选。参照例子按（非测试、非抽象、`testFilesReferencing` 非空、与 target 同目录、名字）排序取第一个。命名回退：契约为空时，从 `typesInDirectory` 取与 target 共享的最长 PascalCase 词尾后缀（至少一个完整单词），同后缀 ≥ 3 个。每处理完一套设计检查 `timeLeft()`。

- [ ] **Step 4: 运行确认通过**

Run: 同 Step 2，Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/github/izerui/imux/code/design src/test/kotlin/com/github/izerui/imux/code/design
git commit -m "feat(design): 设计交底的识别核心"
```

---

### Task 2: 交底单转 JSON

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/code/design/DesignBriefJson.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/code/design/DesignBriefJsonTest.kt`

**Interfaces:**
- Consumes: Task 1 的 `DesignBrief`、`Design`
- Produces: `internal fun designBriefJson(brief: DesignBrief, limit: Int): JsonObject`

输出结构：
```json
{ "status": "found" | "none" | "incomplete",
  "target": {"name","file","line"},
  "designs": [{
    "contract": {"name","qualified_name","file","line","in_project"} ,   // 命名推测时省略
    "by_naming": "*Handler",                                              // 仅命名推测
    "member_count": 5, "members": [{"name","file","line"}], "directories": ["settings/ui"],
    "reference": {"name","file","line"}, "registries": [{"file","covers"}], "tests": ["..."],
    "advice": "To add another one, follow `ImuxLspConfigurable`, put it in settings/ui and register it in plugin.xml. Do not add branches to existing implementations to fit new behavior."
  }],
  "message": "No design found for this code. Proceed as usual."   // 仅 status none
}
```
`status`：designs 空且 complete → `none`；`!complete` → `incomplete`（designs 可非空）；否则 `found`。`members` 最多 `limit` 个（默认 10），超出时 `member_count` 仍为真实数。`advice` 由模板拼：有 reference 才写 follow，有 directories 且只有一个时写 put it in，有 registries 写 register it in 第一个。

- [ ] **Step 1: 写失败的测试**

```kotlin
@Test fun `认出设计时列出契约同类参照登记处和测试`()   // 用设置页示例数据，断言各字段值
@Test fun `没认出设计时状态为 none 并说明照常做`()     // status == "none"，message 存在，designs 为空数组
@Test fun `超时时状态为 incomplete 并保留已认出的部分`()
@Test fun `命名推测不带契约而带 by_naming`()
@Test fun `同类超过上限只列上限个而数量照实`()         // 15 个同类、limit 10 → members.size == 10，member_count == 15
@Test fun `输出不含代码正文`()                         // 遍历 JSON 所有字符串值，断言没有任何一个包含换行或 "{"（交底单只放名字、路径和建议句）
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.code.design.DesignBriefJsonTest'`，Expected: FAIL
- [ ] **Step 3: 实现 `designBriefJson`**
- [ ] **Step 4: 运行确认通过** — Expected: PASS
- [ ] **Step 5: Commit** — `git commit -m "feat(design): 交底单输出格式"`

---

### Task 3: 接上 IDE 索引并注册 `design_brief` 工具

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/code/design/PsiDesignIndex.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/code/CodeNavigator.kt`（新增三个公开方法，复用 `locate`、`enclosingType`、`supertypesOf`、`scope`、`scanDeadline`）
- Modify: `src/main/kotlin/com/github/izerui/imux/code/CodeMcpProtocol.kt`、`CodeMcpService.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/code/CodeMcpProtocolTest.kt`、Create `src/test/kotlin/com/github/izerui/imux/code/design/PsiDesignIndexSourceTest.kt`

**Interfaces:**
- Consumes: Task 1 `DesignIndex`、`DesignRecognizer`；Task 2 `designBriefJson`
- Produces:
```kotlin
// CodeToolsBackend 新增
suspend fun designBrief(query: CodeQuery): CodeToolResult
// CodeNavigator 新增（调用方负责 read action）
fun designBrief(query: CodeQuery): CodeToolResult
fun designHitsOfFile(path: String): List<DesignHit>  // 文件内所有顶层类型、轻量模式识别，按键去重；非代码文件、不支持的语言、索引里还没有的文件返回空。路径解析沿用 findFile（三平台规范化）
fun designKeysAt(query: CodeQuery): List<String>   // design_brief 指向的那处属于哪些设计
// CodeMcpProtocol.Companion
const val DESIGN_BRIEF = "design_brief"
```

- [ ] **Step 1: 写失败的测试**

`CodeMcpProtocolTest`：
- 把 `工具列表是查引用、调用链、继承、文件大纲四个只读工具…` 改为五个，断言名字顺序 `["find_references","call_hierarchy","type_hierarchy","file_outline","design_brief"]`，`design_brief` 的参数 == `setOf("file","line","column","symbol","max_results")`、required == `["file","line"]`、`readOnlyHint` 为 true。
- `四个工具都要求 Claude Code 直接加载…` 改名为 `五个工具都要求…` 并为 `design_brief` 加一条 `alwaysLoad` 断言。
- 新增 `design_brief 按位置定位并把上限交给后端`：调用 `{"file":"a.kt","line":3,"symbol":"Foo","max_results":5}`，断言后端收到 `"brief CodeQuery(file=a.kt, line=3, column=null, symbol=Foo, includeLibraries=false, limit=5)"`。
- 新增 `design_brief 不接受 include_libraries`：断言错误信息 `Unsupported argument: include_libraries`。
- 测试里的 `Backend` 实现新方法 `designBrief`，记录 `"brief $query"`。

`PsiDesignIndexSourceTest`（照 `LibraryParentScopeTest` 的 `wired` 写法）：
- `实现查询只在工程范围内找`：`wired("DefinitionsScopedSearch.search(")` 且源码含 `GlobalSearchScope.projectScope(`。
- `交底和设计键都经由同一个识别器`：在 `CodeNavigator.kt` 里 `wired("DesignRecognizer(PsiDesignIndex(")` 恰好出现一次，三个方法都调用它。

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.code.*'`，Expected: FAIL
- [ ] **Step 3: 实现**
  - `PsiDesignIndex(project, deadline, supertypesOf: (PsiElement) -> List<PsiElement>)`：`implementations` 用 `DefinitionsScopedSearch` + `projectScope`；`referencingFiles` 用 `ReferencesSearch` 汇总 `containingFile` 的工程相对路径；`inTest` 用 `TestSourcesFilter.isTestSources`；`isAbstract` 从结构视图节点或 `PsiModifierListOwner` 判定，判不了当 false；`typesInDirectory` 取同目录文件的结构视图顶层类型。`TypeRef` 与 `PsiElement` 的对应关系在类内用 map 保存。
  - `CodeNavigator.designBrief`：`locate(query)` → `enclosingType` → `DesignRecognizer.brief` → `designBriefJson(brief, query.limit.coerceAtMost(50))`；定位失败沿用现有失败结果。
  - `CodeMcpProtocol`：`DESIGN_BRIEF` 允许参数 `COMMON_ARGS - "include_libraries"`，`max_results` 缺省 10；工具说明按 `tools()` 注释里的四块写法：
    > "Use it before changing existing code or adding something similar to what already exists, so your change follows the project's existing design instead of adding a special case. It finds, from the IDE index, which design the code belongs to: the contract it implements, its sibling implementations, the one most worth following, where siblings are registered, and their tests. " + LOCATE + "Point it at the code you will change, or at any existing sibling or their shared interface when adding a new one. Returns names and positions only; read the reference implementation yourself. `status: none` means no design was found, so proceed as usual; `by_naming` means siblings were inferred from file names; `incomplete` means the search was cut off by time."
  - `CodeMcpService` 实现 `designBrief`，走现有 `run(query)`（含等索引、读动作）。
- [ ] **Step 4: 运行确认通过** — Expected: PASS；再跑 `./gradlew compileKotlin`。
- [ ] **Step 5: Commit** — `git commit -m "feat(code): imux_code 新增 design_brief 工具"`

---

### Task 4: 提醒状态机与提醒文字

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/code/design/DesignNudgePolicy.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/code/design/DesignNudgeText.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/code/design/DesignNudgePolicyTest.kt`、`DesignNudgeTextTest.kt`

**Interfaces:**
- Produces:
```kotlin
internal class DesignNudgePolicy {   // DesignHit 来自 Task 1
    fun designsResolved(agent: String, hits: List<DesignHit>)   // 后台识别完成：未领过、未提醒过的挂起
    fun briefFetched(agent: String, keys: Collection<String>)    // 领了交底：记为已领，并作废挂起的同设计提醒
    fun takePending(agent: String, failed: Boolean): DesignHit?  // 工具完成时取一条；failed 时不取（保留到下次）
    fun agentEnded(agent: String)                                // 子代理结束：清掉它的全部状态
    fun turnEnded()                                              // 一轮结束：所有挂起作废；"已领""已提醒"保留
}
internal const val MAIN_AGENT = ""   // 主会话的代理键
internal fun designNudgeText(chinese: Boolean, hit: DesignHit): String
```

提醒文字：
- 中：`你刚改的 {file} 属于「{label}」这套设计（工程内 {memberCount} 个同类）。继续之前先用 design_brief 领一份设计交底，按已有方式扩展，不要用条件分支绕过。`
- 英：`The file you just changed, {file}, belongs to the "{label}" design ({memberCount} siblings in this project). Before continuing, call design_brief to get the design brief and extend it the existing way instead of adding conditional branches.`

- [ ] **Step 1: 写失败的测试**

```kotlin
@Test fun `识别出未领过的设计时挂起并在下次工具完成时送出`()
@Test fun `每个代理每套设计只提醒一次`()                 // 同一设计两次 resolved，第二次 takePending 为 null
@Test fun `领过的设计不再提醒`()
@Test fun `领交底作废已挂起的同设计提醒`()
@Test fun `识别结果晚于领单到达时不再挂起`()             // 先 briefFetched 再 designsResolved → takePending 为 null
@Test fun `领过一套设计不压住同一文件所属的另一套`()     // 文件属 A、B；领 A → takePending 返回 B
@Test fun `工具出错那次不送出而留到下一次`()             // takePending(failed=true) 为 null，随后 takePending(false) 返回该条
@Test fun `一轮结束时挂起的提醒作废`()
@Test fun `主会话与子代理分开记账`()                     // 主会话领过 A，子代理改 A 文件仍挂起；子代理的提醒不会被主会话取走
@Test fun `子代理结束清掉它的状态`()                     // agentEnded 后同一 agent 键重新开始，能再提醒一次
```
`DesignNudgeTextTest`：`中英文提醒都带文件名设计名同类数和工具名`——中、英各一条断言，各自包含 file、label、memberCount 和 `design_brief`。

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.code.design.DesignNudge*'`，Expected: FAIL
- [ ] **Step 3: 实现**（每个 agent 一组：`fetched: Set<String>`、`nudged: Set<String>`、`pending: LinkedHashMap<String, DesignHit>`；`takePending` 取出时加入 `nudged`）
- [ ] **Step 4: 运行确认通过** — Expected: PASS
- [ ] **Step 5: Commit** — `git commit -m "feat(design): 未领交底时的提醒策略"`

---

### Task 5: 会话钩子接线（Claude）与后台识别

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/code/design/DesignHookInput.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/code/design/DesignNudgeTracker.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpProtocol.kt:40-68`
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt`（`register` 新增参数、backend 实现）
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionLaunchContributor.kt:20`
- Test: `src/test/kotlin/com/github/izerui/imux/code/design/DesignHookInputTest.kt`、`DesignNudgeTrackerTest.kt`、`src/test/kotlin/com/github/izerui/imux/sessiontools/SessionMcpProtocolTest.kt`

**Interfaces:**
- Consumes: Task 3 `CodeNavigator.designHitsOfFile` / `designKeysAt`；Task 1 `DesignHit`；Task 4 `DesignNudgePolicy`、`designNudgeText`、`MAIN_AGENT`
- Produces:
```kotlin
// DesignHookInput.kt
internal sealed interface DesignHookEvent {
    data class Edited(val file: String) : DesignHookEvent
    data class BriefFetched(val query: CodeQuery) : DesignHookEvent
}
internal fun designHookEvent(tool: String, input: JsonObject?): DesignHookEvent?
// 编辑类：Claude Edit/Write/MultiEdit（file_path）、NotebookEdit（notebook_path）；Pi edit/write（path）
// 领交底：tool 名以 "design_brief" 结尾，参数 file/line/column/symbol
// 非代码文件不在这里过滤：designHitsOfFile 对没有类型的文件返回空，自然不提醒

// DesignNudgeTracker.kt — 一个终端一份
internal class DesignNudgeTracker(
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,                       // 已挂代码工具 && designBriefNudgeEnabled
    private val chinese: () -> Boolean,
    private val resolveFile: suspend (String) -> List<DesignHit>,
    private val resolveBrief: suspend (CodeQuery) -> List<String>,
) {
    fun toolCompleted(agent: String, tool: String, input: JsonObject?, failed: Boolean): String?  // 立即返回，识别在 scope 里后台跑
    fun agentEnded(agent: String)
    fun turnEnded()
}
// SessionToolsBackend 新增
suspend fun designToolCompleted(agent: String, tool: String, input: JsonObject?, failed: Boolean): String? = null
suspend fun agentEnded(agent: String) = Unit
// SessionMcpService.register 新增参数
fun register(project: Project, tabId: String, agentType: AgentType, codeTools: Boolean): String
```

`SessionMcpProtocol` 钩子分支改为：
- `PostToolUse`/`PostToolUseFailure`：`agent = root.text("agent_id") ?: MAIN_AGENT`，`input = root.getAsJsonObject("tool_input")`；进度提醒只在主会话取（原逻辑不变）；设计提醒对所有代理取；两者都非空时 `"$progress\n\n$design"`；`failed` 时一律回空对象（两者的计数照常）。
- `SubagentStop`：原有 `backgroundReturned()` 之外，调用 `agentEnded(agent_id)`。
- `Stop`/`StopFailure`：`lifecycle` 对 Claude 照旧；`SessionMcpService` 里 design tracker 的 `turnEnded()` 对所有 CLI 调用（Pi 由 Task 6 发 `Stop`）。

`resolveFile` / `resolveBrief`：在 `smartReadAction(project)` 里调 `CodeNavigator(project).designHitsOfFile/designKeysAt`，整体 `withTimeoutOrNull(5_000)`，异常与超时返回空列表。

- [ ] **Step 1: 写失败的测试**

`DesignHookInputTest`：
```kotlin
@Test fun `各编辑类工具都认出改动文件`()        // Edit、Write、MultiEdit、NotebookEdit、Pi edit、Pi write 各一条断言
@Test fun `领交底的调用认出定位参数`()          // tool "mcp__imux_code__design_brief" → BriefFetched(CodeQuery("a.kt",3,null,"Foo"))
@Test fun `其他工具不产生事件`()                // Read、Bash 各断言 null
```
`DesignNudgeTrackerTest`（`runTest` + `StandardTestDispatcher`，`resolveFile` 由测试注入并记录收到的路径）：
```kotlin
@Test fun `改完文件当次不提醒而在识别完成后的下一次工具完成时提醒`()
@Test fun `编辑非代码文件不触发识别`()          // resolveFile 返回空 → 不提醒；断言 resolveFile 收到了路径（区分"没走识别"与"走了没结果"由下一条负责）
@Test fun `识别失败时不挂起提醒也不抛出`()      // resolveFile 抛异常 → toolCompleted 正常返回 null
@Test fun `开关关闭后挂起的提醒不送出`()        // 挂起后 enabled 变 false → 下次 toolCompleted 返回 null
@Test fun `未挂代码工具的会话不提醒`()          // enabled 恒 false → resolveFile 从未被调用（断言调用记录为空）
@Test fun `领交底后同设计的文件不再提醒`()      // resolveBrief 返回 ["app.Handler"]
```
`SessionMcpProtocolTest`：
```kotlin
@Test fun `钩子把代理和工具参数交给设计提醒`()                 // 带 agent_id 与 tool_input 的 PostToolUse → 后端记录 (agent, tool, input)
@Test fun `进度提醒和设计提醒同时有时拼成一段`()               // 两者都返回文本 → additionalContext == "进度\n\n设计"
@Test fun `子代理的工具完成只取设计提醒不取进度提醒`()         // agent_id 非空 → toolCompleted 未被调用、designToolCompleted 被调用
@Test fun `子代理结束时通知设计提醒清理`()                     // SubagentStop 带 agent_id → agentEnded 收到该 id
@Test fun `工具出错时两种提醒都不回`()
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.code.design.*' --tests 'com.github.izerui.imux.sessiontools.*'`，Expected: FAIL
- [ ] **Step 3: 实现**；`SessionLaunchContributor` 传 `codeTools = ImuxSettings.getInstance().state.injectCodeTools`（与 `CodeLaunchContributor.prepare` 读的是同一时刻的设置）；tracker 随 `protocols.register` 的凭证一起创建，`revoke` 时取消其后台任务。
- [ ] **Step 4: 运行确认通过** — Expected: PASS；`./gradlew compileKotlin` 通过。
- [ ] **Step 5: Commit** — `git commit -m "feat(design): Claude 钩子接上设计交底提醒"`

---

### Task 6: Pi 扩展转发工具参数与轮次结束

**Files:**
- Modify: `src/main/js/pi-imux-mcp.js`（`registerProgressNudge`）
- Test: `src/test/kotlin/com/github/izerui/imux/terminal/PiPluginMcpBehaviorTest.kt`

**Interfaces:**
- Consumes: Task 5 钩子入口（`tool_input` 字段、`Stop` 事件）
- Produces: Pi 发出的请求体 `{"hook_event_name","tool_name","tool_input"}`；`agent_end` 时额外 POST `{"hook_event_name":"Stop"}`

- [ ] **Step 0: 实测 Pi 事件字段** — 在本机 Pi 版本上确认 `tool_execution_end` 是否带 `args`、`tool_execution_start` 是否带 `toolCallId` 与 `args`、编辑工具名和路径参数名，以及 Pi 有没有独立上下文的子代理。结论写进 `registerProgressNudge` 上方注释。若 `tool_execution_end` 不带参数，就在 `tool_execution_start` 按 `toolCallId` 记下、`end` 时取出并删除。若 Pi 没有独立子代理，保持 `parentToolCallId` 过滤（只处理主会话）。

- [ ] **Step 1: 写失败的测试**（沿用该文件的 `run("""...""")` 与 fetch 桩写法）

```kotlin
@Test fun `工具完成的询问带上该次工具的参数`()        // 触发 start(args={path:"a.kt"}) + end → 请求体 tool_input.path == "a.kt"
@Test fun `参数用完即删不在内存里累积`()              // 同一 toolCallId 第二次 end 的请求体不带 tool_input
@Test fun `一轮结束时通知插件`()                      // 触发 agent_end → 收到一条 hook_event_name == "Stop" 的请求
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.terminal.PiPluginMcpBehaviorTest'`，Expected: FAIL
- [ ] **Step 3: 实现**（`Stop` 请求同样 `AbortSignal.timeout(300)`、吞掉错误、不交还 Promise 阻塞 Pi）
- [ ] **Step 4: 运行确认通过** — Expected: PASS
- [ ] **Step 5: Commit** — `git commit -m "feat(pi): Pi 扩展转发工具参数与轮次结束"`

---

### Task 7: 设置项与多语言文案

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/settings/ImuxSettings.kt:~100`
- Modify: `src/main/kotlin/com/github/izerui/imux/settings/ui/ImuxIdeaMcpConfigurable.kt:73-80`
- Modify: `src/main/resources/messages/ImuxBundle*.properties`（10 个）
- Test: `src/test/kotlin/com/github/izerui/imux/settings/ImuxSettingsTest.kt`、Create `src/test/kotlin/com/github/izerui/imux/settings/ui/DesignBriefSettingsSourceTest.kt`

**Interfaces:**
- Produces: `ImuxSettings.State.designBriefNudgeEnabled: Boolean`（默认 `true`），Task 5 的 `enabled` 读它；消息键 `settings.design.brief.nudge.enable`、`settings.design.brief.nudge.comment`

中文文案（`ImuxBundle_zh_CN.properties`）：
```
settings.code.tools.group=看大纲、查调用链、设计交底
settings.code.tools.inject=给 Imux 会话添加看大纲、查用法、查调用链、查继承、设计交底工具
settings.design.brief.nudge.enable=AI 改代码前没看设计交底时提醒它
settings.design.brief.nudge.comment=AI 修改了属于某套设计的文件、却还没看过这块的设计交底时，悄悄提醒它先看再继续，对话里不显示。每套设计只提醒一次。立即生效，正在运行的会话也一样。Codex 不支持（它的外部钩子需要用户授权信任）。
```
英文（`ImuxBundle.properties`）：
```
settings.code.tools.group=Outline, Call Chains, Design Brief
settings.code.tools.inject=Add outline, references, call chain, inheritance and design brief tools to Imux sessions
settings.design.brief.nudge.enable=Remind the AI when it edits code without reading the design brief
settings.design.brief.nudge.comment=When the AI edits a file that belongs to an existing design without having read that design's brief, quietly remind it to read the brief before continuing. Not shown in the conversation. Once per design. Takes effect immediately, including running sessions. Not supported for Codex (its external hooks require the user to trust them).
```
繁中、日、韩、德、法、西、葡、俄照此翻译。

- [ ] **Step 1: 写失败的测试**
  - `ImuxSettingsTest`：`设计交底提醒默认打开` → `assertTrue(ImuxSettings.State().designBriefNudgeEnabled)`。
  - `DesignBriefSettingsSourceTest`（`SourceCode` 读 `ImuxIdeaMcpConfigurable.kt`）：`提醒开关绑定设置并随工具开关置灰` → 含 `bindSelected(settings.state::designBriefNudgeEnabled)` 与 `.enabledIf(codeToolsToggle.selected)`。
  - 多语言由现有 `ImuxBundleTest` 守（键在各语言文件齐全）；先跑它确认新键缺失时失败。
- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.settings.*' --tests 'com.github.izerui.imux.ImuxBundleTest'`，Expected: FAIL
- [ ] **Step 3: 实现**（工具开关的 `checkBox` 存成 `codeToolsToggle`；新开关放在同一 `group` 的下一行）
- [ ] **Step 4: 运行确认通过** — Expected: PASS
- [ ] **Step 5: Commit** — `git commit -m "feat(settings): 设计交底提醒开关"`

---

### Task 8: 引导词

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/settings/AgentGuidance.kt`（`EN`、`ZH` 的 `priorities`）
- Test: `src/test/kotlin/com/github/izerui/imux/settings/AgentGuidanceTest.kt`

**Interfaces:**
- Consumes: Task 3 工具名 `design_brief`

在 `priorities` 的 `codeTools` 分支加一条：
- WORKER 中：`- 改动已有代码或新增和已有某某同类的功能之前：用 \`$CODE_TOOLS_SERVER\` 的 \`design_brief\` 领一份设计交底，按系统已有的方式扩展（照参照例子写、在登记处登记），不要在出错处加条件分支绕过。交底说没发现设计时，照常做。`
- WORKER 英：`- Before changing existing code or adding something similar to what already exists: \`design_brief\` from \`$CODE_TOOLS_SERVER\`, then extend the existing design the way it is already done (follow the reference implementation, register where siblings are registered) instead of adding a conditional branch where the problem shows. If it finds no design, proceed as usual.`
- INVESTIGATOR 中：`- 审查改动时：对改动涉及的代码用 \`design_brief\` 领一份设计交底，检查改动是否顺着已有设计扩展，而不是用条件分支绕过。`
- INVESTIGATOR 英：`- When reviewing a change: \`design_brief\` on the code it touches, to check whether the change extends the existing design rather than working around it with conditional branches.`

- [ ] **Step 1: 写失败的测试**
```kotlin
@Test fun `挂了代码工具时干活的和只查不改的各自拿到设计交底一条`()  // 中英 × WORKER/INVESTIGATOR 四种组合各一条断言：WORKER 含"领一份设计交底"/"then extend the existing design"，INVESTIGATOR 含"检查改动是否顺着已有设计"/"to check whether the change extends"
@Test fun `没挂代码工具时引导词不提设计交底`()                      // codeTools=false、ideaMcp=true，中英各断言不含 "design_brief"
```
- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.settings.AgentGuidanceTest'`，Expected: FAIL
- [ ] **Step 3: 实现**
- [ ] **Step 4: 运行确认通过** — Expected: PASS
- [ ] **Step 5: Commit** — `git commit -m "feat(guidance): 引导智能体动手前先领设计交底"`

---

### Task 9: 文档、注释与整体验证

**Files:**
- Modify: `README.md`、`docs/guide.md`（代码查询工具一节加"设计交底"与提醒开关说明，写明 Codex 不提醒）
- Modify: `src/main/kotlin/com/github/izerui/imux/code/CodeLaunchContributor.kt`（类注释：开关名与包含设计交底）
- Modify: `src/main/kotlin/com/github/izerui/imux/turn/TurnSignalParser.kt:41-44`（三端结论里加一行"设计交底提醒同进度提醒：Claude、Pi 做，Codex 不做"）

- [ ] **Step 1: 写文档与注释**
- [ ] **Step 2: 全量测试** — Run: `./gradlew test`，Expected: BUILD SUCCESSFUL
- [ ] **Step 3: 平台兼容验证** — Run: `./gradlew verifyPlugin`，Expected: 无 Critical 问题（本功能只用公开 API）
- [ ] **Step 4: IDE 里实测**（`./gradlew runIde` 打开 imux 工程本身）：
  - Claude 会话里让 AI 对 `ImuxLspConfigurable.kt` 调 `design_brief`，交底单列出 `Configurable`、5 个同类、`plugin.xml` 登记处。
  - 对一个只实现 `Disposable` 的服务类调用，结果 `status: none`。
  - 让 AI 直接改 `ImuxSpeechConfigurable.kt`（不先领），下一次工具后收到中文提醒；先领再改不提醒。
  - 关掉提醒开关后重复，不再提醒。
  - Pi 会话重复第三条。
- [ ] **Step 5: Commit** — `git commit -m "docs: 设计交底说明与三端结论"`
