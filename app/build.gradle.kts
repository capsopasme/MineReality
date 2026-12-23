import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

fun loadProps(name: String): Properties = Properties().apply {
    val f = rootProject.file(name)
    if (f.exists()) FileInputStream(f).use { load(it) }
}

val versionProps = loadProps("version.properties")
val libboxProps = loadProps("libbox.properties")

// 签名：CI 通过环境变量注入；本地可写在 local.properties。
// 都没有时 release 直接构建失败，不悄悄改用 debug 签名：同一台电脑上用 debug 签名的其他应用
// 会因此拿到 signature 级的遥控权限（能关掉 VPN 和断网保护），也无法覆盖安装正式版。
// 本地确实只想试装时显式加 -PallowDebugSigning=true。
val localProps = loadProps("local.properties")
fun signingValue(key: String): String? =
    System.getenv(key)?.takeIf { it.isNotBlank() } ?: localProps.getProperty(key)?.takeIf { it.isNotBlank() }

val keystoreFile = rootProject.file("app/release.keystore")
val hasReleaseSigning = keystoreFile.exists() && signingValue("KEYSTORE_PASSWORD") != null
val allowDebugSigning = providers.gradleProperty("allowDebugSigning").orNull.toBoolean()

if (!hasReleaseSigning && !allowDebugSigning) {
    gradle.taskGraph.whenReady {
        if (allTasks.any { it.project == project && it.name == "packageRelease" }) {
            throw GradleException("没有发布签名（app/release.keystore 与 KEYSTORE_PASSWORD）。只想本地试装请加 -PallowDebugSigning=true")
        }
    }
}

android {
    namespace = "com.capsopasme.minereality"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.capsopasme.minereality"
        minSdk = 33
        targetSdk = 36
        versionCode = versionProps.getProperty("VERSION_CODE").toInt()
        versionName = versionProps.getProperty("VERSION_NAME")
        buildConfigField("String", "SING_BOX_VERSION", "\"${libboxProps.getProperty("SING_BOX_VERSION")}\"")
        ndk { abiFilters += "arm64-v8a" }
        base.archivesName.set("MineReality-$versionName")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = keystoreFile
                storePassword = signingValue("KEYSTORE_PASSWORD")
                keyAlias = signingValue("KEY_ALIAS")
                keyPassword = signingValue("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = when {
                hasReleaseSigning -> signingConfigs.getByName("release")
                allowDebugSigning -> signingConfigs.getByName("debug")
                else -> null // 上面的检查会让打包失败
            }
            vcsInfo.include = false
        }
    }

    // 单元测试与 release 共用一次编译
    testBuildType = "release"

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        jniLibs { useLegacyPackaging = true }
        resources { excludes += setOf("META-INF/*.version", "kotlin/**", "DebugProbesKt.bin") }
    }
}

// 测试把各种设置组合下生成的内核配置写到这里，scripts/check-config.sh 再交给真正的内核校验
tasks.withType<Test>().configureEach {
    val out = layout.buildDirectory.dir("config-samples").get().asFile
    outputs.dir(out)
    systemProperty("configSamplesDir", out.path)
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(files("libs/libbox.aar"))

    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")

    testImplementation("junit:junit:4.13.2")
    // android.jar 里的 org.json 在单元测试中是空壳
    testImplementation("org.json:json:20250517")
}
