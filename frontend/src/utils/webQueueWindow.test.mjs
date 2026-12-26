import test from 'node:test';
import assert from 'node:assert/strict';
import { WebQueueWindow } from './webQueueWindow.ts';

function makeSong(id) {
    return { id, title: `Track ${id}`, artist: 'Artist', album: 'Album', duration: 200, mediaType: 'audio' };
}

test('WebQueueWindow supports 5,001+ tracks without truncation and walks all tracks with bounded window <= 500', async () => {
    const allIds = Array.from({ length: 5001 }, (_, i) => i + 1);
    const fetchedBatches = [];
    const fetcher = async (ids) => {
        fetchedBatches.push(ids.length);
        return ids.map(makeSong);
    };

    const win = new WebQueueWindow({
        initialWindowSize: 200,
        chunkSize: 100,
        leadingPadding: 30,
        prefetchThreshold: 25,
        maxWindowSize: 500,
    });

    const initial = await win.startWithIds(allIds, undefined, fetcher);
    assert.ok(initial);
    assert.equal(initial.totalCount, 5001);
    assert.equal(initial.activeSongs.length, 200);
    assert.equal(initial.currentSong?.id, 1);
    assert.deepEqual(fetchedBatches, [200]);

    // Walk all 5,001 tracks end-to-end verifying no skips and strict activeSongs.length <= 500
    const playedIds = [initial.currentSong.id];
    let maxActive = initial.activeSongs.length;

    while (true) {
        const nextSnap = await win.stepNext(fetcher);
        if (!nextSnap) break;
        playedIds.push(nextSnap.currentSong.id);
        await win.ensureWindowAroundCurrent(fetcher);
        const afterSnap = win.snapshot();
        maxActive = Math.max(maxActive, afterSnap.activeSongs.length);
        assert.ok(afterSnap.activeSongs.length <= 500, `window exceeded 500: ${afterSnap.activeSongs.length}`);
        assert.equal(afterSnap.windowEnd - afterSnap.windowStart, afterSnap.activeSongs.length);
    }

    assert.equal(playedIds.length, 5001);
    assert.equal(playedIds[0], 1);
    assert.equal(playedIds[2000], 2001);
    assert.equal(playedIds[5000], 5001);
    assert.equal(maxActive, 500);
});

test('WebQueueWindow handles 131,076-track folder from middle (#65,000) expanding both backward and forward', async () => {
    const allIds = Array.from({ length: 131076 }, (_, i) => i + 1);
    const fetcher = async (ids) => ids.map(makeSong);

    const win = new WebQueueWindow({
        initialWindowSize: 200,
        chunkSize: 100,
        leadingPadding: 30,
        prefetchThreshold: 25,
        maxWindowSize: 500,
    });

    const init = await win.startWithIds(allIds, 65000, fetcher);
    assert.ok(init);
    assert.equal(init.totalCount, 131076);
    assert.equal(init.currentSong?.id, 65000);
    assert.equal(init.globalIndex, 64999);
    assert.equal(init.hasMoreHead, true);
    assert.equal(init.hasMoreTail, true);

    // Walk backward 150 tracks (crosses initial leadingPadding=30 and triggers HEAD expansion)
    let cur = init;
    for (let i = 0; i < 150; i++) {
        cur = await win.stepPrev(fetcher);
        assert.ok(cur);
        await win.ensureWindowAroundCurrent(fetcher);
    }
    assert.equal(cur.currentSong?.id, 64850);
    assert.ok(win.snapshot().activeSongs.length <= 500);

    // Walk forward 450 tracks (crosses initial tail and triggers TAIL expansion + HEAD eviction)
    for (let i = 0; i < 450; i++) {
        cur = await win.stepNext(fetcher);
        assert.ok(cur);
        await win.ensureWindowAroundCurrent(fetcher);
    }
    assert.equal(cur.currentSong?.id, 65300);
    assert.ok(win.snapshot().activeSongs.length <= 500);
});

test('WebQueueWindow restores 5,500-ID saved queue at song #4,800 with single bounded initial fetch', async () => {
    const savedIds = Array.from({ length: 5500 }, (_, i) => 10000 + i);
    const fetchCalls = [];
    const fetcher = async (ids) => {
        fetchCalls.push(ids.length);
        return ids.map(makeSong);
    };

    const win = new WebQueueWindow();
    const targetSongId = savedIds[4799]; // song #4,800
    const snap = await win.startWithIds(savedIds, targetSongId, fetcher);

    assert.ok(snap);
    assert.equal(snap.totalCount, 5500);
    assert.equal(snap.currentSong?.id, targetSongId);
    assert.equal(snap.globalIndex, 4799);
    // Only fetched the 200-song initial window, NOT all 5,500 songs
    assert.deepEqual(fetchCalls, [200]);
});

test('WebQueueWindow does not skip tracks when boundary fetch fails and recovers on retry', async () => {
    const allIds = Array.from({ length: 320 }, (_, i) => i + 1);
    let failNext = false;
    const fetcher = async (ids) => {
        if (failNext) throw new Error('network down');
        return ids.map(makeSong);
    };

    const win = new WebQueueWindow({
        initialWindowSize: 100,
        chunkSize: 50,
        leadingPadding: 15,
        prefetchThreshold: 15,
        maxWindowSize: 200,
    });

    await win.startWithIds(allIds, 1, fetcher);
    // Advance to song #84 (not yet at prefetch threshold 85)
    for (let i = 0; i < 83; i++) {
        await win.stepNext(fetcher);
    }
    assert.equal(win.snapshot().currentSong?.id, 84);

    // Simulate network drop across threshold
    failNext = true;
    await win.stepNext(fetcher); // #85
    await assert.rejects(() => win.ensureWindowAroundCurrent(fetcher), /network down/);
    assert.equal(win.snapshot().windowEnd, 100);

    // Recover network and retry -> expands [100, 150) cleanly without skipping #101
    failNext = false;
    await win.ensureWindowAroundCurrent(fetcher);
    assert.equal(win.snapshot().windowEnd, 150);

    for (let i = 0; i < 16; i++) {
        await win.stepNext(fetcher);
    }
    assert.equal(win.snapshot().currentSong?.id, 101);
});

test('stepNext and stepPrev during in-flight background preload await the shared promise and never drop track switches', async () => {
    const allIds = Array.from({ length: 300 }, (_, i) => i + 1);
    let resolveTailGate;
    let resolveHeadGate;
    let tailFetchCount = 0;
    let headFetchCount = 0;

    const fetcher = async (ids) => {
        // Initial window [50..150) when starting at #80
        if (ids[0] === 151) {
            tailFetchCount++;
            await new Promise(resolve => { resolveTailGate = resolve; });
        } else if (ids[0] === 1) {
            headFetchCount++;
            await new Promise(resolve => { resolveHeadGate = resolve; });
        }
        return ids.map(makeSong);
    };

    const win = new WebQueueWindow({
        initialWindowSize: 100,
        chunkSize: 50,
        leadingPadding: 30,
        prefetchThreshold: 15,
        maxWindowSize: 250,
    });

    // Start at #81 -> initial window [50, 150) (IDs 51..150)
    await win.startWithIds(allIds, 81, fetcher);
    assert.equal(win.snapshot().windowStart, 50);
    assert.equal(win.snapshot().windowEnd, 150);

    // Step to #136 (within tail prefetchThreshold=15) and start background preload (suspends on tailGate)
    while (win.snapshot().currentSong.id < 136) {
        await win.stepNext(fetcher);
    }
    const bgTailPreload = win.ensureWindowAroundCurrent(fetcher);

    // Rapidly reach tail edge #150 while background preload is STILL in-flight
    while (win.snapshot().currentSong.id < 150) {
        await win.stepNext(fetcher);
    }
    assert.equal(win.snapshot().currentSong.id, 150);

    // Call stepNext() right at boundary #150 while preload is still in-flight: must await shared promise (NOT return null or duplicate fetch!)
    const pendingNext = win.stepNext(fetcher);
    resolveTailGate();
    const [nextSnap] = await Promise.all([pendingNext, bgTailPreload]);

    assert.ok(nextSnap, 'stepNext must not be swallowed during in-flight preload');
    assert.equal(nextSnap.currentSong?.id, 151);
    assert.equal(tailFetchCount, 1);

    // Now test symmetric HEAD preload: walk back to #65 (within head prefetchThreshold=15), start HEAD preload, reach #51, press Prev
    while (win.snapshot().currentSong.id > 65) {
        await win.stepPrev(fetcher);
    }
    const bgHeadPreload = win.ensureWindowAroundCurrent(fetcher);
    while (win.snapshot().currentSong.id > 51) {
        await win.stepPrev(fetcher);
    }
    assert.equal(win.snapshot().currentSong.id, 51);

    const pendingPrev = win.stepPrev(fetcher);
    resolveHeadGate();
    const [prevSnap] = await Promise.all([pendingPrev, bgHeadPreload]);

    assert.ok(prevSnap, 'stepPrev must not be swallowed during in-flight preload');
    assert.equal(prevSnap.currentSong?.id, 50);
    assert.equal(headFetchCount, 1);
});

