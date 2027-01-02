import com.android.build.api.variant.FilterConfiguration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.compiler)
}

val localProperties =
    Properties().also { props ->
        rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use(props::load)
    }

val mapsApiKey: String = localProperties.getProperty("MAPS_API_KEY") ?: System.getenv("MAPS_API_KEY") ?: ""

kotlin {
    targets.all {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                    if (name.contains("Test")) {
                        freeCompilerArgs.add("-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi")
                    }
                }
            }
        }
    }
    androidTarget {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    sourceSets {
        androidMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.security.crypto)
            implementation(libs.androidx.core.splashscreen)
            implementation(libs.sqldelight.android)
        }
        androidUnitTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.robolectric)
            implementation(libs.androidx.test.core)
            implementation(libs.mockk)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.libsodium.kmp.jvm)
            implementation(libs.moko.resources)
            implementation(libs.compose.ui.test.junit4)
            implementation("app.cash.turbine:turbine:1.1.0")
        }
    }
}

android {
    namespace = "net.af0.where"
    compileSdk = 36

    defaultConfig {
        applicationId = "net.af0.where"
        minSdk = 26
        targetSdk = 36
        versionCode = 167
        versionName = "2027.01.01.2"

        // JNA (a transitive dep of the libsodium bindings) ships dispatch stubs for
        // legacy ABIs no Android device has used in years (armeabi, mips, mips64),
        // without the actual libsodium.so to match. Restrict to real ABIs.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        }
    }

    splits {
        abi {
            // AGP's bundle (AAB) task can't cope with ABI-split resources present in the same
            // module — it throws "Sequence contains more than one matching element" trying to
            // pick a single linked-resources file. Bundling doesn't need per-ABI split APKs
            // anyway (Play Store's dynamic delivery handles that from the AAB), so only turn
            // splits on when we're not building a bundle.
            val isBuildingBundle = gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }
            isEnable = !isBuildingBundle
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    dependenciesInfo {
        // AGP's "Dependency metadata" signing block breaks F-Droid's Reproducible Builds
        // verification, which requires the signature block to contain nothing but the
        // actual signature.
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "4g"
            it.jvmArgs("-XX:+UseG1GC", "-XX:MaxMetaspaceSize=512m")
        }
    }

    val ksFile = System.getenv("KEYSTORE_FILE") ?: System.getProperty("KEYSTORE_FILE")
    val ksPassword = System.getenv("KEYSTORE_PASSWORD") ?: System.getProperty("KEYSTORE_PASSWORD")
    val kPassword = System.getenv("KEY_PASSWORD") ?: System.getProperty("KEY_PASSWORD")
    val hasSigningSecrets = ksFile != null && ksPassword != null && kPassword != null

    if (hasSigningSecrets) {
        signingConfigs {
            create("release") {
                storeFile = file(ksFile!!)
                storePassword = ksPassword
                keyAlias = "where"
                keyPassword = kPassword
            }
        }
    }

    // "edition" has a single flavor. It once split `standard` from an unshipped `full` flavor with
    // Activity Recognition; it stays so variant, task and output names (standardGms,
    // standardFdroid) don't change under F-Droid's build recipe, fastlane and CI.
    flavorDimensions += listOf("edition", "store")

    productFlavors {
        create("standard") {
            dimension = "edition"
        }
        create("gms") {
            dimension = "store"
            manifestPlaceholders["MAPS_API_KEY"] = mapsApiKey
        }
        create("fdroid") {
            dimension = "store"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasSigningSecrets) {
                signingConfig = signingConfigs.getByName("release")
            }
            buildConfigField("String", "SERVER_HTTP_URL", "\"https://where-api.af0.net\"")
        }
        debug {
            // Optional: install side by side with a differently-signed copy (e.g. F-Droid).
            localProperties.getProperty("DEBUG_APPLICATION_ID_SUFFIX")?.let { applicationIdSuffix = it }
            buildConfigField(
                "String",
                "SERVER_HTTP_URL",
                "\"${localProperties.getProperty("SERVER_HTTP_URL") ?: "http://10.0.2.2:8080"}\"",
            )
        }
    }
}

// Fail fast if a gms-flavor build/install actually runs without a Maps API key. Google Maps
// silently renders a blank map with no tiles and no obvious error when the key is missing or
// empty, which is easy to mistake for an app bug rather than a missing local.properties entry.
//
// Checked once the task graph is ready (before any task executes), not via doFirst on the
// matched tasks themselves: `assemble`/`bundle`/`install` are aggregate tasks that run last,
// after everything they depend on, so a doFirst there would only fail once the entire app had
// already been compiled — the opposite of fail-fast. whenReady fires immediately, before any
// compilation starts, and still only when a gms-flavor build/install is actually requested.
//
// Matched against exact umbrella task names only (e.g. `assembleStandardGmsRelease`), not a bare
// substring match: AGP names plenty of internal, non-app-producing tasks with the same
// "assemble"/"bundle" + "Gms" substrings — e.g. `bundleStandardGmsDebugClassesToRuntimeJar` and
// `assembleStandardGmsDebugUnitTest`, both pulled into the graph by an ordinary unit test run
// (unitTests.isIncludeAndroidResources = true). A substring match trips on those too, breaking
// `./gradlew :android:testStandardGmsDebugUnitTest` even though no app is actually being packaged.
val realAppOutputTask = Regex("(assemble|bundle|install)StandardGms(Debug|Release)?")
gradle.taskGraph.whenReady {
    if (mapsApiKey.isBlank() &&
        allTasks.any { task -> realAppOutputTask.matches(task.name) }
    ) {
        throw GradleException(
            "MAPS_API_KEY is not set, but the 'gms' flavor requires it (Google Maps otherwise " +
                "renders a blank map with no tiles and no obvious error). Add it to " +
                "local.properties: echo \"MAPS_API_KEY=your_key\" >> local.properties",
        )
    }
}

// Google Play services AARs carry the notices of the open source code inside them, but outside
// what gets packaged. Collect them into one asset, which the licenses screen shows (gms only).
@CacheableTask
abstract class PlayServicesLicensesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val aars: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun collect() {
        val notices =
            aars.files.sortedBy { it.name }.mapNotNull { aar ->
                ZipFile(aar).use { zip ->
                    zip.getEntry("third_party_licenses.txt")?.let { entry ->
                        zip.getInputStream(entry).use { it.readBytes().decodeToString().trim() }
                    }
                }
            }.distinct()
        check(notices.isNotEmpty()) { "No third_party_licenses.txt in any Play services AAR" }
        val file = outputDir.file("licenses/play-services.txt").get().asFile
        file.parentFile.mkdirs()
        file.writeText(notices.joinToString("\n\n", postfix = "\n"))
    }
}

androidComponents {
    onVariants(selector().withFlavor("store" to "gms")) { variant ->
        val task =
            tasks.register<PlayServicesLicensesTask>("collect${variant.name.replaceFirstChar(Char::uppercase)}PlayServicesLicenses") {
                aars.from(
                    variant.runtimeConfiguration.incoming
                        .artifactView {
                            attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar")
                            componentFilter { it is ModuleComponentIdentifier && it.group == "com.google.android.gms" }
                        }.files,
                )
            }
        variant.sources.assets?.addGeneratedSourceDirectory(task, PlayServicesLicensesTask::outputDir)
    }

    // F-Droid requires each per-ABI split APK to have a distinct versionCode, ordered
    // armeabi-v7a < arm64-v8a < x86 < x86_64. The universal APK and the AAB (Play Store)
    // output are untouched, since they have no ABI filter.
    val abiVersionCodes =
        mapOf(
            "armeabi-v7a" to 1,
            "arm64-v8a" to 2,
            "x86" to 3,
            "x86_64" to 4,
        )
    onVariants { variant ->
        if (project.findProperty("enableAbiSplits") != "true") return@onVariants
        variant.outputs.forEach { output ->
            val abi = output.filters.find { it.filterType == FilterConfiguration.FilterType.ABI }?.identifier
            val abiCode = abi?.let { abiVersionCodes[it] }
            if (abiCode != null) {
                output.versionCode.set((output.versionCode.orNull ?: 0) * 10 + abiCode)
            }
        }
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.androidx.fragment)
    implementation(libs.accompanist.permissions)
    implementation(libs.zxing.core)
    implementation(libs.zxing.android.embedded)
    implementation(libs.moko.resources.compose)
    implementation(libs.work.runtime.ktx)

    // GMS-only (Play Store flavor)
    "gmsImplementation"(libs.maps.compose)
    "gmsImplementation"(libs.play.services.location)
    "gmsImplementation"(libs.kotlinx.coroutines.play.services)

    // F-Droid only
    "fdroidImplementation"(libs.maplibre)

    debugImplementation(libs.compose.ui.test.manifest)
}

// Tells LicensesTest what each flavor's release build ships, so a new dependency can't go
// unlisted on the licenses screen.
listOf("Gms", "Fdroid").forEach { store ->
    tasks.withType<Test>().matching { it.name.startsWith("testStandard$store") }.configureEach {
        val modules =
            configurations.named("standard${store}ReleaseRuntimeClasspath").flatMap { classpath ->
                classpath.incoming.resolutionResult.rootComponent.map { root ->
                    val seen = mutableSetOf<ResolvedComponentResult>()
                    val queue = ArrayDeque(listOf(root))
                    while (queue.isNotEmpty()) {
                        val component = queue.removeFirst()
                        if (!seen.add(component)) continue
                        component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { queue.add(it.selected) }
                    }
                    seen.mapNotNull { it.id as? ModuleComponentIdentifier }.map { "${it.group}:${it.module}" }.sorted()
                }
            }
        inputs.property("releaseModules", modules)
        jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dwhere.releaseModules=${modules.get().joinToString(",")}") })
    }
}
