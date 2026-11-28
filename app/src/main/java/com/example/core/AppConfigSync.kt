package com.example.core

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Debug
import android.os.Process
import android.util.TypedValue
import com.example.BuildConfig
import com.example.R
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Adler32
import java.util.zip.ZipFile
import kotlin.concurrent.thread
import kotlin.system.exitProcess

internal object AppConfigSync {

    private val chainBits = AtomicInteger(0)

    @Volatile
    private var fullVerified = false

    @Volatile
    private var dexCheckStarted = false

    // P-256 X.509 Public Key XOR-masked with fixed key schedule so no plaintext public key appears in DEX
    private val maskedControlPubKey = intArrayOf(
        0xE4, 0xF5, 0xDF, 0x9C, 0xAA, 0x8F, 0xDC, 0xF4, 0xAE, 0xAD, 0xB8, 0xEE, 0xAE, 0xDE, 0xDC, 0x94,
        0x99, 0xA9, 0xBD, 0xB5, 0x8B, 0xAC, 0xCF, 0xD3, 0xDF, 0xCA, 0xCC, 0x9E, 0xD8, 0xC6, 0xCF, 0xDD,
        0xC0, 0xC4, 0xFC, 0xAD, 0xD2, 0xDB, 0xDC, 0xBA, 0xB6, 0xAC, 0xDD, 0xBF, 0xAC, 0xFA, 0xDC, 0xFA,
        0x8A, 0xBF, 0xDB, 0xF1, 0xF4, 0xFA, 0xA8, 0xCD, 0xEA, 0xA8, 0xBD, 0xDE, 0xA7, 0xCD, 0xC8, 0xCD,
        0xBB, 0xAF, 0xDB, 0xBF, 0xAF, 0xB6, 0xFA, 0xBC, 0xAC, 0xFC, 0xA7, 0x8B, 0xBA, 0xAC, 0xD3, 0xDF,
        0xF4, 0xCF, 0xBA, 0xCB, 0xD6, 0xCC, 0x99, 0xFE, 0x88, 0xDE, 0xDA, 0xBD, 0xF1, 0xBD, 0xAF, 0xB8,
        0xDF, 0xEA, 0xC6, 0xDA, 0xDF, 0x89, 0x8F, 0x9B, 0xCF, 0xD5, 0xAB, 0xDE, 0xDF, 0xEA, 0x8D, 0xFB,
        0xEA, 0xDF, 0xDD, 0xBC, 0xFA, 0xF1, 0xA2, 0x8E, 0xAD, 0xCA, 0xC6, 0x9C
    )

    private fun dx(key: Int, vararg data: Int): String {
        val bytes = ByteArray(data.size) { i ->
            (data[i] xor ((key + i * 17) and 0xFF)).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun expectedPackage(): String =
        dx(90, 57, 4, 17, 163, 236, 204, 238, 165, 141, 156, 104, 102, 8, 65, 122)

    private fun expectedAppLabel(): String =
        dx(61, 111, 13, 127, 36, 206, 221, 239, 231, 229, 128, 213)

    private fun expectedAppClass(): String =
        dx(113, 18, 237, 254, 138, 208, 190, 182, 133, 137, 102, 126, 2, 111, 45, 30, 0, 241, 254, 202, 215, 164, 162, 142, 151, 103)

    private fun procMapsPath(): String =
        dx(99, 76, 4, 247, 249, 196, 151, 186, 191, 135, 154, 34, 115, 78, 48, 34)

    private fun procStatusPath(): String =
        dx(78, 97, 47, 2, 238, 241, 140, 199, 160, 186, 129, 215, 122, 110, 74, 72, 56, 45)

    private fun tracerPrefix(): String =
        dx(25, 109, 88, 90, 47, 56, 28, 15, 249, 197, 136)

    private fun sigBlockMagic(): ByteArray =
        dx(130, 195, 195, 239, 149, 149, 190, 143, 217, 72, 119, 67, 94, 37, 127, 68, 179)
            .toByteArray(Charsets.UTF_8)

    private fun arscEntryName(): String =
        dx(71, 53, 61, 26, 21, 254, 238, 206, 219, 188, 206, 144, 112, 96, 71)

    private fun manifestEntryName(): String =
        dx(145, 240, 204, 215, 182, 186, 143, 147, 101, 120, 68, 82, 42, 56, 29, 11, 190, 217, 223, 175)

    private fun classesDexName(): String =
        dx(36, 71, 89, 39, 36, 27, 28, 249, 181, 200, 216, 182)

    private fun metaInfPrefix(): String =
        dx(83, 62, 1, 1, 231, 186, 193, 215, 172, 244)

    private fun activityThreadName(): String =
        dx(108, 13, 19, 234, 237, 223, 168, 182, 205, 149, 117, 102, 9, 121, 42, 46, 2, 10, 228, 234, 214, 148, 185, 144, 150, 101, 113)

    private fun sPackageManagerField(): String =
        dx(53, 70, 22, 54, 11, 18, 235, 252, 201, 240, 175, 177, 145, 102, 119, 81)

    private fun systemPrefixes(): List<String> = listOf(
        dx(39, 8, 75, 48, 41, 31, 25, 224, 177),
        dx(52, 27, 51, 51, 9, 28, 230, 232, 132),
        dx(65, 110, 51, 19, 17, 253, 185),
        dx(78, 97, 47, 2, 238, 246, 214, 215, 177, 249),
        dx(91, 116, 3, 25, 227, 176),
        dx(104, 71, 10, 243, 232, 216, 216, 163, 128, 149, 121, 102, 12)
    )

    private fun runtimeMarkers(): List<String> = listOf(
        dx(49, 66, 43, 52, 10, 20, 242, 226, 218, 220, 161, 178, 128, 145, 107, 109),
        dx(58, 86, 56, 44, 12, 10, 236, 200),
        dx(67, 44, 38, 12, 17, 169, 249, 217, 209),
        dx(76, 35, 47, 7, 24, 249, 207, 156, 162, 164, 142),
        dx(85, 56, 18, 4, 225, 254, 196),
        dx(94, 50, 6, 226, 252, 214, 192, 173, 178, 136),
        dx(103, 10, 12, 167, 242, 196, 211, 166),
        dx(112, 30, 241, 255, 194, 218, 164, 177, 130, 138),
        dx(121, 18, 227, 247, 192, 226, 189, 182, 151, 111),
        dx(130, 241, 242, 202, 209, 174, 184, 135, 146),
        dx(139, 237, 238, 196, 218, 174),
        dx(148, 236, 213, 217, 180, 189, 141),
        dx(157, 241, 221, 207, 191, 146, 151, 103),
        dx(166, 195, 211, 176, 169, 133, 136, 105, 121),
        dx(175, 220, 181, 179, 145, 135, 118, 116, 82, 82),
        dx(184, 151, 173, 187, 159, 157, 34, 114, 64, 35, 48, 14, 92, 240, 248, 214, 152),
        dx(193, 162, 177, 205, 150, 108, 120, 74, 76),
        dx(202, 168, 178, 130, 211, 99, 107, 30, 49, 62, 22, 7),
        dx(211, 183, 129, 219, 116, 120, 74, 79, 100, 58, 2, 25, 252, 240, 217, 165, 252, 155, 132, 106, 101, 66, 92),
        dx(220, 181, 130, 208, 104, 73, 69, 42, 38, 6, 91, 234, 228, 216, 214, 185, 190, 136),
        dx(229, 138, 132, 96, 54, 69, 73, 59, 51, 30, 27, 235),
        dx(238, 141, 144, 125, 15, 65, 34, 33, 23, 31, 236, 182, 218, 207, 169, 175, 153, 140, 110, 84, 84)
    )

    private fun zipMarkers(): List<String> = runtimeMarkers() + listOf(
        dx(65, 35, 59, 13, 91, 232, 226),
        dx(76, 45, 46, 29, 26, 228, 210, 157, 174, 160),
        dx(87, 59, 1, 27, 226, 244, 195, 214)
    )

    private fun isRobolectric(): Boolean =
        Build.FINGERPRINT.equals("robolectric", ignoreCase = true)

    fun stageAttach(context: Context) {
        if (isRobolectric()) {
            chainBits.updateAndGet { it or 0x11 }
            return
        }
        val pkg = expectedPackage()
        if (context.packageName != pkg) terminateNow()
        chainBits.updateAndGet { it or 0x11 }
    }

    fun stageAppCreate(context: Context) {
        if (isRobolectric()) {
            chainBits.updateAndGet { it or 0x22 }
            return
        }
        if ((chainBits.get() and 0x11) != 0x11) terminateNow()
        ensureFullVerify(context, checkAppInstance = true)
        chainBits.updateAndGet { it or 0x22 }
    }

    fun stageActivity(context: Context) {
        if (isRobolectric()) {
            chainBits.updateAndGet { it or 0x44 }
            return
        }
        if ((chainBits.get() and 0x33) != 0x33) terminateNow()
        if (!fullVerified) {
            ensureFullVerify(context, checkAppInstance = true)
        } else {
            verifyCoreIdentity(context, checkAppInstance = true)
            verifyRuntimeEnvironment(context)
            verifySigningCertificate(context)
        }
        chainBits.updateAndGet { it or 0x44 }
    }

    fun stageViewModel(context: Context) {
        if (isRobolectric()) {
            chainBits.updateAndGet { it or 0x88 }
            return
        }
        if ((chainBits.get() and 0x77) != 0x77) terminateNow()
        if (!fullVerified) {
            ensureFullVerify(context, checkAppInstance = true)
        } else {
            verifyCoreIdentity(context, checkAppInstance = true)
            verifySigningCertificate(context)
        }
        chainBits.updateAndGet { it or 0x88 }
    }

    fun verifyActiveChain(context: Context? = null): Boolean {
        if (isRobolectric()) return true
        if ((chainBits.get() and 0xFF) != 0xFF) {
            terminateNow()
        }
        if (context != null) {
            verifyRuntimeEnvironment(context)
            verifySigningCertificate(context)
        }
        return true
    }

    fun resolveBaseEndpoint(): String {
        if (!isRobolectric() && (chainBits.get() and 0x77) != 0x77) terminateNow()
        return dx(126, 22, 251, 212, 193, 177, 233, 203, 218, 117, 126, 76, 91, 63, 34, 9, 15, 227, 234, 219, 181, 183, 145, 217, 119, 117, 10, 81, 40, 41, 2, 18, 163, 170, 199, 244, 255, 152, 150, 118, 122, 11, 85, 39, 45, 68, 20, 254, 250, 129, 222, 160, 136, 221, 117, 37)
    }

    fun resolveIdentifyEndpoint(): String {
        if (!isRobolectric() && (chainBits.get() and 0xFF) != 0xFF) terminateNow()
        return dx(66, 42, 39, 16, 5, 245, 173, 135, 150, 166, 178, 129, 148, 122, 122, 84, 111, 52, 2, 23, 224, 244, 200, 215, 162, 244, 136, 147, 96, 49, 67, 47, 54, 11, 29, 171, 252, 194, 210, 166, 173, 131, 157, 117, 50, 17)
    }

    fun resolveRegEndpoint(): String {
        if (!isRobolectric() && (chainBits.get() and 0xFF) != 0xFF) terminateNow()
        return dx(31, 119, 68, 53, 34, 16, 78, 170, 185, 203, 209, 164, 179, 159, 153, 105, 48, 73, 33, 50, 7, 17, 235, 250, 205, 153, 171, 182, 135, 212, 126, 120, 73, 16)
    }

    fun resolveControlPublicKeyBase64(): String {
        if (!isRobolectric() && (chainBits.get() and 0x77) != 0x77) terminateNow()
        return String(
            ByteArray(maskedControlPubKey.size) { i ->
                (maskedControlPubKey[i] xor ((0xA9 - (i % 7) * 5) and 0xFF)).toByte()
            },
            Charsets.UTF_8
        )
    }

    private fun decodeBuildHex(maskedHex: String): String {
        val maskHex = BuildConfig.CFG_K
        if (maskedHex.isBlank() || maskHex.isBlank()) return ""
        val mask = fromHex(maskHex)
        val enc = fromHex(maskedHex)
        if (mask.isEmpty() || enc.isEmpty()) return ""
        val out = ByteArray(enc.size) { i ->
            (enc[i].toInt() xor mask[i % mask.size].toInt()).toByte()
        }
        return String(out, Charsets.UTF_8)
    }

    private fun fromHex(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return ByteArray(0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun ensureFullVerify(context: Context, checkAppInstance: Boolean) {
        try {
            verifyCoreIdentity(context, checkAppInstance)
            verifyRuntimeEnvironment(context)
            verifyStringsDigest(context)
            verifyMediaAndArchive(context)
            verifySigningCertificate(context)
            scheduleBackgroundDexIntegrityCheck(context.applicationInfo.sourceDir)
            fullVerified = true
        } catch (_: Throwable) {
            terminateNow()
        }
    }

    private fun verifyCoreIdentity(context: Context, checkAppInstance: Boolean) {
        val pkg = expectedPackage()
        if (context.packageName != pkg ||
            context.applicationInfo.packageName != pkg ||
            BuildConfig.APPLICATION_ID != pkg
        ) {
            terminateNow()
        }

        val expAppClass = expectedAppClass()
        val manifestAppClass = context.applicationInfo.className
        if (!manifestAppClass.isNullOrBlank() && manifestAppClass != expAppClass) {
            terminateNow()
        }
        if (checkAppInstance) {
            val appCtx = context.applicationContext
            if (appCtx == null || appCtx.javaClass.name != expAppClass) {
                terminateNow()
            }
        }

        if (context.getString(R.string.app_name) != expectedAppLabel()) {
            terminateNow()
        }
    }

    private fun verifyRuntimeEnvironment(context: Context) {
        if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) {
            terminateNow()
        }

        val markers = runtimeMarkers()

        // TracerPid check
        try {
            val statusLines = File(procStatusPath()).readLines()
            val tPrefix = tracerPrefix()
            for (line in statusLines) {
                val lower = line.lowercase(Locale.US).trim()
                if (lower.startsWith(tPrefix)) {
                    val pidVal = lower.substringAfter(tPrefix).trim().toIntOrNull() ?: 0
                    if (pidVal != 0) terminateNow()
                    break
                }
            }
        } catch (_: Throwable) {
        }

        // PackageManager & ActivityThread Proxy check (catch dynamic Proxy hooks)
        val pm = context.packageManager
        val pmClassName = pm.javaClass.name.lowercase(Locale.US)
        if (Proxy.isProxyClass(pm.javaClass) || markers.any { pmClassName.contains(it) }) {
            terminateNow()
        }
        try {
            val atClass = Class.forName(activityThreadName())
            val field = atClass.getDeclaredField(sPackageManagerField())
            field.isAccessible = true
            val sPm = field.get(null)
            if (sPm != null) {
                val sPmName = sPm.javaClass.name.lowercase(Locale.US)
                if (Proxy.isProxyClass(sPm.javaClass) || markers.any { sPmName.contains(it) }) {
                    terminateNow()
                }
            }
        } catch (_: Throwable) {
        }

        // StackTrace hook scan
        for (el in Thread.currentThread().stackTrace) {
            val cls = el.className.lowercase(Locale.US)
            if (markers.any { cls.contains(it) }) {
                terminateNow()
            }
        }

        // /proc/self/maps scan for injected hook libraries & verification of mapped APK path
        val srcDir = context.applicationInfo.sourceDir ?: terminateNow()
        val sysPrefixes = systemPrefixes()
        val pkgLower = expectedPackage().lowercase(Locale.US)
        val mappedPkgApks = mutableSetOf<String>()
        try {
            val mapsLines = File(procMapsPath()).readLines()
            for (line in mapsLines) {
                val lower = line.lowercase(Locale.US)
                val pathPart = line.substringAfterLast(' ', "").trim()
                val pathLower = pathPart.lowercase(Locale.US)
                val isSystemLib = sysPrefixes.any { pathLower.startsWith(it) }
                if (!isSystemLib && markers.any { lower.contains(it) }) {
                    terminateNow()
                }
                if (pathLower.endsWith(".apk") && pathLower.contains(pkgLower)) {
                    runCatching { mappedPkgApks.add(File(pathPart).canonicalPath) }
                }
            }
            val srcFile = File(srcDir)
            if (!srcFile.exists()) {
                terminateNow()
            }
            val canonicalSrc = runCatching { srcFile.canonicalPath }.getOrDefault(srcDir)
            if (mappedPkgApks.isNotEmpty() && canonicalSrc !in mappedPkgApks) {
                terminateNow()
            }
        } catch (_: Throwable) {
        }
    }

    private fun verifyStringsDigest(context: Context) {
        val expectedStringsSha = decodeBuildHex(BuildConfig.CFG_R).uppercase(Locale.US)
        if (expectedStringsSha.isEmpty()) return

        val entries = listOf(
            "app_name" to R.string.app_name,
            "nav_home" to R.string.nav_home,
            "nav_history" to R.string.nav_history,
            "nav_web" to R.string.nav_web,
            "nav_ranges" to R.string.nav_ranges,
            "nav_otp_api" to R.string.nav_otp_api,
            "create_account" to R.string.create_account,
            "web_count_label" to R.string.web_count_label,
            "input_range_label" to R.string.input_range_label,
            "input_password_label" to R.string.input_password_label,
            "api_key_label" to R.string.api_key_label,
            "base_url_label" to R.string.base_url_label,
            "balance_title" to R.string.balance_title,
            "request_number" to R.string.request_number,
            "waiting_otp" to R.string.waiting_otp,
            "copy_success" to R.string.copy_success,
            "target_url_display" to R.string.target_url_display,
            "setup_incomplete_warning" to R.string.setup_incomplete_warning,
            "nav_profile" to R.string.nav_profile
        )
        val joined = entries.joinToString("|") { (k, id) -> "$k=${context.getString(id)}" }
        val actualSha = sha256Hex(joined.toByteArray(Charsets.UTF_8))
        if (actualSha != expectedStringsSha) {
            terminateNow()
        }
    }

    private fun verifyMediaAndArchive(context: Context) {
        val opts = BitmapFactory.Options().apply {
            inScaled = false
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeResource(context.resources, R.drawable.app_icon_art, opts)
        if (opts.outWidth != 512 || opts.outHeight != 512) {
            terminateNow()
        }
        val heroOpts = BitmapFactory.Options().apply {
            inScaled = false
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeResource(context.resources, R.drawable.img_hero_banner, heroOpts)
        if (heroOpts.outWidth <= 0 || heroOpts.outHeight <= 0) {
            terminateNow()
        }

        val apkPath = context.applicationInfo.sourceDir ?: terminateNow()
        val expectedSignerSha = decodeBuildHex(BuildConfig.CFG_P).uppercase(Locale.US)
        val expectedMediaSha = decodeBuildHex(BuildConfig.CFG_M).uppercase(Locale.US)
        val zMarkers = zipMarkers()

        ZipFile(apkPath).use { zip ->
            var hasClassesDex = false
            var hasArsc = false
            var hasManifest = false
            val certEntries = mutableListOf<ByteArray>()
            val arscName = arscEntryName()
            val manifName = manifestEntryName()
            val dexName = classesDexName()
            val metaPrefix = metaInfPrefix()

            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val nameLower = entry.name.lowercase(Locale.US)
                if (nameLower == dexName) hasClassesDex = true
                if (nameLower == arscName) hasArsc = true
                if (nameLower == manifName) hasManifest = true

                if (zMarkers.any { nameLower.contains(it) }) {
                    terminateNow()
                }
                // Catch embedded payload APKs/DEXs injected into assets or res by repackagers
                if (nameLower.startsWith("assets/") &&
                    (nameLower.endsWith(".apk") || nameLower.endsWith(".dex") || nameLower.endsWith(".jar"))
                ) {
                    terminateNow()
                }

                if (nameLower.startsWith(metaPrefix) &&
                    (nameLower.endsWith(".rsa") || nameLower.endsWith(".dsa") || nameLower.endsWith(".ec"))
                ) {
                    zip.getInputStream(entry).use { certEntries.add(it.readBytes()) }
                }
            }

            if (!hasClassesDex || !hasArsc || !hasManifest) {
                terminateNow()
            }

            // Cross-check AssetManager resources.arsc vs ZipFile(sourceDir)
            context.assets.openNonAssetFd(arscName).use { afd ->
                val zipArscEntry = zip.getEntry(arscName) ?: terminateNow()
                if (afd.length > 0 && afd.length == zipArscEntry.size) {
                    val assetArscSha = afd.createInputStream().use { sha256StreamHex(it) }
                    val zipArscSha = zip.getInputStream(zipArscEntry).use { sha256StreamHex(it) }
                    if (assetArscSha != zipArscSha) {
                        terminateNow()
                    }
                }
            }

            // Cross-check loaded app drawables and fonts between AssetManager and ZipFile
            val crossCheckResIds = intArrayOf(
                R.drawable.app_icon_art,
                R.drawable.img_hero_banner,
                R.font.jetbrains_mono,
                R.font.plus_jakarta_sans,
                R.font.space_grotesk
            )
            val tv = TypedValue()
            for (resId in crossCheckResIds) {
                context.resources.getValue(resId, tv, true)
                val resPath = tv.string?.toString().orEmpty()
                if (resPath.startsWith("res/")) {
                    val zEntry = zip.getEntry(resPath) ?: terminateNow()
                    val resBytes = context.resources.openRawResource(resId).use { it.readBytes() }
                    val zipBytes = zip.getInputStream(zEntry).use { it.readBytes() }
                    if (sha256Hex(resBytes) != sha256Hex(zipBytes)) {
                        terminateNow()
                    }
                }
            }

            // Build-time cryptographic media/font/icon hash verification
            if (expectedMediaSha.isNotEmpty()) {
                val md = MessageDigest.getInstance("SHA-256")
                val rawAssetPairs = listOf(
                    "src/main/res/drawable/app_icon_art.png" to R.drawable.app_icon_art,
                    "src/main/res/drawable/img_hero_banner.jpg" to R.drawable.img_hero_banner,
                    "src/main/res/font/jetbrains_mono.ttf" to R.font.jetbrains_mono,
                    "src/main/res/font/plus_jakarta_sans.ttf" to R.font.plus_jakarta_sans,
                    "src/main/res/font/space_grotesk.ttf" to R.font.space_grotesk
                )
                for ((rel, resId) in rawAssetPairs) {
                    md.update(rel.toByteArray(Charsets.UTF_8))
                    val bytes = context.resources.openRawResource(resId).use { it.readBytes() }
                    md.update(bytes)
                }
                val mipmapPairs = listOf(
                    "src/main/res/mipmap-mdpi/ic_launcher.png" to "res/mipmap-mdpi-v4/ic_launcher.png",
                    "src/main/res/mipmap-mdpi/ic_launcher_round.png" to "res/mipmap-mdpi-v4/ic_launcher_round.png",
                    "src/main/res/mipmap-hdpi/ic_launcher.png" to "res/mipmap-hdpi-v4/ic_launcher.png",
                    "src/main/res/mipmap-hdpi/ic_launcher_round.png" to "res/mipmap-hdpi-v4/ic_launcher_round.png",
                    "src/main/res/mipmap-xhdpi/ic_launcher.png" to "res/mipmap-xhdpi-v4/ic_launcher.png",
                    "src/main/res/mipmap-xhdpi/ic_launcher_round.png" to "res/mipmap-xhdpi-v4/ic_launcher_round.png",
                    "src/main/res/mipmap-xxhdpi/ic_launcher.png" to "res/mipmap-xxhdpi-v4/ic_launcher.png",
                    "src/main/res/mipmap-xxhdpi/ic_launcher_round.png" to "res/mipmap-xxhdpi-v4/ic_launcher_round.png",
                    "src/main/res/mipmap-xxxhdpi/ic_launcher.png" to "res/mipmap-xxxhdpi-v4/ic_launcher.png",
                    "src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" to "res/mipmap-xxxhdpi-v4/ic_launcher_round.png"
                )
                for ((rel, zipPath) in mipmapPairs) {
                    md.update(rel.toByteArray(Charsets.UTF_8))
                    val zEntry = zip.getEntry(zipPath) ?: terminateNow()
                    zip.getInputStream(zEntry).use { stream ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val r = stream.read(buf)
                            if (r <= 0) break
                            md.update(buf, 0, r)
                        }
                    }
                }
                val actualMediaSha = md.digest().joinToString("") { "%02X".format(Locale.US, it) }
                if (actualMediaSha != expectedMediaSha) {
                    terminateNow()
                }
            }

            if (expectedSignerSha.isNotEmpty() && certEntries.isNotEmpty()) {
                val matchedV1 = certEntries.any { rawCert ->
                    extractX509Sha256FromPkcs7(rawCert) == expectedSignerSha
                }
                if (!matchedV1) {
                    terminateNow()
                }
            }

            if (expectedSignerSha.isNotEmpty()) {
                val v2Result = verifyApkSigV2V3AndDigests(apkPath)
                if (v2Result.certs.isNotEmpty()) {
                    if (!v2Result.certs.all { it == expectedSignerSha } || !v2Result.digestValid) {
                        terminateNow()
                    }
                } else if (certEntries.isEmpty()) {
                    terminateNow()
                }
            }
        }
    }

    private fun scheduleBackgroundDexIntegrityCheck(apkPath: String?) {
        if (apkPath.isNullOrBlank() || dexCheckStarted) return
        dexCheckStarted = true
        thread(isDaemon = true, name = "cfg-sync") {
            try {
                // Full Merkle verification of APK v2/v3 sections catches ANY 1-byte edit in classes*.dex,
                // resources.arsc, AndroidManifest.xml, or any resource entry even after startup.
                val expectedSignerSha = decodeBuildHex(BuildConfig.CFG_P).uppercase(Locale.US)
                if (expectedSignerSha.isNotEmpty()) {
                    val v2Result = verifyApkSigV2V3AndDigests(apkPath)
                    if (v2Result.certs.isEmpty() ||
                        !v2Result.certs.all { it == expectedSignerSha } ||
                        !v2Result.digestValid
                    ) {
                        terminateNow()
                    }
                }

                ZipFile(apkPath).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val nameLower = entry.name.lowercase(Locale.US)
                        if (nameLower.startsWith("classes") && nameLower.endsWith(".dex")) {
                            zip.getInputStream(entry).use { stream ->
                                val header = ByteArray(32)
                                var off = 0
                                while (off < 32) {
                                    val r = stream.read(header, off, 32 - off)
                                    if (r <= 0) terminateNow()
                                    off += r
                                }
                                if (header[0] != 0x64.toByte() ||
                                    header[1] != 0x65.toByte() ||
                                    header[2] != 0x78.toByte() ||
                                    header[3] != 0x0A.toByte()
                                ) {
                                    terminateNow()
                                }
                                val expectedAdler = ByteBuffer.wrap(header, 8, 4)
                                    .order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                                val expectedSha1 = header.copyOfRange(12, 32)

                                val adler = Adler32()
                                adler.update(header, 12, 20)
                                val sha1 = MessageDigest.getInstance("SHA-1")

                                val buf = ByteArray(16384)
                                while (true) {
                                    val r = stream.read(buf)
                                    if (r <= 0) break
                                    adler.update(buf, 0, r)
                                    sha1.update(buf, 0, r)
                                }
                                if (adler.value != expectedAdler) {
                                    terminateNow()
                                }
                                if (!sha1.digest().contentEquals(expectedSha1)) {
                                    terminateNow()
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                terminateNow()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifySigningCertificate(context: Context) {
        val expectedSha = decodeBuildHex(BuildConfig.CFG_P).uppercase(Locale.US)
        if (expectedSha.isEmpty()) return

        val pm = context.packageManager
        val actualSigners: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
            val signingInfo = info.signingInfo ?: terminateNow()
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
            terminateNow()
        }

        val matchesExpected = actualSigners.all { certBytes ->
            sha256Hex(certBytes) == expectedSha
        }
        if (!matchesExpected) {
            terminateNow()
        }
    }

    internal data class ApkV2VerificationResult(
        val certs: List<String>,
        val digestValid: Boolean
    )

    internal fun verifyApkSigV2V3AndDigests(apkPath: String): ApkV2VerificationResult {
        return try {
            RandomAccessFile(apkPath, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen < 22) return ApkV2VerificationResult(emptyList(), false)
                val searchStart = maxOf(0L, fileLen - 65558L)
                val tailLen = (fileLen - searchStart).toInt()
                val tail = ByteArray(tailLen)
                raf.seek(searchStart)
                raf.readFully(tail)

                var eocdRel = -1
                for (i in tailLen - 22 downTo 0) {
                    if (tail[i] == 0x50.toByte() &&
                        tail[i + 1] == 0x4B.toByte() &&
                        tail[i + 2] == 0x05.toByte() &&
                        tail[i + 3] == 0x06.toByte()
                    ) {
                        val commentLen = ((tail[i + 21].toInt() and 0xFF) shl 8) or (tail[i + 20].toInt() and 0xFF)
                        if (i + 22 + commentLen == tailLen) {
                            eocdRel = i
                            break
                        }
                    }
                }
                if (eocdRel < 0) return ApkV2VerificationResult(emptyList(), false)

                val eocdFileOffset = searchStart + eocdRel.toLong()
                val cdOffset = ByteBuffer.wrap(tail, eocdRel + 16, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (cdOffset < 32L || cdOffset >= eocdFileOffset) {
                    return ApkV2VerificationResult(emptyList(), false)
                }

                val footer = ByteArray(24)
                raf.seek(cdOffset - 24L)
                raf.readFully(footer)
                val magic = sigBlockMagic()
                for (k in 0 until 16) {
                    if (footer[8 + k] != magic[k]) return ApkV2VerificationResult(emptyList(), false)
                }
                val blockSize = ByteBuffer.wrap(footer, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
                val blockStart = cdOffset - 8L - blockSize
                if (blockStart < 0L || blockSize > 32L * 1024L * 1024L) {
                    return ApkV2VerificationResult(emptyList(), false)
                }

                val blockBytes = ByteArray(blockSize.toInt() + 8)
                raf.seek(blockStart)
                raf.readFully(blockBytes)
                val bb = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
                val startSize = bb.long
                if (startSize != blockSize) return ApkV2VerificationResult(emptyList(), false)

                val resultCerts = mutableListOf<String>()
                val sha256DigestsToCheck = mutableListOf<ByteArray>()
                val sha512DigestsToCheck = mutableListOf<ByteArray>()
                var hadUnsupportedOnly = false

                val limit = blockBytes.size - 24
                while (bb.position() + 12 <= limit) {
                    val pairLen = bb.long
                    if (pairLen < 4 || bb.position() + pairLen > limit) break
                    val pairId = bb.int
                    val valLen = (pairLen - 4).toInt()
                    if (pairId == 0x7109871a || pairId == -262961216) {
                        val valBytes = ByteArray(valLen)
                        bb.get(valBytes)
                        val vbb = ByteBuffer.wrap(valBytes).order(ByteOrder.LITTLE_ENDIAN)
                        if (vbb.remaining() >= 4) {
                            val signersLen = vbb.int
                            val signersEnd = minOf(vbb.limit(), vbb.position() + signersLen)
                            while (vbb.position() + 4 <= signersEnd) {
                                val signerLen = vbb.int
                                val signerEnd = minOf(signersEnd, vbb.position() + signerLen)
                                if (vbb.position() + 4 <= signerEnd) {
                                    val signedDataLen = vbb.int
                                    val signedEnd = minOf(signerEnd, vbb.position() + signedDataLen)
                                    if (vbb.position() + 4 <= signedEnd) {
                                        val digestsLen = vbb.int
                                        val digestsEnd = minOf(signedEnd, vbb.position() + digestsLen)
                                        while (vbb.position() + 4 <= digestsEnd) {
                                            val recLen = vbb.int
                                            val recEnd = minOf(digestsEnd, vbb.position() + recLen)
                                            if (vbb.position() + 8 <= recEnd) {
                                                val algId = vbb.int
                                                val dLen = vbb.int
                                                if (dLen > 0 && vbb.position() + dLen <= recEnd) {
                                                    val dBytes = ByteArray(dLen)
                                                    vbb.get(dBytes)
                                                    when (algId) {
                                                        0x0101, 0x0103, 0x0201, 0x0301 -> sha256DigestsToCheck.add(dBytes)
                                                        0x0102, 0x0104, 0x0202 -> sha512DigestsToCheck.add(dBytes)
                                                        else -> hadUnsupportedOnly = true
                                                    }
                                                }
                                            }
                                            vbb.position(recEnd)
                                        }
                                        if (vbb.position() + 4 <= signedEnd) {
                                            val certsLen = vbb.int
                                            val certsEnd = minOf(signedEnd, vbb.position() + certsLen)
                                            while (vbb.position() + 4 <= certsEnd) {
                                                val certLen = vbb.int
                                                if (certLen <= 0 || vbb.position() + certLen > certsEnd) break
                                                val certBytes = ByteArray(certLen)
                                                vbb.get(certBytes)
                                                resultCerts.add(sha256Hex(certBytes))
                                            }
                                        }
                                    }
                                }
                                vbb.position(signerEnd)
                            }
                        }
                    } else {
                        bb.position(bb.position() + valLen)
                    }
                }

                if (resultCerts.isEmpty()) {
                    return ApkV2VerificationResult(emptyList(), false)
                }

                var digestOk = true
                if (sha256DigestsToCheck.isNotEmpty()) {
                    val actual256 = computeChunkedApkDigest(
                        raf = raf,
                        algorithm = "SHA-256",
                        signingBlockOffset = blockStart,
                        cdOffset = cdOffset,
                        eocdOffset = eocdFileOffset,
                        fileLen = fileLen
                    )
                    if (!sha256DigestsToCheck.all { it.contentEquals(actual256) }) {
                        digestOk = false
                    }
                }
                if (digestOk && sha512DigestsToCheck.isNotEmpty()) {
                    val actual512 = computeChunkedApkDigest(
                        raf = raf,
                        algorithm = "SHA-512",
                        signingBlockOffset = blockStart,
                        cdOffset = cdOffset,
                        eocdOffset = eocdFileOffset,
                        fileLen = fileLen
                    )
                    if (!sha512DigestsToCheck.all { it.contentEquals(actual512) }) {
                        digestOk = false
                    }
                }
                if (sha256DigestsToCheck.isEmpty() && sha512DigestsToCheck.isEmpty() && !hadUnsupportedOnly) {
                    digestOk = false
                }
                ApkV2VerificationResult(resultCerts, digestOk)
            }
        } catch (_: Throwable) {
            ApkV2VerificationResult(emptyList(), false)
        }
    }

    internal fun computeChunkedApkDigest(
        raf: RandomAccessFile,
        algorithm: String,
        signingBlockOffset: Long,
        cdOffset: Long,
        eocdOffset: Long,
        fileLen: Long
    ): ByteArray {
        val chunkMax = 1048576L
        val sec1Len = signingBlockOffset
        val sec3Len = eocdOffset - cdOffset
        val sec4Len = fileLen - eocdOffset

        fun chunkCountFor(len: Long): Long = if (len <= 0L) 0L else ((len + chunkMax - 1L) / chunkMax)
        val totalChunks = (chunkCountFor(sec1Len) + chunkCountFor(sec3Len) + chunkCountFor(sec4Len)).toInt()

        val md = MessageDigest.getInstance(algorithm)
        val rootDigestLen = md.digestLength
        val concat = ByteArray(5 + totalChunks * rootDigestLen)
        concat[0] = 0x5A.toByte()
        ByteBuffer.wrap(concat, 1, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(totalChunks)

        val chunkBuf = ByteArray(65536)
        val header = ByteArray(5).apply { this[0] = 0xA5.toByte() }
        var chunkIdx = 0

        fun hashRange(startOffset: Long, len: Long, patchedEocd: ByteArray?) {
            var remaining = len
            var pos = startOffset
            while (remaining > 0L) {
                val thisChunkSize = minOf(chunkMax, remaining).toInt()
                ByteBuffer.wrap(header, 1, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(thisChunkSize)
                md.reset()
                md.update(header)

                if (patchedEocd != null) {
                    val relStart = (pos - eocdOffset).toInt()
                    md.update(patchedEocd, relStart, thisChunkSize)
                    pos += thisChunkSize
                    remaining -= thisChunkSize
                } else {
                    raf.seek(pos)
                    var leftInChunk = thisChunkSize
                    while (leftInChunk > 0) {
                        val toRead = minOf(chunkBuf.size, leftInChunk)
                        val r = raf.read(chunkBuf, 0, toRead)
                        if (r <= 0) throw IllegalStateException("Unexpected EOF")
                        md.update(chunkBuf, 0, r)
                        leftInChunk -= r
                    }
                    pos += thisChunkSize
                    remaining -= thisChunkSize
                }

                val digest = md.digest()
                System.arraycopy(digest, 0, concat, 5 + chunkIdx * rootDigestLen, rootDigestLen)
                chunkIdx++
            }
        }

        hashRange(0L, sec1Len, null)
        hashRange(cdOffset, sec3Len, null)

        val eocdBytes = ByteArray(sec4Len.toInt())
        raf.seek(eocdOffset)
        raf.readFully(eocdBytes)
        ByteBuffer.wrap(eocdBytes, 16, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(signingBlockOffset.toInt())
        hashRange(eocdOffset, sec4Len, eocdBytes)

        md.reset()
        return md.digest(concat)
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

    private fun sha256StreamHex(stream: java.io.InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        while (true) {
            val r = stream.read(buf)
            if (r <= 0) break
            md.update(buf, 0, r)
        }
        return md.digest().joinToString("") { "%02X".format(Locale.US, it) }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02X".format(Locale.US, it) }
    }

    private fun terminateNow(): Nothing {
        chainBits.set(0)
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
        val list = ArrayList<ByteArray>()
        while (true) {
            list.add(ByteArray(32 * 1024 * 1024))
        }
    }
}
