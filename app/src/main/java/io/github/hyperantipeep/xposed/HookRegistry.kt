package io.github.hyperantipeep.xposed

import io.github.hyperantipeep.config.TargetScope
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

data class HookReport(
    val scope: TargetScope,
    val attempted: Int,
    val succeeded: Int,
    val failedIds: List<String>,
) {
    val summary: String
        get() = if (failedIds.isEmpty()) {
            "${scope.packageName}: $succeeded/$attempted hooks"
        } else {
            "${scope.packageName}: $succeeded/$attempted hooks (failed=${failedIds.joinToString()})"
        }
}

class HookRegistry(private val module: XposedModule) {

    fun findClass(name: String, classLoader: ClassLoader?): Class<*>? =
        Companion.findClass(name, classLoader)

    fun findClassAny(names: Iterable<String>, classLoader: ClassLoader?): Class<*>? =
        Companion.findClassAny(names, classLoader)

    fun findMethod(clazz: Class<*>?, name: String, vararg paramTypes: Class<*>): Method? =
        Companion.findMethod(clazz, name, *paramTypes)

    fun findMethodByArity(clazz: Class<*>?, name: String, arity: Int): Method? =
        Companion.findMethodByArity(clazz, name, arity)

    fun findAllMethodsByName(clazz: Class<*>?, name: String): List<Method> =
        Companion.findAllMethodsByName(clazz, name)

    fun findMethodsMatching(clazz: Class<*>?, predicate: (Method) -> Boolean): List<Method> =
        Companion.findMethodsMatching(clazz, predicate)

    fun findField(clazz: Class<*>?, fieldName: String): Field? =
        Companion.findField(clazz, fieldName)

    fun findFieldByPredicate(clazz: Class<*>?, predicate: (Field) -> Boolean): Field? =
        Companion.findFieldByPredicate(clazz, predicate)

    fun getFieldValue(target: Any?, fieldName: String): Any? =
        Companion.getFieldValue(target, fieldName)

    fun getFieldValueByPredicate(target: Any?, predicate: (Field) -> Boolean): Any? =
        Companion.getFieldValueByPredicate(target, predicate)

    fun setFieldValue(target: Any?, fieldName: String, value: Any?): Boolean =
        Companion.setFieldValue(target, fieldName, value)

    fun describeDeclaredMethods(clazz: Class<*>?, maxCount: Int = 30): String =
        Companion.describeDeclaredMethods(clazz, maxCount)

    fun isHooked(executable: Executable): Boolean = hookedExecutables.contains(executable)

    fun hookProtected(
        executable: Executable?,
        id: String,
        hooker: XposedInterface.Hooker,
    ): Boolean {
        if (executable == null) {
            ModuleLog.w("Hook target missing: $id")
            return false
        }
        if (hookedExecutables.contains(executable)) {
            ModuleLog.d("Hook already installed, skipping duplicate: $id")
            return true
        }
        val hooked = runCatching {
            module.hook(executable)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(hooker)
            true
        }.onFailure { tr ->
            ModuleLog.e("Hook failed: $id", tr)
        }.getOrDefault(false)
        if (hooked) {
            hookedExecutables.add(executable)
        }
        return hooked
    }

    companion object {
        private val hookedExecutables: MutableSet<Executable> = ConcurrentHashMap.newKeySet()

        fun findClass(name: String, classLoader: ClassLoader?): Class<*>? {
            val loaders = listOfNotNull(classLoader, ClassLoader.getSystemClassLoader())
            for (cl in loaders) {
                val clazz = runCatching { Class.forName(name, false, cl) }.getOrNull()
                if (clazz != null) return clazz
            }
            return null
        }

        fun findClassAny(names: Iterable<String>, classLoader: ClassLoader?): Class<*>? {
            for (name in names) {
                val clazz = findClass(name, classLoader)
                if (clazz != null) return clazz
            }
            return null
        }

        fun findMethod(clazz: Class<*>?, name: String, vararg paramTypes: Class<*>): Method? {
            var cur = clazz
            while (cur != null) {
                val method = runCatching {
                    cur.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
                }.getOrNull()
                if (method != null) return method
                cur = cur.superclass
            }
            return null
        }

        fun findMethodByArity(clazz: Class<*>?, name: String, arity: Int): Method? {
            var cur = clazz
            while (cur != null) {
                val match = runCatching {
                    cur.declaredMethods.firstOrNull {
                        !it.isBridge && !it.isSynthetic && it.name == name && it.parameterCount == arity
                    }?.apply { isAccessible = true }
                }.getOrNull()
                if (match != null) return match
                cur = cur.superclass
            }
            return null
        }

        fun findAllMethodsByName(clazz: Class<*>?, name: String): List<Method> {
            return findMethodsMatching(clazz) { it.name == name }
        }

        fun findMethodsMatching(
            clazz: Class<*>?,
            predicate: (Method) -> Boolean,
        ): List<Method> {
            if (clazz == null) return emptyList()
            val results = mutableListOf<Method>()
            val seenSignatures = HashSet<Pair<String, List<Class<*>>>>()
            var cur: Class<*>? = clazz
            while (cur != null) {
                val methods = runCatching { cur.declaredMethods }.getOrNull().orEmpty()
                for (method in methods) {
                    if (method.isBridge || method.isSynthetic) continue
                    val matches = runCatching { predicate(method) }.getOrDefault(false)
                    if (!matches) continue
                    val signature = method.name to method.parameterTypes.toList()
                    if (seenSignatures.add(signature)) {
                        runCatching { method.isAccessible = true }
                        results.add(method)
                    }
                }
                cur = cur.superclass
            }
            return results
        }

        fun findField(clazz: Class<*>?, fieldName: String): Field? {
            var cur = clazz
            while (cur != null) {
                val field = runCatching {
                    cur.getDeclaredField(fieldName).apply { isAccessible = true }
                }.getOrNull()
                if (field != null) return field
                cur = cur.superclass
            }
            return null
        }

        fun findFieldByPredicate(clazz: Class<*>?, predicate: (Field) -> Boolean): Field? {
            var cur = clazz
            while (cur != null) {
                val fields = runCatching { cur.declaredFields }.getOrNull().orEmpty()
                for (field in fields) {
                    val matches = runCatching { predicate(field) }.getOrDefault(false)
                    if (matches) {
                        runCatching { field.isAccessible = true }
                        return field
                    }
                }
                cur = cur.superclass
            }
            return null
        }

        fun getFieldValue(target: Any?, fieldName: String): Any? {
            if (target == null) return null
            val field = findField(target.javaClass, fieldName) ?: return null
            return runCatching { field.get(target) }.getOrNull()
        }

        fun getFieldValueByPredicate(target: Any?, predicate: (Field) -> Boolean): Any? {
            if (target == null) return null
            val field = findFieldByPredicate(target.javaClass, predicate) ?: return null
            return runCatching { field.get(target) }.getOrNull()
        }

        fun setFieldValue(target: Any?, fieldName: String, value: Any?): Boolean {
            if (target == null) return false
            val field = findField(target.javaClass, fieldName) ?: return false
            return runCatching {
                field.set(target, value)
                true
            }.getOrDefault(false)
        }

        fun describeDeclaredMethods(clazz: Class<*>?, maxCount: Int = 30): String {
            if (clazz == null) return "<null>"
            return runCatching {
                val methods = clazz.declaredMethods
                    .filter { !it.isBridge && !it.isSynthetic }
                    .sortedWith(compareBy({ it.name }, { it.parameterCount }))
                if (methods.isEmpty()) return@runCatching "<none>"
                val limit = maxCount.coerceAtLeast(1)
                val formatted = methods.take(limit).joinToString(", ") { method ->
                    val params = method.parameterTypes.joinToString(",") { it.simpleName }
                    "${method.name}($params)->${method.returnType.simpleName}"
                }
                val extra = methods.size - limit
                if (extra > 0) "$formatted, ...(+${extra})" else formatted
            }.getOrElse { tr ->
                "<error:${tr.javaClass.simpleName}>"
            }
        }
    }
}
