package com.maifeipin.webmusic.ui.video.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ExoPlayer 控制器层不可变事件来源身份校验回归测试：
 * 验证 `Player.STATE_ENDED` 回调必须核对真正触发完播的 MediaItem 不可变 [ExoPlaybackSessionTag]，
 * 拒绝切集/切核后迟到的旧 MediaItem 或 LibVLC 待机占位 MediaItem 触发完播。
 */
class ExoSessionIdentityGuardTest {

    @Test
    fun acceptsExactImmutableSourceTagMatch() {
        val tag = ExoPlaybackSessionTag(sessionId = 7L, mediaId = 205, launchNonce = 3)
        val verified = ExoSessionIdentityGuard.verifyEndedSource(
            sourceTag = tag,
            expectedSessionId = 7L,
            expectedMediaId = 205,
            expectedLaunchNonce = 3
        )
        assertEquals(tag, verified)
    }

    @Test
    fun rejectsStaleEpisodeStaleEngineAndPlaceholderTags() {
        // 1. 切集后旧 MediaItem（session=7, media=205）迟到 STATE_ENDED，而控制器已切到 session=8, media=206
        val staleEpisodeTag = ExoPlaybackSessionTag(sessionId = 7L, mediaId = 205, launchNonce = 3)
        assertNull(
            ExoSessionIdentityGuard.verifyEndedSource(
                sourceTag = staleEpisodeTag,
                expectedSessionId = 8L,
                expectedMediaId = 206,
                expectedLaunchNonce = 4
            )
        )

        // 2. 同集手动切核/重试（launchNonce 升为 5），旧 MediaItem（nonce=4）迟到事件必须拒绝
        val staleNonceTag = ExoPlaybackSessionTag(sessionId = 8L, mediaId = 206, launchNonce = 4)
        assertNull(
            ExoSessionIdentityGuard.verifyEndedSource(
                sourceTag = staleNonceTag,
                expectedSessionId = 8L,
                expectedMediaId = 206,
                expectedLaunchNonce = 5
            )
        )

        // 3. LibVLC 待机占位 MediaItem（tag == null）或非合法 tag 必须拒绝
        assertNull(
            ExoSessionIdentityGuard.verifyEndedSource(
                sourceTag = null,
                expectedSessionId = 8L,
                expectedMediaId = 206,
                expectedLaunchNonce = 5
            )
        )
        assertNull(
            ExoSessionIdentityGuard.verifyEndedSource(
                sourceTag = ExoPlaybackSessionTag(sessionId = 0L, mediaId = 206, launchNonce = 5),
                expectedSessionId = 0L,
                expectedMediaId = 206,
                expectedLaunchNonce = 5
            )
        )
    }
}
