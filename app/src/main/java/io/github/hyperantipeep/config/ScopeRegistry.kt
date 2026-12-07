package io.github.hyperantipeep.config

enum class TargetScope(
    val packageName: String,
    val scopeKey: String,
    val displayName: String,
    val roleDescription: String,
    val required: Boolean = true,
) {
    SYSTEM(
        packageName = "android",
        scopeKey = "system",
        displayName = "系统框架",
        roleDescription = "提供跨进程安全 Binder 中继通道与原生硬件 AON 能力探测",
        required = true,
    ),
    SYSTEM_UI(
        packageName = "com.android.systemui",
        scopeKey = "com.android.systemui",
        displayName = "系统界面",
        roleDescription = "托管统一 2D 人脸与 YuNet 多人脸引擎，实现悬浮通知防偷窥、分应用过滤与锁屏人脸展开",
        required = true,
    ),
    INCALL_UI(
        packageName = "com.android.incallui",
        scopeKey = "com.android.incallui",
        displayName = "电话 / 来电界面",
        roleDescription = "悬浮来电横幅与超级岛焦点来电防偷窥保护",
        required = true,
    ),
    NOTIFICATION_CENTER(
        packageName = "com.miui.notification",
        scopeKey = "com.miui.notification",
        displayName = "通知管理",
        roleDescription = "解锁「设置 → 通知与状态栏」原生防偷窥开关入口",
        required = false,
    );

    fun matches(pkgOrScope: String?): Boolean {
        return fromPackageName(pkgOrScope) == this
    }

    companion object {
        fun fromPackageName(pkg: String?): TargetScope? {
            if (pkg.isNullOrBlank()) return null
            if (pkg == "system" || pkg == "android") return SYSTEM
            return entries.firstOrNull { it.packageName == pkg }
        }
    }
}
