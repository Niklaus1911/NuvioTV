package com.nuvio.tv.core.debrid

import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.DebridStreamAudioChannel
import com.nuvio.tv.domain.model.DebridStreamAudioTag
import com.nuvio.tv.domain.model.DebridStreamEncode
import com.nuvio.tv.domain.model.DebridStreamLanguage
import com.nuvio.tv.domain.model.DebridStreamQuality
import com.nuvio.tv.domain.model.DebridStreamResolution
import com.nuvio.tv.domain.model.DebridStreamVisualTag
import com.nuvio.tv.domain.model.Stream
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

/** Checks token matching against the regular expressions it replaced. */
class DirectDebridStreamFilterTokenTest {
    private val resolutions = listOf(
        pattern("2160p?|4k|uhd") to DebridStreamResolution.P2160,
        pattern("1440p?|2k") to DebridStreamResolution.P1440,
        pattern("1080p?|fhd") to DebridStreamResolution.P1080,
        pattern("720p?|hd") to DebridStreamResolution.P720,
        pattern("576p?") to DebridStreamResolution.P576,
        pattern("480p?|sd") to DebridStreamResolution.P480,
        pattern("360p?") to DebridStreamResolution.P360
    )
    private val qualities = listOf(
        pattern("cam") to DebridStreamQuality.CAM,
        pattern("ts") to DebridStreamQuality.TS,
        pattern("tc") to DebridStreamQuality.TC,
        pattern("scr") to DebridStreamQuality.SCR
    )
    private val visualTags = listOf(
        pattern("hlg") to DebridStreamVisualTag.HLG,
        pattern("3d") to DebridStreamVisualTag.THREE_D,
        pattern("imax") to DebridStreamVisualTag.IMAX,
        pattern("ai") to DebridStreamVisualTag.AI,
        pattern("sdr") to DebridStreamVisualTag.SDR
    )
    private val audioTags = listOf(
        pattern("atmos") to DebridStreamAudioTag.ATMOS,
        Regex("${pattern("dd")}|ac3|dolby digital") to DebridStreamAudioTag.DD,
        pattern("dts") to DebridStreamAudioTag.DTS,
        pattern("opus") to DebridStreamAudioTag.OPUS,
        pattern("flac") to DebridStreamAudioTag.FLAC,
        pattern("aac") to DebridStreamAudioTag.AAC
    )
    private val audioChannels = listOf(
        pattern("7\\.1") to DebridStreamAudioChannel.CH_7_1,
        pattern("6\\.1") to DebridStreamAudioChannel.CH_6_1,
        pattern("5\\.1|6ch") to DebridStreamAudioChannel.CH_5_1,
        pattern("2\\.0") to DebridStreamAudioChannel.CH_2_0
    )
    private val encodes = listOf(
        pattern("av1") to DebridStreamEncode.AV1,
        pattern("hevc|h265|x265") to DebridStreamEncode.HEVC,
        pattern("avc|h264|x264") to DebridStreamEncode.AVC,
        pattern("xvid") to DebridStreamEncode.XVID,
        pattern("divx") to DebridStreamEncode.DIVX
    )
    private val languages = listOf(
        pattern("en|eng|english") to DebridStreamLanguage.EN,
        pattern("hi|hin|hindi") to DebridStreamLanguage.HI,
        pattern("it|ita|italian|italiano") to DebridStreamLanguage.IT,
        pattern("es|spa|esp|spanish|espanol|castellano") to DebridStreamLanguage.ES,
        pattern("fr|fre|french|truefrench") to DebridStreamLanguage.FR,
        pattern("de|ger|deu|german|deutsch") to DebridStreamLanguage.DE,
        pattern("pt|portuguese|portugues") to DebridStreamLanguage.PT,
        pattern("pl|pol|polish") to DebridStreamLanguage.PL,
        pattern("cs|cze|czech") to DebridStreamLanguage.CS,
        pattern("la|latino") to DebridStreamLanguage.LA,
        pattern("ja|jpn|japanese") to DebridStreamLanguage.JA,
        pattern("ko|kor|korean") to DebridStreamLanguage.KO,
        pattern("zh|chinese") to DebridStreamLanguage.ZH,
        pattern("he|heb|hebrew") to DebridStreamLanguage.HE,
        pattern("multi") to DebridStreamLanguage.MULTI,
        pattern("unknown") to DebridStreamLanguage.UNKNOWN
    )

    @Test
    fun `release names match the same tokens as the regular expressions`() {
        listOf(
            "",
            "dts",
            "xdts dts",
            "dtsdts dtsx",
            "Movie.2023.2160p.UHD.BluRay.REMUX.DV.HDR10+.HEVC.TrueHD.7.1.Atmos-FraMeSToR.mkv",
            "Movie.2023.1080p.WEB-DL.DDP5.1.H.265-NTb",
            "Movie.2023.1080p.WEB-DL.DD.5.1.h265-NTb",
            "Movie_2023_720p_HDTV_x264_AAC_2.0_ITA_ENG",
            "Movie 720p 1080 4K",
            "Movie 10800p x1080p 1080px 1080",
            "Película.Españolé.es.1080p.Castellano",
            "👤 12 💾 1.81 GB ⚙️ TPB\n🇬🇧ENG🇬🇧 / 🇮🇹 Ita\r\n5.1\u2028AV1",
            "H\u0130NDI H\u0130 \u0130TA iTA ITA\u0307 mult\u0131",
            "15.1 5.11 5.1ch 6CH 5_1 57.1",
            "CAM-TS.TC SCR"
        ).forEach { assertSameTokens(it) }
    }

    @Test
    fun `random texts match the same tokens as the regular expressions`() {
        val random = Random(4056)
        val tokens = ("2160p 2160 4k uhd 1440p 1440 2k 1080p 1080 fhd 720p 720 hd 576p 576 480p 480 sd 360p 360 " +
            "cam ts tc scr hlg 3d imax ai sdr atmos dd dts opus flac aac 7.1 6.1 5.1 6ch 2.0 " +
            "av1 hevc h265 x265 avc h264 x264 xvid divx en eng english hi hin hindi it ita italian italiano " +
            "es spa esp spanish espanol castellano fr fre french truefrench de ger deu german deutsch pt portuguese portugues " +
            "pl pol polish cs cze czech la latino ja jpn japanese ko kor korean zh chinese he heb hebrew multi unknown " +
            "h.265 ddp5.1 dtsx ac3").split(" ")
        // \u212A is the Kelvin sign, which lowercases to k. \uD83D is half of an emoji.
        val glue = listOf(
            "", "", "", " ", " ", ".", "-", "_", "+", "/", "[", "\n", "\r\n", "\u0085", "\u2028", "x", "p", "s", "z", "a",
            "0", "1", "9", "\u00E9", "\u00DF", "\u0130", "\u0131", "\u0307", "\u212A", "\u0661", "\uD83C\uDDEE\uD83C\uDDF9", "\uD83D"
        )
        val seen = mutableSetOf<Any>()
        repeat(6_000) {
            val text = buildString {
                append(glue.random(random))
                repeat(random.nextInt(1, 7)) {
                    val token = tokens.random(random)
                    when (random.nextInt(3)) {
                        0 -> append(token)
                        1 -> append(token.uppercase())
                        else -> token.forEach { append(if (random.nextBoolean()) it.uppercaseChar() else it) }
                    }
                    append(glue.random(random))
                }
            }
            val quality = if (random.nextInt(4) == 0) tokens.random(random) else null
            seen.addAll(assertSameTokens(text, quality))
        }

        // Every token group matched at least once, so none of the comparisons above was always empty.
        val all = listOf(resolutions, qualities, visualTags, audioTags, audioChannels, encodes, languages)
        assertEquals(emptyList<Any>(), all.flatten().map { it.second }.filterNot { it in seen })
    }

    /** Returns the values expected for [text]. */
    private fun assertSameTokens(text: String, quality: String? = null): List<Any> {
        val facts = DirectDebridStreamFilter.facts(stream(text, quality), DebridSettings())
        val searched = listOfNotNull(text, quality).joinToString(" ").lowercase()
        val resolution = quality?.lowercase()?.let { resolutions.firstIn(it) } ?: resolutions.firstIn(searched)
        val expectedQuality = qualities.firstIn(searched) ?: DebridStreamQuality.UNKNOWN
        val expected = listOf<List<Any>>(
            listOf(resolution ?: DebridStreamResolution.UNKNOWN),
            listOf(expectedQuality),
            visualTags.allIn(searched),
            audioTags.allIn(searched),
            audioChannels.allIn(searched).ifEmpty { listOf(DebridStreamAudioChannel.UNKNOWN) },
            listOf(encodes.firstIn(searched) ?: DebridStreamEncode.UNKNOWN),
            languages.allIn(searched)
        )
        val actual = listOf<List<Any>>(
            listOf(facts.resolution),
            // Qualities found by plain substring ("remux") come first and are not token matches.
            listOf(facts.quality.takeIf { it in tokenQualities } ?: expectedQuality),
            facts.visualTags.filter { tag -> visualTags.any { it.second == tag } },
            facts.audioTags.filter { tag -> audioTags.any { it.second == tag } },
            facts.audioChannels,
            listOf(facts.encode),
            facts.languages
        )
        assertEquals(text, expected, actual)
        return expected.flatten()
    }

    private val tokenQualities = qualities.map { it.second } + DebridStreamQuality.UNKNOWN

    private fun pattern(tokens: String) = Regex("(^|[^a-z0-9])($tokens)([^a-z0-9]|$)")

    private fun <T> List<Pair<Regex, T>>.firstIn(text: String): T? = firstOrNull { it.first.containsMatchIn(text) }?.second

    private fun <T> List<Pair<Regex, T>>.allIn(text: String): List<T> = filter { it.first.containsMatchIn(text) }.map { it.second }

    private fun stream(text: String, quality: String?) = Stream(
        name = null,
        title = null,
        description = text,
        url = null,
        ytId = null,
        infoHash = null,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = null,
        addonName = "Addon",
        addonLogo = null,
        quality = quality
    )
}
