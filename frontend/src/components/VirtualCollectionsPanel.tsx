import { useCallback, useEffect, useRef, useState } from 'react';
import { Layers, Plus, Trash2, Edit2, Play, Pin, Ban, X, Save } from 'lucide-react';
import {
    createVirtualCollection,
    deleteVirtualCollection,
    extractApiErrorMessage,
    listVirtualCollections,
    parseFilterRuleJson,
    parseJsonNumberArray,
    updateVirtualCollection,
    type MediaCatalogSearchRequest,
    type VirtualCollectionDto,
} from '../services/catalog';

interface VirtualCollectionsPanelProps {
    currentSearchRequest: MediaCatalogSearchRequest;
    activeCollectionId: number | null;
    onSelectCollection: (collection: VirtualCollectionDto | null) => void;
    onCollectionsUpdated?: (collections: VirtualCollectionDto[]) => void;
}

export function VirtualCollectionsPanel({
    currentSearchRequest,
    activeCollectionId,
    onSelectCollection,
    onCollectionsUpdated,
}: VirtualCollectionsPanelProps) {
    const [collections, setCollections] = useState<VirtualCollectionDto[]>([]);
    const [loading, setLoading] = useState(false);
    const [error, setError] = useState<string | null>(null);

    // Editor modal state
    const [editingId, setEditingId] = useState<number | 'new' | null>(null);
    const [name, setName] = useState('');
    const [description, setDescription] = useState('');
    const [ruleJson, setRuleJson] = useState('{}');
    const [pinnedText, setPinnedText] = useState('');
    const [excludedText, setExcludedText] = useState('');
    const [saving, setSaving] = useState(false);

    const onCollectionsUpdatedRef = useRef(onCollectionsUpdated);
    useEffect(() => {
        onCollectionsUpdatedRef.current = onCollectionsUpdated;
    }, [onCollectionsUpdated]);

    const loadCollections = useCallback(async () => {
        setLoading(true);
        setError(null);
        try {
            const list = await listVirtualCollections();
            setCollections(list);
            onCollectionsUpdatedRef.current?.(list);
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Failed to load virtual collections'));
        } finally {
            setLoading(false);
        }
    }, []);

    useEffect(() => {
        loadCollections();
    }, [loadCollections]);

    const openCreateFromCurrent = () => {
        const cleanRule: MediaCatalogSearchRequest = { ...currentSearchRequest };
        delete cleanRule.page;
        delete cleanRule.pageSize;

        setEditingId('new');
        setName('');
        setDescription('');
        setRuleJson(JSON.stringify(cleanRule, null, 2));
        setPinnedText('');
        setExcludedText('');
        setError(null);
    };

    const openEdit = (vc: VirtualCollectionDto) => {
        setEditingId(vc.id);
        setName(vc.name);
        setDescription(vc.description || '');
        try {
            setRuleJson(JSON.stringify(JSON.parse(vc.filterRuleJson || '{}'), null, 2));
        } catch {
            setRuleJson(vc.filterRuleJson || '{}');
        }
        setPinnedText(parseJsonNumberArray(vc.pinnedItemIdsJson).join(', '));
        setExcludedText(parseJsonNumberArray(vc.excludedItemIdsJson).join(', '));
        setError(null);
    };

    const parseIdCsv = (raw: string): number[] =>
        raw
            .split(/[,\s]+/)
            .map(s => Number(s.trim()))
            .filter(n => Number.isInteger(n) && n > 0);

    const handleSave = async (e: React.FormEvent) => {
        e.preventDefault();
        if (!name.trim()) return;

        setSaving(true);
        setError(null);
        try {
            // Validate JSON before submit
            JSON.parse(ruleJson || '{}');
            const payload = {
                name: name.trim(),
                description: description.trim() || undefined,
                filterRuleJson: ruleJson || '{}',
                pinnedItemIds: parseIdCsv(pinnedText),
                excludedItemIds: parseIdCsv(excludedText),
            };

            let saved: VirtualCollectionDto;
            if (editingId === 'new') {
                saved = await createVirtualCollection(payload);
            } else if (typeof editingId === 'number') {
                saved = await updateVirtualCollection(editingId, payload);
            } else {
                return;
            }

            setEditingId(null);
            await loadCollections();
            onSelectCollection(saved);
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Failed to save virtual collection'));
        } finally {
            setSaving(false);
        }
    };

    const handleDelete = async (vc: VirtualCollectionDto) => {
        try {
            await deleteVirtualCollection(vc.id);
            if (activeCollectionId === vc.id) {
                onSelectCollection(null);
            }
            await loadCollections();
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Failed to delete virtual collection'));
        }
    };

    const summarizeRule = (json: string) => {
        const rule = parseFilterRuleJson(json);
        const parts: string[] = [];
        if (rule.person) parts.push(`person=${rule.person}`);
        if (rule.personId) parts.push(`personId=${rule.personId}`);
        if (rule.collection) parts.push(`collection=${rule.collection}`);
        if (rule.mediaType && rule.mediaType !== 'All') parts.push(`type=${rule.mediaType}`);
        if (rule.contentKind) parts.push(`kind=${rule.contentKind}`);
        if (rule.region) parts.push(`region=${rule.region}`);
        if (rule.language) parts.push(`lang=${rule.language}`);
        if (rule.taxonomies?.length) {
            parts.push(
                rule.taxonomies
                    .map(t => `${t.dimension ? `${t.dimension}:` : ''}${t.term || t.nodeId}`)
                    .join(' & ')
            );
        }
        if (rule.taxonomyNodeIds?.length) parts.push(`nodes=[${rule.taxonomyNodeIds.join(',')}]`);
        if (rule.tagRanges?.length) {
            parts.push(
                rule.tagRanges
                    .map(tr => `${tr.key}${tr.minValue != null ? `>=${tr.minValue}` : ''}${tr.maxValue != null ? `<=${tr.maxValue}` : ''}`)
                    .join(' & ')
            );
        }
        if (rule.query) parts.push(`q="${rule.query}"`);
        return parts.length > 0 ? parts.join(' · ') : 'All visible media';
    };

    return (
        <div className="bg-gray-900 border border-gray-800 rounded-2xl p-4 space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="flex items-center gap-2">
                    <Layers size={18} className="text-purple-400" />
                    <h2 className="text-sm font-bold text-white uppercase tracking-wider">Virtual Collections</h2>
                    <span className="text-xs text-gray-500">({collections.length})</span>
                </div>
                <button
                    type="button"
                    onClick={openCreateFromCurrent}
                    className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg bg-purple-600 hover:bg-purple-500 text-white text-xs font-medium transition"
                >
                    <Plus size={14} />
                    New Smart View
                </button>
            </div>

            {error && (
                <div className="text-xs text-red-400 bg-red-950/40 border border-red-900/50 rounded-lg p-2.5">
                    {error}
                </div>
            )}

            {loading ? (
                <div className="text-xs text-gray-400 py-4 text-center">Loading virtual collections...</div>
            ) : collections.length === 0 ? (
                <div className="text-xs text-gray-500 py-6 text-center bg-gray-950/60 border border-gray-800/70 rounded-xl">
                    No virtual collections yet. Configure filters in Catalog Search or click "New Smart View" to save a dynamic rule.
                </div>
            ) : (
                <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-3">
                    {collections.map(vc => {
                        const isActive = vc.id === activeCollectionId;
                        const pinnedCount = parseJsonNumberArray(vc.pinnedItemIdsJson).length;
                        const excludedCount = parseJsonNumberArray(vc.excludedItemIdsJson).length;

                        return (
                            <div
                                key={vc.id}
                                onClick={() => onSelectCollection(vc)}
                                className={`group cursor-pointer rounded-xl p-3.5 border transition flex flex-col justify-between gap-2 ${
                                    isActive
                                        ? 'bg-purple-950/30 border-purple-500/60 shadow-lg shadow-purple-900/10'
                                        : 'bg-gray-950/70 border-gray-800 hover:border-gray-700'
                                }`}
                            >
                                <div className="flex items-start justify-between gap-2">
                                    <div className="min-w-0">
                                        <div className="flex items-center gap-1.5">
                                            <Play size={13} className={isActive ? 'text-purple-400' : 'text-gray-500'} />
                                            <h3 className="font-semibold text-sm text-white truncate">{vc.name}</h3>
                                        </div>
                                        {vc.description && (
                                            <p className="text-xs text-gray-400 mt-0.5 line-clamp-1">{vc.description}</p>
                                        )}
                                    </div>
                                    <div className="flex items-center gap-1 flex-shrink-0">
                                        <button
                                            type="button"
                                            onClick={(e) => {
                                                e.stopPropagation();
                                                openEdit(vc);
                                            }}
                                            className="p-1 rounded text-gray-500 hover:text-white hover:bg-gray-800 transition"
                                            title="Edit rule & overrides"
                                        >
                                            <Edit2 size={13} />
                                        </button>
                                        <button
                                            type="button"
                                            onClick={(e) => {
                                                e.stopPropagation();
                                                handleDelete(vc);
                                            }}
                                            className="p-1 rounded text-gray-500 hover:text-red-400 hover:bg-gray-800 transition"
                                            title="Delete virtual collection"
                                        >
                                            <Trash2 size={13} />
                                        </button>
                                    </div>
                                </div>

                                <div className="text-[11px] text-gray-400 bg-black/40 border border-gray-800/70 rounded px-2 py-1 truncate font-mono">
                                    {summarizeRule(vc.filterRuleJson)}
                                </div>

                                {(pinnedCount > 0 || excludedCount > 0) && (
                                    <div className="flex items-center gap-3 text-[11px] text-gray-400">
                                        {pinnedCount > 0 && (
                                            <span className="flex items-center gap-1 text-amber-400">
                                                <Pin size={11} /> {pinnedCount} pinned
                                            </span>
                                        )}
                                        {excludedCount > 0 && (
                                            <span className="flex items-center gap-1 text-rose-400">
                                                <Ban size={11} /> {excludedCount} excluded
                                            </span>
                                        )}
                                    </div>
                                )}
                            </div>
                        );
                    })}
                </div>
            )}

            {/* Create / Edit Modal */}
            {editingId !== null && (
                <div className="fixed inset-0 z-50 bg-black/75 backdrop-blur-sm flex items-center justify-center p-4">
                    <form
                        onSubmit={handleSave}
                        className="bg-gray-900 border border-gray-800 rounded-2xl w-full max-w-lg p-6 space-y-4 shadow-2xl"
                    >
                        <div className="flex items-center justify-between">
                            <h3 className="text-lg font-bold text-white">
                                {editingId === 'new' ? 'Create Virtual Collection' : 'Edit Virtual Collection'}
                            </h3>
                            <button
                                type="button"
                                onClick={() => setEditingId(null)}
                                className="text-gray-400 hover:text-white"
                            >
                                <X size={18} />
                            </button>
                        </div>

                        <div>
                            <label className="block text-xs font-medium text-gray-400 mb-1">Name</label>
                            <input
                                type="text"
                                value={name}
                                onChange={(e) => setName(e.target.value)}
                                placeholder="e.g. 傅佩荣全集, 高分欧美摇滚"
                                className="w-full bg-gray-950 border border-gray-800 rounded-lg px-3 py-2 text-sm text-white focus:outline-none focus:border-purple-500"
                                required
                            />
                        </div>

                        <div>
                            <label className="block text-xs font-medium text-gray-400 mb-1">Description</label>
                            <input
                                type="text"
                                value={description}
                                onChange={(e) => setDescription(e.target.value)}
                                placeholder="Optional description"
                                className="w-full bg-gray-950 border border-gray-800 rounded-lg px-3 py-2 text-sm text-white focus:outline-none focus:border-purple-500"
                            />
                        </div>

                        <div>
                            <label className="block text-xs font-medium text-gray-400 mb-1">
                                Filter Rule JSON (`MediaCatalogSearchRequest`)
                            </label>
                            <textarea
                                value={ruleJson}
                                onChange={(e) => setRuleJson(e.target.value)}
                                rows={7}
                                className="w-full bg-gray-950 border border-gray-800 rounded-lg px-3 py-2 text-xs font-mono text-gray-200 focus:outline-none focus:border-purple-500"
                            />
                        </div>

                        <div className="grid grid-cols-2 gap-3">
                            <div>
                                <label className="block text-xs font-medium text-gray-400 mb-1">
                                    Pinned MediaItem IDs
                                </label>
                                <input
                                    type="text"
                                    value={pinnedText}
                                    onChange={(e) => setPinnedText(e.target.value)}
                                    placeholder="e.g. 101, 102"
                                    className="w-full bg-gray-950 border border-gray-800 rounded-lg px-3 py-2 text-xs text-white focus:outline-none focus:border-purple-500"
                                />
                            </div>
                            <div>
                                <label className="block text-xs font-medium text-gray-400 mb-1">
                                    Excluded MediaItem IDs
                                </label>
                                <input
                                    type="text"
                                    value={excludedText}
                                    onChange={(e) => setExcludedText(e.target.value)}
                                    placeholder="e.g. 105"
                                    className="w-full bg-gray-950 border border-gray-800 rounded-lg px-3 py-2 text-xs text-white focus:outline-none focus:border-purple-500"
                                />
                            </div>
                        </div>

                        <div className="flex justify-end gap-2 pt-2">
                            <button
                                type="button"
                                onClick={() => setEditingId(null)}
                                className="px-4 py-2 rounded-lg bg-gray-800 text-gray-300 hover:text-white text-sm transition"
                            >
                                Cancel
                            </button>
                            <button
                                type="submit"
                                disabled={saving}
                                className="flex items-center gap-1.5 px-4 py-2 rounded-lg bg-purple-600 hover:bg-purple-500 disabled:opacity-50 text-white text-sm font-medium transition"
                            >
                                <Save size={15} />
                                {saving ? 'Saving...' : 'Save View'}
                            </button>
                        </div>
                    </form>
                </div>
            )}
        </div>
    );
}
