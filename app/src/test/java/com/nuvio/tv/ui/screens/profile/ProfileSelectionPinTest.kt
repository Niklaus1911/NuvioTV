package com.nuvio.tv.ui.screens.profile

import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.ProfileSyncService
import com.nuvio.tv.data.local.ProfileLockStateDataStore
import com.nuvio.tv.data.local.ThemeDataStore
import com.nuvio.tv.data.remote.supabase.ProfileBackgroundRepository
import com.nuvio.tv.data.repository.MemberAccessRepository
import com.nuvio.tv.domain.model.MemberAccess
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileSelectionPinTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val profileManager = mockk<ProfileManager>(relaxed = true) {
        every { activeProfileId } returns MutableStateFlow(1)
        every { profiles } returns MutableStateFlow((1..2).map { UserProfile(it, "Profile $it", "#1E88E5") })
        every { activeProfile } returns null
    }

    @Test
    fun `offline a profile with a saved PIN opens only after the PIN is verified`() =
        runTest(mainDispatcherRule.dispatcher) {
            val events = mutableListOf<String>()
            val viewModel = viewModel()
            fun select(id: Int, pinVerified: Boolean) {
                viewModel.selectProfile(id, pinVerified, { events += "pin $id" }, { events += "open $id" }, { events += "failed" })
                runCurrent()
            }

            select(1, pinVerified = false)
            assertEquals(listOf("pin 1"), events)
            coVerify(exactly = 0) { profileManager.setActiveProfile(any()) }

            select(2, pinVerified = false)
            select(1, pinVerified = true)
            assertEquals(listOf("pin 1", "open 2", "open 1"), events)
        }

    private fun viewModel() = ProfileSelectionViewModel(
        profileManager,
        mockk<ProfileSyncService>(relaxed = true) {
            coEvery { pullProfileLockStates() } returns Result.failure(IOException("offline"))
        },
        mockk(relaxed = true), mockk(relaxed = true),
        mockk<ProfileBackgroundRepository>(relaxed = true) { every { catalog } returns MutableStateFlow(emptyList()) },
        mockk<MemberAccessRepository>(relaxed = true) { every { access } returns MutableStateFlow(MemberAccess.None) },
        mockk<ProfileLockStateDataStore>(relaxed = true) {
            every { pinEnabled } returns flowOf(mapOf(1 to true, 2 to false))
        },
        mockk<ThemeDataStore>(relaxed = true) { every { observeThemeForProfile(any()) } returns flowOf(null) }
    )
}
