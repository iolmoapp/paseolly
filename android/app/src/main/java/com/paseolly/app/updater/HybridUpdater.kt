package com.paseolly.app.updater

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.paseolly.app.BuildConfig
import com.paseolly.app.daemon.LocalPaseoDaemonManager
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

enum class UpdateTier {
    ON_PHONE,
    CORE_APK,
}

enum class UpdateActionKind {
    UP_TO_DATE,
    INSTALL_MISSING_PROVIDERS,
    ON_PHONE_UPDATE,
    APK_UPDATE_REQUIRED,
}

data class ProviderVersionInfo(
    val id: String,
    val label: String,
    val installedVersion: String,
    val latestVersion: String? = null,
    val tier: UpdateTier,
    val installed: Boolean = true,
    val installing: Boolean = false,
    val detail: String = "",
) {
    val hasUpdate: Boolean
        get() = installed && !latestVersion.isNullOrBlank() && latestVersion != installedVersion
}

data class UpdateCheckResult(
    val actionKind: UpdateActionKind = UpdateActionKind.UP_TO_DATE,
    val summary: String = "Core runtime pre-installed; 6 AI providers auto-install & update on-phone",
    val providers: List<ProviderVersionInfo> = emptyList(),
    val installedAppVersion: String = BuildConfig.VERSION_NAME,
    val latestReleaseTag: String = "",
    val latestReleaseNotes: String = "",
    val apkDownloadUrl: String = "",
    val onPhoneOutdatedIds: List<String> = emptyList(),
    val missingProviderIds: List<String> = emptyList(),
    val checking: Boolean = false,
    val updating: Boolean = false,
    val progressPercent: Int = -1,
    val error: String = "",
)

data class ProviderInstallOutcome(
    val installedCount: Int,
    val installedSummary: List<String>,
    val failedSummary: List<String>,
)

data class LocalVoiceState(
    val installed: Boolean = false,
    val version: String = "",
    val busy: Boolean = false,
    val progressPercent: Int = -1,
    val detail: String = "",
    val error: String = "",
)

/**
 * 2-Tier Hybrid Installer & Auto-Updater for Paseolly:
 *  - Tier 1 (On-Phone): All 6 AI providers (`gem`, `claude`, `pi`, `opencode`+`bun`, `codex`, `agy`)
 *    plus `antigravitly` auto-install on first open and auto-update directly inside `filesDir` via
 *    `scripts/manage-providers.mjs` (zero 400 MB APK!).
 *  - Tier 2 (Core APK): GitHub Actions builds a lean (~80 MB) signed APK ONLY when core runtime
 *    binaries (`paseo`, `nodejs-lts`, `git`, `ripgrep`, `xz-utils`) update.
 */
class HybridUpdater(
    private val context: Context,
    private val daemon: LocalPaseoDaemonManager,
) {
    fun loadInstalledProviders(
        activeId: String? = null,
        activeStep: String = "",
        latestMap: Map<String, String> = emptyMap(),
    ): List<ProviderVersionInfo> {
        val bundled = readBundledVersionsJson()
        val overrides = readOverridesVersionsJson()
        val nativeObj = bundled.optJSONObject("native") ?: JSONObject()
        val jsObj = bundled.optJSONObject("js") ?: JSONObject()

        fun providerRow(id: String, label: String): ProviderVersionInfo {
            val ok = isProviderInstalledOnDisk(id)
            val ver = if (ok) overrides.optString(id, "installed").trim().ifBlank { "installed" } else "Not installed"
            val isAct = activeId == id
            return ProviderVersionInfo(
                id = id,
                label = label,
                installedVersion = ver,
                latestVersion = latestMap[id]?.ifBlank { null },
                tier = UpdateTier.ON_PHONE,
                installed = ok,
                installing = isAct,
                detail = if (isAct) activeStep else "",
            )
        }

        val antigravitlyOverride = File(daemon.overridesDir, "plugins/antigravitly/paseo-plugin.json").exists()
        val antigravitlyVer = if (antigravitlyOverride) {
            overrides.optString("antigravitly", "updated").trim().ifBlank { "updated" }
        } else {
            jsObj.optString("antigravitly", "bundled").trim().ifBlank { "bundled" }
        }

        return listOf(
            ProviderVersionInfo(
                id = "paseo",
                label = "Paseo Core",
                installedVersion = nativeObj.optString("paseo", "bundled"),
                tier = UpdateTier.CORE_APK,
                installed = true,
            ),
            providerRow("claude", "Claude Code"),
            providerRow("codex", "Codex CLI"),
            providerRow("opencode", "OpenCode"),
            providerRow("agy", "Antigravity (agy)"),
            providerRow("pi", "Pi Agent"),
            providerRow("gem", "Gem CLI"),
            ProviderVersionInfo(
                id = "antigravitly",
                label = "Antigravitly Plugin",
                installedVersion = antigravitlyVer,
                latestVersion = latestMap["antigravitly"]?.ifBlank { null },
                tier = UpdateTier.ON_PHONE,
                installed = true,
                installing = activeId == "antigravitly",
                detail = if (activeId == "antigravitly") activeStep else "",
            ),
        )
    }

    fun missingProviderIds(): List<String> =
        ON_PHONE_PROVIDER_IDS.filter { !isProviderInstalledOnDisk(it) }

    fun isProviderInstalledOnDisk(id: String): Boolean {
        val bin = File(daemon.overridesBinDir, id)
        return when (id) {
            "gem" -> bin.exists() && File(daemon.overridesDir, "providers/gem/bin/gem.mjs").exists()
            "claude" -> bin.exists() && File(daemon.overridesDir, "providers/claude/cli.js").exists()
            "pi" -> bin.exists() && File(
                daemon.overridesDir,
                "providers/pi/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js",
            ).exists()
            "opencode" -> bin.exists() &&
                File(daemon.overridesBinDir, "bun").exists() &&
                File(daemon.overridesDir, "providers/opencode/index.js").exists()
            "codex" -> bin.exists()
            "agy" -> bin.exists()
            "antigravitly" -> File(daemon.overridesDir, "plugins/antigravitly/paseo-plugin.json").exists() ||
                File(daemon.daemonDir, "plugins/antigravitly/paseo-plugin.json").exists()
            else -> false
        }
    }

    fun checkForUpdates(): UpdateCheckResult {
        daemon.ensureRuntimeReadySync()

        // 1. Check GitHub Release (Core Runtime APK Tier)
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

        // 2. Check all 6 on-phone providers + antigravitly via manage-providers.mjs
        val latestMap = HashMap<String, String>()
        var checkJson: JSONObject? = null
        runCatching {
            runProviderManager(listOf("check")) { ev ->
                if (ev.has("latest")) checkJson = ev
            }
        }
        val latestObj = checkJson?.optJSONObject("latest")
        if (latestObj != null) {
            val keys = latestObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                latestMap[k] = latestObj.optString(k, "").trim()
            }
        }

        val enriched = loadInstalledProviders(latestMap = latestMap)
        val missing = enriched.filter { it.tier == UpdateTier.ON_PHONE && !it.installed }.map { it.id }
        val outdated = enriched.filter { it.tier == UpdateTier.ON_PHONE && it.hasUpdate }.map { it.id }
        val actionKind = decideUpdateAction(
            installedAppVersion = BuildConfig.VERSION_NAME,
            latestReleaseTag = latestTag,
            apkDownloadUrl = apkUrl,
            missingProviderIds = missing,
            onPhoneOutdatedIds = outdated,
        )

        val summary = when (actionKind) {
            UpdateActionKind.APK_UPDATE_REQUIRED ->
                "Core APK update $latestTag available (Node/Git/Paseo runtime updated)"
            UpdateActionKind.INSTALL_MISSING_PROVIDERS ->
                "${missing.size} provider(s) not installed yet: ${missing.joinToString(", ")}"
            UpdateActionKind.ON_PHONE_UPDATE ->
                "On-phone update ready: ${outdated.joinToString(", ")} (no APK needed)"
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
            onPhoneOutdatedIds = outdated,
            missingProviderIds = missing,
        )
    }

    fun installOrUpdateProviders(
        targetIds: List<String>,
        onProgress: (activeId: String?, step: String, pct: Int) -> Unit,
    ): ProviderInstallOutcome {
        daemon.ensureRuntimeReadySync()
        val ids = targetIds.ifEmpty { missingProviderIds() }
        if (ids.isEmpty()) {
            return ProviderInstallOutcome(0, emptyList(), emptyList())
        }

        val installedList = ArrayList<String>()
        val failedList = ArrayList<String>()
        runProviderManager(listOf("install") + ids) { ev ->
            when (ev.optString("type")) {
                "progress" -> {
                    val id = ev.optString("id", "").ifBlank { null }
                    val step = ev.optString("step", "Installing…")
                    val pct = ev.optInt("pct", -1)
                    onProgress(id, step, pct)
                }
                "done" -> {
                    val id = ev.optString("id", "")
                    val ver = ev.optString("version", "ok")
                    if (id.isNotBlank()) {
                        installedList.add("$id ($ver)")
                        daemon.refreshProviderLinks()
                        onProgress(null, "Installed $id ($ver)", 100)
                    }
                }
                "error" -> {
                    val id = ev.optString("id", "")
                    val err = ev.optString("error", "failed")
                    if (id.isNotBlank()) {
                        failedList.add("$id: ${err.take(60)}")
                        daemon.appendLog("Provider $id install failed: $err")
                    }
                }
            }
        }
        daemon.refreshProviderLinks()
        return ProviderInstallOutcome(
            installedCount = installedList.size,
            installedSummary = installedList,
            failedSummary = failedList,
        )
    }

    fun loadLocalVoiceState(
        busy: Boolean = false,
        progressPercent: Int = -1,
        detail: String = "",
        error: String = "",
    ): LocalVoiceState {
        val installed = daemon.isLocalVoiceInstalled()
        val overrides = readOverridesVersionsJson()
        val ver = if (installed) {
            overrides.optString("local-voice", "1.13.8").trim().ifBlank { "1.13.8" }
        } else {
            ""
        }
        return LocalVoiceState(
            installed = installed,
            version = ver,
            busy = busy,
            progressPercent = progressPercent,
            detail = detail,
            error = error,
        )
    }

    fun installLocalVoice(
        onProgress: (step: String, pct: Int) -> Unit,
    ): String {
        daemon.ensureRuntimeReadySync()
        var installedVer = ""
        var failureMsg = ""
        runProviderManager(listOf("install", "local-voice")) { ev ->
            when (ev.optString("type")) {
                "progress" -> {
                    val step = ev.optString("step", "Installing Local Voice…")
                    val pct = ev.optInt("pct", -1)
                    onProgress(step, pct)
                }
                "done" -> {
                    installedVer = ev.optString("version", "1.13.8").trim().ifBlank { "1.13.8" }
                    daemon.refreshProviderLinks()
                    onProgress("Local Voice v$installedVer ready", 100)
                }
                "error" -> {
                    failureMsg = ev.optString("error", "Local Voice install failed")
                }
            }
        }
        daemon.refreshProviderLinks()
        if (failureMsg.isNotBlank()) {
            throw IllegalStateException(failureMsg)
        }
        if (!daemon.isLocalVoiceInstalled()) {
            throw IllegalStateException("Local Voice files missing after installation")
        }
        return installedVer.ifBlank { loadLocalVoiceState().version.ifBlank { "1.13.8" } }
    }

    fun removeLocalVoice() {
        daemon.ensureRuntimeReadySync()
        runProviderManager(listOf("remove", "local-voice")) { }
        daemon.refreshProviderLinks()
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

    private fun runProviderManager(args: List<String>, onEvent: (JSONObject) -> Unit) {
        val nodeBin = File(daemon.nativeLibDir, "libnode_bin.so")
        val script = File(daemon.daemonDir, "scripts/manage-providers.mjs")
        if (!nodeBin.exists() || !script.exists()) {
            throw IllegalStateException("Core runtime or manage-providers.mjs missing")
        }
        val pb = ProcessBuilder(listOf(nodeBin.absolutePath, script.absolutePath) + args)
        pb.directory(daemon.workspaceDir)
        daemon.applyDaemonEnvironment(pb.environment())
        pb.redirectErrorStream(false)
        val proc = pb.start()
        val stderrBuf = StringBuilder()
        val errThread = Thread {
            runCatching {
                BufferedReader(InputStreamReader(proc.errorStream)).use { br ->
                    var l: String?
                    while (br.readLine().also { l = it } != null) {
                        if (stderrBuf.length < 1500) stderrBuf.append(l).append('\n')
                    }
                }
            }
        }.apply { start() }

        BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
            var line: String?
            while (br.readLine().also { line = it } != null) {
                val trimmed = line?.trim().orEmpty()
                if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                    runCatching { JSONObject(trimmed) }.onSuccess(onEvent)
                } else if (trimmed.isNotEmpty()) {
                    daemon.appendLog("providers: $trimmed")
                }
            }
        }
        val code = proc.waitFor()
        runCatching { errThread.join(1000L) }
        if (code != 0 && stderrBuf.isNotEmpty()) {
            val cleaned = stderrBuf.toString().trim()
                .replace(Regex("/data/app/[^\\s:]+/lib/arm64/"), "")
                .replace(Regex("\\s+"), " ")
            throw IllegalStateException("manage-providers exited $code: ${cleaned.take(180)}")
        }
    }

    private fun readBundledVersionsJson(): JSONObject = runCatching {
        context.assets.open("paseo-daemon/bundled-versions.json").bufferedReader().use { JSONObject(it.readText()) }
    }.getOrElse { JSONObject() }

    private fun readOverridesVersionsJson(): JSONObject {
        val f = File(daemon.overridesDir, "versions.json")
        if (!f.exists()) return JSONObject()
        return runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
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
        val ON_PHONE_PROVIDER_IDS = listOf("gem", "claude", "pi", "opencode", "codex", "agy")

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
         * Decides between Core APK update (only when core runtime changed), installing missing
         * on-phone harnesses, updating on-phone harnesses/plugins, or UP_TO_DATE.
         */
        fun decideUpdateAction(
            installedAppVersion: String,
            latestReleaseTag: String,
            apkDownloadUrl: String,
            missingProviderIds: List<String>,
            onPhoneOutdatedIds: List<String>,
        ): UpdateActionKind {
            if (latestReleaseTag.isNotBlank() &&
                apkDownloadUrl.isNotBlank() &&
                compareSemver(latestReleaseTag, installedAppVersion) > 0
            ) {
                return UpdateActionKind.APK_UPDATE_REQUIRED
            }
            if (missingProviderIds.isNotEmpty()) {
                return UpdateActionKind.INSTALL_MISSING_PROVIDERS
            }
            if (onPhoneOutdatedIds.isNotEmpty()) {
                return UpdateActionKind.ON_PHONE_UPDATE
            }
            return UpdateActionKind.UP_TO_DATE
        }
    }
}
