import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension

plugins {
    id("mkdocseditor.android.application")
    id("mkdocseditor.android.application.compose")
    id("mkdocseditor.android.compose.voyager")
    id("mkdocseditor.android.application.flavors")
    id("mkdocseditor.android.hilt")
    id("com.mikepenz.aboutlibraries.plugin.android")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Android only installs an update with a higher version code, so CI uses its run number
val appVersionCode = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toInt() ?: 1

/**
 * Sets the version code in the merged manifest. As the versionCode of the build it would also end up in BuildConfig, and
 * then each CI run would compile the whole app again and run R8, instead of taking them from the build cache.
 */
abstract class SetManifestVersionCode : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:Input
    abstract val versionCode: Property<Int>

    @get:OutputFile
    abstract val updatedManifest: RegularFileProperty

    @TaskAction
    fun run() {
        val manifest = mergedManifest.get().asFile.readText()
        val updated = manifest.replace(Regex("""android:versionCode="\d+""""), """android:versionCode="${versionCode.get()}"""")
        check(updated.contains("""android:versionCode="${versionCode.get()}"""")) { "The merged manifest has no version code" }
        updatedManifest.get().asFile.writeText(updated)
    }
}

/**
 * Writes `changelog.json` for the "What's new" list: the commit of this build and the last pull requests merged before
 * it, from the subjects of their squash commits ("Title (#123)"). The web client generates the same file, so keep the
 * format in sync with MkDocsEditor-Web. An asset and not BuildConfig, so a new commit does not compile the app again.
 */
abstract class GenerateChangelog : DefaultTask() {
    /** `git log --first-parent --format=%H%x1f%cs%x1f%s`, empty without git */
    @get:Input
    abstract val gitLog: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun run() {
        val commits = gitLog.get().lines().filter { it.isNotBlank() }.map { it.split('\u001f', limit = 3) }.filter { it.size == 3 }
        val pullRequest = Regex("""^(.*) \(#(\d+)\)$""")
        val changes = commits.mapNotNull { (_, date, subject) ->
            pullRequest.matchEntire(subject)?.let { match ->
                mapOf("number" to match.groupValues[2].toInt(), "title" to match.groupValues[1], "date" to date)
            }
        }.take(50)
        val changelog = mapOf("commit" to commits.firstOrNull()?.first()?.take(7), "changes" to changes)
        outputDirectory.get().file("changelog.json").asFile.writeText(groovy.json.JsonOutput.toJson(changelog))
    }
}

// first-parent: the commits of master, one per merged pull request. A shallow clone without git gives an empty list.
val gitLogOutput = providers.exec {
    commandLine("git", "log", "--first-parent", "-n", "200", "--format=%H%x1f%cs%x1f%s", "HEAD")
    workingDir = rootDir
    isIgnoreExitValue = true
}.standardOutput.asText

extensions.configure<ApplicationExtension> {
    namespace = "de.markusressel.mkdocseditor"

    defaultConfig {
        applicationId = "de.markusressel.mkdocseditor"

        // the real one is set by SetManifestVersionCode, see there
        versionCode = 1
        versionName = "0.1.0"

        // host of the web client whose setup/invite/reset links open in the app (App Links)
        val authLinkHost = providers.gradleProperty("mkdocs.authLinkHost")
            .getOrElse("wiki.markusressel.de")
        manifestPlaceholders["authLinkHost"] = authLinkHost
        // the account screen links there for admin features
        resValue("string", "auth_web_client_url", "https://$authLinkHost/")
    }

    buildFeatures {
        resValues = true
    }

    // Compose UI tests run on the JVM with Robolectric
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    kotlin {
        compilerOptions {
            freeCompilerArgs.addAll(
                "-opt-in=kotlin.RequiresOptIn",
                "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
                "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
                "-opt-in=androidx.compose.animation.ExperimentalAnimationApi"
            )
        }
    }
}

extensions.configure<ApplicationAndroidComponentsExtension> {
    onVariants { variant ->
        val setVersionCode = tasks.register<SetManifestVersionCode>("set${variant.name.replaceFirstChar { it.uppercase() }}VersionCode") {
            versionCode.set(appVersionCode)
        }
        variant.artifacts.use(setVersionCode)
            .wiredWithFiles(SetManifestVersionCode::mergedManifest, SetManifestVersionCode::updatedManifest)
            .toTransform(SingleArtifact.MERGED_MANIFEST)

        val generateChangelog = tasks.register<GenerateChangelog>("generate${variant.name.replaceFirstChar { it.uppercase() }}Changelog") {
            gitLog.set(gitLogOutput)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(generateChangelog, GenerateChangelog::outputDirectory)

        val appExtension = extensions.getByType<ApplicationExtension>()
        val versionName = appExtension.defaultConfig.versionName
        variant.outputs.forEach { output ->
            val outputImpl = output as com.android.build.api.variant.impl.VariantOutputImpl
            outputImpl.outputFileName.set(
                if (variant.buildType == "release") {
                    "MkDocsEditor-release_v${versionName}_$appVersionCode.apk"
                } else {
                    "MkDocsEditor_v${versionName}_($appVersionCode).apk"
                }
            )
        }
    }
}


dependencies {
    implementation(project(":data"))
    implementation(project(":auth"))

    // Kotlin Coroutines
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    // Saved state of the ViewModels
    implementation(libs.kotlinx.serialization.core)

    implementation(libs.kotlin.stdlib.jdk8)

    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.browser)

    // Passkeys and saved passwords through any credential provider (Google, Bitwarden, ...)
    implementation(libs.androidx.credentials)
    implementation(libs.zxing.core)

    // Jetpack Compose
    implementation(libs.android.material)
//    implementation(libs.androidx.compose.material)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.material3.window.size.clazz)

//    implementation("androidx.compose.ui:ui-desktop:1.6.0-alpha07")
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.ui.viewbinding)

    implementation(libs.androidx.window)
    //    androidTestImplementation("androidx.window:window-testing:$windowmanager_version")


    implementation(libs.androidx.activity)
    implementation(libs.androidx.activity.compose)

    implementation(libs.androidx.documentfile)

    compileOnly(libs.javax.annotation)

    // Hilt WorkManager integration
    implementation(libs.hilt.ext.work)

    // the front matter that the preview reads
    implementation(libs.moshi)
    ksp(libs.moshi.kotlin.codegen)

    // Hilt Compose integration
    implementation(libs.androidx.hilt.navigation.compose)

    // SingleLiveEvent similar implementation
    implementation(libs.liveevent)

    // MikePenz stuff
    //the core iconcis library (without any widgets)
    implementation(libs.mikepenz.iconics.core)
    //this adds all ui view widgets (IconicsButton, IconicsImageView, ...)
    implementation(libs.mikepenz.iconics.views)
    implementation(libs.mikepenz.iconics.compose)
    implementation(libs.mikepenz.iconics.typeface.api)

    // fonts
    implementation(libs.mikepenz.iconics.typeface.community.material)
    implementation(libs.mikepenz.iconics.typeface.google.material)
    implementation(libs.mikepenz.iconics.typeface.material)

    // Android KTX
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.collection.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.common.java8)

    implementation(libs.androidx.paging.runtime.ktx)
    // optional - Jetpack Compose integration
    implementation(libs.androidx.paging.compose)

    // WorkManager
    implementation(libs.androidx.work.runtime.ktx)
    // optional - Test helpers
    androidTestImplementation(libs.androidx.work.testing)
    testImplementation(libs.androidx.work.testing)
    // a real database in tests of the staged files
    testImplementation(libs.objectbox.linux)
    // a server that refuses the websocket, for the reconnects of a document
    testImplementation(libs.okhttp.mockwebserver)

    // UnifiedPush, without Firebase: a distributor app like ntfy delivers the messages
    implementation(libs.unifiedpush.connector)

    // Permissions
    implementation(libs.dexter)

    // Dialogs
    implementation(libs.vanpra.compose.material.dialogs)
    implementation(libs.vanpra.compose.material.dialogs.datetime)

    // Code editor
    implementation(libs.markusressel.kodeeditor)

    // Syntax Highlighting, with every language. KodeEditor brings the same version, the app uses it directly too.
    implementation(libs.markusressel.kodehighlighter)

    // Tutorial messages
    //implementation("com.github.markusressel:TutorialTooltip:v2.0.0")

    // AboutLibraries ("About" screen)
    implementation(libs.mikepenz.aboutlibraries.core)
    implementation(libs.mikepenz.aboutlibraries.compose.m3)

    implementation(libs.mikepenz.aboutlibraries)

    // Spanned Text to AnnotatedString
    implementation(libs.aghajari.annotatedtext)

    // Profile pictures
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.okhttp)

    // Color of the profile, the same picker as in KutePreferences
    implementation(libs.godaddy.colorpicker)

    // WebView
    implementation(libs.androidx.webkit)

    implementation(libs.compose.shimmer)

    testImplementation(libs.gson)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(testFixtures(project(":auth")))
    testImplementation(testFixtures(project(":rest")))
    // Compose UI tests on the JVM
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
//    androidTestImplementation("androidx.test:runner:1.5.2")
//    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")

    // Hilt instrumentation tests
//    androidTestImplementation("com.google.dagger:hilt-android-testing:$hiltVersion")
//    kspAndroidTest "com.google.dagger:hilt-compiler:$hiltVersion")
    // Hilt local unit tests
//    testimplementation("com.google.dagger:hilt-android-testing:$hiltVersion")
//    kaptTest "com.google.dagger:hilt-compiler:$hiltVersion")
}
