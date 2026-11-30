package io.mo.glassmic.service

import android.service.notification.NotificationListenerService

/**
 * 只为了拿到「通知使用权」这个授权位。
 *
 * [android.media.session.MediaSessionManager.getActiveSessions] 允许持有 MEDIA_CONTENT_CONTROL 的
 * 调用方读取活跃媒体会话，普通 App 只有一条替代路径：自己是一个**已启用**的通知监听器。
 * 所以这里挂一个空壳监听器，用户在系统设置里授予通知使用权后，实时应用音频的暂停/继续
 * 就能直接操控原 App 的播放器。
 *
 * 本服务不读取、不缓存、不上传任何通知内容——所有回调都不实现。
 */
class MediaControlAccessService : NotificationListenerService()
