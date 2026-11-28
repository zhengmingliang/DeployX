import java.util.Properties

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.3.10"
    id("org.jetbrains.intellij") version "1.17.4"
}

group = "com.alianga.idea.deploy"
version = "1.1.3"

// 本地 IDEA 安装路径探测（避免硬编码个人机器路径）：
// 1. 环境变量 IDEA_HOME（推荐显式指定）
// 2. gradle.properties 的 ideaHome 属性
// 3. 常见 Toolbox 安装位置（Linux/macOS/Windows 通配）
// 都未命中时回退到 CI 的 compile-libs + 官方 SDK 下载
val localIdeaDir: File? = sequence {
    yieldAll(generateSequence(0) { it + 1 }.take(1).map { System.getenv("IDEA_HOME") }.filterNotNull())
    yield(providers.gradleProperty("ideaHome").orNull)
}.filterNotNull().firstOrNull()?.let { File(it) }
    ?: listOfNotNull(
        File(System.getProperty("user.home"), ".local/share/JetBrains/Toolbox/apps"), // Linux Toolbox
        File(System.getProperty("user.home"), "Library/Application Support/JetBrains/Toolbox/apps"), // macOS Toolbox
        File(System.getProperty("user.home"), "AppData/Local/Programs"), // Windows Toolbox 根
        File("C:/Program Files/JetBrains") // Windows 独立安装
    ).filter { it.isDirectory }
        .flatMap { dir -> dir.listFiles()?.toList().orEmpty() }
        .filter { it.name.startsWith("intellij-idea") }
        .maxByOrNull { it.lastModified() }
val hasLocalIdea = localIdeaDir?.exists() == true

// CloudTerminalRunner/CloudTerminalProcess 位于 terminal 插件的独立 module jar 中，
// plugins.set 不会自动加入，这里手动补充（compileOnly：运行时由 IDE 的 terminal 插件提供）
// 本地使用已安装文件，CI/无本地环境时使用 compile-libs 回退
val terminalCloudJar = if (hasLocalIdea && localIdeaDir != null) {
    fileTree(localIdeaDir) {
        include("plugins/terminal/lib/**/intellij.terminal.cloud.jar")
        include("plugins/terminal/lib/intellij.terminal.cloud.jar")
    }.singleOrNull() ?: File(localIdeaDir, "plugins/terminal/lib/modules/intellij.terminal.cloud.jar")
} else {
    File(projectDir, "compile-libs/intellij.terminal.cloud.jar")
}

repositories {
    mavenCentral()
}

dependencies {
    // SSH connection
    implementation("com.github.mwiede:jsch:2.28.3")

    // JSON processing
    implementation("com.google.code.gson:gson:2.10.1")

    // CloudTerminalRunner/CloudTerminalProcess 等类（运行时由 IDE terminal 插件提供）
    compileOnly(files(terminalCloudJar))

    // Test
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("com.google.code.gson:gson:2.10.1")
}

tasks.test {
    useJUnitPlatform()
    // 单测只覆盖纯逻辑，不需要 IDE 运行时；gradle-intellij-plugin 1.x 解析本地 IDE 的
    // vmoptions（$IDE_HOME 变量）会抛 IndexOutOfBounds，导致 test 任务无法执行，这里移除其 JVM 参数注入。
    doFirst {
        jvmArgumentProviders.clear()
        systemProperties.remove("java.system.class.loader")
    }
}

intellij {
    if (hasLocalIdea && localIdeaDir != null) {
        // 使用本地已安装的 IntelliJ IDEA（避免下载 ~700MB SDK）
        localPath.set(localIdeaDir.absolutePath)
    } else {
        // CI 或无本地安装环境：使用官方 2023.3.8 SDK
        version.set("2023.3.8")
    }
    // 依赖 terminal 插件，使其核心类在编译时可用（TerminalView/AbstractTerminalRunner 等）
    plugins.set(listOf("org.jetbrains.plugins.terminal"))
    pluginName.set("DeployX")
    updateSinceUntilBuild.set(true)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks {
    patchPluginXml {
        sinceBuild.set("233.8")
        untilBuild.set("263.*") // 兼容性范围：2023.3.8 - 2026.3
        changeNotes.set(
            runCatching {
                val fullText = File(projectDir, "src/main/resources/changelog.html").readText()
                // 仅截取最近版本的更新日志，避免超出 JetBrains Marketplace 数据库 TEXT 限制 (65535 字节)
                fun extractRecent(block: String, count: Int = 2): String {
                    val splits = Regex("(?i)<h3>").findAll(block).toList()
                    return if (splits.size > count) {
                        block.substring(0, splits[count].range.first).trimEnd() + "\n<p><i>... More in CHANGELOG ...</i></p>\n"
                    } else block
                }
                val enIdx = fullText.indexOf("<!--LANG:EN-->")
                val zhIdx = fullText.indexOf("<!--LANG:ZH-->")
                val endIdx = fullText.indexOf("<!--LANG:END-->").let { if (it >= 0) it else fullText.length }
                if (enIdx >= 0 && zhIdx > enIdx) {
                    val enBlock = extractRecent(fullText.substring(enIdx, zhIdx))
                    val zhBlock = extractRecent(fullText.substring(zhIdx, endIdx))
                    "$enBlock\n<hr/>\n$zhBlock"
                } else {
                    extractRecent(fullText, 2)
                }
            }.getOrElse { "DeployX changelog. See CHANGELOG.md for details." }
        )
    }

    // 发布 Token：优先环境变量，其次 gradle.properties，若 GRADLE_USER_HOME 被重定向则回退尝试读取 ~/.gradle/gradle.properties
    val publishToken: String = System.getenv("PUBLISH_TOKEN")?.takeIf { it.isNotBlank() }
        ?: providers.gradleProperty("publishToken").orNull?.takeIf { it.isNotBlank() }
        ?: runCatching {
            val userProps = File(System.getProperty("user.home"), ".gradle/gradle.properties")
            if (userProps.exists()) {
                val p = Properties().apply { userProps.reader().use { load(it) } }
                p.getProperty("publishToken")
            } else null
        }.getOrNull() ?: ""
    publishPlugin {
        token.set(publishToken)
        // 可选：指定发布渠道，默认是 stable
        // channels.set(listOf("beta"))
    }
    buildSearchableOptions {
        enabled = false
    }

    wrapper {
        gradleVersion = "8.4"
    }
}

// 1.1.3（8.1）：Plugin Verifier 对最低支持版本做二进制兼容验证矩阵
// 三个验证 IDE 缓存位于 ~/.cache/pluginVerifier/ides/（IU-2024.1.7 / 2024.2.6 / 2024.3.7.1）
tasks.register("verifyPluginMatrix") {
    group = "verification"
    description = "Runs verifyPlugin against the cached 2024.1/2024.2/2024.3 IDEs (local verification matrix)"
    doLast {
        val userHome = System.getProperty("user.home")
        val projectHome = System.getProperty("deployx.project.dir") ?: userHome + "/work/DeployX"
        val idesDir = File(userHome, ".cache/pluginVerifier/ides")
        val ides = listOf("IU-2024.1.7", "IU-2024.2.6", "IU-2024.3.7.1").mapNotNull { v ->
            File(idesDir, v).takeIf { it.exists() }
        }
        if (ides.isEmpty()) {
            println("verifyPluginMatrix: cached 2024 IDEs not found; run verifyPlugin (default) instead")
            return@doLast
        }
        val distDir = File(projectHome, "build/distributions")
        val pluginZip = distDir.listFiles { f -> f.name.endsWith(".zip") }?.maxByOrNull { it.lastModified() }
        if (pluginZip == null) {
            println("verifyPluginMatrix: no plugin zip in build/distributions - run buildPlugin first")
            return@doLast
        }
        val verifierJar = File(userHome, ".gradle/caches/modules-2/files-2.1/org.jetbrains.intellij.plugins/verifier-cli")
            .walkTopDown().filter { it.name.matches(Regex("verifier-cli-.*-all[.]jar")) }.firstOrNull()
        if (verifierJar == null) {
            println("verifyPluginMatrix: verifier-cli jar not found in gradle cache")
            return@doLast
        }
        var failed = false
        ides.forEach { ide ->
            println("verifyPluginMatrix: verifying ${pluginZip.name} against ${ide.name}...")
            val proc = ProcessBuilder("java", "-jar", verifierJar.absolutePath,
                "check-plugin", pluginZip.absolutePath, ide.absolutePath).inheritIO().start()
            if (proc.waitFor() != 0) failed = true
        }
        if (failed) {
            println("verifyPluginMatrix: FAILED (see verifier output above)")
        } else {
            println("verifyPluginMatrix: all cached 2024 IDEs verified")
        }
    }
}
