import java.io.File
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.google.devtools.ksp)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.aboutlibraries)
    alias(libs.plugins.aboutlibraries.android)
}

// Source ZIPs often do not include .git metadata. Do not make a clean export
// impossible to build just because the repository history is unavailable.
fun gitValue(vararg args: String): String? = runCatching {
    providers.exec {
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.let { result ->
        if (result.result.get().exitValue == 0) result.standardOutput.asText.get().trim().takeIf { it.isNotEmpty() }
        else null
    }
}.getOrNull()

fun getCommitCount(): Int = gitValue("rev-list", "--count", "HEAD")?.toIntOrNull() ?: 0

fun getGitHash(): String = gitValue("rev-parse", "--short", "HEAD") ?: "source-zip"

android {
    namespace = libs.versions.namespace.get()
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    ndkVersion = libs.versions.ndk.get()

    val commitCount = getCommitCount()
    val gitHash = getGitHash()

    defaultConfig {
        applicationId = libs.versions.namespace.get()
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // versionCode 按提交数派生（与 .github/workflows/ci.yml 的算法保持一致），
        // 保证每次构建天然递增、不会因遗忘手动改号而装不上；
        // versionName 保持人工指定的显示版本，不随提交数变化。
        versionCode = commitCount.coerceAtLeast(1)
        versionName = "v349"
