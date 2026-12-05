# 代码工具静默兼容 Git worktree Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 智能体在本仓库的 Git worktree 里传路径时，`imux_code` 五个工具与设计交底提醒都换算到主目录回答，结果路径换回 worktree，对智能体只字不提 worktree。

**Architecture:** 纯逻辑 `WorktreePaths` 从路径向上找 `.git` 文件认出本仓库 worktree 并做双向换算；`CodeMcpService` 在查询入口换算输入、把请求上下文 `PathView` 传给 `CodeNavigator`；所有结果路径经 `PathView.present` 统一输出；提醒入口复用同一换算。

**Tech Stack:** Kotlin、IntelliJ Platform 262、JUnit 4。

**Spec:** `docs/superpowers/specs/2026-12-05-worktree-compat-design.md`

## Global Constraints

- 只支持 262+，不用反射，只用公开 API。
- 智能体能读到的任何文字（工具说明、引导词、工具结果与失败信息、提醒文字）不得出现 "worktree"（不区分大小写）；对外文档不改。代码注释可以说明。
- 不启动进程，只读文件；路径统一正斜杠；Windows 盘符比较不区分大小写。
- 测试只用 JUnit 4，中文反引号方法名；含"任何/都/两/一律/全部/各"的用例名每支独立断言；分派逻辑断言要能区分"走了这支没结果"与"没走这支"。
- 未换算的请求行为与现在完全一致（已有测试全部保持通过）。
- 失败原因代号 `not_indexed`，信息逐字：`The IDE has not indexed this file. Query an existing file or the interface it implements, or use your own tools.`
- 行号容错窗口：上下 50 行。

## Review Focus

1. **工程目录是仓库的子目录**（`project.basePath` = 仓库根/sub）：换算按仓库根相对路径，输出仍正确 → Task 1 `工程在仓库子目录时按仓库根换算`。
2. **别的仓库的 worktree**：`.git` 文件指向其他仓库，不换算、维持原有 outside_project → Task 1 `其他仓库的 worktree 不换算`。
3. **主仓库自身路径**（`.git` 是目录）：不当作 worktree → Task 1 `主仓库目录不当作 worktree`。
4. **`gitdir` 为相对路径**：相对 worktree 根解析 → Task 1 `gitdir 相对路径按 worktree 根解析`。
5. **worktree 请求的结果里出现库路径**（jar 内）：不改写 → Task 2 `库路径不随请求改写`。

---

### Task 1: 认出 worktree 与双向换算（纯逻辑）

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/code/WorktreePaths.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/code/WorktreePathsTest.kt`

**Interfaces:**
- Produces:
```kotlin
/** 一次请求的路径视角：来自 worktree 时把主目录路径换回 worktree；否则原样（工程相对）。 */
internal data class PathView(val worktreeRoot: String?, val mainRoot: String?) {
    /** 输出一个本仓库文件的路径。worktreeRoot 为 null 时返回 projectRelative；否则 absoluteMainPath 在 mainRoot 内则换成 worktreeRoot + 相对部分，不在则原样返回 absoluteMainPath。 */
    fun present(absoluteMainPath: String, projectRelative: String): String
    val mapped: Boolean get() = worktreeRoot != null
    companion object { val DIRECT = PathView(null, null) }
}
internal data class MappedPath(val mainPath: String, val view: PathView)
internal class WorktreePaths(
    private val projectBase: String,
    private val readGitFile: (String) -> String?,  // 给定目录，若其下 `.git` 是文件则返回内容，否则 null
) {
    /** 绝对路径落在本仓库 worktree 内时返回换算结果；否则 null。 */
    fun map(absolutePath: String): MappedPath?
}
/** 生产用的文件读取：`.git` 是普通文件时读内容。 */
internal fun readGitFileFromDisk(directory: String): String?
```

- [ ] **Step 1: 写失败的测试**（`readGitFile` 用 map 假文件系统）
```kotlin
@Test fun `建在工程目录里的 worktree 换算到主目录`()      // base=/r，/r/.claude/worktrees/a/.git 内容 "gitdir: /r/.git/worktrees/a" → map("/r/.claude/worktrees/a/src/F.kt").mainPath == "/r/src/F.kt"，view.worktreeRoot == "/r/.claude/worktrees/a"
@Test fun `建在用户目录下的 worktree 换算到主目录`()      // /home/u/.codex/worktrees/1/imux/.git → "gitdir: /r/.git/worktrees/imux" → mainPath == "/r/src/F.kt"
@Test fun `Windows 路径与盘符大小写都能换算`()            // base="C:/r"，gitdir "c:\\r\\.git\\worktrees\\a"、查询 "C:\\w\\a\\src\\F.kt" → mainPath == "C:/r/src/F.kt"；另一条断言 present 输出用正斜杠
@Test fun `工程在仓库子目录时按仓库根换算`()              // base=/r/sub，gitdir 指 /r/.git/worktrees/a → map("/w/a/sub/F.kt").mainPath == "/r/sub/F.kt"
@Test fun `其他仓库的 worktree 不换算`()                  // gitdir: /other/.git/worktrees/a → null
@Test fun `主仓库目录不当作 worktree`()                   // readGitFile 对 /r 返回 null（.git 是目录）→ map("/r/src/F.kt") == null
@Test fun `gitdir 相对路径按 worktree 根解析`()           // 内容 "gitdir: ../../.git/worktrees/a"（worktree 根 /r/wt/a）→ 主根 /r
@Test fun `present 在普通请求原样返回工程相对路径`()
@Test fun `present 把主目录路径换回 worktree 而目录外路径原样`() // 两条断言：/r/src/F.kt → /w/a/src/F.kt；/lib/x.jar!/A.class → 原样
```
- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.code.WorktreePathsTest'`，Expected: FAIL
- [ ] **Step 3: 实现**（向上逐级找 `.git` 文件，最多到文件系统根；解析 `gitdir:` 行；要求倒数两级是 `.git/worktrees/<名>`；主根 = `.git` 的父目录；要求 `projectBase` 等于主根或以 `主根/` 开头；比较前统一正斜杠，盘符比较不区分大小写）
- [ ] **Step 4: 运行确认通过**
- [ ] **Step 5: Commit** — `feat(code): 认出本仓库 worktree 并做路径换算`

---

### Task 2: 代码工具的进出口接上换算

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/code/CodeMcpService.kt`（`ProjectCodeBackend.run` 入口换算、把 `PathView` 交给 `CodeNavigator`）
- Modify: `src/main/kotlin/com/github/izerui/imux/code/CodeNavigator.kt`（构造参数 `pathView: PathView = PathView.DIRECT`；`relativePath` 改为经 `pathView.present`；`symbolAt` 行号容错；`openFile` 换算后找不到时返回 `not_indexed`）
- Modify: `src/main/kotlin/com/github/izerui/imux/code/design/PsiDesignIndex.kt`（删除重复的 `relativePath`，改用 `CodeNavigator` 传入的路径函数）
- Test: `src/test/kotlin/com/github/izerui/imux/code/WorktreeWiringSourceTest.kt`（新）、`src/test/kotlin/com/github/izerui/imux/code/NearbySymbolTest.kt`（新）、`src/test/kotlin/com/github/izerui/imux/code/NoWorktreeWordingTest.kt`（新）

**Interfaces:**
- Consumes: Task 1 `WorktreePaths`、`PathView`、`MappedPath`、`readGitFileFromDisk`
- Produces:
```kotlin
// CodeNavigator 构造：internal class CodeNavigator(project, scanDeadline = <原默认>, pathView: PathView = PathView.DIRECT)
/** 行号容错的纯逻辑：在 [lines]（0 起）里找离 [line] 最近、在 ±window 内包含整词 [symbol] 的行号；没有返回 null。 */
internal fun nearestLineWithSymbol(lines: List<String>, line: Int, symbol: String, window: Int = 50): Int?
internal const val NOT_INDEXED_MESSAGE = "The IDE has not indexed this file. Query an existing file or the interface it implements, or use your own tools."
```
`ProjectCodeBackend`：每个方法先 `val mapped = worktreePaths.map(resolveQueryPath(project, file) ?: file)`；有结果时用 `mapped.mainPath` 替换 query/file 再同步与查询，并 `CodeNavigator(project, pathView = mapped.view)`；无结果时与现在一致。`worktreePaths` 用 `WorktreePaths(project.basePath!!, ::readGitFileFromDisk)`（basePath 为 null 时不换算）。
`symbolAt`：仅当 `pathView.mapped && symbol != null` 且原行找不到时，用 `nearestLineWithSymbol` 换行再找一次。
`openFile`：仅当 `pathView.mapped` 且换算后的主目录路径不存在时，返回失败 `codeFailure("not_indexed", NOT_INDEXED_MESSAGE)`。

- [ ] **Step 1: 写失败的测试**
  - `NearbySymbolTest`：`给定行有名字时就用给定行`、`名字下移时找到最近的下方行`、`名字上移时找到最近的上方行`、`超出窗口返回空`、`只认整词不认子串`（`Foo` 不匹配 `FooBar`）。
  - `WorktreeWiringSourceTest`（`SourceCode`）：`五个查询都先换算路径再查`（references、callHierarchy、typeHierarchy、fileOutline、designBrief 五个方法体各断言一次经过换算入口）；`结果路径只经一个输出函数`（`PsiDesignIndex.kt` 不再含 `fun relativePath`；`CodeNavigator.kt` 的 `relativePath` 体内调用 `pathView.present`）；`库路径不随请求改写`（`present` 的单测已在 Task 1，这里断言 jar 路径分支不经过 `present`：`"!/" in resolved` 分支源码不引用 `pathView`）；`行号容错只在换算过的请求里启用`（`symbolAt` 中 `nearestLineWithSymbol` 调用被 `pathView.mapped` 条件包住）。
  - `NoWorktreeWordingTest`：`智能体读到的文字都不提 worktree`——对 `CodeMcpProtocol.tools()` 序列化文本、`agentGuidance` 中英 × WORKER/INVESTIGATOR × codeTools/ideaMcp 组合、`designNudgeText` 中英（单设计与多设计）、`NOT_INDEXED_MESSAGE` 各自断言不含 "worktree"（`lowercase()` 后判断），每类一条断言。
- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests 'com.github.izerui.imux.code.*'`
- [ ] **Step 3: 实现**
- [ ] **Step 4: 运行确认通过**；`./gradlew compileKotlin`
- [ ] **Step 5: Commit** — `feat(code): 代码工具按 worktree 换算路径进出`

---

### Task 3: 设计交底提醒接上换算

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt:77-78, 189-`（`designQuery` 前换算编辑文件与领交底位置，`CodeNavigator(project, deadline, mapped.view)`）
- Test: 扩充 `src/test/kotlin/com/github/izerui/imux/code/WorktreeWiringSourceTest.kt`

**Interfaces:**
- Consumes: Task 1 `WorktreePaths`；Task 2 `CodeNavigator(project, scanDeadline, pathView)`

`resolveFile`：`path` 先 `map`；有结果用 `mainPath` 识别、`pathView = view`（于是 `DesignHit.file` 为 worktree 路径），磁盘同步针对 `mainPath`。`resolveBrief`：`query.file` 同样换算后识别。

- [ ] **Step 1: 写失败的测试**（`SourceCode`）：`提醒的两条识别都先换算路径`——`resolveFile` 与 `resolveBrief` 各一条断言，二者都经过同一个换算函数并把 `view` 交给 `CodeNavigator`。
- [ ] **Step 2: 运行确认失败**
- [ ] **Step 3: 实现**（换算函数与 Task 2 的 `ProjectCodeBackend` 共用，不复制）
- [ ] **Step 4: 运行确认通过**；全量 `./gradlew test`
- [ ] **Step 5: Commit** — `feat(design): 设计交底提醒按 worktree 换算路径`
