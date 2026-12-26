import { createContext, useContext, useState, useEffect, useRef, useCallback, type ReactNode } from 'react';
import * as api from '../services/api';
import { useAuth } from './AuthContext';
import { WebQueueWindow, type WebQueueSnapshot } from '../utils/webQueueWindow';

// Song Interface
export interface Song {
    id: number;
    scanSourceId?: number;
    parentPath?: string;
    title: string;
    artist: string;
    album: string;
    genre?: string;
    duration: number;
    filePath?: string;
    coverArt?: string; // SMB Path
    mediaType?: string;
}

interface PlayerContextType {
    currentSong: Song | null;
    isPlaying: boolean;
    playSong: (song: Song) => void;
    togglePlay: () => void;
    // Navigation
    nextSong: () => void;
    prevSong: () => void;
    playNext: () => void;
    playPrev: () => void;
    // Queue (bounded active window + full ordered ID metadata)
    queue: Song[];
    currentIndex: number;
    queueWindowStart: number;
    totalQueueCount: number;
    globalCurrentIndex: number;
    addToQueue: (song: Song) => void;
    playQueue: (songs: Song[], startIndex?: number) => void;
    playQueueIndex: (localIndex: number) => void;
    playQueueByIds: (ids: number[], startSongId?: number) => Promise<boolean>;
    // Transcoding
    showTranscodePrompt: boolean;
    confirmTranscode: (transcode: boolean) => void;
    transcodeMode: boolean;
    // User
    isFavorite: (id: number) => boolean;
    toggleLike: (id: number) => Promise<boolean>;
    // Song Update
    updateCurrentSong: (updates: Partial<Song>) => void;

    // Persistence
    restoredTime: number;
    saveProgress: (time: number) => void;
}

const PlayerContext = createContext<PlayerContextType | undefined>(undefined);

export const usePlayer = () => {
    const context = useContext(PlayerContext);
    if (!context) throw new Error("usePlayer must be used within PlayerProvider");
    return context;
};

function normalizeSongDto(raw: any): Song {
    return {
        ...raw,
        duration: raw.totalSeconds || raw.duration || 0,
    };
}

export function PlayerProvider({ children }: { children: ReactNode }) {
    const queueWindowRef = useRef<WebQueueWindow<Song>>(new WebQueueWindow<Song>());
    const [currentSong, setCurrentSong] = useState<Song | null>(null);
    const [queue, setQueue] = useState<Song[]>([]);
    const [currentIndex, setCurrentIndex] = useState<number>(-1);
    const [queueWindowStart, setQueueWindowStart] = useState<number>(0);
    const [totalQueueCount, setTotalQueueCount] = useState<number>(0);
    const [globalCurrentIndex, setGlobalCurrentIndex] = useState<number>(-1);
    const [isPlaying, setIsPlaying] = useState(false);
    const [showTranscodePrompt, setShowTranscodePrompt] = useState(false);
    const [pendingSong, setPendingSong] = useState<Song | null>(null);
    const [transcodeMode, setTranscodeMode] = useState(false);
    const [favorites, setFavorites] = useState<Set<number>>(new Set());
    const [restoredTime, setRestoredTime] = useState(0);

    const fetchWindowSongs = useCallback(async (ids: number[]): Promise<Song[]> => {
        if (!ids.length) return [];
        const res = await api.getSongsByIds(ids);
        const rawSongs: any[] = Array.isArray(res.data) ? res.data : [];
        return rawSongs
            .filter(s => (s.mediaType || 'audio') !== 'video')
            .map(normalizeSongDto);
    }, []);

    const applyWindowSnapshot = useCallback((snap: WebQueueSnapshot<Song>) => {
        setQueue(snap.activeSongs);
        setCurrentIndex(snap.localIndex);
        setQueueWindowStart(snap.windowStart);
        setTotalQueueCount(snap.totalCount);
        setGlobalCurrentIndex(snap.globalIndex);
    }, []);

    const prefetchSurroundingWindow = useCallback(() => {
        queueWindowRef.current
            .ensureWindowAroundCurrent(fetchWindowSongs)
            .then(updated => {
                if (updated) {
                    applyWindowSnapshot(updated);
                }
            })
            .catch(err => {
                console.warn('Background web queue window prefetch failed (will retry on demand)', err);
            });
    }, [fetchWindowSongs, applyWindowSnapshot]);

    const persistPlayerState = useCallback((allIds: number[], activeSongId: number | undefined, currentTime = 0) => {
        if (!allIds.length) return;
        const deviceId = localStorage.getItem('webmusic_device_id');
        const buildPayload = (idsToSave: number[]) =>
            JSON.stringify({
                version: 2,
                songIds: idsToSave,
                currentSongId: activeSongId,
                currentTime,
                deviceId,
                lastUpdated: Date.now(),
            });

        try {
            localStorage.setItem('webmusic_player_state', buildPayload(allIds));
        } catch {
            // Fallback only if browser localStorage quota is exceeded on 100k+ ID arrays
            const center = activeSongId != null ? Math.max(0, allIds.indexOf(activeSongId)) : 0;
            const start = Math.max(0, center - 2500);
            const fallbackSlice = allIds.slice(start, start + 5000);
            try {
                localStorage.setItem('webmusic_player_state', buildPayload(fallbackSlice));
            } catch (e) {
                console.warn('Failed to persist player state to localStorage', e);
            }
        }
    }, []);

    // Initial Restore (hydrates only a bounded window around the saved song even for 5,001+ saved IDs)
    useEffect(() => {
        const init = async () => {
            // 1. Device ID
            let deviceId = localStorage.getItem('webmusic_device_id');
            if (!deviceId) {
                if (typeof crypto !== 'undefined' && crypto.randomUUID) {
                    deviceId = crypto.randomUUID();
                } else {
                    deviceId = 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, function (c) {
                        const r = (Math.random() * 16) | 0;
                        const v = c === 'x' ? r : (r & 0x3) | 0x8;
                        return v.toString(16);
                    });
                }
                localStorage.setItem('webmusic_device_id', deviceId);
            }

            // 2. Restore State
            const raw = localStorage.getItem('webmusic_player_state');
            if (raw) {
                try {
                    const state = JSON.parse(raw);
                    if (Array.isArray(state.songIds) && state.songIds.length > 0) {
                        const snap = await queueWindowRef.current.startWithIds(
                            state.songIds,
                            state.currentSongId,
                            fetchWindowSongs
                        );
                        if (snap && snap.currentSong) {
                            applyWindowSnapshot(snap);
                            setCurrentSong(snap.currentSong);
                            if (state.currentSongId && snap.currentSong.id === state.currentSongId) {
                                setRestoredTime(state.currentTime || 0);
                            }
                            setIsPlaying(false);
                        }
                    }
                } catch (e) {
                    console.error('Failed to restore player state', e);
                }
            }
        };
        init();
    }, [fetchWindowSongs, applyWindowSnapshot]);

    // Save State on Queue / Current Song Change (preserves complete ordered IDs)
    useEffect(() => {
        const allIds = queueWindowRef.current.getAllIds();
        if (allIds.length === 0) return;
        persistPlayerState(allIds, currentSong?.id, 0);
    }, [queue, totalQueueCount, currentSong?.id, persistPlayerState]);

    // Helper to update just the time in local storage (called by GlobalPlayer)
    const saveProgress = (time: number) => {
        const raw = localStorage.getItem('webmusic_player_state');
        if (raw) {
            try {
                const state = JSON.parse(raw);
                state.currentTime = time;
                state.lastUpdated = Date.now();
                localStorage.setItem('webmusic_player_state', JSON.stringify(state));
            } catch {
                // Ignore storage quota errors during periodic progress writes
            }
        }
    };

    // Use Auth Context to react to login/logout
    const { isAuthenticated } = useAuth();

    useEffect(() => {
        const loadFavorites = async () => {
            if (!isAuthenticated) {
                setFavorites(new Set());
                return;
            }

            try {
                const res = await api.getFavoriteIds();
                setFavorites(new Set(res.data));
            } catch (e: any) {
                if (e.response?.status !== 401) {
                    console.warn('Failed to load favorites', e);
                }
            }
        };
        loadFavorites();
    }, [isAuthenticated]);

    // Record History on Song Change
    useEffect(() => {
        if (currentSong && isPlaying) {
            api.addToHistory(currentSong.id).catch(err => console.error('History log failed', err));
        }
    }, [currentSong?.id]);

    const isFavorite = (id: number) => favorites.has(id);

    const toggleLike = async (id: number): Promise<boolean> => {
        const wasFav = favorites.has(id);
        setFavorites(prev => {
            const next = new Set(prev);
            if (wasFav) next.delete(id);
            else next.add(id);
            return next;
        });

        try {
            await api.toggleFavorite(id);
            return !wasFav;
        } catch (e) {
            setFavorites(prev => {
                const reverted = new Set(prev);
                if (wasFav) reverted.add(id);
                else reverted.delete(id);
                return reverted;
            });
            console.error('Failed to toggle favorite', e);
            throw e;
        }
    };

    const loadSong = useCallback((song: Song) => {
        const ext = song.filePath ? song.filePath.split('.').pop()?.toLowerCase() : '';
        const supported = ['mp3', 'wav', 'ogg', 'm4a', 'flac', 'aac'];
        const webSafe = supported.includes(ext || '') && song.duration > 0;

        if (webSafe) {
            setTranscodeMode(false);
            setCurrentSong(song);
            setIsPlaying(true);
        } else {
            setPendingSong(song);
            setShowTranscodePrompt(true);
        }
    }, []);

    const playSong = (song: Song) => {
        setRestoredTime(0);
        playQueue([song], 0);
    };

    const playQueue = (songs: Song[], startIndex = 0) => {
        if (!songs.length) return;
        const normalized = songs.map(normalizeSongDto);
        const snap = queueWindowRef.current.startWithSongs(normalized, startIndex);
        if (!snap.currentSong) return;
        setRestoredTime(0);
        applyWindowSnapshot(snap);
        loadSong(snap.currentSong);
    };

    const playQueueIndex = (localIdx: number) => {
        const snap = queueWindowRef.current.jumpToLocalIndex(localIdx);
        if (!snap || !snap.currentSong) return;
        setRestoredTime(0);
        applyWindowSnapshot(snap);
        loadSong(snap.currentSong);
        prefetchSurroundingWindow();
    };

    const playQueueByIds = async (ids: number[], startSongId?: number): Promise<boolean> => {
        if (!ids.length) return false;
        const snap = await queueWindowRef.current.startWithIds(ids, startSongId, fetchWindowSongs);
        if (!snap || !snap.currentSong) return false;
        setRestoredTime(0);
        applyWindowSnapshot(snap);
        loadSong(snap.currentSong);
        prefetchSurroundingWindow();
        return true;
    };

    const addToQueue = (song: Song) => {
        const snap = queueWindowRef.current.addSongToTail(normalizeSongDto(song));
        applyWindowSnapshot(snap);
    };

    const confirmTranscode = (shouldTranscode: boolean) => {
        setShowTranscodePrompt(false);
        if (shouldTranscode && pendingSong) {
            setTranscodeMode(true);
            setCurrentSong(pendingSong);
            setIsPlaying(true);
        } else {
            setPendingSong(null);
            setIsPlaying(false);
        }
        setPendingSong(null);
    };

    const updateCurrentSong = (updates: Partial<Song>) => {
        if (currentSong) {
            const updated = { ...currentSong, ...updates };
            setCurrentSong(updated);
            const snap = queueWindowRef.current.updateSong(updated);
            applyWindowSnapshot(snap);
        }
    };

    const togglePlay = () => setIsPlaying(!isPlaying);

    const nextSong = useCallback(() => {
        queueWindowRef.current
            .stepNext(fetchWindowSongs)
            .then(snap => {
                if (!snap || !snap.currentSong) return;
                setRestoredTime(0);
                applyWindowSnapshot(snap);
                loadSong(snap.currentSong);
                prefetchSurroundingWindow();
            })
            .catch(err => console.error('Failed to advance web queue window', err));
    }, [fetchWindowSongs, applyWindowSnapshot, loadSong, prefetchSurroundingWindow]);

    const prevSong = useCallback(() => {
        queueWindowRef.current
            .stepPrev(fetchWindowSongs)
            .then(snap => {
                if (!snap || !snap.currentSong) return;
                setRestoredTime(0);
                applyWindowSnapshot(snap);
                loadSong(snap.currentSong);
                prefetchSurroundingWindow();
            })
            .catch(err => console.error('Failed to step back web queue window', err));
    }, [fetchWindowSongs, applyWindowSnapshot, loadSong, prefetchSurroundingWindow]);

    return (
        <PlayerContext.Provider
            value={{
                currentSong,
                isPlaying,
                playSong,
                togglePlay,
                nextSong,
                prevSong,
                playNext: nextSong,
                playPrev: prevSong,
                showTranscodePrompt,
                confirmTranscode,
                transcodeMode,
                playQueue,
                playQueueIndex,
                playQueueByIds,
                queue,
                currentIndex,
                queueWindowStart,
                totalQueueCount,
                globalCurrentIndex,
                addToQueue,
                isFavorite,
                toggleLike,
                updateCurrentSong,
                restoredTime,
                saveProgress,
            }}
        >
            {children}
        </PlayerContext.Provider>
    );
}
