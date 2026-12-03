package com.bestiapop.android.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Precision
import com.bestiapop.android.data.model.OfflineMessages
import com.bestiapop.android.data.network.HttpClients
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Media3 [BitmapLoader] backed by Coil's shared singleton [coil.ImageLoader] so notifications,
 * lockscreen and Android Auto reuse Coil's disk/memory cache and `YouTubeThumbnailInterceptor`
 * instead of re-downloading artwork through an uncached Media3 HTTP client.
 */
@UnstableApi
internal class CoilBitmapLoader(
    context: Context,
    private val scope: CoroutineScope,
    private val maxSizePx: Int = DEFAULT_NOTIFICATION_ART_PX,
) : BitmapLoader {
    private val appContext = context.applicationContext
    private val delegate = DataSourceBitmapLoader.Builder(appContext).build()

    override fun supportsMimeType(mimeType: String): Boolean = delegate.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = delegate.decodeBitmap(data)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return delegate.loadBitmap(uri)
        }
        val future = SettableFuture.create<Bitmap>()
        scope.launch {
            if (future.isCancelled) return@launch
            try {
                if (HttpClients.isOfflineMode()) {
                    future.setException(java.io.IOException(OfflineMessages.blockedByUser))
                    return@launch
                }
                val request =
                    ImageRequest
                        .Builder(appContext)
                        .data(uri)
                        .size(maxSizePx)
                        .precision(Precision.INEXACT)
                        .allowHardware(false)
                        .diskCacheKey(uri.toString())
                        .build()
                val result = appContext.imageLoader.execute(request)
                val bitmap = ((result as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap
                if (bitmap != null) {
                    future.set(bitmap)
                } else if (HttpClients.isOfflineMode()) {
                    future.setException(java.io.IOException(OfflineMessages.blockedByUser))
                } else {
                    val fallback = delegate.loadBitmap(uri)
                    future.setFuture(fallback)
                }
            } catch (t: Throwable) {
                future.setException(t)
            }
        }
        return future
    }

    companion object {
        private const val DEFAULT_NOTIFICATION_ART_PX = 600
    }
}
