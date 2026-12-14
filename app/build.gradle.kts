import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.ksp)
    id("com.aliothmoon.maameow.resource-pack")
    id("com.aliothmoon.maameow.i18n-verify")
}

/** 单测 JVM 的 -javaagent：ByteBuddy agent 原始 jar，版本跟单测类路径上 MockK 带进来的那份走 */
val mockkAgent: Configuration by configurations.creating {
    isTransitive = false
}
configurations.matching { it.name == "debugUnitTestRuntimeClasspath" }.configureEach {
    mockkAgent.shouldResolveConsistentlyWith(this)
}

val localProperties = Properties().apply {
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        load(localPropertiesFile.inputStream())
    }
}

val gitVersionCode: Int by lazy {
    providers.exec {
        commandLine("git", "rev-list", "--count", "HEAD")
    }.standardOutput.asText.get().trim().toInt()
}

val gitVersionName: String by lazy {
    val desc = providers.exec {
        commandLine("git", "describe", "--tags", "--always")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
    val match =
        Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.]+))?(?:-(\d+)-g[0-9a-f]+)?$""").matchEntire(
            desc
        )
    if (match != null) {
        val (major, minor, patch, pre, distance) = match.destructured
        when {
            distance.isEmpty() && pre.isEmpty() -> "$major.$minor.$patch"
            distance.isEmpty() -> "$major.$minor.$patch-$pre"
            pre.isEmpty() -> "$major.$minor.${patch.toInt() + 1}-alpha.$distance"
            // 预发布 tag 之后不能进 patch，否则比随后的正式版还大
            else -> "$major.$minor.$patch-$pre.alpha.$distance"
        }
    } else {
        desc.removePrefix("v").ifEmpty { "0.0.0-dev" }
    }
}

// 本机默认只编 arm64、关 LTO；CI=true 保持双 ABI + LTO
// -Pmaa.abi=all|arm64-v8a|x86_64 或 local.properties 覆盖
val ci = System.getenv("CI")?.equals("true", ignoreCase = true) == true
val abiRaw = (findProperty("maa.abi") as String?)?.trim().orEmpty()
    .ifEmpty { localProperties.getProperty("maa.abi", "").trim() }
    .ifEmpty { if (ci) "all" else "arm64-v8a" }
val nativeAbis: List<String> = if (abiRaw.equals("all", ignoreCase = true)) {
    listOf("arm64-v8a", "x86_64")
} else {
    abiRaw.split(',', ' ').map(String::trim).filter(String::isNotEmpty)
}
val nativeLto = when (
    (findProperty("maa.nativeLto") as String?)?.trim()
        ?: localProperties.getProperty("maa.nativeLto", "")
) {
    "true" -> true
    "false" -> false
    else -> ci
}
println("[ABI] ${nativeAbis.joinToString()}")
println("[native] LTO=$nativeLto")
println("[Java Version] ${System.getProperty("java.version")}")

android {
    namespace = "com.aliothmoon.maameow"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }


    defaultConfig {
        applicationId = "com.aliothmoon.maameow"
        minSdk = 28
        targetSdk = 36
        versionCode = gitVersionCode
        versionName = gitVersionName
        println("Build version: versionCode=$versionCode, versionName=$versionName")
        ndkVersion = "29.0.14206865"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // setup_maa_core.py deploy 时写入 .maaversion；缺失时为空串，运行时检查宽松放行
        val maaCoreVersion = rootProject.file(".maaversion")
            .takeIf { it.isFile }?.readText()?.trim().orEmpty()
        buildConfigField("String", "MAA_CORE_VERSION", "\"$maaCoreVersion\"")

        // 留空则遥测整体不初始化，fork 与本地构建不会往官方项目上报
        val sentryDsn = System.getenv("SENTRY_DSN")?.trim().orEmpty()
            .ifEmpty { localProperties.getProperty("sentry.dsn", "").trim() }
        buildConfigField("String", "SENTRY_DSN", "\"$sentryDsn\"")

        ndk {
            abiFilters.addAll(nativeAbis)
        }
        @Suppress("UnstableApiUsage")
        externalNativeBuild {
            cmake {
                arguments(
                    "-DANDROID_STL=c++_shared",
                    "-DMAA_NATIVE_LTO=${if (nativeLto) "ON" else "OFF"}",
                )
            }
        }
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH")
                ?: localProperties.getProperty("KEYSTORE_PATH", "")
            if (keystorePath.isNotEmpty()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                    ?: localProperties.getProperty("KEYSTORE_PASSWORD", "")
                keyAlias = System.getenv("KEY_ALIAS")
                    ?: localProperties.getProperty("KEY_ALIAS", "")
                keyPassword = System.getenv("KEY_PASSWORD")
                    ?: localProperties.getProperty("KEY_PASSWORD", "")
            }
        }
    }

    buildTypes {
        val minifyProguardFiles = listOf(
            getDefaultProguardFile("proguard-android-optimize.txt").absolutePath,
            "proguard-rules.pro",
        )
        // local.properties: maa.debugR8=true 时 debug 也走 R8
        val debugR8 = localProperties.getProperty("maa.debugR8", "false").toBoolean()
        getByName("debug") {
            applicationIdSuffix = ".dev"
            isMinifyEnabled = debugR8
            isShrinkResources = debugR8
            if (debugR8) {
                proguardFiles(*minifyProguardFiles.toTypedArray())
                println("[R8] debug minify+shrink enabled (maa.debugR8=true)")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(*minifyProguardFiles.toTypedArray())
            val keystorePath = System.getenv("KEYSTORE_PATH")
                ?: localProperties.getProperty("KEYSTORE_PATH", "")
            if (keystorePath.isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
                println("[Signing] Using release keystore: $keystorePath")
            } else {
                println("[Signing] No release keystore configured, release build will not be signed")
            }
        }
    }


    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        aidl = true
        compose = true
        prefab = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/native/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            pickFirsts += setOf(
                "META-INF/LICENSE.md",
                "META-INF/NOTICE.md"
            )
        }
    }

    androidResources {
        @Suppress("UnstableApiUsage")
        localeFilters += listOf("zh", "en", "ko")
        noCompress += listOf("pak")
    }

    // 应用内切换语言，AAB 不能按语言拆包
    bundle {
        language {
            enableSplit = false
        }
    }

    testOptions {
        unitTests.all {
            it.maxHeapSize = "1536m"
            // 每个 fork 都要付一次 MockK agent 冷启动（约 5-10 秒），开多了反而慢
            it.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 4).coerceIn(1, 4)
            // MockK 运行时 attach ByteBuddy agent 在 Windows 上要 10 秒以上，启动时直接挂上
            // 测试类路径上的那份被 AGP 转换过、丢了 manifest，挂不上，单独取原始 jar
            // 只捕获局部的 FileCollection，捕获脚本对象存不进配置缓存
            val agent: FileCollection = mockkAgent
            it.jvmArgumentProviders.add(CommandLineArgumentProvider {
                listOf("-javaagent:${agent.singleFile.absolutePath}")
            })
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly(project(":hidden-api"))
    implementation(project(":annotation-api"))
    implementation(project(":pack-format"))
    ksp(project(":ksp-processor"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.exifinterface)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.core)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.window)

    // Koin
    implementation(libs.koin.android)
    implementation(libs.koin.androidx.compose)

    // Third-party
    implementation(libs.fastjson2)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.libsu)
    implementation(libs.device.compat)
    implementation(libs.xx.permissions)
    implementation(libs.floatingx)
    implementation(libs.sonner)
    implementation(libs.timber)
    implementation(libs.okhttp)
    implementation(libs.angus.mail)
    implementation(libs.angus.activation)
    implementation(libs.jakarta.activation.api)
    implementation(libs.sentry.android.core)
    // shadowhook 仅 arm/arm64 运行时需要且缺 x86_64 Prefab，改走 runtimeOnly 避免阻塞 x86_64 CMake
    implementation(libs.bytehook) {
        exclude(group = "com.bytedance.android", module = "shadowhook")
    }
    runtimeOnly(libs.shadowhook)
    implementation(libs.reorderable)
    implementation(libs.compose.markdown)

    // sora-editor：JSON 语法高亮编辑器（TextMate + darcula 主题）
    implementation(platform(libs.bom))
    implementation(libs.editor)
    implementation(libs.editor.language.textmate)

    // Kotlin Serialization
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.xzakota.focus.api)

    mockkAgent(libs.bytebuddy.agent)

    // 提权进程代码的单测要 mock 隐藏接口
    testImplementation(project(":hidden-api"))
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.koin.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}

abstract class GenerateAchievementStringResTask : DefaultTask() {

    @get:InputFile
    abstract val stringsFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private val nameRe = Regex("^achievement_([A-Za-z0-9]+)_(title|desc|condition)$")

    @TaskAction
    fun generate() {
        val doc = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = false }
            .newDocumentBuilder()
            .parse(stringsFile.get().asFile)
        val nodes = doc.getElementsByTagName("string")

        val byField = linkedMapOf(
            "title" to sortedMapOf<String, String>(),
            "desc" to sortedMapOf(),
            "condition" to sortedMapOf(),
        )
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val m = nameRe.matchEntire(el.getAttribute("name")) ?: continue
            byField.getValue(m.groupValues[2])[m.groupValues[1]] = m.value
        }

        val code = buildString {
            appendLine("// AUTO-GENERATED by generate*AchievementStringRes. DO NOT EDIT.")
            appendLine("package com.aliothmoon.maameow.data.achievement")
            appendLine()
            appendLine("import com.aliothmoon.maameow.R")
            appendLine()
            appendLine("internal fun achievementStringResId(id: String, field: AchievementField): Int = when (field.key) {")
            for ((field, entries) in byField) {
                appendLine("    \"$field\" -> when (id) {")
                for ((id, resName) in entries) {
                    appendLine("        \"$id\" -> R.string.$resName")
                }
                appendLine("        else -> 0")
                appendLine("    }")
            }
            appendLine("    else -> 0")
            appendLine("}")
        }

        val pkgDir = outputDir.get().asFile.resolve("com/aliothmoon/maameow/data/achievement")
        pkgDir.mkdirs()
        pkgDir.resolve("AchievementStringResGenerated.kt").writeText(code)
        logger.lifecycle("Generated achievementStringResId: ${byField.values.sumOf { it.size }} entries")
    }
}

abstract class VerifyDualAbiNativeLibCountTask : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mergedNativeLibsDir: DirectoryProperty

    @get:OutputFile
    abstract val markerFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val libRoot = mergedNativeLibsDir.get().asFile.resolve("lib")
        val arm64 = libRoot.resolve("arm64-v8a").listFiles { f -> f.isFile && f.extension == "so" }
            ?.map { it.name }?.sorted().orEmpty()
        val x8664 = libRoot.resolve("x86_64").listFiles { f -> f.isFile && f.extension == "so" }
            ?.map { it.name }?.sorted().orEmpty()

        if (arm64.isEmpty() || x8664.isEmpty()) {
            throw GradleException(
                "双 ABI 原生库目录异常：arm64-v8a=${arm64.size}, x86_64=${x8664.size} ($libRoot)"
            )
        }
        if (x8664.size < arm64.size) {
            val onlyArm64 = arm64 - x8664.toSet()
            val onlyX64 = x8664 - arm64.toSet()
            throw GradleException(
                "x86_64 .so 数量 (${x8664.size}) 少于 arm64-v8a (${arm64.size})，" +
                    "MuMu 等模拟器会把双 ABI 包错选为 arm64-v8a；" +
                    "请更新 app/src/main/native/CMakeLists.txt 中的 abi_pad 占位库 " +
                    "(only arm64=$onlyArm64, only x86_64=$onlyX64)"
            )
        }
        if (x8664.size > arm64.size) {
            logger.warn(
                "[ABI] x86_64 .so 数量 (${x8664.size}) 多于 arm64-v8a (${arm64.size})，可清理多余 abi_pad 占位库"
            )
        }
        markerFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText("arm64-v8a=${arm64.size}\nx86_64=${x8664.size}\n")
        }
    }
}

androidComponents {
    // IDE 运行会注入 android.injected.build.abi，AGP 只编单个 ABI 的 CMake，但 mergeNativeLibs 仍含其他 ABI 预编译库
    val injectedAbi = providers.gradleProperty("android.injected.build.abi").orNull?.trim().orEmpty()
    val dualAbi = injectedAbi.isEmpty() && "arm64-v8a" in nativeAbis && "x86_64" in nativeAbis
    onVariants { variant ->
        val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val genTask = tasks.register(
            "generate${variantName}AchievementStringRes",
            GenerateAchievementStringResTask::class.java,
        ) {
            description =
                "Generate achievement string-resource lookup (avoids Resources.getIdentifier)"
            group = "build"
            stringsFile.set(layout.projectDirectory.file("src/main/res/values/strings.xml"))
        }
        variant.sources.kotlin?.addGeneratedSourceDirectory(genTask) { it.outputDir }

        if (dualAbi) {
            val mergeTaskName = "merge${variantName}NativeLibs"
            val verifyAbiTask = tasks.register(
                "verify${variantName}DualAbiNativeLibCount",
                VerifyDualAbiNativeLibCountTask::class.java,
            ) {
                description = "Ensure x86_64 has at least as many .so files as arm64-v8a"
                group = "verification"
                dependsOn(mergeTaskName)
                mergedNativeLibsDir.set(
                    layout.buildDirectory.dir(
                        "intermediates/merged_native_libs/${variant.name}/$mergeTaskName/out"
                    )
                )
                markerFile.set(
                    layout.buildDirectory.file("intermediates/abi_lib_count/${variant.name}/verified.txt")
                )
            }
            tasks.matching { it.name == mergeTaskName }.configureEach {
                finalizedBy(verifyAbiTask)
            }
            tasks.matching { it.name == "package${variantName}" }.configureEach {
                dependsOn(verifyAbiTask)
            }
        }
    }
}
