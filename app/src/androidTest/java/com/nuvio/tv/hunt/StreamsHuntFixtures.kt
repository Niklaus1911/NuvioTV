package com.nuvio.tv.hunt

import com.nuvio.tv.core.streams.StreamBadgeFilter
import com.nuvio.tv.core.streams.StreamBadgeImport
import com.nuvio.tv.core.streams.StreamBadgeRules
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints

/** Torrentio/AIOStreams-shaped results: the same field lengths real addons send. */
object StreamsHuntFixtures {
    private val res = listOf("2160p", "1080p", "1080p", "720p", "480p")
    private val src = listOf("BluRay.REMUX", "WEB-DL", "WEBRip", "BluRay", "HDTV")
    private val vis = listOf("DV.HDR10", "HDR10Plus", "HDR", "SDR", "10bit")
    private val aud = listOf("TrueHD.7.1.Atmos", "DDP5.1.Atmos", "DTS-HD.MA.5.1", "AAC2.0", "DD5.1")
    private val cod = listOf("HEVC", "x265", "x264", "H.264", "AV1")
    private val grp = listOf("FraMeSToR", "NTb", "FLUX", "RARBG", "CtrlHD", "TGx")

    fun release(i: Int) = "The.Long.Example.Show.S02E0${i % 9 + 1}.An.Episode.Title.${res[i % 5]}.${src[(i / 5) % 5]}." +
        "${vis[(i / 3) % 5]}.${aud[(i / 7) % 5]}.${cod[(i / 2) % 5]}-${grp[i % 6]}$i"

    fun hash(addon: Int, i: Int) = "%040x".format((addon * 100_003L + i) * 7_919L + 17)

    fun torrent(addon: Int, i: Int, name: String = "Addon $addon") = Stream(
        name = "Torrentio\n${res[i % 5]} ${vis[(i / 3) % 5]}",
        title = "${release(i)}\nThe.Long.Example.Show.S02.COMPLETE/${release(i)}.mkv\n👤 ${i % 300} 💾 ${1 + i % 60}.${i % 9} GB ⚙️ TorrentGalaxy\nMulti Audio / 🇬🇧 / 🇮🇹",
        description = null, url = null, ytId = null, infoHash = hash(addon, i), fileIdx = i % 12, externalUrl = null,
        behaviorHints = StreamBehaviorHints(null, "torrentio|${res[i % 5]}|${src[(i / 5) % 5]}|${cod[(i / 2) % 5]}|$i", null, null,
            filename = release(i) + ".mkv"),
        addonName = name, addonLogo = null,
        sources = listOf("tracker:udp://tracker.example.org:1337/announce", "tracker:udp://open.example.org:80", "dht:" + hash(addon, i))
    )

    fun http(addon: Int, i: Int, name: String = "Addon $addon") = Stream(
        name = "[TB⚡] AIOStreams ${res[i % 5]}",
        title = null,
        description = "🎬 The Long Example Show (2023) S02E0${i % 9 + 1}\n🎥 ${src[(i / 5) % 5]} 📺 ${vis[(i / 3) % 5]} 🎞️ ${cod[(i / 2) % 5]}\n" +
            "🎧 ${aud[(i / 7) % 5]}\n📦 ${1 + i % 60}.${i % 9} GB 🔍 Indexer ${i % 14}\n📁 ${release(i)}.mkv",
        url = "https://aio.example.org/api/v1/playback/" + hash(addon, i).repeat(5) + "/" + release(i) + ".mkv",
        ytId = null, infoHash = null, fileIdx = null, externalUrl = null,
        behaviorHints = StreamBehaviorHints(null, "aio|${res[i % 5]}|${src[(i / 5) % 5]}|$i", null, null,
            videoSize = (1L + i % 60) * 1_073_741_824L, filename = release(i) + ".mkv"),
        addonName = name, addonLogo = null
    )

    /** [total] streams over [addons] groups, half of each torrents and half direct links. */
    fun groups(addons: Int, total: Int): List<AddonStreams> = (0 until addons).map { a ->
        val n = total / addons + if (a < total % addons) 1 else 0
        AddonStreams("Addon $a", null, (0 until n).map { if (it % 2 == 0) torrent(a, it) else http(a, it) })
    }

    /** [count] filters written the way shared badge packs write them. */
    fun badgeRules(count: Int, images: String = "https://example.org"): StreamBadgeRules {
        val base = listOf(
            "(?i)\\b(2160p|4k|uhd)\\b", "(?i)\\b(1440p|2k|qhd)\\b", "(?i)\\b(1080p|fhd)\\b", "(?i)\\b(720p)\\b", "(?i)\\b(576p|480p|sd)\\b",
            "(?i)\\bremux\\b", "(?i)^(?!.*remux).*\\b(blu-?ray|bdrip|brrip)\\b", "(?i)\\bweb[ ._-]?dl\\b", "(?i)\\bweb[ ._-]?rip\\b", "(?i)\\bhdtv\\b",
            "(?i)\\b(dv|dovi|dolby[ ._-]?vision)\\b", "(?i)\\bhdr10(\\+|plus)", "(?i)^(?!.*hdr10(\\+|plus)).*\\bhdr10\\b", "(?i)\\bhdr\\b", "(?i)\\bhlg\\b",
            "(?i)\\bimax\\b", "(?i)\\b(hevc|x265|h[ ._]?265)\\b", "(?i)\\b(avc|x264|h[ ._]?264)\\b", "(?i)\\bav1\\b", "(?i)\\b10[ -]?bit\\b",
            "(?i)\\batmos\\b", "(?i)\\btrue[ ._-]?hd\\b", "(?i)\\bdts[ ._-]?x\\b", "(?i)\\bdts[ ._-]?hd[ ._-]?ma\\b", "(?i)\\bdts\\b",
            "(?i)\\b(ddp|dd\\+|e-?ac-?3)", "(?i)\\b(dd|ac-?3)\\b", "(?i)\\baac", "(?i)\\bflac\\b", "(?i)\\bopus\\b",
            "(?i)[^0-9]7[ .]1", "(?i)[^0-9]5[ .]1", "(?i)[^0-9]2[ .]0", "(?i)\\b(multi|dual)[ ._-]?audio\\b", "(?i)(\\bita\\b|italian|🇮🇹)",
            "(?i)(\\beng\\b|english|🇬🇧)", "(?i)(\\bfre\\b|french|🇫🇷)", "(?i)(\\bger\\b|german|🇩🇪)", "(?i)(\\bspa\\b|spanish|🇪🇸)", "(?i)(\\bjpn\\b|japanese|🇯🇵)"
        )
        val groups = listOf("framestor", "ntb", "flux", "ctrlhd", "rarbg", "tgx", "epsilon", "sic", "playbd", "kralimarko", "hone", "bhdstudio")
        val patterns = base + (0 until 400).map { "(?i)-(${groups[it % groups.size]}$it|group$it|grp$it)\\b" }
        return StreamBadgeRules(listOf(StreamBadgeImport("https://example.org/badges.json",
            patterns.take(count).mapIndexed { i, p -> StreamBadgeFilter(id = "$i", name = "Badge $i", pattern = p, imageURL = "$images/b$i.png") })))
    }

    fun line(name: String, vararg kv: Pair<String, Any?>) =
        android.util.Log.i("10WH", "10WH|$name|" + kv.joinToString("|") { "${it.first}=${it.second}" })
    fun ms(nanos: Long) = "%.1f".format(java.util.Locale.ROOT, nanos / 1e6)
    fun median(values: List<Long>) = values.sorted()[values.size / 2]
}
