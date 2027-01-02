import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useParams } from 'react-router-dom';
import {
    AlertTriangle,
    Check,
    Clock,
    Copy,
    Download,
    ExternalLink,
    File as FileIcon,
    Film,
    Image as ImageIcon,
    Link2,
    Loader2,
    Music,
    RefreshCw,
} from 'lucide-react';
import { getSharedFileMeta, type SharedFileMeta } from '../services/files';

function formatBytes(bytes: number | null): string {
    if (bytes === null || bytes < 0) return '未知大小';
    if (bytes === 0) return '0 B';
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let value = bytes;
    let unitIndex = 0;
    while (value >= 1024 && unitIndex < units.length - 1) {
        value /= 1024;
        unitIndex++;
    }
    return `${value.toFixed(unitIndex >= 2 ? 1 : 0)} ${units[unitIndex]}`;
}

function formatRemaining(expiresAtEpochSec: number): string {
    const diffSec = expiresAtEpochSec - Math.floor(Date.now() / 1000);
    if (diffSec <= 0) return '已过期';
    const days = Math.floor(diffSec / 86400);
    const hours = Math.floor((diffSec % 86400) / 3600);
    const minutes = Math.floor((diffSec % 3600) / 60);
    if (days > 0) return `剩余 ${days} 天 ${hours} 小时`;
    if (hours > 0) return `剩余 ${hours} 小时 ${minutes} 分钟`;
    return `剩余 ${Math.max(1, minutes)} 分钟`;
}

function formatExpiryDate(expiresAtEpochSec: number): string {
    const date = new Date(expiresAtEpochSec * 1000);
    return date.toLocaleString('zh-CN', {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
    });
}

async function copyTextSafe(text: string): Promise<boolean> {
    try {
        if (navigator.clipboard && window.isSecureContext) {
            await navigator.clipboard.writeText(text);
            return true;
        }
    } catch {
        // Fall through to legacy textarea copy
    }
    try {
        const textarea = document.createElement('textarea');
        textarea.value = text;
        textarea.style.position = 'fixed';
        textarea.style.left = '-9999px';
        textarea.style.top = '0';
        document.body.appendChild(textarea);
        textarea.focus();
        textarea.select();
        const ok = document.execCommand('copy');
        document.body.removeChild(textarea);
        return ok;
    } catch {
        return false;
    }
}

export default function SharedFilePage() {
    const { code } = useParams<{ code: string }>();
    const [meta, setMeta] = useState<SharedFileMeta | null>(null);
    const [loading, setLoading] = useState(true);
    const [errorTitle, setErrorTitle] = useState<string | null>(null);
    const [errorDetail, setErrorDetail] = useState<string | null>(null);
    const [canRetry, setCanRetry] = useState(false);

    const [playbackFailed, setPlaybackFailed] = useState(false);
    const [playbackErrorDetail, setPlaybackErrorDetail] = useState<string | null>(null);
    const [copiedKind, setCopiedKind] = useState<'stream' | 'share' | null>(null);
    const [copyFallback, setCopyFallback] = useState<{ label: string; url: string } | null>(null);
    const videoRef = useRef<HTMLVideoElement | null>(null);
    const audioRef = useRef<HTMLAudioElement | null>(null);

    const loadMeta = useCallback(async (signal?: AbortSignal) => {
        if (!code) {
            setErrorTitle('分享链接无效');
            setErrorDetail('缺少有效的分享编号。');
            setCanRetry(false);
            setLoading(false);
            return;
        }

        setLoading(true);
        setErrorTitle(null);
        setErrorDetail(null);
        setCanRetry(false);
        setPlaybackFailed(false);
        setPlaybackErrorDetail(null);
        setCopyFallback(null);

        try {
            const res = await getSharedFileMeta(code, signal);
            if (signal?.aborted) return;

            if (res.ok && res.data) {
                setMeta(res.data);
                document.title = `${res.data.fileName} - WebMusic 分享`;
            } else if (res.status === 410) {
                setMeta(null);
                if (res.errorCode === 'revoked') {
                    setErrorTitle('分享链接已被撤销');
                    setErrorDetail('文件所有者已主动取消此次分享。');
                } else {
                    setErrorTitle('分享链接已过期');
                    setErrorDetail('该临时分享链接已超过有效期，请联系分享者重新生成。');
                }
            } else if (res.status === 404) {
                setMeta(null);
                setErrorTitle('分享内容不存在');
                setErrorDetail(res.errorMessage || '链接无效，或原始文件已被移动或删除。');
            } else {
                setMeta(null);
                setErrorTitle('暂时无法加载分享文件');
                setErrorDetail(res.errorMessage || `服务返回状态码 ${res.status}，请稍后重试。`);
                setCanRetry(true);
            }
        } catch (err: any) {
            if (err?.name === 'AbortError') return;
            setMeta(null);
            setErrorTitle('网络连接失败');
            setErrorDetail('无法连接到媒体服务器，请检查网络后重试。');
            setCanRetry(true);
        } finally {
            if (!signal?.aborted) {
                setLoading(false);
            }
        }
    }, [code]);

    useEffect(() => {
        const controller = new AbortController();
        loadMeta(controller.signal);
        return () => controller.abort();
    }, [loadMeta]);

    const fileExtension = useMemo(() => {
        if (!meta?.fileName) return '';
        const dot = meta.fileName.lastIndexOf('.');
        return dot >= 0 ? meta.fileName.slice(dot + 1).toUpperCase() : '';
    }, [meta?.fileName]);

    const absoluteStreamUrl = useMemo(() => {
        if (!meta) return '';
        return `${window.location.origin}${meta.streamUrl}`;
    }, [meta]);

    const absoluteShareUrl = useMemo(() => {
        if (!meta) return window.location.href;
        return `${window.location.origin}/f/${meta.shortCode}`;
    }, [meta]);

    const recheckShareAvailability = useCallback(async (): Promise<boolean> => {
        if (!code) return false;
        try {
            const res = await getSharedFileMeta(code);
            if (res.ok) return false;
            if (res.status === 410) {
                setMeta(null);
                if (res.errorCode === 'revoked') {
                    setErrorTitle('分享链接已被撤销');
                    setErrorDetail('文件所有者已主动取消此次分享。');
                } else {
                    setErrorTitle('分享链接已过期');
                    setErrorDetail('该临时分享链接已超过有效期，请联系分享者重新生成。');
                }
                setCanRetry(false);
                return true;
            }
            if (res.status === 404) {
                setMeta(null);
                setErrorTitle('分享内容不可用');
                setErrorDetail(res.errorMessage || '链接已失效，或原始文件已被移动或删除。');
                setCanRetry(false);
                return true;
            }
        } catch {
            // Keep existing media error fallback when re-check itself hits network error
        }
        return false;
    }, [code]);

    const handleCopy = async (kind: 'stream' | 'share') => {
        const target = kind === 'stream' ? absoluteStreamUrl : absoluteShareUrl;
        const label = kind === 'stream' ? '播放直链' : '分享链接';
        const ok = await copyTextSafe(target);
        if (ok) {
            setCopyFallback(null);
            setCopiedKind(kind);
            window.setTimeout(() => {
                setCopiedKind((prev) => (prev === kind ? null : prev));
            }, 2200);
        } else {
            setCopiedKind(null);
            setCopyFallback({ label, url: target });
        }
    };

    const handleVideoError = async () => {
        const err = videoRef.current?.error;
        if (await recheckShareAvailability()) return;

        setPlaybackFailed(true);
        if (err?.code === MediaError.MEDIA_ERR_SRC_NOT_SUPPORTED || err?.code === MediaError.MEDIA_ERR_DECODE) {
            setPlaybackErrorDetail(
                '当前浏览器不支持直接解码该视频编码或容器（例如 AV1 / HEVC / MKV 或 Opus 音轨）。您可以直接下载原文件，或复制播放直链后使用 VLC / Infuse / PotPlayer 打开。'
            );
        } else if (err?.code === MediaError.MEDIA_ERR_NETWORK) {
            setPlaybackErrorDetail('视频流加载中断，请检查网络连接后点击刷新重试，或直接下载原文件。');
        } else {
            setPlaybackErrorDetail('浏览器暂时无法播放该视频，建议下载原文件或使用外部播放器（VLC / Infuse / PotPlayer）打开播放直链。');
        }
    };

    const handleAudioError = async () => {
        const err = audioRef.current?.error;
        if (await recheckShareAvailability()) return;

        setPlaybackFailed(true);
        if (err?.code === MediaError.MEDIA_ERR_SRC_NOT_SUPPORTED || err?.code === MediaError.MEDIA_ERR_DECODE) {
            setPlaybackErrorDetail('当前浏览器不支持直接解码该音频格式，建议点击下方「下载原文件」或复制播放直链用本地播放器打开。');
        } else {
            setPlaybackErrorDetail('音频加载失败，可能是网络波动或链接已失效，请重试或直接下载原文件。');
        }
    };

    const handleImageError = async () => {
        if (await recheckShareAvailability()) return;

        setPlaybackFailed(true);
        setPlaybackErrorDetail('图片预览加载失败，请检查网络连接或直接点击下方「下载原文件」。');
    };

    const mediaBadge = useMemo(() => {
        switch (meta?.mediaKind) {
            case 'video':
                return { label: '视频', icon: <Film className="w-3.5 h-3.5" />, tone: 'bg-purple-500/15 text-purple-300 border-purple-500/30' };
            case 'audio':
                return { label: '音频', icon: <Music className="w-3.5 h-3.5" />, tone: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/30' };
            case 'image':
                return { label: '图片', icon: <ImageIcon className="w-3.5 h-3.5" />, tone: 'bg-sky-500/15 text-sky-300 border-sky-500/30' };
            default:
                return { label: '文件', icon: <FileIcon className="w-3.5 h-3.5" />, tone: 'bg-zinc-500/15 text-zinc-300 border-zinc-500/30' };
        }
    }, [meta?.mediaKind]);

    return (
        <div className="min-h-screen bg-[#090b10] text-zinc-100 flex flex-col selection:bg-emerald-500/30">
            {/* Ambient background glow */}
            <div className="pointer-events-none fixed inset-0 overflow-hidden">
                <div className="absolute -top-40 left-1/2 -translate-x-1/2 w-[720px] h-[360px] rounded-full bg-emerald-500/10 blur-[120px]" />
                <div className="absolute bottom-0 right-0 w-[420px] h-[320px] rounded-full bg-indigo-500/10 blur-[120px]" />
            </div>

            {/* Header */}
            <header className="relative z-10 border-b border-white/[0.07] bg-black/40 backdrop-blur-md">
                <div className="max-w-5xl mx-auto px-4 sm:px-6 h-14 flex items-center justify-between gap-3">
                    <div className="flex items-center gap-2.5 min-w-0">
                        <div className="w-7 h-7 rounded-lg bg-gradient-to-br from-emerald-400 to-teal-600 flex items-center justify-center shadow-lg shadow-emerald-900/40 shrink-0">
                            <Film className="w-4 h-4 text-black" />
                        </div>
                        <span className="font-semibold tracking-tight text-sm sm:text-base text-white truncate">
                            WebMusic 媒体分享
                        </span>
                    </div>

                    {meta && (
                        <div className="flex items-center gap-1.5 text-xs text-zinc-400 shrink-0">
                            <Clock className="w-3.5 h-3.5 text-emerald-400" />
                            <span>{formatRemaining(meta.expiresAt)}</span>
                        </div>
                    )}
                </div>
            </header>

            {/* Main */}
            <main className="relative z-10 flex-1 w-full max-w-5xl mx-auto px-4 sm:px-6 py-6 sm:py-10 flex flex-col justify-center">
                {loading ? (
                    <div className="flex flex-col items-center justify-center py-24 gap-4 text-zinc-400">
                        <Loader2 className="w-8 h-8 animate-spin text-emerald-400" />
                        <p className="text-sm">正在加载分享信息...</p>
                    </div>
                ) : errorTitle ? (
                    <div className="max-w-md mx-auto w-full rounded-2xl bg-white/[0.04] border border-white/10 p-7 text-center shadow-2xl">
                        <div className="w-12 h-12 rounded-2xl bg-amber-500/15 border border-amber-500/30 flex items-center justify-center mx-auto mb-4">
                            <AlertTriangle className="w-6 h-6 text-amber-400" />
                        </div>
                        <h1 className="text-lg font-semibold text-white mb-2">{errorTitle}</h1>
                        <p className="text-sm text-zinc-400 leading-relaxed mb-6">{errorDetail}</p>
                        {canRetry && (
                            <button
                                type="button"
                                onClick={() => loadMeta()}
                                className="inline-flex items-center gap-2 px-4 py-2 rounded-xl bg-emerald-500 hover:bg-emerald-400 text-black font-medium text-sm transition"
                            >
                                <RefreshCw className="w-4 h-4" />
                                重新加载
                            </button>
                        )}
                    </div>
                ) : meta ? (
                    <div className="space-y-5">
                        {/* Title & badges */}
                        <div className="space-y-2.5">
                            <div className="flex flex-wrap items-center gap-2">
                                <span className={`inline-flex items-center gap-1.5 px-2.5 py-0.5 rounded-full text-xs font-medium border ${mediaBadge.tone}`}>
                                    {mediaBadge.icon}
                                    {mediaBadge.label}
                                </span>
                                {fileExtension && (
                                    <span className="px-2 py-0.5 rounded-full text-xs font-mono bg-white/[0.06] text-zinc-300 border border-white/10">
                                        {fileExtension}
                                    </span>
                                )}
                                <span className="text-xs text-zinc-400">{formatBytes(meta.sizeBytes)}</span>
                                <span className="text-xs text-zinc-500 hidden sm:inline">·</span>
                                <span className="text-xs text-zinc-500 hidden sm:inline">
                                    有效至 {formatExpiryDate(meta.expiresAt)}
                                </span>
                            </div>

                            <h1 className="text-lg sm:text-2xl font-bold text-white leading-snug break-all">
                                {meta.fileName}
                            </h1>
                        </div>

                        {/* Player / Preview Stage */}
                        {meta.mediaKind === 'video' && (
                            <div className="space-y-3">
                                <div className="relative w-full rounded-2xl overflow-hidden bg-black border border-white/10 shadow-2xl">
                                    <video
                                        ref={videoRef}
                                        src={meta.streamUrl}
                                        controls
                                        playsInline
                                        preload="metadata"
                                        onError={handleVideoError}
                                        className="w-full max-h-[72vh] bg-black block"
                                        {...({ 'webkit-playsinline': 'true', 'x5-playsinline': 'true' } as any)}
                                    />
                                </div>

                                {playbackFailed && (
                                    <div className="rounded-xl bg-amber-500/10 border border-amber-500/30 p-4 flex items-start gap-3">
                                        <AlertTriangle className="w-5 h-5 text-amber-400 shrink-0 mt-0.5" />
                                        <div className="space-y-1.5 text-sm">
                                            <div className="font-medium text-amber-200">浏览器内嵌播放受限</div>
                                            <p className="text-amber-100/80 leading-relaxed text-xs sm:text-sm">
                                                {playbackErrorDetail}
                                            </p>
                                        </div>
                                    </div>
                                )}
                            </div>
                        )}

                        {meta.mediaKind === 'audio' && (
                            <div className="space-y-3">
                                <div className="rounded-2xl bg-white/[0.04] border border-white/10 p-6 sm:p-8 shadow-2xl space-y-5">
                                    <div className="flex items-center gap-4">
                                        <div className="w-16 h-16 rounded-2xl bg-gradient-to-br from-emerald-500/25 to-teal-700/30 border border-emerald-500/30 flex items-center justify-center shrink-0">
                                            <Music className="w-8 h-8 text-emerald-300" />
                                        </div>
                                        <div className="min-w-0">
                                            <div className="text-base sm:text-lg font-semibold text-white truncate">
                                                {meta.fileName}
                                            </div>
                                            <div className="text-xs text-zinc-400 mt-1">
                                                {formatBytes(meta.sizeBytes)} · {meta.contentType}
                                            </div>
                                        </div>
                                    </div>
                                    <audio
                                        ref={audioRef}
                                        src={meta.streamUrl}
                                        controls
                                        preload="metadata"
                                        onError={handleAudioError}
                                        className="w-full"
                                    />
                                </div>

                                {playbackFailed && (
                                    <div className="rounded-xl bg-amber-500/10 border border-amber-500/30 p-4 flex items-start gap-3">
                                        <AlertTriangle className="w-5 h-5 text-amber-400 shrink-0 mt-0.5" />
                                        <div className="space-y-1 text-sm">
                                            <div className="font-medium text-amber-200">音频在线播放受限</div>
                                            <p className="text-amber-100/80 leading-relaxed text-xs sm:text-sm">
                                                {playbackErrorDetail}
                                            </p>
                                        </div>
                                    </div>
                                )}
                            </div>
                        )}

                        {meta.mediaKind === 'image' && (
                            <div className="space-y-3">
                                <div className="rounded-2xl bg-black/70 border border-white/10 p-3 sm:p-5 flex items-center justify-center shadow-2xl">
                                    <img
                                        src={meta.streamUrl}
                                        alt={meta.fileName}
                                        onError={handleImageError}
                                        className="max-h-[72vh] max-w-full rounded-xl object-contain"
                                    />
                                </div>

                                {playbackFailed && (
                                    <div className="rounded-xl bg-amber-500/10 border border-amber-500/30 p-4 flex items-start gap-3">
                                        <AlertTriangle className="w-5 h-5 text-amber-400 shrink-0 mt-0.5" />
                                        <div className="space-y-1 text-sm">
                                            <div className="font-medium text-amber-200">图片预览加载失败</div>
                                            <p className="text-amber-100/80 leading-relaxed text-xs sm:text-sm">
                                                {playbackErrorDetail}
                                            </p>
                                        </div>
                                    </div>
                                )}
                            </div>
                        )}

                        {meta.mediaKind === 'other' && (
                            <div className="rounded-2xl bg-white/[0.04] border border-white/10 p-8 sm:p-10 text-center space-y-3 shadow-2xl">
                                <div className="w-14 h-14 rounded-2xl bg-white/[0.06] border border-white/10 flex items-center justify-center mx-auto">
                                    <FileIcon className="w-7 h-7 text-zinc-300" />
                                </div>
                                <div className="text-base font-medium text-white break-all">{meta.fileName}</div>
                                <p className="text-xs sm:text-sm text-zinc-400">
                                    该文件类型暂不支持浏览器内直接预览，请点击下方按钮下载原文件。
                                </p>
                            </div>
                        )}

                        {/* Action Bar */}
                        <div className="rounded-2xl bg-white/[0.03] border border-white/[0.08] p-4 flex flex-col sm:flex-row sm:items-center justify-between gap-3">
                            <div className="flex flex-wrap items-center gap-2.5">
                                <a
                                    href={meta.downloadUrl}
                                    download={meta.fileName}
                                    className="inline-flex items-center justify-center gap-2 px-4 py-2.5 rounded-xl bg-emerald-500 hover:bg-emerald-400 active:bg-emerald-600 text-black font-semibold text-sm transition shadow-lg shadow-emerald-950/50"
                                >
                                    <Download className="w-4 h-4" />
                                    下载原文件
                                </a>

                                {(meta.mediaKind === 'video' || meta.mediaKind === 'audio') && (
                                    <button
                                        type="button"
                                        onClick={() => handleCopy('stream')}
                                        className="inline-flex items-center justify-center gap-2 px-4 py-2.5 rounded-xl bg-white/[0.07] hover:bg-white/[0.12] text-zinc-100 border border-white/10 text-sm font-medium transition"
                                    >
                                        {copiedKind === 'stream' ? (
                                            <>
                                                <Check className="w-4 h-4 text-emerald-400" />
                                                已复制直链
                                            </>
                                        ) : (
                                            <>
                                                <ExternalLink className="w-4 h-4 text-zinc-300" />
                                                复制播放直链
                                            </>
                                        )}
                                    </button>
                                )}

                                <button
                                    type="button"
                                    onClick={() => handleCopy('share')}
                                    className="inline-flex items-center justify-center gap-2 px-3.5 py-2.5 rounded-xl bg-white/[0.04] hover:bg-white/[0.09] text-zinc-300 border border-white/10 text-sm transition"
                                >
                                    {copiedKind === 'share' ? (
                                        <>
                                            <Check className="w-4 h-4 text-emerald-400" />
                                            已复制分享页
                                        </>
                                    ) : (
                                        <>
                                            <Link2 className="w-4 h-4" />
                                            复制分享链接
                                        </>
                                    )}
                                </button>
                            </div>

                            {meta.mediaKind === 'video' && (
                                <p className="text-xs text-zinc-500 flex items-center gap-1.5">
                                    <Copy className="w-3.5 h-3.5 shrink-0" />
                                    <span>如遇无声或黑屏，可复制直链至 VLC / Infuse / PotPlayer 播放</span>
                                </p>
                            )}
                        </div>

                        {copyFallback && (
                            <div className="rounded-xl bg-white/[0.04] border border-amber-500/30 p-3.5 space-y-2">
                                <div className="text-xs text-amber-300">
                                    当前浏览器限制自动写入剪贴板，请手动全选复制以下{copyFallback.label}：
                                </div>
                                <input
                                    type="text"
                                    readOnly
                                    value={copyFallback.url}
                                    onFocus={(e) => e.currentTarget.select()}
                                    className="w-full bg-black/60 border border-white/10 rounded-lg px-3 py-2 text-xs text-zinc-200 font-mono focus:outline-none focus:border-emerald-500"
                                />
                            </div>
                        )}
                    </div>
                ) : null}
            </main>
        </div>
    );
}
