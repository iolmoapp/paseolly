package com.paseolly.app.daemon

import android.content.Context
import android.os.Process as AndroidProcess
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.paseolly.app.config.PaseollySettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

enum class LocalDaemonState {
    STOPPED,
    EXTRACTING,
    STARTING,
    RUNNING,
    ERROR,
}

data class AccessDeviceInfo(
    val id: String,
    val label: String,
    val clientType: String,
    val lastUsedAt: String,
)

data class AccessInvitationInfo(
    val id: String,
    val kind: String,
    val target: String,
    val expiresAt: String,
)

data class AccessAccountInfo(
    val id: String,
    val label: String,
    val role: String,
    val service: Boolean = false,
    val devices: List<AccessDeviceInfo>,
)

data class AccessSnapshot(
    val loaded: Boolean = false,
    val mode: String = "open",
    val relayRequiresAuth: Boolean = false,
    val ownerLabel: String = "Owner",
    val accounts: List<AccessAccountInfo> = emptyList(),
    val invitations: List<AccessInvitationInfo> = emptyList(),
    val error: String = "",
) {
    val accessControlOn: Boolean get() = mode == "protected"
    val ownerAccount: AccessAccountInfo? get() = accounts.firstOrNull { it.id == "owner" } ?: accounts.firstOrNull { !it.service }
    val otherAccounts: List<AccessAccountInfo>
        get() = accounts.filter { it.id != (ownerAccount?.id ?: "owner") && !it.service && it.role != "service" }
}

data class CreatedInviteResult(
    val invitationId: String,
    val token: String,
    val expiresAt: String,
    val appUrl: String,
    val relayUri: String,
)

data class LocalDaemonStatus(
    val state: LocalDaemonState = LocalDaemonState.STOPPED,
    val detail: String = "Stopped",
    val hostName: String = PaseollySettingsStore.DEFAULT_HOST_NAME,
    val listenAddress: String = LocalPaseoDaemonManager.LISTEN_ADDR,
    val password: String = "",
    val relayEnabled: Boolean = false,
    val pairingUrl: String = "",
    val pid: Long = -1L,
    val recentLogs: List<String> = emptyList(),
)

/**
 * Runs a full native ARM64 `@getpaseo/server` daemon directly on Android inside Paseolly.
 *
 * Pre-installs all 6 providers (Claude, Codex, OpenCode, Pi, Antigravity `agy`, Gem CLI) +
 * Antigravitly plugin, supports live hostname renaming (`$PASEO_HOME/host-name.txt`), optional
 * passwordless mode (`127.0.0.1:6767`), and writable JS overrides (`paseo-daemon-overrides/`)
 * so pure-JS providers (`pi`, `gem`, `antigravitly`) update directly on-device in seconds.
 */
class LocalPaseoDaemonManager(
    private val context: Context,
    private val store: PaseollySettingsStore,
    private val onStatusChanged: (LocalDaemonStatus) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
    val daemonDir = File(context.filesDir, "paseo-daemon")
    val computerlyDir = File(context.filesDir, "computerly")
    val overridesDir = File(context.filesDir, "paseo-daemon-overrides")
    val overridesBinDir = File(overridesDir, "bin")
    val overridesNodeModulesDir = File(overridesDir, "node_modules")
    val sherpaNativeDir = File(overridesNodeModulesDir, "sherpa-onnx-android-arm64")
    val binDir = File(daemonDir, "bin")
    private val gitCoreDir = File(daemonDir, "git-core")
    val paseoHomeDir = File(context.filesDir, "paseo-home")
    val userHomeDir = File(context.filesDir, "paseo-user-home")
    private val localBinDir = File(userHomeDir, ".local/bin")
    private val localShareDir = File(userHomeDir, ".local/share")
    val workspaceDir = File(context.filesDir, "workspace")
    val tmpDir = File(context.cacheDir, "paseo-tmp")

    private val logLines = ArrayDeque<String>(MAX_LOG_LINES)
    @Volatile private var process: Process? = null
    @Volatile private var wantRunning = false
    @Volatile private var relayEnabledFlag = false
    @Volatile private var hostNameValue = PaseollySettingsStore.DEFAULT_HOST_NAME
    @Volatile private var currentStatus = LocalDaemonStatus()
    private val lifecycleGen = AtomicLong(0L)
    private var supervisorJob: Job? = null
    private var stopJob: Job? = null

    fun currentStatus(): LocalDaemonStatus = currentStatus
    fun isRunning(): Boolean = currentStatus.state == LocalDaemonState.RUNNING
    fun isWantRunning(): Boolean = wantRunning

    fun isLocalVoiceInstalled(): Boolean {
        val coreOk = File(sherpaNativeDir, "sherpa-onnx.node").exists() &&
            File(sherpaNativeDir, "libsherpa-onnx-c-api.so").exists() &&
            File(sherpaNativeDir, "libonnxruntime.so").exists() &&
            File(overridesNodeModulesDir, "sherpa-onnx-node/package.json").exists()
        if (!coreOk) return false
        val expectedVer = runCatching {
            File(daemonDir, "native/sherpa-onnx-android-arm64/version.txt").readText().trim()
        }.getOrNull().orEmpty()
        if (expectedVer.isBlank()) return true
        val installedVer = runCatching {
            JSONObject(File(sherpaNativeDir, "package.json").readText()).optString("version", "").trim()
        }.getOrNull().orEmpty()
        return installedVer.isBlank() || installedVer == expectedVer
    }

    fun start(relayEnabled: Boolean, hostName: String = hostNameValue) {
        relayEnabledFlag = relayEnabled
        hostNameValue = hostName.trim().ifBlank { PaseollySettingsStore.DEFAULT_HOST_NAME }
        if (wantRunning && supervisorJob?.isActive == true && (currentStatus.state == LocalDaemonState.STARTING || currentStatus.state == LocalDaemonState.RUNNING)) {
            return
        }
        val gen = lifecycleGen.incrementAndGet()
        wantRunning = true
        val prevStop = stopJob
        supervisorJob?.cancel()
        supervisorJob = scope.launch {
            prevStop?.join()
            if (lifecycleGen.get() == gen && wantRunning) {
                destroyProcessTreeSync()
                runSupervisorLoop()
            }
        }
    }

    fun stop(onStopped: (() -> Unit)? = null) {
        val gen = lifecycleGen.incrementAndGet()
        wantRunning = false
        supervisorJob?.cancel()
        supervisorJob = null
        emitStatus(LocalDaemonState.STOPPED, "Stopped", pid = -1L)
        val prevStop = stopJob
        stopJob = scope.launch {
            prevStop?.join()
            if (lifecycleGen.get() == gen) {
                destroyProcessTreeSync()
            }
            onStopped?.invoke()
        }
    }

    fun restart(relayEnabled: Boolean = relayEnabledFlag, hostName: String = hostNameValue) {
        relayEnabledFlag = relayEnabled
        hostNameValue = hostName.trim().ifBlank { PaseollySettingsStore.DEFAULT_HOST_NAME }
        val gen = lifecycleGen.incrementAndGet()
        wantRunning = true
        val prevStop = stopJob
        supervisorJob?.cancel()
        supervisorJob = scope.launch {
            prevStop?.join()
            if (lifecycleGen.get() == gen && wantRunning) {
                destroyProcessTreeSync()
                delay(250L)
                if (lifecycleGen.get() == gen && wantRunning) {
                    runSupervisorLoop()
                }
            }
        }
    }

    fun setHostName(name: String) {
        val clean = name.trim().ifBlank { PaseollySettingsStore.DEFAULT_HOST_NAME }
        val changed = clean != hostNameValue
        hostNameValue = clean
        store.setHostName(clean)
        scope.launch {
            runCatching { writeHostNameFile() }
            if (changed && wantRunning) {
                appendLog("Renamed Paseo daemon hostname -> $clean; restarting daemon")
                restart(relayEnabledFlag, clean)
            } else {
                emitStatus(currentStatus.state, currentStatus.detail, hostName = clean)
            }
        }
    }

    fun setPassword(password: String) {
        val clean = password.trim()
        store.setPassword(clean)
        scope.launch {
            runCatching {
                val hash = ensureBcryptHash(clean)
                writeOrUpdateConfigJson(hash, relayEnabledFlag)
            }
            if (wantRunning) {
                appendLog(
                    if (clean.isEmpty()) {
                        "Cleared daemon password (open on $LISTEN_ADDR); restarting"
                    } else {
                        "Updated daemon password; restarting"
                    },
                )
                restart(relayEnabledFlag, hostNameValue)
            } else {
                emitStatus(currentStatus.state, currentStatus.detail, password = clean)
            }
        }
    }

    fun setRelayEnabled(enabled: Boolean) {
        relayEnabledFlag = enabled
        store.setRelayEnabled(enabled)
        scope.launch {
            runCatching {
                val pw = store.getPassword()
                val hash = ensureBcryptHash(pw)
                writeOrUpdateConfigJson(hash, enabled)
            }
            if (wantRunning) {
                restart(enabled, hostNameValue)
            } else {
                emitStatus(currentStatus.state, currentStatus.detail, relayEnabled = enabled)
            }
        }
    }

    fun fetchPairingLink(onResult: (String, String?) -> Unit) {
        scope.launch {
            val res = runCatching {
                ensureRuntimeReadySync()
                val nodeBin = File(nativeLibDir, "libnode_bin.so")
                val cliEntry = File(daemonDir, "node_modules/@getpaseo/cli/bin/paseo")
                if (!nodeBin.exists() || !cliEntry.exists()) {
                    throw IllegalStateException("Paseo runtime not ready yet")
                }

                // Ensure relay is enabled in config.json before generating the offer
                if (!relayEnabledFlag) {
                    relayEnabledFlag = true
                    store.setRelayEnabled(true)
                }
                val pw = store.getPassword()
                val hash = ensureBcryptHash(pw)
                writeOrUpdateConfigJson(hash, relayEnabled = true)

                // Attempt 1: Official CLI `paseo daemon pair --relay --json --home <paseoHome>`
                val cliUrl = runCatching {
                    val pb = ProcessBuilder(
                        nodeBin.absolutePath,
                        cliEntry.absolutePath,
                        "daemon",
                        "pair",
                        "--relay",
                        "--json",
                        "--home",
                        paseoHomeDir.absolutePath,
                    )
                    applyDaemonEnvironment(pb.environment())
                    val p = pb.start()
                    val out = p.inputStream.bufferedReader().readText().trim()
                    val errOut = p.errorStream.bufferedReader().readText().trim()
                    p.waitFor()
                    val url = extractPairingUrlFromOutput(out)
                    if (url.isBlank()) {
                        appendLog("CLI pair fallback (out=${out.take(100)} err=${errOut.take(120)})")
                    }
                    url
                }.getOrDefault("")

                if (cliUrl.isNotBlank()) return@runCatching cliUrl

                // Attempt 2: Direct offline offer generation from @getpaseo/server/pairing (immune to 1.5s WS race/auth)
                val directScript = """
                    import { generateLocalPairingOffer } from "@getpaseo/server/pairing";
                    import { readPersistedConfig, resolveConfigFromPersisted } from "@getpaseo/server/configuration";
                    const home = process.env.PASEO_HOME;
                    const cfg = resolveConfigFromPersisted(home, readPersistedConfig(home, { defaultsIfMissing: true }), { env: {} });
                    const offer = await generateLocalPairingOffer({
                      paseoHome: home,
                      relayEnabled: true,
                      relayEndpoint: cfg.relayEndpoint,
                      relayPublicEndpoint: cfg.relayPublicEndpoint,
                      relayUseTls: cfg.relayUseTls,
                      relayPublicUseTls: cfg.relayPublicUseTls,
                      relayRequireProtectedSecurity: cfg.relayRequireProtectedSecurity,
                      appBaseUrl: cfg.appBaseUrl,
                      includeQr: false,
                    });
                    process.stdout.write(JSON.stringify({ url: offer.url || "" }));
                """.trimIndent()
                val pb2 = ProcessBuilder(nodeBin.absolutePath, "--input-type=module", "-e", directScript)
                pb2.directory(daemonDir)
                applyDaemonEnvironment(pb2.environment())
                val p2 = pb2.start()
                val out2 = p2.inputStream.bufferedReader().readText().trim()
                val err2 = p2.errorStream.bufferedReader().readText().trim()
                val code2 = p2.waitFor()
                val url2 = extractPairingUrlFromOutput(out2)
                if (url2.isBlank()) {
                    throw IllegalStateException(
                        "Pairing link failed (code=$code2): ${(err2.ifBlank { out2 }).take(180)}",
                    )
                }
                url2
            }
            res.onSuccess { url ->
                emitStatus(currentStatus.state, currentStatus.detail, relayEnabled = true, pairingUrl = url)
                onResult(url, null)
            }.onFailure { err ->
                appendLog("Pairing link error: ${err.message}")
                onResult("", err.message ?: "Failed generating pairing link")
            }
        }
    }

    fun fetchAccessSnapshot(onResult: (AccessSnapshot) -> Unit) {
        scope.launch {
            var lastErr: Throwable? = null
            for (attempt in 0..3) {
                val res = runCatching {
                    ensureRuntimeReadySync()
                    val statusJson = runPaseoAccessCliSync(listOf("status"))
                    val lsJson = runPaseoAccessCliSync(listOf("ls"))
                    parseAccessSnapshot(statusJson, lsJson)
                }
                if (res.isSuccess) {
                    onResult(res.getOrThrow())
                    return@launch
                }
                val err = res.exceptionOrNull()
                lastErr = err
                val msg = err?.message.orEmpty()
                val transient = msg.contains("503") ||
                    msg.contains("not ready", ignoreCase = true) ||
                    msg.contains("ENOENT") ||
                    msg.contains("DAEMON_NOT_READY")
                if (!transient || attempt == 3) break
                delay(2_000L)
            }
            appendLog("Access status error: ${lastErr?.message}")
            onResult(AccessSnapshot(loaded = false, error = lastErr?.message ?: "Failed reading access state"))
        }
    }

    fun setAccessControlEnabled(enabled: Boolean, onResult: (Boolean, String?) -> Unit) {
        scope.launch {
            val res = runCatching {
                ensureRuntimeReadySync()
                runPaseoAccessCliSync(listOf(if (enabled) "enable" else "disable"))
            }
            res.onSuccess {
                appendLog("Access control -> ${if (enabled) "protected" else "open"}")
                onResult(true, null)
            }.onFailure { err ->
                appendLog("Access toggle error: ${err.message}")
                onResult(false, err.message ?: "Failed changing access control")
            }
        }
    }

    fun createDeviceInvite(
        accountName: String? = null,
        role: String = "collaborator",
        expires: String = "24h",
        onResult: (CreatedInviteResult?, String?) -> Unit,
    ) {
        scope.launch {
            val res = runCatching {
                ensureRuntimeReadySync()
                val needEnableRelay = !relayEnabledFlag
                if (needEnableRelay) {
                    relayEnabledFlag = true
                    store.setRelayEnabled(true)
                    val hash = ensureBcryptHash(store.getPassword())
                    writeOrUpdateConfigJson(hash, relayEnabled = true)
                    if (wantRunning) {
                        restart(relayEnabled = true, hostName = hostNameValue)
                        var waited = 0
                        while (waited < 10_000 && !isPortOpen("127.0.0.1", LISTEN_PORT)) {
                            delay(300L)
                            waited += 300
                        }
                        delay(600L)
                    }
                }
                val args = ArrayList<String>().apply {
                    add("invite")
                    if (accountName.isNullOrBlank()) {
                        add("--add-device")
                        add("owner")
                    } else {
                        add("--account")
                        add(accountName.trim())
                        add("--role")
                        add(if (role == "owner") "owner" else "collaborator")
                    }
                    add("--expires")
                    add(expires)
                }
                val json = runPaseoAccessCliSync(args)
                parseCreatedInvite(json)
            }
            res.onSuccess { invite ->
                appendLog("Created invite ${invite.invitationId} (expires ${invite.expiresAt})")
                onResult(invite, null)
            }.onFailure { err ->
                appendLog("Create invite error: ${err.message}")
                onResult(null, err.message ?: "Failed creating invite")
            }
        }
    }

    fun revokeAccessTarget(targetId: String, onResult: (Boolean, String?) -> Unit) {
        scope.launch {
            val res = runCatching {
                ensureRuntimeReadySync()
                runPaseoAccessCliSync(listOf("revoke", targetId))
            }
            res.onSuccess {
                appendLog("Revoked access target $targetId")
                onResult(true, null)
            }.onFailure { err ->
                appendLog("Revoke error ($targetId): ${err.message}")
                onResult(false, err.message ?: "Failed revoking $targetId")
            }
        }
    }

    private fun runPaseoAccessCliSync(subArgs: List<String>): JSONObject {
        val nodeBin = File(nativeLibDir, "libnode_bin.so")
        val cliEntry = File(daemonDir, "node_modules/@getpaseo/cli/bin/paseo")
        if (!nodeBin.exists() || !cliEntry.exists()) {
            throw IllegalStateException("Paseo runtime not ready yet")
        }
        val cmd = ArrayList<String>().apply {
            add(nodeBin.absolutePath)
            add(cliEntry.absolutePath)
            add("access")
            addAll(subArgs)
            add("--json")
            add("--home")
            add(paseoHomeDir.absolutePath)
        }
        val pb = ProcessBuilder(cmd)
        pb.directory(daemonDir)
        applyDaemonEnvironment(pb.environment())
        val pw = store.getPassword().trim()
        if (pw.isNotEmpty()) {
            pb.environment()["PASEO_PASSWORD"] = pw
        }
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        val err = proc.errorStream.bufferedReader().readText().trim()
        val code = proc.waitFor()
        val parsed = extractJsonObject(out) ?: extractJsonObject(err)
        if (code != 0 || parsed == null) {
            val errMsg = parsed?.optJSONObject("error")?.optString("message")
                ?.ifBlank { parsed.optString("message") }
                ?: (err.ifBlank { out }).take(180)
            throw IllegalStateException(errMsg.ifBlank { "paseo access ${subArgs.firstOrNull().orEmpty()} failed ($code)" })
        }
        return parsed
    }

    fun syncAntigravitlyConfigPath() {
        runCatching {
            val pw = store.getPassword()
            val hash = ensureBcryptHash(pw)
            writeOrUpdateConfigJson(hash, relayEnabledFlag)
        }.onFailure { err ->
            appendLog("Failed syncing Antigravitly plugin path in config.json: ${err.message}")
        }
    }

    /**
     * Runs `paseo plugin <subArgs...> --json --home <paseoHome>` and returns `(exitCode, rawStdout, rawStderr)`.
     * Note: `paseo plugin update --all --check --json` exits 1 if any single plugin errored even while printing
     * a valid JSON array for all plugins, so callers should parse JSON before treating exitCode != 0 as fatal.
     */
    fun runPaseoPluginCliRawSync(subArgs: List<String>): Triple<Int, String, String> {
        val nodeBin = File(nativeLibDir, "libnode_bin.so")
        val cliEntry = File(daemonDir, "node_modules/@getpaseo/cli/bin/paseo")
        if (!nodeBin.exists() || !cliEntry.exists()) {
            throw IllegalStateException("Paseo runtime not ready yet")
        }
        val cmd = ArrayList<String>().apply {
            add(nodeBin.absolutePath)
            add(cliEntry.absolutePath)
            add("plugin")
            addAll(subArgs)
            add("--json")
            add("--home")
            add(paseoHomeDir.absolutePath)
        }
        val pb = ProcessBuilder(cmd)
        pb.directory(daemonDir)
        applyDaemonEnvironment(pb.environment())
        val pw = store.getPassword().trim()
        if (pw.isNotEmpty()) {
            pb.environment()["PASEO_PASSWORD"] = pw
        }
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        val err = proc.errorStream.bufferedReader().readText().trim()
        val code = proc.waitFor()
        return Triple(code, out, err)
    }

    fun listDaemonPluginsJsonSync(): org.json.JSONArray? {
        val (code, out, _) = runPaseoPluginCliRawSync(listOf("ls"))
        val arr = extractJsonArray(out)
        if (arr != null) return arr
        if (code != 0) return null
        return null
    }

    private fun extractJsonArray(raw: String): org.json.JSONArray? {
        val trimmed = raw.trim()
        val idx = trimmed.indexOf('[')
        if (idx < 0) return null
        return runCatching { org.json.JSONArray(trimmed.substring(idx)) }.getOrNull()
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        val trimmed = raw.trim()
        val idx = trimmed.indexOf('{')
        if (idx < 0) return null
        return runCatching { JSONObject(trimmed.substring(idx)) }.getOrNull()
    }

    private fun extractPairingUrlFromOutput(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val jsonStart = trimmed.indexOf('{')
        if (jsonStart >= 0) {
            val candidate = trimmed.substring(jsonStart)
            val parsed = runCatching { JSONObject(candidate) }.getOrNull()
            if (parsed != null) {
                val u = parsed.optString("url", "").trim()
                    .ifBlank { parsed.optString("connectionUri", "").trim() }
                if (u.isNotBlank()) return u
            }
        }
        return Regex("https://[^\\s\"']+#offer=[A-Za-z0-9_\\-+=/.]+").find(trimmed)?.value.orEmpty()
    }

    fun release() {
        lifecycleGen.incrementAndGet()
        wantRunning = false
        supervisorJob?.cancel()
        supervisorJob = null
        // Best-effort non-blocking cleanup on background scope if anything is still alive.
        if (process != null || scanManagedChildPids().isNotEmpty()) {
            scope.launch { destroyProcessTreeSync() }
        }
        emitStatus(LocalDaemonState.STOPPED, "Stopped", pid = -1L)
    }

    private suspend fun runSupervisorLoop() {
        var backoffMs = 2_000L
        while (wantRunning && scope.isActive) {
            try {
                val nodeBin = File(nativeLibDir, "libnode_bin.so")
                if (!nodeBin.exists()) {
                    emitStatus(
                        LocalDaemonState.ERROR,
                        "Embedded Node binary missing (run scripts/prepare-embedded-paseo.mjs)",
                    )
                    return
                }

                ensureRuntimeExtracted()
                ensureComputerlyExtracted()
                ensureSymlinks()
                ensureComputerlyMcpRegistered()

                emitStatus(LocalDaemonState.STARTING, "Preparing Paseo config…")
                writeHostNameFile()
                val password = store.getPassword()
                val bcryptHash = ensureBcryptHash(password)
                writeOrUpdateConfigJson(bcryptHash, relayEnabledFlag)

                val cliEntry = File(daemonDir, "node_modules/@getpaseo/cli/bin/paseo")
                if (!cliEntry.exists()) {
                    emitStatus(LocalDaemonState.ERROR, "Paseo CLI bundle missing after extraction")
                    return
                }

                // Clear stale lock/pid files if previous process was killed by OS.
                File(paseoHomeDir, "daemon.pid").delete()
                File(paseoHomeDir, "daemon.lock").delete()

                emitStatus(
                    LocalDaemonState.STARTING,
                    "Starting $hostNameValue on $LISTEN_ADDR…",
                    hostName = hostNameValue,
                    password = password,
                )
                val pb = ProcessBuilder(
                    nodeBin.absolutePath,
                    cliEntry.absolutePath,
                    "daemon",
                    "run",
                    "--home",
                    paseoHomeDir.absolutePath,
                )
                pb.directory(workspaceDir)
                applyDaemonEnvironment(pb.environment())
                pb.redirectErrorStream(true)

                val proc = pb.start()
                process = proc
                val pid = extractPid(proc)
                appendLog("Started libnode_bin.so (pid=$pid, host=$hostNameValue, auth=${password.isNotBlank()}) on $LISTEN_ADDR")

                val readerJob = scope.launch {
                    runCatching {
                        BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                            var line: String?
                            while (br.readLine().also { line = it } != null) {
                                val l = line?.trim().orEmpty()
                                if (l.isNotEmpty()) appendLog(l)
                            }
                        }
                    }
                }

                val startedAt = System.currentTimeMillis()
                var listening = false
                while (wantRunning && proc.isAlive) {
                    if (isPortOpen("127.0.0.1", LISTEN_PORT)) {
                        listening = true
                        break
                    }
                    delay(350L)
                }

                if (listening && proc.isAlive) {
                    backoffMs = 2_000L
                    emitStatus(
                        LocalDaemonState.RUNNING,
                        "Running · $LISTEN_ADDR",
                        hostName = hostNameValue,
                        password = password,
                        relayEnabled = relayEnabledFlag,
                        pid = pid,
                    )
                    if (relayEnabledFlag) {
                        fetchPairingLink { _, _ -> }
                    }
                }

                val exitCode = proc.waitFor()
                readerJob.cancel()
                process = null
                val uptimeMs = System.currentTimeMillis() - startedAt
                if (uptimeMs >= 15_000L) backoffMs = 2_000L
                appendLog("Paseo daemon exited (code=$exitCode, uptime=${uptimeMs / 1000}s)")

                if (!wantRunning) {
                    emitStatus(LocalDaemonState.STOPPED, "Stopped", pid = -1L)
                    return
                }
                emitStatus(
                    LocalDaemonState.ERROR,
                    "Daemon exited ($exitCode) — restarting in ${backoffMs / 1000}s…",
                    pid = -1L,
                )
            } catch (err: Throwable) {
                appendLog("ERROR: ${err.message}")
                if (!wantRunning) return
                emitStatus(
                    LocalDaemonState.ERROR,
                    "Start failed: ${err.message?.take(90) ?: err.javaClass.simpleName}",
                    pid = -1L,
                )
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
        }
    }

    fun ensureRuntimeReadySync() {
        ensureRuntimeExtracted()
        ensureComputerlyExtracted()
        ensureSymlinks()
        ensureComputerlyMcpRegistered()
    }

    @Synchronized
    private fun ensureComputerlyExtracted() {
        val desiredVersion = runCatching {
            context.assets.open("computerly/version.txt").bufferedReader().use { it.readText().trim() }
        }.getOrNull().orEmpty()
        if (desiredVersion.isBlank()) return
        val versionStamp = File(computerlyDir, ".version")
        val existingVersion = if (versionStamp.exists()) runCatching { versionStamp.readText().trim() }.getOrNull() else null
        if (existingVersion == desiredVersion && File(computerlyDir, "bin/computerly-mcp.mjs").exists()) {
            return
        }
        runCatching {
            appendLog("Extracting embedded Computerly MCP (${desiredVersion.take(12)})…")
            computerlyDir.deleteRecursively()
            computerlyDir.mkdirs()
            context.assets.open("computerly/computerly.tgz").use { raw ->
                GZIPInputStream(BufferedInputStream(raw, 32768)).use { gz ->
                    extractTar(gz, computerlyDir)
                }
            }
            versionStamp.writeText(desiredVersion)
        }.onFailure {
            Log.w(TAG, "Failed extracting embedded Computerly MCP: ${it.message}")
        }
    }

    @Synchronized
    private fun ensureComputerlyMcpRegistered() {
        val mcpEntry = File(computerlyDir, "bin/computerly-mcp.mjs")
        if (!mcpEntry.exists()) return
        val nodeStableBin = File(binDir, "node")
        val cliWrapper = File(binDir, "computerly")
        val cliScript = """
            #!/system/bin/sh
            exec "${nodeStableBin.absolutePath}" --no-warnings "${File(computerlyDir, "bin/computerly.mjs").absolutePath}" "${'$'}@"
        """.trimIndent() + "\n"
        runCatching {
            if (!cliWrapper.exists() || cliWrapper.readText() != cliScript) {
                cliWrapper.writeText(cliScript)
            }
            cliWrapper.setExecutable(true, false)
            val localLink = File(localBinDir, "computerly")
            localLink.delete()
            Os.symlink(cliWrapper.absolutePath, localLink.absolutePath)
        }.onFailure {
            Log.w(TAG, "Failed writing computerly CLI wrapper: ${it.message}")
        }
        runCatching {
            registerComputerlyMcpConfigs(
                userHomeDir = userHomeDir,
                paseoHomeDir = paseoHomeDir,
                nodeBinPath = nodeStableBin.absolutePath,
                computerlyDir = computerlyDir,
            )
        }.onFailure {
            Log.w(TAG, "Failed registering Computerly MCP configs: ${it.message}")
        }
    }

    fun refreshProviderLinks() {
        ensureSymlinks()
    }

    @Synchronized
    private fun ensureRuntimeExtracted() {
        val desiredVersion = runCatching {
            context.assets.open("paseo-daemon/runtime-version.txt").bufferedReader().use { it.readText().trim() }
        }.getOrDefault("unknown")
        val versionStamp = File(daemonDir, ".version")
        val existingVersion = if (versionStamp.exists()) runCatching { versionStamp.readText().trim() }.getOrNull() else null
        if (existingVersion == desiredVersion && File(daemonDir, "node_modules/@getpaseo/cli/bin/paseo").exists()) {
            return
        }

        emitStatus(LocalDaemonState.EXTRACTING, "Unpacking Paseo core runtime (~10s)…")
        appendLog("Extracting runtime.tgz ($desiredVersion)…")
        daemonDir.deleteRecursively()
        daemonDir.mkdirs()

        context.assets.open("paseo-daemon/runtime.tgz").use { raw ->
            GZIPInputStream(BufferedInputStream(raw, 65536)).use { gz ->
                extractTar(gz, daemonDir)
            }
        }
        versionStamp.writeText(desiredVersion)
        // Preserve overridesDir across APK updates so user's auto-installed AI providers are kept.
        appendLog("Extracted Paseo core runtime ($desiredVersion)")
    }

    @Synchronized
    private fun ensureSymlinks() {
        binDir.mkdirs()
        localBinDir.mkdirs()
        localShareDir.mkdirs()
        gitCoreDir.mkdirs()
        paseoHomeDir.mkdirs()
        userHomeDir.mkdirs()
        workspaceDir.mkdirs()
        tmpDir.mkdirs()
        overridesDir.mkdirs()
        overridesBinDir.mkdirs()

        // Core APK binaries (cannot self-bootstrap without already being in nativeLibraryDir)
        val coreTools = listOf(
            "node" to "libnode_bin.so",
            "npm" to "libnpm_bin.so",
            "npx" to "libnpx_bin.so",
            "paseo" to "libpaseo_bin.so",
            "esbuild" to "libesbuild.so",
            "git" to "libgit_bin.so",
            "rg" to "librg_bin.so",
            "xz" to "libxz_bin.so",
            "ffmpeg" to "libffmpeg_bin.so",
        )
        val links = ArrayList<Pair<File, File>>()
        for ((name, libName) in coreTools) {
            val target = File(nativeLibDir, libName)
            links.add(File(binDir, name) to target)
            links.add(File(localBinDir, name) to target)
        }
        links.add(File(gitCoreDir, "git-remote-https") to File(nativeLibDir, "libgit_remote_https.so"))
        links.add(File(gitCoreDir, "git-remote-http") to File(nativeLibDir, "libgit_remote_https.so"))

        // Paseo terminals prepend node_modules/.bin to PATH and point PASEO_HOOK_CLI there;
        // replace npm's `#!/usr/bin/env node` shim with our native Android ELF trampoline.
        val nmBinDir = File(daemonDir, "node_modules/.bin")
        if (nmBinDir.isDirectory) {
            links.add(File(nmBinDir, "paseo") to File(nativeLibDir, "libpaseo_bin.so"))
        }

        // Auto-installed on-phone provider binaries & wrappers (claude, codex, opencode, bun, pi, agy, gem)
        runCatching { File(overridesBinDir, "ffmpeg").delete() }
        val providerBins = listOf("claude", "codex", "opencode", "bun", "pi", "agy", "gem")
        for (name in providerBins) {
            val target = File(overridesBinDir, name)
            if (target.exists()) {
                links.add(File(binDir, name) to target)
                links.add(File(localBinDir, name) to target)
            }
        }

        // Point ~/.local/share/gem at the on-phone Gem CLI directory when installed
        val gemDir = File(overridesDir, "providers/gem")
        if (File(gemDir, "bin/gem.mjs").exists()) {
            links.add(File(localShareDir, "gem") to gemDir)
        }

        // Expose optional on-demand sherpa-onnx runtime inside daemon node_modules so both
        // @getpaseo/server (built-in Voice Mode) and plugins (Vocally) resolve require("sherpa-onnx-node").
        val daemonNodeModules = File(daemonDir, "node_modules")
        if (daemonNodeModules.isDirectory) {
            val localVoiceReady = isLocalVoiceInstalled()
            for (pkgName in listOf("sherpa-onnx-node", "sherpa-onnx-android-arm64")) {
                val linkFile = File(daemonNodeModules, pkgName)
                val targetDir = File(overridesNodeModulesDir, pkgName)
                if (localVoiceReady && targetDir.isDirectory) {
                    links.add(linkFile to targetDir)
                } else {
                    runCatching { linkFile.delete() }
                }
            }
        }

        for ((link, target) in links) {
            if (!target.exists()) continue
            runCatching { link.delete() }
            runCatching { Os.symlink(target.absolutePath, link.absolutePath) }
                .onFailure { Log.w(TAG, "symlink ${link.name} -> ${target.name} failed: ${it.message}") }
        }

        // Provide POSIX /system/bin/sh git-submodule delegating to built-in `git submodule--helper`
        // (needed by `paseo plugin install`, which runs `git submodule update --init --recursive`).
        writeGitSubmoduleWrapper(File(gitCoreDir, "git-submodule"))
    }

    private fun writeGitSubmoduleWrapper(target: File) {
        val script = """
            #!/system/bin/sh
            set -e
            export GIT_PROTOCOL_FROM_USER=0
            top=${'$'}(git rev-parse --show-toplevel) || exit 1
            prefix=${'$'}(git rev-parse --show-prefix)
            cd "${'$'}top"
            cmd=""
            pre=""
            while [ "${'$'}#" -gt 0 ] && [ -z "${'$'}cmd" ]; do
              case "${'$'}1" in
                add|foreach|init|deinit|update|set-branch|set-url|status|summary|sync|absorbgitdirs)
                  cmd="${'$'}1"; shift ;;
                -q|--quiet|--cached)
                  pre="${'$'}pre ${'$'}1"; shift ;;
                --) shift; break ;;
                *) break ;;
              esac
            done
            [ -z "${'$'}cmd" ] && cmd="status"
            if [ -n "${'$'}prefix" ]; then
              exec git -C "${'$'}prefix" submodule--helper "${'$'}cmd" ${'$'}pre "${'$'}@"
            else
              exec git submodule--helper "${'$'}cmd" ${'$'}pre "${'$'}@"
            fi
        """.trimIndent() + "\n"
        runCatching {
            if (!target.exists() || target.readText() != script) {
                target.writeText(script)
            }
            target.setExecutable(true, false)
        }.onFailure { Log.w(TAG, "Failed writing git-submodule wrapper: ${it.message}") }
    }

    private fun writeHostNameFile() {
        paseoHomeDir.mkdirs()
        val clean = hostNameValue.trim().ifBlank { PaseollySettingsStore.DEFAULT_HOST_NAME }
        File(paseoHomeDir, "host-name.txt").writeText("$clean\n")
    }

    private fun ensureBcryptHash(password: String): String {
        if (password.isBlank()) return ""
        val cached = store.getPasswordHash()
        if (cached.startsWith("\$2") && cached.length >= 59) return cached

        val nodeBin = File(nativeLibDir, "libnode_bin.so")
        val pb = ProcessBuilder(
            nodeBin.absolutePath,
            "-e",
            "const b=require(process.env.PASEOLLY_DAEMON_DIR+'/node_modules/bcryptjs');process.stdout.write(b.hashSync(process.env.PASEOLLY_PW,8));",
        )
        val env = pb.environment()
        applyDaemonEnvironment(env)
        env["PASEOLLY_PW"] = password
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText().trim()
        val errOut = p.errorStream.bufferedReader().readText().trim()
        val code = p.waitFor()
        val hash = Regex("\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}").find(out)?.value.orEmpty()
        if (code != 0 || hash.isEmpty()) {
            throw IllegalStateException("bcrypt hash failed (code=$code): ${(errOut.ifBlank { out }).take(180)}")
        }
        store.savePasswordHash(hash)
        return hash
    }

    private fun writeOrUpdateConfigJson(bcryptHash: String, relayEnabled: Boolean) {
        val configFile = File(paseoHomeDir, "config.json")
        val existingJson = if (configFile.exists()) runCatching { configFile.readText() }.getOrNull() else null
        val antigravitlyOverride = File(overridesDir, "plugins/antigravitly")
        val antigravitlyDir = if (File(antigravitlyOverride, "paseo-plugin.json").exists()) {
            antigravitlyOverride
        } else {
            File(daemonDir, "plugins/antigravitly")
        }
        val updated = buildConfigJson(
            existingJson = existingJson,
            bcryptHash = bcryptHash,
            relayEnabled = relayEnabled,
            antigravitlyPluginPath = if (antigravitlyDir.exists()) antigravitlyDir.absolutePath else "",
            localVoiceInstalled = isLocalVoiceInstalled(),
        )
        val tmp = File(paseoHomeDir, "config.json.tmp")
        tmp.writeText(updated)
        tmp.renameTo(configFile)
    }

    fun applyDaemonEnvironment(env: MutableMap<String, String>) {
        val certPath = File(daemonDir, "cert.pem").absolutePath
        val opensslConf = File(daemonDir, "openssl.cnf")
        env["LD_LIBRARY_PATH"] = if (isLocalVoiceInstalled()) {
            "${sherpaNativeDir.absolutePath}:${nativeLibDir.absolutePath}"
        } else {
            nativeLibDir.absolutePath
        }
        env["NODE_PATH"] = "${overridesNodeModulesDir.absolutePath}:${File(daemonDir, "node_modules").absolutePath}"
        env["PASEOLLY_LIB_DIR"] = nativeLibDir.absolutePath
        env["PASEOLLY_DAEMON_DIR"] = daemonDir.absolutePath
        env["PASEOLLY_OVERRIDES_DIR"] = overridesDir.absolutePath
        env["ESBUILD_BINARY_PATH"] = File(nativeLibDir, "libesbuild.so").absolutePath
        env["PASEO_HOME"] = paseoHomeDir.absolutePath
        env["PASEO_HOST_NAME"] = hostNameValue
        env["HOME"] = userHomeDir.absolutePath
        env["XDG_CONFIG_HOME"] = File(userHomeDir, ".config").absolutePath
        env["XDG_DATA_HOME"] = File(userHomeDir, ".local/share").absolutePath
        env["XDG_CACHE_HOME"] = File(tmpDir, "xdg-cache").absolutePath
        env["NPM_CONFIG_CACHE"] = File(tmpDir, "npm-cache").absolutePath
        env["npm_config_cafile"] = certPath
        env["TMPDIR"] = tmpDir.absolutePath
        env["TMP"] = tmpDir.absolutePath
        env["SQLITE_TMPDIR"] = tmpDir.absolutePath
        // Prevent OpenSSL from probing /data/data/com.termux/files/usr/etc/tls/openssl.cnf (EACCES -> exit 13 on Android!).
        env["OPENSSL_CONF"] = if (opensslConf.exists()) opensslConf.absolutePath else "/dev/null"
        env["OPENSSL_MODULES"] = nativeLibDir.absolutePath
        env["SSL_CERT_FILE"] = certPath
        env["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
        env["CURL_CA_BUNDLE"] = certPath
        env["NODE_EXTRA_CA_CERTS"] = certPath
        env["GIT_SSL_CAINFO"] = certPath
        env["GIT_EXEC_PATH"] = gitCoreDir.absolutePath
        env["GIT_TEMPLATE_DIR"] = File(daemonDir, "git-templates").absolutePath
        // Prevent Termux-built git from probing /data/data/com.termux/files/usr/etc/gitconfig (EACCES -> exit 128).
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        env["GIT_CONFIG_SYSTEM"] = "/dev/null"
        env["GIT_CONFIG_GLOBAL"] = File(userHomeDir, ".gitconfig").absolutePath
        env["ANTIGRAVITLY_GEM_BIN"] = File(overridesBinDir, "gem").absolutePath
        env["ANTIGRAVITLY_NODE_BIN"] = File(binDir, "node").absolutePath
        env["PASEO_HOOK_CLI"] = File(binDir, "paseo").absolutePath
        env["COMPUTERLY_PLATFORM"] = "android"
        env["COMPUTERLY_ANDROID_MODE"] = "service"
        env["COMPUTERLY_ANDROID_HOST"] = "127.0.0.1"
        env["COMPUTERLY_ANDROID_PORT"] = "17421"
        env["OPENCODE_DISABLE_AUTOUPDATE"] = "1"
        env["OPENCODE_PTY_SOCKET_DIR"] = tmpDir.absolutePath
        env["AGY_CLI_FORCE_FILE_TOKEN_STORAGE"] = "1"
        env["PATH"] = "${overridesBinDir.absolutePath}:${binDir.absolutePath}:${localBinDir.absolutePath}:/system/bin:/vendor/bin"
        env["SHELL"] = "/system/bin/sh"
        env["NODE_OPTIONS"] = "--max-old-space-size=768"
    }

    /**
     * Gracefully terminates the Paseo CLI launcher, Paseo Supervisor, Paseo Daemon, plugins,
     * provider servers (opencode/mcp-bridge), and detached PPID=1 workers (terminal-worker.mjs,
     * whatsapp/daemon.mjs) belonging to Paseolly's own UID without ever touching the app JVM.
     */
    @Synchronized
    private fun destroyProcessTreeSync() {
        val p = process
        process = null
        val pPid = p?.let { extractPid(it).toInt() }?.takeIf { it > 0 }
        val initialPids = LinkedHashSet<Int>().apply {
            if (pPid != null && pPid != AndroidProcess.myPid()) add(pPid)
            addAll(scanManagedChildPids())
        }
        if (p == null && initialPids.isEmpty()) {
            File(paseoHomeDir, "daemon.pid").delete()
            File(paseoHomeDir, "daemon.lock").delete()
            return
        }

        if (p != null) {
            runCatching { p.destroy() }
        }
        for (pid in initialPids) {
            runCatching { Os.kill(pid, OsConstants.SIGTERM) }
        }

        val deadlineMs = System.currentTimeMillis() + GRACEFUL_STOP_TIMEOUT_MS
        while (System.currentTimeMillis() < deadlineMs) {
            val aliveProc = p?.isAlive == true
            val remaining = scanManagedChildPids()
            if (!aliveProc && remaining.isEmpty()) break
            runCatching { Thread.sleep(150L) }
        }

        val survivors = scanManagedChildPids()
        if (p?.isAlive == true) {
            runCatching { p.destroyForcibly() }
        }
        for (pid in survivors) {
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
        if (survivors.isNotEmpty() || p?.isAlive == true) {
            val killDeadlineMs = System.currentTimeMillis() + 600L
            while (System.currentTimeMillis() < killDeadlineMs) {
                if (p?.isAlive != true && scanManagedChildPids().isEmpty()) break
                runCatching { Thread.sleep(100L) }
            }
        }

        File(paseoHomeDir, "daemon.pid").delete()
        File(paseoHomeDir, "daemon.lock").delete()
        appendLog(
            "Stopped Paseo daemon process tree (signaled=${initialPids.size}, forceKilled=${survivors.size})",
        )
    }

    private fun scanManagedChildPids(): Set<Int> {
        val myPid = AndroidProcess.myPid()
        val myUid = AndroidProcess.myUid()
        val prefixes = listOf(
            context.filesDir.absolutePath,
            nativeLibDir.absolutePath,
            context.cacheDir.absolutePath,
        ).filter { it.isNotBlank() }
        val procs = readSameUidProcEntries(myUid)
        return selectManagedChildPidsToTerminate(
            procs = procs,
            selfPid = myPid,
            packageName = context.packageName,
            ownedPathPrefixes = prefixes,
        )
    }

    private fun readSameUidProcEntries(myUid: Int): List<ProcInfo> {
        val procRoot = File("/proc")
        val entries = procRoot.listFiles() ?: return emptyList()
        val out = ArrayList<ProcInfo>()
        for (dir in entries) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (!dir.isDirectory) continue
            val statusUid = readProcRealUid(dir)
            if (statusUid != null && statusUid != myUid) continue
            val statText = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
            val (ppid, comm) = parseProcStatPpidAndComm(statText) ?: continue
            val cmdlineRaw = runCatching { File(dir, "cmdline").readBytes() }.getOrNull()
            val cmdline = if (cmdlineRaw != null && cmdlineRaw.isNotEmpty()) {
                String(cmdlineRaw, Charsets.UTF_8)
                    .replace('\u0000', ' ')
                    .trim()
            } else {
                ""
            }
            out.add(ProcInfo(pid = pid, ppid = ppid, comm = comm, cmdline = cmdline))
        }
        return out
    }

    private fun readProcRealUid(procDir: File): Int? = runCatching {
        val status = File(procDir, "status")
        if (!status.canRead()) return@runCatching null
        status.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.startsWith("Uid:")) {
                    return@useLines line.substringAfter("Uid:").trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
                }
            }
            null
        }
    }.getOrNull()

    private fun isPortOpen(host: String, port: Int): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 500)
            true
        }
    }.getOrDefault(false)

    private fun extractPid(proc: Process): Long = runCatching {
        val field = proc.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(proc) as? Number)?.toLong() ?: -1L
    }.getOrDefault(-1L)

    fun appendLog(line: String) {
        Log.i(TAG, line)
        synchronized(logLines) {
            while (logLines.size >= MAX_LOG_LINES) logLines.removeFirst()
            logLines.addLast(line.take(260))
        }
    }

    private fun emitStatus(
        state: LocalDaemonState,
        detail: String,
        hostName: String = hostNameValue,
        password: String = store.getPassword(),
        relayEnabled: Boolean = relayEnabledFlag,
        pairingUrl: String = currentStatus.pairingUrl,
        pid: Long = currentStatus.pid,
    ) {
        val logsSnap = synchronized(logLines) { logLines.toList() }
        val next = LocalDaemonStatus(
            state = state,
            detail = detail,
            hostName = hostName,
            listenAddress = LISTEN_ADDR,
            password = password,
            relayEnabled = relayEnabled,
            pairingUrl = pairingUrl,
            pid = pid,
            recentLogs = logsSnap,
        )
        currentStatus = next
        onStatusChanged(next)
    }

    data class ProcInfo(
        val pid: Int,
        val ppid: Int,
        val comm: String,
        val cmdline: String,
    )

    companion object {
        private const val TAG = "PaseollyDaemon"
        const val LISTEN_PORT = 6767
        const val LISTEN_ADDR = "127.0.0.1:$LISTEN_PORT"
        private const val MAX_LOG_LINES = 100
        private const val GRACEFUL_STOP_TIMEOUT_MS = 2_500L

        /** Parses `(ppid, comm)` from Linux `/proc/<pid>/stat`, safely handling spaces in `comm`. */
        fun parseProcStatPpidAndComm(statContent: String): Pair<Int, String>? {
            val openIdx = statContent.indexOf('(')
            val closeIdx = statContent.lastIndexOf(')')
            if (openIdx < 0 || closeIdx <= openIdx || closeIdx + 2 >= statContent.length) return null
            val comm = statContent.substring(openIdx + 1, closeIdx)
            val rest = statContent.substring(closeIdx + 2).trim().split(Regex("\\s+"))
            // After `comm)`: field 0 is state, field 1 is ppid.
            val ppid = rest.getOrNull(1)?.toIntOrNull() ?: return null
            return ppid to comm
        }

        /**
         * Selects all Paseo daemon / plugin / provider / detached worker PIDs to terminate on Stop,
         * transitively including child shells (`sh`), while strictly protecting the app JVM itself.
         */
        fun selectManagedChildPidsToTerminate(
            procs: List<ProcInfo>,
            selfPid: Int,
            packageName: String,
            ownedPathPrefixes: List<String>,
        ): Set<Int> {
            val cleanPkg = packageName.trim()
            val prefixes = ownedPathPrefixes.map { it.trim() }.filter { it.isNotEmpty() }
            fun isProtectedAppProcess(p: ProcInfo): Boolean {
                if (p.pid == selfPid) return true
                if (cleanPkg.isEmpty()) return false
                return p.cmdline == cleanPkg ||
                    p.cmdline.startsWith("$cleanPkg:") ||
                    p.cmdline.startsWith("$cleanPkg ") ||
                    p.comm == cleanPkg
            }

            val matched = LinkedHashSet<Int>()
            for (p in procs) {
                if (isProtectedAppProcess(p)) continue
                val cmd = p.cmdline
                val comm = p.comm
                val matchesPath = prefixes.any { cmd.contains(it) }
                val matchesTitle = cmd.startsWith("Paseo Daemon") ||
                    cmd.startsWith("Paseo Supervisor") ||
                    comm.startsWith("Paseo Daemon") ||
                    comm.startsWith("Paseo Superviso")
                if (matchesPath || matchesTitle) {
                    matched.add(p.pid)
                }
            }

            // Expand transitively to catch child processes spawned by matched workers (e.g. PTY `sh`).
            var changed = true
            while (changed) {
                changed = false
                for (p in procs) {
                    if (p.pid in matched || isProtectedAppProcess(p)) continue
                    if (p.ppid in matched) {
                        matched.add(p.pid)
                        changed = true
                    }
                }
            }
            return matched
        }

        fun parseAccessSnapshot(statusJson: JSONObject, lsJson: JSONObject): AccessSnapshot {
            val mode = statusJson.optString("mode", "open").trim().ifBlank { "open" }
            val relayRequiresAuth = statusJson.optBoolean("relayRequiresAuth", mode == "protected")
            val ownerLabel = statusJson.optJSONObject("account")?.optString("label", "Owner")?.ifBlank { "Owner" } ?: "Owner"

            val accounts = ArrayList<AccessAccountInfo>()
            val accArr = lsJson.optJSONArray("accounts")
            if (accArr != null) {
                for (i in 0 until accArr.length()) {
                    val a = accArr.optJSONObject(i) ?: continue
                    val devs = ArrayList<AccessDeviceInfo>()
                    val devArr = a.optJSONArray("devices")
                    if (devArr != null) {
                        for (j in 0 until devArr.length()) {
                            val d = devArr.optJSONObject(j) ?: continue
                            val id = d.optString("id", "").trim()
                            if (id.isEmpty()) continue
                            devs.add(
                                AccessDeviceInfo(
                                    id = id,
                                    label = d.optString("label", "Device").trim().ifBlank { "Device" },
                                    clientType = d.optString("clientType", "app").trim().ifBlank { "app" },
                                    lastUsedAt = d.optString("lastUsedAt", "").trim(),
                                ),
                            )
                        }
                    }
                    accounts.add(
                        AccessAccountInfo(
                            id = a.optString("id", "").trim(),
                            label = a.optString("label", "Owner").trim().ifBlank { "Owner" },
                            role = a.optString("role", "owner").trim().ifBlank { "owner" },
                            service = a.optBoolean("service", false),
                            devices = devs,
                        ),
                    )
                }
            }

            val invitations = ArrayList<AccessInvitationInfo>()
            val invArr = lsJson.optJSONArray("invitations")
            if (invArr != null) {
                for (i in 0 until invArr.length()) {
                    val inv = invArr.optJSONObject(i) ?: continue
                    val id = inv.optString("id", "").trim()
                    if (id.isEmpty()) continue
                    invitations.add(
                        AccessInvitationInfo(
                            id = id,
                            kind = inv.optString("kind", "").trim(),
                            target = inv.optString("target", "").trim(),
                            expiresAt = inv.optString("expiresAt", "").trim(),
                        ),
                    )
                }
            }

            return AccessSnapshot(
                loaded = true,
                mode = mode,
                relayRequiresAuth = relayRequiresAuth,
                ownerLabel = ownerLabel,
                accounts = accounts,
                invitations = invitations,
            )
        }

        fun parseCreatedInvite(json: JSONObject): CreatedInviteResult {
            val links = json.optJSONObject("links")
            return CreatedInviteResult(
                invitationId = json.optString("invitationId", "").trim(),
                token = json.optString("token", "").trim(),
                expiresAt = json.optString("expiresAt", "").trim(),
                appUrl = links?.optString("app", "")?.trim().orEmpty(),
                relayUri = links?.optString("relay", "")?.trim().orEmpty(),
            )
        }

        /**
         * Merges Paseolly phone-daemon invariants into `$PASEO_HOME/config.json`
         * while preserving any user-installed plugins, providers, or agent settings.
         */
        fun buildConfigJson(
            existingJson: String?,
            bcryptHash: String,
            relayEnabled: Boolean,
            antigravitlyPluginPath: String = "",
            localVoiceInstalled: Boolean = false,
        ): String {
            val root = existingJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

            val daemon = root.optJSONObject("daemon") ?: JSONObject()
            daemon.put("listen", LISTEN_ADDR)
            if (bcryptHash.isNotBlank()) {
                val auth = daemon.optJSONObject("auth") ?: JSONObject()
                auth.put("password", bcryptHash)
                daemon.put("auth", auth)
            } else {
                val existingAuth = daemon.optJSONObject("auth")
                if (existingAuth != null) {
                    existingAuth.remove("password")
                    if (existingAuth.length() == 0) daemon.remove("auth")
                    else daemon.put("auth", existingAuth)
                }
            }
            val relay = daemon.optJSONObject("relay") ?: JSONObject()
            relay.put("enabled", relayEnabled)
            daemon.put("relay", relay)
            root.put("daemon", daemon)

            // Enable local dictation when optional sherpa-onnx runtime is installed; otherwise keep disabled.
            val features = root.optJSONObject("features") ?: JSONObject()
            val dictation = features.optJSONObject("dictation") ?: JSONObject()
            dictation.put("enabled", localVoiceInstalled)
            features.put("dictation", dictation)
            root.put("features", features)

            root.put("pluginsEnabled", true)
            val plugins = root.optJSONObject("plugins") ?: JSONObject()
            if (antigravitlyPluginPath.isNotBlank()) {
                plugins.put(
                    "antigravitly",
                    JSONObject()
                        .put("source", "directory")
                        .put("path", antigravitlyPluginPath)
                        .put("enabled", true),
                )
            }
            root.put("plugins", plugins)

            // Strip stale absolute provider `command` overrides (e.g. synced macOS wrapper paths)
            // that do not exist on this Android device so bundled providers on PATH remain usable.
            val agents = root.optJSONObject("agents")
            val providers = agents?.optJSONObject("providers")
            if (providers != null) {
                val keys = providers.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val entry = providers.optJSONObject(key) ?: continue
                    val cmd = entry.opt("command")
                    val firstCmd = when (cmd) {
                        is org.json.JSONArray -> cmd.optString(0, "").trim()
                        is String -> cmd.trim()
                        else -> ""
                    }
                    if (firstCmd.startsWith("/") && !File(firstCmd).exists()) {
                        entry.remove("command")
                    }
                }
            }

            return root.toString(2) + "\n"
        }

        /**
         * Registers the embedded Computerly MCP server idempotently across Paseo's shared
         * MCPsly config (`~/.agents/mcps/mcp.json`) and all 6 on-phone AI provider configs
         * while preserving any user-configured MCP servers.
         */
        fun registerComputerlyMcpConfigs(
            userHomeDir: File,
            paseoHomeDir: File,
            nodeBinPath: String,
            computerlyDir: File,
        ): List<File> {
            val mcpEntry = File(computerlyDir, "bin/computerly-mcp.mjs").absolutePath
            val args = org.json.JSONArray().put("--no-warnings").put(mcpEntry)
            val desc = "Computerly — embedded Paseolly Android AccessibilityService UI automation (find_roots, observe_ui, search_ui, expand_ui, inspect_ui, act_ui, read_text, wait_for)"
            val updated = ArrayList<File>()

            fun upsertJsonMcp(target: File, schemaUrl: String? = null, entryBuilder: () -> JSONObject) {
                target.parentFile?.mkdirs()
                val doc = if (target.exists()) {
                    runCatching { JSONObject(target.readText()) }.getOrElse { JSONObject() }
                } else {
                    JSONObject()
                }
                if (schemaUrl != null && !doc.has("\$schema")) {
                    doc.put("\$schema", schemaUrl)
                }
                val servers = doc.optJSONObject("mcpServers") ?: JSONObject()
                servers.put("computerly", entryBuilder())
                doc.put("mcpServers", servers)
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.writeText(doc.toString(2) + "\n")
                tmp.renameTo(target)
                updated.add(target)
            }

            // 1. Shared Paseo / MCPsly config (~/.agents/mcps/mcp.json)
            upsertJsonMcp(
                File(userHomeDir, ".agents/mcps/mcp.json"),
                schemaUrl = "https://pi.dev/schemas/mcp.schema.json",
            ) {
                JSONObject()
                    .put("command", nodeBinPath)
                    .put("args", org.json.JSONArray(args.toString()))
                    .put("exposure", "direct")
                    .put("timeout", 75)
                    .put("description", desc)
            }

            // 2. Pi (~/.pi/agent/mcp.json)
            upsertJsonMcp(File(userHomeDir, ".pi/agent/mcp.json")) {
                JSONObject()
                    .put("command", nodeBinPath)
                    .put("args", org.json.JSONArray(args.toString()))
                    .put("exposure", "direct")
                    .put("timeout", 75)
                    .put("description", desc)
            }

            // 3. Claude Code (~/.claude.json)
            upsertJsonMcp(File(userHomeDir, ".claude.json")) {
                JSONObject()
                    .put("type", "stdio")
                    .put("command", nodeBinPath)
                    .put("args", org.json.JSONArray(args.toString()))
            }

            // 4. Antigravity CLI (~/.gemini/config/mcp_config.json) & Gem CLI (~/.gem/mcp.json)
            upsertJsonMcp(File(userHomeDir, ".gemini/config/mcp_config.json")) {
                JSONObject()
                    .put("command", nodeBinPath)
                    .put("args", org.json.JSONArray(args.toString()))
                    .put("timeout", 75000)
            }
            upsertJsonMcp(File(userHomeDir, ".gem/mcp.json")) {
                JSONObject()
                    .put("command", nodeBinPath)
                    .put("args", org.json.JSONArray(args.toString()))
                    .put("timeout", 75)
                    .put("description", desc)
            }

            // 5. Antigravitly Paseo plugin ($PASEO_HOME/plugin-data/antigravitly/mcp.json)
            upsertJsonMcp(File(paseoHomeDir, "plugin-data/antigravitly/mcp.json")) {
                JSONObject()
                    .put("command", nodeBinPath)
                    .put("args", org.json.JSONArray(args.toString()))
                    .put("exposure", "direct")
                    .put("timeout", 75)
                    .put("description", desc)
            }

            // 6. Codex (~/.codex/config.toml)
            val codexToml = File(userHomeDir, ".codex/config.toml")
            codexToml.parentFile?.mkdirs()
            val existingToml = if (codexToml.exists()) codexToml.readText() else ""
            val escNode = JSONObject.quote(nodeBinPath)
            val escEntry = JSONObject.quote(mcpEntry)
            val tomlBlock = """
                [mcp_servers.computerly]
                command = $escNode
                args = ["--no-warnings", $escEntry]
                startup_timeout_sec = 30
                tool_timeout_sec = 75
            """.trimIndent()
            val sectionRegex = Regex("""\[mcp_servers\.computerly\][\s\S]*?(?=\n\[|\s*$)""")
            val nextToml = if (sectionRegex.containsMatchIn(existingToml)) {
                sectionRegex.replace(existingToml, Regex.escapeReplacement(tomlBlock))
            } else {
                val prefix = existingToml.trimEnd()
                if (prefix.isEmpty()) "$tomlBlock\n" else "$prefix\n\n$tomlBlock\n"
            }
            codexToml.writeText(nextToml)
            updated.add(codexToml)

            // 7. OpenCode (~/.config/opencode/opencode.json)
            val ocFile = File(userHomeDir, ".config/opencode/opencode.json")
            ocFile.parentFile?.mkdirs()
            val ocDoc = if (ocFile.exists()) {
                runCatching { JSONObject(ocFile.readText()) }.getOrElse { JSONObject() }
            } else {
                JSONObject()
            }
            val mcpObj = ocDoc.optJSONObject("mcp") ?: JSONObject()
            val cmdArr = org.json.JSONArray().put(nodeBinPath).put("--no-warnings").put(mcpEntry)
            val ocEntry = JSONObject()
                .put("type", "local")
                .put("command", cmdArr)
                .put("enabled", true)
                .put("timeout", 75000)
            val nestedServers = mcpObj.optJSONObject("servers")
            if (nestedServers != null) {
                nestedServers.put("computerly", ocEntry)
                mcpObj.put("servers", nestedServers)
            } else {
                mcpObj.put("computerly", ocEntry)
            }
            ocDoc.put("mcp", mcpObj)
            val ocTmp = File(ocFile.parentFile, "${ocFile.name}.tmp")
            ocTmp.writeText(ocDoc.toString(2) + "\n")
            ocTmp.renameTo(ocFile)
            updated.add(ocFile)

            return updated
        }

        /** Pure-Kotlin POSIX/USTAR/GNU-longname/PAX tar extractor (handles files, dirs, symlinks safely). */
        internal fun extractTar(input: InputStream, destDir: File, stripComponents: Int = 0) {
            val header = ByteArray(512)
            val buf = ByteArray(32768)
            val canonicalRoot = destDir.canonicalPath
            var nextLongName: String? = null
            var nextLongLink: String? = null

            while (true) {
                val read = readFully(input, header, 512)
                if (read < 512 || header.all { it.toInt() == 0 }) break

                val typeFlag = header[156].toInt().toChar()
                val rawName = parseTarString(header, 0, 100)
                val prefix = parseTarString(header, 345, 155)
                val rawLink = parseTarString(header, 157, 100)
                val size = parseTarOctal(header, 124, 12)
                val mode = parseTarOctal(header, 100, 8).toInt()

                if (typeFlag == 'L' || typeFlag == 'K') {
                    val data = readExactBytes(input, size.toInt())
                    skipPadding(input, size)
                    val text = String(data, Charsets.UTF_8).trimEnd('\u0000')
                    if (typeFlag == 'L') nextLongName = text else nextLongLink = text
                    continue
                }
                if (typeFlag == 'x' || typeFlag == 'g') {
                    val data = readExactBytes(input, size.toInt())
                    skipPadding(input, size)
                    if (typeFlag == 'x') {
                        val pax = parsePaxHeaders(String(data, Charsets.UTF_8))
                        pax["path"]?.let { nextLongName = it }
                        pax["linkpath"]?.let { nextLongLink = it }
                    }
                    continue
                }

                var entryName = (nextLongName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName)
                    .removePrefix("./")
                    .trimStart('/')
                val linkTarget = nextLongLink ?: rawLink
                nextLongName = null
                nextLongLink = null

                if (stripComponents > 0) {
                    val parts = entryName.split('/').filter { it.isNotEmpty() }
                    entryName = if (parts.size <= stripComponents) "" else parts.drop(stripComponents).joinToString("/")
                }

                if (entryName.isEmpty() || entryName == ".") {
                    skipBytes(input, size)
                    skipPadding(input, size)
                    continue
                }

                val outFile = File(destDir, entryName)
                val canonicalOut = outFile.canonicalPath
                if (canonicalOut != canonicalRoot && !canonicalOut.startsWith("$canonicalRoot${File.separator}")) {
                    skipBytes(input, size)
                    skipPadding(input, size)
                    continue
                }

                when (typeFlag) {
                    '5' -> {
                        outFile.mkdirs()
                        skipBytes(input, size)
                        skipPadding(input, size)
                    }
                    '2' -> {
                        outFile.parentFile?.mkdirs()
                        outFile.delete()
                        runCatching { Os.symlink(linkTarget, outFile.absolutePath) }
                            .recoverCatching {
                                java.nio.file.Files.createSymbolicLink(
                                    outFile.toPath(),
                                    java.nio.file.Paths.get(linkTarget),
                                )
                            }
                        skipBytes(input, size)
                        skipPadding(input, size)
                    }
                    '0', '\u0000' -> {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var remaining = size
                            while (remaining > 0L) {
                                val chunk = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (chunk <= 0) throw EOFException("Unexpected EOF extracting $entryName")
                                fos.write(buf, 0, chunk)
                                remaining -= chunk
                            }
                        }
                        if ((mode and 0x49) != 0) outFile.setExecutable(true, false)
                        skipPadding(input, size)
                    }
                    else -> {
                        skipBytes(input, size)
                        skipPadding(input, size)
                    }
                }
            }
        }

        private fun parseTarString(buf: ByteArray, off: Int, len: Int): String {
            var end = off
            val limit = off + len
            while (end < limit && buf[end].toInt() != 0) end++
            return String(buf, off, end - off, Charsets.UTF_8)
        }

        private fun parseTarOctal(buf: ByteArray, off: Int, len: Int): Long {
            val s = parseTarString(buf, off, len).trim()
            if (s.isEmpty()) return 0L
            return s.toLongOrNull(8) ?: 0L
        }

        private fun parsePaxHeaders(text: String): Map<String, String> {
            val out = HashMap<String, String>()
            for (line in text.lines()) {
                val sp = line.indexOf(' ')
                if (sp <= 0) continue
                val kv = line.substring(sp + 1)
                val eq = kv.indexOf('=')
                if (eq > 0) out[kv.substring(0, eq)] = kv.substring(eq + 1)
            }
            return out
        }

        private fun readFully(input: InputStream, buf: ByteArray, len: Int): Int {
            var total = 0
            while (total < len) {
                val n = input.read(buf, total, len - total)
                if (n < 0) break
                total += n
            }
            return total
        }

        private fun readExactBytes(input: InputStream, len: Int): ByteArray {
            val out = ByteArray(len)
            val n = readFully(input, out, len)
            return if (n == len) out else out.copyOf(n)
        }

        private fun skipBytes(input: InputStream, count: Long) {
            var rem = count
            val scratch = ByteArray(4096)
            while (rem > 0L) {
                val n = input.read(scratch, 0, minOf(scratch.size.toLong(), rem).toInt())
                if (n <= 0) break
                rem -= n
            }
        }

        private fun skipPadding(input: InputStream, size: Long) {
            val mod = (size % 512L).toInt()
            if (mod != 0) skipBytes(input, (512 - mod).toLong())
        }
    }
}
