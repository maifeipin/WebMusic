export interface WebQueueSong {
    id: number;
    mediaType?: string;
}

export interface WebQueueWindowOptions {
    initialWindowSize?: number;
    chunkSize?: number;
    leadingPadding?: number;
    prefetchThreshold?: number;
    maxWindowSize?: number;
    maxMetadataCacheSize?: number;
}

export interface WebQueueSnapshot<TSong extends WebQueueSong> {
    activeSongs: TSong[];
    localIndex: number;
    windowStart: number;
    windowEnd: number;
    totalCount: number;
    globalIndex: number;
    currentSong: TSong | null;
    hasMoreHead: boolean;
    hasMoreTail: boolean;
}

export type WebSongsFetcher<TSong extends WebQueueSong> = (ids: number[]) => Promise<TSong[]>;

/**
 * Pure TypeScript bounded sliding-window queue coordinator for Web playback.
 * Retains the complete ordered ID index (5,001 / 131,076+ tracks without truncation),
 * hydrates only the active window on demand, and evicts far opposite-end DTOs so DOM & RAM stay bounded.
 */
export class WebQueueWindow<TSong extends WebQueueSong> {
    readonly initialWindowSize: number;
    readonly chunkSize: number;
    readonly leadingPadding: number;
    readonly prefetchThreshold: number;
    readonly maxWindowSize: number;
    readonly maxMetadataCacheSize: number;

    private sessionVersion = 0;
    private allIds: number[] = [];
    private windowStart = 0;
    private windowEnd = 0;
    private activeSongs: TSong[] = [];
    private localIndex = -1;
    private inFlightDirection: 'HEAD' | 'TAIL' | null = null;
    private inFlightPromise: Promise<boolean> | null = null;
    private metadataCache = new Map<number, TSong>();

    constructor(options: WebQueueWindowOptions = {}) {
        this.initialWindowSize = options.initialWindowSize ?? 200;
        this.chunkSize = options.chunkSize ?? 100;
        this.leadingPadding = options.leadingPadding ?? 30;
        this.prefetchThreshold = options.prefetchThreshold ?? 25;
        this.maxWindowSize = options.maxWindowSize ?? 500;
        this.maxMetadataCacheSize = options.maxMetadataCacheSize ?? Math.max(1200, this.maxWindowSize * 2);
    }

    get totalCount(): number {
        return this.allIds.length;
    }

    get hasMoreHead(): boolean {
        return this.windowStart > 0;
    }

    get hasMoreTail(): boolean {
        return this.windowEnd < this.allIds.length;
    }

    get globalIndex(): number {
        if (this.localIndex < 0 || this.localIndex >= this.activeSongs.length) return -1;
        return this.windowStart + this.localIndex;
    }

    getAllIds(): number[] {
        return this.allIds.slice();
    }

    snapshot(): WebQueueSnapshot<TSong> {
        const currentSong =
            this.localIndex >= 0 && this.localIndex < this.activeSongs.length
                ? this.activeSongs[this.localIndex]
                : null;
        return {
            activeSongs: this.activeSongs.slice(),
            localIndex: this.localIndex,
            windowStart: this.windowStart,
            windowEnd: this.windowEnd,
            totalCount: this.allIds.length,
            globalIndex: this.globalIndex,
            currentSong,
            hasMoreHead: this.hasMoreHead,
            hasMoreTail: this.hasMoreTail,
        };
    }

    reset(): number {
        this.sessionVersion++;
        this.allIds = [];
        this.windowStart = 0;
        this.windowEnd = 0;
        this.activeSongs = [];
        this.localIndex = -1;
        this.inFlightDirection = null;
        this.inFlightPromise = null;
        this.metadataCache.clear();
        return this.sessionVersion;
    }

    startWithSongs(songs: TSong[], startIndex = 0): WebQueueSnapshot<TSong> {
        this.reset();
        const playable = songs.filter(s => (s.mediaType || 'audio') !== 'video');
        if (!playable.length) return this.snapshot();

        this.allIds = playable.map(s => s.id);
        for (const song of playable) {
            this.putCache(song);
        }
        const safeStart = Math.max(0, Math.min(startIndex, playable.length - 1));
        if (playable.length <= this.maxWindowSize) {
            this.windowStart = 0;
            this.windowEnd = playable.length;
            this.activeSongs = playable.slice();
            this.localIndex = safeStart;
        } else {
            const start = Math.max(0, safeStart - this.leadingPadding);
            const end = Math.min(playable.length, start + Math.min(this.initialWindowSize, this.maxWindowSize));
            this.windowStart = start;
            this.windowEnd = end;
            this.activeSongs = playable.slice(start, end);
            this.localIndex = safeStart - start;
        }
        return this.snapshot();
    }

    async startWithIds(
        orderedIds: readonly number[],
        startSongId: number | undefined,
        fetchSongsByIds: WebSongsFetcher<TSong>,
        seedSongs: readonly TSong[] = []
    ): Promise<WebQueueSnapshot<TSong> | null> {
        const uniqueIds: number[] = [];
        const seen = new Set<number>();
        for (const id of orderedIds) {
            if (typeof id === 'number' && !seen.has(id)) {
                seen.add(id);
                uniqueIds.push(id);
            }
        }
        if (!uniqueIds.length) {
            this.reset();
            return null;
        }

        const version = this.reset();
        this.allIds = uniqueIds;
        for (const song of seedSongs) {
            this.putCache(song);
        }

        const foundIdx = startSongId != null ? uniqueIds.indexOf(startSongId) : -1;
        const startGlobalIndex = foundIdx >= 0 ? foundIdx : 0;

        const boundedInitial = Math.min(this.initialWindowSize, this.maxWindowSize);
        const start = Math.max(0, startGlobalIndex - this.leadingPadding);
        const end = Math.min(uniqueIds.length, start + boundedInitial);
        const initialIds = uniqueIds.slice(start, end);

        const missingIds = this.getMissingIds(initialIds);
        if (missingIds.length > 0) {
            const fetched = await fetchSongsByIds(missingIds);
            if (version !== this.sessionVersion) return null;
            for (const s of fetched) {
                if (s && typeof s.id === 'number') this.putCache(s);
            }
        }

        const resolvedSongs = this.resolvePlayableInOrder(initialIds);
        if (!resolvedSongs.length) {
            if (version === this.sessionVersion) this.reset();
            return null;
        }

        const validSet = new Set(resolvedSongs.map(s => s.id));
        const removedInvalid = this.removeInvalidIdsInRange(start, end, validSet);
        this.windowStart = start;
        this.windowEnd = Math.min(this.allIds.length, end - removedInvalid);
        this.activeSongs = resolvedSongs;

        const targetLocal =
            startSongId != null ? resolvedSongs.findIndex(s => s.id === startSongId) : -1;
        this.localIndex =
            targetLocal >= 0
                ? targetLocal
                : Math.max(0, Math.min(startGlobalIndex - start, resolvedSongs.length - 1));

        return this.snapshot();
    }

    jumpToLocalIndex(index: number): WebQueueSnapshot<TSong> | null {
        if (index < 0 || index >= this.activeSongs.length) return null;
        this.localIndex = index;
        return this.snapshot();
    }

    /**
     * Advances to the next song in the complete ordered ID sequence,
     * awaiting any in-flight preload or expanding on demand at the hydrated tail edge.
     */
    async stepNext(fetchSongsByIds: WebSongsFetcher<TSong>): Promise<WebQueueSnapshot<TSong> | null> {
        if (!this.activeSongs.length) return null;
        if (this.localIndex < this.activeSongs.length - 1) {
            this.localIndex++;
            return this.snapshot();
        }
        if (!this.hasMoreTail) return null;

        await this.expandDirection('TAIL', fetchSongsByIds);
        if (this.localIndex >= this.activeSongs.length - 1) return null;
        this.localIndex++;
        return this.snapshot();
    }

    /**
     * Steps to the previous song in the complete ordered ID sequence,
     * awaiting any in-flight preload or expanding on demand at the hydrated head edge.
     */
    async stepPrev(fetchSongsByIds: WebSongsFetcher<TSong>): Promise<WebQueueSnapshot<TSong> | null> {
        if (!this.activeSongs.length) return null;
        if (this.localIndex > 0) {
            this.localIndex--;
            return this.snapshot();
        }
        if (!this.hasMoreHead) return null;

        await this.expandDirection('HEAD', fetchSongsByIds);
        if (this.localIndex <= 0) return null;
        this.localIndex--;
        return this.snapshot();
    }

    /**
     * Proactively hydrates the upcoming TAIL or HEAD chunk when localIndex approaches a boundary,
     * evicting far opposite-end tracks to keep activeSongs.length <= maxWindowSize.
     */
    async ensureWindowAroundCurrent(
        fetchSongsByIds: WebSongsFetcher<TSong>
    ): Promise<WebQueueSnapshot<TSong> | null> {
        if (!this.activeSongs.length || this.inFlightPromise !== null) return null;

        const distToTail = this.activeSongs.length - 1 - this.localIndex;
        if (this.hasMoreTail && distToTail <= this.prefetchThreshold) {
            const ok = await this.expandDirection('TAIL', fetchSongsByIds);
            return ok ? this.snapshot() : null;
        }
        if (this.hasMoreHead && this.localIndex <= this.prefetchThreshold) {
            const ok = await this.expandDirection('HEAD', fetchSongsByIds);
            return ok ? this.snapshot() : null;
        }
        return null;
    }

    addSongToTail(song: TSong): WebQueueSnapshot<TSong> {
        if ((song.mediaType || 'audio') === 'video') return this.snapshot();
        this.putCache(song);
        const atTail = !this.hasMoreTail;
        this.allIds.push(song.id);
        if (atTail) {
            this.activeSongs.push(song);
            this.windowEnd = this.allIds.length;
            if (this.activeSongs.length > this.maxWindowSize) {
                const overflow = this.activeSongs.length - this.maxWindowSize;
                const safeHead = Math.max(0, this.localIndex);
                const evict = Math.min(overflow, safeHead);
                if (evict > 0) {
                    this.activeSongs.splice(0, evict);
                    this.windowStart += evict;
                    this.localIndex -= evict;
                }
            }
        }
        return this.snapshot();
    }

    updateSong(updated: TSong): WebQueueSnapshot<TSong> {
        this.putCache(updated);
        this.activeSongs = this.activeSongs.map(s => (s.id === updated.id ? updated : s));
        return this.snapshot();
    }

    private async expandDirection(
        direction: 'HEAD' | 'TAIL',
        fetchSongsByIds: WebSongsFetcher<TSong>
    ): Promise<boolean> {
        const version = this.sessionVersion;
        if (this.inFlightPromise !== null) {
            if (this.inFlightDirection === direction) {
                return await this.inFlightPromise;
            }
            // Wait for opposite-direction preload to settle before checking whether this direction still needs expansion.
            await this.inFlightPromise.catch(() => false);
            if (version !== this.sessionVersion) return false;
        }

        let rangeStart: number;
        let rangeEnd: number;
        if (direction === 'TAIL') {
            if (!this.hasMoreTail) return false;
            rangeStart = this.windowEnd;
            rangeEnd = Math.min(this.allIds.length, this.windowEnd + this.chunkSize);
        } else {
            if (!this.hasMoreHead) return false;
            rangeStart = Math.max(0, this.windowStart - this.chunkSize);
            rangeEnd = this.windowStart;
        }

        const chunkIds = this.allIds.slice(rangeStart, rangeEnd);
        if (!chunkIds.length) return false;

        const task = (async (): Promise<boolean> => {
            try {
                // Snapshot already-cached hits before writing newly fetched items so a full LRU cache never self-evicts this chunk.
                const localById = new Map<number, TSong>();
                const missing: number[] = [];
                for (const id of chunkIds) {
                    const cached = this.metadataCache.get(id);
                    if (cached) {
                        localById.set(id, cached);
                    } else {
                        missing.push(id);
                    }
                }
                if (missing.length > 0) {
                    const fetched = await fetchSongsByIds(missing);
                    if (version !== this.sessionVersion) return false;
                    for (const s of fetched) {
                        if (s && typeof s.id === 'number') {
                            localById.set(s.id, s);
                            this.putCache(s);
                        }
                    }
                }

                if (version !== this.sessionVersion) return false;
                const resolved: TSong[] = [];
                for (const id of chunkIds) {
                    const s = localById.get(id);
                    if (s && (s.mediaType || 'audio') !== 'video') {
                        resolved.push(s);
                    }
                }
                const validSet = new Set(resolved.map(s => s.id));
                const removedInvalid = this.removeInvalidIdsInRange(rangeStart, rangeEnd, validSet);

                if (direction === 'TAIL') {
                    this.activeSongs.push(...resolved);
                    this.windowEnd = Math.min(this.allIds.length, rangeEnd - removedInvalid);

                    const overflow = Math.max(0, this.activeSongs.length - this.maxWindowSize);
                    const safeHead = Math.max(0, this.localIndex - this.leadingPadding);
                    const evict = Math.min(overflow, safeHead);
                    if (evict > 0) {
                        this.activeSongs.splice(0, evict);
                        this.windowStart += evict;
                        this.localIndex -= evict;
                    }
                } else {
                    this.activeSongs.unshift(...resolved);
                    this.localIndex += resolved.length;
                    this.windowStart = rangeStart;
                    this.windowEnd = Math.max(this.windowStart, this.windowEnd - removedInvalid);

                    const overflow = Math.max(0, this.activeSongs.length - this.maxWindowSize);
                    const safeTail = Math.max(
                        0,
                        this.activeSongs.length - 1 - this.localIndex - this.prefetchThreshold
                    );
                    const evict = Math.min(overflow, safeTail);
                    if (evict > 0) {
                        this.activeSongs.splice(this.activeSongs.length - evict, evict);
                        this.windowEnd -= evict;
                    }
                }

                if (version === this.sessionVersion) {
                    this.inFlightDirection = null;
                    this.inFlightPromise = null;
                }
                // If every ID in this chunk was deleted/non-audio, keep moving along the same direction automatically.
                if (resolved.length === 0 && (direction === 'TAIL' ? this.hasMoreTail : this.hasMoreHead)) {
                    return await this.expandDirection(direction, fetchSongsByIds);
                }
                return true;
            } catch (err) {
                if (version === this.sessionVersion) {
                    this.inFlightDirection = null;
                    this.inFlightPromise = null;
                }
                throw err;
            }
        })();

        this.inFlightDirection = direction;
        this.inFlightPromise = task;
        return await task;
    }

    private putCache(song: TSong) {
        if (this.metadataCache.has(song.id)) {
            this.metadataCache.delete(song.id);
        }
        this.metadataCache.set(song.id, song);
        if (this.metadataCache.size > this.maxMetadataCacheSize) {
            const oldestKey = this.metadataCache.keys().next().value;
            if (oldestKey !== undefined) {
                this.metadataCache.delete(oldestKey);
            }
        }
    }

    private getMissingIds(ids: readonly number[]): number[] {
        return ids.filter(id => !this.metadataCache.has(id));
    }

    private resolvePlayableInOrder(ids: readonly number[]): TSong[] {
        const out: TSong[] = [];
        for (const id of ids) {
            const s = this.metadataCache.get(id);
            if (s && (s.mediaType || 'audio') !== 'video') {
                out.push(s);
            }
        }
        return out;
    }

    private removeInvalidIdsInRange(rangeStart: number, rangeEnd: number, validSet: Set<number>): number {
        const safeStart = Math.max(0, Math.min(rangeStart, this.allIds.length));
        const safeEnd = Math.max(safeStart, Math.min(rangeEnd, this.allIds.length));
        let removed = 0;
        for (let i = safeEnd - 1; i >= safeStart; i--) {
            if (!validSet.has(this.allIds[i])) {
                this.allIds.splice(i, 1);
                removed++;
            }
        }
        return removed;
    }
}
