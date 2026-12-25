import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    // AGP 9 起内置 Kotlin（built-in Kotlin），不再需要 kotlin-android 插件；
    // kotlin-compose / kotlin-serialization 仍需显式应用，版本与 kotlin 对齐。
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    // Room 代码生成：KSP（2.2.10-2.0.2，与 Kotlin 2.2.10 配对）。
    alias(libs.plugins.ksp)
    // Hilt（P3）：@AndroidEntryPoint / @HiltViewModel / @HiltWorker 的字节码
    // 转换与代码生成靠它；hilt-compiler 与 androidx.hilt:hilt-compiler
    // 走下面的 ksp（与 Room 共用 KSP 2.2.10-2.0.2）。
    alias(libs.plugins.hilt)
}

android {
    namespace = "dev.pocketvm"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.pocketvm"
        // memfd_create 是 API 30 符号，QEMU 执行层以 android30 为 target 编译。
        minSdk = 30
        targetSdk = 37
        versionCode = 63
        versionName = "0.11.5-qemu11.1.2-edk2026.08"

        // 调试快照要带构建工具链版本；从版本目录取，避免手抄漂移。
        buildConfigField("String", "AGP_VERSION", "\"${libs.versions.agp.get()}\"")
        buildConfigField("String", "KOTLIN_VERSION", "\"${libs.versions.kotlin.get()}\"")
        // 诊断包要能回答「这份 APK 是哪次提交编的」。直接读 .git（不 spawn git），
        // 读不到（源码压缩包、CI 浅克隆不给 .git）就写 unknown——绝不编一个。
        buildConfigField("String", "GIT_SHA", "\"${readGitSha(rootDir)}\"")

        // The MVP only ships an arm64 execution layer. 32-bit devices cannot run
        // a 64-bit guest, so there is no point in building other ABIs.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // 统一的侧载签名：多平台 / CI 用同一把 key，APK 才能互相覆盖升级。
    // 私钥不进仓库——本机放 ~/.pocketvm/pocketvm-signing.jks，CI 由 workflow
    // 从 Secret 解码到同一位置；也可用 -Ppvm.storeFile 或 PVM_KEYSTORE 指路径。
    // 找不到就回退 SDK 默认 debug key（新机器开箱能构建，只是签名不通用）。
    // 口令是固定的非机密值，保护对象是 .jks 文件本身。
    val sideloadKeystore: File? = listOfNotNull(
        (project.findProperty("pvm.storeFile") as String?)?.let { file(it) },
        System.getenv("PVM_KEYSTORE")?.let { file(it) },
        File(System.getProperty("user.home"), ".pocketvm/pocketvm-signing.jks"),
    ).firstOrNull { it.isFile }
    if (sideloadKeystore == null) {
        // 静默回退是 issue #4 签名事故的复发点：产物装得上、却覆盖不了
        // 官方包，用户只会在升级时撞上签名不匹配。至少构建时喊出来。
        logger.warn(
            "PocketVM: 未找到侧载签名 keystore（~/.pocketvm/pocketvm-signing.jks），" +
                "本次构建回退 SDK debug key，产物无法覆盖已发布的 dev.pocketvm。",
        )
    }
    if (sideloadKeystore != null) {
        signingConfigs.create("sideload") {
            storeFile = sideloadKeystore
            storePassword = System.getenv("PVM_STORE_PASSWORD") ?: "pocketvm-sideload"
            keyAlias = System.getenv("PVM_KEY_ALIAS") ?: "pocketvm"
            keyPassword = System.getenv("PVM_KEY_PASSWORD") ?: "pocketvm-sideload"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.findByName("sideload") ?: signingConfigs.getByName("debug")
            // A sideloaded build can be signed by another machine's debug key and
            // therefore cannot be replaced in place. -PpvmSideBySide produces a
            // variant that installs alongside it instead, which is this device's
            // only route in while the shipping id must stay `dev.pocketvm`.
            if (project.hasProperty("pvmSideBySide")) applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
            // 与 debug/perf 同一把侧载 key，避免 assembleRelease 产物未签名装不上。
            signingConfig = signingConfigs.findByName("sideload") ?: signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // 侧载用的「性能版」：release 的运行时（非 debuggable，Compose 不带调试开销），
        // 用同一把侧载签名；带 -PpvmSideBySide=true 时包名 dev.pocketvm.debug，与 debug 版是两个应用、数据目录分开，不能互相覆盖。
        // 构建：./gradlew :app:assemblePerf -PpvmSideBySide=true
        create("perf") {
            initWith(getByName("release"))
            isDebuggable = false
            isJniDebuggable = false
            signingConfig = signingConfigs.findByName("sideload") ?: signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            if (project.hasProperty("pvmSideBySide")) applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // QEMU is shipped as libqemu-system-aarch64.so inside jniLibs so that the
    // loader places it on an exec-capable, read-only path. That only works when
    // the native libraries are actually extracted at install time.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// 执行层必须带 PAC-free 协程补丁：ARMv9 上未打补丁的 QEMU 会在 50–300 秒内
// 因 siglongjmp 的 autiasp 校验失败随机 SIGILL（exit=132，见 AGENTS.md）。
// 哈希与 scripts/patch-qemu-pac.py 的 PATCHED_SHA256 一致；新增段按 16 KB 对齐，
// 天玑 9xxx / Android 15+ 的 16 KB 页设备才能加载。
val verifyQemuPacPatch by tasks.registering {
    // 全部在任务配置块内取本地值：Configuration Cache 下不允许任务闭包捕获 script 对象
    // （顶层 val / file(...) 都会被序列化成脚本引用）。
    val binary = layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so")
    val expectedSha = "23f22b576fca0221dc261ed3eb0f887fdcac9b5ded3e98d294d6efad7a2f9f24"
    inputs.file(binary)
    doLast {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(binary.asFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        if (digest != expectedSha) {
            throw GradleException(
                "执行层没有 PAC 补丁（sha256=$digest）。\n" +
                    "重建 QEMU 后必须重新打补丁：\n" +
                    "  python scripts/patch-qemu-pac.py --input <新构建的 .so> " +
                    "--output android/app/src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so",
            )
        }
    }
}

// 依赖库也要满足 16 KB 页：Android 15+ 的 16 KB 页设备上，linker64 要求每个 PT_LOAD
// 的 p_align >= 0x4000 且 p_offset ≡ p_vaddr (mod 0x4000)，否则拒绝加载；Android 17
// 装机还会弹「此应用不符合 16 KB 对齐要求」并逐个列出未对齐的库。
// 执行层本体链的时候带了 -Wl,-z,max-page-size=16384，但 glib 之外的依赖（Alpine 链
// 拿来的 gmp/nettle/lzfse/libpng/libtasn1）没有，靠 scripts/elf-page-align.py 重排。
val verifyElfPageAlign by tasks.registering {
    val libDir = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a")
    val page = 0x4000L
    inputs.dir(libDir)
    doLast {
        val problems = mutableListOf<String>()
        libDir.asFile.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".so") }
            .sortedBy { it.name }
            .forEach { lib ->
                val bytes = lib.readBytes()
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                fun u16(o: Int) = buf.getShort(o).toInt() and 0xffff
                fun u32(o: Int) = buf.getInt(o).toLong() and 0xffffffffL
                fun u64(o: Int) = buf.getLong(o)
                if (bytes.size < 64 || u32(0) != 0x464c457fL || bytes[4].toInt() != 2) {
                    problems += "${lib.name}: 不是 ELF64 文件"
                    return@forEach
                }
                val phoff = u64(32)
                val phentsize = u16(54)
                val phnum = u16(56)
                for (i in 0 until phnum) {
                    val base = (phoff + i.toLong() * phentsize).toInt()
                    if (u32(base) != 1L) continue // PT_LOAD
                    val offset = u64(base + 8)
                    val vaddr = u64(base + 16)
                    val align = u64(base + 48)
                    if (align < page || (vaddr - offset) % page != 0L) {
                        problems +=
                            "${lib.name}: LOAD[$i] p_align=0x${align.toString(16)} " +
                            "p_offset=0x${offset.toString(16)} p_vaddr=0x${vaddr.toString(16)}"
                    }
                }
            }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "以下依赖库不满足 16 KB 页对齐（16 KB 页设备上会被 linker64 拒绝）：\n" +
                    problems.joinToString("\n") { "  $it" } + "\n" +
                    "修：python scripts/elf-page-align.py --fix android/app/src/main/jniLibs/arm64-v8a",
            )
        }
    }
}

tasks.named("preBuild") {
    dependsOn(verifyQemuPacPatch)
    dependsOn(verifyElfPageAlign)
}

// verifyElfPageAlign 只查 src/main/jniLibs 下我们自己放进去的库。最终 APK 里还有
// 依赖 AAR 自带的 .so（当前是 androidx.graphics.path 与 datastore_shared_counter），
// 它们不在那个目录里——依赖一升级就可能悄悄带进 4 KB 对齐的库。assemble 完对
// 本次产出的 APK 内每个 *.so 再查一遍 PT_LOAD 对齐/同余，口径与 verifyElfPageAlign
// 相同；STORED（未压缩）条目另查 zip data offset 16 KB 对齐（本工程
// useLegacyPackaging=true 走 deflate 解压，这一条是防御以后改成不压缩）。
// 按变体分开注册：只校验本次 assemble 的产物，避免一个过期的旧 APK 拦住别的变体。
fun registerApkElfPageAlignCheck(taskName: String, apkPath: String) =
    project.tasks.register(taskName) {
        val apk = project.layout.buildDirectory.file(apkPath)
        val page = 0x4000L
        inputs.file(apk)
        doLast {
            val file = apk.get().asFile
            if (!file.isFile) throw GradleException("找不到 APK：${file.absolutePath}")
            val raw = file.readBytes()
            val problems = mutableListOf<String>()
            var checked = 0
            ZipFile(file).use { zip ->
                val entries = Collections.list(zip.entries())
                    .filter { !it.isDirectory && it.name.endsWith(".so") }
                    .sortedBy { it.name }
                for (entry in entries) {
                    checked++
                    val bytes = zip.getInputStream(entry).use { input -> input.readBytes() }
                    val prefix = "${file.name}!${entry.name}"
                    if (bytes.size < 64 ||
                        (bytes[0].toInt() and 0xff) != 0x7f || bytes[1] != 'E'.code.toByte() ||
                        bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
                        bytes[4].toInt() != 2 || bytes[5].toInt() != 1
                    ) {
                        problems += "$prefix: 不是 ELF64 小端文件"
                        continue
                    }
                    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    fun u16(o: Int) = buf.getShort(o).toInt() and 0xffff
                    fun u64(o: Int) = buf.getLong(o)
                    val phoff = u64(32)
                    val phentsize = u16(54)
                    val phnum = u16(56)
                    if (phentsize < 56 || phoff < 0 || phoff + phnum.toLong() * phentsize > bytes.size) {
                        problems += "$prefix: 程序头表越界"
                        continue
                    }
                    var loads = 0
                    for (i in 0 until phnum) {
                        val base = (phoff + i.toLong() * phentsize).toInt()
                        if (buf.getInt(base) != 1) continue // PT_LOAD
                        loads++
                        val offset = u64(base + 8)
                        val vaddr = u64(base + 16)
                        val align = u64(base + 48)
                        if (align < page || (vaddr - offset) % page != 0L) {
                            problems +=
                                "$prefix: LOAD[$i] p_align=0x${align.toString(16)} " +
                                "p_offset=0x${offset.toString(16)} p_vaddr=0x${vaddr.toString(16)}"
                        }
                    }
                    if (loads == 0) problems += "$prefix: 没有任何 PT_LOAD 段"
                    if (entry.method == ZipEntry.STORED) {
                        val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
                        var pos = -1
                        var from = 0
                        while (pos < 0 && from + 30 <= raw.size) {
                            if (raw[from] != 0x50.toByte() || raw[from + 1] != 0x4b.toByte() ||
                                raw[from + 2] != 0x03.toByte() || raw[from + 3] != 0x04.toByte()
                            ) {
                                from++
                                continue
                            }
                            val nl = (raw[from + 26].toInt() and 0xff) or
                                ((raw[from + 27].toInt() and 0xff) shl 8)
                            val el = (raw[from + 28].toInt() and 0xff) or
                                ((raw[from + 29].toInt() and 0xff) shl 8)
                            if (nl == nameBytes.size && from + 30 + nl <= raw.size &&
                                (0 until nl).all { raw[from + 30 + it] == nameBytes[it] }
                            ) {
                                pos = from + 30 + nl + el
                                break
                            }
                            from += 4
                        }
                        if (pos < 0) {
                            problems += "$prefix: 找不到 STORED 条目的本地文件头"
                        } else if (pos % page != 0L) {
                            problems += "$prefix: STORED 条目 data offset=0x${pos.toString(16)} 不是 16 KB 对齐"
                        }
                    }
                }
            }
            if (problems.isNotEmpty()) {
                throw GradleException(
                    "APK 内以下 .so 不满足 16 KB 页对齐（16 KB 页设备上会被 linker64 拒绝）：\n" +
                        problems.joinToString("\n") { "  $it" } + "\n" +
                        "自己的库修 jniLibs：python scripts/elf-page-align.py --fix android/app/src/main/jniLibs/arm64-v8a；" +
                        "依赖自带的库需升级/更换依赖。",
                )
            }
            logger.lifecycle("${file.name} 的 16 KB 页对齐复核通过：$checked 个 .so")
        }
    }

val verifyDebugApkElfPageAlign =
    registerApkElfPageAlignCheck("verifyDebugApkElfPageAlign", "outputs/apk/debug/app-debug.apk")
val verifyPerfApkElfPageAlign =
    registerApkElfPageAlignCheck("verifyPerfApkElfPageAlign", "outputs/apk/perf/app-perf.apk")
val verifyReleaseApkElfPageAlign =
    registerApkElfPageAlignCheck("verifyReleaseApkElfPageAlign", "outputs/apk/release/app-release.apk")
tasks.matching { it.name == "assembleDebug" }.configureEach { finalizedBy(verifyDebugApkElfPageAlign) }
tasks.matching { it.name == "assemblePerf" }.configureEach { finalizedBy(verifyPerfApkElfPageAlign) }
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(verifyReleaseApkElfPageAlign) }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    // 官方导航：Navigation Compose + Kotlin Serialization 类型安全路由（P0 导航迁移）。
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    // 官方结构化存储：Room 2.7.2（P2 数据层）。room-ktx 自 2.7.0 起已并入
    // room-runtime，不再单独引；编译期代码生成走 KSP。
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    // Hilt（P3）：官方依赖注入。hilt-android 是运行时，hilt-compiler 是
    // 注解处理（KSP）；androidx.hilt 的两个扩展分别给 Compose 的
    // hiltViewModel() 与 WorkManager 的 @HiltWorker 用。
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    // WorkManager（P3）：日志清理定时任务。只要 work-runtime-ktx
    //（CoroutineWorker）；配置走 Hilt 的 HiltWorkerFactory，见 di/AppModule。
    implementation(libs.androidx.work.runtime.ktx)
    // SSH 控制台：mwiede 的 JSch 分支，纯 Java、支持 rsa-sha2/ed25519。
    implementation(libs.jsch)
    // AVF（android.system.virtualmachine.*）是 @SystemApi，只能反射调用；
    // Android 14+ 隐藏 API 限制需要 HiddenApiBypass 在进程启动时放开。
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    // 调试接口（docs/debug-api.md）：本地 HTTP，只读 + 回环 + token。
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    // 路由级单测（ktor-server-test-host）；跑不起来就只测纯函数部分。
    testImplementation(libs.ktor.server.test.host)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
}

// Windows 命令行超长（32767 字符限制）救星：
// 当依赖众多（490+ jars / 81K+ 字符）时，通过 Manifest Pathing Jar 替换 Test 任务的超长 classpath，
// 使命令行中的 -cp 缩短为单个临时 jar，彻底解决 Windows 本机无法跑单测的阻塞问题。
tasks.withType<Test>().configureEach {
    if (System.getProperty("os.name").lowercase().contains("windows")) {
        // 配置期先取好临时目录与 FileCollection：doFirst 里不能碰 project（Configuration Cache 要求）。
        val pathingJar = File(temporaryDir, "test-classpath-pathing.jar")
        val pathingClasspath = project.objects.fileCollection().from(pathingJar)
        doFirst {
            val originalClasspath = classpath
            pathingJar.parentFile?.mkdirs()
            val manifest = Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                val classpathEntries = originalClasspath.files.joinToString(" ") { file ->
                    val urlStr = file.toURI().toURL().toString()
                    if (file.isDirectory && !urlStr.endsWith("/")) "$urlStr/" else urlStr
                }
                mainAttributes.putValue("Class-Path", classpathEntries)
            }
            JarOutputStream(FileOutputStream(pathingJar), manifest).close()
            classpath = pathingClasspath
        }
    }
}

/**
 * 读 `.git` 里当前提交的短 SHA，只给诊断包用（`BuildConfig.GIT_SHA`）。
 *
 * 不起 `git` 进程（构建机上 git 不一定在 PATH 里，Windows 还会多一个 32K 风险）；
 * 直接解析 `.git/HEAD`：`ref: refs/heads/x` 就去 `.git/refs/heads/x` 找，
 * 找不到再看 `packed-refs`。全失败返回 `unknown`——宁可没有，也不编一个假修订号。
 *
 * @param moduleDir 调用方典型传 `rootDir`（Gradle 根是 `android/`）。
 */
fun readGitSha(moduleDir: File): String {
    fun firstLine(file: File): String? = runCatching {
        file.takeIf { it.isFile }?.readLines()?.firstOrNull()?.trim()
    }.getOrNull()

    // 从 android/ 往上找 .git，最多 4 层（android/.git 或仓库根 .git 都覆盖）。
    var dir: File? = moduleDir
    var gitDir: File? = null
    while (dir != null && gitDir == null) {
        val candidate = File(dir, ".git")
        if (candidate.isDirectory) {
            gitDir = candidate
            break
        }
        // worktree/子模块的 .git 是文件，内容 "gitdir: <path>"。
        val pointer = firstLine(candidate)
        if (pointer != null && pointer.startsWith("gitdir:")) {
            val resolved = File(dir, pointer.removePrefix("gitdir:").trim())
            if (resolved.isDirectory) {
                gitDir = resolved
                break
            }
        }
        dir = dir.parentFile
    }
    val repo = gitDir ?: return "unknown"
    val head = firstLine(File(repo, "HEAD")) ?: return "unknown"
    val sha = if (head.startsWith("ref:")) {
        val refPath = head.removePrefix("ref:").trim()
        firstLine(File(repo, refPath))
            ?: runCatching {
                // packed-refs 的首行是 "# pack-refs with: ..."，必须按行匹配 ref 名。
                File(repo, "packed-refs").takeIf { it.isFile }?.readLines()
                    ?.firstOrNull { line -> !line.startsWith("#") && line.endsWith(" $refPath") }
                    ?.substringBefore(' ')
            }.getOrNull()
    } else {
        head
    }
    val short = sha?.takeIf { it.length >= 7 }?.take(7) ?: return "unknown"
    return if (short.all { it.isDigit() || it in 'a'..'f' }) short else "unknown"
}

