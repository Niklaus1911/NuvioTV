package com.nuvio.tv.ui.components

import com.nuvio.tv.ui.navigation.Screen

enum class StartupDestination {
    Loading,
    ProfileSelection,
    Setup,
    Home,
    Content
}

fun startupDestinationForRoute(route: String?): StartupDestination = when (route) {
    null -> StartupDestination.Loading
    Screen.ExperienceModeSelection.route, Screen.LayoutSelection.route -> StartupDestination.Setup
    Screen.Home.route -> StartupDestination.Home
    else -> StartupDestination.Content
}

fun shouldShowStartupSplash(
    enabled: Boolean,
    complete: Boolean,
    destination: StartupDestination
): Boolean = enabled && !complete &&
    (destination == StartupDestination.Loading || destination == StartupDestination.Home)

/** [openWithoutLogin]: the account server cannot be reached and every profile's lock state is known. */
fun isStartupContentReady(hasSeenAuthQr: Boolean?, loginKnown: Boolean, openWithoutLogin: Boolean): Boolean =
    hasSeenAuthQr != null && (loginKnown || (hasSeenAuthQr && openWithoutLogin))

/** A profile without a saved lock state (none downloaded yet, or an unreadable store) is unknown, not unlocked. */
fun areProfileLocksKnown(profileIds: List<Int>, savedPinStates: Map<Int, Boolean>): Boolean =
    profileIds.isNotEmpty() && savedPinStates.keys.containsAll(profileIds)

/** [mustPickProfile] wins over a remembered or restored profile: the app opened without the login. */
fun shouldAutoSelectProfile(
    mustPickProfile: Boolean,
    alreadySelected: Boolean,
    switchedManually: Boolean,
    rememberLastProfile: Boolean,
    hasEverSelectedProfile: Boolean,
    activeProfileHasPin: Boolean
): Boolean = !mustPickProfile && !alreadySelected && !switchedManually &&
    rememberLastProfile && hasEverSelectedProfile && !activeProfileHasPin

fun shouldShowProfilePicker(
    mustPickProfile: Boolean,
    alreadySelected: Boolean,
    profileCount: Int,
    activeProfileHasPin: Boolean
): Boolean = mustPickProfile || (!alreadySelected && (profileCount > 1 || activeProfileHasPin))

fun shouldShowHomeStartupLoader(
    loading: Boolean,
    sharedSplashEnabled: Boolean,
    startupComplete: Boolean
): Boolean = loading && (!sharedSplashEnabled || startupComplete)
