package com.nuvio.tv.ui.components

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import com.nuvio.tv.core.image.collectionCover
import com.nuvio.tv.domain.model.CollectionFolder

fun collectionFolderCardImageUrl(
    folder: CollectionFolder,
    isFocused: Boolean
): String? {
    // GIF URL is only used as an animated overlay on focus (when focusGifEnabled is true).
    // When focusGifEnabled is off, fall back to cover image only — don't use the GIF
    // as a static poster since it would still animate via Coil's GIF decoder.
    return firstNonBlank(folder.coverImageUrl)
}

internal fun collectionFolderCoverRequest(
    context: Context,
    url: String?,
    widthPx: Int,
    heightPx: Int
): ImageRequest? = url?.let {
    ImageRequest.Builder(context)
        .data(it)
        .size(width = widthPx, height = heightPx)
        .collectionCover()
        .build()
}

@Composable
internal fun rememberCollectionFolderCover(url: String?, widthPx: Int = 1, heightPx: Int = 1): ImageRequest? {
    val context = LocalContext.current
    return remember(context, url, widthPx, heightPx) {
        collectionFolderCoverRequest(context, url, widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1))
    }
}

private fun firstNonBlank(vararg candidates: String?): String? {
    return candidates.firstOrNull { !it.isNullOrBlank() }?.trim()
}
