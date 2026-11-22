import { useMemo, useState } from 'react';
import {
    ChevronRight,
    ChevronDown,
    Plus,
    Trash2,
    Tag,
    Search,
    Check,
    FolderTree,
    X,
} from 'lucide-react';
import {
    buildTaxonomyTree,
    createTaxonomyNode,
    deleteTaxonomyNode,
    extractApiErrorMessage,
    resolveTaxonomy,
    type TaxonomyNodeDto,
    type TaxonomyResolutionResult,
    type TaxonomyTreeNode,
} from '../services/catalog';

const BUILTIN_DIMENSIONS = ['topic', 'genre', 'style', 'region', 'language', 'mood'];

const DIMENSION_LABELS: Record<string, string> = {
    topic: 'Topic / 专题',
    genre: 'Genre / 流派',
    style: 'Style / 风格',
    region: 'Region / 地区',
    language: 'Language / 语言',
    mood: 'Mood / 情绪',
};

interface TaxonomyTreeSidebarProps {
    nodes: TaxonomyNodeDto[];
    selectedNodeIds: number[];
    includeSubtree: boolean;
    onToggleIncludeSubtree: (val: boolean) => void;
    onToggleNode: (node: TaxonomyNodeDto) => void;
    onClearSelection: () => void;
    onNodesChanged: () => void;
}

export function TaxonomyTreeSidebar({
    nodes,
    selectedNodeIds,
    includeSubtree,
    onToggleIncludeSubtree,
    onToggleNode,
    onClearSelection,
    onNodesChanged,
}: TaxonomyTreeSidebarProps) {
    const [expandedIds, setExpandedIds] = useState<Set<number>>(new Set());
    const [activeDimension, setActiveDimension] = useState<string>('all');
    const [showCreateForm, setShowCreateForm] = useState(false);

    // Create node form state
    const [newDimension, setNewDimension] = useState('topic');
    const [customDimension, setCustomDimension] = useState('');
    const [newName, setNewName] = useState('');
    const [newAliases, setNewAliases] = useState('');
    const [newParentId, setNewParentId] = useState<number | ''>('');
    const [creating, setCreating] = useState(false);
    const [error, setError] = useState<string | null>(null);

    // Synonym / Subtree resolver preview
    const [resolveTerm, setResolveTerm] = useState('');
    const [resolveResult, setResolveResult] = useState<TaxonomyResolutionResult | null>(null);
    const [resolving, setResolving] = useState(false);

    const treeByDimension = useMemo(() => buildTaxonomyTree(nodes), [nodes]);

    const allDimensions = useMemo(() => {
        const set = new Set<string>(BUILTIN_DIMENSIONS);
        for (const n of nodes) {
            if (n.dimension) set.add(n.dimension.toLowerCase());
        }
        return Array.from(set);
    }, [nodes]);

    const visibleDimensions = useMemo(() => {
        const keys = Object.keys(treeByDimension);
        if (activeDimension === 'all') return keys;
        return keys.filter(k => k === activeDimension);
    }, [treeByDimension, activeDimension]);

    const toggleExpand = (id: number) => {
        setExpandedIds(prev => {
            const next = new Set(prev);
            if (next.has(id)) next.delete(id);
            else next.add(id);
            return next;
        });
    };

    const handleCreateNode = async (e: React.FormEvent) => {
        e.preventDefault();
        if (!newName.trim()) return;
        const dim = newDimension === '__custom__' ? customDimension.trim().toLowerCase() : newDimension;
        if (!dim) {
            setError('Please enter a custom dimension name.');
            return;
        }

        setCreating(true);
        setError(null);
        try {
            const aliases = newAliases
                .split(/[,，]/)
                .map(s => s.trim())
                .filter(Boolean);
            await createTaxonomyNode({
                dimension: dim,
                name: newName.trim(),
                aliases,
                parentId: newParentId === '' ? null : Number(newParentId),
            });
            setNewName('');
            setNewAliases('');
            setNewParentId('');
            setShowCreateForm(false);
            onNodesChanged();
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Failed to create node'));
        } finally {
            setCreating(false);
        }
    };

    const handleDeleteNode = async (node: TaxonomyNodeDto) => {
        setError(null);
        try {
            await deleteTaxonomyNode(node.id);
            onNodesChanged();
        } catch (err: unknown) {
            setError(extractApiErrorMessage(err, 'Cannot delete node (it may have children or require ownership).'));
        }
    };

    const handleResolvePreview = async (e: React.FormEvent) => {
        e.preventDefault();
        if (!resolveTerm.trim()) {
            setResolveResult(null);
            return;
        }
        setResolving(true);
        try {
            const res = await resolveTaxonomy(
                resolveTerm.trim(),
                activeDimension === 'all' ? undefined : activeDimension,
                includeSubtree
            );
            setResolveResult(res);
        } catch (err) {
            console.error('Resolve failed', err);
        } finally {
            setResolving(false);
        }
    };

    const effectiveDimensionForParent = newDimension === '__custom__'
        ? customDimension.trim().toLowerCase()
        : newDimension;

    const parentCandidates = useMemo(
        () => nodes.filter(n => n.dimension.toLowerCase() === effectiveDimensionForParent),
        [nodes, effectiveDimensionForParent]
    );

    const renderNode = (node: TaxonomyTreeNode, depth = 0) => {
        const hasChildren = node.children.length > 0;
        const isExpanded = expandedIds.has(node.id);
        const isSelected = selectedNodeIds.includes(node.id);

        return (
            <div key={node.id}>
                <div
                    className={`group flex items-center gap-1.5 py-1.5 px-2 rounded-lg text-sm cursor-pointer transition ${
                        isSelected
                            ? 'bg-blue-600/20 text-blue-300 border border-blue-500/40'
                            : 'text-gray-300 hover:bg-gray-800/80 border border-transparent'
                    }`}
                    style={{ paddingLeft: `${8 + depth * 14}px` }}
                    onClick={() => onToggleNode(node)}
                >
                    <button
                        type="button"
                        onClick={(e) => {
                            e.stopPropagation();
                            toggleExpand(node.id);
                        }}
                        className={`p-0.5 rounded hover:bg-gray-700 text-gray-500 ${hasChildren ? 'visible' : 'invisible'}`}
                        title={isExpanded ? 'Collapse' : 'Expand'}
                    >
                        {isExpanded ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                    </button>

                    <span className="flex-1 truncate font-medium">{node.name}</span>

                    {node.aliases.length > 0 && (
                        <span
                            className="text-[10px] px-1.5 py-0.5 rounded bg-gray-800 text-gray-400 truncate max-w-[80px]"
                            title={`Aliases: ${node.aliases.join(', ')}`}
                        >
                            {node.aliases[0]}
                            {node.aliases.length > 1 ? ` +${node.aliases.length - 1}` : ''}
                        </span>
                    )}

                    {isSelected && <Check size={14} className="text-blue-400 flex-shrink-0" />}

                    {!node.isSystem && !hasChildren && (
                        <button
                            type="button"
                            onClick={(e) => {
                                e.stopPropagation();
                                handleDeleteNode(node);
                            }}
                            className="opacity-0 group-hover:opacity-100 p-1 text-gray-500 hover:text-red-400 transition"
                            title="Delete custom node"
                        >
                            <Trash2 size={12} />
                        </button>
                    )}
                </div>

                {hasChildren && isExpanded && (
                    <div className="mt-0.5 space-y-0.5">
                        {node.children.map(child => renderNode(child, depth + 1))}
                    </div>
                )}
            </div>
        );
    };

    return (
        <aside className="bg-gray-900 border border-gray-800 rounded-2xl p-4 flex flex-col gap-4 h-full">
            <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                    <FolderTree size={18} className="text-blue-400" />
                    <h2 className="text-sm font-bold text-white uppercase tracking-wider">Taxonomy Tree</h2>
                </div>
                <div className="flex items-center gap-1.5">
                    {selectedNodeIds.length > 0 && (
                        <button
                            type="button"
                            onClick={onClearSelection}
                            className="text-xs px-2 py-1 rounded bg-gray-800 text-gray-300 hover:text-white transition"
                        >
                            Clear ({selectedNodeIds.length})
                        </button>
                    )}
                    <button
                        type="button"
                        onClick={() => setShowCreateForm(!showCreateForm)}
                        className="p-1.5 rounded-lg bg-blue-600/20 text-blue-400 hover:bg-blue-600/30 transition"
                        title="Add Taxonomy Node / Dimension"
                    >
                        {showCreateForm ? <X size={15} /> : <Plus size={15} />}
                    </button>
                </div>
            </div>

            {/* Subtree toggle & Dimension filter */}
            <div className="flex items-center justify-between gap-2 text-xs">
                <select
                    value={activeDimension}
                    onChange={(e) => setActiveDimension(e.target.value)}
                    className="bg-gray-950 border border-gray-800 text-gray-200 rounded-lg px-2.5 py-1.5 focus:outline-none focus:border-blue-500 flex-1"
                >
                    <option value="all">All Dimensions ({nodes.length})</option>
                    {allDimensions.map(dim => (
                        <option key={dim} value={dim}>
                            {DIMENSION_LABELS[dim] || dim} ({(treeByDimension[dim] || []).length})
                        </option>
                    ))}
                </select>

                <label className="flex items-center gap-1.5 text-gray-400 cursor-pointer select-none whitespace-nowrap">
                    <input
                        type="checkbox"
                        checked={includeSubtree}
                        onChange={(e) => onToggleIncludeSubtree(e.target.checked)}
                        className="rounded border-gray-700 bg-gray-950 text-blue-500 focus:ring-blue-500"
                    />
                    Subtree
                </label>
            </div>

            {error && (
                <div className="text-xs text-red-400 bg-red-950/40 border border-red-900/50 rounded-lg p-2">
                    {error}
                </div>
            )}

            {/* Create Node Form */}
            {showCreateForm && (
                <form onSubmit={handleCreateNode} className="bg-gray-950 border border-gray-800 rounded-xl p-3 space-y-2.5">
                    <div className="text-xs font-semibold text-gray-300">New Taxonomy Node</div>

                    <select
                        value={newDimension}
                        onChange={(e) => {
                            setNewDimension(e.target.value);
                            setNewParentId('');
                        }}
                        className="w-full bg-gray-900 border border-gray-800 text-gray-200 text-xs rounded-lg px-2.5 py-1.5 focus:outline-none focus:border-blue-500"
                    >
                        {allDimensions.map(dim => (
                            <option key={dim} value={dim}>{DIMENSION_LABELS[dim] || dim}</option>
                        ))}
                        <option value="__custom__">+ Custom Dimension...</option>
                    </select>

                    {newDimension === '__custom__' && (
                        <input
                            type="text"
                            value={customDimension}
                            onChange={(e) => setCustomDimension(e.target.value)}
                            placeholder="Dimension key (e.g. scene)"
                            className="w-full bg-gray-900 border border-gray-800 text-white text-xs rounded-lg px-2.5 py-1.5 focus:outline-none focus:border-blue-500"
                            required
                        />
                    )}

                    <input
                        type="text"
                        value={newName}
                        onChange={(e) => setNewName(e.target.value)}
                        placeholder="Node name (e.g. 易经, Post-Rock)"
                        className="w-full bg-gray-900 border border-gray-800 text-white text-xs rounded-lg px-2.5 py-1.5 focus:outline-none focus:border-blue-500"
                        required
                    />

                    <input
                        type="text"
                        value={newAliases}
                        onChange={(e) => setNewAliases(e.target.value)}
                        placeholder="Aliases, comma-separated (e.g. 周易, 《易经》)"
                        className="w-full bg-gray-900 border border-gray-800 text-white text-xs rounded-lg px-2.5 py-1.5 focus:outline-none focus:border-blue-500"
                    />

                    <select
                        value={newParentId}
                        onChange={(e) => setNewParentId(e.target.value ? Number(e.target.value) : '')}
                        className="w-full bg-gray-900 border border-gray-800 text-gray-200 text-xs rounded-lg px-2.5 py-1.5 focus:outline-none focus:border-blue-500"
                    >
                        <option value="">Root node (no parent)</option>
                        {parentCandidates.map(n => (
                            <option key={n.id} value={n.id}>
                                {n.name} ({n.path})
                            </option>
                        ))}
                    </select>

                    <button
                        type="submit"
                        disabled={creating}
                        className="w-full py-1.5 rounded-lg bg-blue-600 hover:bg-blue-500 disabled:opacity-50 text-white text-xs font-medium transition"
                    >
                        {creating ? 'Creating...' : 'Create Node'}
                    </button>
                </form>
            )}

            {/* Synonym / Subtree Resolver */}
            <form onSubmit={handleResolvePreview} className="flex gap-1.5">
                <div className="relative flex-1">
                    <Search size={13} className="absolute left-2.5 top-2 text-gray-500" />
                    <input
                        type="text"
                        value={resolveTerm}
                        onChange={(e) => setResolveTerm(e.target.value)}
                        placeholder="Test synonym / subtree..."
                        className="w-full bg-gray-950 border border-gray-800 text-xs text-gray-200 rounded-lg pl-7 pr-2 py-1.5 focus:outline-none focus:border-blue-500"
                    />
                </div>
                <button
                    type="submit"
                    disabled={resolving}
                    className="px-2.5 py-1.5 rounded-lg bg-gray-800 hover:bg-gray-700 text-xs text-gray-200 transition"
                >
                    Resolve
                </button>
            </form>

            {resolveResult && (
                <div className="bg-gray-950 border border-gray-800 rounded-lg p-2.5 text-xs space-y-1">
                    <div className="flex items-center justify-between text-gray-400">
                        <span>Matched: {resolveResult.matchedNodes.length} | Expanded: {resolveResult.expandedNodeIds.length}</span>
                        <button type="button" onClick={() => setResolveResult(null)} className="hover:text-white">
                            <X size={12} />
                        </button>
                    </div>
                    {resolveResult.matchedNodes.length > 0 ? (
                        <div className="flex flex-wrap gap-1 pt-1">
                            {resolveResult.matchedNodes.map(n => (
                                <button
                                    key={n.id}
                                    type="button"
                                    onClick={() => onToggleNode(n)}
                                    className="px-1.5 py-0.5 rounded bg-blue-900/40 text-blue-300 border border-blue-800/50 hover:bg-blue-800/50"
                                >
                                    {n.dimension}:{n.name}
                                </button>
                            ))}
                        </div>
                    ) : (
                        <div className="text-gray-500">No matching taxonomy nodes.</div>
                    )}
                </div>
            )}

            {/* Tree Content */}
            <div className="flex-1 overflow-y-auto space-y-4 pr-1 max-h-[540px]">
                {visibleDimensions.length === 0 ? (
                    <div className="text-center py-8 text-xs text-gray-500">
                        <Tag size={24} className="mx-auto mb-2 opacity-40" />
                        No taxonomy nodes yet. Click + to create dimensions & nodes.
                    </div>
                ) : (
                    visibleDimensions.map(dim => (
                        <div key={dim} className="space-y-1">
                            <div className="text-[11px] font-semibold uppercase tracking-wider text-gray-500 px-2">
                                {DIMENSION_LABELS[dim] || dim}
                            </div>
                            <div className="space-y-0.5">
                                {(treeByDimension[dim] || []).map(root => renderNode(root))}
                            </div>
                        </div>
                    ))
                )}
            </div>
        </aside>
    );
}
