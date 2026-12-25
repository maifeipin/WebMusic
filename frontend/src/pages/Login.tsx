import React, { useEffect, useState } from 'react';
import { useAuth } from '../context/AuthContext';
import { login as apiLogin } from '../services/api';
import { useLocation, useNavigate } from 'react-router-dom';
import { KeyRound, Music } from 'lucide-react';

const OIDC_ERROR_MESSAGES: Record<string, string> = {
    access_denied: '该账号无权访问 WebMusic（未授权或已取消登录）。',
    flow_expired: '登录会话已过期，请重新点击 Pocket ID 登录。',
    invalid_callback: '登录回调参数无效，请重试。',
    session_revoked: '该会话已被吊销，请重新认证。',
    idp_unavailable: '身份认证服务（Pocket ID）暂时不可用，请稍后重试。',
    auth_failed: '认证失败，请重新尝试登录。',
};

function sanitizeReturnUrl(raw: string | undefined): string {
    if (!raw || !raw.startsWith('/') || raw.startsWith('//') || raw.startsWith('/\\')) {
        return '/';
    }
    if (raw.startsWith('/login')) return '/';
    return raw;
}

export default function Login() {
    const [username, setUsername] = useState('');
    const [password, setPassword] = useState('');
    const { isAuthenticated, loading, oidcEnabled, legacyPasswordLoginEnabled, loginWithLegacyToken } = useAuth();
    const navigate = useNavigate();
    const location = useLocation();
    const [error, setError] = useState('');

    // Captcha State (legacy dev mode only)
    const [captchaRequired, setCaptchaRequired] = useState(false);
    const [captchaId, setCaptchaId] = useState('');
    const [captchaText, setCaptchaText] = useState('');
    const [captchaAnswer, setCaptchaAnswer] = useState('');

    const fromState = (location.state as { from?: { pathname?: string; search?: string } } | null)?.from;
    const returnUrl = sanitizeReturnUrl(fromState ? `${fromState.pathname || '/'}${fromState.search || ''}` : '/');

    useEffect(() => {
        if (!loading && isAuthenticated) {
            navigate(returnUrl, { replace: true });
        }
    }, [loading, isAuthenticated, navigate, returnUrl]);

    useEffect(() => {
        const params = new URLSearchParams(location.search);
        const errCode = params.get('error');
        if (errCode && OIDC_ERROR_MESSAGES[errCode]) {
            setError(OIDC_ERROR_MESSAGES[errCode]);
        }
    }, [location.search]);

    const handleOidcLogin = () => {
        setError('');
        const target = `/api/auth/oidc/login?returnUrl=${encodeURIComponent(returnUrl)}`;
        window.location.assign(target);
    };

    const handleSubmit = async (e: React.FormEvent) => {
        e.preventDefault();
        setError('');
        try {
            const res = await apiLogin(
                username,
                password,
                captchaRequired ? captchaId : undefined,
                captchaRequired ? captchaAnswer : undefined
            );
            await loginWithLegacyToken(res.data.token);
            navigate(returnUrl, { replace: true });
        } catch (err: any) {
            const data = err.response?.data;
            if (data && data.captchaRequired) {
                setCaptchaRequired(true);
                setCaptchaId(data.captchaId);
                setCaptchaText(data.captchaText);
                setCaptchaAnswer('');
                setError(data.message || 'Verification required');
            } else {
                setError(data?.message || 'Invalid credentials');
            }
        }
    };

    if (loading) {
        return (
            <div className="flex items-center justify-center h-screen bg-gray-950 text-gray-400">
                <div className="text-sm">正在验证会话状态...</div>
            </div>
        );
    }

    return (
        <div className="flex items-center justify-center min-h-screen bg-gray-950 text-white p-4">
            <div className="bg-gray-900 border border-gray-800 p-8 rounded-2xl shadow-2xl w-full max-w-sm space-y-6">
                <div className="flex flex-col items-center text-center space-y-2">
                    <div className="w-12 h-12 rounded-xl bg-emerald-500/15 border border-emerald-500/30 flex items-center justify-center">
                        <Music className="text-emerald-400" size={24} />
                    </div>
                    <h1 className="text-2xl font-bold tracking-tight">WebMusic</h1>
                    <p className="text-xs text-gray-400">个人云端无损音乐流媒体</p>
                </div>

                {error && (
                    <div className="bg-red-500/10 border border-red-500/30 text-red-300 text-sm rounded-lg px-3 py-2 text-center">
                        {error}
                    </div>
                )}

                {oidcEnabled && (
                    <button
                        type="button"
                        onClick={handleOidcLogin}
                        className="w-full flex items-center justify-center gap-2 bg-emerald-600 hover:bg-emerald-500 text-white p-3 rounded-xl transition font-semibold shadow-lg shadow-emerald-950/50"
                    >
                        <KeyRound size={18} />
                        使用 Pocket ID (Passkey) 登录
                    </button>
                )}

                {legacyPasswordLoginEnabled && (
                    <form onSubmit={handleSubmit} className="space-y-4 pt-2 border-t border-gray-800">
                        <div>
                            <label className="block text-sm font-medium mb-1 text-gray-300">Username</label>
                            <input
                                type="text"
                                value={username}
                                onChange={e => setUsername(e.target.value)}
                                className="w-full bg-gray-800 border border-gray-700 rounded-lg p-2.5 focus:outline-none focus:ring-2 focus:ring-blue-500"
                            />
                        </div>
                        <div>
                            <label className="block text-sm font-medium mb-1 text-gray-300">Password</label>
                            <input
                                type="password"
                                value={password}
                                onChange={e => setPassword(e.target.value)}
                                className="w-full bg-gray-800 border border-gray-700 rounded-lg p-2.5 focus:outline-none focus:ring-2 focus:ring-blue-500"
                            />
                        </div>
                        {captchaRequired && (
                            <div className="animate-fade-in">
                                <label className="block text-sm font-medium mb-1">
                                    验证码: <span className="text-yellow-400 font-mono text-lg mx-1">{captchaText}</span>
                                    <span className="text-xs text-gray-400">(后数 - 前数)</span>
                                </label>
                                <input
                                    type="text"
                                    value={captchaAnswer}
                                    onChange={e => setCaptchaAnswer(e.target.value)}
                                    className="w-full bg-gray-800 border border-gray-700 rounded-lg p-2.5 focus:outline-none focus:ring-2 focus:ring-blue-500"
                                    placeholder="输入计算结果"
                                    autoFocus
                                />
                            </div>
                        )}
                        <button type="submit" className="w-full bg-blue-600 hover:bg-blue-500 p-2.5 rounded-lg transition font-bold">
                            Login
                        </button>
                    </form>
                )}
            </div>
        </div>
    );
}
