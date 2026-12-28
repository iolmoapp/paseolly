package com.paseolly.app.updater

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.paseolly.app.BuildConfig
import com.paseolly.app.daemon.LocalPaseoDaemonManager
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

enum class UpdateTier {
    JS_IN_APP,
    NATIVE_APK,
}

enum class UpdateActionKind {
    UP_TO_DATE,
    JS_ONLY_UPDATE,
    APK_UPDATE_REQUIRED,
}

data class ProviderVersionInfo(
    val id: String,
    val label: String,
    val installedVersion: String,
    val latestVersion: String? = null,
    val tier: UpdateTier,
    val overriddenOnDevice: Boolean = false,
) {
    val hasUpdate: Boolean
        get() = !latestVersion.isNullOrBlank() && latestVersion != installedVersion
}

data class UpdateCheckResult(
    val actionKind: UpdateActionKind = UpdateActionKind.UP_TO_DATE,
    val summary: String = "Tap Check Updates to inspect all 6 providers",
    val providers: List<ProviderVersionInfo> = emptyList(),
    val installedAppVersion: String = BuildConfig.VERSION_NAME,
    val latestReleaseTag: String = "",
    val latestReleaseNotes: String = "",
    val apkDownloadUrl: String = "",
    val jsOutdatedIds: List<String> = emptyList(),
    val checking: Boolean = false,
    val updating: Boolean = false,
    val progressPercent: Int = -1,
    val error: String = "",
)

/**
 * 2-Tier Hybrid Auto-Updater for Paseolly:
 *  - Tier 1 (In-App JS): checks npm & GitHub for `pi`, `gem`, and `antigravitly`, installing
 *    them directly into writable `filesDir/paseo-daemon-overrides/` without rebuilding/downloading an APK.
 *  - Tier 2 (Native APK): checks GitHub Releases (`iolmoapp/paseolly`) which GitHub Actions ONLY
 *    builds when a native ARM64 binary (`agy`, `codex`, `opencode`, `bun`, `node`, `paseo`) updates,
 *    downloading and triggering Android's in-place package installer.
 */
class HybridUpdater(
    private val context: Context,
    private val daemon: LocalPaseoDaemonManager,
) {
    fun loadInstalledProviders(): List<ProviderVersionInfo> {
        val bundled = readBundledVersionsJson()
        val overrides = readOverridesVersionsJson()
        val nativeObj = bundled.optJSONObject("native") ?: JSONObject()
        val jsObj = bundled.optJSONObject("js") ?: JSONObject()

        fun jsVer(key: String): Pair<String, Boolean> {
            val ovr = overrides.optString(key, "").trim()
            if (ovr.isNotEmpty()) return ovr to true
            return jsObj.optString(key, "bundled").trim().ifBlank { "bundled" } to false
        }

        val (piVer, piOvr) = jsVer("pi")
        val (gemVer, gemOvr) = jsVer("gem")
        val (agyPluginVer, agyPluginOvr) = jsVer("antigravitly")
        val claudeVer = jsObj.optString("claude", "2.1.112")

        return listOf(
            ProviderVersionInfo("paseo", "Paseo Server", nativeObj.optString("paseo", "bundled"), tier = UpdateTier.NATIVE_APK),
            ProviderVersionInfo("claude", "Claude Code", claudeVer, tier = UpdateTier.NATIVE_APK),
            ProviderVersionInfo("codex", "Codex CLI", nativeObj.optString("codex", "bundled"), tier = UpdateTier.NATIVE_APK),
            ProviderVersionInfo("opencode", "OpenCode", nativeObj.optString("opencode", "bundled"), tier = UpdateTier.NATIVE_APK),
            ProviderVersionInfo("agy", "Antigravity (agy)", nativeObj.optString("agy", "bundled"), tier = UpdateTier.NATIVE_APK),
            ProviderVersionInfo("pi", "Pi Agent", piVer, tier = UpdateTier.JS_IN_APP, overriddenOnDevice = piOvr),
            ProviderVersionInfo("gem", "Gem CLI", gemVer, tier = UpdateTier.JS_IN_APP, overriddenOnDevice = gemOvr),
            ProviderVersionInfo("antigravitly", "Antigravitly Plugin", agyPluginVer, tier = UpdateTier.JS_IN_APP, overriddenOnDevice = agyPluginOvr),
        )
    }

    fun checkForUpdates(): UpdateCheckResult {
        val installed = loadInstalledProviders()

        // 1. Check latest GitHub Release (Native APK Tier)
        var latestTag = ""
        var releaseNotes = ""
        var apkUrl = ""
        runCatching {
            val rel = JSONObject(httpGetText(GITHUB_LATEST_RELEASE_API))
            latestTag = rel.optString("tag_name", "").trim()
            releaseNotes = rel.optString("body", "").trim()
            val assets = rel.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", "").trim()
                        break
                    }
                }
            }
        }

        // 2. Check live JS Tier versions (Pi on npm, Gem & Antigravitly on GitHub main)
        val latestPi = runCatching {
            JSONObject(httpGetText(NPM_PI_LATEST_URL)).optString("version", "").trim()
        }.getOrDefault("")
        val latestGem = runCatching {
            JSONObject(httpGetText(GITHUB_GEM_PKG_URL)).optString("version", "").trim()
        }.getOrDefault("")
        val latestAntigravitly = runCatching {
            JSONObject(httpGetText(GITHUB_ANTIGRAVITLY_PKG_URL)).optString("version", "").trim()
        }.getOrDefault("")

        val enriched = installed.map { p ->
            when (p.id) {
                "pi" -> p.copy(latestVersion = latestPi.ifBlank { null })
                "gem" -> p.copy(latestVersion = latestGem.ifBlank { null })
                "antigravitly" -> p.copy(latestVersion = latestAntigravitly.ifBlank { null })
                else -> p
            }
        }

        val jsOutdated = enriched.filter { it.tier == UpdateTier.JS_IN_APP && it.hasUpdate }.map { it.id }
        val actionKind = decideUpdateAction(
            installedAppVersion = BuildConfig.VERSION_NAME,
            latestReleaseTag = latestTag,
            apkDownloadUrl = apkUrl,
            jsOutdatedIds = jsOutdated,
        )

        val summary = when (actionKind) {
            UpdateActionKind.APK_UPDATE_REQUIRED ->
                "New APK $latestTag available (native providers updated)"
            UpdateActionKind.JS_ONLY_UPDATE ->
                "On-phone JS update ready: ${jsOutdated.joinToString(", ")} (no APK needed)"
            UpdateActionKind.UP_TO_DATE ->
                "All 6 providers & Paseolly v${BuildConfig.VERSION_NAME} are up to date"
        }

        return UpdateCheckResult(
            actionKind = actionKind,
            summary = summary,
            providers = enriched,
            installedAppVersion = BuildConfig.VERSION_NAME,
            latestReleaseTag = latestTag,
            latestReleaseNotes = releaseNotes,
            apkDownloadUrl = apkUrl,
            jsOutdatedIds = jsOutdated,
        )
    }

    /**
     * Installs latest pure-JS providers (`pi`, `gem`, `antigravitly`) directly into writable
     * `filesDir/paseo-daemon-overrides/` on-device without needing any APK rebuild.
     */
    fun applyJsUpdates(
        targetIds: List<String>,
        onProgress: (String) -> Unit,
    ): List<String> {
        daemon.ensureRuntimeReadySync()
        val updated = ArrayList<String>()
        val versions = readOverridesVersionsJson()

        if ("pi" in targetIds) {
            onProgress("Updating Pi Agent via npm…")
            val newVer = updatePiViaNpm()
            versions.put("pi", newVer)
            updated.add("Pi ($newVer)")
        }
        if ("gem" in targetIds) {
            onProgress("Updating Gem CLI from GitHub…")
            val newVer = updateGithubRepoTarball(
                tarballUrl = GITHUB_GEM_TARBALL_URL,
                targetDir = File(daemon.overridesDir, "providers/gem"),
                verifyFile = "bin/gem.mjs",
            )
            versions.put("gem", newVer)
            updated.add("Gem ($newVer)")
        }
        if ("antigravitly" in targetIds) {
            onProgress("Updating Antigravitly plugin from GitHub…")
            val newVer = updateGithubRepoTarball(
                tarballUrl = GITHUB_ANTIGRAVITLY_TARBALL_URL,
                targetDir = File(daemon.overridesDir, "plugins/antigravitly"),
                verifyFile = "paseo-plugin.json",
            )
            versions.put("antigravitly", newVer)
            updated.add("Antigravitly ($newVer)")
        }

        saveOverridesVersionsJson(versions)
        return updated
    }

    fun downloadApkForInstall(
        downloadUrl: String,
        onProgressPercent: (Int) -> Unit,
    ): Intent {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val tmpFile = File(updatesDir, "paseolly-update.apk.tmp")
        val finalFile = File(updatesDir, "paseolly-update.apk")
        tmpFile.delete()

        val conn = openHttpGet(downloadUrl)
        try {
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        downloaded += n
                        if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgressPercent(pct)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }

        if (tmpFile.length() < 100_000L) {
            tmpFile.delete()
            throw IllegalStateException("Downloaded APK is unexpectedly small")
        }
        finalFile.delete()
        if (!tmpFile.renameTo(finalFile)) {
            tmpFile.copyTo(finalFile, overwrite = true)
            tmpFile.delete()
        }

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", finalFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun updatePiViaNpm(): String {
        val staging = File(daemon.tmpDir, "pi-update-stage")
        staging.deleteRecursively()
        staging.mkdirs()
        File(staging, "package.json").writeText(
            """{"name":"paseolly-pi-live","private":true,"dependencies":{"@mariozechner/pi-coding-agent":"latest"}}""",
        )
        val npmBin = File(daemon.nativeLibDir, "libnpm_bin.so")
        val pb = ProcessBuilder(
            npmBin.absolutePath,
            "install",
            "--omit=dev",
            "--omit=optional",
            "--ignore-scripts",
            "--no-audit",
            "--no-fund",
        )
        pb.directory(staging)
        daemon.applyDaemonEnvironment(pb.environment())
        pb.redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        val cli = File(staging, "node_modules/@mariozechner/pi-coding-agent/dist/cli.js")
        if (code != 0 || !cli.exists()) {
            staging.deleteRecursively()
            throw IllegalStateException("npm update for Pi failed ($code): ${out.takeLast(180)}")
        }
        val pkgJson = JSONObject(File(staging, "node_modules/@mariozechner/pi-coding-agent/package.json").readText())
        val ver = pkgJson.optString("version", "latest")
        val target = File(daemon.overridesDir, "providers/pi")
        target.parentFile?.mkdirs()
        target.deleteRecursively()
        if (!staging.renameTo(target)) {
            staging.copyRecursively(target, overwrite = true)
            staging.deleteRecursively()
        }
        return ver
    }

    private fun updateGithubRepoTarball(
        tarballUrl: String,
        targetDir: File,
        verifyFile: String,
    ): String {
        val staging = File(daemon.tmpDir, "gh-stage-${System.currentTimeMillis()}")
        staging.deleteRecursively()
        staging.mkdirs()
        val conn = openHttpGet(tarballUrl)
        try {
            GZIPInputStream(BufferedInputStream(conn.inputStream, 65536)).use { gz ->
                LocalPaseoDaemonManager.extractTar(gz, staging, stripComponents = 1)
            }
        } finally {
            conn.disconnect()
        }
        if (!File(staging, verifyFile).exists()) {
            staging.deleteRecursively()
            throw IllegalStateException("Archive missing $verifyFile")
        }
        val ver = runCatching {
            JSONObject(File(staging, "package.json").readText()).optString("version", "latest")
        }.getOrDefault("latest")
        targetDir.parentFile?.mkdirs()
        targetDir.deleteRecursively()
        if (!staging.renameTo(targetDir)) {
            staging.copyRecursively(targetDir, overwrite = true)
            staging.deleteRecursively()
        }
        return ver
    }

    private fun readBundledVersionsJson(): JSONObject = runCatching {
        context.assets.open("paseo-daemon/bundled-versions.json").bufferedReader().use { JSONObject(it.readText()) }
    }.getOrElse { JSONObject() }

    private fun readOverridesVersionsJson(): JSONObject {
        val f = File(daemon.overridesDir, "versions.json")
        if (!f.exists()) return JSONObject()
        return runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
    }

    private fun saveOverridesVersionsJson(obj: JSONObject) {
        daemon.overridesDir.mkdirs()
        File(daemon.overridesDir, "versions.json").writeText(obj.toString(2) + "\n")
    }

    private fun openHttpGet(urlStr: String): HttpURLConnection {
        var current = urlStr
        repeat(5) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "Paseolly/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", "application/vnd.github+json, application/json, */*")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirect without Location ($code)")
                current = loc
            } else if (code in 200..299) {
                return conn
            } else {
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText()?.take(160) }.getOrNull().orEmpty()
                conn.disconnect()
                throw IllegalStateException("HTTP $code from $current: $err")
            }
        }
        throw IllegalStateException("Too many redirects fetching $urlStr")
    }

    private fun httpGetText(urlStr: String): String {
        val conn = openHttpGet(urlStr)
        return try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val GITHUB_REPO = "iolmoapp/paseolly"
        const val GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
        const val NPM_PI_LATEST_URL = "https://registry.npmjs.org/@mariozechner/pi-coding-agent/latest"
        const val GITHUB_GEM_PKG_URL = "https://raw.githubusercontent.com/iolmoapp/gem/main/package.json"
        const val GITHUB_GEM_TARBALL_URL = "https://codeload.github.com/iolmoapp/gem/tar.gz/refs/heads/main"
        const val GITHUB_ANTIGRAVITLY_PKG_URL = "https://raw.githubusercontent.com/iolmoapp/antigravitly/main/package.json"
        const val GITHUB_ANTIGRAVITLY_TARBALL_URL = "https://codeload.github.com/iolmoapp/antigravitly/tar.gz/refs/heads/main"

        /** Returns >0 if a > b, <0 if a < b, 0 if equal (strips leading 'v' and pre-release suffix). */
        fun compareSemver(a: String, b: String): Int {
            fun parse(s: String): List<Int> = s.trim()
                .removePrefix("v")
                .substringBefore('-')
                .split('.')
                .map { it.toIntOrNull() ?: 0 }
            val pa = parse(a)
            val pb = parse(b)
            val len = maxOf(pa.size, pb.size)
            for (i in 0 until len) {
                val va = pa.getOrElse(i) { 0 }
                val vb = pb.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }

        /**
         * Decides between APK update (native tier changed), fast on-phone JS update (only JS tier changed),
         * or UP_TO_DATE.
         */
        fun decideUpdateAction(
            installedAppVersion: String,
            latestReleaseTag: String,
            apkDownloadUrl: String,
            jsOutdatedIds: List<String>,
        ): UpdateActionKind {
            if (latestReleaseTag.isNotBlank() &&
                apkDownloadUrl.isNotBlank() &&
                compareSemver(latestReleaseTag, installedAppVersion) > 0
            ) {
                return UpdateActionKind.APK_UPDATE_REQUIRED
            }
            if (jsOutdatedIds.isNotEmpty()) {
                return UpdateActionKind.JS_ONLY_UPDATE
            }
            return UpdateActionKind.UP_TO_DATE
        }
    }
}
