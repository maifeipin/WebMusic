import axios from 'axios';
import { fetchSongsByIdsBatched, IDS_BATCH_SIZE } from '../utils/batchIds';

let currentCsrfToken: string | null = null;
let csrfHydrationPromise: Promise<string | null> | null = null;

export function setCsrfToken(token: string | null) {
    currentCsrfToken = token;
}

export function getCsrfToken(): string | null {
    return currentCsrfToken;
}

export const api = axios.create({
    baseURL: '/api',
    withCredentials: true,
});

export interface AuthMeResponse {
    authenticated: boolean;
    username?: string;
    role?: string;
    isAdmin?: boolean;
    authType?: string;
    csrfToken?: string | null;
    expiresAtEpochSec?: number | null;
    oidcEnabled: boolean;
    legacyPasswordLoginEnabled: boolean;
}

export const getAuthMe = async (): Promise<AuthMeResponse> => {
    const res = await api.get<AuthMeResponse>('/auth/me');
    setCsrfToken(res.data.authenticated ? (res.data.csrfToken ?? null) : null);
    return res.data;
};

export const hydrateCsrfToken = async (): Promise<string | null> => {
    if (csrfHydrationPromise) return csrfHydrationPromise;
    csrfHydrationPromise = getAuthMe()
        .then((data) => (data.authenticated ? (data.csrfToken ?? null) : null))
        .catch(() => null)
        .finally(() => {
            csrfHydrationPromise = null;
        });
    return csrfHydrationPromise;
};

const isUnsafeMethod = (method?: string) => {
    const upper = (method || 'GET').toUpperCase();
    return upper !== 'GET' && upper !== 'HEAD' && upper !== 'OPTIONS';
};

api.interceptors.request.use(async (config: any) => {
    config.withCredentials = true;

    const legacyToken = localStorage.getItem('token');
    if (legacyToken) {
        config.headers.Authorization = `Bearer ${legacyToken}`;
    }

    if (isUnsafeMethod(config.method)) {
        let csrf = currentCsrfToken;
        if (!csrf && !legacyToken && !String(config.url || '').includes('/auth/login')) {
            csrf = await hydrateCsrfToken();
        }
        if (csrf) {
            config.headers['X-CSRF-Token'] = csrf;
        }
    }

    return config;
});

// Response Interceptor for 401 & stale CSRF recovery
api.interceptors.response.use(
    (response) => response,
    async (error) => {
        const status = error.response?.status;
        const originalConfig = error.config;

        // If a CSRF token went stale (e.g., cross-tab login), refresh once and retry safely
        if (
            status === 403 &&
            originalConfig &&
            !originalConfig._csrfRetried &&
            isUnsafeMethod(originalConfig.method) &&
            typeof error.response?.data?.message === 'string' &&
            error.response.data.message.toLowerCase().includes('csrf')
        ) {
            originalConfig._csrfRetried = true;
            const refreshedCsrf = await hydrateCsrfToken();
            if (refreshedCsrf) {
                originalConfig.headers = originalConfig.headers || {};
                originalConfig.headers['X-CSRF-Token'] = refreshedCsrf;
                return api.request(originalConfig);
            }
        }

        if (status === 401) {
            const reqUrl = String(originalConfig?.url || '');
            if (!reqUrl.includes('/auth/me') && !reqUrl.includes('/auth/login')) {
                setCsrfToken(null);
                localStorage.removeItem('token');
                window.dispatchEvent(new CustomEvent('webmusic:auth-unauthorized'));
            }
        }
        return Promise.reject(error);
    }
);

export const getAuthConfig = () => api.get<{ oidcEnabled: boolean; legacyPasswordLoginEnabled: boolean }>('/auth/config');
export const login = (username: string, password: string, captchaId?: string, captchaAnswer?: string) => api.post('/auth/login', { username, password, captchaId, captchaAnswer });
export const logoutSession = () => api.post<{ ok: boolean; endSessionUrl?: string | null }>('/auth/logout');
export const createStreamTicket = (mediaId: number) => api.post<{ ticket: string; expiresAt: string; expiresAtEpochSec: number }>(`/media/stream/${mediaId}/ticket`).then(r => r.data);
export const changePassword = (data: any) => api.post('/auth/change-password', data);
export const getStats = () => api.get('/media/stats');
export const getFiles = (params: any, signal?: AbortSignal) => api.get('/media', { params, signal });
export const getSongsByIds = async (ids: number[]) => {
    if (!ids || ids.length === 0) {
        return { data: [] as any[] };
    }
    if (ids.length <= IDS_BATCH_SIZE) {
        return api.post('/media/list/ids', ids);
    }
    const merged = await fetchSongsByIdsBatched<any>(
        ids,
        async (batch) => {
            const res = await api.post('/media/list/ids', batch);
            return Array.isArray(res.data) ? res.data : [];
        },
        IDS_BATCH_SIZE
    );
    return { data: merged };
};
export const getDirectoryIds = (params: {
    path?: string;
    sourceId?: number;
    recursive?: boolean;
    mediaType?: string;
    search?: string;
    sortBy?: string;
    sortDirection?: string;
}) => api.get<number[]>('/media/directory/ids', { params });
export const updateMedia = (id: number, data: { title?: string; artist?: string; album?: string; genre?: string; coverArt?: string }) => api.put(`/media/${id}`, data);
export const deleteMedia = (id: number, force = false, permanent = false) => api.delete(`/media/${id}?force=${force}&permanent=${permanent}`);
export const getDeletedFiles = (params: any = {}) => api.get('/media', { params: { ...params, onlyDeleted: true } });
export const restoreMedia = (id: number) => api.post(`/media/${id}/restore`);
export const batchRestoreMedia = (ids: number[]) => api.post('/media/batch-restore', ids);
export const getSources = () => api.get('/scan/sources');
export const addSource = (data: any, force = false) => api.post(`/scan/sources?force=${force}`, data);
export const deleteSource = (id: number) => api.delete(`/scan/sources/${id}`);
export const startScan = (id: number) => api.post(`/scan/start/${id}`);

export interface BackfillStartParams {
    /** 0 = every pending row. */
    maxFiles?: number;
    batch?: number;
    commitEvery?: number;
    maxAttempts?: number;
    mediaType?: string;
    stampMissing?: boolean;
    retryInRun?: boolean;
}

/**
 * Queues a resumable audio-metadata backfill. Returns 202 immediately; the run happens on a
 * dedicated background service and is not bound by the request timeout. A second call while a run
 * is active for the same source returns 409.
 */
export const backfillAudioMetadata = (id: number, params: BackfillStartParams = {}) =>
    api.post(`/scan/backfill-audio-metadata/${id}`, null, { params });

export const getBackfillStatus = (id: number) => api.get(`/scan/backfill-audio-metadata/status/${id}`);
export const getAllBackfillStatus = () => api.get('/scan/backfill-audio-metadata/status');
export const cancelBackfill = (id: number) => api.post(`/scan/backfill-audio-metadata/cancel/${id}`);

export const getScanStatus = () => api.get('/scan/status');

export const getCredentials = () => api.get('/credentials');
export const addCredential = (data: any) => api.post('/credentials', data);
export const deleteCredential = (id: number) => api.delete(`/credentials/${id}`);
export const testCredential = (data: any) => api.post('/credentials/test', data);
export const getGroups = (groupBy: string) => api.get(`/media/groups?groupBy=${groupBy}`);
export const getDirectory = (
    path: string,
    options?: { sourceId?: number; mediaType?: string; foldersOnly?: boolean }
) => api.get('/media/directory', {
    params: {
        path,
        ...(options?.sourceId != null ? { sourceId: options.sourceId } : {}),
        ...(options?.mediaType ? { mediaType: options.mediaType } : {}),
        ...(options?.foldersOnly ? { foldersOnly: true } : {})
    }
});
export const browse = (data: { credentialId: number; path?: string }) => api.post('/scan/browse', data);

// User / History / Favorites
export const addToHistory = (id: number) => api.post(`/user/history/${id}`);
export const getHistory = (page = 1, pageSize = 50) => api.get(`/user/history?page=${page}&pageSize=${pageSize}`);
export const getHistoryIds = (mediaType?: string) =>
    api.get<number[]>('/user/history/ids', { params: mediaType ? { mediaType } : undefined });
export const toggleFavorite = (id: number) => api.post(`/user/favorite/${id}`);
export const getFavorites = (page = 1, pageSize = 50) => api.get(`/user/favorites?page=${page}&pageSize=${pageSize}`);
export const getFavoriteIds = (mediaType?: string) =>
    api.get<number[]>('/user/favorites/ids', { params: mediaType ? { mediaType } : undefined });
export const getUserStats = () => api.get('/user/stats');
export const exportFavorites = () => api.get('/user/favorites/export', { responseType: 'blob' });
export const importFavorites = (formData: FormData) => api.post('/user/favorites/import', formData, { headers: { 'Content-Type': 'multipart/form-data' } });

// Full Data Backup
export const exportData = () => api.get('/data/export', { responseType: 'blob' });
export const importData = (formData: FormData, mode: number) => api.post(`/data/import?mode=${mode}`, formData, { headers: { 'Content-Type': 'multipart/form-data' } });

// Playlists
export const getPlaylists = (type: 'normal' | 'shared' | 'all' = 'normal') => api.get(`/playlist?type=${type}`);
export const getPlaylist = (id: number) => api.get(`/playlist/${id}`);
export const createPlaylist = (name: string) => api.post('/playlist', { name });
export const deletePlaylist = (id: number) => api.delete(`/playlist/${id}`);
export const updatePlaylist = (id: number, data: { name?: string; coverArt?: string }) => api.put(`/playlist/${id}`, data);
export const addSongsToPlaylist = (id: number, mediaFileIds: number[]) => api.post(`/playlist/${id}/songs`, mediaFileIds);
export const removeSongsFromPlaylist = (id: number, mediaFileIds: number[]) => api.delete(`/playlist/${id}/songs?ids=${mediaFileIds.join(',')}`);

// Sharing
export const sharePlaylist = (id: number, options?: { name?: string; songIds?: number[]; password?: string; expiresInDays?: number }) =>
    api.post(`/playlist/${id}/share`, options || {});
export const revokePlaylistShare = (id: number) => api.delete(`/playlist/${id}/share`);
// Note: getSharedPlaylist doesn't need auth; grantSharedPlaylistAccess uses `api` so logged-in admins
// testing a password-protected share link in the same browser also attach X-CSRF-Token automatically.
export const getSharedPlaylist = (token: string) => axios.get(`/api/playlist/shared/${token}`, { withCredentials: true });
export const grantSharedPlaylistAccess = (token: string, password: string) =>
    api.post(`/playlist/shared/${token}/access`, { password });

// Tags
export const suggestTags = (songIds: number[], prompt: string, model = 'gemini-2.0-flash-exp') => api.post('/tags/suggest', { songIds, prompt, model });
export const startBatch = (songIds: number[], prompt: string, model = 'gemini-2.0-flash-lite-preview-02-05') => api.post('/tags/batch/start', { songIds, prompt, model });
export const getBatchStatus = (batchId: string) => api.get(`/tags/batch/${batchId}`);

export interface Lyric {
    id: number;
    content: string; // LRC
    language: string;
    source: string;
    Title?: string;
    Artist?: string;
    version: string;
}

// Lyrics
export const getAiStatus = () => api.get<{ available: boolean }>('/lyrics/status').then(r => r.data);
export const getLyrics = (mediaId: number) => api.get<Lyric>(`/lyrics/${mediaId}`).then(r => r.data);
export const generateLyrics = (mediaId: number, lang?: string, prompt?: string) => api.post<Lyric>(`/lyrics/${mediaId}/generate`, {}, { params: { lang, prompt } }).then(r => r.data);
export const startLyricsBatch = async (songIds: number[], force: boolean = false, language: string = 'en') => {
    const { data } = await api.post('/lyrics/batch/start', { songIds, force, language });
    return data;
};

export const saveLyrics = (mediaId: number, content: string, source?: string, version?: string) =>
    api.post<Lyric>(`/lyrics/${mediaId}/save`, { content, source, version }).then(r => r.data);

export const deleteLyrics = (mediaId: number) =>
    api.delete<{ success: boolean; deleted: boolean }>(`/lyrics/${mediaId}`).then(r => r.data);

export const optimizeLyrics = async (lrcContent: string, mediaId?: number) => {
    const { data } = await api.post('/lyrics/optimize', { lrcContent, mediaId });
    return data.content;
};
export const applyTags = (updates: any[]) => api.post('/tags/apply', updates);

// Conservative metadata enrichment for favorite tracks missing a cover or lyrics
export const getFavoritesEnrichmentPreview = () => api.get<{ total: number; scope: string }>('/enrichment/favorites/preview').then(r => r.data);
export const startFavoritesEnrichment = (batchSize?: number) => api.post<{ batchId: string | null; total: number; message: string }>(`/enrichment/favorites/start${batchSize ? `?batchSize=${batchSize}` : ''}`).then(r => r.data);
export const retryFailedFavoritesEnrichment = (batchSize?: number) => api.post<{ batchId: string | null; total: number; message: string }>(`/enrichment/favorites/retry-failed${batchSize ? `?batchSize=${batchSize}` : ''}`).then(r => r.data);
export const getEnrichmentStatus = (batchId: string) => api.get<{ batchId: string; total: number; processed: number; success?: number; updated?: number; matchedWithoutAssets?: number; failed: number; unmatched?: number; skipped?: number; cursor?: number; status: string }>(`/enrichment/${batchId}`).then(r => r.data);


// User Management (Admin)
export const getUsers = () => api.get<{ id: number; username: string }[]>('/users').then(r => r.data);
export const adminResetPassword = (id: number, newPassword: string) => api.post(`/users/${id}/reset-password`, { newPassword });
export const createUser = (data: any) => api.post('/users', data);
export const deleteUser = (id: number) => api.delete(`/users/${id}`);

export interface PluginDefinition {
    id: number;
    name: string;
    description: string;
    baseUrl: string;
    entryPath: string;
    icon: string;
    isEnabled: boolean;
    createdAt: string;
}

export const getPlugins = () => api.get<PluginDefinition[]>('/plugins').then(r => r.data);
export const addPlugin = (data: Partial<PluginDefinition>) => api.post('/plugins', data).then(r => r.data);
export const deletePlugin = (id: number) => api.delete(`/plugins/${id}`);

export const getDuplicates = (path?: string) => api.get<any[]>('/duplicates', { params: { path } });
export const cleanupDuplicates = (ids: number[]) => api.post<{ successCount: number; failedCount: number }>('/duplicates/cleanup', ids);

export const getStorageStats = () => api.get('/media/stats');

// TV / Browserless Device QR & Login-Code Authorization
export interface DeviceAuthInfo {
    userCode: string;
    deviceName: string;
    clientIp?: string | null;
    status: 'pending' | 'approved' | 'denied' | 'expired' | 'consumed' | 'not_found';
    remainingSeconds: number;
    expiresAtEpochSec: number;
}

export const getDeviceAuthInfo = (code: string) =>
    api.get<DeviceAuthInfo>('/auth/device/info', { params: { code } }).then(r => r.data);

export const approveDeviceAuth = (code: string) =>
    api.post<{ ok: boolean; status: string }>('/auth/device/approve', { code }).then(r => r.data);

export const denyDeviceAuth = (code: string) =>
    api.post<{ ok: boolean; status: string }>('/auth/device/deny', { code }).then(r => r.data);

export default api;
