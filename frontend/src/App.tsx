import { Suspense, lazy, useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowLeftRight,
  BarChart3,
  BellRing,
  Command,
  Cpu,
  FolderKanban,
  GitMerge,
  Home,
  LogOut,
  MessageSquare,
  Moon,
  PanelLeftClose,
  PanelLeftOpen,
  Plus,
  Settings,
  ShieldAlert,
  Sparkles,
  Sun,
  Users,
} from 'lucide-react';
import { wakerApi } from './api/client';
import { AuthModal } from './components/AuthModal';
import { useToast } from './components/ToastProvider';
import type { ChatLaunchDraft } from './pages/ChatWorkspacePage';
import { DashboardPage } from './pages/DashboardPage';
import type { NavViewKey, ThemePreference, WorkspaceMode } from './types/waker';
import { extractPublicShareToken } from './utils/publicShareHelpers';
import {
  LOCALE_STORAGE_KEY,
  THEME_STORAGE_KEY,
  WORKSPACE_MODE_STORAGE_KEY,
  parseLocalePreference,
  parseThemePreference,
  parseWorkspaceMode,
  readStoredLocalePreference,
  readStoredThemePreference,
  resolveEffectiveDark,
  type LocalePreference,
  type SettingsTabKey,
} from './utils/settingsHelpers';

const ResearchWorkbenchShell = lazy(() =>
  import('./components/ResearchWorkbenchShell').then((m) => ({
    default: m.ResearchWorkbenchShell,
  })),
);
const SettingsModal = lazy(() =>
  import('./components/SettingsModal').then((m) => ({ default: m.SettingsModal })),
);
const PublicSharePage = lazy(() =>
  import('./pages/PublicSharePage').then((m) => ({ default: m.PublicSharePage })),
);
const ChatWorkspacePage = lazy(() =>
  import('./pages/ChatWorkspacePage').then((m) => ({ default: m.ChatWorkspacePage })),
);
const WorkspacePage = lazy(() =>
  import('./pages/WorkspacePage').then((m) => ({ default: m.WorkspacePage })),
);
const EmployeesPage = lazy(() =>
  import('./pages/EmployeesPage').then((m) => ({ default: m.EmployeesPage })),
);
const ProactiveSignalsPage = lazy(() =>
  import('./pages/ProactiveSignalsPage').then((m) => ({ default: m.ProactiveSignalsPage })),
);
const ApprovalsPage = lazy(() =>
  import('./pages/ApprovalsPage').then((m) => ({ default: m.ApprovalsPage })),
);
const TeamsPage = lazy(() =>
  import('./pages/TeamsPage').then((m) => ({ default: m.TeamsPage })),
);
const CapabilitiesMemoryPage = lazy(() =>
  import('./pages/CapabilitiesMemoryPage').then((m) => ({ default: m.CapabilitiesMemoryPage })),
);
const TokenUsagePage = lazy(() =>
  import('./pages/TokenUsagePage').then((m) => ({ default: m.TokenUsagePage })),
);

function ViewLoadingFallback({ label = '正在加载工作台视图...' }: { label?: string }) {
  return (
    <div className="flex h-full min-h-[240px] w-full items-center justify-center text-xs text-[var(--text-muted)]">
      {label}
    </div>
  );
}

interface NavItem {
  key: NavViewKey;
  label: string;
  section: string;
  icon: React.ComponentType<{ className?: string }>;
}

const NAV_ITEMS: NavItem[] = [
  { key: 'dashboard', label: '开始与概览', section: '工作台', icon: Home },
  { key: 'chat', label: 'AG-UI 对话台', section: '工作台', icon: MessageSquare },
  { key: 'workspace', label: '项目工作区', section: '工作台', icon: FolderKanban },
  { key: 'usage', label: 'Token 用量', section: '治理与协同', icon: BarChart3 },
  { key: 'approvals', label: 'HITL 审批中心', section: '治理与协同', icon: ShieldAlert },
  { key: 'signals', label: '主动感知与简报', section: '治理与协同', icon: BellRing },
  { key: 'teams', label: '多员工协同', section: '治理与协同', icon: GitMerge },
  { key: 'employees', label: '数字员工', section: '组织与能力', icon: Users },
  { key: 'capabilities', label: '技能·MCP·记忆', section: '组织与能力', icon: Cpu },
];

const SECTIONS = ['工作台', '治理与协同', '组织与能力'] as const;

type PreferencePatch = Parameters<typeof wakerApi.patchPreferences>[0];

let preferencePatchTimer: number | null = null;
let pendingPreferencePatch: PreferencePatch = {};

/** Coalesces rapid preference toggles (theme / workspace mode) into a single PATCH request. */
function schedulePreferencePatch(
  patch: PreferencePatch,
  expectedUserId: string | undefined,
  onSynced: () => void,
): void {
  pendingPreferencePatch = { ...pendingPreferencePatch, ...patch };
  if (preferencePatchTimer !== null) {
    window.clearTimeout(preferencePatchTimer);
  }
  preferencePatchTimer = window.setTimeout(() => {
    const payload = pendingPreferencePatch;
    pendingPreferencePatch = {};
    preferencePatchTimer = null;
    void wakerApi.patchPreferences(payload, expectedUserId).then((ok) => {
      if (ok) {
        onSynced();
      }
    });
  }, 300);
}

export function App() {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [workspaceMode, setWorkspaceMode] = useState<WorkspaceMode>(() => {
    try {
      if (typeof window !== 'undefined' && window.location.pathname === '/workspace/usage') {
        return 'research';
      }
      return parseWorkspaceMode(localStorage.getItem(WORKSPACE_MODE_STORAGE_KEY)) ?? 'console';
    } catch {
      return 'console';
    }
  });
  const modeHydratedRef = useRef(false);
  const [view, setView] = useState<NavViewKey>('dashboard');
  const [chatDraft, setChatDraft] = useState<ChatLaunchDraft | null>(null);
  const [themePreference, setThemePreference] = useState<ThemePreference>(() =>
    readStoredThemePreference(),
  );
  const [systemDark, setSystemDark] = useState<boolean>(() => resolveEffectiveDark('system'));
  const dark = themePreference === 'system' ? systemDark : themePreference === 'dark';
  const themeHydratedRef = useRef(false);
  const [localePreference, setLocalePreference] = useState<LocalePreference>(() =>
    readStoredLocalePreference(),
  );
  const localeHydratedRef = useRef(false);
  const [collapsed, setCollapsed] = useState(
    () => localStorage.getItem('waker-sidebar-collapsed') === '1',
  );
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [settingsTab, setSettingsTab] = useState<SettingsTabKey>('models');
  const [cmdOpen, setCmdOpen] = useState(false);
  const [cmdQuery, setCmdQuery] = useState('');
  const [authRequired, setAuthRequired] = useState(false);
  const [publicShareToken, setPublicShareToken] = useState<string | null>(() =>
    extractPublicShareToken(window.location.pathname, window.location.search),
  );

  const isPublicShareMode = Boolean(publicShareToken);

  const { data: features } = useQuery({
    queryKey: ['features'],
    queryFn: wakerApi.getFeatures,
    enabled: !isPublicShareMode,
  });

  const { data: setupStatus, refetch: refetchSetup } = useQuery({
    queryKey: ['setup-status'],
    queryFn: wakerApi.getSetupStatus,
    enabled: !isPublicShareMode,
  });

  const authEnabled = features ? features.auth_enabled : true;

  const { data: currentUser, isError: meFailed } = useQuery({
    queryKey: ['auth-me'],
    queryFn: wakerApi.getMe,
    retry: false,
    enabled: !isPublicShareMode && authEnabled,
  });

  const isAuthenticated = !authEnabled || (Boolean(currentUser) && !meFailed && !authRequired);
  const threadStorageScope: string | null = !authEnabled
    ? 'anonymous'
    : isAuthenticated && currentUser?.id
      ? currentUser.id
      : null;

  const { data: userPreferences } = useQuery({
    queryKey: ['auth-preferences', currentUser?.id ?? 'anonymous'],
    queryFn: () => wakerApi.getPreferences(currentUser?.id),
    retry: false,
    enabled: !isPublicShareMode && isAuthenticated,
  });

  const { data: approvals = [] } = useQuery({
    queryKey: ['approvals'],
    queryFn: () => wakerApi.listPendingApprovals(),
    refetchInterval: 15_000,
    enabled: !isPublicShareMode && isAuthenticated,
  });

  const { data: health } = useQuery({
    queryKey: ['health'],
    queryFn: wakerApi.getHealth,
    refetchInterval: 20_000,
    enabled: !isPublicShareMode && isAuthenticated,
  });

  useEffect(() => {
    if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return;
    const mq = window.matchMedia('(prefers-color-scheme: dark)');
    const onChange = (e: MediaQueryListEvent) => setSystemDark(e.matches);
    setSystemDark(mq.matches);
    mq.addEventListener('change', onChange);
    return () => mq.removeEventListener('change', onChange);
  }, []);

  useEffect(() => {
    document.documentElement.classList.toggle('dark', dark);
    try {
      localStorage.setItem(THEME_STORAGE_KEY, themePreference);
    } catch {
      // Ignore storage unavailability
    }
  }, [dark, themePreference]);

  useEffect(() => {
    document.documentElement.lang = localePreference;
    try {
      localStorage.setItem(LOCALE_STORAGE_KEY, localePreference);
    } catch {
      // Ignore storage unavailability
    }
  }, [localePreference]);

  useEffect(() => {
    localStorage.setItem('waker-sidebar-collapsed', collapsed ? '1' : '0');
  }, [collapsed]);

  useEffect(() => {
    if (modeHydratedRef.current) return;
    const remoteMode = parseWorkspaceMode(userPreferences?.workspace_mode);
    if (remoteMode) {
      modeHydratedRef.current = true;
      setWorkspaceMode(remoteMode);
      try {
        localStorage.setItem(WORKSPACE_MODE_STORAGE_KEY, remoteMode);
      } catch {
        // Ignore storage unavailability
      }
    }
  }, [userPreferences]);

  useEffect(() => {
    if (themeHydratedRef.current) return;
    const remoteTheme = parseThemePreference(userPreferences?.theme);
    if (remoteTheme) {
      themeHydratedRef.current = true;
      setThemePreference(remoteTheme);
    }
  }, [userPreferences]);

  useEffect(() => {
    if (localeHydratedRef.current) return;
    const remoteLocale = parseLocalePreference(userPreferences?.locale);
    if (remoteLocale) {
      localeHydratedRef.current = true;
      setLocalePreference(remoteLocale);
    }
  }, [userPreferences]);

  const handleThemePreferenceChange = (nextTheme: ThemePreference) => {
    themeHydratedRef.current = true;
    setThemePreference(nextTheme);
  };

  const handleLocalePreferenceChange = (nextLocale: LocalePreference) => {
    localeHydratedRef.current = true;
    setLocalePreference(nextLocale);
  };

  const handleToggleDark = () => {
    themeHydratedRef.current = true;
    const nextTheme: ThemePreference = dark ? 'light' : 'dark';
    setThemePreference(nextTheme);
    if (isAuthenticated) {
      schedulePreferencePatch({ theme: nextTheme }, currentUser?.id, () => {
        void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
      });
    }
  };

  const handleNavigateToEmployees = () => {
    if (workspaceMode !== 'console') {
      handleWorkspaceModeChange('console');
    }
    setView('employees');
  };

  const handleWorkspaceModeChange = (nextMode: WorkspaceMode) => {
    modeHydratedRef.current = true;
    setWorkspaceMode(nextMode);
    try {
      localStorage.setItem(WORKSPACE_MODE_STORAGE_KEY, nextMode);
    } catch {
      // Ignore storage unavailability
    }
    if (isAuthenticated) {
      schedulePreferencePatch({ workspace_mode: nextMode }, currentUser?.id, () => {
        void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
      });
    }
  };

  useEffect(() => {
    if (setupStatus?.needs_setup) {
      setAuthRequired(true);
    }
  }, [setupStatus]);

  useEffect(() => {
    const onAuthReq = () => setAuthRequired(true);
    window.addEventListener('waker:auth-required', onAuthReq);
    return () => {
      window.removeEventListener('waker:auth-required', onAuthReq);
    };
  }, []);

  useEffect(() => {
    if (workspaceMode !== 'console') {
      setCmdOpen(false);
      return;
    }
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setCmdOpen((v) => !v);
        setCmdQuery('');
      } else if (e.key === 'Escape') {
        setCmdOpen(false);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => {
      window.removeEventListener('keydown', onKeyDown);
    };
  }, [workspaceMode]);

  const launchChat = (draft?: {
    employeeId?: string;
    sessionId?: string;
    projectId?: string;
    prompt?: string;
    initialBriefing?: string;
  }) => {
    setChatDraft({
      ...draft,
      nonce: Date.now(),
    });
    setView('chat');
  };

  const openSettings = (tab: SettingsTabKey = 'models') => {
    setSettingsTab(tab);
    setSettingsOpen(true);
  };

  const handleAuthenticated = () => {
    setAuthRequired(false);
    void refetchSetup();
    void queryClient.invalidateQueries();
  };

  const handleLogout = async () => {
    await wakerApi.logout();
    modeHydratedRef.current = false;
    themeHydratedRef.current = false;
    localeHydratedRef.current = false;
    setAuthRequired(true);
    notify('已退出控制台登录', 'info');
    void queryClient.clear();
  };

  const currentNavMeta = NAV_ITEMS.find((n) => n.key === view) ?? NAV_ITEMS[0];
  const pendingCount = approvals.length;
  const cmdFiltered = NAV_ITEMS.filter((it) =>
    it.label.toLowerCase().includes(cmdQuery.trim().toLowerCase()),
  );

  useEffect(() => {
    const onPopState = () => {
      setPublicShareToken(extractPublicShareToken(window.location.pathname, window.location.search));
    };
    window.addEventListener('popstate', onPopState);
    return () => window.removeEventListener('popstate', onPopState);
  }, []);

  const handleExitPublicShare = () => {
    try {
      window.history.pushState({}, '', '/');
    } catch {
      // 忽略 history 异常
    }
    setPublicShareToken(null);
  };

  if (publicShareToken) {
    return (
      <Suspense fallback={<ViewLoadingFallback label="正在加载分享快照..." />}>
        <PublicSharePage
          shareToken={publicShareToken}
          dark={dark}
          onToggleDark={() => setThemePreference(dark ? 'light' : 'dark')}
          onBackHome={handleExitPublicShare}
        />
      </Suspense>
    );
  }

  if (workspaceMode === 'research') {
    return (
      <>
        <Suspense fallback={<ViewLoadingFallback label="正在启动深度研究工作台..." />}>
          <ResearchWorkbenchShell
            key={threadStorageScope ?? 'unauth'}
            userScope={threadStorageScope}
            dark={dark}
            onToggleDark={handleToggleDark}
            authEnabled={authEnabled}
            isAuthenticated={isAuthenticated}
            health={health}
            chatDraft={chatDraft}
            onLaunchChat={launchChat}
            onSwitchToConsole={() => handleWorkspaceModeChange('console')}
            onOpenSettings={openSettings}
            onLogout={() => void handleLogout()}
          />
        </Suspense>
        {settingsOpen && (
          <Suspense fallback={null}>
            <SettingsModal
              open={settingsOpen}
              initialTab={settingsTab}
              workspaceMode={workspaceMode}
              onWorkspaceModeChange={handleWorkspaceModeChange}
              themePreference={themePreference}
              onThemePreferenceChange={handleThemePreferenceChange}
              localePreference={localePreference}
              onLocalePreferenceChange={handleLocalePreferenceChange}
              onNavigateToEmployees={handleNavigateToEmployees}
              onClose={() => setSettingsOpen(false)}
            />
          </Suspense>
        )}
        <AuthModal
          open={authEnabled && (authRequired || meFailed || Boolean(setupStatus?.needs_setup))}
          setupStatus={setupStatus}
          onAuthenticated={handleAuthenticated}
        />
      </>
    );
  }

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-[var(--bg-canvas)] text-[var(--text-primary)]">
      {/* 左侧导航栏 */}
      <aside
        className={`flex shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--bg-surface)] transition-all duration-200 ${
          collapsed ? 'w-16' : 'w-60'
        }`}
      >
        <div className="flex h-13 items-center justify-between border-b border-[var(--border-subtle)] px-3.5">
          <button
            type="button"
            onClick={() => setView('dashboard')}
            className="flex min-w-0 items-center gap-2.5 text-left"
          >
            <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-[var(--brand)] text-xs font-bold text-white shadow-xs">
              W
            </div>
            {!collapsed && (
              <div className="min-w-0">
                <div className="truncate text-sm font-semibold tracking-tight">Waker Java</div>
                <div className="truncate text-[10px] text-[var(--text-muted)]">
                  AgentScope 控制台
                </div>
              </div>
            )}
          </button>
          {!collapsed && (
            <button
              type="button"
              onClick={() => setCollapsed(true)}
              className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
              title="收起导航"
            >
              <PanelLeftClose className="h-4 w-4" />
            </button>
          )}
        </div>

        <div className="space-y-2 px-2.5 pt-3">
          <button
            type="button"
            onClick={() => handleWorkspaceModeChange('research')}
            className={`flex w-full items-center rounded-xl border border-[var(--brand)]/30 bg-[var(--brand-soft)] py-2 text-xs font-medium text-[var(--brand)] transition hover:bg-[var(--brand)] hover:text-white ${
              collapsed ? 'justify-center px-0' : 'justify-between px-3'
            }`}
            title="数字员工控制台 ⇄ 研究工作台"
          >
            <span className="flex items-center gap-1.5">
              <Sparkles className="h-3.5 w-3.5 shrink-0" />
              {!collapsed && <span>切换研究工作台</span>}
            </span>
            {!collapsed && <ArrowLeftRight className="h-3.5 w-3.5 shrink-0 opacity-80" />}
          </button>
          <button
            type="button"
            onClick={() => launchChat()}
            className={`flex w-full items-center justify-center gap-1.5 rounded-xl bg-[var(--brand)] py-2 text-xs font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)] ${
              collapsed ? 'px-0' : 'px-3'
            }`}
            title="新建 AG-UI 对话"
          >
            <Plus className="h-4 w-4 shrink-0" />
            {!collapsed && <span>新建协作对话</span>}
          </button>
        </div>

        <nav className="flex-1 space-y-4 overflow-y-auto px-2.5 py-3">
          {SECTIONS.map((sec) => {
            const items = NAV_ITEMS.filter((i) => i.section === sec);
            return (
              <div key={sec}>
                {!collapsed && (
                  <div className="mb-1 px-2.5 text-[11px] font-medium text-[var(--text-muted)]">
                    {sec}
                  </div>
                )}
                <div className="space-y-0.5">
                  {items.map((it) => {
                    const Icon = it.icon;
                    const active = it.key === view;
                    const badge = it.key === 'approvals' ? pendingCount : 0;
                    return (
                      <button
                        key={it.key}
                        type="button"
                        onClick={() => setView(it.key)}
                        title={collapsed ? it.label : undefined}
                        className={`relative flex w-full items-center rounded-xl py-2 text-xs font-medium transition ${
                          collapsed ? 'justify-center px-0' : 'justify-between px-2.5'
                        } ${
                          active
                            ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                            : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]'
                        }`}
                      >
                        <span className="flex items-center gap-2.5">
                          <Icon className="h-4 w-4 shrink-0" />
                          {!collapsed && <span>{it.label}</span>}
                        </span>
                        {badge > 0 &&
                          (collapsed ? (
                            <span className="absolute top-1.5 right-2 h-2 w-2 rounded-full bg-amber-500" />
                          ) : (
                            <span className="font-mono-num rounded-full bg-amber-500 px-1.5 text-[10px] font-semibold text-white">
                              {badge}
                            </span>
                          ))}
                      </button>
                    );
                  })}
                </div>
              </div>
            );
          })}
        </nav>

        <div className="space-y-1.5 border-t border-[var(--border-subtle)] p-2.5">
          <button
            type="button"
            onClick={() => openSettings('models')}
            className={`flex w-full items-center rounded-xl py-2 text-xs font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] ${
              collapsed ? 'justify-center px-0' : 'justify-between px-2.5'
            }`}
          >
            <span className="flex items-center gap-2.5">
              <Settings className="h-4 w-4 shrink-0" />
              {!collapsed && <span>系统设置与渠道</span>}
            </span>
          </button>

          <div
            className={`flex items-center pt-1 text-xs text-[var(--text-muted)] ${
              collapsed ? 'flex-col gap-1' : 'justify-between px-1'
            }`}
          >
            {collapsed && (
              <button
                type="button"
                onClick={() => setCollapsed(false)}
                className="rounded-lg p-1.5 hover:bg-[var(--bg-subtle)]"
                title="展开导航"
              >
                <PanelLeftOpen className="h-4 w-4" />
              </button>
            )}
            <button
              type="button"
              onClick={handleToggleDark}
              className="inline-flex items-center gap-1.5 rounded-lg px-2 py-1 hover:bg-[var(--bg-subtle)]"
            >
              {dark ? <Sun className="h-3.5 w-3.5" /> : <Moon className="h-3.5 w-3.5" />}
              {!collapsed && <span>{dark ? '浅色' : '深色'}</span>}
            </button>
            {authEnabled && isAuthenticated && (
              <button
                type="button"
                onClick={() => void handleLogout()}
                className="inline-flex items-center gap-1 rounded-lg px-2 py-1 hover:bg-[var(--bg-subtle)]"
                title="退出登录"
              >
                <LogOut className="h-3.5 w-3.5" />
                {!collapsed && <span>退出</span>}
              </button>
            )}
          </div>
        </div>
      </aside>

      {/* 右侧主视图 */}
      <div className="flex min-w-0 flex-1 flex-col">
        <header className="flex h-13 shrink-0 items-center justify-between border-b border-[var(--border-subtle)] bg-[var(--bg-surface)] px-5">
          <div className="flex items-center gap-2.5">
            <h1 className="text-sm font-semibold">{currentNavMeta.label}</h1>
            {pendingCount > 0 && view !== 'approvals' && (
              <button
                type="button"
                onClick={() => setView('approvals')}
                className="inline-flex items-center gap-1.5 rounded-full bg-amber-500/12 px-2.5 py-0.5 text-[11px] font-medium text-amber-700 dark:text-amber-300"
              >
                <span className="h-1.5 w-1.5 rounded-full bg-amber-500" />
                <span>{pendingCount} 项高危操作待审批</span>
              </button>
            )}
          </div>
          <div className="flex items-center gap-2">
            {health && (
              <span className="font-mono-num hidden rounded-lg bg-[var(--bg-subtle)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] md:inline">
                {health.defaultModel} · permits={health.availableLlmPermits}
              </span>
            )}
            <button
              type="button"
              onClick={() => {
                setCmdOpen(true);
                setCmdQuery('');
              }}
              className="inline-flex items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-subtle)] px-3 py-1.5 text-xs text-[var(--text-muted)]"
            >
              <Command className="h-3.5 w-3.5" />
              <span className="hidden sm:inline">跳转</span>
              <kbd className="font-mono-num rounded bg-[var(--bg-surface)] px-1 text-[10px]">
                ⌘K
              </kbd>
            </button>
          </div>
        </header>

        <main className="min-h-0 flex-1 overflow-y-auto">
          <Suspense fallback={<ViewLoadingFallback />}>
            {view === 'dashboard' && (
              <DashboardPage
                onNavigate={setView}
                onOpenSettings={openSettings}
                onLaunchChat={launchChat}
              />
            )}
            {view === 'chat' && (
              <ChatWorkspacePage
                key={threadStorageScope ?? 'unauth'}
                launchDraft={chatDraft}
                userScope={threadStorageScope}
                isAuthenticated={isAuthenticated}
              />
            )}
            {view === 'workspace' && (
              <WorkspacePage
                onOpenChatSession={({ sessionId, projectId }) =>
                  launchChat({ sessionId, projectId })
                }
              />
            )}
            {view === 'employees' && (
              <EmployeesPage
                onChatWithEmployee={(employeeId) => launchChat({ employeeId })}
              />
            )}
            {view === 'signals' && (
              <ProactiveSignalsPage
                onWakeDigestSession={({ sessionId, employeeId, title, summaryMarkdown }) =>
                  launchChat({
                    sessionId,
                    employeeId,
                    initialBriefing: `### ${title}\n\n${summaryMarkdown}`,
                    prompt: '请基于上面这条主动感知简报，继续深入排查并给出具体的处理建议。',
                  })
                }
              />
            )}
            {view === 'approvals' && (
              <ApprovalsPage
                onOpenSession={({ sessionId, employeeId }) =>
                  launchChat({ sessionId, employeeId })
                }
              />
            )}
            {view === 'teams' && <TeamsPage />}
            {view === 'capabilities' && <CapabilitiesMemoryPage />}
            {view === 'usage' && (
              <TokenUsagePage
                onOpenThread={({ threadId, employeeId }) =>
                  launchChat({ sessionId: threadId, employeeId })
                }
              />
            )}
          </Suspense>
        </main>
      </div>

      {settingsOpen && (
        <Suspense fallback={null}>
          <SettingsModal
            open={settingsOpen}
            initialTab={settingsTab}
            workspaceMode={workspaceMode}
            onWorkspaceModeChange={handleWorkspaceModeChange}
            themePreference={themePreference}
            onThemePreferenceChange={handleThemePreferenceChange}
            localePreference={localePreference}
            onLocalePreferenceChange={handleLocalePreferenceChange}
            onNavigateToEmployees={handleNavigateToEmployees}
            onClose={() => setSettingsOpen(false)}
          />
        </Suspense>
      )}

      <AuthModal
        open={authEnabled && (authRequired || meFailed || Boolean(setupStatus?.needs_setup))}
        setupStatus={setupStatus}
        onAuthenticated={handleAuthenticated}
      />

      {cmdOpen && (
        <div
          className="fixed inset-0 z-40 flex items-start justify-center bg-black/40 pt-24 backdrop-blur-xs"
          onClick={() => setCmdOpen(false)}
        >
          <div
            className="w-full max-w-md overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            <input
              autoFocus
              type="text"
              value={cmdQuery}
              onChange={(e) => setCmdQuery(e.target.value)}
              placeholder="搜索工作台视图..."
              className="w-full border-b border-[var(--border-subtle)] bg-transparent px-4 py-3 text-sm outline-none"
            />
            <div className="max-h-72 overflow-y-auto p-1.5">
              {cmdFiltered.map((it) => {
                const Icon = it.icon;
                return (
                  <button
                    key={it.key}
                    type="button"
                    onClick={() => {
                      setView(it.key);
                      setCmdOpen(false);
                    }}
                    className="flex w-full items-center justify-between rounded-lg px-3 py-2 text-xs hover:bg-[var(--bg-subtle)]"
                  >
                    <span className="flex items-center gap-2 font-medium">
                      <Icon className="h-3.5 w-3.5 text-[var(--brand)]" />
                      {it.label}
                    </span>
                    <span className="text-[11px] text-[var(--text-muted)]">{it.section}</span>
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
