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
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
        assertSnapshotMatchesFlows(emptyPreferences())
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
        assertSnapshotMatchesFlows(prefs)
    }

    @Test
    fun `invalid stored values use the same fallbacks as individual flows`() = runBlocking {
        val prefs = emptyPreferences().toMutablePreferences().apply {
            this[stringPreferencesKey("selected_layout")] = "unknown"
            this[stringPreferencesKey("home_imdb_ratings_visibility")] = "unknown"
            this[stringPreferencesKey("focused_poster_backdrop_trailer_playback_target")] = "unknown"
            this[intPreferencesKey("poster_card_width_dp")] = 0
            this[intPreferencesKey("poster_card_height_dp")] = -1
        }.toPreferences()
        assertSnapshotMatchesFlows(prefs)
    }

    @Test
    fun `switching profiles while the read is pending uses the new profile`() = runBlocking {
        val activeProfile = MutableStateFlow(1)
        val pending = MutableSharedFlow<Preferences>()
        val prefs = emptyPreferences().toMutablePreferences().apply {
            this[stringPreferencesKey("selected_layout")] = HomeLayout.CLASSIC.name
        }.toPreferences()
        val firstStore = mockk<DataStore<Preferences>>()
        val secondStore = mockk<DataStore<Preferences>>()
        every { firstStore.data } returns pending
        every { secondStore.data } returns flowOf(prefs)
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(1, "layout_settings") } returns firstStore
        every { factory.get(2, "layout_settings") } returns secondStore
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns activeProfile
        val layout = LayoutPreferenceDataStore(factory, profileManager)

        withTimeout(5_000) {
            val snapshot = async { layout.readFolderDetailLayoutSnapshot() }
            // Two eager settings flows and the pending folder read.
            pending.subscriptionCount.first { it == 3 }
            activeProfile.value = 2
            assertEquals(HomeLayout.CLASSIC, snapshot.await().selectedLayout)
        }
    }

    private suspend fun assertSnapshotMatchesFlows(preferences: Preferences) {
        val (layout, dataReads) = layout(preferences)
        val expected = FolderDetailLayoutSnapshot(
            selectedLayout = layout.selectedLayout.first(),
            homeImdbRatingsVisibility = layout.homeImdbRatingsVisibility.first(),
            posterLabelsEnabled = layout.posterLabelsEnabled.first(),
            modernPosterLabelsEnabled = layout.modernPosterLabelsEnabled.first(),
            catalogAddonNameEnabled = layout.catalogAddonNameEnabled.first(),
            catalogTypeSuffixEnabled = layout.catalogTypeSuffixEnabled.first(),
            hideUnreleasedContent = layout.hideUnreleasedContent.first(),
            showFullReleaseDate = layout.showFullReleaseDate.first(),
            modernLandscapePostersEnabled = layout.modernLandscapePostersEnabled.first(),
            modernHeroFullScreenBackdropEnabled = layout.modernHeroFullScreenBackdropEnabled.first(),
            alwaysShowLandscapeClearlogo = layout.alwaysShowLandscapeClearlogo.first(),
            heroDescriptionAutoScrollEnabled = layout.heroDescriptionAutoScrollEnabled.first(),
            focusedPosterBackdropExpandEnabled = layout.focusedPosterBackdropExpandEnabled.first(),
            focusedPosterBackdropExpandDelaySeconds = layout.focusedPosterBackdropExpandDelaySeconds.first(),
            focusedPosterBackdropTrailerEnabled = layout.focusedPosterBackdropTrailerEnabled.first(),
            focusedPosterBackdropTrailerMuted = layout.focusedPosterBackdropTrailerMuted.first(),
            focusedPosterBackdropTrailerPlaybackTarget = layout.focusedPosterBackdropTrailerPlaybackTarget.first(),
            classicFocusGradientEnabled = layout.classicFocusGradientEnabled.first(),
            posterCardWidthDp = layout.posterCardWidthDp.first(),
            posterCardHeightDp = layout.posterCardHeightDp.first(),
            posterCardCornerRadiusDp = layout.posterCardCornerRadiusDp.first()
        )
        assertEquals(21, dataReads.getAndSet(0))
        assertEquals(expected, layout.readFolderDetailLayoutSnapshot())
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
