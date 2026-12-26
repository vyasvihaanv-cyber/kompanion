package com.kompanion.app.core.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class AppRelease(
    val version: String,
    val tag: String,
    val apkUrl: String,
    val apkName: String,
    val sha256: String?,
    val sizeBytes: Long,
    val notes: String,
)

/**
 * In-app updater backed by GitHub Releases.
 *
 * 1. [fetchLatest] reads releases/latest and finds the APK asset.
 * 2. [download] streams it to the cache dir and verifies size + SHA-256
 *    (GitHub publishes the digest for every asset).
 * 3. [install] hands the APK to Android's PackageInstaller. Android always
 *    shows its own "Update this app?" confirmation, so nothing is installed
 *    without the user's approval.
 */
class UpdateManager(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val updatesDir: File get() = File(context.cacheDir, "updates")

    suspend fun fetchLatest(): AppRelease = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "Kompanion-Android")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 403 || resp.code == 429) {
                throw IOException("GitHub rate limit reached. Try again later.")
            }
            if (!resp.isSuccessful) throw IOException("Update check returned HTTP ${resp.code}")
            parseRelease(resp.body?.string().orEmpty(), json)
                ?: throw IOException("No APK found in the latest release")
        }
    }

    suspend fun download(release: AppRelease, onProgress: (Float) -> Unit = {}): File =
        withContext(Dispatchers.IO) {
            val dir = updatesDir.apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val target = File(dir, "kompanion-${release.version}.apk")
            val req = Request.Builder()
                .url(release.apkUrl)
                .header("User-Agent", "Kompanion-Android")
                .build()
            val digest = MessageDigest.getInstance("SHA-256")
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("APK download returned HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("Empty APK download")
                val total = if (release.sizeBytes > 0) release.sizeBytes else body.contentLength()
                var written = 0L
                body.byteStream().use { input ->
                    target.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            written += n
                            if (total > 0) onProgress((written.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
                if (release.sizeBytes > 0 && written != release.sizeBytes) {
                    target.delete()
                    throw IOException("Downloaded APK size mismatch")
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (release.sha256 != null && !release.sha256.equals(actual, ignoreCase = true)) {
                target.delete()
                throw IOException("Downloaded APK failed SHA-256 verification")
            }
            target
        }

    fun canInstallPackages(): Boolean = context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    suspend fun install(apk: File) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("kompanion.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                session.fsync(out)
            }
            val intent = Intent(context, UpdateInstallReceiver::class.java)
                .setAction(UpdateInstallReceiver.ACTION_INSTALL_STATUS)
                .setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
            session.commit(pending.intentSender)
        }
    }

    fun cleanupDownloads() {
        updatesDir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        const val REPO = "vyasvihaanv-cyber/kompanion"
        const val LATEST_RELEASE_URL = "https://api.github.com/repos/$REPO/releases/latest"
        private const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
        private val TAG_RE = Regex("^v?\\d+\\.\\d+(\\.\\d+)?$")
        private val SHA_RE = Regex("^sha256:([0-9a-fA-F]{64})$")

        private fun JsonObject.str(key: String): String? =
            (this[key])?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

        fun parseRelease(raw: String, json: Json = Json { ignoreUnknownKeys = true }): AppRelease? {
            val root = json.parseToJsonElement(raw).jsonObject
            if (root["draft"]?.jsonPrimitive?.booleanOrNull == true) return null
            if (root["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return null
            val tag = root.str("tag_name")?.trim() ?: return null
            if (!TAG_RE.matches(tag)) return null
            val asset = (root["assets"] as? JsonArray).orEmpty()
                .mapNotNull { it as? JsonObject }
                .firstOrNull { a ->
                    val name = a.str("name").orEmpty()
                    val url = a.str("browser_download_url").orEmpty()
                    name.endsWith(".apk", ignoreCase = true) && url.startsWith(DOWNLOAD_PREFIX)
                } ?: return null
            val sha = asset.str("digest")?.let { SHA_RE.find(it)?.groupValues?.get(1)?.lowercase() }
            return AppRelease(
                version = tag.removePrefix("v"),
                tag = tag,
                apkUrl = asset.str("browser_download_url")!!,
                apkName = asset.str("name")!!,
                sha256 = sha,
                sizeBytes = asset["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                notes = root.str("body").orEmpty().take(1500),
            )
        }

        /** Returns >0 if [a] is newer than [b], <0 if older, 0 if equal/unparseable. */
        fun compareVersions(a: String, b: String): Int {
            fun parts(v: String): List<Int>? {
                val m = Regex("^v?(\\d+)\\.(\\d+)(?:\\.(\\d+))?").find(v.trim()) ?: return null
                return listOf(
                    m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(),
                    m.groupValues[3].ifEmpty { "0" }.toInt(),
                )
            }
            val pa = parts(a) ?: return 0
            val pb = parts(b) ?: return 0
            for (i in 0..2) {
                if (pa[i] != pb[i]) return pa[i].compareTo(pb[i])
            }
            return 0
        }

        fun isNewer(remote: String, current: String): Boolean = compareVersions(remote, current) > 0
    }
}

/** Receives PackageInstaller results and launches Android's confirmation screen. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (confirm != null) context.startActivity(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val msg = if (status == PackageInstaller.STATUS_FAILURE_CONFLICT ||
                    status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
                ) {
                    "Update failed: this copy was signed with a different key. Uninstall Kompanion once and install the new APK."
                } else {
                    "Update failed: $detail"
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.kompanion.app.UPDATE_INSTALL_STATUS"
    }
}
