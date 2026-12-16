package io.github.hyperantipeep.diagnostics

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

enum class ConflictSeverity(val wireCode: Int, val label: String) {
    HIGH(2, "高风险"),
    MEDIUM(1, "中风险");

    companion object {
        fun fromWire(code: Int): ConflictSeverity =
            entries.firstOrNull { it.wireCode == code } ?: MEDIUM
    }
}

enum class ConflictDomain(
    val wireId: String,
    val title: String,
    val impactSummary: String,
    val defaultSeverity: ConflictSeverity,
) {
    HEADS_UP_AON(
        wireId = "heads_up_aon",
        title = "悬浮通知防偷窥链",
        impactSummary = "可能干扰悬浮通知防偷窥隐藏/展开判定或横幅展示",
        defaultSeverity = ConflictSeverity.HIGH,
    ),
    FOCUS_ISLAND(
        wireId = "focus_island",
        title = "超级岛 / 焦点通知链",
        impactSummary = "可能将普通聊天悬浮通知转为超级岛或焦点通知，导致本模块按焦点通知规则跳过防偷窥",
        defaultSeverity = ConflictSeverity.HIGH,
    ),
    LOCKSCREEN_REDACTION(
        wireId = "lockscreen_redaction",
        title = "锁屏敏感通知 / 通知视图链",
        impactSummary = "可能干扰锁屏通知隐私展开，或与悬浮通知高度、下拉小窗动效产生叠加冲突",
        defaultSeverity = ConflictSeverity.MEDIUM,
    ),
    INCALL_FLOATING(
        wireId = "incall_floating",
        title = "悬浮来电链",
        impactSummary = "可能影响悬浮来电横幅或超级岛来电界面的隐私遮挡",
        defaultSeverity = ConflictSeverity.MEDIUM,
    );

    companion object {
        fun fromWire(id: String): ConflictDomain? = entries.firstOrNull { it.wireId == id }
    }
}

data class ConflictModuleInfo(
    val packageName: String,
    val appLabel: String,
    val severity: ConflictSeverity,
    val domains: List<ConflictDomain>,
    val matchedScopes: List<String>,
)

data class RuntimeDiagnosticSignals(
    val imFocusSkipCount: Int = 0,
    val lastImFocusPackage: String = "",
    val nativeSwitchOffSkipCount: Int = 0,
) {
    val hasImFocusAnomaly: Boolean get() = imFocusSkipCount > 0 && lastImFocusPackage.isNotBlank()
    val hasNativeSwitchOffSkips: Boolean get() = nativeSwitchOffSkipCount > 0
    val hasAnyAlert: Boolean get() = hasImFocusAnomaly || hasNativeSwitchOffSkips

    companion object {
        val EMPTY = RuntimeDiagnosticSignals()
    }
}

data class DiagnosticConflictReport(
    val modules: List<ConflictModuleInfo> = emptyList(),
    val runtimeSignals: RuntimeDiagnosticSignals = RuntimeDiagnosticSignals.EMPTY,
    val scannedViaSystemBridge: Boolean = false,
) {
    val hasAnyIssue: Boolean
        get() = modules.isNotEmpty() || runtimeSignals.hasAnyAlert

    val hasHighRisk: Boolean
        get() = modules.any { it.severity == ConflictSeverity.HIGH } || runtimeSignals.hasImFocusAnomaly

    val issueCount: Int
        get() = modules.size +
            (if (runtimeSignals.hasImFocusAnomaly) 1 else 0) +
            (if (runtimeSignals.hasNativeSwitchOffSkips) 1 else 0)

    companion object {
        val EMPTY = DiagnosticConflictReport()
    }
}

/**
 * Zero-root LSPosed module conflict detector using standard `PackageManager` metadata,
 * modern libxposed (`META-INF/xposed/module.prop` & `scope.list`) & legacy
 * (`xposedmodule` / `xposedscope`) descriptors, and bounded 64 KB streaming DEX ASCII
 * symbol fingerprinting.
 *
 * Designed to run either inside `system_server` (immune to Hide My Applist filtering, cached by
 * `(packageName, lastUpdateTime)`) or locally on `Dispatchers.IO` inside the companion app as a
 * pre-activation fallback.
 *
 * Zero-false-positive guarantee:
 * - Never flags unrelated SystemUI / framework modules (gesture bar, lyrics, fonts, tombstones,
 *   ad-blockers, etc.) merely for scoping `com.android.systemui`.
 * - Requires BOTH Xposed module identity + overlapping target scope (or undeclared legacy scope)
 *   + concrete notification / AON / lockscreen / InCallUI Hook symbol matches in `classes*.dex`.
 */
object LspModuleConflictDetector {
    private const val CHUNK_SIZE_BYTES = 65_536
    private const val OVERLAP_TAIL_BYTES = 64
    private const val MAX_DEX_ENTRIES_PER_APK = 16
    private const val MAX_DEX_BYTES_PER_APK = 24L * 1024L * 1024L
    private const val MAX_SCOPE_FILE_BYTES = 32 * 1024

    private const val SCOPE_SYSTEM_UI = "com.android.systemui"
    private const val SCOPE_NOTIFICATION_CENTER = "com.miui.notification"
    private const val SCOPE_INCALL_UI = "com.android.incallui"
    private const val SCOPE_ANDROID = "android"
    private const val SCOPE_SYSTEM = "system"

    private val OVERLAPPING_SCOPES = setOf(
        SCOPE_SYSTEM_UI,
        SCOPE_NOTIFICATION_CENTER,
        SCOPE_INCALL_UI,
        SCOPE_ANDROID,
        SCOPE_SYSTEM,
    )

    private val UI_NOTIFICATION_SCOPES = setOf(SCOPE_SYSTEM_UI, SCOPE_NOTIFICATION_CENTER)
    private val FOCUS_SCOPES = setOf(SCOPE_SYSTEM_UI, SCOPE_NOTIFICATION_CENTER, SCOPE_ANDROID, SCOPE_SYSTEM)

    /**
     * Common IM / chat packages that do not emit native HyperOS Focus Notifications for regular
     * chat bubbles. If their heads-up notifications arrive with `mIsFocusNotification = true`,
     * it is a strong runtime signal that a third-party HyperIsland / focus forwarder rewrote them.
     */
    private val KNOWN_IM_PACKAGES = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.tencent.wework",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "com.whatsapp",
        "com.discord",
        "com.xingin.xhs",
        "com.sina.weibo",
        "com.android.mms",
    )

    // Domain 1: Heads-up notification & native AON anti-peep pipeline
    private val HEADS_UP_STRONG_TOKENS = listOf(
        "HeadsUpSensitiveManager",
        "MiAONManager",
        "support_multiple_faces_aon",
        "support_owner_faces_aon",
        "heads_up_hide_sensitive_feature",
        "makeAndLogHeadsUpDecision",
        "HeadsUpViewBinder",
        "BaseHeadsUpManager",
        "HeadsUpManagerImpl",
        "HeadsUpManagerPhone",
        "HeadsUpCoordinator",
        "hideSensitiveByAON",
        "setHideSensitive",
    )

    // Domain 2: HyperIsland / Focus notification forwarders
    private val FOCUS_STRONG_TOKENS = listOf(
        "miui.focus.param",
        "miui.focus.ticker",
        "hyperisland_dispatcher",
    )
    private const val FOCUS_FLAG_TOKEN = "mIsFocusNotification"
    private val FOCUS_COMPANION_TOKENS = listOf(
        "StatusBarNotification",
        "NotificationEntry",
        "ExpandableNotificationRow",
        "NotificationManagerService",
        "NotificationListenerService",
    )

    // Domain 3: Lockscreen redaction & notification row layout/height pipeline
    private val LOCKSCREEN_HIGH_TOKENS = listOf(
        "SensitiveContentCoordinator",
        "NotificationLockscreenUserManager",
        "needsRedaction",
        "getRedactionType",
        "hideSensitiveByAppLock",
        "LockScreenNotificationShowAll",
    )
    private const val ROW_BASE_TOKEN = "ExpandableNotificationRow"
    private val ROW_MUTATION_TOKENS = listOf(
        "mPublicLayout",
        "mPrivateLayout",
        "setActualHeight",
        "setHideSensitiveAnimIfInitialized",
    )

    // Domain 4: Floating InCallUI hooks (only checked when InCallUI is in scope or scope undeclared)
    private val INCALL_PRIMARY_TOKENS = listOf(
        "InCallPresenter",
        "AnswerFragment",
        "StatusBarNotifier",
        "FloatingCall",
        "HeadsUpCall",
        "InCallBanner",
    )
    private val INCALL_CONTEXT_TOKENS = listOf(
        "com.android.incallui",
        "InCallActivity",
        "InCallCard",
        "FloatWindow",
        "miui.focus.param",
    )

    private val ALL_TOKENS: List<String> = (
        HEADS_UP_STRONG_TOKENS +
            FOCUS_STRONG_TOKENS +
            listOf(FOCUS_FLAG_TOKEN) +
            FOCUS_COMPANION_TOKENS +
            LOCKSCREEN_HIGH_TOKENS +
            listOf(ROW_BASE_TOKEN) +
            ROW_MUTATION_TOKENS +
            INCALL_PRIMARY_TOKENS +
            INCALL_CONTEXT_TOKENS
        ).distinct()

    private class IndexedToken(
        val id: Int,
        val text: String,
        val bytes: ByteArray,
    )

    private val indexedTokens: List<IndexedToken> = ALL_TOKENS.mapIndexed { idx, token ->
        IndexedToken(idx, token, token.toByteArray(Charsets.US_ASCII))
    }

    private val tokenBucketsByFirstByte: Array<Array<IndexedToken>?> = Array<Array<IndexedToken>?>(256) { null }.apply {
        val grouped = indexedTokens.groupBy { it.bytes[0].toInt() and 0xFF }
        for ((firstByte, list) in grouped) {
            this[firstByte] = list.toTypedArray()
        }
    }

    data class ApkScanCacheEntry(
        val lastUpdateTime: Long,
        val result: ConflictModuleInfo?,
    )

    internal data class ClassificationResult(
        val domains: List<ConflictDomain>,
        val severity: ConflictSeverity,
    )

    fun isKnownImPackage(packageName: String?): Boolean {
        return !packageName.isNullOrBlank() && packageName in KNOWN_IM_PACKAGES
    }

    /**
     * Parses `META-INF/xposed/scope.list` or legacy delimiter-separated `xposedscope` text into
     * normalized package names.
     */
    fun parseScopeList(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw
            .split('\n', '\r', ';', ',')
            .asSequence()
            .map { line -> line.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /**
     * Pure JVM classifier mapping matched DEX ASCII tokens + declared Xposed scopes into
     * structured conflict domains and severity. Returns `null` when no conflict domain matches.
     */
    internal fun classifyFingerprints(
        matchedTokens: Set<String>,
        declaredScopes: Set<String>,
    ): ClassificationResult? {
        if (matchedTokens.isEmpty()) return null

        val hasDeclaredScopes = declaredScopes.isNotEmpty()
        val overlapsUiNotif = !hasDeclaredScopes || declaredScopes.any { it in UI_NOTIFICATION_SCOPES }
        val overlapsFocus = !hasDeclaredScopes || declaredScopes.any { it in FOCUS_SCOPES }
        val overlapsInCall = !hasDeclaredScopes || SCOPE_INCALL_UI in declaredScopes

        val domains = mutableListOf<ConflictDomain>()
        var severity: ConflictSeverity? = null

        fun addDomain(domain: ConflictDomain, sev: ConflictSeverity = domain.defaultSeverity) {
            if (domain !in domains) domains += domain
            if (severity == null || sev.wireCode > severity!!.wireCode) {
                severity = sev
            }
        }

        if (overlapsUiNotif && HEADS_UP_STRONG_TOKENS.any { it in matchedTokens }) {
            addDomain(ConflictDomain.HEADS_UP_AON, ConflictSeverity.HIGH)
        }

        val hitFocusStrong = FOCUS_STRONG_TOKENS.any { it in matchedTokens }
        val hitFocusCombo = FOCUS_FLAG_TOKEN in matchedTokens &&
            FOCUS_COMPANION_TOKENS.any { it in matchedTokens }
        if (overlapsFocus && (hitFocusStrong || hitFocusCombo)) {
            addDomain(ConflictDomain.FOCUS_ISLAND, ConflictSeverity.HIGH)
        }

        if (overlapsUiNotif) {
            val hitLockscreenHigh = LOCKSCREEN_HIGH_TOKENS.any { it in matchedTokens }
            val hitRowMutation = ROW_BASE_TOKEN in matchedTokens &&
                ROW_MUTATION_TOKENS.any { it in matchedTokens }
            if (hitLockscreenHigh) {
                addDomain(ConflictDomain.LOCKSCREEN_REDACTION, ConflictSeverity.HIGH)
            } else if (hitRowMutation) {
                addDomain(ConflictDomain.LOCKSCREEN_REDACTION, ConflictSeverity.MEDIUM)
            }
        }

        if (overlapsInCall) {
            val hitInCallPrimary = INCALL_PRIMARY_TOKENS.any { it in matchedTokens }
            val hitInCallContext = SCOPE_INCALL_UI in declaredScopes ||
                INCALL_CONTEXT_TOKENS.any { it in matchedTokens }
            if (hitInCallPrimary && hitInCallContext) {
                addDomain(ConflictDomain.INCALL_FLOATING, ConflictSeverity.MEDIUM)
            }
        }

        if (domains.isEmpty()) return null
        return ClassificationResult(
            domains = domains,
            severity = severity ?: ConflictSeverity.MEDIUM,
        )
    }

    /**
     * Scans an [InputStream] (typically a `classes*.dex` zip entry) with a rolling 64 KB buffer
     * and 64-byte boundary overlap so tokens split across chunk boundaries are always matched.
     *
     * @return total bytes scanned from [stream].
     */
    internal fun scanStreamForTokens(
        stream: InputStream,
        matchedOut: MutableSet<String>,
        maxBytes: Long = MAX_DEX_BYTES_PER_APK,
        chunkSize: Int = CHUNK_SIZE_BYTES,
    ): Long {
        if (maxBytes <= 0L) return 0L
        val effectiveChunk = chunkSize.coerceAtLeast(OVERLAP_TAIL_BYTES * 2)
        val buffer = ByteArray(OVERLAP_TAIL_BYTES + effectiveChunk)
        var carryLen = 0
        var totalRead = 0L

        while (totalRead < maxBytes && matchedOut.size < indexedTokens.size) {
            val toRead = minOf(effectiveChunk.toLong(), maxBytes - totalRead).toInt()
            val n = stream.read(buffer, carryLen, toRead)
            if (n <= 0) break
            totalRead += n
            val validLen = carryLen + n
            matchTokensInBuffer(buffer, validLen, matchedOut)

            carryLen = minOf(OVERLAP_TAIL_BYTES, validLen)
            System.arraycopy(buffer, validLen - carryLen, buffer, 0, carryLen)
        }
        return totalRead
    }

    private fun matchTokensInBuffer(
        buffer: ByteArray,
        length: Int,
        matchedOut: MutableSet<String>,
    ) {
        val buckets = tokenBucketsByFirstByte
        var i = 0
        while (i < length) {
            val candidates = buckets[buffer[i].toInt() and 0xFF]
            if (candidates != null) {
                for (token in candidates) {
                    if (token.text in matchedOut) continue
                    val target = token.bytes
                    val tLen = target.size
                    if (i + tLen > length) continue
                    var eq = true
                    var j = 1
                    while (j < tLen) {
                        if (buffer[i + j] != target[j]) {
                            eq = false
                            break
                        }
                        j++
                    }
                    if (eq) {
                        matchedOut.add(token.text)
                    }
                }
            }
            i++
        }
    }

    /**
     * Inspects a single APK file directly (pure JVM, usable both in unit tests and at runtime).
     *
     * @return `null` if not an Xposed module, scopes do not overlap, or no conflict symbols match.
     */
    internal fun inspectApkFile(
        apkFile: File,
        packageName: String,
        appLabel: String,
        manifestIsXposed: Boolean = false,
        manifestDeclaredScopes: Set<String> = emptySet(),
    ): ConflictModuleInfo? {
        return inspectApkFileLazy(
            apkFile = apkFile,
            packageName = packageName,
            labelProvider = { appLabel },
            manifestIsXposed = manifestIsXposed,
            manifestDeclaredScopes = manifestDeclaredScopes,
        )
    }

    private fun inspectApkFileLazy(
        apkFile: File,
        packageName: String,
        labelProvider: () -> String,
        manifestIsXposed: Boolean,
        manifestDeclaredScopes: Set<String>,
    ): ConflictModuleInfo? {
        if (!apkFile.isFile || !apkFile.canRead()) return null
        return runCatching {
            ZipFile(apkFile).use { zip ->
                val modernProp = zip.getEntry("META-INF/xposed/module.prop")
                val legacyInit = zip.getEntry("assets/xposed_init")
                val isXposedModule = manifestIsXposed || modernProp != null || legacyInit != null
                if (!isXposedModule) return@use null

                val combinedScopes = LinkedHashSet<String>(manifestDeclaredScopes)
                zip.getEntry("META-INF/xposed/scope.list")?.let { scopeEntry ->
                    if (scopeEntry.size in 1..MAX_SCOPE_FILE_BYTES) {
                        zip.getInputStream(scopeEntry).use { input ->
                            val raw = input.readBytes().toString(Charsets.UTF_8)
                            combinedScopes.addAll(parseScopeList(raw))
                        }
                    }
                }

                // Fast skip if scopes are explicitly declared and none overlap our target processes
                if (combinedScopes.isNotEmpty() && combinedScopes.none { it in OVERLAPPING_SCOPES }) {
                    return@use null
                }

                val matchedTokens = LinkedHashSet<String>()
                var dexEntriesScanned = 0
                var remainingBytes = MAX_DEX_BYTES_PER_APK
                val entries = zip.entries()
                while (entries.hasMoreElements() &&
                    dexEntriesScanned < MAX_DEX_ENTRIES_PER_APK &&
                    remainingBytes > 0L
                ) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (!name.startsWith("classes") || !name.endsWith(".dex") || '/' in name) {
                        continue
                    }
                    dexEntriesScanned++
                    zip.getInputStream(entry).use { dexStream ->
                        val scanned = scanStreamForTokens(dexStream, matchedTokens, maxBytes = remainingBytes)
                        remainingBytes -= scanned
                    }
                }

                val classification = classifyFingerprints(matchedTokens, combinedScopes) ?: return@use null
                val overlappingScopes = if (combinedScopes.isEmpty()) {
                    emptyList()
                } else {
                    combinedScopes.filter { it in OVERLAPPING_SCOPES }.sorted()
                }
                val resolvedLabel = runCatching { labelProvider().trim() }.getOrDefault("")
                ConflictModuleInfo(
                    packageName = packageName,
                    appLabel = resolvedLabel.ifBlank { packageName },
                    severity = classification.severity,
                    domains = classification.domains,
                    matchedScopes = overlappingScopes,
                )
            }
        }.getOrNull()
    }

    /**
     * Scans installed non-system user packages via [PackageManager], reusing per-APK
     * `(packageName, lastUpdateTime)` results in [apkCache] so unchanged modules incur zero disk I/O
     * on repeated diagnostic refreshes.
     */
    fun scanInstalledModules(
        context: Context,
        selfPackageName: String,
        apkCache: ConcurrentHashMap<String, ApkScanCacheEntry>? = null,
    ): List<ConflictModuleInfo> {
        val pm = context.packageManager ?: return emptyList()
        val packages = queryInstalledPackages(pm)
        if (packages.isEmpty()) return emptyList()

        val seenPackages = HashSet<String>(packages.size)
        val conflicts = mutableListOf<ConflictModuleInfo>()

        for (pkgInfo in packages) {
            val pkgName = pkgInfo.packageName ?: continue
            if (pkgName == selfPackageName) continue
            val appInfo = pkgInfo.applicationInfo ?: continue

            // Skip immutable stock system apps; LSPosed modules are installed as user packages.
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (isSystem && !isUpdatedSystem) continue

            seenPackages += pkgName
            val updateTime = pkgInfo.lastUpdateTime
            val cached = apkCache?.get(pkgName)
            if (cached != null && cached.lastUpdateTime == updateTime) {
                cached.result?.let { conflicts += it }
                continue
            }

            val meta = appInfo.metaData
            val manifestIsXposed = isManifestXposedModule(meta)
            val manifestScopes = extractManifestScopes(pm, appInfo, meta)
            val apkPath = appInfo.sourceDir ?: continue
            val found = inspectApkFileLazy(
                apkFile = File(apkPath),
                packageName = pkgName,
                labelProvider = {
                    pm.getApplicationLabel(appInfo)?.toString()?.trim().orEmpty()
                },
                manifestIsXposed = manifestIsXposed,
                manifestDeclaredScopes = manifestScopes,
            )

            apkCache?.put(pkgName, ApkScanCacheEntry(lastUpdateTime = updateTime, result = found))
            if (found != null) {
                conflicts += found
            }
        }

        // Evict uninstalled packages from cache
        if (apkCache != null && seenPackages.isNotEmpty()) {
            val it = apkCache.keys.iterator()
            while (it.hasNext()) {
                if (it.next() !in seenPackages) {
                    it.remove()
                }
            }
        }

        return conflicts.sortedWith(
            compareByDescending<ConflictModuleInfo> { it.severity.wireCode }
                .thenBy { it.appLabel.lowercase() }
                .thenBy { it.packageName }
        )
    }

    private fun queryInstalledPackages(pm: PackageManager): List<PackageInfo> {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(PackageManager.GET_META_DATA)
            }
        }.getOrDefault(emptyList())
    }

    private fun isManifestXposedModule(meta: Bundle?): Boolean {
        if (meta == null) return false
        if (meta.containsKey("xposedmodule")) {
            val raw = @Suppress("DEPRECATION") meta.get("xposedmodule")
            if (raw == true || raw?.toString().equals("true", ignoreCase = true)) {
                return true
            }
        }
        return meta.containsKey("xposedminversion") || meta.containsKey("xposeddescription")
    }

    private fun extractManifestScopes(
        pm: PackageManager,
        appInfo: ApplicationInfo,
        meta: Bundle?,
    ): Set<String> {
        if (meta == null || !meta.containsKey("xposedscope")) return emptySet()
        val scopes = LinkedHashSet<String>()
        val raw = @Suppress("DEPRECATION") meta.get("xposedscope")
        when (raw) {
            is String -> scopes.addAll(parseScopeList(raw))
            is Int -> if (raw != 0) {
                runCatching {
                    val res = pm.getResourcesForApplication(appInfo)
                    res.getStringArray(raw).forEach { entry ->
                        val trimmed = entry.trim()
                        if (trimmed.isNotEmpty()) scopes.add(trimmed)
                    }
                }
            }
        }
        return scopes
    }

    // === Deterministic Wire Serialization (Binder Parcel String, zero external JSON deps) ===

    fun encodeRuntimeSignals(signals: RuntimeDiagnosticSignals): String {
        return "R\t${signals.imFocusSkipCount.coerceAtLeast(0)}\t" +
            "${sanitizeWireField(signals.lastImFocusPackage)}\t" +
            "${signals.nativeSwitchOffSkipCount.coerceAtLeast(0)}"
    }

    fun decodeRuntimeSignals(raw: String?): RuntimeDiagnosticSignals {
        if (raw.isNullOrBlank()) return RuntimeDiagnosticSignals.EMPTY
        val parts = raw.trim().split('\t')
        if (parts.size < 4 || parts[0] != "R") return RuntimeDiagnosticSignals.EMPTY
        return RuntimeDiagnosticSignals(
            imFocusSkipCount = parts[1].toIntOrNull()?.coerceAtLeast(0) ?: 0,
            lastImFocusPackage = parts[2].trim(),
            nativeSwitchOffSkipCount = parts[3].toIntOrNull()?.coerceAtLeast(0) ?: 0,
        )
    }

    fun encodeReport(report: DiagnosticConflictReport): String {
        return buildString {
            append(encodeRuntimeSignals(report.runtimeSignals))
            for (mod in report.modules) {
                append('\n')
                append("M\t")
                append(sanitizeWireField(mod.packageName))
                append('\t')
                append(sanitizeWireField(mod.appLabel))
                append('\t')
                append(mod.severity.wireCode)
                append('\t')
                append(mod.domains.joinToString(",") { it.wireId })
                append('\t')
                append(mod.matchedScopes.joinToString(",") { sanitizeWireField(it) })
            }
        }
    }

    fun decodeReport(raw: String?, scannedViaSystemBridge: Boolean): DiagnosticConflictReport? {
        if (raw.isNullOrBlank()) return null
        val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return null

        var signals = RuntimeDiagnosticSignals.EMPTY
        val modules = mutableListOf<ConflictModuleInfo>()
        var sawHeader = false

        for (line in lines) {
            val parts = line.split('\t')
            when (parts.firstOrNull()) {
                "R" -> {
                    sawHeader = true
                    signals = decodeRuntimeSignals(line)
                }
                "M" -> {
                    if (parts.size >= 5) {
                        val pkg = parts[1].trim()
                        val label = parts[2].trim().ifBlank { pkg }
                        val severity = ConflictSeverity.fromWire(parts[3].toIntOrNull() ?: 1)
                        val domains = parts[4]
                            .split(',')
                            .mapNotNull { ConflictDomain.fromWire(it.trim()) }
                        val scopes = parts.getOrNull(5)
                            ?.split(',')
                            ?.map { it.trim() }
                            ?.filter { it.isNotEmpty() }
                            .orEmpty()
                        if (pkg.isNotEmpty() && domains.isNotEmpty()) {
                            modules += ConflictModuleInfo(
                                packageName = pkg,
                                appLabel = label,
                                severity = severity,
                                domains = domains,
                                matchedScopes = scopes,
                            )
                        }
                    }
                }
            }
        }
        if (!sawHeader && modules.isEmpty()) return null
        return DiagnosticConflictReport(
            modules = modules,
            runtimeSignals = signals,
            scannedViaSystemBridge = scannedViaSystemBridge,
        )
    }

    private fun sanitizeWireField(value: String): String {
        return value
            .replace('\t', ' ')
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
    }
}
