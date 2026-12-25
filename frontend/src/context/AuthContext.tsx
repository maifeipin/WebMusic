import React, { createContext, useCallback, useContext, useEffect, useState } from 'react';
import { getAuthMe, logoutSession, setCsrfToken } from '../services/api';

const AUTH_SYNC_STORAGE_KEY = 'webmusic_auth_sync_event';
const AUTH_CHANNEL_NAME = 'webmusic_auth_channel';

interface AuthContextType {
    isAuthenticated: boolean;
    loading: boolean;
    serviceUnavailable: boolean;
    username: string;
    isAdmin: boolean;
    oidcEnabled: boolean;
    legacyPasswordLoginEnabled: boolean;
    authType: string | null;
    loginWithLegacyToken: (token: string) => Promise<void>;
    refreshAuth: () => Promise<boolean>;
    logout: () => Promise<string | null>;
}

const AuthContext = createContext<AuthContextType | null>(null);

function broadcastAuthChange(kind: 'login' | 'logout') {
    try {
        if (typeof BroadcastChannel !== 'undefined') {
            const ch = new BroadcastChannel(AUTH_CHANNEL_NAME);
            ch.postMessage({ kind, ts: Date.now() });
            ch.close();
        }
    } catch {
        // Ignore BroadcastChannel errors in restricted contexts
    }
    try {
        localStorage.setItem(AUTH_SYNC_STORAGE_KEY, `${kind}:${Date.now()}`);
    } catch {
        // Ignore storage quota / privacy mode errors
    }
}

export const AuthProvider = ({ children }: { children: React.ReactNode }) => {
    const [isAuthenticated, setIsAuthenticated] = useState<boolean>(false);
    const [loading, setLoading] = useState<boolean>(true);
    const [serviceUnavailable, setServiceUnavailable] = useState<boolean>(false);
    const [username, setUsername] = useState<string>('User');
    const [isAdmin, setIsAdmin] = useState<boolean>(false);
    const [oidcEnabled, setOidcEnabled] = useState<boolean>(false);
    const [legacyPasswordLoginEnabled, setLegacyPasswordLoginEnabled] = useState<boolean>(true);
    const [authType, setAuthType] = useState<string | null>(null);

    const applyUnauthenticated = useCallback(() => {
        setIsAuthenticated(false);
        setUsername('User');
        setIsAdmin(false);
        setAuthType(null);
        setCsrfToken(null);
    }, []);

    const refreshAuth = useCallback(async (): Promise<boolean> => {
        try {
            const data = await getAuthMe();
            setServiceUnavailable(false);
            setOidcEnabled(!!data.oidcEnabled);
            setLegacyPasswordLoginEnabled(!!data.legacyPasswordLoginEnabled);

            // Clean up any stale legacy localStorage token once SSO-only mode is active
            if (data.oidcEnabled && !data.legacyPasswordLoginEnabled) {
                localStorage.removeItem('token');
            }

            if (data.authenticated) {
                setIsAuthenticated(true);
                setUsername(data.username || 'admin');
                setIsAdmin(!!data.isAdmin || data.role === 'Admin' || data.username === 'admin');
                setAuthType(data.authType || null);
                setCsrfToken(data.csrfToken ?? null);
                return true;
            } else {
                applyUnauthenticated();
                return false;
            }
        } catch (err: any) {
            const status = err?.response?.status;
            // Distinguish transient backend/DB outages (5xx / network error) from genuine 401 unauthenticated
            // so active sessions are not falsely cleared or redirected to /login.
            if (!status || status >= 500) {
                console.error('Authentication service temporarily unavailable', err);
                setServiceUnavailable(true);
                return false;
            }
            console.error('Failed to hydrate authentication state', err);
            setServiceUnavailable(false);
            applyUnauthenticated();
            return false;
        } finally {
            setLoading(false);
        }
    }, [applyUnauthenticated]);

    // Initial auth hydration on boot; broadcast login state so previously anonymous tabs hydrate CSRF
    useEffect(() => {
        refreshAuth().then((authed) => {
            if (authed) {
                broadcastAuthChange('login');
            }
        });
    }, [refreshAuth]);

    // Listen to 401 events from Axios interceptor
    useEffect(() => {
        const onUnauthorized = () => {
            applyUnauthenticated();
            setLoading(false);
        };
        window.addEventListener('webmusic:auth-unauthorized', onUnauthorized);
        return () => window.removeEventListener('webmusic:auth-unauthorized', onUnauthorized);
    }, [applyUnauthenticated]);

    // Cross-tab synchronization (BroadcastChannel + localStorage event fallback)
    useEffect(() => {
        let channel: BroadcastChannel | null = null;
        if (typeof BroadcastChannel !== 'undefined') {
            try {
                channel = new BroadcastChannel(AUTH_CHANNEL_NAME);
                channel.onmessage = () => {
                    refreshAuth();
                };
            } catch {
                channel = null;
            }
        }

        const onStorage = (e: StorageEvent) => {
            if (e.key === AUTH_SYNC_STORAGE_KEY) {
                refreshAuth();
            }
        };
        window.addEventListener('storage', onStorage);

        return () => {
            if (channel) {
                try { channel.close(); } catch { }
            }
            window.removeEventListener('storage', onStorage);
        };
    }, [refreshAuth]);

    const loginWithLegacyToken = useCallback(async (newToken: string) => {
        localStorage.setItem('token', newToken);
        await refreshAuth();
        broadcastAuthChange('login');
    }, [refreshAuth]);

    const logout = useCallback(async (): Promise<string | null> => {
        let endSessionUrl: string | null = null;
        if (authType === 'oidc_web' || oidcEnabled) {
            try {
                const resp = await logoutSession();
                const candidate = resp.data?.endSessionUrl;
                if (typeof candidate === 'string' && candidate.startsWith('https://')) {
                    endSessionUrl = candidate;
                }
            } catch (err: any) {
                const status = err?.response?.status;
                // Only treat 401 as already-logged-out; fail closed on 403/500/503/network error
                // so the UI never falsely claims logout succeeded while the server session remains live.
                if (status !== 401) {
                    throw err;
                }
            }
        }

        localStorage.removeItem('token');
        applyUnauthenticated();
        broadcastAuthChange('logout');
        return endSessionUrl;
    }, [authType, oidcEnabled, applyUnauthenticated]);

    return (
        <AuthContext.Provider
            value={{
                isAuthenticated,
                loading,
                serviceUnavailable,
                username,
                isAdmin,
                oidcEnabled,
                legacyPasswordLoginEnabled,
                authType,
                loginWithLegacyToken,
                refreshAuth,
                logout,
            }}
        >
            {children}
        </AuthContext.Provider>
    );
};

export const useAuth = () => {
    const context = useContext(AuthContext);
    if (!context) throw new Error('useAuth must be used within AuthProvider');
    return context;
};
