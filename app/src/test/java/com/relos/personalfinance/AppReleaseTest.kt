package com.relos.personalfinance

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class AppReleaseTest {
    private val packageName = "com.relos.personalfinance"
    private val digest = "a".repeat(64)
    private val signer = "b".repeat(64)

    @Test
    fun acceptsTheExistingNasManifestFormat() {
        val release = AppRelease.parse(manifest().toString(), packageName)
        assertEquals(AppRelease(102, "0.16.27", 26, 33282466, digest, signer), release)
        assertEquals("apk/android-fin-app-102-$digest.apk", release.apkPath)
    }

    @Test(expected = UpdateRejected::class)
    fun rejectsDownloadPathsOutsideThePublishedRelease() {
        val body = manifest().put("apkUrl", "../other.apk")
        AppRelease.parse(body.toString(), packageName)
    }

    @Test(expected = UpdateRejected::class)
    fun rejectsAnotherApplicationId() {
        val body = manifest().put("applicationId", "com.example.other")
        AppRelease.parse(body.toString(), packageName)
    }

    @Test(expected = UpdateRejected::class)
    fun rejectsAnOversizedDownload() {
        val body = manifest().put("sizeBytes", AppRelease.MAX_APK_BYTES + 1)
        AppRelease.parse(body.toString(), packageName)
    }

    private fun manifest() = JSONObject()
        .put("schemaVersion", 1)
        .put("applicationId", packageName)
        .put("versionCode", 102)
        .put("versionName", "0.16.27")
        .put("minSdk", 26)
        .put("sizeBytes", 33282466)
        .put("sha256", digest)
        .put("signerSha256", signer)
        .put("apkUrl", "apk/android-fin-app-102-$digest.apk")
}
