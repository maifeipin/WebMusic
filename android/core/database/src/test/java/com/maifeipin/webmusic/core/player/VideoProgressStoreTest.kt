package com.maifeipin.webmusic.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoProgressStoreTest {

    @Test
    fun `video progress thresholds skip short MVs and clear near completion`() {
        // 4 分钟音乐 MV：时长足够，但片头 10 秒与片尾 15 秒不存
        assertFalse(VideoProgressStore.shouldPersistProgress(10_000L, 240_000L))
        assertTrue(VideoProgressStore.shouldPersistProgress(65_000L, 240_000L))
        assertFalse(VideoProgressStore.shouldPersistProgress(225_000L, 240_000L))
        // 2 分钟短 MV：不记录断点续播
        assertFalse(VideoProgressStore.shouldPersistProgress(60_000L, 120_000L))
        assertEquals("01:05", VideoProgressStore.formatPosition(65_000L))
        assertEquals("1:02:03", VideoProgressStore.formatPosition(3_723_000L))
        assertEquals(listOf("影视", "精选", "科幻"), VideoProgressStore.parseTags("影视，精选, 科幻, Unknown, 精选"))
        assertEquals("影视, 精选", VideoProgressStore.joinTags(listOf("影视", " 精选 ", "影视")))
    }
}
