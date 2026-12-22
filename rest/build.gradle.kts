import com.android.build.api.dsl.LibraryExtension

plugins {
    id("mkdocseditor.android.library")
    id("mkdocseditor.android.hilt")
    id("com.google.devtools.ksp")
}

extensions.configure<LibraryExtension> {
    namespace = "de.markusressel.mkdocsrestclient"

    // FakeSyncServer, for the tests of this module and of the app
    testFixtures {
        enable = true
    }

    // Fuel's Android environment asks for the main looper; the tests only use blocking requests
    testOptions.unitTests.isReturnDefaultValues = true
}

dependencies {
    // moshi
    implementation(libs.moshi)
    ksp(libs.moshi.kotlin.codegen)
    implementation(libs.moshi.adapters)

    //for JVM
    api(libs.fuel)
    //for Kotlin Coroutines
    implementation(libs.kotlinx.coroutines.core)
    api(libs.fuel.coroutines)
    //for moshi support
    implementation(libs.fuel.moshi)
    //for Android
    implementation(libs.fuel.android)

    // okhttp (for websockets)
    implementation(libs.okhttp)

    api(libs.markusressel.commons.core)
    api(libs.markusressel.commons.logging)
    api(libs.markusressel.commons.android.core)
    api(libs.markusressel.commons.android.material)

    api(libs.automerge)

    // the web client compares texts with the same library
    implementation(libs.diff.match.patch)

    testFixturesImplementation(libs.moshi)

    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // checks that every server event can be read
    testImplementation(libs.kotlin.reflect)

//    testimplementation("junit:junit:4.12")
//    androidTestImplementation("androidx.test:runner:1.1.1-alpha01")
//    androidTestImplementation("androidx.test.espresso:espresso-core:3.1.1-alpha01")
}

// optional live checks: against automerge-go (see tools/automerge-go-fixtures)
// and against a running backend (see LiveBackendSyncTest)
tasks.withType<Test>().configureEach {
    listOf("automerge.interop.out", "automerge.interop.go", "mkdocs.backend.url", "mkdocs.backend.users").forEach { name ->
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
}
