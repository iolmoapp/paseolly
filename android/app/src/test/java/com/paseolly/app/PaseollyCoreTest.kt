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
    }

    @Test
    fun hybridUpdaterDecidesCorrectTierBetweenJsOnlyAndApkRebuild() {
        assertTrue(HybridUpdater.compareSemver("v1.0.2", "1.0.1") > 0)
        assertEquals(0, HybridUpdater.compareSemver("v1.0.0", "1.0.0"))
        assertTrue(HybridUpdater.compareSemver("1.0.0", "1.1.0") < 0)

        // When only JS providers changed (no newer APK release), use fast on-phone JS update!
        assertEquals(
            UpdateActionKind.JS_ONLY_UPDATE,
            HybridUpdater.decideUpdateAction(
                installedAppVersion = "1.0.0",
                latestReleaseTag = "v1.0.0",
                apkDownloadUrl = "https://github.com/iolmoapp/paseolly/releases/download/v1.0.0/Paseolly-v1.0.0.apk",
                jsOutdatedIds = listOf("pi", "gem"),
            ),
        )

        // When a native provider triggered a new CI APK release, require APK update!
        assertEquals(
            UpdateActionKind.APK_UPDATE_REQUIRED,
            HybridUpdater.decideUpdateAction(
                installedAppVersion = "1.0.0",
                latestReleaseTag = "v1.0.1",
                apkDownloadUrl = "https://github.com/iolmoapp/paseolly/releases/download/v1.0.1/Paseolly-v1.0.1.apk",
                jsOutdatedIds = listOf("pi"),
            ),
        )

        // Nothing outdated -> UP_TO_DATE
        assertEquals(
            UpdateActionKind.UP_TO_DATE,
            HybridUpdater.decideUpdateAction(
                installedAppVersion = "1.0.1",
                latestReleaseTag = "v1.0.1",
                apkDownloadUrl = "https://github.com/iolmoapp/paseolly/releases/download/v1.0.1/Paseolly-v1.0.1.apk",
                jsOutdatedIds = emptyList(),
            ),
        )
    }

    @Test
    fun extractsBundledRuntimeWithAllSixProvidersAndPatchedHostName() {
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
            assertTrue(File(tmpOut, "node_modules/bcryptjs/package.json").exists())
            assertTrue(File(tmpOut, "npm/bin/npm-cli.js").exists())
            assertTrue(File(tmpOut, "providers/claude/cli.js").exists())
            assertTrue(File(tmpOut, "providers/pi/node_modules/@mariozechner/pi-coding-agent/dist/cli.js").exists())
            assertTrue(File(tmpOut, "providers/gem/bin/gem.mjs").exists())
            assertTrue(File(tmpOut, "providers/opencode/index.js").exists())
            assertTrue(File(tmpOut, "providers/opencode/.native-links.json").exists())
            assertTrue(File(tmpOut, "plugins/antigravitly/paseo-plugin.json").exists())
            assertFalse(File(tmpOut, "plugins/ringly").exists())
            assertTrue(File(tmpOut, "bundled-versions.json").exists())
            assertTrue(File(tmpOut, "cert.pem").exists())
            val hostNameJs = File(tmpOut, "node_modules/@getpaseo/server/dist/server/server/host-name.js").readText()
            assertTrue(hostNameJs.contains("host-name.txt"))
            assertTrue(hostNameJs.contains("\"Local\""))
        } finally {
            tmpOut.deleteRecursively()
        }
    }
}
