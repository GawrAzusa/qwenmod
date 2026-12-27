import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("rikkahub.android.library")
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "me.rerere.common"
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
        compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
    }
}

// NetworkModuleLoggingRuleTest 扫描这些模块的源码，声明为输入才会在它们变化时重跑
tasks.withType<Test>().configureEach {
    listOf("ai", "search", "speech", "mediagen").forEach { module ->
        inputs.dir(rootProject.file("$module/src/main"))
            .withPropertyName("networkModuleSources-$module")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

dependencies {
    // okhttp
    api(libs.okhttp)
    api(libs.okhttp.sse)
    api(libs.okhttp.logging)

    // kotlinx
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.datetime)

    // apache commons
    api(libs.commons.text)

    // floating
    // https://github.com/Petterpx/FloatingX
    api(libs.floatingx.app)
    api(libs.floatingx.compose)
    api(libs.floatingx.system)

    implementation(libs.androidx.core.ktx)

    // quickjs
    api(libs.quickjs)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
