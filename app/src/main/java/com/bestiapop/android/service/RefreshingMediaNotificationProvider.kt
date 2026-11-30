package com.bestiapop.android.service

import android.content.Context
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList

/**
 * Tracks the latest built [MediaNotification] while delegating notification creation and async
 * callback delivery to [DefaultMediaNotificationProvider] so [MusicService] can recover foreground
 * promotion directly when Android rejects background FGS start.
 */
@UnstableApi
internal class RefreshingMediaNotificationProvider(
    context: Context,
    notificationId: Int,
    channelId: String,
    channelNameResourceId: Int,
) : MediaNotification.Provider {
    private val delegate =
        DefaultMediaNotificationProvider
            .Builder(context)
            .setNotificationId(notificationId)
            .setChannelId(channelId)
            .setChannelName(channelNameResourceId)
            .build()

    fun setSmallIcon(
        @DrawableRes resourceId: Int,
    ) {
        delegate.setSmallIcon(resourceId)
    }

    @Volatile
    var lastMediaNotification: MediaNotification? = null
        private set

    override fun createNotification(
        mediaSession: MediaSession,
        mediaButtonPreferences: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        val notification =
            delegate.createNotification(
                mediaSession,
                mediaButtonPreferences,
                actionFactory,
                object : MediaNotification.Provider.Callback {
                    override fun onNotificationChanged(notification: MediaNotification) {
                        lastMediaNotification = notification
                        onNotificationChangedCallback.onNotificationChanged(notification)
                    }
                },
            )
        lastMediaNotification = notification
        return notification
    }

    override fun handleCustomCommand(
        session: MediaSession,
        action: String,
        extras: Bundle,
    ): Boolean = delegate.handleCustomCommand(session, action, extras)

    override fun getNotificationChannelInfo(): MediaNotification.Provider.NotificationChannelInfo = delegate.notificationChannelInfo
}
