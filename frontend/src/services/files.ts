import api from './api';

export interface FileItem {
    name: string;
    type: 'Source' | 'Directory' | 'File';
    path: string;
    sourceId: number;
}

export const browseFiles = async (sourceId?: number, path: string = '') => {
    const params = new URLSearchParams();
    if (sourceId) params.append('sourceId', sourceId.toString());
    if (path) params.append('path', path);

    const { data } = await api.get<FileItem[]>(`/files/browse?${params.toString()}`);
    return data;
};

export const createDirectory = async (sourceId: number, path: string) => {
    await api.post('/files/mkdir', { sourceId, path });
};

export const uploadFile = async (sourceId: number, path: string, file: File, onProgress?: (percent: number) => void, signal?: AbortSignal) => {
    const formData = new FormData();
    // Path should be directory path
    formData.append('file', file);

    await api.post(`/files/upload?sourceId=${sourceId}&path=${encodeURIComponent(path)}`, formData, {
        headers: {
            'Content-Type': 'multipart/form-data',
        },
        timeout: 3600000, // 1 Hour
        onUploadProgress: (progressEvent) => {
            if (onProgress && progressEvent.total) {
                const percent = Math.round((progressEvent.loaded * 100) / progressEvent.total);
                onProgress(percent);
            }
        },
        signal // Pass abort signal
    });
};

export const deleteFile = async (sourceId: number, path: string, isDirectory: boolean) => {
    await api.post('/files/delete', { sourceId, path, isDirectory });
};

export interface FileShareResponse {
    shareToken: string;
    expiresAt: number;
    shortCode?: string;
    sharePath?: string;
    streamPath?: string;
    downloadPath?: string;
}

export interface SharedFileMeta {
    shortCode: string;
    fileName: string;
    sizeBytes: number | null;
    contentType: string;
    mediaKind: 'video' | 'audio' | 'image' | 'other';
    expiresAt: number;
    expiresAtUtc: string;
    streamUrl: string;
    downloadUrl: string;
}

export interface SharedFileMetaResult {
    ok: boolean;
    status: number;
    data?: SharedFileMeta;
    errorCode?: string;
    errorMessage?: string;
}

export const createFileShareLink = async (
    sourceId: number,
    path: string,
    expiresInHours: number = 24
): Promise<FileShareResponse> => {
    const { data } = await api.post<FileShareResponse>('/files/share', { sourceId, path, expiresInHours });
    return data;
};

export const revokeFileShareLink = async (code: string): Promise<void> => {
    await api.delete(`/files/share/${encodeURIComponent(code)}`);
};

/**
 * Anonymous metadata fetch using native fetch (bypassing auth interceptors) so
 * expired/missing share links never disturb an existing browser login session.
 */
export const getSharedFileMeta = async (code: string, signal?: AbortSignal): Promise<SharedFileMetaResult> => {
    const resp = await fetch(`/api/files/shared/${encodeURIComponent(code)}/meta`, {
        method: 'GET',
        credentials: 'omit',
        headers: { Accept: 'application/json' },
        signal,
    });
    if (resp.ok) {
        const data = (await resp.json()) as SharedFileMeta;
        return { ok: true, status: resp.status, data };
    }
    let errorCode: string | undefined;
    let errorMessage: string | undefined;
    try {
        const body = await resp.json();
        errorCode = body?.error;
        errorMessage = body?.message;
    } catch {
        // Ignore non-JSON error payloads
    }
    return { ok: false, status: resp.status, errorCode, errorMessage };
};
