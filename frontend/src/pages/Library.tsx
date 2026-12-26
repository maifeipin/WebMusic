import { useEffect, useState, useRef } from 'react';
import { useSearchParams } from 'react-router-dom';
import { usePlayer } from '../context/PlayerContext';
import { getDirectoryIds, getFiles, getGroups, getSongsByIds } from '../services/api';
import { Play, Music, Folder, List, Grid, ChevronRight, ChevronDown, ArrowUp, ArrowDown, CheckSquare, Square, X, ListPlus, HardDrive, Heart, ListMusic, SlidersHorizontal, Eye, EyeOff, Lock } from 'lucide-react';
import DirectoryTree, { makeFolderKey } from '../components/DirectoryTree';
import AddToPlaylistModal from '../components/AddToPlaylistModal';
import { FileManager } from '../components/FileManager';

interface Song {
    id: number;
    scanSourceId?: number;
    parentPath?: string;
    title: string;
    artist: string;
    album: string;
    genre: string;
    year: number;
    duration: number;
    filePath?: string;
    isFavorite?: boolean;
    playlists?: { id: number; name: string }[];
    mbCommunityScore?: number | null;
    mbRating?: number | null;
    mbRatingCount?: number | null;
    lastFmPopularity?: number | null;
    lastFmListeners?: number | null;
    lastFmPlaycount?: number | null;
    sizeBytes?: number | null;
    container?: string | null;
    audioCodec?: string | null;
    bitrateKbps?: number | null;
    sampleRateHz?: number | null;
    bitDepth?: number | null;
    channels?: number | null;
    audioMetadataCheckedAt?: string | null;
}

interface GroupRow {
    key: string;
    count: number;
}

type SortField = 'title' | 'artist' | 'album' | 'genre' | 'filePath' | 'duration' | 'mbCommunityScore' | 'lastFmPopularity' | 'fileExt' | 'audioQuality';
type SortDirection = 'asc' | 'desc';

interface ActiveFilter {
    field: 'artist' | 'album' | 'genre' | 'path';
    value: string;
    sourceId?: number;
}

interface ColumnVisibility {
    genre: boolean;
    filePath: boolean;
    fileExt: boolean;
    audioQuality: boolean;
    mbRating: boolean;
    lastFm: boolean;
    status: boolean;
    duration: boolean;
}

const DEFAULT_COLUMNS: ColumnVisibility = {
    genre: true,
    filePath: true,
    fileExt: true,
    audioQuality: true,
    mbRating: true,
    lastFm: true,
    status: true,
    duration: true,
};

const STORAGE_KEY = 'webmusic_library_columns_v1';

/** File extension without the dot, upper-cased ("" when unknown). */
const getFileExtension = (filePath?: string | null): string => {
    if (!filePath) return '';
    const normalized = filePath.replace(/\\/g, '/');
    const name = normalized.substring(normalized.lastIndexOf('/') + 1);
    const dot = name.lastIndexOf('.');
    return dot > 0 ? name.substring(dot + 1).toUpperCase() : '';
};

/** Prefer the container probed by the backend, fall back to the path extension. */
const getSongExtension = (song: Song): string => {
    const container = (song.container || '').trim();
    return container ? container.toUpperCase() : getFileExtension(song.filePath);
};

const LOSSLESS_EXTENSIONS = new Set(['FLAC', 'WAV', 'APE', 'ALAC', 'AIFF', 'AIF', 'WV', 'DSF', 'DFF', 'TAK', 'TTA']);
const LOSSLESS_CODEC_KEYWORDS = ['FLAC', 'ALAC', 'LOSSLESS', 'PCM', 'WAVE', 'APE', 'AIFF', 'DSD'];

const isLossless = (codec?: string | null, extension?: string): boolean => {
    if (extension && LOSSLESS_EXTENSIONS.has(extension)) return true;
    if (!codec) return false;
    const upper = codec.toUpperCase();
    return LOSSLESS_CODEC_KEYWORDS.some(keyword => upper.includes(keyword));
};

/** TagLib codec descriptions are verbose ("MPEG-1 Layer 3 (MP3)"); keep the cell readable. */
const shortCodecName = (codec?: string | null, extension?: string): string => {
    if (!codec) return extension || '';
    const upper = codec.toUpperCase();
    if (upper.includes('LAYER 3') || upper.includes('MP3')) return 'MP3';
    if (upper.includes('ALAC') || upper.includes('APPLE LOSSLESS')) return 'ALAC';
    if (upper.includes('FLAC')) return 'FLAC';
    if (upper.includes('OPUS')) return 'Opus';
    if (upper.includes('VORBIS')) return 'Vorbis';
    if (upper.includes('AAC') || upper.includes('MPEG-4')) return 'AAC';
    if (upper.includes('WAVE') || upper.includes('PCM')) return 'PCM';
    if (upper.includes('APE') || upper.includes('MONKEY')) return 'APE';
    if (upper.includes('WMA')) return 'WMA';
    return codec.length > 18 ? `${codec.slice(0, 18)}…` : codec;
};

const formatSampleRate = (hz?: number | null): string | null => {
    if (!hz || hz <= 0) return null;
    const khz = hz / 1000;
    return `${Number.isInteger(khz) ? khz : khz.toFixed(1)} kHz`;
};

const formatFileSize = (bytes?: number | null): string | null => {
    if (!bytes || bytes <= 0) return null;
    const units = ['B', 'KB', 'MB', 'GB'];
    let value = bytes;
    let unit = 0;
    while (value >= 1024 && unit < units.length - 1) {
        value /= 1024;
        unit++;
    }
    return `${value.toFixed(unit === 0 ? 0 : 1)} ${units[unit]}`;
};

const formatChannelCount = (channels?: number | null): string | null => {
    if (!channels || channels <= 0) return null;
    if (channels === 1) return '单声道';
    if (channels === 2) return '立体声';
    return `${channels} 声道`;
};

interface AudioQualityView {
    hasData: boolean;
    codec: string;
    bitrate: string | null;
    detail: string | null;
    lossless: boolean;
    tooltip: string;
}

const describeAudioQuality = (song: Song): AudioQualityView => {
    const extension = getSongExtension(song);
    const codec = shortCodecName(song.audioCodec, extension);
    const bitrate = song.bitrateKbps ? `${song.bitrateKbps} kbps` : null;
    const details = [
        formatSampleRate(song.sampleRateHz),
        song.bitDepth ? `${song.bitDepth} bit` : null,
        formatChannelCount(song.channels),
    ].filter(Boolean) as string[];

    const hasData = !!(codec || bitrate || details.length);
    const lossless = isLossless(song.audioCodec, extension);

    const tooltipLines = [
        song.audioCodec ? `编码: ${song.audioCodec}` : (codec ? `编码: ${codec}` : null),
        bitrate ? `码率: ${bitrate}` : null,
        formatSampleRate(song.sampleRateHz) ? `采样率: ${formatSampleRate(song.sampleRateHz)}` : null,
        song.bitDepth ? `位深: ${song.bitDepth} bit` : null,
        formatChannelCount(song.channels) ? `声道: ${formatChannelCount(song.channels)}` : null,
        formatFileSize(song.sizeBytes) ? `文件大小: ${formatFileSize(song.sizeBytes)}` : null,
        lossless ? '类型: 无损' : (hasData ? '类型: 有损' : null),
    ].filter(Boolean) as string[];

    return {
        hasData,
        codec,
        bitrate,
        detail: details.length ? details.join(' · ') : null,
        lossless,
        tooltip: hasData
            ? tooltipLines.join('\n')
            : '尚未采集音频质量信息（存量文件可在 Connection Manager 里执行「采集音频质量」）',
    };
};

export default function Library() {
    const [searchParams, setSearchParams] = useSearchParams();
    const [viewMode, setViewMode] = useState<'flat' | 'group' | 'directory'>('flat');
    const [groupBy, setGroupBy] = useState<string>('artist');

    const [songs, setSongs] = useState<Song[]>([]);
    const [page, setPage] = useState(1);
    const [search, setSearch] = useState('');
    const [debouncedSearch, setDebouncedSearch] = useState('');
    const [isComposing, setIsComposing] = useState(false);
    const [total, setTotal] = useState(0);
    const debouncedSearchRef = useRef('');
    const fetchSeqRef = useRef(0);
    const fetchAbortRef = useRef<AbortController | null>(null);

    const [sortField, setSortField] = useState<SortField>('title');
    const [sortDirection, setSortDirection] = useState<SortDirection>('asc');

    const [selectedIds, setSelectedIds] = useState<number[]>([]);
    const [selectedPaths, setSelectedPaths] = useState<string[]>([]);
    const [selectedFolderTargets, setSelectedFolderTargets] = useState<Record<string, { path: string; sourceId?: number }>>({});
    const [selectedPathCounts, setSelectedPathCounts] = useState<Record<string, number>>({});
    const [resolvingSelection, setResolvingSelection] = useState(false);
    const [defaultPlaylistName, setDefaultPlaylistName] = useState('');
    const [resolvedIds, setResolvedIds] = useState<number[]>([]);

    const [activeFilter, setActiveFilter] = useState<ActiveFilter | null>(() => {
        const pathParam = searchParams.get('path');
        const sourceParam = searchParams.get('sourceId');
        const parsedSource = sourceParam != null && sourceParam !== '' && !Number.isNaN(Number(sourceParam))
            ? Number(sourceParam)
            : undefined;
        if (pathParam !== null || parsedSource !== undefined) {
            return { field: 'path', value: pathParam ?? '', sourceId: parsedSource };
        }
        return null;
    });

    // React to navigation from Favorites / History / Playlists "所在目录"
    useEffect(() => {
        const pathParam = searchParams.get('path');
        const sourceParam = searchParams.get('sourceId');
        if (pathParam === null && sourceParam === null) return;
        const parsedSource = sourceParam != null && sourceParam !== '' && !Number.isNaN(Number(sourceParam))
            ? Number(sourceParam)
            : undefined;
        setViewMode('flat');
        setActiveFilter({ field: 'path', value: pathParam ?? '', sourceId: parsedSource });
        setPage(1);
    }, [searchParams]);

    // Add to Playlist Modal
    const [showAddToPlaylist, setShowAddToPlaylist] = useState(false);

    const [groups, setGroups] = useState<GroupRow[]>([]);
    const [expandedGroups, setExpandedGroups] = useState<Record<string, Song[]>>({});
    const [expandedState, setExpandedState] = useState<Record<string, boolean>>({});

    const [showFileManager, setShowFileManager] = useState(false);

    const [columnVisibility, setColumnVisibility] = useState<ColumnVisibility>(() => {
        try {
            const saved = localStorage.getItem(STORAGE_KEY);
            if (saved) {
                return { ...DEFAULT_COLUMNS, ...JSON.parse(saved) };
            }
        } catch (e) {
            console.error('Failed to load column visibility from localStorage', e);
        }
        return DEFAULT_COLUMNS;
    });

    const [showColumnMenu, setShowColumnMenu] = useState(false);
    const columnMenuRef = useRef<HTMLDivElement>(null);

    useEffect(() => {
        const handleClickOutside = (e: MouseEvent) => {
            if (columnMenuRef.current && !columnMenuRef.current.contains(e.target as Node)) {
                setShowColumnMenu(false);
            }
        };
        if (showColumnMenu) {
            document.addEventListener('mousedown', handleClickOutside);
        }
        return () => {
            document.removeEventListener('mousedown', handleClickOutside);
        };
    }, [showColumnMenu]);

    const updateColumnVisibility = (updater: (prev: ColumnVisibility) => ColumnVisibility) => {
        setColumnVisibility(prev => {
            const next = updater(prev);
            try {
                localStorage.setItem(STORAGE_KEY, JSON.stringify(next));
            } catch (e) {
                console.error('Failed to save column visibility to localStorage', e);
            }
            return next;
        });
    };

    const isNonMetaCollapsed = !columnVisibility.filePath && !columnVisibility.fileExt && !columnVisibility.audioQuality && !columnVisibility.mbRating && !columnVisibility.lastFm;

    const toggleCollapseNonMeta = () => {
        if (isNonMetaCollapsed) {
            updateColumnVisibility(prev => ({
                ...prev,
                genre: true,
                filePath: true,
                fileExt: true,
                audioQuality: true,
                mbRating: true,
                lastFm: true,
            }));
        } else {
            updateColumnVisibility(prev => ({
                ...prev,
                filePath: false,
                fileExt: false,
                audioQuality: false,
                mbRating: false,
                lastFm: false,
            }));
        }
    };

    const setPreset = (preset: 'minimal' | 'full' | 'ratings') => {
        if (preset === 'minimal') {
            updateColumnVisibility(prev => ({
                ...prev,
                genre: false,
                filePath: false,
                fileExt: false,
                audioQuality: false,
                mbRating: false,
                lastFm: false,
                status: true,
                duration: true,
            }));
        } else if (preset === 'full') {
            updateColumnVisibility(() => ({
                genre: true,
                filePath: true,
                fileExt: true,
                audioQuality: true,
                mbRating: true,
                lastFm: true,
                status: true,
                duration: true,
            }));
        } else if (preset === 'ratings') {
            updateColumnVisibility(prev => ({
                ...prev,
                genre: false,
                filePath: false,
                fileExt: false,
                audioQuality: false,
                mbRating: true,
                lastFm: true,
                status: true,
                duration: true,
            }));
        }
    };

    const { playSong, playQueue, playQueueByIds, isFavorite, toggleLike, queue } = usePlayer();

    // Debounce search input (300ms) for both normal typing and IME commit.
    // Entering IME composition sets isComposing=true, which runs effect cleanup
    // and cancels any previously queued debounce timer immediately.
    useEffect(() => {
        if (isComposing) return;
        const timer = window.setTimeout(() => {
            if (debouncedSearchRef.current !== search) {
                debouncedSearchRef.current = search;
                setPage(1);
                setDebouncedSearch(search);
            }
        }, 300);
        return () => window.clearTimeout(timer);
    }, [search, isComposing]);

    useEffect(() => {
        setSelectedIds([]);
        setSelectedPaths([]);
        setSelectedFolderTargets({});
        setSelectedPathCounts({});

        if (viewMode === 'flat') fetchSongs();
        else if (viewMode === 'group') {
            if (groupBy !== 'directory') fetchGroups();
        }

        return () => {
            fetchAbortRef.current?.abort();
        };
    }, [page, debouncedSearch, viewMode, groupBy, activeFilter, sortField, sortDirection]);

    const fetchSongs = async () => {
        // Cancel any previous in-flight request and stamp a sequence number so out-of-order
        // responses (e.g. a slower empty-search query returning after a faster keyword query)
        // can never overwrite newer results.
        fetchAbortRef.current?.abort();
        const controller = new AbortController();
        fetchAbortRef.current = controller;
        const seq = ++fetchSeqRef.current;

        const params: any = { page, search: debouncedSearch, pageSize: 50 };
        if (sortField === 'mbCommunityScore') {
            params.sortBy = 'mbCommunityScore';
            params.sortDirection = sortDirection;
        } else if (sortField === 'lastFmPopularity') {
            params.sortBy = 'lastFmPopularity';
            params.sortDirection = sortDirection;
        }
        if (activeFilter) {
            if (activeFilter.field === 'path') {
                // Scope by explicit sourceId + path to prevent cross-NAS folder mixing
                params.path = activeFilter.value;
                params.recursive = false; // Only this directory
                if (activeFilter.sourceId != null) {
                    params.sourceId = activeFilter.sourceId;
                }
            } else {
                params.filterBy = activeFilter.field;
                params.filterValue = activeFilter.value;
            }
        }
        try {
            const res = await getFiles(params, controller.signal);
            if (seq !== fetchSeqRef.current) return;
            setSongs(res.data.files.map((f: any) => ({
                ...f,
                duration: f.totalSeconds || f.duration || 0
            })));
            setTotal(res.data.total);
            setSelectedIds([]);
        } catch (err: any) {
            if (err?.code === 'ERR_CANCELED' || err?.name === 'CanceledError' || controller.signal.aborted) {
                return;
            }
            console.error('Failed to fetch songs', err);
        }
    };

    const fetchGroups = async () => {
        try {
            const res = await getGroups(groupBy);
            setGroups(res.data);
            setExpandedState({});
            setExpandedGroups({});
        } catch (e) {
            console.error(e);
        }
    };

    const fetchGroupContent = async (groupKey: string) => {
        if (expandedGroups[groupKey]) return;
        const res = await getFiles({ page: 1, pageSize: 1000, filterBy: groupBy, filterValue: groupKey });
        const mappedFiles = res.data.files.map((f: any) => ({ ...f, duration: f.totalSeconds || f.duration || 0 }));
        setExpandedGroups(prev => ({ ...prev, [groupKey]: mappedFiles }));
    };

    const sortedSongs = (sortField === 'mbCommunityScore' || sortField === 'lastFmPopularity') && viewMode === 'flat'
        ? songs
        : [...songs].sort((a, b) => {
            if (sortField === 'fileExt' || sortField === 'audioQuality') {
                const aVal = sortField === 'fileExt' ? getSongExtension(a) : (a.bitrateKbps ?? null);
                const bVal = sortField === 'fileExt' ? getSongExtension(b) : (b.bitrateKbps ?? null);
                const aNull = aVal === null || aVal === undefined || aVal === '';
                const bNull = bVal === null || bVal === undefined || bVal === '';
                if (aNull && bNull) return 0;
                if (aNull) return 1;
                if (bNull) return -1;
                if (typeof aVal === 'number' && typeof bVal === 'number') {
                    return sortDirection === 'asc' ? aVal - bVal : bVal - aVal;
                }
                const aStr = String(aVal).toLowerCase();
                const bStr = String(bVal).toLowerCase();
                if (aStr < bStr) return sortDirection === 'asc' ? -1 : 1;
                if (aStr > bStr) return sortDirection === 'asc' ? 1 : -1;
                return 0;
            }

            const aVal = (a as Record<string, any>)[sortField];
            const bVal = (b as Record<string, any>)[sortField];
            const aNull = aVal === undefined || aVal === null;
            const bNull = bVal === undefined || bVal === null;
            if (aNull && bNull) return 0;
            if (aNull) return 1;
            if (bNull) return -1;

            if (sortField === 'duration' || sortField === 'mbCommunityScore' || sortField === 'lastFmPopularity') {
                const aNum = Number(aVal) || 0;
                const bNum = Number(bVal) || 0;
                return sortDirection === 'asc' ? aNum - bNum : bNum - aNum;
            }

            const aStr = aVal.toString().toLowerCase();
            const bStr = bVal.toString().toLowerCase();
            if (aStr < bStr) return sortDirection === 'asc' ? -1 : 1;
            if (aStr > bStr) return sortDirection === 'asc' ? 1 : -1;
            return 0;
        });

    const handleSort = (field: SortField) => {
        if (sortField === field) {
            setSortDirection(prev => prev === 'asc' ? 'desc' : 'asc');
        } else {
            setSortField(field);
            setSortDirection('asc');
        }
    };

    const handlePlay = (song: Song) => {
        if (viewMode === 'flat') {
            const index = sortedSongs.findIndex(s => s.id === song.id);
            if (index !== -1) {
                playQueue(sortedSongs, index);
            } else {
                playSong(song);
            }
        } else if (viewMode === 'group') {
            let foundGroup: Song[] | null = null;
            let foundIndex = -1;
            Object.values(expandedGroups).forEach(groupSongs => {
                const idx = groupSongs.findIndex(s => s.id === song.id);
                if (idx !== -1) {
                    foundGroup = groupSongs;
                    foundIndex = idx;
                }
            });
            if (foundGroup) {
                playQueue(foundGroup, foundIndex);
            } else {
                playSong(song);
            }
        } else {
            playSong(song);
        }
    };

    const handlePlayGroup = async (groupKey: string) => {
        let songsToPlay: Song[] = [];
        if (expandedGroups[groupKey]) {
            songsToPlay = expandedGroups[groupKey];
        } else {
            const res = await getFiles({ page: 1, pageSize: 1000, filterBy: groupBy, filterValue: groupKey });
            songsToPlay = res.data.files;
            setExpandedGroups(prev => ({ ...prev, [groupKey]: songsToPlay }));
        }
        if (songsToPlay.length > 0) playQueue(songsToPlay, 0);
    };

    const handlePlayFolder = async (path: string, sourceId?: number) => {
        try {
            const res = await getDirectoryIds({
                path,
                sourceId,
                recursive: true,
                mediaType: 'audio',
                sortBy: 'title',
                sortDirection: 'asc'
            });
            const ids = Array.isArray(res.data) ? res.data : [];
            const started = await playQueueByIds(ids);
            if (!started) {
                alert("No songs found in this folder.");
            }
        } catch (e) { console.error(e); }
    };

    const handlePlayDirectoryFile = async (
        id: number,
        title: string,
        artist: string,
        album: string,
        path?: string,
        duration?: number,
        sourceId?: number,
        parentPath?: string
    ) => {
        try {
            if (parentPath !== undefined || sourceId !== undefined) {
                const res = await getDirectoryIds({
                    path: parentPath ?? '',
                    sourceId,
                    recursive: false,
                    mediaType: 'audio',
                    sortBy: 'title',
                    sortDirection: 'asc'
                });
                const ids = Array.isArray(res.data) ? res.data : [];
                if (ids.length > 0 && await playQueueByIds(ids, id)) {
                    return;
                }
            }
        } catch (e) {
            console.error(e);
        }
        handlePlay({ id, scanSourceId: sourceId, parentPath, title, artist, album, genre: '', year: 0, duration: duration || 0, filePath: path });
    };

    const toggleSelect = (id: number) => {
        setSelectedIds(prev =>
            prev.includes(id) ? prev.filter(x => x !== id) : [...prev, id]
        );
    };

    const toggleSelectPath = (path: string, count?: number, sourceId?: number) => {
        const key = makeFolderKey(path, sourceId);
        setSelectedPaths(prev => {
            const isSelected = prev.includes(key);
            if (isSelected) {
                setSelectedFolderTargets(t => {
                    const copy = { ...t };
                    delete copy[key];
                    return copy;
                });
                if (count !== undefined) {
                    setSelectedPathCounts(c => {
                        const copy = { ...c };
                        delete copy[key];
                        return copy;
                    });
                }
                return prev.filter(x => x !== key);
            } else {
                setSelectedFolderTargets(t => ({ ...t, [key]: { path, sourceId } }));
                if (count !== undefined) {
                    setSelectedPathCounts(c => ({ ...c, [key]: count }));
                }
                return [...prev, key];
            }
        });
    };

    const toggleSelectAll = () => {
        if (selectedIds.length === sortedSongs.length) {
            setSelectedIds([]);
        } else {
            setSelectedIds(sortedSongs.map(s => s.id));
        }
    };

    const resolveSelection = async (): Promise<number[]> => {
        let allIds = [...selectedIds];
        if (selectedPaths.length > 0) {
            setResolvingSelection(true);
            try {
                const promises = selectedPaths.map(key => {
                    const target = selectedFolderTargets[key] || { path: key };
                    return getDirectoryIds({
                        path: target.path,
                        sourceId: target.sourceId,
                        recursive: true,
                        mediaType: 'audio',
                        sortBy: 'title',
                        sortDirection: 'asc'
                    });
                });
                const results = await Promise.all(promises);
                results.forEach(res => {
                    if (Array.isArray(res.data)) {
                        allIds = [...allIds, ...res.data];
                    }
                });
            } catch (e) {
                console.error("Failed to resolve selection", e);
            } finally {
                setResolvingSelection(false);
            }
        }
        return Array.from(new Set(allIds));
    };

    const handlePlaySelected = async () => {
        // Fast path for flat view
        if (viewMode === 'flat' && selectedPaths.length === 0) {
            const selected = sortedSongs.filter(s => selectedIds.includes(s.id));
            if (selected.length > 0) playQueue(selected, 0);
            return;
        }

        // Resolve for mixed selection (batched via getSongsByIds, supports >500 songs cleanly)
        const ids = await resolveSelection();
        if (ids.length > 0) {
            try {
                const res = await getSongsByIds(ids);
                if (res.data.length > 0) {
                    playQueue(res.data, 0);
                }
            } catch (e) { console.error(e); }
        }
    };

    const handleAddToPlaylistClick = async () => {
        setResolvingSelection(true);
        const ids = await resolveSelection();
        setResolvedIds(ids);

        let name = '';
        if (selectedPaths.length === 1 && selectedIds.length === 0) {
            const targetPath = selectedFolderTargets[selectedPaths[0]]?.path ?? selectedPaths[0];
            const parts = targetPath.split(/[/\\]/).filter(Boolean);
            name = parts[parts.length - 1] || 'New Playlist';
        }
        setDefaultPlaylistName(name);

        setResolvingSelection(false);
        setShowAddToPlaylist(true);
    };

    // Extract directory path from full file path
    const extractDirectoryPath = (filePath: string): string => {
        if (!filePath) return '';
        // Normalize slashes
        const normalized = filePath.replace(/\\/g, '/');
        // Find last slash
        const lastSlash = normalized.lastIndexOf('/');
        if (lastSlash > 0) {
            return normalized.substring(0, lastSlash);
        }
        return normalized;
    };

    const handleCellClick = (
        field: 'artist' | 'album' | 'genre' | 'path',
        value: string,
        filePath?: string,
        sourceId?: number
    ) => {
        if (!value && field !== 'path') return;

        let filterValue = value;

        // For path, prefer normalized parentPath or extract directory from full filePath
        if (field === 'path') {
            filterValue = value || (filePath ? extractDirectoryPath(filePath) : '');
            if (!filterValue && sourceId == null) return;
        }

        setActiveFilter({ field, value: filterValue, sourceId: field === 'path' ? sourceId : undefined });
        setPage(1);
    };

    const clearFilter = () => {
        setActiveFilter(null);
        setPage(1);
        if (searchParams.has('path') || searchParams.has('sourceId')) {
            setSearchParams({}, { replace: true });
        }
    };

    const formatTime = (seconds: number) =>
        `${Math.floor(seconds / 60)}:${(Math.floor(seconds % 60)).toString().padStart(2, '0')}`;

    const formatCompact = (value?: number | null) => value == null ? '—' : new Intl.NumberFormat(undefined, { notation: 'compact', maximumFractionDigits: 1 }).format(value);

    const SortHeader = ({ field, label, className = '' }: { field: SortField; label: string; className?: string }) => (
        <th
            className={`px-4 py-3 cursor-pointer hover:bg-gray-800 select-none transition ${className}`}
            onClick={() => handleSort(field)}
        >
            <div className="flex items-center gap-1">
                <span>{label}</span>
                {sortField === field && (
                    sortDirection === 'asc' ? <ArrowUp size={14} /> : <ArrowDown size={14} />
                )}
            </div>
        </th>
    );

    const selectionCount = selectedIds.length + Object.values(selectedPathCounts).reduce((a, b) => a + (b || 0), 0);
    const hasSelection = selectedIds.length > 0 || selectedPaths.length > 0;

    return (
        <div className="flex flex-col h-full bg-black text-white">
            <div className="p-8 flex-1 overflow-auto mb-24">
                {/* Header Controls */}
                <div className="flex flex-col md:flex-row justify-between items-start md:items-center mb-6 gap-4">
                    <div className="flex items-center gap-4 flex-wrap">
                        <h1 className="text-3xl font-bold">Library</h1>
                        <div className="flex bg-gray-800 rounded p-1">
                            <button onClick={() => setViewMode('flat')} className={`p-2 rounded ${viewMode === 'flat' ? 'bg-gray-700 text-white' : 'text-gray-400'}`} title="List View"><List size={18} /></button>
                            <button onClick={() => setViewMode('group')} className={`p-2 rounded ${viewMode === 'group' ? 'bg-gray-700 text-white' : 'text-gray-400'}`} title="Group View"><Grid size={18} /></button>
                            <button onClick={() => setViewMode('directory')} className={`p-2 rounded ${viewMode === 'directory' ? 'bg-gray-700 text-white' : 'text-gray-400'}`} title="Directory View"><Folder size={18} /></button>
                            <div className="w-px h-6 bg-gray-700 mx-1"></div>
                            <button onClick={() => setShowFileManager(true)} className="p-2 rounded text-gray-400 hover:text-white hover:bg-gray-700" title="NAS Manager"><HardDrive size={18} /></button>
                        </div>

                        {/* Action Buttons for Selected Items */}
                        {hasSelection && (
                            <div className="flex items-center gap-2">
                                <button
                                    onClick={handlePlaySelected}
                                    disabled={resolvingSelection}
                                    className="flex items-center gap-2 px-4 py-2 bg-blue-600 hover:bg-blue-500 disabled:opacity-50 text-white rounded-lg font-medium transition shadow-lg shadow-blue-900/30"
                                >
                                    {resolvingSelection ? (
                                        <span className="animate-pulse">Loading...</span>
                                    ) : (
                                        <>
                                            <Play size={18} fill="currentColor" />
                                            Play ({selectionCount})
                                        </>
                                    )}
                                </button>
                                <button
                                    onClick={handleAddToPlaylistClick}
                                    disabled={resolvingSelection}
                                    className="flex items-center gap-2 px-4 py-2 bg-green-600 hover:bg-green-500 disabled:opacity-50 text-white rounded-lg font-medium transition shadow-lg shadow-green-900/30"
                                >
                                    <ListPlus size={18} />
                                    Add to Playlist ({selectionCount})
                                </button>
                            </div>
                        )}
                    </div>

                    <div className="flex gap-3 items-center">
                        {viewMode === 'flat' && (
                            <>
                                {/* Quick Collapse / Expand Non-Metadata Columns */}
                                <button
                                    onClick={toggleCollapseNonMeta}
                                    className={`flex items-center gap-1.5 px-3 py-2 rounded-lg text-xs font-medium transition border ${
                                        isNonMetaCollapsed
                                            ? 'bg-blue-600/20 text-blue-400 border-blue-500/40 hover:bg-blue-600/30 shadow-sm'
                                            : 'bg-gray-800/80 text-gray-300 border-gray-700/60 hover:bg-gray-700 hover:text-white'
                                    }`}
                                    title={isNonMetaCollapsed ? '展开扩展列（Path、后缀、质量、MB评分、Last.fm）' : '收缩扩展列（一键隐藏非元数据列）'}
                                >
                                    {isNonMetaCollapsed ? (
                                        <>
                                            <Eye size={14} className="text-blue-400" />
                                            <span>展开扩展列</span>
                                        </>
                                    ) : (
                                        <>
                                            <EyeOff size={14} className="text-gray-400" />
                                            <span>收缩扩展列</span>
                                        </>
                                    )}
                                </button>

                                {/* Custom Column Visibility Popover */}
                                <div className="relative" ref={columnMenuRef}>
                                    <button
                                        onClick={() => setShowColumnMenu(!showColumnMenu)}
                                        className={`flex items-center gap-1.5 px-3 py-2 rounded-lg text-xs font-medium transition border ${
                                            showColumnMenu
                                                ? 'bg-gray-700 text-white border-gray-600'
                                                : 'bg-gray-800/80 text-gray-400 border-gray-700/60 hover:bg-gray-700 hover:text-gray-200'
                                        }`}
                                        title="自定义显示/隐藏列"
                                    >
                                        <SlidersHorizontal size={14} />
                                        <span>列配置</span>
                                    </button>

                                    {showColumnMenu && (
                                        <div className="absolute right-0 mt-2 w-64 bg-gray-900/95 backdrop-blur-md border border-gray-700/80 rounded-xl shadow-2xl p-3 z-50 text-xs animate-in fade-in zoom-in-95 duration-150">
                                            <div className="flex items-center justify-between pb-2 mb-2 border-b border-gray-800">
                                                <span className="font-semibold text-gray-200">表格列显示</span>
                                                <button
                                                    onClick={() => setPreset('full')}
                                                    className="text-[11px] text-gray-500 hover:text-blue-400 transition"
                                                >
                                                    重置默认
                                                </button>
                                            </div>

                                            {/* Quick presets */}
                                            <div className="flex gap-1 mb-2">
                                                <button
                                                    onClick={() => setPreset('minimal')}
                                                    className="flex-1 py-1 px-2 rounded bg-gray-800 hover:bg-gray-700 text-gray-300 text-[11px] text-center transition"
                                                >
                                                    纯净听歌
                                                </button>
                                                <button
                                                    onClick={() => setPreset('ratings')}
                                                    className="flex-1 py-1 px-2 rounded bg-gray-800 hover:bg-gray-700 text-gray-300 text-[11px] text-center transition"
                                                >
                                                    评分聚焦
                                                </button>
                                                <button
                                                    onClick={() => setPreset('full')}
                                                    className="flex-1 py-1 px-2 rounded bg-gray-800 hover:bg-gray-700 text-gray-300 text-[11px] text-center transition"
                                                >
                                                    全量展开
                                                </button>
                                            </div>

                                            <div className="space-y-1 pt-1 border-t border-gray-800/60">
                                                <div className="text-[10px] font-medium text-gray-500 px-1 pt-1 uppercase tracking-wider">核心元数据</div>
                                                <div className="flex items-center justify-between px-2 py-1.5 rounded bg-gray-800/40 text-gray-500">
                                                    <span>标题 / 歌手 / 专辑</span>
                                                    <Lock size={12} className="text-gray-600" />
                                                </div>

                                                <div className="text-[10px] font-medium text-gray-500 px-1 pt-2 uppercase tracking-wider">扩展与辅助列</div>
                                                {[
                                                    { key: 'genre' as const, label: '音乐流派 (Genre)' },
                                                    { key: 'filePath' as const, label: '文件路径 (Path)' },
                                                    { key: 'fileExt' as const, label: '文件后缀 (Ext)' },
                                                    { key: 'audioQuality' as const, label: '音频质量 (Quality)' },
                                                    { key: 'mbRating' as const, label: 'MB 评分 (MusicBrainz)' },
                                                    { key: 'lastFm' as const, label: 'Last.fm 热度' },
                                                    { key: 'status' as const, label: '状态与歌单 (Status)' },
                                                    { key: 'duration' as const, label: '播放时长 (Time)' },
                                                ].map(item => (
                                                    <label
                                                        key={item.key}
                                                        className="flex items-center justify-between px-2 py-1.5 rounded hover:bg-gray-800/80 text-gray-300 hover:text-white cursor-pointer transition select-none"
                                                    >
                                                        <span>{item.label}</span>
                                                        <input
                                                            type="checkbox"
                                                            checked={columnVisibility[item.key]}
                                                            onChange={e => {
                                                                const checked = e.target.checked;
                                                                updateColumnVisibility(prev => ({ ...prev, [item.key]: checked }));
                                                            }}
                                                            className="w-4 h-4 rounded bg-gray-800 border-gray-600 text-blue-600 focus:ring-blue-500 focus:ring-offset-gray-900"
                                                        />
                                                    </label>
                                                ))}
                                            </div>
                                        </div>
                                    )}
                                </div>
                            </>
                        )}
                        {viewMode === 'group' && (
                            <select value={groupBy} onChange={e => setGroupBy(e.target.value)} className="bg-gray-800 border border-gray-700 rounded px-3 py-2 text-sm focus:outline-none">
                                <option value="artist">Group by Artist</option>
                                <option value="album">Group by Album</option>
                                <option value="genre">Group by Genre</option>
                                <option value="year">Group by Year</option>
                                <option value="directory">Group by Directory</option>
                            </select>
                        )}
                        <input
                            placeholder="Search..."
                            value={search}
                            onCompositionStart={() => setIsComposing(true)}
                            onCompositionEnd={e => {
                                setIsComposing(false);
                                setSearch((e.target as HTMLInputElement).value);
                            }}
                            onChange={e => setSearch(e.target.value)}
                            className="bg-gray-800 rounded-full px-4 py-2 w-64 focus:outline-none focus:ring-1 focus:ring-blue-500 text-sm"
                        />
                    </div>
                </div>

                {activeFilter && (
                    <div className="mb-4 flex items-center gap-2">
                        <span className="text-gray-400 text-sm">Filtering by:</span>
                        <div className="flex items-center gap-2 bg-blue-600/20 border border-blue-500/50 text-blue-400 px-3 py-1 rounded-full text-sm">
                            <span className="font-medium capitalize">{activeFilter.field}:</span>
                            <span className="max-w-[300px] truncate">{activeFilter.value}</span>
                            <button onClick={clearFilter} className="hover:text-white ml-1"><X size={14} /></button>
                        </div>
                    </div>
                )}

                {viewMode === 'flat' && (
                    <div className="overflow-x-auto">
                        <table className="w-full text-left text-sm text-gray-400">
                            <thead className="bg-gray-900 uppercase font-medium">
                                <tr>
                                    <th className="px-4 py-3 w-10">
                                        <button
                                            onClick={toggleSelectAll}
                                            className={`p-1 rounded transition ${selectedIds.length === sortedSongs.length && sortedSongs.length > 0 ? 'text-blue-500' : 'text-gray-500 hover:text-gray-300'}`}
                                        >
                                            {selectedIds.length === sortedSongs.length && sortedSongs.length > 0 ? <CheckSquare size={18} /> : <Square size={18} />}
                                        </button>
                                    </th>
                                    <th className="px-4 py-3 w-12">#</th>
                                    <SortHeader field="title" label="Title" />
                                    <SortHeader field="artist" label="Artist" />
                                    <SortHeader field="album" label="Album" />
                                    {columnVisibility.genre && <SortHeader field="genre" label="Genre" />}
                                    {columnVisibility.filePath && <SortHeader field="filePath" label="Path" className="w-48" />}
                                    {columnVisibility.fileExt && <SortHeader field="fileExt" label="后缀" className="w-20" />}
                                    {columnVisibility.audioQuality && <SortHeader field="audioQuality" label="质量" className="w-44" />}
                                    {columnVisibility.mbRating && <SortHeader field="mbCommunityScore" label="MB 评分" className="w-28" />}
                                    {columnVisibility.lastFm && <SortHeader field="lastFmPopularity" label="Last.fm" className="w-28" />}
                                    {columnVisibility.status && <th className="px-4 py-3 w-44">Status</th>}
                                    {columnVisibility.duration && <SortHeader field="duration" label="Time" className="w-20" />}
                                </tr>
                            </thead>
                            <tbody className="divide-y divide-gray-800">
                                {sortedSongs.map((song, i) => {
                                    const isSelected = selectedIds.includes(song.id);
                                    const directoryPath = extractDirectoryPath(song.filePath || '');
                                    const fileExtension = getSongExtension(song);
                                    const quality = describeAudioQuality(song);
                                    return (
                                        <tr
                                            key={song.id}
                                            className={`hover:bg-gray-800/50 group cursor-pointer transition ${isSelected ? 'bg-blue-600/10' : ''}`}
                                            onDoubleClick={() => handlePlay(song)}
                                        >
                                            <td className="px-4 py-3">
                                                <button
                                                    onClick={(e) => { e.stopPropagation(); toggleSelect(song.id); }}
                                                    className={`p-1 rounded transition ${isSelected ? 'text-blue-500' : 'text-gray-600 hover:text-gray-400'}`}
                                                >
                                                    {isSelected ? <CheckSquare size={16} /> : <Square size={16} />}
                                                </button>
                                            </td>
                                            <td className="px-4 py-3 text-center">
                                                <span className="group-hover:hidden">{(page - 1) * 50 + i + 1}</span>
                                                <button onClick={() => handlePlay(song)} className="hidden group-hover:block text-blue-400"><Play size={16} fill="currentColor" /></button>
                                            </td>
                                            <td className="px-4 py-3 font-medium text-white">{song.title}</td>
                                            <td
                                                className="px-4 py-3 hover:text-blue-400 hover:underline cursor-pointer transition"
                                                onClick={(e) => { e.stopPropagation(); handleCellClick('artist', song.artist); }}
                                                title={`Filter by artist: ${song.artist}`}
                                            >
                                                {song.artist}
                                            </td>
                                            <td
                                                className="px-4 py-3 hover:text-blue-400 hover:underline cursor-pointer transition"
                                                onClick={(e) => { e.stopPropagation(); handleCellClick('album', song.album); }}
                                                title={`Filter by album: ${song.album}`}
                                            >
                                                {song.album}
                                            </td>
                                            {columnVisibility.genre && (
                                                <td
                                                    className="px-4 py-3 hover:text-blue-400 hover:underline cursor-pointer transition"
                                                    onClick={(e) => { e.stopPropagation(); handleCellClick('genre', song.genre); }}
                                                    title={`Filter by genre: ${song.genre}`}
                                                >
                                                    {song.genre}
                                                </td>
                                            )}
                                            {columnVisibility.filePath && (
                                                <td
                                                    className="px-4 py-3 hover:text-blue-400 cursor-pointer transition max-w-[200px]"
                                                    onClick={(e) => {
                                                        e.stopPropagation();
                                                        handleCellClick('path', song.parentPath || directoryPath, song.filePath, song.scanSourceId);
                                                    }}
                                                    title={`Filter by path: ${song.parentPath || directoryPath}`}
                                                >
                                                    <div className="truncate text-xs font-mono text-gray-500 hover:text-blue-400">{song.parentPath || directoryPath}</div>
                                                </td>
                                            )}
                                            {columnVisibility.fileExt && (
                                                <td className="px-4 py-3 whitespace-nowrap" title={song.filePath || ''}>
                                                    {fileExtension ? (
                                                        <span
                                                            className={`inline-block px-1.5 py-0.5 rounded text-[11px] font-mono uppercase tracking-wide ${
                                                                isLossless(song.audioCodec, fileExtension)
                                                                    ? 'bg-emerald-500/15 text-emerald-300 border border-emerald-500/30'
                                                                    : 'bg-gray-800 text-gray-300 border border-gray-700'
                                                            }`}
                                                        >
                                                            {fileExtension}
                                                        </span>
                                                    ) : '—'}
                                                </td>
                                            )}
                                            {columnVisibility.audioQuality && (
                                                <td className="px-4 py-3 text-xs whitespace-nowrap" title={quality.tooltip}>
                                                    {quality.hasData ? (
                                                        <div className="flex flex-col gap-0.5">
                                                            <div className="flex items-center gap-1.5">
                                                                {quality.codec && <span className="text-gray-200 font-medium">{quality.codec}</span>}
                                                                {quality.bitrate && <span className="text-gray-400">{quality.bitrate}</span>}
                                                                {quality.lossless && (
                                                                    <span className="px-1 py-0.2 rounded bg-emerald-500/15 text-emerald-300 text-[10px] border border-emerald-500/30">
                                                                        无损
                                                                    </span>
                                                                )}
                                                            </div>
                                                            {quality.detail && (
                                                                <div className="text-[11px] text-gray-500">{quality.detail}</div>
                                                            )}
                                                        </div>
                                                    ) : (
                                                        <span className="text-gray-600">—</span>
                                                    )}
                                                </td>
                                            )}
                                            {columnVisibility.mbRating && (
                                                <td
                                                    className="px-4 py-3 text-xs whitespace-nowrap"
                                                    title={
                                                        song.mbRating != null
                                                            ? `★ ${song.mbRating.toFixed(1)} / 5.0 (${song.mbRatingCount ?? 0} 人评价)\n综合加权分: ${song.mbCommunityScore?.toFixed(1) ?? '—'}`
                                                            : (song.mbCommunityScore != null ? `综合加权分: ${song.mbCommunityScore.toFixed(1)}` : '暂无评分')
                                                    }
                                                >
                                                    {song.mbRating != null ? (
                                                        <span className="text-amber-400 font-medium">★ {song.mbRating.toFixed(1)}</span>
                                                    ) : '—'}
                                                    {song.mbRatingCount != null && song.mbRating != null && (
                                                        <span className="text-gray-400 text-[11px] ml-1">({song.mbRatingCount})</span>
                                                    )}
                                                </td>
                                            )}
                                            {columnVisibility.lastFm && (
                                                <td className="px-4 py-3 text-xs whitespace-nowrap" title={song.lastFmPlaycount != null ? `${formatCompact(song.lastFmListeners)} listeners · ${formatCompact(song.lastFmPlaycount)} plays` : 'No Last.fm score'}>
                                                    {song.lastFmPopularity != null ? <span className="text-amber-300">{song.lastFmPopularity.toFixed(1)}</span> : '—'}
                                                </td>
                                            )}
                                            {columnVisibility.status && (
                                                <td className="px-4 py-3">
                                                    <div className="flex items-center gap-2 whitespace-nowrap">
                                                        <button
                                                            onClick={(e) => { e.stopPropagation(); toggleLike(song.id); }}
                                                            className={`p-1 rounded transition ${isFavorite(song.id) ? 'text-pink-500' : 'text-gray-600 hover:text-pink-400'}`}
                                                            title={isFavorite(song.id) ? '取消收藏' : '收藏'}
                                                        >
                                                            <Heart size={16} fill={isFavorite(song.id) ? 'currentColor' : 'none'} />
                                                        </button>
                                                        {queue.some(item => item.id === song.id) && <span title="当前播放列表"><ListMusic size={15} className="text-blue-400" /></span>}
                                                        {!!song.playlists?.length && (
                                                            <span className="text-xs text-gray-500" title={song.playlists.map(p => p.name).join('、')}>
                                                                {song.playlists.length} 个歌单
                                                            </span>
                                                        )}
                                                    </div>
                                                </td>
                                            )}
                                            {columnVisibility.duration && (
                                                <td className="px-4 py-3">{song.duration && formatTime(song.duration)}</td>
                                            )}
                                        </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                        <div className="flex justify-center mt-6 gap-2">
                            <button disabled={page === 1} onClick={() => setPage(page - 1)} className="px-3 py-1 bg-gray-800 rounded disabled:opacity-50">Prev</button>
                            <span className="px-3 py-1 text-gray-400">Page {page} • {total} songs</span>
                            <button disabled={page * 50 >= total} onClick={() => setPage(page + 1)} className="px-3 py-1 bg-gray-800 rounded disabled:opacity-50">Next</button>
                        </div>
                    </div>
                )}

                {viewMode === 'group' && groupBy === 'directory' && (
                    <div className="bg-gray-900/30 rounded-lg p-4 min-h-[500px] border border-gray-800">
                        <DirectoryTree
                            onPlayFile={handlePlayDirectoryFile}
                            onPlayFolder={handlePlayFolder}
                            selectedPaths={selectedPaths}
                            selectedFileIds={selectedIds}
                            onTogglePath={toggleSelectPath}
                            onToggleFile={toggleSelect}
                        />
                    </div>
                )}

                {viewMode === 'group' && groupBy !== 'directory' && (
                    <div className="space-y-2">
                        {groups.map((group) => {
                            const isExpanded = !!expandedState[group.key];
                            return (
                                <div key={group.key} className="bg-gray-900 rounded-lg overflow-hidden border border-gray-800">
                                    <div
                                        className="p-4 flex items-center justify-between cursor-pointer hover:bg-gray-800 transition"
                                        onClick={() => {
                                            const nextState = !isExpanded;
                                            setExpandedState(prev => ({ ...prev, [group.key]: nextState }));
                                            if (nextState) fetchGroupContent(group.key);
                                        }}
                                    >
                                        <div className="flex items-center gap-3">
                                            {isExpanded ? <ChevronDown size={20} /> : <ChevronRight size={20} />}
                                            <span className="font-bold text-lg text-white">{group.key || 'Unknown'}</span>
                                            <span className="text-sm text-gray-500 bg-gray-950 px-2 py-0.5 rounded-full">{group.count} songs</span>
                                        </div>
                                        <button
                                            onClick={(e) => { e.stopPropagation(); handlePlayGroup(group.key); }}
                                            className="p-2 hover:bg-gray-700 rounded-full text-blue-400"
                                            title="Play Group"
                                        >
                                            <Play size={20} fill="currentColor" />
                                        </button>
                                    </div>

                                    {isExpanded && (
                                        <div className="bg-black/50 border-t border-gray-800">
                                            {expandedGroups[group.key] ? (
                                                <table className="w-full text-left text-sm text-gray-400">
                                                    <tbody className="divide-y divide-gray-800/50">
                                                        {expandedGroups[group.key].map(song => (
                                                            <tr key={song.id} className="hover:bg-gray-800/30 group cursor-pointer" onDoubleClick={() => handlePlay(song)}>
                                                                <td className="px-8 py-2 w-12"><Music size={14} className="group-hover:text-blue-400" /></td>
                                                                <td className="px-4 py-2 text-white">{song.title}</td>
                                                                <td className="px-4 py-2">{song.album}</td>
                                                                <td className="px-4 py-2 text-right">{formatTime(song.duration)}</td>
                                                            </tr>
                                                        ))}
                                                    </tbody>
                                                </table>
                                            ) : (
                                                <div className="p-4 text-center text-gray-500">Loading...</div>
                                            )}
                                        </div>
                                    )}
                                </div>
                            );
                        })}
                    </div>
                )}

                {viewMode === 'directory' && (
                    <div className="bg-gray-900/30 rounded-lg p-4 min-h-[500px] border border-gray-800">
                        <DirectoryTree
                            onPlayFile={handlePlayDirectoryFile}
                            onPlayFolder={handlePlayFolder}
                            selectedPaths={selectedPaths}
                            selectedFileIds={selectedIds}
                            onTogglePath={toggleSelectPath}
                            onToggleFile={toggleSelect}
                        />
                    </div>
                )}
            </div>

            {/* Add to Playlist Modal */}
            <AddToPlaylistModal
                isOpen={showAddToPlaylist}
                onClose={() => setShowAddToPlaylist(false)}
                songIds={resolvedIds}
                defaultNewPlaylistName={defaultPlaylistName}
            />

            {/* File Manager Modal */}
            {showFileManager && (
                <FileManager onClose={() => setShowFileManager(false)} />
            )}
        </div>
    );

}
