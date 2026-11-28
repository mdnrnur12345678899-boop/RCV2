package com.example.security

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Process
import com.example.BuildConfig
import com.example.R
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.system.exitProcess

object TamperGuard {

    private const val EXPECTED_PACKAGE = "com.rc.tools.v2"
    private const val EXPECTED_APP_NAME = "RC TOOLS V2"

    fun verifyOrCrash(context: Context) {
        // Skip runtime APK checks under Robolectric JVM unit tests
        if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) return

        try {
            if (context.packageName != EXPECTED_PACKAGE ||
                context.applicationInfo.packageName != EXPECTED_PACKAGE ||
                BuildConfig.APPLICATION_ID != EXPECTED_PACKAGE
            ) {
                crashNow("Package identity tampered")
            }

            if (context.getString(R.string.app_name) != EXPECTED_APP_NAME) {
                crashNow("String resource tampered")
            }

            verifyBundledArtwork(context)
            verifyApkArchiveAndHooks(context)
            verifySigningCertificate(context)
        } catch (t: SecurityException) {
            throw t
        } catch (_: Throwable) {
            crashNow("Integrity check error")
        }
    }

    private fun verifyBundledArtwork(context: Context) {
        val opts = BitmapFactory.Options().apply {
            inScaled = false
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeResource(context.resources, R.drawable.app_icon_art, opts)
        if (opts.outWidth != 512 || opts.outHeight != 512) {
            crashNow("App icon resource tampered")
        }

        val heroOpts = BitmapFactory.Options().apply {
            inScaled = false
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeResource(context.resources, R.drawable.img_hero_banner, heroOpts)
        if (heroOpts.outWidth <= 0 || heroOpts.outHeight <= 0) {
            crashNow("Banner resource tampered")
        }
    }

    private fun verifyApkArchiveAndHooks(context: Context) {
        val apkPath = context.applicationInfo.sourceDir ?: crashNow("Missing APK path")
        val expectedSha = BuildConfig.EXPECTED_SIGNER_SHA256.trim().uppercase(Locale.US)
        val suspiciousMarkers = listOf(
            "mt.hook",
            "bin/mt",
            "assets/mt",
            "mt/",
            "signaturekiller",
            "lspatch",
            "orig.apk",
            "mtsign",
            "libhook",
            "libmt",
            "libmtsign",
            "npmanager",
            "kill_sign",
            "sandhook"
        )

        ZipFile(apkPath).use { zip ->
            var hasClassesDex = false
            var hasResourcesArsc = false
            var hasManifest = false
            val certEntries = mutableListOf<ByteArray>()

            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val nameLower = entry.name.lowercase(Locale.US)

                if (nameLower == "classes.dex") hasClassesDex = true
                if (nameLower == "resources.arsc") hasResourcesArsc = true
                if (nameLower == "androidmanifest.xml") hasManifest = true

                if (suspiciousMarkers.any { nameLower.contains(it) }) {
                    crashNow("Tamper hook artifact detected: ${entry.name}")
                }

                if (nameLower.startsWith("meta-inf/") &&
                    (nameLower.endsWith(".rsa") || nameLower.endsWith(".dsa") || nameLower.endsWith(".ec"))
                ) {
                    zip.getInputStream(entry).use { stream ->
                        certEntries.add(stream.readBytes())
                    }
                }
            }

            if (!hasClassesDex || !hasResourcesArsc || !hasManifest) {
                crashNow("Core APK entries missing")
            }

            if (expectedSha.isNotEmpty() && certEntries.isNotEmpty()) {
                val matched = certEntries.any { rawCert ->
                    extractX509Sha256FromPkcs7(rawCert) == expectedSha
                }
                if (!matched) {
                    crashNow("APK signature archive mismatch")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifySigningCertificate(context: Context) {
        val expectedSha = BuildConfig.EXPECTED_SIGNER_SHA256.trim().uppercase(Locale.US)
        if (expectedSha.isEmpty()) return

        val pm = context.packageManager
        val actualSigners: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
            val signingInfo = info.signingInfo ?: crashNow("Missing signingInfo")
            val certs = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            certs?.map { it.toByteArray() } ?: emptyList()
        } else {
            val info = pm.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNATURES
            )
            info.signatures?.map { it.toByteArray() } ?: emptyList()
        }

        if (actualSigners.isEmpty()) {
            crashNow("No APK signers found")
        }

        val matchesExpected = actualSigners.all { certBytes ->
            sha256Hex(certBytes) == expectedSha
        }
        if (!matchesExpected) {
            crashNow("APK signing certificate mismatch")
        }
    }

    private fun extractX509Sha256FromPkcs7(rawBytes: ByteArray): String? {
        return try {
            val cf = CertificateFactory.getInstance("X.509")
            val certs = cf.generateCertificates(ByteArrayInputStream(rawBytes))
            val first = certs.firstOrNull() as? X509Certificate ?: return null
            sha256Hex(first.encoded)
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02X".format(Locale.US, it) }
    }

    private fun crashNow(reason: String): Nothing {
        try {
            Runtime.getRuntime().halt(1)
        } catch (_: Throwable) {
        }
        try {
            Process.killProcess(Process.myPid())
        } catch (_: Throwable) {
        }
        try {
            exitProcess(1)
        } catch (_: Throwable) {
        }
        throw SecurityException(reason)
    }
}
