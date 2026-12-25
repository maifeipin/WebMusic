import { useCallback, useEffect, useMemo, useState } from 'react';
import {
    Search,
    Play,
    Film,
    Music,
    Inbox,
    Layers,
    Compass,
    X,
    Plus,
    Pin,
    Ban,
    AlertTriangle,
    RotateCcw,
    SlidersHorizontal,
    BookmarkPlus,
    CheckCircle2,
} from 'lucide-react';
import { usePlayer, type Song } from '../context/PlayerContext';
import { useAuth } from '../context/AuthContext';
import { createStreamTicket } from '../services/api';
import { Pagination } from './Pagination';
import { TaxonomyTreeSidebar } from './TaxonomyTreeSidebar';
import { VirtualCollectionsPanel } from './VirtualCollectionsPanel';
import {
    attachTaxonomyNode,
    createVirtualCollection,
    detachTaxonomyNode,
    executeVirtualCollection,
    extractApiErrorMessage,
    getBestPlayableFile,
    getTaxonomyNodes,
    getZeroMissInbox,
    parseJsonNumberArray,
    searchCatalog,
    toPlayableSong,
    updateVirtualCollection,
    type CatalogMediaItemDto,
    type MediaCatalogSearchRequest,
    type TaxonomyNodeDto,
    type VirtualCollectionDto,
} from '../services/catalog';

type ExplorerTab = 'search' | 'virtual' | 'inbox';

const CONTENT_KINDS = ['Music', 'MusicVideo', 'Audiobook', 'Lecture', 'Video'];
const PERSON_ROLES = ['Singer', 'Featured', 'Composer', 'Speaker', 'Narrator', 'Author'];

export function CatalogExplorer() {
    const { playSong, playQueue } = usePlayer();
    const { isAuthenticated, authType } = useAuth();
    const [legacyVideoTicket, setLegacyVideoTicket] = useState<{ fileId: number; ticket: string } | null>(null);

    const [activeTab, setActiveTab] = useState<ExplorerTab>('search');

    // Taxonomy tree state
    const [taxonomyNodes, setTaxonomyNodes] = useState<TaxonomyNodeDto[]>([]);
    const [selectedTaxonomyIds, setSelectedTaxonomyIds] = useState<number[]>([]);
    const [includeSubtree, setIncludeSubtree] = useState(true);

    // Search filter state
    const [query, setQuery] = useState('');
    const [person, setPerson] = useState('');
    const [personId, setPersonId] = useState<number | undefined>(undefined);
    const [personRole, setPersonRole] = useState('');
    const [collection, setCollection] = useState('');
    const [collectionId, setCollectionId] = useState<number | undefined>(undefined);
    const [mediaType, setMediaType] = useState('All');
    const [contentKind, setContentKind] = useState('');
    const [region, setRegion] = useState('');
    const [language, setLanguage] = useState('');
    const [tagNamespace, setTagNamespace] = useState('');
    const [tagKey, setTagKey] = useState('');
    const [tagMin, setTagMin] = useState('');
    const [tagMax, setTagMax] = useState('');
    const [onlyOnline, setOnlyOnline] = useState(true);
    const [sortBy, setSortBy] = useState('title');
    const [sortDirection, setSortDirection] = useState<'asc' | 'desc'>('asc');
    const [showAdvancedFilters, setShowAdvancedFilters] = useState(true);

    // Virtual collection state
    const [activeVirtualCollection, setActiveVirtualCollection] = useState<VirtualCollectionDto | null>(null);
    const [quickSaveOpen, setQuickSaveOpen] = useState(false);
    const [quickSaveName, setQuickSaveName] = useState('');
    const [quickSaveStatus, setQuickSaveStatus] = useState<string | null>(null);

    // Results state
    const [items, setItems] = useState<CatalogMediaItemDto[]>([]);
    const [total, setTotal] = useState(0);
    const [page, setPage] = useState(1);
    const [pageSize, setPageSize] = useState(50);
    const [loading, setLoading] = useState(false);
    const [error, setError] = useState<string | null>(null);

    // Inline tag attachment state
    const [taggingItemId, setTaggingItemId] = useState<number | null>(null);
    const [nodeToAttach, setNodeToAttach] = useState<number | ''>('');

    // Video preview modal state
    const [videoPreview, setVideoPreview] = useState<{ title: string; fileId: number } | null>(null);

    // In legacy JWT dev mode, <video> cannot attach Authorization headers, so mint a single-media stream_ticket.
    useEffect(() => {
        if (!videoPreview || !isAuthenticated || authType !== 'legacy_jwt') {
            setLegacyVideoTicket(null);
            return;
        }
        let cancelled = false;
        createStreamTicket(videoPreview.fileId)
            .then((res) => {
                if (!cancelled) setLegacyVideoTicket({ fileId: videoPreview.fileId, ticket: res.ticket });
            })
            .catch((err) => console.error('Failed to acquire legacy video stream ticket', err));
        return () => { cancelled = true; };
    }, [videoPreview?.fileId, isAuthenticated, authType]);

    const loadTaxonomy = useCallback(async () => {
        try {
            const list = await getTaxonomyNodes();
            setTaxonomyNodes(list);
        } catch (err) {
            console.error('Failed to load taxonomy nodes', err);
        }
    }, []);

    useEffect(() => {
        loadTaxonomy();
    }, [loadTaxonomy]);

    const currentSearchRequest = useMemo<MediaCatalogSearchRequest>(() => {
        const req: MediaCatalogSearchRequest = {
            onlyOnline,
            sortBy,
            sortDirection,
            page,
            pageSize,
        };
        if (query.trim()) req.query = query.trim();
        if (personId !== undefined) req.personId = personId;
        else if (person.trim()) req.person = person.trim();
        if (personRole) req.personRole = personRole;
        if (collectionId !== undefined) req.collectionId = collectionId;
        else if (collection.trim()) req.collection = collection.trim();
        if (mediaType && mediaType !== 'All') req.mediaType = mediaType;
        if (contentKind) req.contentKind = contentKind;
        if (region.trim()) req.region = region.trim();
        if (language.trim()) req.language = language.trim();

        if (selectedTaxonomyIds.length > 0) {
            if (includeSubtree) {
                req.taxonomyNodeIds = selectedTaxonomyIds;
            } else {
                req.taxonomies = selectedTaxonomyIds.map(id => ({
                    nodeId: id,
                    includeSubtree: false,
                }));
            }
        }

        if (tagKey.trim()) {
            const minNum = tagMin.trim() !== '' ? Number(tagMin) : undefined;
            const maxNum = tagMax.trim() !== '' ? Number(tagMax) : undefined;
            req.tagRanges = [
                {
                    namespace: tagNamespace.trim() || undefined,
                    key: tagKey.trim(),
                    minValue: minNum !== undefined && !Number.isNaN(minNum) ? minNum : undefined,
                    maxValue: maxNum !== undefined && !Number.isNaN(maxNum) ? maxNum : undefined,
                },
            ];
        }

        return req;
    }, [
        query,
        person,
        personId,
        personRole,
        collection,
        collectionId,
        mediaType,
        contentKind,
        region,
        language,
        selectedTaxonomyIds,
        includeSubtree,
        tagNamespace,
        tagKey,
        tagMin,
        tagMax,
        onlyOnline,
        sortBy,
        sortDirection,
        page,
        pageSize,
    ]);

    const activeVirtualCollectionId = activeVirtualCollection?.id;

    const fetchResults = useCallback(async () => {
        setLoading(true);
        setError(null);
        try {
            if (activeTab === 'inbox') {
                const res = await getZeroMissInbox(page, pageSize, onlyOnline);
                setItems(res.items);
                setTotal(res.total);
            } else if (activeTab === 'virtual') {
                if (!activeVirtualCollectionId) {
                    setItems([]);
                    setTotal(0);
                    return;
                }
                const res = await executeVirtualCollection(activeVirtualCollectionId, page, pageSize);
                setActiveVirtualCollection(res.collection);
                setItems(res.items);
                setTotal(res.total);
            } else {
                const res = await searchCatalog(currentSearchRequest);
                setItems(res.items);
                setTotal(res.total);
            }
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Failed to query catalog'));
        } finally {
            setLoading(false);
        }
    }, [activeTab, activeVirtualCollectionId, currentSearchRequest, onlyOnline, page, pageSize]);

    useEffect(() => {
        fetchResults();
    }, [fetchResults]);

    const handleToggleTaxonomyNode = (node: TaxonomyNodeDto) => {
        setActiveTab('search');
        setPage(1);
        setSelectedTaxonomyIds(prev =>
            prev.includes(node.id) ? prev.filter(id => id !== node.id) : [...prev, node.id]
        );
    };

    const handleResetFilters = () => {
        setQuery('');
        setPerson('');
        setPersonId(undefined);
        setPersonRole('');
        setCollection('');
        setCollectionId(undefined);
        setMediaType('All');
        setContentKind('');
        setRegion('');
        setLanguage('');
        setSelectedTaxonomyIds([]);
        setTagNamespace('');
        setTagKey('');
        setTagMin('');
        setTagMax('');
        setOnlyOnline(true);
        setSortBy('title');
        setSortDirection('asc');
        setPage(1);
    };

    const handlePlayItem = (item: CatalogMediaItemDto) => {
        const bestFile = getBestPlayableFile(item);
        if (!bestFile) return;

        if (item.mediaType.toLowerCase() === 'video' || bestFile.mediaType.toLowerCase() === 'video') {
            setVideoPreview({ title: item.canonicalTitle, fileId: bestFile.id });
            return;
        }

        const song = toPlayableSong(item);
        if (song) playSong(song);
    };

    const handlePlayAllPage = () => {
        const playable = items
            .filter(i => i.mediaType.toLowerCase() !== 'video')
            .map(toPlayableSong)
            .filter((s): s is Song => s !== null);
        if (playable.length > 0) {
            playQueue(playable, 0);
        }
    };

    const handleAttachNode = async (mediaItemId: number) => {
        if (nodeToAttach === '') return;
        try {
            await attachTaxonomyNode(mediaItemId, Number(nodeToAttach), 'Manual');
            setTaggingItemId(null);
            setNodeToAttach('');
            await fetchResults();
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Failed to attach taxonomy node'));
        }
    };

    const handleDetachNode = async (mediaItemId: number, taxonomyNodeId: number) => {
        try {
            await detachTaxonomyNode(mediaItemId, taxonomyNodeId);
            await fetchResults();
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Failed to detach taxonomy node'));
        }
    };

    const handlePinToggle = async (itemId: number) => {
        if (!activeVirtualCollection) return;
        const pinned = parseJsonNumberArray(activeVirtualCollection.pinnedItemIdsJson);
        const nextPinned = pinned.includes(itemId)
            ? pinned.filter(id => id !== itemId)
            : [...pinned, itemId];
        const excluded = parseJsonNumberArray(activeVirtualCollection.excludedItemIdsJson).filter(
            id => id !== itemId
        );
        const updated = await updateVirtualCollection(activeVirtualCollection.id, {
            name: activeVirtualCollection.name,
            description: activeVirtualCollection.description || undefined,
            pinnedItemIds: nextPinned,
            excludedItemIds: excluded,
        });
        setActiveVirtualCollection(updated);
        await fetchResults();
    };

    const handleExcludeItem = async (itemId: number) => {
        if (!activeVirtualCollection) return;
        const excluded = parseJsonNumberArray(activeVirtualCollection.excludedItemIdsJson);
        const nextExcluded = excluded.includes(itemId) ? excluded : [...excluded, itemId];
        const pinned = parseJsonNumberArray(activeVirtualCollection.pinnedItemIdsJson).filter(
            id => id !== itemId
        );
        const updated = await updateVirtualCollection(activeVirtualCollection.id, {
            name: activeVirtualCollection.name,
            description: activeVirtualCollection.description || undefined,
            pinnedItemIds: pinned,
            excludedItemIds: nextExcluded,
        });
        setActiveVirtualCollection(updated);
        await fetchResults();
    };

    const handleQuickSaveVirtualView = async (e: React.FormEvent) => {
        e.preventDefault();
        if (!quickSaveName.trim()) return;
        const cleanRule: MediaCatalogSearchRequest = { ...currentSearchRequest };
        delete cleanRule.page;
        delete cleanRule.pageSize;
        try {
            const created = await createVirtualCollection({
                name: quickSaveName.trim(),
                filterRule: cleanRule,
            });
            setQuickSaveOpen(false);
            setQuickSaveName('');
            setQuickSaveStatus(`Saved "${created.name}"`);
            setTimeout(() => setQuickSaveStatus(null), 3000);
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Failed to save virtual view'));
        }
    };

    const formatDuration = (ms?: number | null) => {
        if (!ms || ms <= 0) return '—';
        const totalSec = Math.round(ms / 1000);
        const m = Math.floor(totalSec / 60);
        const s = totalSec % 60;
        return `${m}:${s.toString().padStart(2, '0')}`;
    };

    const pinnedSet = useMemo(
        () => new Set(parseJsonNumberArray(activeVirtualCollection?.pinnedItemIdsJson)),
        [activeVirtualCollection]
    );

    const selectedNodesList = useMemo(
        () => taxonomyNodes.filter(n => selectedTaxonomyIds.includes(n.id)),
        [taxonomyNodes, selectedTaxonomyIds]
    );

    return (
        <div className="flex flex-col h-full bg-black text-white p-6 md:p-8 pb-32 overflow-y-auto space-y-6">
            {/* Header & Mode Switcher */}
            <header className="flex flex-col lg:flex-row lg:items-center justify-between gap-4">
                <div>
                    <div className="flex items-center gap-3">
                        <Compass size={28} className="text-blue-500" />
                        <h1 className="text-2xl md:text-3xl font-bold tracking-tight">Media Catalog</h1>
                    </div>
                    <p className="text-sm text-gray-400 mt-1">
                        Orthogonal multi-dimensional classification, virtual smart views & Zero-Miss Inbox
                    </p>
                </div>

                <div className="flex flex-wrap items-center gap-2">
                    <div className="bg-gray-900 border border-gray-800 rounded-xl p-1 flex items-center gap-1">
                        <button
                            type="button"
                            onClick={() => {
                                setActiveTab('search');
                                setPage(1);
                            }}
                            className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium transition ${
                                activeTab === 'search'
                                    ? 'bg-blue-600 text-white'
                                    : 'text-gray-400 hover:text-white'
                            }`}
                        >
                            <Search size={14} />
                            Catalog Search
                        </button>
                        <button
                            type="button"
                            onClick={() => {
                                setActiveTab('virtual');
                                setPage(1);
                            }}
                            className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium transition ${
                                activeTab === 'virtual'
                                    ? 'bg-purple-600 text-white'
                                    : 'text-gray-400 hover:text-white'
                            }`}
                        >
                            <Layers size={14} />
                            Virtual Views
                        </button>
                        <button
                            type="button"
                            onClick={() => {
                                setActiveTab('inbox');
                                setPage(1);
                            }}
                            className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium transition ${
                                activeTab === 'inbox'
                                    ? 'bg-amber-600 text-white'
                                    : 'text-gray-400 hover:text-white'
                            }`}
                        >
                            <Inbox size={14} />
                            Zero-Miss Inbox
                        </button>
                    </div>

                    {items.some(i => i.mediaType.toLowerCase() !== 'video' && getBestPlayableFile(i)) && (
                        <button
                            type="button"
                            onClick={handlePlayAllPage}
                            className="flex items-center gap-1.5 px-3.5 py-2 rounded-xl bg-green-600 hover:bg-green-500 text-white text-xs font-semibold transition"
                        >
                            <Play size={14} fill="currentColor" />
                            Play Audio Page
                        </button>
                    )}
                </div>
            </header>

            {/* Virtual Views Panel */}
            {activeTab === 'virtual' && (
                <VirtualCollectionsPanel
                    currentSearchRequest={currentSearchRequest}
                    activeCollectionId={activeVirtualCollection?.id ?? null}
                    onSelectCollection={(vc) => {
                        setActiveVirtualCollection(vc);
                        setPage(1);
                    }}
                />
            )}

            {/* Zero-Miss Inbox Banner */}
            {activeTab === 'inbox' && (
                <div className="bg-amber-950/30 border border-amber-800/50 rounded-2xl p-4 flex flex-wrap items-center justify-between gap-3">
                    <div className="flex items-center gap-3">
                        <AlertTriangle size={20} className="text-amber-400 flex-shrink-0" />
                        <div>
                            <h2 className="text-sm font-semibold text-amber-200">Zero-Miss Classification Inbox</h2>
                            <p className="text-xs text-amber-300/80">
                                MediaItems missing a Person or missing a primary Topic / Genre taxonomy node appear here automatically.
                            </p>
                        </div>
                    </div>
                    <label className="flex items-center gap-2 text-xs text-gray-300 cursor-pointer">
                        <input
                            type="checkbox"
                            checked={onlyOnline}
                            onChange={(e) => {
                                setOnlyOnline(e.target.checked);
                                setPage(1);
                            }}
                            className="rounded border-gray-700 bg-gray-900 text-amber-500"
                        />
                        Only Online Files
                    </label>
                </div>
            )}

            {/* Main Grid: Taxonomy Tree Sidebar + Filter/Results */}
            <div className="grid grid-cols-1 lg:grid-cols-12 gap-6 items-start">
                <div className="lg:col-span-3">
                    <TaxonomyTreeSidebar
                        nodes={taxonomyNodes}
                        selectedNodeIds={selectedTaxonomyIds}
                        includeSubtree={includeSubtree}
                        onToggleIncludeSubtree={(val) => {
                            setIncludeSubtree(val);
                            setPage(1);
                        }}
                        onToggleNode={handleToggleTaxonomyNode}
                        onClearSelection={() => {
                            setSelectedTaxonomyIds([]);
                            setPage(1);
                        }}
                        onNodesChanged={loadTaxonomy}
                    />
                </div>

                <div className="lg:col-span-9 space-y-4">
                    {/* Multi-Dimensional Filter Bar */}
                    {activeTab === 'search' && (
                        <div className="bg-gray-900 border border-gray-800 rounded-2xl p-4 space-y-3">
                            <div className="flex flex-wrap items-center gap-2">
                                <div className="relative flex-1 min-w-[220px]">
                                    <Search size={16} className="absolute left-3 top-2.5 text-gray-500" />
                                    <input
                                        type="text"
                                        value={query}
                                        onChange={(e) => {
                                            setQuery(e.target.value);
                                            setPage(1);
                                        }}
                                        placeholder="Search title, person (+ aliases), or collection..."
                                        className="w-full bg-gray-950 border border-gray-800 rounded-xl pl-9 pr-3 py-2 text-sm text-white focus:outline-none focus:border-blue-500"
                                    />
                                </div>

                                <div className="flex items-center bg-gray-950 border border-gray-800 rounded-xl p-0.5 text-xs">
                                    {['All', 'Audio', 'Video'].map(mt => (
                                        <button
                                            key={mt}
                                            type="button"
                                            onClick={() => {
                                                setMediaType(mt);
                                                setPage(1);
                                            }}
                                            className={`px-3 py-1.5 rounded-lg font-medium transition ${
                                                mediaType === mt
                                                    ? 'bg-blue-600 text-white'
                                                    : 'text-gray-400 hover:text-white'
                                            }`}
                                        >
                                            {mt}
                                        </button>
                                    ))}
                                </div>

                                <button
                                    type="button"
                                    onClick={() => setShowAdvancedFilters(!showAdvancedFilters)}
                                    className={`flex items-center gap-1.5 px-3 py-2 rounded-xl border text-xs font-medium transition ${
                                        showAdvancedFilters
                                            ? 'bg-gray-800 border-gray-700 text-white'
                                            : 'bg-gray-950 border-gray-800 text-gray-400 hover:text-white'
                                    }`}
                                >
                                    <SlidersHorizontal size={14} />
                                    Dimensions
                                </button>

                                <button
                                    type="button"
                                    onClick={() => setQuickSaveOpen(!quickSaveOpen)}
                                    className="flex items-center gap-1.5 px-3 py-2 rounded-xl bg-purple-600/20 border border-purple-500/40 text-purple-300 hover:bg-purple-600/30 text-xs font-medium transition"
                                >
                                    <BookmarkPlus size={14} />
                                    Save View
                                </button>

                                <button
                                    type="button"
                                    onClick={handleResetFilters}
                                    className="flex items-center gap-1 px-2.5 py-2 rounded-xl bg-gray-950 border border-gray-800 text-gray-400 hover:text-white text-xs transition"
                                    title="Reset all filters"
                                >
                                    <RotateCcw size={14} />
                                </button>
                            </div>

                            {quickSaveStatus && (
                                <div className="flex items-center gap-1.5 text-xs text-green-400">
                                    <CheckCircle2 size={14} /> {quickSaveStatus}
                                </div>
                            )}

                            {quickSaveOpen && (
                                <form onSubmit={handleQuickSaveVirtualView} className="flex items-center gap-2 bg-gray-950 border border-purple-800/50 rounded-xl p-2.5">
                                    <input
                                        type="text"
                                        value={quickSaveName}
                                        onChange={(e) => setQuickSaveName(e.target.value)}
                                        placeholder="Virtual collection name (e.g. 傅佩荣视频课)"
                                        className="flex-1 bg-gray-900 border border-gray-800 rounded-lg px-3 py-1.5 text-xs text-white focus:outline-none focus:border-purple-500"
                                        required
                                    />
                                    <button
                                        type="submit"
                                        className="px-3 py-1.5 rounded-lg bg-purple-600 hover:bg-purple-500 text-xs font-medium text-white"
                                    >
                                        Save
                                    </button>
                                    <button
                                        type="button"
                                        onClick={() => setQuickSaveOpen(false)}
                                        className="p-1.5 text-gray-400 hover:text-white"
                                    >
                                        <X size={14} />
                                    </button>
                                </form>
                            )}

                            {showAdvancedFilters && (
                                <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-2.5 pt-2 border-t border-gray-800/80">
                                    {/* Person + Role */}
                                    <div className="flex gap-1.5">
                                        <input
                                            type="text"
                                            value={person}
                                            onChange={(e) => {
                                                setPerson(e.target.value);
                                                setPersonId(undefined);
                                                setPage(1);
                                            }}
                                            placeholder="Person / Speaker (alias ok)"
                                            className="flex-1 min-w-0 bg-gray-950 border border-gray-800 rounded-lg px-2.5 py-1.5 text-xs text-white focus:outline-none focus:border-blue-500"
                                        />
                                        <select
                                            value={personRole}
                                            onChange={(e) => {
                                                setPersonRole(e.target.value);
                                                setPage(1);
                                            }}
                                            className="bg-gray-950 border border-gray-800 rounded-lg px-2 py-1.5 text-xs text-gray-300 focus:outline-none focus:border-blue-500"
                                        >
                                            <option value="">Any Role</option>
                                            {PERSON_ROLES.map(r => (
                                                <option key={r} value={r}>{r}</option>
                                            ))}
                                        </select>
                                    </div>

                                    {/* Collection */}
                                    <input
                                        type="text"
                                        value={collection}
                                        onChange={(e) => {
                                            setCollection(e.target.value);
                                            setCollectionId(undefined);
                                            setPage(1);
                                        }}
                                        placeholder="Collection / Album / Course"
                                        className="bg-gray-950 border border-gray-800 rounded-lg px-2.5 py-1.5 text-xs text-white focus:outline-none focus:border-blue-500"
                                    />

                                    {/* ContentKind */}
                                    <select
                                        value={contentKind}
                                        onChange={(e) => {
                                            setContentKind(e.target.value);
                                            setPage(1);
                                        }}
                                        className="bg-gray-950 border border-gray-800 rounded-lg px-2.5 py-1.5 text-xs text-gray-200 focus:outline-none focus:border-blue-500"
                                    >
                                        <option value="">All Content Kinds</option>
                                        {CONTENT_KINDS.map(k => (
                                            <option key={k} value={k}>{k}</option>
                                        ))}
                                    </select>

                                    {/* Region & Language */}
                                    <div className="grid grid-cols-2 gap-1.5">
                                        <input
                                            type="text"
                                            value={region}
                                            onChange={(e) => {
                                                setRegion(e.target.value);
                                                setPage(1);
                                            }}
                                            placeholder="Region (e.g. 欧美)"
                                            className="bg-gray-950 border border-gray-800 rounded-lg px-2.5 py-1.5 text-xs text-white focus:outline-none focus:border-blue-500"
                                        />
                                        <input
                                            type="text"
                                            value={language}
                                            onChange={(e) => {
                                                setLanguage(e.target.value);
                                                setPage(1);
                                            }}
                                            placeholder="Language"
                                            className="bg-gray-950 border border-gray-800 rounded-lg px-2.5 py-1.5 text-xs text-white focus:outline-none focus:border-blue-500"
                                        />
                                    </div>

                                    {/* MediaTag Numeric Range */}
                                    <div className="sm:col-span-2 grid grid-cols-4 gap-1.5">
                                        <input
                                            type="text"
                                            value={tagNamespace}
                                            onChange={(e) => {
                                                setTagNamespace(e.target.value);
                                                setPage(1);
                                            }}
                                            placeholder="Tag NS (rating)"
                                            className="bg-gray-950 border border-gray-800 rounded-lg px-2 py-1.5 text-xs text-white focus:outline-none focus:border-blue-500"
                                        />
                                        <input
                                            type="text"
                                            value={tagKey}
                                            onChange={(e) => {
                                                setTagKey(e.target.value);
                                                setPage(1);
                                            }}
                                            placeholder="Tag Key (score)"
                                            className="bg-gray-950 border border-gray-800 rounded-lg px-2 py-1.5 text-xs text-white focus:outline-none focus:border-blue-500"
                                        />
                                        <input
                                            type="number"
                                            step="0.1"
                                            value={tagMin}
                                            onChange={(e) => {
                                                setTagMin(e.target.value);
                                                setPage(1);
                                            }}
                                            placeholder="Min >= 8.5"
                                            className="bg-gray-950 border border-gray-800 rounded-lg px-2 py-1.5 text-xs text-white focus:outline-none focus:border-blue-500"
                                        />
                                        <input
                                            type="number"
                                            step="0.1"
                                            value={tagMax}
                                            onChange={(e) => {
                                                setTagMax(e.target.value);
                                                setPage(1);
                                            }}
                                            placeholder="Max"
                                            className="bg-gray-950 border border-gray-800 rounded-lg px-2 py-1.5 text-xs text-white focus:outline-none focus:border-blue-500"
                                        />
                                    </div>

                                    {/* Sort & OnlyOnline */}
                                    <div className="sm:col-span-2 flex items-center justify-between gap-2">
                                        <div className="flex items-center gap-1.5">
                                            <select
                                                value={sortBy}
                                                onChange={(e) => {
                                                    setSortBy(e.target.value);
                                                    setPage(1);
                                                }}
                                                className="bg-gray-950 border border-gray-800 rounded-lg px-2.5 py-1.5 text-xs text-gray-200 focus:outline-none focus:border-blue-500"
                                            >
                                                <option value="title">Sort: Title</option>
                                                <option value="episode">Sort: Episode / Track</option>
                                                <option value="year">Sort: Release Year</option>
                                                <option value="duration">Sort: Duration</option>
                                                <option value="createdAt">Sort: Added</option>
                                            </select>
                                            <button
                                                type="button"
                                                onClick={() => setSortDirection(d => (d === 'asc' ? 'desc' : 'asc'))}
                                                className="px-2.5 py-1.5 rounded-lg bg-gray-950 border border-gray-800 text-xs text-gray-300 hover:text-white"
                                            >
                                                {sortDirection.toUpperCase()}
                                            </button>
                                        </div>

                                        <label className="flex items-center gap-1.5 text-xs text-gray-300 cursor-pointer select-none">
                                            <input
                                                type="checkbox"
                                                checked={onlyOnline}
                                                onChange={(e) => {
                                                    setOnlyOnline(e.target.checked);
                                                    setPage(1);
                                                }}
                                                className="rounded border-gray-700 bg-gray-950 text-blue-500"
                                            />
                                            Only Online
                                        </label>
                                    </div>
                                </div>
                            )}

                            {/* Active Filter Pills */}
                            {(selectedNodesList.length > 0 || personId !== undefined || collectionId !== undefined) && (
                                <div className="flex flex-wrap items-center gap-1.5 pt-1">
                                    {personId !== undefined && (
                                        <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full bg-emerald-950/60 border border-emerald-700/50 text-emerald-300 text-xs">
                                            Person: {person || `#${personId}`}
                                            <button
                                                type="button"
                                                onClick={() => {
                                                    setPersonId(undefined);
                                                    setPerson('');
                                                    setPage(1);
                                                }}
                                            >
                                                <X size={12} />
                                            </button>
                                        </span>
                                    )}
                                    {collectionId !== undefined && (
                                        <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full bg-indigo-950/60 border border-indigo-700/50 text-indigo-300 text-xs">
                                            Collection: {collection || `#${collectionId}`}
                                            <button
                                                type="button"
                                                onClick={() => {
                                                    setCollectionId(undefined);
                                                    setCollection('');
                                                    setPage(1);
                                                }}
                                            >
                                                <X size={12} />
                                            </button>
                                        </span>
                                    )}
                                    {selectedNodesList.map(n => (
                                        <span
                                            key={n.id}
                                            className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full bg-blue-950/60 border border-blue-700/50 text-blue-300 text-xs"
                                        >
                                            {n.dimension}: {n.name}
                                            {includeSubtree ? ' (+subtree)' : ''}
                                            <button type="button" onClick={() => handleToggleTaxonomyNode(n)}>
                                                <X size={12} />
                                            </button>
                                        </span>
                                    ))}
                                </div>
                            )}
                        </div>
                    )}

                    {error && (
                        <div className="bg-red-950/40 border border-red-900/60 text-red-300 text-sm rounded-xl p-3">
                            {error}
                        </div>
                    )}

                    {/* Results Container */}
                    <div className="bg-gray-900 border border-gray-800 rounded-2xl overflow-hidden">
                        <div className="px-4 py-3 border-b border-gray-800 flex items-center justify-between text-xs text-gray-400">
                            <span>
                                {activeTab === 'virtual' && activeVirtualCollection
                                    ? `Smart View: ${activeVirtualCollection.name} — ${total} items`
                                    : `${total} media items`}
                            </span>
                            {loading && <span className="text-blue-400">Loading...</span>}
                        </div>

                        {items.length === 0 ? (
                            <div className="p-12 text-center text-sm text-gray-500">
                                {loading
                                    ? 'Querying catalog...'
                                    : activeTab === 'virtual' && !activeVirtualCollection
                                        ? 'Select a Virtual Collection above to execute its dynamic rule.'
                                        : 'No matching MediaItems found.'}
                            </div>
                        ) : (
                            <div className="divide-y divide-gray-800/80">
                                {items.map(item => {
                                    const bestFile = getBestPlayableFile(item);
                                    const isVideo = item.mediaType.toLowerCase() === 'video';
                                    const isPinned = pinnedSet.has(item.id);

                                    return (
                                        <div
                                            key={item.id}
                                            className="p-4 hover:bg-gray-800/40 transition flex flex-col gap-2.5"
                                        >
                                            <div className="flex items-start justify-between gap-3">
                                                <div className="flex items-start gap-3 min-w-0 flex-1">
                                                    <button
                                                        type="button"
                                                        onClick={() => handlePlayItem(item)}
                                                        disabled={!bestFile}
                                                        className={`mt-0.5 p-2.5 rounded-xl flex-shrink-0 transition ${
                                                            bestFile
                                                                ? isVideo
                                                                    ? 'bg-purple-600/20 text-purple-400 hover:bg-purple-600 hover:text-white'
                                                                    : 'bg-blue-600/20 text-blue-400 hover:bg-blue-600 hover:text-white'
                                                                : 'bg-gray-800 text-gray-600 cursor-not-allowed'
                                                        }`}
                                                        title={bestFile ? (isVideo ? 'Play Video' : 'Play Audio') : 'No playable file'}
                                                    >
                                                        {isVideo ? <Film size={16} /> : <Play size={16} fill="currentColor" />}
                                                    </button>

                                                    <div className="min-w-0 flex-1">
                                                        <div className="flex flex-wrap items-center gap-2">
                                                            <span className="font-semibold text-white text-sm truncate">
                                                                {item.canonicalTitle}
                                                            </span>
                                                            <span className="text-[10px] px-1.5 py-0.5 rounded bg-gray-800 text-gray-300 uppercase">
                                                                {item.mediaType}
                                                            </span>
                                                            <span className="text-[10px] px-1.5 py-0.5 rounded bg-blue-950/70 border border-blue-800/50 text-blue-300">
                                                                {item.contentKind}
                                                            </span>
                                                            {item.trackOrEpisodeNumber != null && (
                                                                <span className="text-[11px] text-gray-400">
                                                                    #{item.trackOrEpisodeNumber}
                                                                </span>
                                                            )}
                                                            {item.releaseYear != null && (
                                                                <span className="text-[11px] text-gray-500">
                                                                    {item.releaseYear}
                                                                </span>
                                                            )}
                                                            <span className="text-[11px] text-gray-500">
                                                                {formatDuration(item.durationMs)}
                                                            </span>
                                                        </div>

                                                        {/* People & Collection Row */}
                                                        <div className="flex flex-wrap items-center gap-2 mt-1.5 text-xs">
                                                            {item.people.map(p => (
                                                                <button
                                                                    key={`${p.id}-${p.role}`}
                                                                    type="button"
                                                                    onClick={() => {
                                                                        setActiveTab('search');
                                                                        setPersonId(p.id);
                                                                        setPerson(p.name);
                                                                        setPage(1);
                                                                    }}
                                                                    className="px-2 py-0.5 rounded-md bg-emerald-950/50 border border-emerald-800/40 text-emerald-300 hover:bg-emerald-900/60 transition"
                                                                    title={`Filter by ${p.name} (${p.role})`}
                                                                >
                                                                    {p.name} <span className="text-emerald-500/80">· {p.role}</span>
                                                                </button>
                                                            ))}

                                                            {item.collectionTitle && (
                                                                <button
                                                                    type="button"
                                                                    onClick={() => {
                                                                        if (item.collectionId) {
                                                                            setActiveTab('search');
                                                                            setCollectionId(item.collectionId);
                                                                            setCollection(item.collectionTitle || '');
                                                                            setPage(1);
                                                                        }
                                                                    }}
                                                                    className="px-2 py-0.5 rounded-md bg-indigo-950/50 border border-indigo-800/40 text-indigo-300 hover:bg-indigo-900/60 transition"
                                                                >
                                                                    {item.collectionType ? `${item.collectionType}: ` : ''}
                                                                    {item.collectionTitle}
                                                                </button>
                                                            )}

                                                            {item.missingPerson && (
                                                                <span className="px-2 py-0.5 rounded-md bg-amber-950/60 border border-amber-800/50 text-amber-300">
                                                                    Missing Person
                                                                </span>
                                                            )}
                                                            {item.missingPrimaryTaxonomy && (
                                                                <span className="px-2 py-0.5 rounded-md bg-rose-950/60 border border-rose-800/50 text-rose-300">
                                                                    Missing Topic/Genre
                                                                </span>
                                                            )}
                                                        </div>

                                                        {/* Taxonomies & Tags Row */}
                                                        <div className="flex flex-wrap items-center gap-1.5 mt-2">
                                                            {item.taxonomies.map(t => (
                                                                <span
                                                                    key={t.id}
                                                                    className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full bg-gray-800 text-gray-200 text-[11px]"
                                                                    title={`Path: ${t.path} (${t.source})`}
                                                                >
                                                                    <span className="text-gray-400">{t.dimension}:</span>
                                                                    {t.name}
                                                                    <button
                                                                        type="button"
                                                                        onClick={() => handleDetachNode(item.id, t.id)}
                                                                        className="text-gray-500 hover:text-red-400 ml-0.5"
                                                                        title="Remove taxonomy"
                                                                    >
                                                                        <X size={11} />
                                                                    </button>
                                                                </span>
                                                            ))}

                                                            {item.tags.map((tag, idx) => (
                                                                <span
                                                                    key={`${tag.namespace}-${tag.key}-${idx}`}
                                                                    className="px-2 py-0.5 rounded-full bg-cyan-950/50 border border-cyan-800/40 text-cyan-300 text-[11px]"
                                                                >
                                                                    {tag.namespace}:{tag.key}={tag.numericValue ?? tag.value}
                                                                </span>
                                                            ))}

                                                            {taxonomyNodes.length > 0 && (
                                                                <button
                                                                    type="button"
                                                                    onClick={() => {
                                                                        setTaggingItemId(taggingItemId === item.id ? null : item.id);
                                                                        setNodeToAttach('');
                                                                    }}
                                                                    className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full bg-gray-950 border border-gray-700 text-gray-400 hover:text-white text-[11px] transition"
                                                                >
                                                                    <Plus size={11} /> Tag
                                                                </button>
                                                            )}
                                                        </div>

                                                        {/* Inline Taxonomy Picker */}
                                                        {taggingItemId === item.id && (
                                                            <div className="mt-2 flex items-center gap-2 max-w-md">
                                                                <select
                                                                    value={nodeToAttach}
                                                                    onChange={(e) => setNodeToAttach(e.target.value ? Number(e.target.value) : '')}
                                                                    className="flex-1 bg-gray-950 border border-gray-700 rounded-lg px-2.5 py-1 text-xs text-white focus:outline-none focus:border-blue-500"
                                                                >
                                                                    <option value="">Select taxonomy node...</option>
                                                                    {taxonomyNodes.map(n => (
                                                                        <option key={n.id} value={n.id}>
                                                                            [{n.dimension}] {n.name} ({n.path})
                                                                        </option>
                                                                    ))}
                                                                </select>
                                                                <button
                                                                    type="button"
                                                                    onClick={() => handleAttachNode(item.id)}
                                                                    className="px-2.5 py-1 rounded-lg bg-blue-600 hover:bg-blue-500 text-xs text-white"
                                                                >
                                                                    Attach
                                                                </button>
                                                            </div>
                                                        )}
                                                    </div>
                                                </div>

                                                {/* Right-side Meta & Virtual Collection Overrides */}
                                                <div className="flex flex-col items-end gap-1.5 flex-shrink-0 text-xs">
                                                    <div className="flex items-center gap-1.5">
                                                        <span
                                                            className={`px-2 py-0.5 rounded-md font-medium ${
                                                                item.onlineFileCount > 0
                                                                    ? 'bg-green-950/60 text-green-400 border border-green-800/40'
                                                                    : 'bg-gray-800 text-gray-400'
                                                            }`}
                                                        >
                                                            {item.onlineFileCount}/{item.files.length} online
                                                        </span>

                                                        {activeTab === 'virtual' && activeVirtualCollection && (
                                                            <>
                                                                <button
                                                                    type="button"
                                                                    onClick={() => handlePinToggle(item.id)}
                                                                    className={`p-1.5 rounded-lg border transition ${
                                                                        isPinned
                                                                            ? 'bg-amber-600/20 border-amber-500/50 text-amber-400'
                                                                            : 'bg-gray-950 border-gray-800 text-gray-400 hover:text-white'
                                                                    }`}
                                                                    title={isPinned ? 'Unpin from Virtual View' : 'Pin to top of Virtual View'}
                                                                >
                                                                    <Pin size={13} />
                                                                </button>
                                                                <button
                                                                    type="button"
                                                                    onClick={() => handleExcludeItem(item.id)}
                                                                    className="p-1.5 rounded-lg bg-gray-950 border border-gray-800 text-gray-400 hover:text-rose-400 transition"
                                                                    title="Exclude from Virtual View"
                                                                >
                                                                    <Ban size={13} />
                                                                </button>
                                                            </>
                                                        )}
                                                    </div>

                                                    {bestFile && (
                                                        <div className="text-[11px] text-gray-500 flex items-center gap-1.5">
                                                            <Music size={11} />
                                                            <span>
                                                                {bestFile.container?.toUpperCase() || 'FILE'}
                                                                {bestFile.bitrateKbps ? ` · ${bestFile.bitrateKbps} kbps` : ''}
                                                            </span>
                                                        </div>
                                                    )}
                                                </div>
                                            </div>
                                        </div>
                                    );
                                })}
                            </div>
                        )}

                        {total > 0 && (
                            <div className="px-4 pb-4">
                                <Pagination
                                    currentPage={page}
                                    totalItems={total}
                                    pageSize={pageSize}
                                    onPageChange={setPage}
                                    onPageSizeChange={(size) => {
                                        setPageSize(size);
                                        setPage(1);
                                    }}
                                />
                            </div>
                        )}
                    </div>
                </div>
            </div>

            {/* Video Stream Preview Modal */}
            {videoPreview && isAuthenticated && (
                <div className="fixed inset-0 z-50 bg-black/85 backdrop-blur-sm flex items-center justify-center p-4">
                    <div className="bg-gray-900 border border-gray-800 rounded-2xl w-full max-w-4xl overflow-hidden shadow-2xl">
                        <div className="flex items-center justify-between px-4 py-3 border-b border-gray-800">
                            <h3 className="font-semibold text-white truncate">{videoPreview.title}</h3>
                            <button
                                type="button"
                                onClick={() => setVideoPreview(null)}
                                className="text-gray-400 hover:text-white"
                            >
                                <X size={18} />
                            </button>
                        </div>
                        {(() => {
                            if (authType === 'legacy_jwt' && (!legacyVideoTicket || legacyVideoTicket.fileId !== videoPreview.fileId)) {
                                return <div className="p-8 text-center text-gray-400 text-sm">Loading video stream...</div>;
                            }
                            const videoSrc = authType === 'legacy_jwt' && legacyVideoTicket
                                ? `/api/media/stream/${videoPreview.fileId}?stream_ticket=${encodeURIComponent(legacyVideoTicket.ticket)}`
                                : `/api/media/stream/${videoPreview.fileId}`;
                            return (
                                <video
                                    controls
                                    autoPlay
                                    className="w-full max-h-[75vh] bg-black"
                                    src={videoSrc}
                                />
                            );
                        })()}
                    </div>
                </div>
            )}
        </div>
    );
}
