import api from './api';
import type { Song } from '../context/PlayerContext';

export interface TaxonomyNodeDto {
    id: number;
    dimension: string;
    name: string;
    normalizedName: string;
    aliasesJson: string;
    parentId?: number | null;
    path: string;
    isSystem: boolean;
    userId?: number | null;
    createdAt: string;
    updatedAt: string;
}

export interface TaxonomyTreeNode extends TaxonomyNodeDto {
    aliases: string[];
    children: TaxonomyTreeNode[];
}

export interface TaxonomyResolutionResult {
    query: string;
    dimension?: string | null;
    matchedNodes: TaxonomyNodeDto[];
    expandedNodeIds: number[];
}

export interface TaxonomyNodeUpsertRequest {
    dimension: string;
    name: string;
    aliases?: string[];
    parentId?: number | null;
    pathSegment?: string;
    isSystem?: boolean;
}

export interface TaxonomyFilterCriterion {
    dimension?: string;
    term?: string;
    nodeId?: number;
    includeSubtree?: boolean;
}

export interface MediaTagRangeFilter {
    namespace?: string;
    key: string;
    value?: string;
    minValue?: number;
    maxValue?: number;
    status?: string;
}

export interface MediaCatalogSearchRequest {
    query?: string;
    personId?: number;
    person?: string;
    personRole?: string;
    collectionId?: number;
    collection?: string;
    mediaType?: string;
    contentKind?: string;
    contentKinds?: string[];
    region?: string;
    language?: string;
    taxonomyNodeIds?: number[];
    taxonomies?: TaxonomyFilterCriterion[];
    tagRanges?: MediaTagRangeFilter[];
    onlyOnline?: boolean;
    sortBy?: string;
    sortDirection?: string;
    page?: number;
    pageSize?: number;
}

export interface CatalogPersonDto {
    id: number;
    name: string;
    role: string;
    orderIndex: number;
}

export interface CatalogTaxonomyDto {
    id: number;
    dimension: string;
    name: string;
    path: string;
    source: string;
}

export interface CatalogTagDto {
    namespace: string;
    key: string;
    value: string;
    numericValue?: number | null;
    confidence: number;
}

export interface CatalogFileSummaryDto {
    id: number;
    storageEndpointId?: number | null;
    storagePriority: number;
    filePath: string;
    relativePath?: string | null;
    mediaType: string;
    container?: string | null;
    bitrateKbps?: number | null;
    sizeBytes: number;
    fileStatus: string;
}

export interface CatalogMediaItemDto {
    id: number;
    mediaType: string;
    contentKind: string;
    canonicalTitle: string;
    durationMs?: number | null;
    releaseYear?: number | null;
    primaryRegion?: string | null;
    primaryLanguage?: string | null;
    collectionId?: number | null;
    collectionTitle?: string | null;
    collectionType?: string | null;
    discNumber?: number | null;
    trackOrEpisodeNumber?: number | null;
    onlineFileCount: number;
    missingPerson: boolean;
    missingPrimaryTaxonomy: boolean;
    people: CatalogPersonDto[];
    taxonomies: CatalogTaxonomyDto[];
    tags: CatalogTagDto[];
    files: CatalogFileSummaryDto[];
}

export interface MediaCatalogSearchResult {
    total: number;
    page: number;
    pageSize: number;
    items: CatalogMediaItemDto[];
}

export interface VirtualCollectionDto {
    id: number;
    userId: number;
    name: string;
    description?: string | null;
    filterRuleJson: string;
    pinnedItemIdsJson: string;
    excludedItemIdsJson: string;
    createdAt: string;
    updatedAt: string;
}

export interface VirtualCollectionUpsertRequest {
    name: string;
    description?: string;
    filterRule?: MediaCatalogSearchRequest;
    filterRuleJson?: string;
    pinnedItemIds?: number[];
    excludedItemIds?: number[];
}

export interface VirtualCollectionExecutionResult {
    collection: VirtualCollectionDto;
    total: number;
    page: number;
    pageSize: number;
    items: CatalogMediaItemDto[];
}

export interface CatalogGetSearchParams {
    q?: string;
    personId?: number;
    person?: string;
    personRole?: string;
    collectionId?: number;
    collection?: string;
    mediaType?: string;
    contentKind?: string;
    region?: string;
    language?: string;
    taxonomyNodeId?: number[];
    taxonomy?: string[];
    includeSubtree?: boolean;
    tagNamespace?: string;
    tagKey?: string;
    tagValue?: string;
    tagMin?: number;
    tagMax?: number;
    onlyOnline?: boolean;
    sortBy?: string;
    sortDirection?: string;
    page?: number;
    pageSize?: number;
}

// ---------- Helpers ----------

export function parseJsonStringArray(json?: string | null): string[] {
    if (!json) return [];
    try {
        const parsed = JSON.parse(json);
        return Array.isArray(parsed) ? parsed.map(String) : [];
    } catch {
        return [];
    }
}

export function parseJsonNumberArray(json?: string | null): number[] {
    if (!json) return [];
    try {
        const parsed = JSON.parse(json);
        return Array.isArray(parsed) ? parsed.map(Number).filter(n => !Number.isNaN(n)) : [];
    } catch {
        return [];
    }
}

export function parseFilterRuleJson(json?: string | null): MediaCatalogSearchRequest {
    if (!json) return {};
    try {
        const parsed = JSON.parse(json);
        return parsed && typeof parsed === 'object' ? parsed : {};
    } catch {
        return {};
    }
}

export function buildTaxonomyTree(nodes: TaxonomyNodeDto[]): Record<string, TaxonomyTreeNode[]> {
    const byDimension: Record<string, TaxonomyNodeDto[]> = {};
    for (const node of nodes) {
        const dim = (node.dimension || 'custom').toLowerCase();
        if (!byDimension[dim]) byDimension[dim] = [];
        byDimension[dim].push(node);
    }

    const result: Record<string, TaxonomyTreeNode[]> = {};
    for (const [dim, dimNodes] of Object.entries(byDimension)) {
        const map = new Map<number, TaxonomyTreeNode>();
        for (const n of dimNodes) {
            map.set(n.id, {
                ...n,
                aliases: parseJsonStringArray(n.aliasesJson),
                children: [],
            });
        }
        const roots: TaxonomyTreeNode[] = [];
        for (const treeNode of map.values()) {
            if (treeNode.parentId != null && map.has(treeNode.parentId)) {
                map.get(treeNode.parentId)!.children.push(treeNode);
            } else {
                roots.push(treeNode);
            }
        }
        result[dim] = roots;
    }

    return result;
}

export function getBestPlayableFile(item: CatalogMediaItemDto): CatalogFileSummaryDto | null {
    if (!item.files || item.files.length === 0) return null;
    return item.files.find(f => f.fileStatus === 'Online') ?? item.files[0];
}

export function toPlayableSong(item: CatalogMediaItemDto): Song | null {
    const file = getBestPlayableFile(item);
    if (!file) return null;
    const primaryGenre = item.taxonomies.find(t => t.dimension === 'genre' || t.dimension === 'topic')?.name;
    return {
        id: file.id,
        title: item.canonicalTitle,
        artist: item.people.length > 0 ? item.people.map(p => p.name).join(', ') : 'Unknown',
        album: item.collectionTitle || '',
        genre: primaryGenre,
        duration: item.durationMs ? Math.round(item.durationMs / 1000) : 0,
        filePath: file.filePath,
    };
}

// ---------- Catalog Endpoints (/api/catalog) ----------

export async function searchCatalogGet(params: CatalogGetSearchParams): Promise<MediaCatalogSearchResult> {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    if (params.personId != null) qs.set('personId', String(params.personId));
    if (params.person) qs.set('person', params.person);
    if (params.personRole) qs.set('personRole', params.personRole);
    if (params.collectionId != null) qs.set('collectionId', String(params.collectionId));
    if (params.collection) qs.set('collection', params.collection);
    if (params.mediaType) qs.set('mediaType', params.mediaType);
    if (params.contentKind) qs.set('contentKind', params.contentKind);
    if (params.region) qs.set('region', params.region);
    if (params.language) qs.set('language', params.language);
    if (params.taxonomyNodeId) {
        for (const id of params.taxonomyNodeId) qs.append('taxonomyNodeId', String(id));
    }
    if (params.taxonomy) {
        for (const t of params.taxonomy) qs.append('taxonomy', t);
    }
    if (params.includeSubtree !== undefined) qs.set('includeSubtree', String(params.includeSubtree));
    if (params.tagNamespace) qs.set('tagNamespace', params.tagNamespace);
    if (params.tagKey) qs.set('tagKey', params.tagKey);
    if (params.tagValue) qs.set('tagValue', params.tagValue);
    if (params.tagMin != null) qs.set('tagMin', String(params.tagMin));
    if (params.tagMax != null) qs.set('tagMax', String(params.tagMax));
    if (params.onlyOnline !== undefined) qs.set('onlyOnline', String(params.onlyOnline));
    if (params.sortBy) qs.set('sortBy', params.sortBy);
    if (params.sortDirection) qs.set('sortDirection', params.sortDirection);
    if (params.page != null) qs.set('page', String(params.page));
    if (params.pageSize != null) qs.set('pageSize', String(params.pageSize));

    const { data } = await api.get<MediaCatalogSearchResult>(`/catalog/search?${qs.toString()}`);
    return data;
}

export async function searchCatalog(request: MediaCatalogSearchRequest): Promise<MediaCatalogSearchResult> {
    const { data } = await api.post<MediaCatalogSearchResult>('/catalog/search', request);
    return data;
}

export async function searchCatalogByPerson(
    personOrId: string | number,
    options: Omit<MediaCatalogSearchRequest, 'person' | 'personId'> = {}
): Promise<MediaCatalogSearchResult> {
    const req: MediaCatalogSearchRequest = typeof personOrId === 'number'
        ? { ...options, personId: personOrId }
        : { ...options, person: personOrId };
    return searchCatalog(req);
}

export async function searchCatalogByCollection(
    collectionOrId: string | number,
    options: Omit<MediaCatalogSearchRequest, 'collection' | 'collectionId'> = {}
): Promise<MediaCatalogSearchResult> {
    const req: MediaCatalogSearchRequest = typeof collectionOrId === 'number'
        ? { ...options, collectionId: collectionOrId }
        : { ...options, collection: collectionOrId };
    return searchCatalog(req);
}

export async function getZeroMissInbox(
    page = 1,
    pageSize = 50,
    onlyOnline = true
): Promise<MediaCatalogSearchResult> {
    const { data } = await api.get<MediaCatalogSearchResult>('/catalog/inbox/zero-miss', {
        params: { page, pageSize, onlyOnline },
    });
    return data;
}

export async function getCatalogItem(id: number): Promise<CatalogMediaItemDto> {
    const { data } = await api.get<CatalogMediaItemDto>(`/catalog/items/${id}`);
    return data;
}

// ---------- Taxonomy Endpoints (/api/taxonomy) ----------

export async function getTaxonomyNodes(dimension?: string): Promise<TaxonomyNodeDto[]> {
    const { data } = await api.get<TaxonomyNodeDto[]>('/taxonomy/nodes', {
        params: dimension ? { dimension } : undefined,
    });
    return data;
}

export async function resolveTaxonomy(
    term: string,
    dimension?: string,
    includeSubtree = true
): Promise<TaxonomyResolutionResult> {
    const { data } = await api.get<TaxonomyResolutionResult>('/taxonomy/resolve', {
        params: { term, dimension: dimension || undefined, includeSubtree },
    });
    return data;
}

export async function createTaxonomyNode(request: TaxonomyNodeUpsertRequest): Promise<TaxonomyNodeDto> {
    const { data } = await api.post<TaxonomyNodeDto>('/taxonomy/nodes', request);
    return data;
}

export async function updateTaxonomyNode(id: number, request: TaxonomyNodeUpsertRequest): Promise<TaxonomyNodeDto> {
    const { data } = await api.put<TaxonomyNodeDto>(`/taxonomy/nodes/${id}`, request);
    return data;
}

export async function deleteTaxonomyNode(id: number): Promise<void> {
    await api.delete(`/taxonomy/nodes/${id}`);
}

export async function attachTaxonomyNode(
    mediaItemId: number,
    taxonomyNodeId: number,
    source = 'Manual'
): Promise<{ mediaItemId: number; taxonomyNodeId: number; attached: boolean }> {
    const { data } = await api.post<{ mediaItemId: number; taxonomyNodeId: number; attached: boolean }>(
        `/taxonomy/items/${mediaItemId}/nodes/${taxonomyNodeId}`,
        null,
        { params: { source } }
    );
    return data;
}

export async function detachTaxonomyNode(mediaItemId: number, taxonomyNodeId: number): Promise<void> {
    await api.delete(`/taxonomy/items/${mediaItemId}/nodes/${taxonomyNodeId}`);
}

export function extractApiErrorMessage(err: unknown, fallback: string): string {
    if (typeof err === 'object' && err !== null) {
        const response = (err as { response?: { data?: unknown } }).response;
        const data = response?.data;
        if (typeof data === 'string' && data.trim()) {
            return data;
        }
        if (typeof data === 'object' && data !== null && 'message' in data) {
            const msg = (data as { message?: unknown }).message;
            if (typeof msg === 'string' && msg.trim()) {
                return msg;
            }
        }
        if (err instanceof Error && err.message) {
            return err.message;
        }
    }
    return fallback;
}

// ---------- Virtual Collections Endpoints (/api/virtual-collections) ----------

export async function listVirtualCollections(): Promise<VirtualCollectionDto[]> {
    const { data } = await api.get<VirtualCollectionDto[]>('/virtual-collections');
    return data;
}

export async function getVirtualCollection(id: number): Promise<VirtualCollectionDto> {
    const { data } = await api.get<VirtualCollectionDto>(`/virtual-collections/${id}`);
    return data;
}

export async function createVirtualCollection(
    request: VirtualCollectionUpsertRequest
): Promise<VirtualCollectionDto> {
    const { data } = await api.post<VirtualCollectionDto>('/virtual-collections', request);
    return data;
}

export async function updateVirtualCollection(
    id: number,
    request: VirtualCollectionUpsertRequest
): Promise<VirtualCollectionDto> {
    const { data } = await api.put<VirtualCollectionDto>(`/virtual-collections/${id}`, request);
    return data;
}

export async function deleteVirtualCollection(id: number): Promise<void> {
    await api.delete(`/virtual-collections/${id}`);
}

export async function executeVirtualCollection(
    id: number,
    page = 1,
    pageSize = 50
): Promise<VirtualCollectionExecutionResult> {
    const { data } = await api.get<VirtualCollectionExecutionResult>(`/virtual-collections/${id}/items`, {
        params: { page, pageSize },
    });
    return data;
}
