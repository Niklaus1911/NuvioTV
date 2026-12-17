package com.nuvio.tv.ui.components

import android.content.Context
import coil3.size.Dimension
import coil3.size.Size
import com.nuvio.tv.ui.screens.ambient.ambientSlideshowImageRequest
import com.nuvio.tv.ui.screens.player.pauseOverlayCastPhotoRequest
import com.nuvio.tv.ui.screens.player.pauseOverlayLogoRequest
import com.nuvio.tv.ui.screens.player.postPlayThumbnailRequest
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BoundedImageRequestsTest {

    private val context: Context = mockk(relaxed = true)

    @Test
    fun `collection folder cover and focus gif requests bind exact pixel dimensions and unique keys`() = runTest {
        val url = "https://example.com/folder-cover.jpg"
        val small = collectionFolderCoverRequest(context, url, 240, 360)
        val large = collectionFolderCoverRequest(context, url, 480, 720)
        val gif = collectionFolderFocusGifRequest(context, url, 240, 360)

        assertNotNull(small)
        assertNotNull(large)
        assertEquals(Size(Dimension(240), Dimension(360)), small!!.sizeResolver.size())
        assertEquals(Size(Dimension(480), Dimension(720)), large!!.sizeResolver.size())
        assertEquals(Size(Dimension(240), Dimension(360)), gif.sizeResolver.size())
        assertNotEquals(small.memoryCacheKey, large.memoryCacheKey)
        assertNotEquals(small.memoryCacheKey, gif.memoryCacheKey)
        assertNull(collectionFolderCoverRequest(context, null, 240, 360))
    }

    @Test
    fun `ambient slideshow requests bind pixel dimensions and size-specific keys`() = runTest {
        val url = "https://example.com/artwork.png"
        val backdrop = ambientSlideshowImageRequest(context, url, 1920 to 1080)
        val logo = ambientSlideshowImageRequest(context, url, 920 to 300)

        assertEquals(Size(Dimension(1920), Dimension(1080)), backdrop.sizeResolver.size())
        assertEquals(Size(Dimension(920), Dimension(300)), logo.sizeResolver.size())
        assertNotEquals(backdrop.memoryCacheKey, logo.memoryCacheKey)
    }

    @Test
    fun `pause overlay logo and cast photo requests preserve aspect and size-specific keys`() = runTest {
        val logoUrl = "https://example.com/logo.png"
        val logoSmall = pauseOverlayLogoRequest(context, logoUrl, 144)
        val logoLarge = pauseOverlayLogoRequest(context, logoUrl, 192)
        assertEquals(Size(Dimension.Undefined, Dimension(144)), logoSmall.sizeResolver.size())
        assertEquals(Size(Dimension.Undefined, Dimension(192)), logoLarge.sizeResolver.size())
        assertNotEquals(logoSmall.memoryCacheKey, logoLarge.memoryCacheKey)

        val photoUrl = "https://example.com/cast.jpg"
        val photoSmall = pauseOverlayCastPhotoRequest(context, photoUrl, 240, 360)
        val photoLarge = pauseOverlayCastPhotoRequest(context, photoUrl, 320, 480)
        assertEquals(Size(Dimension(240), Dimension(360)), photoSmall.sizeResolver.size())
        assertEquals(Size(Dimension(320), Dimension(480)), photoLarge.sizeResolver.size())
        assertNotEquals(photoSmall.memoryCacheKey, photoLarge.memoryCacheKey)
    }

    @Test
    fun `post play thumbnail request includes dimensions and blur state in cache key`() = runTest {
        val url = "https://example.com/thumb.jpg"
        val plain = postPlayThumbnailRequest(context, url, blurred = false, widthPx = 224, heightPx = 128)
        val blurred = postPlayThumbnailRequest(context, url, blurred = true, widthPx = 224, heightPx = 128)
        val larger = postPlayThumbnailRequest(context, url, blurred = false, widthPx = 336, heightPx = 192)

        assertEquals(Size(Dimension(224), Dimension(128)), plain.sizeResolver.size())
        assertEquals(Size(Dimension(224), Dimension(128)), blurred.sizeResolver.size())
        assertEquals(Size(Dimension(336), Dimension(192)), larger.sizeResolver.size())
        assertNotEquals(plain.memoryCacheKey, blurred.memoryCacheKey)
        assertNotEquals(plain.memoryCacheKey, larger.memoryCacheKey)
    }
}
