package io.github.hyperantipeep.xposed.hooks

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import android.view.View
import io.github.hyperantipeep.xposed.HookRegistry
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Reflection-cached, R8-resilient notification metadata extractor supporting heterogeneous
 * HyperOS and Android 15 / 16 / 17 notification carriers:
 * - `StatusBarNotification`
 * - `NotificationEntry` (`mSbn`, `mKey`, `row`)
 * - Android 16 / 17 `EntryAdapter` / `EntryAdapterImpl` (`getSbn`, `getKey`, `getPackageName`)
 * - `ExpandableNotificationRow` / `MiuiExpandableNotificationRow` (`mEntry`, `mEntryAdapter`, `getEntry`)
 * - `HeadsUpEntry` (`mEntry`, `mEntryAdapter`)
 * - Notification key strings (`"0|com.example.app|1001|tag|uid"`)
 */
internal object NotificationCompatExtractor {
    private const val MAX_RECURSION_DEPTH = 2
    private const val MAX_VISITED_OBJECTS = 24
    private const val SBN_CLASS_NAME = "android.service.notification.StatusBarNotification"
    private const val CONTEXT_CLASS_NAME = "android.content.Context"
    private const val VIEW_CLASS_NAME = "android.view.View"
    private const val PER_USER_RANGE = 100_000

    private val IGNORED_CLASS_NAMES = setOf(
        "android.os.CancellationSignal",
        "android.os.Handler",
        "android.os.Looper",
    )

    private val CARRIER_MARKERS = arrayOf(
        "StatusBarNotification",
        "NotificationEntry",
        "EntryAdapter",
        "HeadsUp",
        "NotificationRow",
        "NotificationRecord",
        "Sbn",
    )

    private val ENTRY_TYPE_MARKERS = arrayOf(
        "NotificationEntry",
        "EntryAdapter",
        "ExpandableNotificationRow",
        "HeadsUpEntry",
        "StatusBarNotification",
        "Sbn",
    )

    private val SBN_FIELD_NAMES = setOf("mSbn", "sbn")
    private val SBN_METHOD_NAMES = setOf("getSbn", "getStatusBarNotification")
    private val ENTRY_FIELD_NAMES = setOf("mEntry", "mEntryAdapter", "entryAdapter", "entry", "mNotificationEntry")
    private val ENTRY_METHOD_NAMES = setOf(
        "getEntry",
        "getEntryAdapter",
        "getEntryLegacy",
        "requireEntry",
        "getNotificationEntry",
    )
    private val PACKAGE_FIELD_NAMES = setOf("mPackageName", "packageName", "pkg")
    private val KEY_FIELD_NAMES = setOf("mKey", "key")
    private val ROW_FIELD_NAMES = setOf("row", "mRow")
    private val ROW_METHOD_NAMES = setOf("getRow")
    private val NON_ROW_TYPE_SUFFIXES = arrayOf(
        "Controller",
        "Manager",
        "Factory",
        "Provider",
        "Listener",
        "Callback",
        "Logger",
        "Info",
        "State",
    )

    private class ClassPlan(
        val isCarrier: Boolean,
        val sbnFields: List<Field>,
        val sbnMethods: List<Method>,
        val packageMethods: List<Method>,
        val packageFields: List<Field>,
        val keyMethods: List<Method>,
        val keyFields: List<Field>,
        val entryFields: List<Field>,
        val entryMethods: List<Method>,
        val rowFields: List<Field>,
        val rowMethods: List<Method>,
        val fallbackStringFields: List<Field>,
    )

    private val classPlanCache = ConcurrentHashMap<Class<*>, ClassPlan>()
    private val ignoredClassCache = ConcurrentHashMap<Class<*>, Boolean>()
    private val carrierClassCache = ConcurrentHashMap<Class<*>, Boolean>()
    private val sbnClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    @Volatile
    private var miuiHasProgressbarMethod: Method? = null

    @Volatile
    private var miuiHasProgressbarProbed: Boolean = false

    fun extractPackageFromArgs(args: Array<out Any?>?): String? {
        if (args.isNullOrEmpty()) return null

        // Prefer dedicated notification carrier objects first
        for (arg in args) {
            if (arg == null || arg is CharSequence || isIgnoredObject(arg)) continue
            if (isNotificationCarrierClass(arg.javaClass)) {
                extractPackageName(arg)?.let { return it }
            }
        }
        for (arg in args) {
            if (arg == null || arg is CharSequence || isIgnoredObject(arg)) continue
            if (!isNotificationCarrierClass(arg.javaClass)) {
                extractPackageName(arg)?.let { return it }
            }
        }
        for (arg in args) {
            if (arg is CharSequence) {
                parsePackageFromNotificationKey(arg.toString())?.let { return it }
            }
        }
        return null
    }

    fun extractPackageName(obj: Any?): String? {
        if (obj == null) return null
        val visited = ArrayList<Any>(4)
        return extractPackageRecursive(obj, depth = 0, visited = visited)
    }

    fun extractKey(obj: Any?): String? {
        if (obj == null) return null
        val visited = ArrayList<Any>(4)
        return extractKeyRecursive(obj, depth = 0, visited = visited)
    }

    fun extractStatusBarNotification(obj: Any?): StatusBarNotification? {
        if (obj == null) return null
        val visited = ArrayList<Any>(4)
        return extractSbnRecursive(obj, depth = 0, visited = visited)
    }

    /**
     * Extracts `StatusBarNotification.postTime` (updated by `NotificationManagerService` whenever
     * an app posts or updates a notification, including WeChat/QQ reusing the same key).
     */
    fun extractPostTime(obj: Any?): Long {
        val sbn = extractStatusBarNotification(obj) ?: return 0L
        return runCatching { sbn.postTime }.getOrDefault(0L)
    }

    /**
     * Writes a boolean sensitivity flag (e.g. `hideSensitiveByAON`, `hideSensitiveByAppLock`) to
     * every matching carrier reachable from [entry]:
     * - HyperOS 3 stores these fields directly on `NotificationEntry`.
     * - HyperOS 4 moved them onto `ExpandedNotification` (`entry.mSbn`).
     *
     * Updating every matching carrier keeps both OS3 and OS4 (as well as hybrid builds) strictly
     * aligned and returns `true` if at least one field write succeeded.
     */
    fun setSensitiveFlag(entry: Any?, fieldName: String, value: Boolean): Boolean {
        if (entry == null) return false
        var wrote = HookRegistry.setFieldValue(entry, fieldName, value)
        val unwrapped = unwrapEntry(entry)
        if (unwrapped != null && unwrapped !== entry) {
            if (HookRegistry.setFieldValue(unwrapped, fieldName, value)) {
                wrote = true
            }
        }
        val sbnCarrier = extractSbnCarrier(unwrapped ?: entry)
        if (sbnCarrier != null && sbnCarrier !== entry && sbnCarrier !== unwrapped) {
            if (HookRegistry.setFieldValue(sbnCarrier, fieldName, value)) {
                wrote = true
            }
        }
        return wrote
    }

    /**
     * Reads a boolean sensitivity flag (`hideSensitiveByAON`, `hideSensitiveByAppLock`) from
     * [entry] (HyperOS 3 `NotificationEntry`), falling back to the unwrapped entry and its
     * `StatusBarNotification` / `ExpandedNotification` carrier (`entry.mSbn` on HyperOS 4).
     */
    fun getSensitiveFlag(entry: Any?, fieldName: String): Boolean? {
        if (entry == null) return null
        (HookRegistry.getFieldValue(entry, fieldName) as? Boolean)?.let { return it }
        val unwrapped = unwrapEntry(entry)
        if (unwrapped != null && unwrapped !== entry) {
            (HookRegistry.getFieldValue(unwrapped, fieldName) as? Boolean)?.let { return it }
        }
        val sbnCarrier = extractSbnCarrier(unwrapped ?: entry)
        if (sbnCarrier != null && sbnCarrier !== entry && sbnCarrier !== unwrapped) {
            (HookRegistry.getFieldValue(sbnCarrier, fieldName) as? Boolean)?.let { return it }
        }
        return null
    }

    /**
     * Extracts a [Context] from `SensitiveContentCoordinatorImpl`:
     * - HyperOS 3 stores `context` / `mContext` directly on the coordinator.
     * - HyperOS 4 moved it into `sensitiveContentCoordinatorInjector`
     *   (`SensitiveContentCoordinatorInjectorImpl.context`).
     */
    fun extractCoordinatorContext(coordinator: Any?): Context? {
        if (coordinator == null) return null
        (HookRegistry.getFieldValue(coordinator, "context") as? Context)?.let { return it }
        (HookRegistry.getFieldValue(coordinator, "mContext") as? Context)?.let { return it }
        val injector = extractCoordinatorInjector(coordinator) ?: return null
        (HookRegistry.getFieldValue(injector, "context") as? Context)?.let { return it }
        (HookRegistry.getFieldValue(injector, "mContext") as? Context)?.let { return it }
        return HookRegistry.getFieldValueByPredicate(injector) { field ->
            !Modifier.isStatic(field.modifiers) && Context::class.java.isAssignableFrom(field.type)
        } as? Context
    }

    fun extractCoordinatorInjector(coordinator: Any?): Any? {
        if (coordinator == null) return null
        HookRegistry.getFieldValue(coordinator, "sensitiveContentCoordinatorInjector")?.let { return it }
        return HookRegistry.getFieldValueByPredicate(coordinator) { field ->
            !Modifier.isStatic(field.modifiers) && (
                field.name.contains("Injector", ignoreCase = true) ||
                    field.type.name.contains("Injector", ignoreCase = true)
                )
        }
    }

    fun extractRow(obj: Any?): Any? {
        if (obj == null) return null
        if (obj is View && obj.javaClass.name.contains("NotificationRow")) {
            return obj
        }
        val plan = classPlanCache.computeIfAbsent(obj.javaClass, ::buildClassPlan)
        var nonViewFallback: Any? = null
        for (field in plan.rowFields) {
            val value = runCatching { field.get(obj) }.getOrNull() ?: continue
            if (isDisqualifiedRowValue(value)) continue
            if (value is View) return value
            if (nonViewFallback == null) nonViewFallback = value
        }
        for (method in plan.rowMethods) {
            val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
            if (isDisqualifiedRowValue(value)) continue
            if (value is View) return value
            if (nonViewFallback == null) nonViewFallback = value
        }
        if (nonViewFallback != null) return nonViewFallback
        // Unwrap HeadsUpEntry -> NotificationEntry -> row
        val unwrapped = unwrapEntry(obj)
        if (unwrapped != null && unwrapped !== obj) {
            return extractRow(unwrapped)
        }
        return null
    }

    /**
     * Unwraps a `HeadsUpEntry` or wrapper object into its underlying `NotificationEntry` /
     * `EntryAdapter` when present, otherwise returns [obj] unchanged.
     */
    fun unwrapEntry(obj: Any?): Any? {
        if (obj == null) return null
        val clsName = obj.javaClass.name
        if (!clsName.contains("HeadsUp") && !clsName.contains("NotificationRow")) {
            return obj
        }
        val plan = classPlanCache.computeIfAbsent(obj.javaClass, ::buildClassPlan)
        for (field in plan.entryFields) {
            val value = runCatching { field.get(obj) }.getOrNull()
            if (value != null && value !== obj) return value
        }
        for (method in plan.entryMethods) {
            val value = runCatching { method.invoke(obj) }.getOrNull()
            if (value != null && value !== obj) return value
        }
        return obj
    }

    fun extractUserId(obj: Any?): Int {
        if (obj == null) return 0
        val sbn = extractStatusBarNotification(obj)
        if (sbn != null) {
            val fromHandle = runCatching {
                val handle = sbn.user
                val getIdentifier = handle.javaClass.getMethod("getIdentifier")
                (getIdentifier.invoke(handle) as? Int) ?: -1
            }.getOrDefault(-1)
            if (fromHandle >= 0) return fromHandle

            val fromUid = runCatching { sbn.uid / PER_USER_RANGE }.getOrDefault(-1)
            if (fromUid >= 0) return fromUid
        }
        val key = extractKey(obj)
        if (key != null) {
            val parsedUser = key.substringBefore('|', "").toIntOrNull()
            if (parsedUser != null && parsedUser >= 0) return parsedUser
        }
        return 0
    }

    fun isFocusNotification(entry: Any?, sbn: StatusBarNotification? = extractStatusBarNotification(entry)): Boolean {
        if (sbn != null) {
            val fromSbn = HookRegistry.getFieldValue(sbn, "mIsFocusNotification") as? Boolean
            if (fromSbn != null) return fromSbn
            val extras = runCatching { sbn.notification?.extras }.getOrNull()
            if (extras != null && extras.containsKey("miui.focus.param")) {
                return true
            }
        }
        if (entry != null) {
            val fromEntry = HookRegistry.getFieldValue(entry, "mIsFocusNotification") as? Boolean
            if (fromEntry != null) return fromEntry
        }
        return false
    }

    fun hasProgressBar(sbn: StatusBarNotification?): Boolean {
        val notif = sbn?.notification ?: return false
        if (!miuiHasProgressbarProbed) {
            miuiHasProgressbarProbed = true
            val utilClass = HookRegistry.findClass(
                "com.miui.systemui.notification.MiuiBaseNotifUtil",
                sbn.javaClass.classLoader,
            )
            miuiHasProgressbarMethod = HookRegistry.findMethod(
                utilClass,
                "hasProgressbar",
                Notification::class.java,
            )
        }
        val method = miuiHasProgressbarMethod
        if (method != null) {
            val res = runCatching { method.invoke(null, notif) as? Boolean }.getOrNull()
            if (res != null) return res
        }
        val extras = notif.extras ?: return false
        val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val indet = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        return max > 0 || indet
    }

    fun parsePackageFromNotificationKey(key: String?): String? {
        if (key.isNullOrBlank()) return null
        val parts = key.split('|')
        if (parts.size < 3) return null
        if (parts[0].toIntOrNull() == null) return null
        val candidate = parts[1].trim()
        return candidate.takeIf { isValidPackageName(it) }
    }

    fun isValidPackageName(candidate: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        val trimmed = candidate.trim()
        if (trimmed == "android") return true
        if (trimmed.length !in 3..160) return false
        if (!trimmed.contains('.')) return false
        if (trimmed.startsWith('.') || trimmed.endsWith('.') || trimmed.contains("..")) return false
        for (ch in trimmed) {
            val valid = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '_'
            if (!valid) return false
        }
        return true
    }

    private fun extractPackageRecursive(obj: Any, depth: Int, visited: MutableList<Any>): String? {
        if (obj is CharSequence) {
            return parsePackageFromNotificationKey(obj.toString())
        }
        if (isIgnoredObject(obj)) return null
        if (visited.size >= MAX_VISITED_OBJECTS || visited.any { it === obj }) return null
        visited.add(obj)

        if (isStatusBarNotificationClass(obj.javaClass)) {
            val sbnPkg = runCatching {
                val method = obj.javaClass.getMethod("getPackageName")
                method.invoke(obj) as? String
            }.getOrNull()
            if (isValidPackageName(sbnPkg)) return sbnPkg!!.trim()
        }

        val plan = classPlanCache.computeIfAbsent(obj.javaClass, ::buildClassPlan)

        if (depth < MAX_RECURSION_DEPTH) {
            for (field in plan.sbnFields) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                extractPackageRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (method in plan.sbnMethods) {
                val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
                extractPackageRecursive(value, depth + 1, visited)?.let { return it }
            }
        }

        if (plan.isCarrier) {
            for (method in plan.packageMethods) {
                val pkg = runCatching { method.invoke(obj) as? CharSequence }.getOrNull()?.toString()
                if (isValidPackageName(pkg)) return pkg!!.trim()
            }
            for (field in plan.packageFields) {
                val pkg = runCatching { field.get(obj) as? CharSequence }.getOrNull()?.toString()
                if (isValidPackageName(pkg)) return pkg!!.trim()
            }
        }

        for (method in plan.keyMethods) {
            val key = runCatching { method.invoke(obj) as? CharSequence }.getOrNull()?.toString()
            parsePackageFromNotificationKey(key)?.let { return it }
        }
        for (field in plan.keyFields) {
            val key = runCatching { field.get(obj) as? CharSequence }.getOrNull()?.toString()
            parsePackageFromNotificationKey(key)?.let { return it }
        }

        if (depth < MAX_RECURSION_DEPTH) {
            for (field in plan.entryFields) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                extractPackageRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (method in plan.entryMethods) {
                val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
                extractPackageRecursive(value, depth + 1, visited)?.let { return it }
            }
        }

        if (plan.isCarrier) {
            for (field in plan.fallbackStringFields) {
                val candidate = runCatching { field.get(obj) as? CharSequence }.getOrNull()?.toString()
                parsePackageFromNotificationKey(candidate)?.let { return it }
            }
        }

        return null
    }

    private fun extractKeyRecursive(obj: Any, depth: Int, visited: MutableList<Any>): String? {
        if (obj is CharSequence) {
            val str = obj.toString()
            return str.takeIf { parsePackageFromNotificationKey(it) != null }
        }
        if (isIgnoredObject(obj)) return null
        if (visited.size >= MAX_VISITED_OBJECTS || visited.any { it === obj }) return null
        visited.add(obj)

        if (isStatusBarNotificationClass(obj.javaClass)) {
            val sbnKey = runCatching {
                obj.javaClass.getMethod("getKey").invoke(obj) as? String
            }.getOrNull()
            if (!sbnKey.isNullOrBlank()) return sbnKey
        }

        val plan = classPlanCache.computeIfAbsent(obj.javaClass, ::buildClassPlan)

        for (field in plan.keyFields) {
            val key = runCatching { field.get(obj) as? CharSequence }.getOrNull()?.toString()
            if (!key.isNullOrBlank()) return key
        }
        for (method in plan.keyMethods) {
            val key = runCatching { method.invoke(obj) as? CharSequence }.getOrNull()?.toString()
            if (!key.isNullOrBlank()) return key
        }

        if (depth < MAX_RECURSION_DEPTH) {
            for (field in plan.sbnFields) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                extractKeyRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (method in plan.sbnMethods) {
                val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
                extractKeyRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (field in plan.entryFields) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                extractKeyRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (method in plan.entryMethods) {
                val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
                extractKeyRecursive(value, depth + 1, visited)?.let { return it }
            }
        }

        if (plan.isCarrier) {
            for (field in plan.fallbackStringFields) {
                val candidate = runCatching { field.get(obj) as? CharSequence }.getOrNull()?.toString()
                if (!candidate.isNullOrBlank() && parsePackageFromNotificationKey(candidate) != null) {
                    return candidate
                }
            }
        }

        return null
    }

    private fun extractSbnRecursive(obj: Any, depth: Int, visited: MutableList<Any>): StatusBarNotification? {
        if (obj is StatusBarNotification) return obj
        if (isIgnoredObject(obj)) return null
        if (visited.size >= MAX_VISITED_OBJECTS || visited.any { it === obj }) return null
        visited.add(obj)

        val plan = classPlanCache.computeIfAbsent(obj.javaClass, ::buildClassPlan)
        for (field in plan.sbnFields) {
            val value = runCatching { field.get(obj) }.getOrNull() ?: continue
            if (value is StatusBarNotification) return value
        }
        for (method in plan.sbnMethods) {
            val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
            if (value is StatusBarNotification) return value
        }
        if (depth < MAX_RECURSION_DEPTH) {
            for (field in plan.entryFields) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                extractSbnRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (method in plan.entryMethods) {
                val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
                extractSbnRecursive(value, depth + 1, visited)?.let { return it }
            }
        }
        return null
    }

    private fun extractSbnCarrier(obj: Any?): Any? {
        if (obj == null) return null
        extractStatusBarNotification(obj)?.let { return it }
        val visited = ArrayList<Any>(4)
        return extractSbnCarrierRecursive(obj, depth = 0, visited = visited)
    }

    private fun extractSbnCarrierRecursive(obj: Any, depth: Int, visited: MutableList<Any>): Any? {
        if (obj is StatusBarNotification) return obj
        if (isIgnoredObject(obj)) return null
        if (visited.size >= MAX_VISITED_OBJECTS || visited.any { it === obj }) return null
        visited.add(obj)

        val plan = classPlanCache.computeIfAbsent(obj.javaClass, ::buildClassPlan)
        for (field in plan.sbnFields) {
            val value = runCatching { field.get(obj) }.getOrNull()
            if (value != null) return value
        }
        for (method in plan.sbnMethods) {
            val value = runCatching { method.invoke(obj) }.getOrNull()
            if (value != null) return value
        }
        if (depth < MAX_RECURSION_DEPTH) {
            for (field in plan.entryFields) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                extractSbnCarrierRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (method in plan.entryMethods) {
                val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
                extractSbnCarrierRecursive(value, depth + 1, visited)?.let { return it }
            }
        }
        return null
    }

    private fun isIgnoredObject(obj: Any): Boolean {
        if (obj is Boolean || obj is Number || obj is Char || obj is Class<*> || obj is ClassLoader ||
            obj is Throwable || obj is Thread
        ) {
            return true
        }
        val clazz = obj.javaClass
        return ignoredClassCache.computeIfAbsent(clazz) { c ->
            var hasNotificationViewName = false
            var isContext = false
            var isView = false
            var isIgnoredSystemType = false
            var cur: Class<*>? = c
            while (cur != null && cur != Any::class.java) {
                val name = cur.name
                if (name == CONTEXT_CLASS_NAME) {
                    isContext = true
                    break
                }
                if (name in IGNORED_CLASS_NAMES) {
                    isIgnoredSystemType = true
                    break
                }
                if (name == VIEW_CLASS_NAME) {
                    isView = true
                }
                if (name.contains("Notification") || name.contains("HeadsUp")) {
                    hasNotificationViewName = true
                }
                cur = cur.superclass
            }
            isContext || isIgnoredSystemType || (isView && !hasNotificationViewName)
        }
    }

    private fun isNotificationCarrierClass(clazz: Class<*>): Boolean {
        return carrierClassCache.computeIfAbsent(clazz) { c ->
            var cur: Class<*>? = c
            while (cur != null && cur != Any::class.java) {
                if (matchesAnyMarker(cur.name, CARRIER_MARKERS)) return@computeIfAbsent true
                for (iface in cur.interfaces) {
                    if (matchesAnyMarker(iface.name, CARRIER_MARKERS)) return@computeIfAbsent true
                }
                cur = cur.superclass
            }
            false
        }
    }

    private fun isStatusBarNotificationClass(clazz: Class<*>): Boolean {
        return sbnClassCache.computeIfAbsent(clazz) { c ->
            var cur: Class<*>? = c
            while (cur != null && cur != Any::class.java) {
                if (cur.name == SBN_CLASS_NAME) return@computeIfAbsent true
                cur = cur.superclass
            }
            false
        }
    }

    private fun buildClassPlan(clazz: Class<*>): ClassPlan {
        val isCarrier = isNotificationCarrierClass(clazz)
        val sbnFields = mutableListOf<Field>()
        val sbnMethods = mutableListOf<Method>()
        val packageMethods = mutableListOf<Method>()
        val packageFields = mutableListOf<Field>()
        val keyMethods = mutableListOf<Method>()
        val keyFields = mutableListOf<Field>()
        val primaryEntryFields = mutableListOf<Field>()
        val secondaryEntryFields = mutableListOf<Field>()
        val primaryEntryMethods = mutableListOf<Method>()
        val secondaryEntryMethods = mutableListOf<Method>()
        val primaryRowFields = mutableListOf<Field>()
        val secondaryRowFields = mutableListOf<Field>()
        val primaryRowMethods = mutableListOf<Method>()
        val secondaryRowMethods = mutableListOf<Method>()
        val fallbackStringFields = mutableListOf<Field>()

        val seenMethodNames = HashSet<String>()
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            if (cur.name.startsWith("android.view.") || cur.name.startsWith("android.widget.")) {
                break
            }
            val fields = runCatching { cur.declaredFields }.getOrNull().orEmpty()
            for (field in fields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val type = field.type
                val typeName = type.name
                val fieldName = field.name
                val isStringLike = CharSequence::class.java.isAssignableFrom(type)

                if (fieldName in SBN_FIELD_NAMES || typeName == SBN_CLASS_NAME) {
                    runCatching { field.isAccessible = true }
                    sbnFields.add(field)
                    continue
                }

                if (isStringLike) {
                    if (isCarrier && fieldName in PACKAGE_FIELD_NAMES) {
                        runCatching { field.isAccessible = true }
                        packageFields.add(field)
                    } else if (fieldName in KEY_FIELD_NAMES) {
                        runCatching { field.isAccessible = true }
                        keyFields.add(field)
                    } else if (isCarrier) {
                        runCatching { field.isAccessible = true }
                        fallbackStringFields.add(field)
                    }
                    continue
                }

                if (!type.isPrimitive && isCandidateRowField(fieldName, type)) {
                    runCatching { field.isAccessible = true }
                    if (fieldName in ROW_FIELD_NAMES) {
                        primaryRowFields.add(field)
                    } else {
                        secondaryRowFields.add(field)
                    }
                    continue
                }

                if (!type.isPrimitive && isCandidateEntryField(fieldName, type)) {
                    runCatching { field.isAccessible = true }
                    if (fieldName in ENTRY_FIELD_NAMES) {
                        primaryEntryFields.add(field)
                    } else {
                        secondaryEntryFields.add(field)
                    }
                }
            }

            val methods = runCatching { cur.declaredMethods }.getOrNull().orEmpty()
            for (method in methods) {
                if (method.isBridge || method.isSynthetic || Modifier.isStatic(method.modifiers)) continue
                if (method.parameterCount != 0) continue
                if (!seenMethodNames.add(method.name)) continue

                val methodName = method.name
                val returnType = method.returnType
                val returnTypeName = returnType.name
                val returnsStringLike = CharSequence::class.java.isAssignableFrom(returnType)

                when {
                    methodName in SBN_METHOD_NAMES || returnTypeName == SBN_CLASS_NAME -> {
                        runCatching { method.isAccessible = true }
                        sbnMethods.add(method)
                    }
                    isCarrier && methodName == "getPackageName" && returnsStringLike -> {
                        runCatching { method.isAccessible = true }
                        packageMethods.add(method)
                    }
                    methodName == "getKey" && returnsStringLike -> {
                        runCatching { method.isAccessible = true }
                        keyMethods.add(method)
                    }
                    !returnType.isPrimitive && !returnsStringLike && isCandidateRowMethod(methodName, returnType) -> {
                        runCatching { method.isAccessible = true }
                        if (methodName in ROW_METHOD_NAMES) {
                            primaryRowMethods.add(method)
                        } else {
                            secondaryRowMethods.add(method)
                        }
                    }
                    !returnType.isPrimitive && !returnsStringLike && isCandidateEntryMethod(methodName, returnType) -> {
                        runCatching { method.isAccessible = true }
                        if (methodName in ENTRY_METHOD_NAMES) {
                            primaryEntryMethods.add(method)
                        } else {
                            secondaryEntryMethods.add(method)
                        }
                    }
                }
            }

            cur = cur.superclass
        }

        return ClassPlan(
            isCarrier = isCarrier,
            sbnFields = sbnFields,
            sbnMethods = sbnMethods,
            packageMethods = packageMethods,
            packageFields = packageFields,
            keyMethods = keyMethods,
            keyFields = keyFields,
            entryFields = primaryEntryFields + secondaryEntryFields,
            entryMethods = primaryEntryMethods + secondaryEntryMethods,
            rowFields = primaryRowFields + secondaryRowFields,
            rowMethods = primaryRowMethods + secondaryRowMethods,
            fallbackStringFields = fallbackStringFields,
        )
    }

    private fun isDisqualifiedRowValue(value: Any): Boolean {
        val name = value.javaClass.name
        return hasNonRowTypeSuffix(name)
    }

    private fun hasNonRowTypeSuffix(typeName: String): Boolean {
        val simple = typeName.substringAfterLast('.')
        for (suffix in NON_ROW_TYPE_SUFFIXES) {
            if (simple.endsWith(suffix)) return true
        }
        return false
    }

    private fun isCandidateRowField(fieldName: String, type: Class<*>): Boolean {
        val typeName = type.name
        if (hasNonRowTypeSuffix(typeName)) return false
        if (fieldName in ROW_FIELD_NAMES) return true
        // Exclude auxiliary modal preview rows (e.g. HyperOS NotificationEntry.modalRow)
        if (fieldName.contains("modal", ignoreCase = true)) return false
        if (View::class.java.isAssignableFrom(type) && typeName.contains("NotificationRow")) return true
        return typeName.substringAfterLast('.').endsWith("NotificationRow")
    }

    private fun isCandidateRowMethod(methodName: String, returnType: Class<*>): Boolean {
        val typeName = returnType.name
        if (hasNonRowTypeSuffix(typeName)) return false
        if (methodName in ROW_METHOD_NAMES) return true
        if (methodName.contains("modal", ignoreCase = true)) return false
        if (View::class.java.isAssignableFrom(returnType) && typeName.contains("NotificationRow")) return true
        return typeName.substringAfterLast('.').endsWith("NotificationRow")
    }

    private fun isCandidateEntryField(fieldName: String, type: Class<*>): Boolean {
        val typeName = type.name
        if (hasNonRowTypeSuffix(typeName)) return false
        if (fieldName in ENTRY_FIELD_NAMES) return true
        if (typeName.contains('$') && !typeName.contains("HeadsUpEntry")) return false
        return matchesAnyMarker(typeName, ENTRY_TYPE_MARKERS) || isNotificationCarrierClass(type)
    }

    private fun isCandidateEntryMethod(methodName: String, returnType: Class<*>): Boolean {
        val typeName = returnType.name
        if (hasNonRowTypeSuffix(typeName)) return false
        if (methodName in ENTRY_METHOD_NAMES) return true
        if (typeName.contains('$') && !typeName.contains("HeadsUpEntry")) return false
        return matchesAnyMarker(typeName, ENTRY_TYPE_MARKERS)
    }

    private fun matchesAnyMarker(text: String, markers: Array<String>): Boolean {
        for (marker in markers) {
            if (text.contains(marker)) return true
        }
        return false
    }
}
