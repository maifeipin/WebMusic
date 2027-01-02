import { BrowserRouter, Routes, Route, Navigate, useLocation } from 'react-router-dom';
import { AuthProvider, useAuth } from './context/AuthContext';
import { PlayerProvider } from './context/PlayerContext';
import Login from './pages/Login';
import TvLoginPage from './pages/TvLoginPage';
import Dashboard from './pages/Dashboard';
import Library from './pages/Library';
import CatalogPage from './pages/CatalogPage';
import Sources from './pages/Sources';
import FavoritesPage from './pages/FavoritesPage';
import HistoryPage from './pages/HistoryPage';
import PlaylistsPage from './pages/PlaylistsPage';
import PlaylistDetailPage from './pages/PlaylistDetailPage';
import BackupPage from './pages/BackupPage';
import TagManagerPage from './pages/TagManagerPage';
import SharedPlaylistPage from './pages/SharedPlaylistPage';
import SharedFilePage from './pages/SharedFilePage';
import AdminPage from './pages/AdminPage';
import PluginsPage from './pages/PluginsPage';
import PluginViewPage from './pages/PluginViewPage';
import NeteaseApp from './apps/NeteaseApp';
import { Layout } from './components/Layout';

const ProtectedRoute = ({ children }: { children: React.ReactElement }) => {
  const { isAuthenticated, loading, serviceUnavailable, refreshAuth } = useAuth();
  const location = useLocation();
  if (loading) {
    return (
      <div className="flex items-center justify-center h-screen bg-black text-gray-400 text-sm">
        Loading session...
      </div>
    );
  }
  if (serviceUnavailable && !isAuthenticated) {
    return (
      <div className="flex flex-col items-center justify-center h-screen bg-black text-gray-200 gap-4 p-6 text-center">
        <div className="text-lg font-semibold text-amber-400">认证服务暂时不可用（503）</div>
        <p className="text-sm text-gray-400 max-w-md">
          后端或数据库正在短暂恢复中，当前未清除您的登录会话。请稍后点击重试。
        </p>
        <button
          type="button"
          onClick={() => { refreshAuth(); }}
          className="px-4 py-2 bg-emerald-600 hover:bg-emerald-500 text-white rounded-lg text-sm font-medium transition"
        >
          重试连接
        </button>
      </div>
    );
  }
  if (!isAuthenticated) {
    return <Navigate to="/login" state={{ from: location }} replace />;
  }
  return (
    <>
      {serviceUnavailable && (
        <div className="bg-amber-900/80 border-b border-amber-600/50 text-amber-100 text-xs px-4 py-2 flex items-center justify-center gap-3">
          <span>认证存储暂时不可用（503），当前保留会话状态</span>
          <button
            type="button"
            onClick={() => { refreshAuth(); }}
            className="underline font-semibold hover:text-white"
          >
            重试
          </button>
        </div>
      )}
      {children}
    </>
  );
};

function App() {
  return (
    <AuthProvider>
      <PlayerProvider>
        <BrowserRouter>
          <div className="min-h-screen bg-black text-gray-200 font-sans">
            <Routes>
              {/* Public routes */}
              <Route path="/login" element={<Login />} />
              <Route path="/tv-login" element={<TvLoginPage />} />
              <Route path="/share/:token" element={<SharedPlaylistPage />} />
              <Route path="/f/:code" element={<SharedFilePage />} />

              {/* Protected routes */}
              <Route element={<ProtectedRoute><Layout /></ProtectedRoute>}>
                <Route path="/" element={<Dashboard />} />
                <Route path="/library" element={<Library />} />
                <Route path="/catalog" element={<CatalogPage />} />
                <Route path="/sources" element={<Sources />} />
                <Route path="/favorites" element={<FavoritesPage />} />
                <Route path="/history" element={<HistoryPage />} />
                <Route path="/playlists" element={<PlaylistsPage />} />
                <Route path="/playlists/:id" element={<PlaylistDetailPage />} />
                <Route path="/backup" element={<BackupPage />} />
                <Route path="/tags" element={<TagManagerPage />} />
                <Route path="/apps" element={<PluginsPage />} />
                <Route path="/apps/netease" element={<NeteaseApp />} />
                <Route path="/apps/:id" element={<PluginViewPage />} />
                <Route path="/admin" element={<AdminPage />} />
              </Route>
            </Routes>
          </div>
        </BrowserRouter>
      </PlayerProvider>
    </AuthProvider>
  );
}

export default App;

