import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// Build-time customization values that must NOT ship in the public
// open-source mirror. `provider-customization.properties` is tracked in the PRIVATE
// MinisApp repo (with real values) and listed under `private:` in
// PUBLISH_MANIFEST.yml so it is never synced; the public repo ships only
// `provider-customization.properties.example` (empty values). A build without a
// configured value compiles fine but fails at runtime the first time the
// value is required (see ClaudeOAuthManager). See docs/PUBLISH_POLICY.md.
val appCustomization = Properties().apply {
    val f = rootProject.file("app/provider-customization.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun customizationValue(key: String): String =
    (appCustomization.getProperty(key) ?: "").replace("\"", "\\\"")

// Workaround for https://pub.dev/packages/unifiedpush#the-build-fails-because-of-duplicate-classes
// Matrix SDK pulls in both `tink` (pure JVM) and `tink-android`; they share class names.
val tinkForce = "com.google.crypto.tink:tink-android:1.23.0"
configurations.all {
    resolutionStrategy {
        force(tinkForce)
        dependencySubstitution {
            substitute(module("com.google.crypto.tink:tink")).using(module(tinkForce))
        }
    }
}

android {
    namespace = "com.jarvis.app"
    // [T-android-dynamic-island] Bumped 35→36 so the Android 16 (Baklava)
    // Live Updates APIs — Notification.ProgressStyle, FLAG_PROMOTED_ONGOING,
    // NotificationManager.canPostPromotedNotifications(), setShortCriticalText —
    // are available to compile against. targetSdk stays 35 to avoid pulling in
    // Android 16 behavior changes; the Live Updates path is runtime-gated on
    // Build.VERSION.SDK_INT >= 36 (see DynamicIslandSupport / AgentForegroundService).
    compileSdk = 37

    // Pin the NDK explicitly. BUILDING.md documents r28+ as the supported
    // toolchain; AGP 8.7.3's built-in default is 27.0.12077973, so without this
    // the native libs build against r27 regardless of ANDROID_NDK_HOME or
    // ndk.dir. Must match an installed ndk;<version> package in the SDK.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.jarvis.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.0.6"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // System prompt prefix required by Anthropic for Claude Code OAuth
        // credentials. Empty in the public mirror (see provider-customization.properties).
        buildConfigField(
            "String",
            "ANTHROPIC_OAUTH_IDENTIFIER_PROMPT",
            "\"${customizationValue("ANTHROPIC_OAUTH_IDENTIFIER_PROMPT")}\""
        )

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        // 官网（full）构建不带这个标记；play flavor 覆盖成 true。
        // 所有 Play 政策不允许的能力都在代码里读它来关入口，
        // full 的运行时行为一行都没变。
        buildConfigField("boolean", "PLAY_BUILD", "false")

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // [T-play-store] 两个渠道包共用全部代码，只有 manifest 和几处入口开关不同。
    //   full = 官网 APK / Gitee / GitHub Release，行为与加 flavor 之前完全一致
    //   play = Google Play，剥掉 Play 政策禁止的能力（见 src/play/AndroidManifest.xml）
    signingConfigs {
        create("release") {
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) {
                val props = Properties().apply { propsFile.inputStream().use { load(it) } }
                storeFile = file(props.getProperty("storeFile") ?: "release.keystore")
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    flavorDimensions += "store"
    productFlavors {
        create("full") {
            dimension = "store"
            buildConfigField("boolean", "PLAY_BUILD", "false")
            // [T-play-store] 官网包也换正式钥了（2026-12-17）。老用户升级要卸载重装一次。
            signingConfig = if (signingConfigs.getByName("release").storeFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        create("play") {
            dimension = "store"
            // Play 2026-08-31 起新应用硬性要求 API 36；官网包先留在 35。
            targetSdk = 36
            buildConfigField("boolean", "PLAY_BUILD", "true")
            signingConfig = if (signingConfigs.getByName("release").storeFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // [T-play-store] 签名按 flavor 分：full = debug（实例官网历史），play = 正式钥。
            // 见 productFlavors 里的 signingConfig。
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        // [T-im-merge] flutter_local_notifications 22.x 的 AAR 元数据声明
        // coreLibraryDesugaring=true，所以 add-to-app 宿主必须显式开启，
        // 否则 :app:checkDebugAarMetadata 直接失败：
        //   "Dependency ':flutter_local_notifications' requires core library
        //    desugaring to be enabled for :app."
        // 独立 Flutter App 由 Flutter 模板自动配好；原生宿主（本工程）要自己加。
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("tar.gz", "proot-aarch64")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // [T-android-downgrade-compat] MigrationTestHelper loads the exported
    // schema JSON from the TEST APK's assets, not from the project directory —
    // without this it fails with "Cannot find the schema file in the assets
    // folder" no matter that the files exist on disk.
    sourceSets {
        getByName("androidTest") {
            assets.srcDirs("$projectDir/schemas")
        }
    }

    lint {
        // AGP 8.x ships a NonNullableMutableLiveData detector that throws
        // IncompatibleClassChangeError on Kotlin source during
        // lintVitalAnalyzeRelease, regardless of whether the project uses
        // LiveData (this project does not). The crash happens in the
        // detector's dispatch phase — before the configured `disable` list
        // is consulted — so disabling the rule alone is not enough.
        // checkReleaseBuilds=false skips lintVitalAnalyzeRelease entirely;
        // debug-build lint coverage is unaffected. Re-enable once AGP ships
        // a fixed detector (tracked at issuetracker.google.com/388538014).
        checkReleaseBuilds = false
        disable += "NonNullableMutableLiveData"
    }
}

// [T-android-downgrade-compat] Room needs an explicit output directory once
// `exportSchema = true`. The generated JSON is COMMITTED: it is what
// MigrationTestHelper replays to prove every upgrade — and every no-op
// downgrade — still produces the schema the entities expect. Without it the
// migration chain has no automated check and only a real device install can
// catch a break.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// [T-group-chat] The Flutter module's :integration_test drags in the ancient
// androidx.test stack (espresso-core 3.3.0 → androidx.test:runner STRICTLY
// 1.3.0), and Gradle's consistent-versions resolution then pins that strict
// constraint onto our androidTest classpath too — making any modern runner
// unresolvable (and the androidTest sourceset uncompilable, which is why the
// declared runner 1.6.2 never actually built). Lift the whole stack onto one
// consistent 1.6.x line instead of downgrading: the integration_test requests
// are open ranges (espresso 3.3+, rules 1.2+), espresso 3.6.1 declares the
// same runner/monitor line we force, and room-testing 2.7.1 matches room
// 2.7.1. Forcing espresso-core FIRST is what retires the stale strictly-1.3.0
// constraint — forcing the runner alone would still collide with it.
configurations.all {
    resolutionStrategy {
        force("androidx.test.espresso:espresso-core:3.6.1")
        force("androidx.test:runner:1.6.1")
        force("androidx.test:rules:1.6.1")
        force("androidx.test:monitor:1.7.1")
    }
}

// [T-group-chat] Bringing androidTest into compilable shape so the Room
// migration tests (AppDatabaseMigrationTest) can run. The sandbox test excluded
// here predates the multi-shell redesign of ExecutionCoordinator (per-session
// shells in a ConcurrentHashMap; no single "mounted" session exists any more)
// and has not compiled since the initial import — androidTest was never built
// before. Excluded at the compile task rather than rewritten: its single-mount
// assertions test an architecture that no longer exists; the replacement design
// needs its own tests written against the current API.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if (name.endsWith("AndroidTestKotlin")) {
        exclude("**/sandbox/ExecutionCoordinatorInstrumentedTest.kt")
    }
}

// [T-bash-on-demand] Keep the shared bashism rule table / test vectors as a
// SINGLE source of truth (src/shared/bashism) — copy into assets at build
// time instead of committing duplicate JSON. iOS references the same files as
// bundle resources. Runs before every asset merge so debug/release stay fresh.
val copyBashismRules by tasks.registering(Copy::class) {
    from(rootProject.file("../shared/bashism")) {
        include("bashism_rules.json", "bashism_test_vectors.json")
    }
    into(layout.projectDirectory.dir("src/main/assets/bashism"))
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }
    .configureEach { dependsOn(copyBashismRules) }
tasks.named("preBuild") { dependsOn(copyBashismRules) }

// [T-android-debugserver-skill] Stage the debug-server skill + an Android
// reference client into the DEBUG-ONLY asset source set, so the debug server
// can serve them over GET /skill (mirrors the iOS "Generate Debug Skill" build
// phase). Single source of truth stays .claude/skills/debug-server/.
//
// Wired to DEBUG asset merges only: src/debug/assets never reaches a release
// APK, so the tooling docs can't ship to users. `assets` is also declared as an
// output so Gradle re-runs this when the skill changes but skips it otherwise.
val stageDebugSkillAssets by tasks.registering(Exec::class) {
    val script = rootProject.file("../../scripts/gen_debug_skill_android.sh")
    val skillDir = rootProject.file("../../.claude/skills/debug-server")
    onlyIf { script.exists() }
    // Declare the inputs only when they exist. `.optional()` covers an unset
    // property, not a path that is absent: Gradle validates inputs before it
    // consults onlyIf, so a missing skill dir fails the build outright. The
    // public mirror has neither the script nor .claude/skills, and must still
    // build.
    if (skillDir.isDirectory) inputs.dir(skillDir)
    if (script.isFile) inputs.file(script)
    outputs.dir(layout.projectDirectory.dir("src/debug/assets/debug-skill"))
    commandLine("bash", script.absolutePath)
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") && it.name.contains("Debug") }
    .configureEach { dependsOn(stageDebugSkillAssets) }

dependencies {
    // [T-im-merge] IM（bitjarvis Flutter module，add-to-app）。
    // :flutter 由 settings.gradle.kts 通过 include_flutter.groovy 引入
    // （im/ 下的 Flutter module），提供 Flutter 引擎 AAR 与
    // GeneratedPluginRegistrant；各 Flutter 插件工程由
    // module_plugin_loader 在 settings 阶段引入并自动接线。
    implementation(project(":flutter"))

    // [T-im-merge] Core library desugaring，配套 compileOptions 里的
    // coreLibraryDesugaringEnabled（原因见那里）：flutter_local_notifications
    // 22.x 的 AAR 元数据要求宿主开启。2.1.4 是 AGP 8.11.1 时代的当前版本。
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    // [T-play-in-app-updates] Play 渠道的更新通道。Play 包不能自装 APK
    // （REQUEST_INSTALL_PACKAGES 已摘、UpdateReadyActivity 已移除），只能走
    // 商店自己的 In-App Updates：Play 负责下载、校验、安装，政策明确允许。
    // 只挂 play flavor —— 官网包走 UpdateChecker 的三源 APK 自更新，不引
    // PlayCore，不背这套 GMS 依赖。
    "playImplementation"("com.google.android.play:app-update:2.1.0")

    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2025.09.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // [T-android-tablet-split] Adaptive list-detail layout for tablets/large
    // windows. Version pinned explicitly rather than left to the BOM: the
    // 2025.09.00 BOM does not manage the material3.adaptive group at all, so
    // an unversioned coordinate fails to resolve.
    //
    // 1.2.0, not the newer 1.3.0: 1.3.0 hard-requires compileSdk 37 AND
    // Android Gradle Plugin 9.1.0, and this module is on compileSdk 36 /
    // AGP 8.7.3 — it fails at configuration time, not with a warning. Moving
    // either is a separate, much larger change. 1.2.0 is stable and carries
    // NavigableListDetailPaneScaffold, which is all this needs.
    //
    // The adaptive-navigation3 artifact is NOT used — still alpha, and would
    // require migrating off classic Navigation Compose.
    implementation("androidx.compose.material3:material3-window-size-class")
    implementation("androidx.compose.material3.adaptive:adaptive:1.2.0")
    implementation("androidx.compose.material3.adaptive:adaptive-layout:1.2.0")
    implementation("androidx.compose.material3.adaptive:adaptive-navigation:1.2.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Core
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    // ProcessLifecycleOwner — used by XAIOAuthManager to detect Custom
    // Tab dismissal (T-xai-oauth-stop-resume port iOS d1dbdd5d).
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // Room
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    ksp("androidx.room:room-compiler:2.7.1")

    // DataStore
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Security (EncryptedSharedPreferences)
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // OkHttp
    // [T-android-vad] Silero v5 VAD (ONNX Runtime + WebRTC APM). The Android
    // build of the exact library iOS uses via SPM, from the same author, so
    // both platforms share one model and one set of thresholds. Carries
    // native .so payloads for ONNX Runtime and the APM — see the abiFilters
    // note in `ndk`; we ship arm64-v8a only.
    implementation("com.github.helloooideeeeea:RealTimeCutVADLibraryForAndroid:1.0.5@aar")

    // rclone, via its official gomobile binding, for backup destinations
    // (SMB / WebDAV / SFTP / S3 / FTP). Build it with
    // `deps/build_rclone_android.sh` — the .aar is a build artifact under
    // app/libs/, not a checked-in binary. Backends are decided by
    // deps/rclone-mobile/backends/backends.go, shared with the iOS build.
    implementation(files("libs/rclone.aar"))

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")

    // Kotlinx Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Coil (image loading)
    implementation("io.coil-kt:coil-compose:2.7.0")

    // Markdown rendering (mikepenz multiplatform-markdown-renderer)
    implementation("com.mikepenz:multiplatform-markdown-renderer-android:0.33.0")
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3-android:0.33.0")

    // Chrome Custom Tabs (in-app browser for OAuth)
    implementation("androidx.browser:browser:1.8.0")

    // T-pwa-1: WebViewAssetLoader serves pinned PWA HTML under
    // https://appassets.androidplatform.net/ inside PwaActivity, so
    // sibling CSS/JS resolve against the file's parent dir without
    // granting WebView raw file:// access.
    implementation("androidx.webkit:webkit:1.12.1")

    // Drag-to-reorder for LazyColumn
    implementation("sh.calvin.reorderable:reorderable:2.4.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Wi-Fi-only background update checks and APK downloads.
    implementation("androidx.work:work-runtime-ktx:2.10.3")

    // T283: ACRA — local crash report capture. acra-core only (no http
    // sender, no network permission). CrashFileSender writes reports to
    // filesDir/logs/ where LogManagementScreen surfaces them.
    implementation("ch.acra:acra-core:5.12.0")

    // T322: Shizuku SDK — offloads privileged Android system APIs (PackageManager,
    // PermissionManager, ActivityManager, AppOps, IInputManager, …) through a
    // user-installed Shizuku app running as adb shell (uid=2000) or root. The CLI
    // surface `android-shizuku-cli` is a NativeOffloadHandler that forwards argv into
    // these hidden APIs via Shizuku's binder. `api` provides the manager binder
    // proxy + permission flow, `provider` registers the in-process content
    // provider that hosts the user-app side of the binder.
    //
    // [T-android-privileged-backend] AXManager (Axeron) needs NO extra
    // dependency: its server is a drop-in Shizuku-protocol implementation that
    // `sendBinder`s into the standard `<applicationId>.shizuku` ShizukuProvider
    // (verified against the installed APK). AxeronBackend therefore rides the
    // same `rikka.shizuku.Shizuku` client + provider declared above. The
    // earlier Axeron-API SDK route was dropped — it duplicated the
    // `moe.shizuku.*` classes (AGP checkDuplicateClasses failure) and pulled an
    // incompatible androidx.core / minSdk for zero added capability.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // Testing — JVM unit tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20231013")

    // Testing — Instrumented (on-device) tests
    // [T-android-downgrade-compat] MigrationTestHelper replays the committed
    // schema json to prove every migration — upgrade AND the no-op downgrade —
    // still lands on the schema the entities expect.
    androidTestImplementation("androidx.room:room-testing:2.7.1")
    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("junit:junit:4.13.2")
}
