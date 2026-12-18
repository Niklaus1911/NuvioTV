# SDMC 270 measurements for #5300

Android 14, Amlogic S905X4, 32-bit ARM fullDebug APKs. These are elapsed times on the physical TV. Release builds and other hardware may behave differently.

## Library

[Comparison build](https://github.com/Niklaus1911/NuvioTV/actions/runs/50195790476). A temporary fork job copied the Library calculation and helpers from 313c78d9a and 2385d2b05 into the same app. The Android instrumentation runner used both versions on the same thread, on the same deterministic input objects. For each size and operation it checked equality, warmed each version three more times, then timed 12 pairs with alternating order. Three fresh instrumentation sessions yielded 36 pairs per case. The test compared the entire resulting LibraryUiState after timing every call. All outputs matched.

The elapsed_ns field in library-samples.csv covers withVisibleItems, including filtering, counting, sorting and construction of the new UI state. It excludes data fetching, input latency, recomposition and rendering. The rounds are repeated measurements within three sessions. Compare medians within each scenario rather than treating all samples as independent users.

- added uses local Library with newest additions first.
- title uses local Library sorted by title ascending.
- release uses MDBList sorted by descending release year with local fallback ordering.
- filtered uses local Library with Movie and Action filters and newest additions first.

These are synthetic libraries. A third of the entries are series. The other entries are movies. The fixture varies titles, years, genres, missing dates and leading articles. For 100, 1,000 and 3,000 entries respectively, 13, 133 and 400 entries match the selective filter. The sort cases include all entries.

## Playback

The playback-recheck.csv file records the original comparison APK based on 8413a4c and the [updated draft APK](https://github.com/Niklaus1911/NuvioTV/actions/runs/50192733398) based on 2385d2b05. The clips used the same ADB loopback source for both versions, with 24 fps SDR video, silent AAC and English SubRip subtitles. Sample time starts at the first decoder log for each run. Counts are cumulative.

- four was the first 4K run after waking the TV. 135 drops preceded the first remote command during playback. Two more occurred near resume.
- start1, start2 and start3 were ordinary starts of the 4K clip while already awake. Two runs per APK.
- wake started 4K playback about five seconds after waking from a short sleep. The original and revised APKs both had heavy startup drops.
- later repeated this with about 24 seconds before playback. The original recorded 130 drops and the draft zero. One sample each is inconclusive.
- hd rechecked 1080p AVC on the draft with captions and controls.

The 4K video plane is missing from captures on this box. The counters and UI checks cannot determine display smoothness. The earlier decoder-samples.csv covers 8413a4c and fedad0e44, with separate input timing and different sample windows.
