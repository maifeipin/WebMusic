export const IDS_BATCH_SIZE = 500;

export function chunkIds(ids: readonly number[], batchSize: number = IDS_BATCH_SIZE): number[][] {
    if (!ids.length) return [];
    const safeBatch = Math.max(1, Math.floor(batchSize));
    const chunks: number[][] = [];
    for (let i = 0; i < ids.length; i += safeBatch) {
        chunks.push(ids.slice(i, i + safeBatch));
    }
    return chunks;
}

/**
 * Fetches full song DTOs for an arbitrary-length ordered ID list by batching requests
 * (default 500 IDs per request) and reassembling in the exact original input order.
 */
export async function fetchSongsByIdsBatched<T extends { id: number }>(
    ids: readonly number[],
    fetchBatch: (batchIds: number[]) => Promise<T[]>,
    batchSize: number = IDS_BATCH_SIZE
): Promise<T[]> {
    if (!ids.length) return [];

    // Deduplicate only for network transport while preserving original input order & duplicates on reassembly.
    const uniqueIds: number[] = [];
    const seen = new Set<number>();
    for (const id of ids) {
        if (!seen.has(id)) {
            seen.add(id);
            uniqueIds.push(id);
        }
    }

    const byId = new Map<number, T>();
    const batches = chunkIds(uniqueIds, batchSize);
    for (const batch of batches) {
        const items = await fetchBatch(batch);
        for (const item of items) {
            if (item && typeof item.id === 'number') {
                byId.set(item.id, item);
            }
        }
    }

    const ordered: T[] = [];
    for (const id of ids) {
        const found = byId.get(id);
        if (found) ordered.push(found);
    }
    return ordered;
}

/**
 * Computes the directory path for navigating to a song's parent folder,
 * preferring the backend-normalized parentPath and falling back to filePath dirname.
 */
export function resolveSongDirectoryTarget(song: {
    scanSourceId?: number | null;
    parentPath?: string | null;
    filePath?: string | null;
}): { sourceId?: number; path: string } | null {
    const rawParent = (song.parentPath || '').trim().replace(/\\/g, '/').replace(/^\/+|\/+$/g, '');
    let path = rawParent;
    if (!path && song.filePath) {
        const norm = song.filePath.trim().replace(/\\/g, '/');
        const slash = norm.lastIndexOf('/');
        path = slash > 0 ? norm.slice(0, slash).replace(/^\/+|\/+$/g, '') : '';
    }
    if (!path && song.scanSourceId == null) return null;
    return {
        sourceId: song.scanSourceId ?? undefined,
        path
    };
}
