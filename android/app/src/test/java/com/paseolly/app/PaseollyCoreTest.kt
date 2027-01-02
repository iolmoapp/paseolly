package com.paseolly.app

import com.paseolly.app.daemon.LocalPaseoDaemonManager
import com.paseolly.app.updater.HybridUpdater
import com.paseolly.app.updater.UpdateActionKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPInputStream

class PaseollyCoreTest {

    @Test
    fun configJsonSupportsPasswordlessAndPasswordProtectedModes() {
        val existing = JSONObject()
            .put("plugins", JSONObject().put("user-plugin", JSONObject().put("source", "npm").put("enabled", true)))
            .put("customKey", "preserve")
            .toString()

        // Passwordless mode (default)
        val openStr = LocalPaseoDaemonManager.buildConfigJson(
            existingJson = existing,
            bcryptHash = "",
            relayEnabled = false,
            antigravitlyPluginPath = "/data/user/0/com.paseolly.app/files/paseo-daemon/plugins/antigravitly",
        )
        val open = JSONObject(openStr)
        assertEquals("preserve", open.getString("customKey"))
        assertEquals("127.0.0.1:6767", open.getJSONObject("daemon").getString("listen"))
        assertFalse(open.getJSONObject("daemon").has("auth"))
        assertFalse(open.getJSONObject("daemon").getJSONObject("relay").getBoolean("enabled"))
        assertFalse(open.getJSONObject("features").getJSONObject("dictation").getBoolean("enabled"))
        assertTrue(open.getJSONObject("plugins").has("user-plugin"))
        assertTrue(open.getJSONObject("plugins").has("antigravitly"))
        assertFalse(open.getJSONObject("plugins").has("ringly"))

        // Password-protected mode
        val lockedStr = LocalPaseoDaemonManager.buildConfigJson(
            existingJson = openStr,
            bcryptHash = "\$2a\$08\$abcdefghijklmnopqrstuv1234567890123456789012345678901",
            relayEnabled = true,
            antigravitlyPluginPath = "/data/user/0/com.paseolly.app/files/paseo-daemon-overrides/plugins/antigravitly",
        )
        val locked = JSONObject(lockedStr)
        assertTrue(locked.getJSONObject("daemon").getJSONObject("auth").getString("password").startsWith("\$2a\$08\$"))
        assertTrue(locked.getJSONObject("daemon").getJSONObject("relay").getBoolean("enabled"))
        assertTrue(
            locked.getJSONObject("plugins").getJSONObject("antigravitly").getString("path")
                .contains("paseo-daemon-overrides"),
        )

        // Local Voice enabled unlocks features.dictation.enabled
        val voiceStr = LocalPaseoDaemonManager.buildConfigJson(
            existingJson = lockedStr,
            bcryptHash = "",
            relayEnabled = false,
            localVoiceInstalled = true,
        )
        val voice = JSONObject(voiceStr)
        assertTrue(voice.getJSONObject("features").getJSONObject("dictation").getBoolean("enabled"))
    }

    @Test
    fun hybridUpdaterDecidesCorrectTierAcrossAllFourStates() {
        assertTrue(HybridUpdater.compareSemver("v1.1.1", "1.1.0") > 0)
        assertEquals(0, HybridUpdater.compareSemver("v1.1.0", "1.1.0"))
        assertTrue(HybridUpdater.compareSemver("1.0.0", "1.1.0") < 0)

        // Missing on-phone harnesses -> install on-phone
        assertEquals(
            UpdateActionKind.INSTALL_MISSING_PROVIDERS,
            HybridUpdater.decideUpdateAction(
                installedAppVersion = "1.1.0",
                latestReleaseTag = "v1.1.0",
                apkDownloadUrl = "https://github.com/iolmoapp/paseolly/releases/download/v1.1.0/Paseolly-v1.1.0.apk",
                missingProviderIds = listOf("codex", "agy"),
                onPhoneOutdatedIds = emptyList(),
            ),
        )

        // All harnesses installed, some outdated -> update directly on-phone (no APK!)
        assertEquals(
            UpdateActionKind.ON_PHONE_UPDATE,
            HybridUpdater.decideUpdateAction(
                installedAppVersion = "1.1.0",
                latestReleaseTag = "v1.1.0",
                apkDownloadUrl = "https://github.com/iolmoapp/paseolly/releases/download/v1.1.0/Paseolly-v1.1.0.apk",
                missingProviderIds = emptyList(),
                onPhoneOutdatedIds = listOf("codex", "pi", "gem"),
            ),
        )

        // Core runtime bumped -> require lean Core APK update
        assertEquals(
            UpdateActionKind.APK_UPDATE_REQUIRED,
            HybridUpdater.decideUpdateAction(
                installedAppVersion = "1.1.0",
                latestReleaseTag = "v1.1.1",
                apkDownloadUrl = "https://github.com/iolmoapp/paseolly/releases/download/v1.1.1/Paseolly-v1.1.1.apk",
                missingProviderIds = emptyList(),
                onPhoneOutdatedIds = listOf("pi"),
            ),
        )

        // Everything current -> UP_TO_DATE
        assertEquals(
            UpdateActionKind.UP_TO_DATE,
            HybridUpdater.decideUpdateAction(
                installedAppVersion = "1.1.1",
                latestReleaseTag = "v1.1.1",
                apkDownloadUrl = "https://github.com/iolmoapp/paseolly/releases/download/v1.1.1/Paseolly-v1.1.1.apk",
                missingProviderIds = emptyList(),
                onPhoneOutdatedIds = emptyList(),
            ),
        )
    }

    @Test
    fun extractsLeanCoreRuntimeWithProviderInstallerAndPatchedHostName() {
        val archive = File("src/main/assets/paseo-daemon/runtime.tgz")
        if (!archive.exists()) return
        val tmpOut = Files.createTempDirectory("paseolly-tar-test").toFile()
        try {
            archive.inputStream().buffered().use { raw ->
                GZIPInputStream(raw).use { gz ->
                    LocalPaseoDaemonManager.extractTar(gz, tmpOut)
                }
            }
            assertTrue(File(tmpOut, "node_modules/@getpaseo/cli/bin/paseo").exists())
            assertTrue(File(tmpOut, "node_modules/@getpaseo/server/package.json").exists())
            assertTrue(File(tmpOut, "node_modules/node-pty/package.json").exists())
            assertTrue(File(tmpOut, "node_modules/node-pty/lib/index.js").exists())
            assertTrue(File(tmpOut, "node_modules/node-pty/prebuilds/android-arm64/pty.node").exists())
            assertTrue(File(tmpOut, "native/sherpa-onnx-android-arm64/sherpa-onnx.node").exists())
            assertFalse(File(tmpOut, "native/sherpa-onnx-android-arm64/libonnxruntime.so").exists())
            assertFalse(File(tmpOut, "node_modules/sherpa-onnx-node").exists())
            assertTrue(File(tmpOut, "node_modules/bcryptjs/package.json").exists())
            assertTrue(File(tmpOut, "npm/bin/npm-cli.js").exists())
            assertTrue(File(tmpOut, "scripts/manage-providers.mjs").exists())
            assertTrue(File(tmpOut, "plugins/antigravitly/paseo-plugin.json").exists())
            assertFalse(File(tmpOut, "providers/opencode").exists())
            assertFalse(File(tmpOut, "plugins/ringly").exists())
            assertTrue(File(tmpOut, "bundled-versions.json").exists())
            assertTrue(File(tmpOut, "cert.pem").exists())
            assertTrue(File(tmpOut, "openssl.cnf").exists())
            val hostNameJs = File(tmpOut, "node_modules/@getpaseo/server/dist/server/server/host-name.js").readText()
            assertTrue(hostNameJs.contains("host-name.txt"))
            assertTrue(hostNameJs.contains("\"Local\""))
            val socketPathJs = File(tmpOut, "node_modules/@getpaseo/server/dist/server/terminal/terminal-worker-socket-path.js").readText()
            assertTrue(socketPathJs.contains("android: 107"))
            assertTrue(socketPathJs.contains("=== \"android\""))
            val workerMjs = File(tmpOut, "node_modules/@getpaseo/server/dist/server/terminal-worker/terminal-worker.mjs").readText()
            assertTrue(workerMjs.contains("android: 107"))
            val sherpaEnvJs = File(tmpOut, "node_modules/@getpaseo/server/dist/server/server/speech/providers/local/sherpa/sherpa-runtime-env.js").readText()
            assertTrue(sherpaEnvJs.contains("platform === \"android\""))
            val sherpaDlJs = File(tmpOut, "node_modules/@getpaseo/server/dist/server/server/speech/providers/local/sherpa/model-downloader.js").readText()
            assertTrue(sherpaDlJs.contains(".bz2"))
            val manageProvidersJs = File(tmpOut, "scripts/manage-providers.mjs").readText()
            assertTrue(manageProvidersJs.contains("@earendil-works/pi-coding-agent"))
            assertTrue(manageProvidersJs.contains("dist/bundle/cli.js"))
            assertTrue(manageProvidersJs.contains("installLocalVoice"))
        } finally {
            tmpOut.deleteRecursively()
        }
    }

    @Test
    fun parsesPaseoAccessSnapshotAndInviteResponses() {
        val statusJson = JSONObject(
            """
            {
              "mode": "protected",
              "relayRequiresAuth": true,
              "account": { "id": "owner", "service": false, "label": "Owner" }
            }
            """.trimIndent(),
        )
        val lsJson = JSONObject(
            """
            {
              "accounts": [
                {
                  "id": "owner",
                  "label": "Owner",
                  "role": "owner",
                  "service": false,
                  "devices": [
                    { "id": "cred_123", "label": "25053PC47G", "clientType": "app", "lastUsedAt": "2026-12-30T07:00:00.000Z" }
                  ]
                },
                {
                  "id": "acc_plugin",
                  "label": "cloudflared-tunnel",
                  "role": "service",
                  "service": true,
                  "devices": []
                }
              ],
              "invitations": [
                { "id": "inv_abc", "kind": "existing_account", "target": "owner", "expiresAt": "2026-12-31T07:00:00.000Z" }
              ]
            }
            """.trimIndent(),
        )
        val snap = LocalPaseoDaemonManager.parseAccessSnapshot(statusJson, lsJson)
        assertTrue(snap.loaded)
        assertTrue(snap.accessControlOn)
        assertTrue(snap.relayRequiresAuth)
        assertEquals("Owner", snap.ownerLabel)
        assertEquals(1, snap.ownerAccount?.devices?.size)
        assertEquals("25053PC47G", snap.ownerAccount?.devices?.first()?.label)
        assertTrue(snap.otherAccounts.isEmpty())
        assertEquals(1, snap.invitations.size)
        assertEquals("inv_abc", snap.invitations.first().id)

        val inviteJson = JSONObject(
            """
            {
              "invitationId": "inv_xyz",
              "token": "paseo_inv_tok",
              "expiresAt": "2026-12-31T07:00:00.000Z",
              "links": {
                "app": "https://app.paseo.sh/#offer=abc",
                "relay": "paseo+relay://relay.paseo.sh/srv_1"
              }
            }
            """.trimIndent(),
        )
        val inv = LocalPaseoDaemonManager.parseCreatedInvite(inviteJson)
        assertEquals("inv_xyz", inv.invitationId)
        assertEquals("https://app.paseo.sh/#offer=abc", inv.appUrl)
        assertEquals("paseo+relay://relay.paseo.sh/srv_1", inv.relayUri)
    }

    @Test
    fun gitBinariesHaveNoTermuxSystemConfigPaths() {
        val jniDir = File("src/main/jniLibs/arm64-v8a")
        if (!jniDir.exists()) return
        val forbidden = listOf(
            "/data/data/com.termux/files/usr/etc/gitconfig\u0000",
            "/data/data/com.termux/files/usr/etc/gitattributes\u0000",
            "/data/data/com.termux/files/usr/libexec/git-core\u0000",
            "/data/data/com.termux/files/usr/share/git-core/templates\u0000",
            "/data/data/com.termux/files/usr/bin/sh\u0000",
        )
        for (name in listOf("libgit_bin.so", "libgit_remote_https.so")) {
            val file = File(jniDir, name)
            assertTrue("Missing $name", file.exists())
            val raw = file.readBytes().toString(Charsets.ISO_8859_1)
            for (needle in forbidden) {
                assertFalse("Found unpatched ${needle.trimEnd('\u0000')} in $name", raw.contains(needle))
            }
        }
        val nodeFile = File(jniDir, "libnode_bin.so")
        assertTrue("Missing libnode_bin.so", nodeFile.exists())
        assertTrue("Missing libffmpeg_bin.so", File(jniDir, "libffmpeg_bin.so").exists())
        val nodeRaw = nodeFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("Unpatched Termux sh in libnode_bin.so", nodeRaw.contains("/data/data/com.termux/files/usr/bin/sh"))
        assertFalse("Unpatched Termux bash in libnode_bin.so", nodeRaw.contains("/data/data/com.termux/files/usr/bin/bash"))
    }

    @Test
    fun buildConfigJsonStripsMissingAbsoluteProviderCommands() {
        val existing = """
            {
              "agents": {
                "providers": {
                  "codex": { "enabled": true, "command": ["/nonexistent/account-switcher/bin/codex-launcher"] },
                  "claude": { "enabled": true, "command": ["/nonexistent/account-switcher/bin/claude-launcher"] },
                  "opencode": { "enabled": true, "command": ["opencode"] }
                }
              }
            }
        """.trimIndent()
        val out = org.json.JSONObject(
            LocalPaseoDaemonManager.buildConfigJson(
                existingJson = existing,
                bcryptHash = "",
                relayEnabled = true,
            ),
        )
        val providers = out.getJSONObject("agents").getJSONObject("providers")
        assertFalse(providers.getJSONObject("codex").has("command"))
        assertFalse(providers.getJSONObject("claude").has("command"))
        assertTrue(providers.getJSONObject("opencode").has("command"))
    }

    @Test
    fun extractsEmbeddedComputerlyAndRegistersMcpAcrossAllProviders() {
        val archive = File("src/main/assets/computerly/computerly.tgz")
        assertTrue("Missing embedded computerly.tgz asset", archive.exists())
        val tmpRoot = Files.createTempDirectory("paseolly-computerly-test").toFile()
        try {
            val compDir = File(tmpRoot, "computerly")
            compDir.mkdirs()
            archive.inputStream().buffered().use { raw ->
                GZIPInputStream(raw).use { gz ->
                    LocalPaseoDaemonManager.extractTar(gz, compDir)
                }
            }
            assertTrue(File(compDir, "bin/computerly-mcp.mjs").exists())
            assertTrue(File(compDir, "src/platform/android/backend.ts").exists())
            assertTrue(File(compDir, "src/platform/android/helper.ts").exists())

            val userHome = File(tmpRoot, "user-home").apply { mkdirs() }
            val paseoHome = File(tmpRoot, "paseo-home").apply { mkdirs() }
            // Seed an existing MCP server to ensure registration preserves it
            val shared = File(userHome, ".agents/mcps/mcp.json").apply {
                parentFile?.mkdirs()
                writeText("""{"mcpServers":{"existing":{"url":"https://example.com"}}}""")
            }
            val updated = LocalPaseoDaemonManager.registerComputerlyMcpConfigs(
                userHomeDir = userHome,
                paseoHomeDir = paseoHome,
                nodeBinPath = "/data/user/0/com.paseolly.app/files/paseo-daemon/bin/node",
                computerlyDir = compDir,
            )
            assertEquals(8, updated.size)

            val sharedJson = JSONObject(shared.readText())
            assertTrue(sharedJson.getJSONObject("mcpServers").has("existing"))
            val compShared = sharedJson.getJSONObject("mcpServers").getJSONObject("computerly")
            assertEquals("/data/user/0/com.paseolly.app/files/paseo-daemon/bin/node", compShared.getString("command"))
            assertTrue(compShared.getJSONArray("args").getString(1).endsWith("bin/computerly-mcp.mjs"))

            val claudeJson = JSONObject(File(userHome, ".claude.json").readText())
            assertEquals("stdio", claudeJson.getJSONObject("mcpServers").getJSONObject("computerly").getString("type"))

            val codexToml = File(userHome, ".codex/config.toml").readText()
            assertTrue(codexToml.contains("[mcp_servers.computerly]"))

            val ocJson = JSONObject(File(userHome, ".config/opencode/opencode.json").readText())
            assertEquals("local", ocJson.getJSONObject("mcp").getJSONObject("computerly").getString("type"))

            val agJson = JSONObject(File(paseoHome, "plugin-data/antigravitly/mcp.json").readText())
            assertTrue(agJson.getJSONObject("mcpServers").has("computerly"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun discoversPreinstalledAntigravitlyAndAllHostPluginsAndAppliesUpdateChecks() {
        val tmpRoot = Files.createTempDirectory("paseolly-plugins-test").toFile()
        try {
            val paseoHome = File(tmpRoot, "paseo-home").apply { mkdirs() }
            val daemonDir = File(tmpRoot, "daemon").apply { mkdirs() }
            val overridesDir = File(tmpRoot, "overrides").apply { mkdirs() }

            // Pre-installed Antigravitly inside daemonDir
            val agDir = File(daemonDir, "plugins/antigravitly").apply { mkdirs() }
            File(agDir, "paseo-plugin.json").writeText("""{"id":"antigravitly","name":"Antigravitly"}""")
            File(agDir, "package.json").writeText("""{"name":"antigravitly","version":"1.0.21"}""")

            // User-installed git plugin (ringly) + disabled plugin (vocally)
            val ringlyDir = File(paseoHome, "plugins/ringly/checkout/plugin").apply { mkdirs() }
            File(ringlyDir, "paseo-plugin.json").writeText("""{"id":"ringly","name":"Ringly"}""")
            File(ringlyDir, "package.json").writeText("""{"name":"ringly","version":"2.2.6"}""")

            val vocallyDir = File(paseoHome, "plugins/vocally/checkout").apply { mkdirs() }
            File(vocallyDir, "paseo-plugin.json").writeText("""{"id":"vocally","name":"Vocally"}""")
            File(vocallyDir, "package.json").writeText("""{"name":"vocally","version":"1.2.0"}""")

            File(paseoHome, "config.json").writeText(
                JSONObject()
                    .put(
                        "plugins",
                        JSONObject()
                            .put("antigravitly", JSONObject().put("source", "directory").put("path", agDir.absolutePath).put("enabled", true))
                            .put("vocally", JSONObject().put("source", "directory").put("path", vocallyDir.absolutePath).put("enabled", false))
                            .put("ringly", JSONObject().put("source", "directory").put("path", ringlyDir.absolutePath).put("enabled", true)),
                    )
                    .toString(),
            )
            File(paseoHome, "plugins/sources.json").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    {
                      "ringly": { "kind": "git", "remote": "https://github.com/iolmoapp/ringly.git" },
                      "vocally": { "kind": "git", "remote": "https://github.com/iolmoapp/vocally.git" }
                    }
                    """.trimIndent(),
                )
            }

            val discovered = HybridUpdater.discoverInstalledPlugins(
                paseoHomeDir = paseoHome,
                daemonDir = daemonDir,
                overridesDir = overridesDir,
                bundledAntigravitlyVer = "1.0.21",
            )
            assertEquals(listOf("antigravitly", "ringly", "vocally"), discovered.map { it.id })
            assertTrue(discovered[0].preinstalled)
            assertEquals("preinstalled", discovered[0].sourceKind)
            assertEquals("1.0.21", discovered[0].installedVersion)

            assertFalse(discovered[1].preinstalled)
            assertEquals("git", discovered[1].sourceKind)
            assertEquals("2.2.6", discovered[1].installedVersion)
            assertTrue(discovered[1].updatable)
            assertTrue(discovered[1].enabled)

            assertFalse(discovered[2].enabled)
            assertEquals("git", discovered[2].sourceKind)

            // Apply `paseo plugin update --all --check --json` output
            val updateItem = JSONObject(
                """
                {
                  "id": "ringly",
                  "outcome": "update",
                  "current": {
                    "identity": { "kind": "git", "remote": "https://github.com/iolmoapp/ringly.git", "pluginPath": "plugin" },
                    "currentRevision": "1111111aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                  },
                  "target": { "kind": "git", "commit": "2222222bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" }
                }
                """.trimIndent(),
            )
            val checked = HybridUpdater.applyPluginUpdateCheckItem(discovered[1], updateItem) { _, _, _ -> "2.2.7" }
            assertTrue(checked.updateAvailable)
            assertEquals("2.2.7", checked.latestVersion)
            assertEquals("2222222bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", checked.targetRevision)

            // Fallback to short commit SHA when package.json version cannot be fetched
            val checkedSha = HybridUpdater.applyPluginUpdateCheckItem(discovered[1], updateItem) { _, _, _ -> null }
            assertTrue(checkedSha.updateAvailable)
            assertEquals("2222222", checkedSha.latestVersion)

            // GitHub raw package.json URL builder handles subpath and root plugins
            assertEquals(
                "https://raw.githubusercontent.com/iolmoapp/ringly/abcdef1/plugin/package.json",
                HybridUpdater.buildGithubRawPackageJsonUrl("https://github.com/iolmoapp/ringly.git", "abcdef1", "plugin"),
            )
            assertEquals(
                "https://raw.githubusercontent.com/iolmoapp/vocally/abcdef1/package.json",
                HybridUpdater.buildGithubRawPackageJsonUrl("https://github.com/iolmoapp/vocally.git", "abcdef1", "."),
            )
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun parsesProcStatAndSelectsAllManagedDaemonAndOrphanedWorkersWithoutKillingAppJvm() {
        val parsed = LocalPaseoDaemonManager.parseProcStatPpidAndComm("16377 (Paseo Daemon) S 16352 16275 16275 0 -1 4194304")
        assertEquals(16352 to "Paseo Daemon", parsed)

        val procs = listOf(
            LocalPaseoDaemonManager.ProcInfo(8173, 1655, "om.paseolly.app", "com.paseolly.app"),
            LocalPaseoDaemonManager.ProcInfo(16275, 8173, "libnode_bin.so", "/data/app/lib/arm64/libnode_bin.so /data/user/0/com.paseolly.app/files/paseo-daemon/node_modules/@getpaseo/cli/bin/paseo daemon run"),
            LocalPaseoDaemonManager.ProcInfo(16352, 16275, "Paseo Superviso", "Paseo Supervisor"),
            LocalPaseoDaemonManager.ProcInfo(16377, 16352, "Paseo Daemon", "Paseo Daemon"),
            LocalPaseoDaemonManager.ProcInfo(16424, 1, "libnode_bin.so", "/data/app/lib/arm64/libnode_bin.so /data/user/0/com.paseolly.app/files/paseo-home/terminal-worker/terminal-worker.mjs"),
            LocalPaseoDaemonManager.ProcInfo(22277, 16424, "sh", "sh"),
            LocalPaseoDaemonManager.ProcInfo(23431, 1, "libnode_bin.so", "/data/app/lib/arm64/libnode_bin.so /data/user/0/com.paseolly.app/files/paseo-user-home/.pi/agent/whatsapp/daemon.mjs"),
            LocalPaseoDaemonManager.ProcInfo(17055, 16377, "bun", "bun /data/user/0/com.paseolly.app/files/paseo-daemon-overrides/providers/opencode/index.js serve"),
            LocalPaseoDaemonManager.ProcInfo(24195, 17055, "node", "node /data/user/0/com.paseolly.app/files/paseo-home/plugin-data/mcpsly/bin/mcp-bridge.mjs"),
            LocalPaseoDaemonManager.ProcInfo(99999, 1, "unrelated", "/system/bin/unrelated"),
        )
        val targets = LocalPaseoDaemonManager.selectManagedChildPidsToTerminate(
            procs = procs,
            selfPid = 8173,
            packageName = "com.paseolly.app",
            ownedPathPrefixes = listOf(
                "/data/user/0/com.paseolly.app/files",
                "/data/app/lib/arm64",
                "/data/user/0/com.paseolly.app/cache",
            ),
        )
        assertFalse("Must never terminate Paseolly app JVM", 8173 in targets)
        assertFalse("Must never terminate unrelated process", 99999 in targets)
        assertEquals(setOf(16275, 16352, 16377, 16424, 22277, 23431, 17055, 24195), targets)
    }
}
