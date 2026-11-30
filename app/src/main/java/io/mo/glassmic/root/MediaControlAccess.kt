package io.mo.glassmic.root

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import io.mo.glassmic.service.MediaControlAccessService

/**
 * 「通知使用权」授权位：普通 App 拿到的唯一能让 [android.media.session.MediaSessionManager]
 * 读取活跃媒体会话的凭据（并且调用时要传自己的通知监听组件名）。
 */
object MediaControlAccess {

    private const val EXTRA_LISTENER_COMPONENT =
        "android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME"

    /** API 30 才有「单个通知监听器」的设置页，用字面量避免低版本编译期引用。 */
    private const val ACTION_LISTENER_DETAIL = "android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS"

    fun component(context: Context): ComponentName =
        ComponentName(context, MediaControlAccessService::class.java)

    fun isGranted(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.isNotificationListenerAccessGranted(component(context))
    }.getOrDefault(false)

    /** 跳系统授权页：优先直达本 App 的开关，旧系统退回整个通知使用权列表。 */
    fun openSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            start(
                context,
                Intent(ACTION_LISTENER_DETAIL).putExtra(
                    EXTRA_LISTENER_COMPONENT, component(context).flattenToString()
                )
            )
        } else {
            start(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    private fun start(context: Context, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val ok = runCatching { context.startActivity(intent) }.isSuccess
        if (ok) return
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
