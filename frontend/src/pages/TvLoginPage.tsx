import { useCallback, useEffect, useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { CheckCircle2, KeyRound, ShieldAlert, Tv, XCircle } from 'lucide-react';
import { useAuth } from '../context/AuthContext';
import {
    approveDeviceAuth,
    denyDeviceAuth,
    getDeviceAuthInfo,
    type DeviceAuthInfo,
} from '../services/api';

function formatUserCodeInput(raw: string): string {
    const cleaned = raw
        .toUpperCase()
        .replace(/[^A-Z2-9]/g, '')
        .slice(0, 8);
    if (cleaned.length > 4) {
        return `${cleaned.slice(0, 4)}-${cleaned.slice(4)}`;
    }
    return cleaned;
}

export default function TvLoginPage() {
    const location = useLocation();
    const navigate = useNavigate();
    const { isAuthenticated, loading, oidcEnabled, username } = useAuth();

    const initialCode = formatUserCodeInput(new URLSearchParams(location.search).get('code') || '');
    const [codeInput, setCodeInput] = useState(initialCode);
    const [deviceInfo, setDeviceInfo] = useState<DeviceAuthInfo | null>(null);
    const [fetching, setFetching] = useState(false);
    const [submitting, setSubmitting] = useState(false);
    const [error, setError] = useState('');
    const [doneState, setDoneState] = useState<'approved' | 'denied' | null>(null);

    const normalizedRaw = codeInput.replace(/-/g, '');

    const loadInfo = useCallback(async (rawCode: string) => {
        const formatted = formatUserCodeInput(rawCode);
        if (formatted.replace(/-/g, '').length !== 8) {
            setError('请输入完整的 8 位登录码（例如 ABCD-EFGH）。');
            return;
        }
        setFetching(true);
        setError('');
        setDoneState(null);
        try {
            const info = await getDeviceAuthInfo(formatted);
            setDeviceInfo(info);
            if (info.status === 'expired') {
                setError('该登录码已过期，请在电视端点击「刷新二维码」后重新扫码。');
            } else if (info.status === 'consumed' || info.status === 'approved') {
                setDoneState('approved');
            } else if (info.status === 'denied') {
                setDoneState('denied');
            }
        } catch (err: any) {
            setDeviceInfo(null);
            setError(err.response?.data?.message || '登录码无效或已过期，请刷新电视端二维码后重试。');
        } finally {
            setFetching(false);
        }
    }, []);

    useEffect(() => {
        const paramCode = formatUserCodeInput(new URLSearchParams(location.search).get('code') || '');
        if (paramCode) {
            setCodeInput(paramCode);
        }
    }, [location.search]);

    useEffect(() => {
        if (!loading && isAuthenticated && initialCode.replace(/-/g, '').length === 8) {
            loadInfo(initialCode);
        }
    }, [loading, isAuthenticated, initialCode, loadInfo]);

    const handlePasskeySignIn = () => {
        const query = normalizedRaw.length === 8 ? `?code=${encodeURIComponent(codeInput)}` : location.search;
        const returnUrl = `/tv-login${query}`;
        if (oidcEnabled) {
            window.location.assign(`/api/auth/oidc/login?returnUrl=${encodeURIComponent(returnUrl)}`);
        } else {
            navigate('/login', { state: { from: { pathname: '/tv-login', search: query } } });
        }
    };

    const handleApprove = async () => {
        const targetCode = deviceInfo?.userCode || codeInput;
        setSubmitting(true);
        setError('');
        try {
            await approveDeviceAuth(targetCode);
            setDoneState('approved');
            setDeviceInfo((prev) => (prev ? { ...prev, status: 'approved' } : prev));
        } catch (err: any) {
            setError(err.response?.data?.message || '授权失败，请刷新电视二维码后重试。');
        } finally {
            setSubmitting(false);
        }
    };

    const handleDeny = async () => {
        const targetCode = deviceInfo?.userCode || codeInput;
        setSubmitting(true);
        setError('');
        try {
            await denyDeviceAuth(targetCode);
            setDoneState('denied');
            setDeviceInfo((prev) => (prev ? { ...prev, status: 'denied' } : prev));
        } catch (err: any) {
            setError(err.response?.data?.message || '操作失败，请重试。');
        } finally {
            setSubmitting(false);
        }
    };

    if (loading) {
        return (
            <div className="flex items-center justify-center min-h-screen bg-gray-950 text-gray-400">
                <div className="text-sm">正在验证当前登录会话...</div>
            </div>
        );
    }

    return (
        <div className="flex items-center justify-center min-h-screen bg-gray-950 text-white p-4">
            <div className="bg-gray-900 border border-gray-800 p-7 rounded-2xl shadow-2xl w-full max-w-md space-y-6">
                <div className="flex flex-col items-center text-center space-y-2">
                    <div className="w-12 h-12 rounded-xl bg-emerald-500/15 border border-emerald-500/30 flex items-center justify-center">
                        <Tv className="text-emerald-400" size={24} />
                    </div>
                    <h1 className="text-xl font-bold tracking-tight">WebMusic TV 扫码授权</h1>
                    <p className="text-xs text-gray-400">
                        复用当前 Pocket ID (Passkey) 身份为电视端签发独立可吊销会话
                    </p>
                </div>

                {!isAuthenticated ? (
                    <div className="space-y-4">
                        {normalizedRaw.length === 8 && (
                            <div className="bg-gray-950 border border-gray-800 rounded-xl p-4 text-center">
                                <div className="text-xs text-gray-400 mb-1">待授权登录码</div>
                                <div className="text-2xl font-mono font-bold tracking-widest text-emerald-400">
                                    {codeInput}
                                </div>
                            </div>
                        )}
                        <p className="text-sm text-gray-300 text-center">
                            请先使用手机浏览器完成 Pocket ID (Passkey) 验证，验证完成后将自动返回本页确认授权。
                        </p>
                        <button
                            type="button"
                            onClick={handlePasskeySignIn}
                            className="w-full flex items-center justify-center gap-2 bg-emerald-600 hover:bg-emerald-500 text-white p-3.5 rounded-xl transition font-semibold shadow-lg shadow-emerald-950/50"
                        >
                            <KeyRound size={18} />
                            {oidcEnabled ? '使用 Pocket ID (Passkey) 验证并继续' : '登录管理员账号以授权'}
                        </button>
                    </div>
                ) : doneState === 'approved' ? (
                    <div className="space-y-4 text-center py-2">
                        <CheckCircle2 className="mx-auto text-emerald-400" size={48} />
                        <div className="text-lg font-semibold text-emerald-300">已授权电视登录</div>
                        <p className="text-sm text-gray-400">
                            {deviceInfo?.deviceName ? `设备「${deviceInfo.deviceName}」` : '电视端'}将在数秒内自动进入 WebMusic。您可以关闭此页面。
                        </p>
                        <button
                            type="button"
                            onClick={() => navigate('/', { replace: true })}
                            className="w-full bg-gray-800 hover:bg-gray-700 text-gray-200 py-2.5 rounded-xl text-sm transition"
                        >
                            进入 WebMusic 网页端
                        </button>
                    </div>
                ) : doneState === 'denied' ? (
                    <div className="space-y-4 text-center py-2">
                        <XCircle className="mx-auto text-red-400" size={48} />
                        <div className="text-lg font-semibold text-red-300">已拒绝此次登录请求</div>
                        <p className="text-sm text-gray-400">该电视设备未获得访问权限。</p>
                        <button
                            type="button"
                            onClick={() => {
                                setDoneState(null);
                                setDeviceInfo(null);
                                setCodeInput('');
                                setError('');
                            }}
                            className="w-full bg-gray-800 hover:bg-gray-700 text-gray-200 py-2.5 rounded-xl text-sm transition"
                        >
                            输入新的登录码
                        </button>
                    </div>
                ) : (
                    <div className="space-y-4">
                        {error && (
                            <div className="flex items-start gap-2 bg-red-500/10 border border-red-500/30 text-red-300 text-sm rounded-xl px-3.5 py-2.5">
                                <ShieldAlert size={18} className="shrink-0 mt-0.5" />
                                <span>{error}</span>
                            </div>
                        )}

                        {deviceInfo && deviceInfo.status === 'pending' ? (
                            <div className="space-y-4">
                                <div className="bg-gray-950 border border-gray-800 rounded-xl p-4 space-y-2.5 text-sm">
                                    <div className="flex justify-between items-center">
                                        <span className="text-gray-400">登录码</span>
                                        <span className="font-mono font-bold text-lg tracking-wider text-emerald-400">
                                            {deviceInfo.userCode}
                                        </span>
                                    </div>
                                    <div className="flex justify-between items-center">
                                        <span className="text-gray-400">目标设备</span>
                                        <span className="font-medium text-white text-right max-w-[65%] truncate">
                                            {deviceInfo.deviceName}
                                        </span>
                                    </div>
                                    <div className="flex justify-between items-center">
                                        <span className="text-gray-400">授权身份</span>
                                        <span className="text-gray-200">{username || 'admin'}</span>
                                    </div>
                                    {deviceInfo.clientIp && (
                                        <div className="flex justify-between items-center">
                                            <span className="text-gray-400">请求来源</span>
                                            <span className="font-mono text-xs text-gray-400">{deviceInfo.clientIp}</span>
                                        </div>
                                    )}
                                </div>

                                <div className="grid grid-cols-2 gap-3">
                                    <button
                                        type="button"
                                        disabled={submitting}
                                        onClick={handleDeny}
                                        className="bg-gray-800 hover:bg-gray-700 disabled:opacity-50 text-gray-200 py-3 rounded-xl font-medium text-sm transition"
                                    >
                                        拒绝
                                    </button>
                                    <button
                                        type="button"
                                        disabled={submitting}
                                        onClick={handleApprove}
                                        className="bg-emerald-600 hover:bg-emerald-500 disabled:opacity-50 text-white py-3 rounded-xl font-semibold text-sm transition shadow-lg shadow-emerald-950/50"
                                    >
                                        {submitting ? '授权中...' : '确认授权登录'}
                                    </button>
                                </div>
                            </div>
                        ) : (
                            <form
                                onSubmit={(e) => {
                                    e.preventDefault();
                                    loadInfo(codeInput);
                                }}
                                className="space-y-3"
                            >
                                <label className="block text-xs text-gray-400">
                                    输入电视屏幕显示的 8 位登录码（如 ABCD-EFGH）
                                </label>
                                <input
                                    type="text"
                                    value={codeInput}
                                    onChange={(e) => {
                                        setCodeInput(formatUserCodeInput(e.target.value));
                                        if (error) setError('');
                                    }}
                                    placeholder="ABCD-EFGH"
                                    autoCapitalize="characters"
                                    autoComplete="off"
                                    className="w-full bg-gray-950 border border-gray-700 focus:border-emerald-500 focus:outline-none rounded-xl px-4 py-3 text-center font-mono text-xl tracking-widest text-white"
                                />
                                <button
                                    type="submit"
                                    disabled={fetching || normalizedRaw.length !== 8}
                                    className="w-full bg-emerald-600 hover:bg-emerald-500 disabled:opacity-40 text-white py-3 rounded-xl font-semibold text-sm transition"
                                >
                                    {fetching ? '核对登录码...' : '查询并核对设备'}
                                </button>
                            </form>
                        )}
                    </div>
                )}
            </div>
        </div>
    );
}
