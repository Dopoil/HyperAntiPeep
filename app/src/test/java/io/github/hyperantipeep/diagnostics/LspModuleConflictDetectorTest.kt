package io.github.hyperantipeep.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LspModuleConflictDetectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildSyntheticApk(
        fileName: String,
        entries: Map<String, ByteArray>,
    ): File {
        val file = tempFolder.newFile(fileName)
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun parseScopeListNormalizesDelimitersCommentsAndWhitespace() {
        val parsed = LspModuleConflictDetector.parseScopeList(
            """
            # System scopes
            com.android.systemui
            com.miui.notification # inline comment
            com.android.incallui; android, system
            """.trimIndent()
        )
        assertEquals(
            setOf(
                "com.android.systemui",
                "com.miui.notification",
                "com.android.incallui",
                "android",
                "system",
            ),
            parsed,
        )
    }

    @Test
    fun streamScannerMatchesTokensSplitAcrossChunkBoundary() {
        val prefix = ByteArray(120) { 'A'.code.toByte() }
        val token = "HeadsUpSensitiveManager".toByteArray(Charsets.US_ASCII)
        val mid = ByteArray(115) { 'B'.code.toByte() }
        val token2 = "miui.focus.param".toByteArray(Charsets.US_ASCII)
        val payload = prefix + token + mid + token2

        val matched = linkedSetOf<String>()
        LspModuleConflictDetector.scanStreamForTokens(
            stream = ByteArrayInputStream(payload),
            matchedOut = matched,
            chunkSize = 128, // forces token to straddle byte 128 exactly
        )

        assertTrue("Token split across chunk boundary must match", "HeadsUpSensitiveManager" in matched)
        assertTrue("Second token across boundary must match", "miui.focus.param" in matched)
    }

    @Test
    fun detectsAllFourConflictDomainsForModernAndLegacyModules() {
        // 1. Modern libxposed module hooking HeadsUp + Lockscreen row height
        val headsUpApk = buildSyntheticApk(
            "systemui_tweaker.apk",
            mapOf(
                "META-INF/xposed/module.prop" to "minApiVersion=100\n".toByteArray(),
                "META-INF/xposed/scope.list" to "com.android.systemui\n".toByteArray(),
                "classes.dex" to "dex\u0000...HeadsUpSensitiveManager...ExpandableNotificationRow...setActualHeight...".toByteArray(),
            ),
        )
        val headsUpHit = LspModuleConflictDetector.inspectApkFile(
            apkFile = headsUpApk,
            packageName = "com.example.tweaker",
            appLabel = "HyperTweaker",
        )
        assertNotNull(headsUpHit)
        assertEquals(ConflictSeverity.HIGH, headsUpHit!!.severity)
        assertEquals(
            listOf(ConflictDomain.HEADS_UP_AON, ConflictDomain.LOCKSCREEN_REDACTION),
            headsUpHit.domains,
        )
        assertEquals(listOf("com.android.systemui"), headsUpHit.matchedScopes)

        // 2. Legacy Xposed HyperIsland forwarder scoping android/system
        val islandApk = buildSyntheticApk(
            "hyper_island.apk",
            mapOf(
                "assets/xposed_init" to "com.example.island.HookInit\n".toByteArray(),
                "classes2.dex" to "dex\u0000...miui.focus.param...hyperisland_dispatcher...".toByteArray(),
            ),
        )
        val islandHit = LspModuleConflictDetector.inspectApkFile(
            apkFile = islandApk,
            packageName = "com.example.island",
            appLabel = "超级岛转发",
            manifestIsXposed = true,
            manifestDeclaredScopes = setOf("android", "com.android.systemui"),
        )
        assertNotNull(islandHit)
        assertEquals(ConflictSeverity.HIGH, islandHit!!.severity)
        assertEquals(listOf(ConflictDomain.FOCUS_ISLAND), islandHit.domains)

        // 3. Row-height-only SystemUI modifier -> MEDIUM severity LOCKSCREEN_REDACTION
        val rowHeightApk = buildSyntheticApk(
            "row_height.apk",
            mapOf(
                "META-INF/xposed/module.prop" to "minApiVersion=100\n".toByteArray(),
                "META-INF/xposed/scope.list" to "com.android.systemui\n".toByteArray(),
                "classes.dex" to "dex\u0000...ExpandableNotificationRow...setActualHeight...".toByteArray(),
            ),
        )
        val rowHeightHit = LspModuleConflictDetector.inspectApkFile(
            apkFile = rowHeightApk,
            packageName = "com.example.rowheight",
            appLabel = "RowHeightMod",
        )
        assertNotNull(rowHeightHit)
        assertEquals(ConflictSeverity.MEDIUM, rowHeightHit!!.severity)
        assertEquals(listOf(ConflictDomain.LOCKSCREEN_REDACTION), rowHeightHit.domains)

        // 4. InCallUI floating banner module -> MEDIUM severity INCALL_FLOATING
        val incallApk = buildSyntheticApk(
            "incall_mod.apk",
            mapOf(
                "META-INF/xposed/module.prop" to "minApiVersion=100\n".toByteArray(),
                "META-INF/xposed/scope.list" to "com.android.incallui\n".toByteArray(),
                "classes.dex" to "dex\u0000...InCallPresenter...FloatingCall...".toByteArray(),
            ),
        )
        val incallHit = LspModuleConflictDetector.inspectApkFile(
            apkFile = incallApk,
            packageName = "com.example.incallmod",
            appLabel = "InCallMod",
        )
        assertNotNull(incallHit)
        assertEquals(ConflictSeverity.MEDIUM, incallHit!!.severity)
        assertEquals(listOf(ConflictDomain.INCALL_FLOATING), incallHit.domains)
    }

    @Test
    fun zeroFalsePositivesForUnrelatedSystemUiModulesNonOverlappingScopesAndRegularApps() {
        // 1. Unrelated SystemUI Xposed module (gesture bar / statusbar lyrics / font) -> NULL
        val unrelatedSysUiApk = buildSyntheticApk(
            "gesture_bar.apk",
            mapOf(
                "META-INF/xposed/module.prop" to "minApiVersion=100\n".toByteArray(),
                "META-INF/xposed/scope.list" to "com.android.systemui\n".toByteArray(),
                "classes.dex" to "dex\u0000...NavigationBarView...StatusBarLyric...ClockView...StatusBarNotifier...".toByteArray(),
            ),
        )
        assertNull(
            LspModuleConflictDetector.inspectApkFile(
                apkFile = unrelatedSysUiApk,
                packageName = "com.example.nogesturebar",
                appLabel = "隐藏小白条",
            )
        )

        // 2. Xposed module targeting unrelated app (WeChat) even with matching symbol string -> NULL
        val wechatOnlyApk = buildSyntheticApk(
            "wechat_mod.apk",
            mapOf(
                "META-INF/xposed/module.prop" to "minApiVersion=100\n".toByteArray(),
                "META-INF/xposed/scope.list" to "com.tencent.mm\n".toByteArray(),
                "classes.dex" to "dex\u0000...HeadsUpSensitiveManager...miui.focus.param...".toByteArray(),
            ),
        )
        assertNull(
            LspModuleConflictDetector.inspectApkFile(
                apkFile = wechatOnlyApk,
                packageName = "com.example.wechatmod",
                appLabel = "WeChat Helper",
            )
        )

        // 3. Regular non-Xposed app containing matching strings -> NULL
        val regularAppApk = buildSyntheticApk(
            "regular_app.apk",
            mapOf(
                "classes.dex" to "dex\u0000...HeadsUpSensitiveManager...miui.focus.param...".toByteArray(),
            ),
        )
        assertNull(
            LspModuleConflictDetector.inspectApkFile(
                apkFile = regularAppApk,
                packageName = "com.example.regular",
                appLabel = "Regular App",
                manifestIsXposed = false,
            )
        )
    }

    @Test
    fun wireSerializationRoundTripsModulesRuntimeSignalsAndSanitizesControlChars() {
        val original = DiagnosticConflictReport(
            modules = listOf(
                ConflictModuleInfo(
                    packageName = "com.example.island",
                    appLabel = "超级岛\t增强\n模块",
                    severity = ConflictSeverity.HIGH,
                    domains = listOf(ConflictDomain.FOCUS_ISLAND, ConflictDomain.HEADS_UP_AON),
                    matchedScopes = listOf("android", "com.android.systemui"),
                ),
            ),
            runtimeSignals = RuntimeDiagnosticSignals(
                imFocusSkipCount = 4,
                lastImFocusPackage = "com.tencent.mm",
                nativeSwitchOffSkipCount = 2,
            ),
            scannedViaSystemBridge = true,
        )

        val encoded = LspModuleConflictDetector.encodeReport(original)
        val decoded = LspModuleConflictDetector.decodeReport(encoded, scannedViaSystemBridge = true)
        assertNotNull(decoded)
        assertEquals(true, decoded!!.scannedViaSystemBridge)
        assertEquals(4, decoded.runtimeSignals.imFocusSkipCount)
        assertEquals("com.tencent.mm", decoded.runtimeSignals.lastImFocusPackage)
        assertEquals(2, decoded.runtimeSignals.nativeSwitchOffSkipCount)
        assertEquals(1, decoded.modules.size)
        assertEquals("com.example.island", decoded.modules[0].packageName)
        assertEquals("超级岛 增强 模块", decoded.modules[0].appLabel)
        assertEquals(ConflictSeverity.HIGH, decoded.modules[0].severity)
        assertEquals(listOf(ConflictDomain.FOCUS_ISLAND, ConflictDomain.HEADS_UP_AON), decoded.modules[0].domains)
        assertEquals(listOf("android", "com.android.systemui"), decoded.modules[0].matchedScopes)
        assertTrue(decoded.hasAnyIssue)
        assertTrue(decoded.hasHighRisk)

        // Empty report round-trips cleanly with hasAnyIssue == false
        val emptyEncoded = LspModuleConflictDetector.encodeReport(DiagnosticConflictReport.EMPTY)
        val emptyDecoded = LspModuleConflictDetector.decodeReport(emptyEncoded, scannedViaSystemBridge = true)
        assertNotNull(emptyDecoded)
        assertFalse(emptyDecoded!!.hasAnyIssue)
        assertEquals(0, emptyDecoded.issueCount)
    }

    @Test
    fun knownImPackageGuardAvoidsFalsePositivesOnNativeDeliveryFocusApps() {
        assertTrue(LspModuleConflictDetector.isKnownImPackage("com.tencent.mm"))
        assertTrue(LspModuleConflictDetector.isKnownImPackage("com.tencent.mobileqq"))
        assertTrue(LspModuleConflictDetector.isKnownImPackage("org.telegram.messenger"))

        // Delivery / ride-hailing / system apps legitimately send native HyperOS Focus notifications
        assertFalse(LspModuleConflictDetector.isKnownImPackage("com.sankuai.meituan"))
        assertFalse(LspModuleConflictDetector.isKnownImPackage("com.sdu.didi.psnger"))
        assertFalse(LspModuleConflictDetector.isKnownImPackage("com.android.systemui"))
        assertFalse(LspModuleConflictDetector.isKnownImPackage(null))
    }
}
