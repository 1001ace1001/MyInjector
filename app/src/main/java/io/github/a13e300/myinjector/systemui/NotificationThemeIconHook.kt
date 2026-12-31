package io.github.a13e300.myinjector.systemui

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.ColorFilter
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import android.widget.ImageView
import io.github.a13e300.myinjector.arch.IHook
import io.github.a13e300.myinjector.arch.hookAfter
import io.github.a13e300.myinjector.bridge.Unhook
import io.github.a13e300.myinjector.logE
import io.github.a13e300.myinjector.logI
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** HyperOS 3/4：普通通知的状态栏图标统一使用系统主题应用图标。 */
internal class NotificationThemeIconHook : IHook() {
    private val hooks = mutableListOf<Unhook>()
    private val reported = AtomicBoolean()
    private val descriptorSeen = AtomicBoolean()
    private val bitmapMiss = AtomicBoolean()
    private val bitmapUsed = AtomicBoolean()
    private val lsposedSeen = AtomicBoolean()
    private val lsposedBitmapMiss = AtomicBoolean()
    private val lsposedBitmapUsed = AtomicBoolean()
    private val viewBound = AtomicBoolean()
    private val themedIcons = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Icon, Boolean>()))
    private val themedViews = Collections.newSetFromMap(WeakHashMap<ImageView, Boolean>())

    private fun Class<*>.field(name: String): Field = getDeclaredField(name).apply { isAccessible = true }

    private fun safely(block: () -> Unit) {
        runCatching(block).onFailure {
            if (reported.compareAndSet(false, true)) logE("notification theme icon", it)
        }
    }

    override fun onHook() {
        if (hooks.isNotEmpty()) return
        // 只在具备 MIUI 实例注册表和主题图标服务的 SystemUI 安装。
        val appIcons = findClassOrNull("com.miui.systemui.graphics.AppIconsManager") ?: return
        val registry = findClass("com.miui.systemui.interfacesmanager.InterfacesImplManager")
        val getImpl = registry.getMethod("getImpl", Class::class.java)
        val getBitmap = appIcons.getMethod("getAppIconBitmap", Int::class.javaPrimitiveType, String::class.java)
        val manager = findClass("com.android.systemui.statusbar.notification.icon.IconManager")
        val entry = findClass("com.android.systemui.statusbar.notification.collection.NotificationEntry")
        val getDescriptor = manager.getDeclaredMethod("getIconDescriptor", entry, Boolean::class.javaPrimitiveType)
        val descriptor = getDescriptor.returnType
        val iconField = descriptor.field("icon")
        val typeField = descriptor.field("type")
        val clone = descriptor.getMethod("clone")
        val sbnField = entry.field("mSbn")
        val important = manager.getDeclaredMethod("isImportantConversation", entry).apply { isAccessible = true }
        val userId = StatusBarNotification::class.java.getMethod("getUserId")
        val userTracker = manager.field("userTracker")
        val activeUser = findClass("com.android.systemui.settings.UserTrackerImpl").getMethod("getUserId")
        val testPolicy = findClassOrNull("android.miui.AppOpsUtils")?.methods?.singleOrNull {
            it.name == "isExceptionByTestPolicy" && it.parameterTypes.contentEquals(arrayOf(String::class.java)) &&
                it.returnType == Boolean::class.javaPrimitiveType
        }
        val targetPackage = findClass("com.miui.systemui.notification.MiuiNotificationCompat")
            .getMethod("getTargetPkg", Notification::class.java)
        val settings = findClass("com.miui.systemui.notification.NotificationSettingsManager")
        val settingsInstance = settings.field("sINSTANCE")
        val canSubstitute = settings.getMethod("canSendSubstituteNotification", String::class.java)
        val isHybrid = findClass("com.miui.systemui.notification.MiuiBaseNotifUtil")
            .getMethod("isHybrid", StatusBarNotification::class.java)

        val iconView = findClass("com.android.systemui.statusbar.StatusBarIconView")
        val viewDescriptor = iconView.field("mIcon")
        val doze = iconView.field("mDozeAmount")
        val updateColor = iconView.getDeclaredMethod("updateIconColor").apply { isAccessible = true }
        val setIcon = iconView.getDeclaredMethod("set", descriptor)
        fun isThemed(view: ImageView): Boolean {
            val current = viewDescriptor.get(view) ?: return false
            val icon = iconField.get(current) as? Icon ?: return false
            return themedIcons.contains(icon)
        }

        try {
            hooks += updateColor.hookAfter { param ->
                if (param.throwable != null) return@hookAfter
                safely {
                    val view = param.thisObject as ImageView
                    // 仅对本 hook 生成的位图保留主题颜色，息屏仍走系统灰度/着色。
                    if (doze.getFloat(view) == 0f && isThemed(view)) view.setColorFilter(null as ColorFilter?)
                }
            }
            hooks += setIcon.hookAfter { param ->
                if (param.result != true) return@hookAfter
                safely {
                    val view = param.thisObject as ImageView
                    val themed = isThemed(view)
                    if (themed && viewBound.compareAndSet(false, true)) logI("notification theme icon: bound to view")
                    val wasThemed = if (themed) !themedViews.add(view) else themedViews.remove(view)
                    // 首次绑定以及视图复用时重新计算滤镜，避免沿用上一枚图标的着色。
                    if (themed != wasThemed) updateColor.invoke(view)
                }
            }
            hooks += getDescriptor.hookAfter { param ->
                val original = param.result ?: return@hookAfter
                safely {
                    if (descriptorSeen.compareAndSet(false, true)) logI("notification theme icon: descriptor reached")
                    if ((typeField.get(original) as? Enum<*>)?.name != "NotifSmallIcon") return@safely
                    val notificationEntry = param.args[0]
                    val sbn = sbnField.get(notificationEntry) as? StatusBarNotification ?: return@safely
                    val notification = sbn.notification
                    if (param.args[1] == false && important.invoke(param.thisObject, notificationEntry) == true) return@safely
                    val originalIcon = iconField.get(original) as? Icon ?: return@safely
                    val pkg = sbn.packageName ?: return@safely
                    val opPkg = sbn.opPkg
                    // 守护进程以系统身份发布状态通知，而主题图标属于管理器包名。
                    // 只特判日志中确认的系统通知，不改变其他 android 通知的图标。
                    val lsposedStatus = pkg == "android" && opPkg == "android" && sbn.uid == 1000 &&
                        notification.channelId == "lsposed_status" && sbn.id == 2000
                    val iconPackage = if (lsposedStatus) {
                        if (lsposedSeen.compareAndSet(false, true)) {
                            logI("notification theme icon: LSPosed status matched, original type=${originalIcon.type}")
                        }
                        "org.lsposed.manager"
                    } else {
                        if (pkg.isEmpty() || pkg == "android" || opPkg == "android" ||
                            testPolicy?.invoke(null, pkg) == true) return@safely
                        // 不覆盖 MIUI 专用定制和快应用图标；普通通知即使已有位图也重新取图。
                        if (notification.extras?.containsKey("miui.appIcon") == true ||
                            isHybrid.invoke(null, sbn) == true) return@safely
                        val target = targetPackage.invoke(null, notification) as? CharSequence
                        if (!target.isNullOrEmpty() && canSubstitute.invoke(settingsInstance.get(null), pkg) == true) {
                            target.toString()
                        } else pkg
                    }
                    val managerInstance = getImpl.invoke(null, appIcons) ?: return@safely
                    val postingUser = userId.invoke(sbn) as Int
                    val resolvedUser = if (postingUser >= 0) postingUser else
                        activeUser.invoke(userTracker.get(param.thisObject)) as Int
                    if (resolvedUser < 0) return@safely
                    val bitmap = getBitmap.invoke(managerInstance, resolvedUser, iconPackage) as? Bitmap
                    if (bitmap == null || bitmap.isRecycled) {
                        val reportedMiss = if (lsposedStatus) lsposedBitmapMiss else bitmapMiss
                        if (reportedMiss.compareAndSet(false, true)) {
                            logI(if (lsposedStatus) "notification theme icon: LSPosed status has no usable bitmap"
                            else "notification theme icon: no usable bitmap")
                        }
                        return@safely
                    }
                    val icon = Icon.createWithBitmap(bitmap)
                    val replacement = clone.invoke(original) ?: return@safely
                    // 不修改原生缓存；下次更新时仍从系统主题服务读取当前图标。
                    iconField.set(replacement, icon)
                    themedIcons.add(icon)
                    param.result = replacement
                    val reportedUse = if (lsposedStatus) lsposedBitmapUsed else bitmapUsed
                    if (reportedUse.compareAndSet(false, true)) {
                        val source = if (lsposedStatus) "LSPosed status" else "app notification"
                        logI("notification theme icon: $source bitmap applied, original type=${originalIcon.type}")
                    }
                }
            }
            logI("notification theme icon: hooks installed")
        } catch (error: Throwable) {
            onUnhook()
            throw error
        }
    }

    override fun onUnhook(): Boolean {
        hooks.asReversed().forEach { it.unhook() }
        hooks.clear()
        themedIcons.clear()
        themedViews.clear()
        return true
    }
}
