import java.util.Properties
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
    // 必须与 IDEA 2026.2 自身的 Kotlin 版本对齐：平台 jar 的 kotlin_module
    // 元数据是 2.3.0 版本，用 2.1.x 编译会报「incompatible version of Kotlin」。
    id("org.jetbrains.kotlin.jvm") version "2.3.21"
    id("org.jetbrains.intellij.platform") version "2.18.1"
    idea
}

// .verify（插件验证用的整套 IDE 副本，4.5G）和 .reference（JetBrains 官方文档与示例）都被 Git 忽略，
// 但不排除的话 IDE 会把它们当项目代码建索引：符号搜索混进官方示例里的同名类，按名字找重写对象时
// 还会去解析副本里几兆的打包 JS。这里声明排除，Gradle 同步时 IDE 照此设置；用 rg 检索不受影响。
idea {
    module {
        excludeDirs.addAll(listOf(file(".verify"), file(".reference")))
    }
}

group = "com.github.izerui"
version = "1.6.7"

repositories {
    // repo.maven.apache.org 在本机网络下 TLS 握手被重置，改用可达镜像。
    // 实测：cache-redirector.jetbrains.com 与 aliyun 可达，maven central 与
    // download.jetbrains.com 不可达。
    maven("https://maven.aliyun.com/repository/public")
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    // 读取 Codex 的 ~/.codex/state_5.sqlite 取会话标题。
    // 该库自带各平台原生库，体积较大，但 IDEA 未捆绑任何标准 JDBC 驱动，
    // 且 codex 的权威标题只存在于这个 sqlite 里（rollout 文件里没有）。
    implementation("org.xerial:sqlite-jdbc:3.49.1.0")

    // 通讯机器人扫码：在 IDE 内绘制二维码。平台未捆绑 ZXing；只用 core，不引入 javase。
    implementation("com.google.zxing:core:3.5.3")

    // 飞书语音消息是 Ogg Opus，而飞书语音识别只收 16k pcm；JDK 解不了 Opus，用纯 Java 的 Concentus（BSD 风格许可证，无传递依赖）。
    implementation("io.github.jaredmdobson:concentus:1.0.2")

    // 朗读：OpenAI 兼容的 /v1/audio/speech（open-tts 等）默认只回 MP3，JDK 的 javax.sound 解不了 MP3。
    // JLayer 是纯 Java 的 MP3 解码器（LGPL，无传递依赖），三个平台都能直接把 PCM 交给 SourceDataLine。
    implementation("javazoom:jlayer:1.0.1")

    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        // 用最新 262.10315 Community 平台编译并做 verifier 基线，同时保证产物能装到整个 262 系列。
        //
        // 262 生命周期内 JetBrains 改了 Experimental detachTab 的 JVM 签名：
        //   262.8665 / 262.9437: fun detachTab(tab): TerminalView
        //   262.10315+        : fun detachTab(tab)            // 返回值改成 Unit
        // 业务代码因此不能产生直接调用 detachTab 的字节码，而是在一个受控位置按参数反射调用；
        // 具体原因和生命周期约束见 TerminalHost.detachTabAcross262。
        //
        // 使用平台 installer，runIde 才会拿到当前系统需要的原生组件。通用仓库 ZIP
        // 不包含 platform-daemon-plugin/jetbrainsd_mac_aarch64.tar.gz，IDE 虽能启动，
        // 但 JetBrains OS Integration 会因 bundled daemon 缺失连续重试并报 SEVERE。
        // imux 必需的只有 Platform 与捆绑 Terminal；Java 只是可选依赖（见下），不需要数据库、Spring 等
        // Ultimate 专属插件。使用 Community 发行版可避免依赖报告展开整套 IU 插件及其可选缺失模块。
        // 优先复用 .verify 中相同构建号的完整 IDE；没有本地副本的环境（如 CI）仍下载安装包。
        val platformBuild = "262.10315.19"
        val localIde = layout.projectDirectory.dir(".verify/ides/IU-$platformBuild").asFile
        if (localIde.isDirectory) {
            val buildFile = listOf("Resources/build.txt", "build.txt").map(localIde::resolve).firstOrNull { it.isFile }
            check(buildFile?.readText()?.trim() == "IU-$platformBuild") {
                "$localIde 不是 IU-$platformBuild，请换成对应版本或移走该目录后重试。"
            }
            local(localIde)
        } else {
            intellijIdea(platformBuild)
        }
        bundledPlugin("org.jetbrains.plugins.terminal")
        // 会话报告内嵌显示用 JCEF；2026.2 起它是可被禁用的内置插件，plugin.xml 里为可选依赖
        bundledPlugin("com.intellij.modules.jcef")
        // 查代码工具补充判断「框架会自动调用」要用 Java 插件（UAST 翻译、程序入口清单）；plugin.xml 里为可选依赖，
        // 只在 imux-java.xml 登记的那一个类里用到，没有 Java 插件的 IDE 不加载。
        bundledPlugin("com.intellij.java")
        // 暂不引入 testFramework(TestFrameworkType.Platform)：
        // com.jetbrains.intellij.platform:test-framework 需从 JetBrains 仓库下载，
        // 本机网络下该主机 TLS 稳定被重置。它只服务于 BasePlatformTestCase 类的
        // 平台测试；核心逻辑测试仅依赖 JUnit 4，不受影响。
        // 网络条件允许时可加回，并恢复 AgentToolWindowRegistrationTest。
    }
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        // 默认的 `enable` 模式会给每个实现类补一份「桥接 override」，把接口里所有
        // 继承来的默认方法（含平台已弃用的 ToolWindowFactory.isApplicable、
        // EditorTabTitleProvider.getEditorTabTooltipText 等）都重新实现一遍并回调过去。
        // 我们一行都没写，插件验证器却报出 6 处「已弃用 API 用法」，来源就是这些桥接。
        // no-compatibility 让实现类直接继承接口的 JVM default 方法，桥接不再生成。
        // 本项目自己声明的接口都没有默认实现，不存在 DefaultImpls 的二进制兼容包袱。
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

intellijPlatform {
    // sqlite-jdbc 会向 JVM 全局 DriverManager 注册驱动，旧插件 ClassLoader
    // 无法可靠热卸载。开发时明确重启沙箱，避免 prepareSandbox 触发失败的动态重载。
    autoReload = false

    // 关闭字节码插桩：它需要下载 com.jetbrains.intellij.java:java-compiler-ant-tasks，
    // 而该仓库在本机网络下不可达。本插件不使用 GUI Designer 的 .form，
    // 也不依赖平台的 @NotNull 运行时断言插桩，关掉无影响。
    instrumentCode = false

    // 本机插件兼容性验证：`./gradlew verifyPlugin`。
    //
    // 验证器拿插件字节码对照**目标 IDE 自己的 jar**，验哪个版本就必须有哪个版本的 IDE——
    // 装了 263 验不了 262。插件商店的 Critical 判定就来自这一步，本地先跑一遍才能在上传前发现。
    // 实例：1.2.16 引用了 262 才有的 Experimental `FileEditorOpenRequest`，263 换了包，
    // 商店报 Class/Method not found，而 263 的 API 变更清单里并没有这一条（Experimental 不记录）。
    //
    // 验证用的 IDE 与验证器都放在 Git 忽略的 `.verify/` 下，不进版本库：
    // - `.verify/ides/<任意名>/`：每个子目录一份 IDE（macOS 取 `.app/Contents`），全部参与验证。
    //   可以是解压出的目录，也可以是指向已安装 IDE 的软链接；版本以目录里的 build.txt 为准。
    //   建议至少覆盖：262 最早小版本、262 最新、最新 EAP（262 内部也出过 detachTab 的二进制变更）。
    // - `.verify/verifier-cli-<版本>-all.jar`：验证器。本机下载 JetBrains Maven 不稳定，
    //   有本地 jar 就用本地的；没有时由 Gradle 插件自行下载。
    // 没有 `.verify/` 时（如 CI）不影响 build 与 test，只是 verifyPlugin 无 IDE 可验。
    pluginVerification {
        val verifyDir = layout.projectDirectory.dir(".verify").asFile
        verifyDir
            .listFiles { file -> file.name.matches(Regex("""verifier-cli-.+-all\.jar""")) }
            ?.maxByOrNull { it.name }
            ?.let { cliPath = it }
        // 与插件商店的 Critical 判定对齐：只有兼容问题与插件结构无效才算失败。
        // Gradle 插件默认还会因 Internal API 用法失败（IdeaMcpPort 读 MCP 插件 classloader
        // 用的 PluginManagerCore.getPlugin），商店把它列为告警而非拒收，报告里仍会列出。
        failureLevel = listOf(FailureLevel.COMPATIBILITY_PROBLEMS, FailureLevel.INVALID_PLUGIN)
        ides {
            verifyDir
                .resolve("ides")
                .listFiles { file -> file.isDirectory }
                ?.sortedBy { it.name }
                ?.forEach { local(it) }
        }
    }

    pluginConfiguration {
        ideaVersion {
            // detachTab 的返回类型漂移由 TerminalHost 中的窄反射桥接隔离，产物支持 262 及以上版本。
            sinceBuild = "262"
            // 不设置上界，允许 Marketplace 和 IDE 安装器将插件匹配到后续版本。
            // 未来平台 API 若发生不兼容，应通过针对性验证和新版本修复，而不是提前拒绝安装。
            untilBuild = provider { null }
        }

        // dev.sh 在打包前用 Freehand 根据最近一次发布以来的 Git 变化生成当前版本日志。
        // 通过 Gradle Provider 接入，文件内容会成为 patchPluginXml 的任务输入；直接在脚本里
        // 改 build/tmp 下的 plugin.xml 会绕过增量构建，命中缓存时反而把旧日志装进 ZIP。
        changeNotes =
            providers.gradleProperty("changeNotesFile").flatMap { path ->
                providers.fileContents(layout.projectDirectory.file(path)).asText
            }
    }
}

// 上报脚本必须以**文件**形式随插件安装存在：pi 的 -e 收的是路径，读不了 jar 内资源。
// 放进插件目录而不是运行时解压到别处，是为了守住「插件不写盘」这条承诺。
//
// 必须用 withType 而不是 named("prepareSandbox")：本插件注册了 5 个 PrepareSandboxTask
// 实例——prepareSandbox（buildPlugin 打包用）、prepareSandbox_runIdeBackend /
// _runIdeFrontend（runIde 的分体沙箱）、prepareTestSandbox（测试）、
// prepareTestIdePerformanceSandbox。named 只配到第一个。
//
// 打出来的 zip 因此仍然是对的，但 runIde 的沙箱与测试沙箱里都没有这个脚本：
// 开发时在沙箱里跑 pi，piReporterScript() 找不到文件就退回「不加 -e」，
// 会话照常起、只是标签页不跟随——正因为没有任何报错，这类缺失极难被发现。
// withType 覆盖全部实例，脚本在所有沙箱里都在。
tasks.withType<org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask> {
    from("src/main/js/pi-imux-reporter.js") { into("${project.name}/scripts") }
    from("src/main/js/pi-imux-tools.js") { into("${project.name}/scripts") }
    from("src/main/cli-capabilities") { into("${project.name}/scripts") }
    from("src/main/js/pi-imux-idea-mcp.js") { into("${project.name}/scripts") }
    from("src/main/js/pi-imux-session-guidance.js") { into("${project.name}/scripts") }
    from("src/main/js/pi-imux-mcp.js") { into("${project.name}/scripts") }
    // freehand 的启动注入（PYTHONPATH 指向这个目录，Python 启动时自动加载其中的 sitecustomize.py）
    from("src/main/freehand") {
        into("${project.name}/freehand")
        exclude("**/__pycache__/**", "**/*.pyc")
        includeEmptyDirs = false
    }
    // Claude Code 的 mod（会话保温、工具折叠）：启动 Claude 会话时用 `--plugin-dir` 加载。Claude Code 加载时会在 mod 目录里
    // 生成 `.claude-plugin/types/`，那是本机产物，不打进插件。
    from("src/main/claude-mods") {
        into("${project.name}/claude-mods")
        exclude("**/.claude-plugin/types/**")
        includeEmptyDirs = false
    }
}

// 朗读的默认语音服务（地址与 Key）：不进公开仓库，打包时从本机文件注入。
//
// 读取仓库根目录的 speech-defaults.properties（已在 .gitignore），键为 endpoint、apiKey；
// 也可以用 -Pimux.speech.endpoint= / -Pimux.speech.apiKey= 覆盖。都没有时注入空值，插件里就没有默认服务，
// 用户第一次用要自己在设置里填。生成的文件只在 build/ 下，随插件 jar 一起分发：
// 发布到插件商店后，安装包里仍能翻到这两个值，这是「有默认服务」不可避免的代价。
val speechDefaultsFile = layout.projectDirectory.file("speech-defaults.properties")
val generateSpeechDefaults by tasks.registering {
    val output = layout.buildDirectory.dir("generated/speech-defaults")
    val localFile = speechDefaultsFile.asFile
    val endpointOverride = providers.gradleProperty("imux.speech.endpoint")
    val keyOverride = providers.gradleProperty("imux.speech.apiKey")
    inputs.files(speechDefaultsFile).optional().withPropertyName("speechDefaultsFile")
    inputs.property("endpointOverride", endpointOverride.orElse(""))
    inputs.property("keyOverride", keyOverride.orElse(""))
    outputs.dir(output)
    doLast {
        val local = Properties()
        if (localFile.isFile) localFile.inputStream().use(local::load)
        val endpoint = endpointOverride.orNull ?: local.getProperty("endpoint", "")
        val apiKey = keyOverride.orNull ?: local.getProperty("apiKey", "")
        val target = output.get().file("imux/speech-defaults.properties").asFile
        target.parentFile.mkdirs()
        val out = Properties()
        out.setProperty("endpoint", endpoint.trim())
        out.setProperty("apiKey", apiKey.trim())
        // 不写时间戳注释：内容不变时产物逐字节相同，不打断增量构建
        target.writeText(out.stringPropertyNames().sorted().joinToString("\n", postfix = "\n") { k ->
            "$k=" + out.getProperty(k).replace("\\", "\\\\")
        })
    }
}
sourceSets.main {
    resources.srcDir(generateSpeechDefaults.map { it.outputs.files.singleFile })
}

// 本项目有一批「源码级」测试：ImuxLspUiSourceTest、PluginXmlRegistrationTest、
// ImuxBundleTest、SessionTabRestoreSourceTest 等等，都在运行期用
// `File("src/main/kotlin/…").readText()` 直接读源文件做结构断言。
//
// 而 `:test` 的默认输入只有 **classpath**（编译产物）。于是任何字节码等价的源码改动
// ——删一个尾逗号、改一句注释、重排格式——都不会改变 classpath 的哈希，Gradle 判定
// `:test` UP-TO-DATE / FROM-CACHE 直接跳过。实测：删掉 ImuxLspConfigurable.kt 里
// `ShellBinaryProbe(),` 的尾逗号再跑 `./gradlew test`，输出是 `> Task :test FROM-CACHE`,
// 测试**根本没有对着改动后的源码跑过**。这类「假绿」比测试没写还危险：
// 它让「我改了源码、测试还是绿的」看起来像一条通过的验证。
//
// 把这三个源码目录显式声明成 `:test` 的输入，源文件一变（哪怕只变注释）就重跑。
// 代价是注释改动也会触发一次测试，相对于假绿是划算的。
tasks.test {
    // Native process tests depend on installed executables, not just their names or PATH.
    // Installing pwsh into an existing PATH directory must not reuse a previously skipped run.
    // Compilation and packaging keep their caches; only test execution is always fresh.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Native process test prerequisites can change without source or PATH changes") { true }
    inputs.dir("src/main/cli-capabilities")
    listOf("src/main/kotlin", "src/main/resources", "src/main/js", "src/main/claude-mods", "src/main/freehand").forEach { dir ->
        inputs
            .dir(dir)
            .withPropertyName("sourceReadAtRuntime-${dir.replace('/', '-')}")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // **构建脚本自己也是运行期读的源码之一。** TerminalIntegrationSourceTest 打开
    // build.gradle.kts 核对上面那条 `from(…)` 的脚本路径与仓库里的文件对不对得上，
    // 而 `:test` 的输入里原本没有构建脚本：把 `pi-imux-reporter.js` 写错一个字母，
    // Gradle 判 `:test` UP-TO-DATE 直接跳过，那条断言**根本没跑过**——变异验证实测确认。
    // 与上面那段说的是同一类「假绿」，只是漏了这一个文件。
    inputs
        .file("build.gradle.kts")
        .withPropertyName("buildScriptReadAtRuntime")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file("dev.sh")
        .withPropertyName("devScriptReadAtRuntime")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // 设置页的桌面监视器下载地址要与文档、打包流水线发布的 tag 和文件名对得上（ImuxSettingsUiSourceTest）。
    inputs
        .files("README.md", "docs/guide.md", ".github/workflows/desktop-macos.yml")
        .withPropertyName("desktopMonitorDocsReadAtRuntime")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
