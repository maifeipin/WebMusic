import { useState, useEffect } from 'react';
import { getDirectory } from '../services/api';
import { ChevronRight, ChevronDown, Folder, Music, Play, Square, CheckSquare } from 'lucide-react';

export interface DirectoryItem {
    type: 'Folder' | 'File';
    id: number;
    sourceId?: number;
    name: string;
    path?: string; // Full Path for navigation
    dbPath?: string; // Source-relative DB path
    parentPath?: string;
    artist?: string;
    album?: string;
    count?: number; // Number of songs in folder
    duration?: number;
    mediaType?: string;
}

export interface SelectedFolderRef {
    key: string;
    path: string;
    sourceId?: number;
    count?: number;
}

export const makeFolderKey = (path: string, sourceId?: number) =>
    `${sourceId ?? 'any'}::${path}`;

interface DirectoryTreeProps {
    onPlayFile: (
        id: number,
        title: string,
        artist: string,
        album: string,
        path?: string,
        duration?: number,
        sourceId?: number,
        parentPath?: string
    ) => void;
    onPlayFolder: (path: string, sourceId?: number) => void;
    // Selection Props
    selectedPaths: string[];
    selectedFileIds: number[];
    onTogglePath: (path: string, count?: number, sourceId?: number) => void;
    onToggleFile: (id: number) => void;
    mediaType?: string;
}

export default function DirectoryTree({
    onPlayFile,
    onPlayFolder,
    selectedPaths,
    selectedFileIds,
    onTogglePath,
    onToggleFile,
    mediaType = 'audio'
}: DirectoryTreeProps) {
    const [rootItems, setRootItems] = useState<DirectoryItem[]>([]);
    const [loading, setLoading] = useState(true);

    useEffect(() => {
        loadRoot();
    }, [mediaType]);

    const loadRoot = async () => {
        try {
            setLoading(true);
            const res = await getDirectory("", { mediaType });
            setRootItems(res.data);
        } catch (e) {
            console.error(e);
        } finally {
            setLoading(false);
        }
    };

    return (
        <div className="select-none text-sm">
            {loading && <div className="p-2 text-gray-500">Loading...</div>}
            {!loading && rootItems.map((item, i) => (
                <TreeNode
                    key={`${item.sourceId ?? 'root'}_${item.name}_${i}`}
                    item={item}
                    isSourceRoot={true}
                    mediaType={mediaType}
                    onPlayFile={onPlayFile}
                    onPlayFolder={onPlayFolder}
                    selectedPaths={selectedPaths}
                    selectedFileIds={selectedFileIds}
                    onTogglePath={onTogglePath}
                    onToggleFile={onToggleFile}
                />
            ))}
            {!loading && rootItems.length === 0 && <div className="text-gray-500">No items found.</div>}
        </div>
    );
}

interface TreeNodeProps {
    item: DirectoryItem;
    isSourceRoot?: boolean;
    mediaType?: string;
    onPlayFile: (
        id: number,
        title: string,
        artist: string,
        album: string,
        path?: string,
        duration?: number,
        sourceId?: number,
        parentPath?: string
    ) => void;
    onPlayFolder: (path: string, sourceId?: number) => void;
    selectedPaths: string[];
    selectedFileIds: number[];
    onTogglePath: (path: string, count?: number, sourceId?: number) => void;
    onToggleFile: (id: number) => void;
}

function TreeNode({
    item,
    isSourceRoot = false,
    mediaType = 'audio',
    onPlayFile,
    onPlayFolder,
    selectedPaths,
    selectedFileIds,
    onTogglePath,
    onToggleFile
}: TreeNodeProps) {
    const [expanded, setExpanded] = useState(false);
    const [children, setChildren] = useState<DirectoryItem[]>([]);
    const [loading, setLoading] = useState(false);

    // When sourceId is present, query by source-relative dbPath (empty string for scan source root)
    // to isolate same-named directories across multiple NAS sources.
    const queryPath = item.sourceId != null
        ? (isSourceRoot ? '' : (item.dbPath ?? item.path ?? ''))
        : (item.path || item.name);
    const folderKey = makeFolderKey(queryPath, item.sourceId);

    // Selection State
    const isFolderSelected = item.type === 'Folder' && selectedPaths.includes(folderKey);
    const isFileSelected = item.type === 'File' && selectedFileIds.includes(item.id);

    const handleExpand = async (e: React.MouseEvent) => {
        e.stopPropagation();
        if (item.type !== 'Folder') return;

        const nextState = !expanded;
        setExpanded(nextState);

        if (nextState && children.length === 0) {
            try {
                setLoading(true);
                const res = await getDirectory(queryPath, {
                    sourceId: item.sourceId,
                    mediaType
                });
                setChildren(res.data);
            } catch (e) {
                console.error(e);
            } finally {
                setLoading(false);
            }
        }
    };

    const handlePlayClick = (e: React.MouseEvent) => {
        e.stopPropagation();
        if (item.type === 'File') {
            onPlayFile(
                item.id,
                item.name,
                item.artist || '',
                item.album || '',
                item.path,
                item.duration,
                item.sourceId,
                item.parentPath ?? item.dbPath
            );
        } else {
            onPlayFolder(queryPath, item.sourceId);
        }
    };

    const handleToggle = (e: React.MouseEvent) => {
        e.stopPropagation();
        if (item.type === 'Folder') {
            onTogglePath(queryPath, item.count, item.sourceId);
        } else {
            onToggleFile(item.id);
        }
    };

    return (
        <div className="pl-4">
            <div
                className={`group flex items-center gap-2 py-1 px-2 rounded cursor-pointer transition ${isFolderSelected || isFileSelected ? 'bg-blue-900/30' : 'hover:bg-gray-800'
                    }`}
                onClick={handleExpand}
                onDoubleClick={(e) => {
                    if (item.type === 'File') handlePlayClick(e);
                    else handleExpand(e);
                }}
            >
                {/* Checkbox */}
                <button
                    onClick={handleToggle}
                    className={`p-0.5 rounded transition ${isFolderSelected || isFileSelected ? 'text-blue-500' : 'text-gray-600 hover:text-gray-400'
                        }`}
                >
                    {(isFolderSelected || isFileSelected) ? <CheckSquare size={16} /> : <Square size={16} />}
                </button>

                {/* Icon & Expander */}
                <div className="flex items-center gap-1 min-w-[24px]">
                    {item.type === 'Folder' && (
                        <button onClick={handleExpand} className="p-0.5 hover:text-white">
                            {expanded ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                        </button>
                    )}
                </div>

                {/* Type Icon */}
                {item.type === 'Folder' ? (
                    <Folder size={16} className={isFolderSelected ? 'text-blue-400' : 'text-yellow-500'} />
                ) : (
                    <Music size={16} className={isFileSelected ? 'text-blue-400' : 'text-gray-400'} />
                )}

                {/* Name */}
                <div className="flex-1 truncate">
                    <span className={isFolderSelected || isFileSelected ? 'text-blue-100' : 'text-gray-300'}>
                        {item.name}
                    </span>
                    {item.count !== undefined && item.type === 'Folder' && (
                        <span className="ml-2 text-xs text-gray-500">({item.count})</span>
                    )}
                </div>

                {/* Play Button (Hover) */}
                <button
                    onClick={handlePlayClick}
                    className="opacity-0 group-hover:opacity-100 p-1 hover:bg-white/10 rounded text-gray-300 hover:text-white transition"
                    title="Play"
                >
                    <Play size={14} fill="currentColor" />
                </button>
            </div>

            {/* Children */}
            {expanded && item.type === 'Folder' && (
                <div className="border-l border-gray-800 ml-3">
                    {loading && <div className="pl-6 py-1 text-xs text-gray-600">Loading...</div>}
                    {!loading && children.map((child, i) => (
                        <TreeNode
                            key={`${child.sourceId ?? 'sub'}_${child.id || child.name}_${i}`}
                            item={child}
                            isSourceRoot={false}
                            mediaType={mediaType}
                            onPlayFile={onPlayFile}
                            onPlayFolder={onPlayFolder}
                            selectedPaths={selectedPaths}
                            selectedFileIds={selectedFileIds}
                            onTogglePath={onTogglePath}
                            onToggleFile={onToggleFile}
                        />
                    ))}
                    {!loading && children.length === 0 && (
                        <div className="pl-6 py-1 text-xs text-gray-600">Empty</div>
                    )}
                </div>
            )}
        </div>
    );
}
