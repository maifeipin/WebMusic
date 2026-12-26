package com.maifeipin.webmusic.ui.video.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨内核、跨集音轨与字幕语义偏好匹配回归测试：
 * 验证绝不复用另一内核原始 ID，且显式关闭字幕状态跨核/跨集可靠继承。
 */
class VideoTrackPreferenceMatcherTest {

    @Test
    fun matchesAudioByNormalizedLanguageAndClosestChannelsAcrossEngines() {
        // 用户在 Media3 选择了中文 5.1 音轨（exo_a_0_1）
        val exoSelected = VideoTrackOption(
            id = "exo_a_0_1",
            kind = VideoTrackKind.AUDIO,
            label = "中文 · 5.1 声道 · AC3",
            language = "chi",
            channelCount = 6,
            isSelected = true
        )
        val prefs = VideoTrackPreferenceMatcher.updateAudioPreference(VideoTrackPreferences(), exoSelected)
        assertEquals("zh", prefs.preferredAudioLanguage)
        assertEquals(6, prefs.preferredAudioChannels)

        // 切换到 LibVLC 或下一集后，轨道 ID 变为完全不同的 vlc_a_*，仍能精准匹配中文 5.1
        val vlcTracks = listOf(
            VideoTrackOption("vlc_a_2", VideoTrackKind.AUDIO, "English Stereo", language = "eng", channelCount = 2),
            VideoTrackOption("vlc_a_3", VideoTrackKind.AUDIO, "国语 立体声", language = "zh-CN", channelCount = 2),
            VideoTrackOption("vlc_a_4", VideoTrackKind.AUDIO, "Chinese 5.1", language = "zho", channelCount = 6)
        )
        val matched = VideoTrackPreferenceMatcher.matchBestAudioTrack(vlcTracks, prefs)
        assertEquals("vlc_a_4", matched?.id)
    }

    @Test
    fun preservesExplicitlyDisabledSubtitleStateAcrossEngineSwitchAndNextEpisode() {
        val initial = VideoTrackPreferences(preferredSubtitleLanguage = "zh", subtitlesExplicitlyDisabled = false)
        // 用户显式选择「关闭字幕」
        val disabledPrefs = VideoTrackPreferenceMatcher.updateSubtitlePreference(initial, null)
        assertTrue(disabledPrefs.subtitlesExplicitlyDisabled)

        val nextEpisodeSubtitles = listOf(
            VideoTrackOption("vlc_s_10", VideoTrackKind.SUBTITLE, "简体中文", language = "zh-Hans"),
            VideoTrackOption("vlc_s_11", VideoTrackKind.SUBTITLE, "English", language = "en")
        )
        // 切核或切到下一集后，尽管存在中文字幕，依然保持关闭返回 null
        assertNull(VideoTrackPreferenceMatcher.matchBestSubtitleTrack(nextEpisodeSubtitles, disabledPrefs))

        // 当用户再次手动选中英文字幕，恢复偏好并匹配
        val enabledPrefs = VideoTrackPreferenceMatcher.updateSubtitlePreference(disabledPrefs, nextEpisodeSubtitles[1])
        val exoNextSubtitles = listOf(
            VideoTrackOption("exo_s_0_0", VideoTrackKind.SUBTITLE, "中文", language = "chi"),
            VideoTrackOption("exo_s_1_0", VideoTrackKind.SUBTITLE, "English", language = "eng")
        )
        assertEquals("exo_s_1_0", VideoTrackPreferenceMatcher.matchBestSubtitleTrack(exoNextSubtitles, enabledPrefs)?.id)
    }
}
