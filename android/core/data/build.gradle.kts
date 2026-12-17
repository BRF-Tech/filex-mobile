plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

android {
    namespace = "io.github.mgarmash.filex.data"
    compileSdk = libs.versions.compileSdk.get().toInt()
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = true
        error += "MissingTranslation"
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":core:sync"))
    implementation(project(":core:model"))

    api(libs.room.runtime)
    implementation(libs.room.ktx)
    implementation(libs.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    ksp(libs.room.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp)
    testImplementation(libs.mockwebserver)
}

tasks.withType<Test>().configureEach {
    if (name == "testDebugUnitTest") {
        filter {
            excludeTestsMatching("io.github.mgarmash.filex.data.integration.*")
        }
    }
}

afterEvaluate {
    val debugUnitTest = tasks.getByName<Test>("testDebugUnitTest")
    tasks.register<Test>("integrationTest") {
        description = "Runs sync end-to-end tests against a disposable filex server."
        group = "verification"
        dependsOn("compileDebugUnitTestKotlin")
        testClassesDirs = debugUnitTest.testClassesDirs
        classpath = debugUnitTest.classpath
        filter {
            includeTestsMatching("io.github.mgarmash.filex.data.integration.*")
        }
        shouldRunAfter(debugUnitTest)
    }
}
