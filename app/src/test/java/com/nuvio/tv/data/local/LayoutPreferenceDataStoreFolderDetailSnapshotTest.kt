package com.nuvio.tv.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.FocusedPosterTrailerPlaybackTarget
import com.nuvio.tv.domain.model.HomeImdbRatingsVisibility
import com.nuvio.tv.domain.model.HomeLayout
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class LayoutPreferenceDataStoreFolderDetailSnapshotTest {

    @Test
    fun `empty preferences match every individual flow and read once`() = runBlocking {
        val (layout, dataReads) = layout(emptyPreferences())

        val expected = listOf(
            layout.selectedLayout.first(), layout.homeImdbRatingsVisibility.first(),
            layout.posterLabelsEnabled.first(), layout.modernPosterLabelsEnabled.first(),
            layout.catalogAddonNameEnabled.first(), layout.catalogTypeSuffixEnabled.first(),
            layout.hideUnreleasedContent.first(), layout.showFullReleaseDate.first(),
            layout.modernLandscapePostersEnabled.first(), layout.modernHeroFullScreenBackdropEnabled.first(),
            layout.alwaysShowLandscapeClearlogo.first(), layout.heroDescriptionAutoScrollEnabled.first(),
            layout.focusedPosterBackdropExpandEnabled.first(), layout.focusedPosterBackdropExpandDelaySeconds.first(),
            layout.focusedPosterBackdropTrailerEnabled.first(), layout.focusedPosterBackdropTrailerMuted.first(),
            layout.focusedPosterBackdropTrailerPlaybackTarget.first(), layout.classicFocusGradientEnabled.first(),
            layout.posterCardWidthDp.first(), layout.posterCardHeightDp.first(), layout.posterCardCornerRadiusDp.first()
        )
        assertEquals(21, dataReads.getAndSet(0))

        val snapshot = layout.readFolderDetailLayoutSnapshot()

        assertEquals(expected, listOf(
            snapshot.selectedLayout, snapshot.homeImdbRatingsVisibility,
            snapshot.posterLabelsEnabled, snapshot.modernPosterLabelsEnabled,
            snapshot.catalogAddonNameEnabled, snapshot.catalogTypeSuffixEnabled,
            snapshot.hideUnreleasedContent, snapshot.showFullReleaseDate,
            snapshot.modernLandscapePostersEnabled, snapshot.modernHeroFullScreenBackdropEnabled,
            snapshot.alwaysShowLandscapeClearlogo, snapshot.heroDescriptionAutoScrollEnabled,
            snapshot.focusedPosterBackdropExpandEnabled, snapshot.focusedPosterBackdropExpandDelaySeconds,
            snapshot.focusedPosterBackdropTrailerEnabled, snapshot.focusedPosterBackdropTrailerMuted,
            snapshot.focusedPosterBackdropTrailerPlaybackTarget, snapshot.classicFocusGradientEnabled,
            snapshot.posterCardWidthDp, snapshot.posterCardHeightDp, snapshot.posterCardCornerRadiusDp
        ))
        assertEquals(1, dataReads.get())
    }

    @Test
    fun `populated preferences preserve individual flow values`() = runBlocking {
        val prefs = emptyPreferences().toMutablePreferences().apply {
            this[stringPreferencesKey("selected_layout")] = HomeLayout.CLASSIC.name
            this[stringPreferencesKey("home_imdb_ratings_visibility")] = HomeImdbRatingsVisibility.HIDE_ALL.name
            this[booleanPreferencesKey("poster_labels_enabled")] = false
            this[booleanPreferencesKey("modern_poster_labels_enabled")] = true
            this[booleanPreferencesKey("catalog_addon_name_enabled")] = false
            this[booleanPreferencesKey("catalog_type_suffix_enabled")] = false
            this[booleanPreferencesKey("hide_unreleased_content")] = true
            this[booleanPreferencesKey("show_full_release_date")] = false
            this[booleanPreferencesKey("modern_landscape_posters_enabled")] = true
            this[booleanPreferencesKey("modern_hero_full_screen_backdrop")] = true
            this[booleanPreferencesKey("always_show_landscape_clearlogo")] = true
            this[booleanPreferencesKey("hero_description_auto_scroll_enabled")] = true
            this[booleanPreferencesKey("focused_poster_backdrop_expand_enabled")] = false
            this[intPreferencesKey("focused_poster_backdrop_expand_delay_seconds")] = -5
            this[booleanPreferencesKey("focused_poster_backdrop_trailer_enabled")] = true
            this[booleanPreferencesKey("focused_poster_backdrop_trailer_muted")] = false
            this[stringPreferencesKey("focused_poster_backdrop_trailer_playback_target")] =
                FocusedPosterTrailerPlaybackTarget.EXPANDED_CARD.name
            this[booleanPreferencesKey("classic_focus_gradient_enabled")] = true
            this[intPreferencesKey("poster_card_width_dp")] = 201
            this[intPreferencesKey("poster_card_height_dp")] = 301
            this[intPreferencesKey("poster_card_corner_radius_dp")] = 17
        }.toPreferences()
        val (layout, dataReads) = layout(prefs)

        val snapshot = layout.readFolderDetailLayoutSnapshot()

        assertEquals(HomeLayout.CLASSIC, snapshot.selectedLayout)
        assertEquals(HomeImdbRatingsVisibility.HIDE_ALL, snapshot.homeImdbRatingsVisibility)
        assertEquals(false, snapshot.posterLabelsEnabled)
        assertEquals(true, snapshot.modernPosterLabelsEnabled)
        assertEquals(false, snapshot.catalogAddonNameEnabled)
        assertEquals(false, snapshot.catalogTypeSuffixEnabled)
        assertEquals(true, snapshot.hideUnreleasedContent)
        assertEquals(false, snapshot.showFullReleaseDate)
        assertEquals(true, snapshot.modernLandscapePostersEnabled)
        assertEquals(true, snapshot.modernHeroFullScreenBackdropEnabled)
        assertEquals(true, snapshot.alwaysShowLandscapeClearlogo)
        assertEquals(true, snapshot.heroDescriptionAutoScrollEnabled)
        assertEquals(false, snapshot.focusedPosterBackdropExpandEnabled)
        assertEquals(0, snapshot.focusedPosterBackdropExpandDelaySeconds)
        assertEquals(true, snapshot.focusedPosterBackdropTrailerEnabled)
        assertEquals(false, snapshot.focusedPosterBackdropTrailerMuted)
        assertEquals(FocusedPosterTrailerPlaybackTarget.EXPANDED_CARD, snapshot.focusedPosterBackdropTrailerPlaybackTarget)
        assertEquals(true, snapshot.classicFocusGradientEnabled)
        assertEquals(201, snapshot.posterCardWidthDp)
        assertEquals(301, snapshot.posterCardHeightDp)
        assertEquals(17, snapshot.posterCardCornerRadiusDp)
        assertEquals(1, dataReads.get())
    }

    private suspend fun layout(
        preferences: Preferences
    ): Pair<LayoutPreferenceDataStore, AtomicInteger> {
        val dataReads = AtomicInteger(0)
        val eagerSubscriptionsReady = CompletableDeferred<Unit>()
        val store = object : DataStore<Preferences> {
            override val data: Flow<Preferences>
                get() {
                    if (dataReads.incrementAndGet() >= 2) {
                        eagerSubscriptionsReady.complete(Unit)
                    }
                    return flowOf(preferences)
                }

            override suspend fun updateData(
                transform: suspend (t: Preferences) -> Preferences
            ): Preferences = preferences
        }
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(1, "layout_settings") } returns store
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        val layout = LayoutPreferenceDataStore(factory, profileManager)
        withTimeout(5_000) { eagerSubscriptionsReady.await() }
        dataReads.set(0)
        return layout to dataReads
    }
}
