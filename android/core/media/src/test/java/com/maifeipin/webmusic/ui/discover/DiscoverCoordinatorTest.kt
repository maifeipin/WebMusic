package com.maifeipin.webmusic.ui.discover

import com.maifeipin.webmusic.core.directory.DiscoverStateStore
import com.maifeipin.webmusic.core.directory.PersistedDiscoverState
import com.maifeipin.webmusic.core.network.BackfillPriorityRequest
import com.maifeipin.webmusic.core.network.CreateFileShareRequest
import com.maifeipin.webmusic.core.network.CreateFileShareResponse
import com.maifeipin.webmusic.core.network.DiscoverFileItemDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PreparePlayRequest
import com.maifeipin.webmusic.core.network.PreparePlayResponse
import com.maifeipin.webmusic.core.network.SyncDirectoryRequest
import com.maifeipin.webmusic.core.network.SyncDirectoryResponse
import com.maifeipin.webmusic.core.player.KeyValueStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DiscoverCoordinatorTest {

    private class FakeDiscoverDataSource : DiscoverRemoteDataSource {
        var onBrowse: suspend (Int?, String, String, String) -> List<DiscoverFileItemDto> = { _, _, _, _ -> emptyList() }
        val prepareCalls = mutableListOf<PreparePlayRequest>()
        val priorityCalls = mutableListOf<BackfillPriorityRequest>()
        val shareCalls = mutableListOf<CreateFileShareRequest>()
        var nextMediaId = 9001

        override suspend fun browse(
            sourceId: Int?,
            path: String,
            sortBy: String,
            sortDirection: String
        ): List<DiscoverFileItemDto> = onBrowse(sourceId, path, sortBy, sortDirection)

        override suspend fun preparePlay(request: PreparePlayRequest): PreparePlayResponse {
            synchronized(prepareCalls) { prepareCalls.add(request) }
            val id = nextMediaId++
            return PreparePlayResponse(
                media = MediaFileDto(
                    id = id,
                    filePath = request.path,
                    scanSourceId = request.sourceId,
                    parentPath = request.path.substringBeforeLast('/', ""),
                    title = request.path.substringAfterLast('/').substringBeforeLast('.'),
                    artist = null,
                    album = null,
                    genre = null,
                    year = null,
                    duration = null,
                    sizeBytes = request.sizeBytes,
                    fileHash = "nohash_discovery_$id",
                    totalSeconds = 0.0,
                    mediaType = if (request.path.endsWith(".flac")) "audio" else "video",
                    coverArt = null
                ),
                wasNewlyRegistered = true,
                isPendingMetadata = true
            )
        }

        override suspend fun syncDirectory(request: SyncDirectoryRequest): SyncDirectoryResponse =
            SyncDirectoryResponse(registeredCount = 3, alreadyIndexedCount = 1, totalMediaCount = 4, backfillQueuedCount = 3)

        override suspend fun boostBackfillPriority(request: BackfillPriorityRequest) {
            synchronized(priorityCalls) { priorityCalls.add(request) }
        }

        var nextShareResponse: CreateFileShareResponse = CreateFileShareResponse(
            shareToken = "tok_ABC+123/xyz",
            expiresAt = 1_800_000_000L,
            shortCode = "AbCd1234EfGh",
            sharePath = "/f/AbCd1234EfGh",
            streamPath = "/api/files/shared/AbCd1234EfGh/stream",
            downloadPath = "/api/files/shared/AbCd1234EfGh/download"
        )

        override suspend fun createFileShare(request: CreateFileShareRequest): CreateFileShareResponse {
            synchronized(shareCalls) { shareCalls.add(request) }
            return nextShareResponse
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 2000L, predicate: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!predicate()) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                fail("Timed out waiting for condition")
            }
            delay(10)
        }
    }

    @Test
    fun `50 unindexed episodes register ONLY clicked E01 initially and resolve E02 strictly on demand`() = runBlocking {
        val ds = FakeDiscoverDataSource()
        val episodes = (1..50).map { ep ->
            DiscoverFileItemDto(
                name = "Show.S01E%02d.mkv".format(ep),
                type = "File",
                path = "hdsky/Show/Show.S01E%02d.mkv".format(ep),
                sourceId = 24,
                sizeBytes = 2_000_000_000L,
                lastModifiedUtc = "2026-12-27T04:00:00Z",
                mediaType = "video",
                mediaId = null
            )
        }
        ds.onBrowse = { _, _, _, _ -> episodes }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DiscoverUiState()
        val coordinator = DiscoverCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.openLocation(DiscoverLocation(24, "PT-Home", "hdsky/Show"))
        waitUntil { !state.isLoading && state.items.size == 50 }

        // 点击第 1 集：严禁一次性注册 50 集，只调用 1 次 prepare-play！
        val planRes = coordinator.prepareVideoPlaybackPlan(state.items.first())
        assertTrue(planRes.isSuccess)
        val plan = planRes.getOrThrow()
        assertEquals(1, ds.prepareCalls.size)
        assertEquals(50, plan.playlist.size)
        assertEquals(9001, plan.activeSong.id)
        assertEquals(49, plan.deferredTargetsById.size)

        // 接近片尾寻找下一集：只按需解析 E02
        val nextTarget = DiscoverPlaylistPlanner.findNextDeferredTarget(plan.activeSong.id, plan.playlist, plan.deferredTargetsById)
        assertNotNull(nextTarget)
        assertEquals("Show.S01E02.mkv", nextTarget!!.displayName)
        val resolvedNext = coordinator.resolveDeferredEpisode(nextTarget)
        assertTrue(resolvedNext.isSuccess)
        assertEquals(9002, resolvedNext.getOrThrow().id)
        assertEquals(2, ds.prepareCalls.size)

        scope.cancel()
    }

    @Test
    fun `zero byte file is blocked, short play under 30s does not boost priority, and 35s play boosts backfill`() = runBlocking {
        val ds = FakeDiscoverDataSource()
        val items = listOf(
            DiscoverFileItemDto(name = "Zero.mkv", type = "File", path = "hdsky/Zero.mkv", sourceId = 24, sizeBytes = 0L, mediaType = "video", isZeroSize = true),
            DiscoverFileItemDto(name = "ShortPlay.mkv", type = "File", path = "hdsky/ShortPlay.mkv", sourceId = 24, sizeBytes = 100_000L, mediaType = "video"),
            DiscoverFileItemDto(name = "LongPlay.mkv", type = "File", path = "hdsky/LongPlay.mkv", sourceId = 24, sizeBytes = 500_000L, mediaType = "video")
        )
        ds.onBrowse = { _, _, _, _ -> items }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DiscoverUiState()
        val coordinator = DiscoverCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.openLocation(DiscoverLocation(24, "PT-Home", "hdsky"))
        waitUntil { !state.isLoading && state.items.size == 3 }

        // 0 字节文件拒绝播放
        val zeroRes = coordinator.prepareVideoPlaybackPlan(state.items[0])
        assertTrue(zeroRes.isFailure)
        assertEquals(0, ds.prepareCalls.size)

        // 短时试播 10 秒：不发高优回填提优（交由服务端定期补偿）
        val p1 = coordinator.prepareVideoPlaybackPlan(state.items[1]).getOrThrow()
        coordinator.notifyPlaybackExited(p1.activeSong.id, playedSeconds = 10.0)
        assertEquals(0, ds.priorityCalls.size)

        // 有效播放 45 秒：静默发高优提优
        val p2 = coordinator.prepareVideoPlaybackPlan(state.items[2]).getOrThrow()
        coordinator.notifyPlaybackExited(p2.activeSong.id, playedSeconds = 45.0)
        waitUntil { ds.priorityCalls.size == 1 }
        assertEquals(p2.activeSong.id, ds.priorityCalls.first().mediaFileId)

        scope.cancel()
    }

    @Test
    fun `switching discover directory cancels stale request and clears previous directory items`() = runBlocking {
        val ds = FakeDiscoverDataSource()
        val slowGate = CompletableDeferred<Unit>()
        ds.onBrowse = { _, path, _, _ ->
            if (path == "slowA") {
                slowGate.await()
                listOf(DiscoverFileItemDto(name = "FromA.mkv", type = "File", path = "slowA/FromA.mkv", sourceId = 24, sizeBytes = 1000, mediaType = "video"))
            } else {
                throw java.io.IOException("weak network on dirB")
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var state = DiscoverUiState()
        val coordinator = DiscoverCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Default,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.openLocation(DiscoverLocation(24, "PT-Home", "slowA"))
        delay(20)
        coordinator.openLocation(DiscoverLocation(24, "PT-Home", "failB"))
        waitUntil { !state.isLoading && state.error != null }

        // 放行旧请求，结果必须被版本号守卫丢弃，且绝不残留 A 的文件
        slowGate.complete(Unit)
        delay(50)
        assertEquals("failB", state.location.normalizedPath)
        assertTrue(state.items.isEmpty())

        scope.cancel()
    }

    @Test
    fun `share link builder enforces public URL, rejects LAN IP, URL-encodes parameters, and masks tokens`() = runBlocking {
        val ds = FakeDiscoverDataSource()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DiscoverUiState(location = DiscoverLocation(24, "PT-Home", "hdsky"))
        val coordinator = DiscoverCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )
        val item = DiscoverFileItemDto(name = "中文 电影.mkv", type = "File", path = "hdsky/中文 电影.mkv", sourceId = 24, sizeBytes = 1000, mediaType = "video")

        // 拒绝局域网/非公网及非 HTTPS 地址，且不发出后端请求
        val rejectedUrls = listOf(
            "",
            "http://music.maifeipin.com",
            "https://user:pass@music.maifeipin.com",
            "https://music.maifeipin.com?foo=bar",
            "https://localhost:8443",
            "https://nas.local",
            "https://10.67.89.105:5443",
            "https://192.168.1.10",
            "https://172.16.0.5",
            "https://127.0.0.1",
            "https://169.254.1.20",
            "https://100.115.42.126", // Tailscale / CGNAT 100.64.0.0/10
            "https://[::1]",
            "https://[fe80::1]",
            "https://[fd12:3456:789a::1]",
            "https://[::ffff:192.168.1.5]"
        )
        for (badUrl in rejectedUrls) {
            val res = coordinator.createPublicShareLink(item, 24, badUrl)
            assertTrue("Expected failure for $badUrl", res.isFailure)
        }
        assertEquals(0, ds.shareCalls.size)

        // 公网 IPv4（100.64.0.0/10 之外）与公网 IPv6 正常放行，不误伤
        assertTrue(DiscoverShareLinkBuilder.validatePublicBaseUrl("https://100.1.2.3/").isSuccess)
        assertTrue(DiscoverShareLinkBuilder.validatePublicBaseUrl("https://[2606:4700:4700::1111]/").isSuccess)

        // 允许公网 HTTPS 并优先生成短链播放/下载页 /f/{shortCode}
        val ok = coordinator.createPublicShareLink(item, 24, "https://music.maifeipin.com/")
        assertTrue(ok.isSuccess)
        val (url, resp) = ok.getOrThrow()
        assertEquals("https://music.maifeipin.com/f/AbCd1234EfGh", url)
        assertFalse(DiscoverShareLinkBuilder.maskTokenForLog(resp.shareToken).contains(resp.shareToken))

        // 兼容旧版服务端（未返回 shortCode / sharePath）时自动回退到旧版带编码参数的下载外链
        ds.nextShareResponse = CreateFileShareResponse(shareToken = "tok_ABC+123/xyz", expiresAt = 1_800_000_000L)
        val legacyOk = coordinator.createPublicShareLink(item, 24, "https://music.maifeipin.com/")
        assertTrue(legacyOk.isSuccess)
        val (legacyUrl, _) = legacyOk.getOrThrow()
        assertTrue(legacyUrl.startsWith("https://music.maifeipin.com/api/files/download?sourceId=24&path="))
        assertTrue(legacyUrl.contains("%E4%B8%AD%E6%96%87%20"))
        assertTrue(legacyUrl.contains("shareToken=tok_ABC%2B123%2Fxyz"))

        scope.cancel()
    }

    @Test
    fun `DiscoverStateStore isolates saved path, sort mode, and pinned dirs across servers and users`() {
        val kv = object : KeyValueStore {
            private val map = HashMap<String, String>()
            override fun getString(key: String): String? = map[key]
            override fun putString(key: String, value: String) { map[key] = value }
            override fun remove(key: String) { map.remove(key) }
        }
        val store = DiscoverStateStore(kv)
        store.saveState("https://a.example.com", "alice", DiscoverStateStore.SCOPE_TV_DISCOVER, PersistedDiscoverState(24, "PT-Home", "hdsky", DiscoverSortMode.NAME_ASC))
        store.saveState("https://a.example.com", "bob", DiscoverStateStore.SCOPE_TV_DISCOVER, PersistedDiscoverState(22, "DSM", "Download", DiscoverSortMode.MODIFIED_DESC))

        val alice = store.loadState("https://a.example.com", "alice", DiscoverStateStore.SCOPE_TV_DISCOVER)
        val bob = store.loadState("https://a.example.com", "bob", DiscoverStateStore.SCOPE_TV_DISCOVER)
        assertEquals("hdsky", alice.lastPath)
        assertEquals(DiscoverSortMode.NAME_ASC, alice.sortMode)
        assertEquals("Download", bob.lastPath)
        assertEquals(DiscoverSortMode.MODIFIED_DESC, bob.sortMode)
    }

    @Test
    fun `prepareAudioPlaybackSeed removes 240 hard truncation and returns full indexed audio range`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ds = FakeDiscoverDataSource()
        val items = (1..320).map { i ->
            DiscoverFileItemDto(
                name = "Track_%03d.flac".format(i),
                type = "File",
                path = "big/Track_%03d.flac".format(i),
                sourceId = 24,
                sizeBytes = 5_000_000L + i,
                mediaType = "audio",
                mediaId = 1000 + i
            )
        }
        var state = DiscoverUiState(
            location = DiscoverLocation(24, "PT-Home", "big"),
            items = items
        )
        val coordinator = DiscoverCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        val res = coordinator.prepareAudioPlaybackSeed(items.first())
        assertTrue(res.isSuccess)
        val (queue, startIdx) = res.getOrThrow()
        assertEquals(320, queue.size)
        assertEquals(0, startIdx)
        scope.cancel()
    }

    @Test
    fun `onlyUnindexed filter keeps folders and new playable media while sort mode cycles through episode natural`() {
        val items = listOf(
            DiscoverFileItemDto(name = "sub", type = "Directory", path = "a/sub", sourceId = 24, mediaType = "folder"),
            DiscoverFileItemDto(name = "ep1.mkv", type = "File", path = "a/ep1.mkv", sourceId = 24, sizeBytes = 100, mediaType = "video", mediaId = 10),
            DiscoverFileItemDto(name = "ep2.mkv", type = "File", path = "a/ep2.mkv", sourceId = 24, sizeBytes = 100, mediaType = "video", mediaId = null)
        )
        val st = DiscoverUiState(
            location = DiscoverLocation(24, "PT-Home", "a"),
            onlyUnindexed = true,
            items = items
        )
        assertEquals(listOf("sub", "ep2.mkv"), st.visibleItems.map { it.name })
        assertEquals(DiscoverSortMode.EPISODE_NATURAL, DiscoverSortMode.MODIFIED_DESC.next())
        assertEquals("episode", DiscoverSortMode.EPISODE_NATURAL.apiSortBy)
    }
}
