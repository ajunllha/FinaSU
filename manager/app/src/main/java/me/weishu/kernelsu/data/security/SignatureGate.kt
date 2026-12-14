package me.weishu.kernelsu.data.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import me.weishu.kernelsu.BuildConfig
import java.security.MessageDigest

/**
 * StarSU signature binding: the manager only runs when its own signing
 * certificate matches the fingerprint baked in at build time from the
 * owner's keystore (see EXPECTED_SIGNATURE_SHA256 in build.gradle.kts).
 * A repackaged APK signed by anyone else is refused. Builds without a
 * keystore (local debug) have an empty expectation and skip the check.
 */
object SignatureGate {

    fun isTrusted(context: Context): Boolean {
        val expected = BuildConfig.EXPECTED_SIGNATURE_SHA256.lowercase()
        if (expected.isBlank()) return true
        return runCatching {
            val pm = context.packageManager
            val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                ).signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES,
                ).signatures
            } ?: return false
            certs.any { signature ->
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                    .joinToString("") { "%02x".format(it) } == expected
            }
        }.getOrDefault(false)
    }
}
