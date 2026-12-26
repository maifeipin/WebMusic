import test from 'node:test';
import assert from 'node:assert/strict';
import { chunkIds, fetchSongsByIdsBatched, resolveSongDirectoryTarget, IDS_BATCH_SIZE } from './batchIds.ts';

test('chunkIds splits 1,200 IDs into 500 + 500 + 200 batches', () => {
    const ids = Array.from({ length: 1200 }, (_, i) => i + 1);
    const chunks = chunkIds(ids);
    assert.equal(chunks.length, 3);
    assert.deepEqual(chunks.map(c => c.length), [IDS_BATCH_SIZE, IDS_BATCH_SIZE, 200]);
    assert.equal(chunks[0][0], 1);
    assert.equal(chunks[2][199], 1200);
});

test('fetchSongsByIdsBatched restores 1,000-song queue and finds song #800 in exact order', async () => {
    const requestedIds = Array.from({ length: 1000 }, (_, i) => 1000 - i); // [1000, 999, ..., 1]
    const seenBatchSizes = [];

    const songs = await fetchSongsByIdsBatched(requestedIds, async (batch) => {
        seenBatchSizes.push(batch.length);
        // Simulate backend returning rows in arbitrary order (e.g. ascending)
        return [...batch].sort((a, b) => a - b).map(id => ({ id, title: `Track ${id}` }));
    });

    assert.deepEqual(seenBatchSizes, [500, 500]);
    assert.equal(songs.length, 1000);
    assert.equal(songs[0].id, 1000);
    // Song #800 (0-based index 799) must match exact requested ID (201)
    const targetId = requestedIds[799];
    assert.equal(songs[799].id, targetId);
    assert.equal(songs.findIndex(s => s.id === targetId), 799);
    assert.equal(songs[999].id, 1);
});

test('fetchSongsByIdsBatched deduplicates network transport while preserving input order and duplicates', async () => {
    const requestedIds = [5, 2, 5, 8, 2];
    const fetchedBatches = [];
    const songs = await fetchSongsByIdsBatched(requestedIds, async (batch) => {
        fetchedBatches.push(batch);
        return batch.map(id => ({ id, title: `T${id}` }));
    }, 2);

    assert.deepEqual(fetchedBatches, [[5, 2], [8]]);
    assert.deepEqual(songs.map(s => s.id), [5, 2, 5, 8, 2]);
});

test('resolveSongDirectoryTarget prefers scanSourceId + parentPath and falls back to filePath', () => {
    assert.deepEqual(
        resolveSongDirectoryTarget({ scanSourceId: 22, parentPath: '/Lossless\\Jay/', filePath: 'wrong/path.flac' }),
        { sourceId: 22, path: 'Lossless/Jay' }
    );
    assert.deepEqual(
        resolveSongDirectoryTarget({ scanSourceId: 10, parentPath: '', filePath: 'media/music/Pop/song.mp3' }),
        { sourceId: 10, path: 'media/music/Pop' }
    );
    assert.equal(resolveSongDirectoryTarget({ filePath: 'single.mp3' }), null);
});
