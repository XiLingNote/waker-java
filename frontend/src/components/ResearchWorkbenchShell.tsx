import { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertTriangle,
  Archive,
  ArchiveRestore,
  ArrowLeftRight,
  BarChart3,
  Brain,
  Check,
  Clock,
  Command,
  Cpu,
  FolderKanban,
  Layers,
  LogOut,
  MessageSquare,
  Moon,
  MoreHorizontal,
  PanelRightClose,
  PanelRightOpen,
  Pencil,
  Pin,
  PinOff,
  Plus,
  Search,
  Settings,
  Sparkles,
  Sun,
  Target,
  Trash2,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import type { ChatLaunchDraft } from '../pages/ChatWorkspacePage';
import { ResearchChatView } from '../pages/ResearchChatView';
import { PlatformIcon } from './PlatformIcon';
import { ResearchCommandPalette } from './ResearchCommandPalette';
import { useToast } from './ToastProvider';
import type { SettingsTabKey } from '../utils/settingsHelpers';

const ArtifactInspectorPane = lazy(() =>
  import('./ArtifactInspectorPane').then((m) => ({ default: m.ArtifactInspectorPane })),
);
const ScheduledTasksPanel = lazy(() =>
  import('./ScheduledTasksPanel').then((m) => ({ default: m.ScheduledTasksPanel })),
);
const CapabilitiesMemoryPage = lazy(() =>
  import('../pages/CapabilitiesMemoryPage').then((m) => ({ default: m.CapabilitiesMemoryPage })),
);
const ProactiveSignalsPage = lazy(() =>
  import('../pages/ProactiveSignalsPage').then((m) => ({ default: m.ProactiveSignalsPage })),
);
const TokenUsagePage = lazy(() =>
  import('../pages/TokenUsagePage').then((m) => ({ default: m.TokenUsagePage })),
);
const WorkspacePage = lazy(() =>
  import('../pages/WorkspacePage').then((m) => ({ default: m.WorkspacePage })),
);
import {
  defaultReasoningEffortForMode,
  loadLocalResearchPrefs,
  saveLocalResearchPrefs,
} from '../utils/researchPreferences';
import {
  deleteThreadOnServer,
  filterThreadsByArchiveState,
  loadLegacySharedThreads,
  loadLocalThreads,
  mergeRemoteThreads,
  saveLocalThreads,
  sortThreadsForDisplay,
  syncThreadArchiveToServer,
  syncThreadPinToServer,
  syncThreadToServer,
} from '../utils/threadSync';
import type {
  AgentSessionMode,
  ChatTimelineMessage,
  HealthInfo,
  LocalThreadItem,
  ResearchSubViewKey,
} from '../types/waker';

interface ResearchWorkbenchShellProps {
  userScope?: string | null;
  dark: boolean;
  onToggleDark: () => void;
  authEnabled: boolean;
  isAuthenticated: boolean;
  health?: HealthInfo;
  chatDraft: ChatLaunchDraft | null;
  onLaunchChat: (draft?: {
    employeeId?: string;
    sessionId?: string;
    projectId?: string;
    prompt?: string;
    initialBriefing?: string;
  }) => void;
  onSwitchToConsole: () => void;
  onOpenSettings: (tab?: SettingsTabKey) => void;
  onLogout: () => void;
}

interface ResearchNavItem {
  key: ResearchSubViewKey;
  label: string;
  desc: string;
  icon: React.ComponentType<{ className?: string }>;
}

const RESEARCH_NAV_ITEMS: ResearchNavItem[] = [
  { key: 'chat', label: '研究对话', desc: '深度探索与多步推理', icon: MessageSquare },
  { key: 'projects', label: '项目与回收站', desc: '资料库与归档管理', icon: FolderKanban },
  { key: 'usage', label: 'Token 用量', desc: '消耗趋势与运行历史分析', icon: BarChart3 },
  { key: 'schedules', label: '定时任务', desc: '周期巡检与信号触发', icon: Clock },
  { key: 'memory', label: '长期记忆', desc: '事实沉淀与上下文记忆', icon: Brain },
  { key: 'capabilities', label: '技能与 MCP', desc: '工具扩展与插件能力', icon: Cpu },
];

function createThreadId(): string {
  return `thr-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
}

export function ResearchWorkbenchShell({
  userScope,
  dark,
  onToggleDark,
  authEnabled,
  isAuthenticated,
  health,
  chatDraft,
  onLaunchChat,
  onSwitchToConsole,
  onOpenSettings,
  onLogout,
}: ResearchWorkbenchShellProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();
  const canQueryProtected = (!authEnabled || isAuthenticated) && userScope !== null;

  const [subView, setSubView] = useState<ResearchSubViewKey>(() => {
    if (typeof window !== 'undefined' && window.location.pathname === '/workspace/usage') {
      return 'usage';
    }
    return 'chat';
  });
  const [scheduleMode, setScheduleMode] = useState<'tasks' | 'signals'>('tasks');
  const [artifactOpen, setArtifactOpen] = useState(true);
  const [artifactWidthMode, setArtifactWidthMode] = useState<'normal' | 'wide'>('normal');
  const [paletteOpen, setPaletteOpen] = useState(false);

  // 当前会话分级模式（用于命令面板展示与跨组件联动）
  const [currentMode, setCurrentMode] = useState<AgentSessionMode>(
    () => loadLocalResearchPrefs().mode ?? 'pro',
  );
  const [modeOverrideRequest, setModeOverrideRequest] = useState<{
    mode: AgentSessionMode;
    nonce: number;
  } | null>(null);

  // 研究线程状态（按登录用户作用域隔离本地线程存储，并与后端 /api/threads 跨端同步）
  const [threads, setThreads] = useState<LocalThreadItem[]>(() => loadLocalThreads(userScope));
  const threadsRef = useRef<LocalThreadItem[]>(threads);
  threadsRef.current = threads;

  const [activeThreadId, setActiveThreadId] = useState<string>(() => {
    const existing = loadLocalThreads(userScope);
    const firstActive = existing.find((t) => !t.archived);
    return firstActive?.threadId || existing[0]?.threadId || createThreadId();
  });
  const [pendingPrompt, setPendingPrompt] = useState<string | undefined>(undefined);

  // 左栏 Tab、搜索、筛选、分组、更多菜单、内联重命名与删除确认弹窗状态
  const [threadListTab, setThreadListTab] = useState<'active' | 'archived'>('active');
  const [searchQuery, setSearchQuery] = useState('');
  const [projectFilter, setProjectFilter] = useState<string>('all');
  const [groupByProject, setGroupByProject] = useState(true);
  const [openMenuThreadId, setOpenMenuThreadId] = useState<string | null>(null);
  const [renamingThreadId, setRenamingThreadId] = useState<string | null>(null);
  const [renameDraft, setRenameDraft] = useState('');
  const [deleteTargetThread, setDeleteTargetThread] = useState<LocalThreadItem | null>(null);

  const { data: projects = [], isSuccess: projectsLoaded } = useQuery({
    queryKey: ['projects', 'active'],
    queryFn: () => wakerApi.listProjects('active'),
    enabled: canQueryProtected,
  });

  const {
    data: threadArtifacts = [],
    refetch: refetchArtifacts,
    isFetching: fetchingArtifacts,
  } = useQuery({
    queryKey: ['thread-artifacts', activeThreadId],
    queryFn: () => wakerApi.listThreadArtifacts(activeThreadId),
    enabled: canQueryProtected && Boolean(activeThreadId),
    retry: false,
  });

  useEffect(() => {
    saveLocalThreads(threads, 80, userScope);
  }, [threads, userScope]);

  // 全局 ⌘K / Ctrl+K 打开研究命令面板
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setPaletteOpen((v) => !v);
      } else if (e.key === 'Escape') {
        setOpenMenuThreadId(null);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);

  // 点击空白处关闭线程更多菜单
  useEffect(() => {
    if (!openMenuThreadId) return;
    const onMouseDown = (e: MouseEvent) => {
      const target = e.target as HTMLElement | null;
      if (target?.closest('[data-thread-menu-root="true"]')) {
        return;
      }
      setOpenMenuThreadId(null);
    };
    document.addEventListener('mousedown', onMouseDown);
    return () => document.removeEventListener('mousedown', onMouseDown);
  }, [openMenuThreadId]);

  // 登录后自动拉取后端全部线程（含已归档）并与当前用户作用域本地缓存合并去重
  useEffect(() => {
    if (!canQueryProtected) return;
    let cancelled = false;
    void wakerApi
      .listThreads({ include_archived: true, limit: 200 })
      .then((remote) => {
        if (cancelled || remote.length === 0) return;
        const legacyFallbackThreads = loadLegacySharedThreads();
        setThreads((prev) =>
          mergeRemoteThreads(prev, remote, { legacyFallbackThreads }),
        );
      })
      .catch(() => {
        // 离线或后端不可达时保留本地线程列表
      });
    return () => {
      cancelled = true;
    };
  }, [canQueryProtected]);

  // 响应外部唤醒（新建、项目会话打开、主动简报唤醒）
  useEffect(() => {
    if (!chatDraft) return;
    const tid = chatDraft.sessionId || createThreadId();
    const empId = chatDraft.employeeId || 'general-assistant';
    setActiveThreadId(tid);
    setSubView('chat');
    if (chatDraft.prompt) {
      setPendingPrompt(chatDraft.prompt);
    }
    const existing = threadsRef.current.find((t) => t.threadId === tid);
    if (existing) {
      if (existing.archived) {
        setThreadListTab('archived');
      }
      if (chatDraft.projectId && existing.projectId !== chatDraft.projectId) {
        const nextItem: LocalThreadItem = {
          ...existing,
          projectId: chatDraft.projectId,
          updatedAt: new Date().toISOString(),
        };
        setThreads((prev) =>
          sortThreadsForDisplay(prev.map((t) => (t.threadId === tid ? nextItem : t))),
        );
        void syncThreadToServer(nextItem, { includeProjectId: true });
      }
      return;
    }
    const initialMsgs: ChatTimelineMessage[] = chatDraft.initialBriefing
      ? [
          {
            id: `brief-${Date.now()}`,
            role: 'assistant',
            content: chatDraft.initialBriefing,
            ts: new Date().toISOString(),
          },
        ]
      : [];
    const created: LocalThreadItem = {
      threadId: tid,
      title: chatDraft.sessionId ? `研究会话 ${tid.slice(0, 10)}` : '新研究对话',
      employeeId: empId,
      projectId: chatDraft.projectId,
      lastMessagePreview: chatDraft.initialBriefing?.slice(0, 160),
      pinned: false,
      archived: false,
      updatedAt: new Date().toISOString(),
      messages: initialMsgs,
    };
    setThreads((prev) =>
      prev.some((t) => t.threadId === tid) ? prev : sortThreadsForDisplay([created, ...prev]),
    );
    setThreadListTab('active');
    void syncThreadToServer(created, { includeProjectId: true });
  }, [chatDraft]);

  // 同步 /workspace/usage 地址栏路径，保持刷新与深链体验一致
  useEffect(() => {
    if (typeof window === 'undefined') return;
    try {
      const currentPath = window.location.pathname;
      if (subView === 'usage' && currentPath !== '/workspace/usage') {
        window.history.replaceState({}, '', '/workspace/usage');
      } else if (subView !== 'usage' && currentPath === '/workspace/usage') {
        window.history.replaceState({}, '', '/');
      }
    } catch {
      // 忽略 history API 限制
    }
  }, [subView]);

  const activeNav =
    RESEARCH_NAV_ITEMS.find((item) => item.key === subView) ?? RESEARCH_NAV_ITEMS[0];

  const activeThread = useMemo(
    () => threads.find((t) => t.threadId === activeThreadId),
    [threads, activeThreadId],
  );

  const projectNameMap = useMemo(() => {
    const map = new Map<string, string>();
    for (const p of projects) {
      map.set(p.id, p.name);
    }
    return map;
  }, [projects]);

  const activeTabCount = useMemo(
    () => threads.filter((t) => !t.archived).length,
    [threads],
  );
  const archivedTabCount = useMemo(
    () => threads.filter((t) => Boolean(t.archived)).length,
    [threads],
  );

  const filteredThreads = useMemo(() => {
    const scoped = filterThreadsByArchiveState(threads, threadListTab);
    const kw = searchQuery.trim().toLowerCase();
    return scoped.filter((t) => {
      if (projectFilter === 'unbound' && t.projectId) {
        return false;
      }
      if (projectFilter !== 'all' && projectFilter !== 'unbound' && t.projectId !== projectFilter) {
        return false;
      }
      if (!kw) return true;
      if (
        t.title.toLowerCase().includes(kw) ||
        t.threadId.toLowerCase().includes(kw) ||
        (t.lastMessagePreview && t.lastMessagePreview.toLowerCase().includes(kw))
      ) {
        return true;
      }
      return t.messages.some((m) => m.content.toLowerCase().includes(kw));
    });
  }, [threads, threadListTab, searchQuery, projectFilter]);

  const groupedThreads = useMemo(() => {
    if (!groupByProject) {
      return [
        {
          groupKey: '__all__',
          label: threadListTab === 'archived' ? '已归档会话' : '近期会话',
          items: filteredThreads,
        },
      ];
    }
    const groups = new Map<string, { groupKey: string; label: string; items: LocalThreadItem[] }>();
    for (const t of filteredThreads) {
      const pid = t.projectId || '__unbound__';
      const label = t.projectId
        ? projectNameMap.get(t.projectId) || `项目 ${t.projectId.slice(0, 8)}`
        : '未绑定项目';
      const existing = groups.get(pid);
      if (existing) {
        existing.items.push(t);
      } else {
        groups.set(pid, { groupKey: pid, label, items: [t] });
      }
    }
    return Array.from(groups.values())
      .map((g) => ({ ...g, items: sortThreadsForDisplay(g.items) }))
      .sort((a, b) => {
        // 含置顶会话的分组优先排在前面
        const aHasPinned = a.items.some((item) => item.pinned);
        const bHasPinned = b.items.some((item) => item.pinned);
        if (aHasPinned !== bHasPinned) return aHasPinned ? -1 : 1;
        if (a.groupKey === '__unbound__') return 1;
        if (b.groupKey === '__unbound__') return -1;
        return a.label.localeCompare(b.label, 'zh-CN');
      });
  }, [filteredThreads, groupByProject, projectNameMap, threadListTab]);

  const handleNewResearchChat = useCallback(() => {
    const tid = createThreadId();
    const boundProject =
      projectFilter !== 'all' && projectFilter !== 'unbound'
        ? projectFilter
        : activeThread?.projectId;
    const item: LocalThreadItem = {
      threadId: tid,
      title: '新研究对话',
      employeeId: activeThread?.employeeId || 'general-assistant',
      projectId: boundProject || undefined,
      pinned: false,
      archived: false,
      updatedAt: new Date().toISOString(),
      messages: [],
    };
    setThreads((prev) => sortThreadsForDisplay([item, ...prev]));
    setActiveThreadId(tid);
    setThreadListTab('active');
    setSubView('chat');
    void syncThreadToServer(item, { includeProjectId: true });
  }, [activeThread?.employeeId, activeThread?.projectId, projectFilter]);

  const handleUpdateThread = useCallback(
    (threadId: string, updater: (prev: LocalThreadItem | undefined) => LocalThreadItem) => {
      const current = threadsRef.current.find((t) => t.threadId === threadId);
      const nextItem = updater(current);
      setThreads((prev) => {
        const idx = prev.findIndex((t) => t.threadId === threadId);
        if (idx === -1) {
          return sortThreadsForDisplay([nextItem, ...prev]);
        }
        const next = [...prev];
        next[idx] = updater(next[idx]);
        return sortThreadsForDisplay(next);
      });
      void syncThreadToServer(nextItem, { includeProjectId: true });
    },
    [],
  );

  const handleSelectProjectForThread = useCallback((threadId: string, projectId: string) => {
    const existing = threadsRef.current.find((t) => t.threadId === threadId);
    const now = new Date().toISOString();
    const nextItem: LocalThreadItem = existing
      ? { ...existing, projectId: projectId || undefined, updatedAt: now }
      : {
          threadId,
          title: '新研究对话',
          employeeId: 'general-assistant',
          projectId: projectId || undefined,
          updatedAt: now,
          messages: [],
        };
    setThreads((prev) => {
      const exists = prev.some((t) => t.threadId === threadId);
      if (!exists) {
        return sortThreadsForDisplay([nextItem, ...prev]);
      }
      return sortThreadsForDisplay(
        prev.map((t) =>
          t.threadId === threadId
            ? { ...t, projectId: projectId || undefined, updatedAt: now }
            : t,
        ),
      );
    });
    void syncThreadToServer(nextItem, { includeProjectId: true });
  }, []);

  const handleTogglePinThread = useCallback(
    (threadId: string) => {
      const target = threadsRef.current.find((t) => t.threadId === threadId);
      if (!target) return;
      const nextPinned = !target.pinned;
      const now = new Date().toISOString();
      setThreads((prev) =>
        sortThreadsForDisplay(
          prev.map((t) =>
            t.threadId === threadId
              ? {
                  ...t,
                  pinned: nextPinned,
                  pinnedAt: nextPinned ? now : undefined,
                  updatedAt: now,
                }
              : t,
          ),
        ),
      );
      setOpenMenuThreadId(null);
      notify(nextPinned ? `已置顶「${target.title}」` : `已取消置顶「${target.title}」`);
      void syncThreadPinToServer(threadId, nextPinned);
    },
    [notify],
  );

  const applyArchiveState = useCallback((threadId: string, nextArchived: boolean) => {
    const now = new Date().toISOString();
    setThreads((prev) =>
      sortThreadsForDisplay(
        prev.map((t) =>
          t.threadId === threadId
            ? {
                ...t,
                archived: nextArchived,
                archivedAt: nextArchived ? now : undefined,
                updatedAt: now,
              }
            : t,
        ),
      ),
    );
    void syncThreadArchiveToServer(threadId, nextArchived);
  }, []);

  const handleToggleArchiveThread = useCallback(
    (threadId: string, nextArchivedOverride?: boolean) => {
      const target = threadsRef.current.find((t) => t.threadId === threadId);
      if (!target) return;
      const nextArchived =
        nextArchivedOverride !== undefined ? nextArchivedOverride : !Boolean(target.archived);
      applyArchiveState(threadId, nextArchived);
      setOpenMenuThreadId(null);

      if (nextArchived) {
        notify(`已归档会话「${target.title}」`, 'info', {
          action: {
            label: '撤销',
            onClick: () => {
              applyArchiveState(threadId, false);
              setThreadListTab('active');
              notify(`已撤销归档「${target.title}」`);
            },
          },
          durationMs: 6000,
        });
      } else {
        notify(`已恢复会话「${target.title}」至近期会话`);
      }
    },
    [applyArchiveState, notify],
  );

  const handleStartRename = (thread: LocalThreadItem) => {
    setOpenMenuThreadId(null);
    setRenamingThreadId(thread.threadId);
    setRenameDraft(thread.title);
  };

  const handleCommitRename = () => {
    if (!renamingThreadId) return;
    const nextTitle = renameDraft.trim();
    if (nextTitle) {
      const clipped = nextTitle.slice(0, 60);
      const now = new Date().toISOString();
      const target = threadsRef.current.find((t) => t.threadId === renamingThreadId);
      setThreads((prev) =>
        sortThreadsForDisplay(
          prev.map((t) =>
            t.threadId === renamingThreadId ? { ...t, title: clipped, updatedAt: now } : t,
          ),
        ),
      );
      if (target) {
        void syncThreadToServer(
          { ...target, title: clipped, updatedAt: now },
          { includeProjectId: true },
        );
      }
    }
    setRenamingThreadId(null);
    setRenameDraft('');
  };

  const handleRequestDeleteThread = (thread: LocalThreadItem) => {
    setOpenMenuThreadId(null);
    setDeleteTargetThread(thread);
  };

  const handleConfirmDeleteThread = () => {
    if (!deleteTargetThread) return;
    const targetId = deleteTargetThread.threadId;
    const targetTitle = deleteTargetThread.title;
    setThreads((prev) => {
      const next = prev.filter((t) => t.threadId !== targetId);
      if (activeThreadId === targetId) {
        const nextActive = next.find((t) => !t.archived) ?? next[0];
        setActiveThreadId(nextActive?.threadId || createThreadId());
      }
      return next;
    });
    if (renamingThreadId === targetId) {
      setRenamingThreadId(null);
    }
    setDeleteTargetThread(null);
    notify(`已删除会话「${targetTitle}」`);
    void deleteThreadOnServer(targetId);
  };

  const handlePaletteSelectMode = useCallback(
    (nextMode: AgentSessionMode) => {
      const nextEffort = defaultReasoningEffortForMode(nextMode);
      setCurrentMode(nextMode);
      setModeOverrideRequest({ mode: nextMode, nonce: Date.now() });
      saveLocalResearchPrefs({ mode: nextMode, reasoningEffort: nextEffort });
      void wakerApi.patchPreferences({ mode: nextMode, reasoning_effort: nextEffort }).then((ok) => {
        if (ok) {
          void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
        }
      });
      notify(`已切换执行模式为 ${nextMode.toUpperCase()}`);
    },
    [notify, queryClient],
  );

  const handleInvalidateThread = useCallback(
    (invalidThreadId: string, replacementThread?: LocalThreadItem): string => {
      const remaining = threadsRef.current.filter((t) => t.threadId !== invalidThreadId);
      if (replacementThread) {
        setThreads((prev) => {
          const filtered = prev.filter(
            (t) =>
              t.threadId !== invalidThreadId &&
              t.threadId !== replacementThread.threadId,
          );
          return sortThreadsForDisplay([replacementThread, ...filtered]);
        });
        setActiveThreadId(replacementThread.threadId);
        setThreadListTab('active');
        void syncThreadToServer(replacementThread, { includeProjectId: true });
        return replacementThread.threadId;
      }
      const fallbackId =
        (remaining.find((t) => !t.archived) ?? remaining[0])?.threadId || createThreadId();
      setThreads((prev) => prev.filter((t) => t.threadId !== invalidThreadId));
      setActiveThreadId((prevActive) =>
        prevActive === invalidThreadId ? fallbackId : prevActive,
      );
      return fallbackId;
    },
    [],
  );

  const handleSelectThreadFromPalette = useCallback((threadId: string) => {
    const target = threadsRef.current.find((t) => t.threadId === threadId);
    if (target) {
      setThreadListTab(target.archived ? 'archived' : 'active');
    }
    setActiveThreadId(threadId);
    setSubView('chat');
  }, []);

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-[var(--bg-canvas)] text-[var(--text-primary)]">
      {/* 左栏：导航与研究会话列表 */}
      <aside className="flex w-72 shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--bg-surface)]">
        <div className="space-y-2 border-b border-[var(--border-subtle)] p-3">
          <div className="flex items-center justify-between gap-2">
            <div className="flex min-w-0 items-center gap-2">
              <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-gradient-to-br from-indigo-500 to-violet-600 text-white shadow-xs">
                <Sparkles className="h-4 w-4" />
              </div>
              <div className="min-w-0">
                <div className="truncate text-sm font-semibold tracking-tight">研究工作台</div>
                <div className="truncate text-[10px] text-[var(--text-muted)]">
                  DeerFlow 风格深度研究
                </div>
              </div>
            </div>
            <button
              type="button"
              onClick={() => setPaletteOpen(true)}
              className="inline-flex shrink-0 items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 text-[10px] font-medium text-[var(--text-muted)] transition hover:border-[var(--brand)] hover:text-[var(--brand)]"
              title="全局搜索与命令面板 (⌘K / Ctrl+K)"
            >
              <Command className="h-3 w-3" />
              <span className="font-mono-num">⌘K</span>
            </button>
          </div>

          <button
            type="button"
            onClick={onSwitchToConsole}
            className="flex w-full items-center justify-between rounded-xl border border-[var(--brand)]/30 bg-[var(--brand-soft)] px-3 py-2 text-xs font-medium text-[var(--brand)] transition hover:bg-[var(--brand)] hover:text-white"
            title="切换回数字员工控制台"
          >
            <span className="flex items-center gap-2">
              <ArrowLeftRight className="h-3.5 w-3.5 shrink-0" />
              <span>返回数字员工控制台</span>
            </span>
          </button>

          <button
            type="button"
            onClick={handleNewResearchChat}
            className="flex w-full items-center justify-center gap-1.5 rounded-xl bg-[var(--brand)] px-3 py-2 text-xs font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)]"
          >
            <Plus className="h-4 w-4 shrink-0" />
            <span>新建研究对话</span>
          </button>
        </div>

        {/* 研究子视图导航 */}
        <nav className="space-y-0.5 border-b border-[var(--border-subtle)] px-2.5 py-2">
          <div className="mb-1 px-2 text-[11px] font-medium text-[var(--text-muted)]">
            研究空间
          </div>
          {RESEARCH_NAV_ITEMS.map((item) => {
            const Icon = item.icon;
            const active = item.key === subView;
            return (
              <button
                key={item.key}
                type="button"
                onClick={() => setSubView(item.key)}
                className={`flex w-full items-center gap-2.5 rounded-xl px-2.5 py-1.5 text-left text-xs font-medium transition ${
                  active
                    ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                    : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]'
                }`}
              >
                <Icon className="h-4 w-4 shrink-0" />
                <span className="truncate">{item.label}</span>
              </button>
            );
          })}
        </nav>

        {/* 研究会话列表管理区 */}
        <div className="flex min-h-0 flex-1 flex-col px-2.5 py-2.5">
          {/* 近期会话 / 已归档 Tab 切换 */}
          <div className="mb-2 flex items-center justify-between gap-1">
            <div className="grid flex-1 grid-cols-2 gap-1 rounded-lg bg-[var(--bg-canvas)] p-0.5 text-[11px]">
              <button
                type="button"
                onClick={() => setThreadListTab('active')}
                className={`inline-flex items-center justify-center gap-1 rounded-md px-2 py-1 font-medium transition ${
                  threadListTab === 'active'
                    ? 'bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-2xs'
                    : 'text-[var(--text-muted)] hover:text-[var(--text-primary)]'
                }`}
              >
                <span>近期会话</span>
                <span className="font-mono-num text-[10px] opacity-75">{activeTabCount}</span>
              </button>
              <button
                type="button"
                onClick={() => setThreadListTab('archived')}
                className={`inline-flex items-center justify-center gap-1 rounded-md px-2 py-1 font-medium transition ${
                  threadListTab === 'archived'
                    ? 'bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-2xs'
                    : 'text-[var(--text-muted)] hover:text-[var(--text-primary)]'
                }`}
              >
                <span>已归档</span>
                <span className="font-mono-num text-[10px] opacity-75">{archivedTabCount}</span>
              </button>
            </div>
            <button
              type="button"
              onClick={() => setGroupByProject((v) => !v)}
              className={`inline-flex shrink-0 items-center gap-1 rounded-md px-1.5 py-1 text-[10px] transition ${
                groupByProject
                  ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                  : 'text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]'
              }`}
              title="按关联项目分组展示"
            >
              <Layers className="h-3 w-3" />
            </button>
          </div>

          {/* 关键词搜索 + 按项目筛选 */}
          <div className="mb-2 space-y-1.5">
            <div className="flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 focus-within:border-[var(--brand)]">
              <Search className="h-3.5 w-3.5 shrink-0 text-[var(--text-muted)]" />
              <input
                type="text"
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
                placeholder={
                  threadListTab === 'archived'
                    ? '搜索已归档会话...'
                    : '搜索近期会话标题或内容...'
                }
                className="min-w-0 flex-1 bg-transparent text-[11px] outline-none"
              />
              {searchQuery && (
                <button
                  type="button"
                  onClick={() => setSearchQuery('')}
                  className="text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                >
                  <X className="h-3 w-3" />
                </button>
              )}
            </div>

            <select
              value={projectFilter}
              onChange={(e) => setProjectFilter(e.target.value)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 text-[11px] text-[var(--text-secondary)] outline-none focus:border-[var(--brand)]"
              title="按项目筛选研究线程"
            >
              <option value="all">全部项目</option>
              <option value="unbound">未绑定项目</option>
              {projects.map((p) => (
                <option key={p.id} value={p.id}>
                  项目：{p.name}
                </option>
              ))}
            </select>
          </div>

          {/* 线程分组列表 */}
          <div className="min-h-0 flex-1 space-y-2.5 overflow-y-auto pr-0.5">
            {filteredThreads.length === 0 ? (
              <div className="flex flex-col items-center justify-center rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)]/60 p-4 text-center">
                {threadListTab === 'archived' ? (
                  <Archive className="mb-1.5 h-4 w-4 text-[var(--text-muted)]/70" />
                ) : (
                  <MessageSquare className="mb-1.5 h-4 w-4 text-[var(--text-muted)]/70" />
                )}
                <div className="text-[11px] font-medium text-[var(--text-secondary)]">
                  {threadListTab === 'archived'
                    ? archivedTabCount === 0
                      ? '暂无已归档会话'
                      : '无匹配的已归档会话'
                    : activeTabCount === 0
                      ? '暂无近期会话'
                      : '无匹配结果'}
                </div>
                <p className="mt-1 text-[10px] leading-relaxed text-[var(--text-muted)]">
                  {threadListTab === 'archived'
                    ? '通过会话更多菜单可将阶段性结束的对话归档沉淀，随时支持恢复。'
                    : activeTabCount === 0
                      ? '点击上方「新建研究对话」或直接发送消息即可创建。'
                      : '请尝试清空搜索关键词或切换项目筛选条件。'}
                </p>
              </div>
            ) : (
              groupedThreads.map((group) => (
                <div key={group.groupKey} className="space-y-1">
                  {groupByProject && (
                    <div className="flex items-center justify-between px-1.5 text-[10px] font-medium text-[var(--text-muted)]">
                      <span className="truncate">{group.label}</span>
                      <span className="font-mono-num">{group.items.length}</span>
                    </div>
                  )}
                  {group.items.map((thread) => {
                    const isActive = thread.threadId === activeThreadId;
                    const isRenaming = renamingThreadId === thread.threadId;
                    const isMenuOpen = openMenuThreadId === thread.threadId;
                    return (
                      <div
                        key={thread.threadId}
                        data-thread-menu-root="true"
                        className={`group relative rounded-xl border px-2 py-1.5 text-xs transition ${
                          isActive
                            ? 'border-[var(--brand)]/35 bg-[var(--brand-soft)] text-[var(--brand)]'
                            : 'border-transparent hover:bg-[var(--bg-subtle)]'
                        }`}
                      >
                        {isRenaming ? (
                          <div className="flex items-center gap-1">
                            <input
                              type="text"
                              autoFocus
                              value={renameDraft}
                              onChange={(e) => setRenameDraft(e.target.value)}
                              onKeyDown={(e) => {
                                if (e.key === 'Enter') {
                                  e.preventDefault();
                                  handleCommitRename();
                                } else if (e.key === 'Escape') {
                                  setRenamingThreadId(null);
                                }
                              }}
                              onBlur={handleCommitRename}
                              className="min-w-0 flex-1 rounded border border-[var(--brand)] bg-[var(--bg-canvas)] px-1.5 py-0.5 text-[11px] text-[var(--text-primary)] outline-none"
                            />
                            <button
                              type="button"
                              onMouseDown={(e) => {
                                e.preventDefault();
                                handleCommitRename();
                              }}
                              className="rounded p-0.5 text-emerald-600 hover:bg-emerald-500/10"
                              title="保存名称"
                            >
                              <Check className="h-3 w-3" />
                            </button>
                          </div>
                        ) : (
                          <div className="flex items-start justify-between gap-1">
                            <button
                              type="button"
                              onClick={() => {
                                setActiveThreadId(thread.threadId);
                                setSubView('chat');
                              }}
                              onDoubleClick={() => handleStartRename(thread)}
                              className="min-w-0 flex-1 text-left"
                              title="点击切换，双击重命名"
                            >
                              <div className="flex items-center gap-1">
                                {thread.channelType && (
                                  <PlatformIcon platform={thread.channelType} size={14} />
                                )}
                                {thread.pinned && (
                                  <Pin className="h-3 w-3 shrink-0 fill-current text-amber-500" />
                                )}
                                <span className="truncate font-medium leading-snug">
                                  {thread.title}
                                </span>
                                {thread.goal?.active && (
                                  <span
                                    title={`活动目标：${thread.goal.objective}`}
                                    className="shrink-0 text-emerald-600 dark:text-emerald-400"
                                  >
                                    <Target className="h-2.5 w-2.5" />
                                  </span>
                                )}
                              </div>
                              <div className="font-mono-num mt-0.5 truncate text-[10px] text-[var(--text-muted)]">
                                {thread.messages.length > 0
                                  ? `${thread.messages.length} 条 · ${thread.employeeId}`
                                  : thread.lastMessagePreview
                                    ? thread.lastMessagePreview
                                    : `${thread.messages.length} 条 · ${thread.employeeId}`}
                              </div>
                            </button>

                            <div
                              className={`flex shrink-0 items-center gap-0.5 transition ${
                                isMenuOpen
                                  ? 'opacity-100'
                                  : 'opacity-0 group-hover:opacity-100 focus-within:opacity-100'
                              }`}
                            >
                              <button
                                type="button"
                                onClick={() => handleTogglePinThread(thread.threadId)}
                                className={`rounded p-1 transition hover:bg-[var(--bg-surface)] ${
                                  thread.pinned
                                    ? 'text-amber-500'
                                    : 'text-[var(--text-muted)] hover:text-[var(--text-primary)]'
                                }`}
                                title={thread.pinned ? '取消置顶' : '置顶会话'}
                              >
                                {thread.pinned ? (
                                  <PinOff className="h-3 w-3" />
                                ) : (
                                  <Pin className="h-3 w-3" />
                                )}
                              </button>
                              <button
                                type="button"
                                aria-label="会话更多操作"
                                aria-expanded={isMenuOpen}
                                onClick={(e) => {
                                  e.stopPropagation();
                                  setOpenMenuThreadId((curr) =>
                                    curr === thread.threadId ? null : thread.threadId,
                                  );
                                }}
                                className="rounded p-1 text-[var(--text-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--text-primary)]"
                                title="更多操作"
                              >
                                <MoreHorizontal className="h-3.5 w-3.5" />
                              </button>
                            </div>
                          </div>
                        )}

                        {/* 线程更多操作下拉菜单 */}
                        {isMenuOpen && !isRenaming && (
                          <div
                            role="menu"
                            className="absolute right-2 top-8 z-40 w-36 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] p-1 text-[11px] text-[var(--text-primary)] shadow-xl"
                          >
                            <button
                              type="button"
                              role="menuitem"
                              onClick={() => handleTogglePinThread(thread.threadId)}
                              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--bg-subtle)]"
                            >
                              {thread.pinned ? (
                                <>
                                  <PinOff className="h-3.5 w-3.5 text-amber-500" />
                                  <span>取消置顶</span>
                                </>
                              ) : (
                                <>
                                  <Pin className="h-3.5 w-3.5 text-amber-500" />
                                  <span>置顶会话</span>
                                </>
                              )}
                            </button>
                            <button
                              type="button"
                              role="menuitem"
                              onClick={() => handleToggleArchiveThread(thread.threadId)}
                              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--bg-subtle)]"
                            >
                              {thread.archived ? (
                                <>
                                  <ArchiveRestore className="h-3.5 w-3.5 text-emerald-500" />
                                  <span>恢复会话</span>
                                </>
                              ) : (
                                <>
                                  <Archive className="h-3.5 w-3.5 text-[var(--text-muted)]" />
                                  <span>归档会话</span>
                                </>
                              )}
                            </button>
                            <button
                              type="button"
                              role="menuitem"
                              onClick={() => handleStartRename(thread)}
                              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--bg-subtle)]"
                            >
                              <Pencil className="h-3.5 w-3.5 text-[var(--text-muted)]" />
                              <span>重命名</span>
                            </button>
                            <div className="my-1 border-t border-[var(--border-subtle)]" />
                            <button
                              type="button"
                              role="menuitem"
                              onClick={() => handleRequestDeleteThread(thread)}
                              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-rose-600 hover:bg-rose-500/10 dark:text-rose-400"
                            >
                              <Trash2 className="h-3.5 w-3.5" />
                              <span>删除会话</span>
                            </button>
                          </div>
                        )}

                        {/* 选中线程内快捷绑定/切换关联项目 */}
                        {isActive && !isRenaming && (
                          <div className="mt-1.5 flex items-center gap-1 border-t border-[var(--brand)]/15 pt-1">
                            <FolderKanban className="h-3 w-3 shrink-0 text-[var(--brand)]/75" />
                            <select
                              value={thread.projectId || ''}
                              onChange={(e) =>
                                handleSelectProjectForThread(thread.threadId, e.target.value)
                              }
                              className="min-w-0 flex-1 truncate rounded bg-[var(--bg-surface)]/80 px-1 py-0.5 text-[10px] text-[var(--text-secondary)] outline-none"
                              title="快速绑定或切换该线程关联的项目"
                            >
                              <option value="">未绑定项目</option>
                              {projects.map((p) => (
                                <option key={p.id} value={p.id}>
                                  {p.name}
                                </option>
                              ))}
                            </select>
                          </div>
                        )}
                      </div>
                    );
                  })}
                </div>
              ))
            )}
          </div>
        </div>

        {/* 左栏底部工具栏 */}
        <div className="space-y-1.5 border-t border-[var(--border-subtle)] p-2.5">
          <button
            type="button"
            onClick={() => onOpenSettings('models')}
            className="flex w-full items-center gap-2.5 rounded-xl px-2.5 py-2 text-xs font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
          >
            <Settings className="h-4 w-4 shrink-0" />
            <span>系统设置与偏好</span>
          </button>
          <div className="flex items-center justify-between px-1 pt-0.5 text-xs text-[var(--text-muted)]">
            <button
              type="button"
              onClick={onToggleDark}
              className="inline-flex items-center gap-1.5 rounded-lg px-2 py-1 hover:bg-[var(--bg-subtle)]"
            >
              {dark ? <Sun className="h-3.5 w-3.5" /> : <Moon className="h-3.5 w-3.5" />}
              <span>{dark ? '浅色' : '深色'}</span>
            </button>
            {authEnabled && isAuthenticated && (
              <button
                type="button"
                onClick={onLogout}
                className="inline-flex items-center gap-1 rounded-lg px-2 py-1 hover:bg-[var(--bg-subtle)]"
                title="退出登录"
              >
                <LogOut className="h-3.5 w-3.5" />
                <span>退出</span>
              </button>
            )}
          </div>
        </div>
      </aside>

      {/* 中栏：当前研究子视图主区域 */}
      <div className="flex min-w-0 flex-1 flex-col">
        <header className="flex h-13 shrink-0 items-center justify-between border-b border-[var(--border-subtle)] bg-[var(--bg-surface)] px-5">
          <div className="flex min-w-0 items-center gap-2.5">
            {subView === 'chat' && activeThread?.pinned && (
              <Pin className="h-3.5 w-3.5 shrink-0 fill-current text-amber-500" />
            )}
            <h1 className="truncate text-sm font-semibold">
              {subView === 'chat' && activeThread?.title ? activeThread.title : activeNav.label}
            </h1>
            {subView === 'chat' && activeThread?.archived && (
              <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-amber-500/15 px-2 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300">
                <Archive className="h-2.5 w-2.5" />
                已归档
              </span>
            )}
            <span className="hidden truncate text-xs text-[var(--text-muted)] sm:inline">
              {activeNav.desc}
            </span>
          </div>
          <div className="flex items-center gap-2">
            {health && (
              <span className="font-mono-num hidden rounded-lg bg-[var(--bg-subtle)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] lg:inline">
                {health.defaultModel} · permits={health.availableLlmPermits}
              </span>
            )}
            <button
              type="button"
              onClick={() => setPaletteOpen(true)}
              className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-subtle)] px-2.5 py-1.5 text-xs text-[var(--text-muted)] transition hover:border-[var(--brand)] hover:text-[var(--text-primary)]"
              title="搜索历史会话或运行快捷命令 (⌘K / Ctrl+K)"
            >
              <Search className="h-3.5 w-3.5" />
              <span className="hidden md:inline">搜索/命令</span>
              <kbd className="font-mono-num rounded bg-[var(--bg-surface)] px-1 text-[10px]">
                ⌘K
              </kbd>
            </button>
            <button
              type="button"
              onClick={() => setArtifactOpen((v) => !v)}
              className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-subtle)] px-2.5 py-1.5 text-xs font-medium text-[var(--text-secondary)] transition hover:text-[var(--text-primary)]"
              title={artifactOpen ? '收起 Artifact 预览区' : '展开 Artifact 预览区'}
            >
              {artifactOpen ? (
                <PanelRightClose className="h-3.5 w-3.5" />
              ) : (
                <PanelRightOpen className="h-3.5 w-3.5" />
              )}
              <span className="hidden sm:inline">Artifact</span>
              {threadArtifacts.length > 0 && (
                <span className="font-mono-num rounded bg-[var(--brand-soft)] px-1 text-[10px] font-semibold text-[var(--brand)]">
                  {threadArtifacts.length}
                </span>
              )}
            </button>
          </div>
        </header>

        <main className="min-h-0 flex-1 overflow-y-auto">
          {subView === 'chat' && (
            <ResearchChatView
              activeThreadId={activeThreadId}
              activeThread={activeThread}
              allThreads={threads}
              projects={projects}
              projectsLoaded={projectsLoaded}
              sessionReady={canQueryProtected}
              initialPrompt={pendingPrompt}
              onConsumeInitialPrompt={() => setPendingPrompt(undefined)}
              onUpdateThread={handleUpdateThread}
              onInvalidateThread={handleInvalidateThread}
              onSelectProjectForThread={handleSelectProjectForThread}
              onRestoreArchivedThread={(threadId) => {
                handleToggleArchiveThread(threadId, false);
                setThreadListTab('active');
              }}
              modeOverrideRequest={modeOverrideRequest}
              onModeSynced={setCurrentMode}
              onOpenArtifactPanel={() => setArtifactOpen(true)}
              onOpenUsageDashboard={() => setSubView('usage')}
              onArtifactsUpdated={() => void refetchArtifacts()}
              artifactCount={threadArtifacts.length}
            />
          )}
          {subView !== 'chat' && (
            <Suspense
              fallback={
                <div className="flex h-full min-h-[240px] items-center justify-center text-xs text-[var(--text-muted)]">
                  正在加载研究子视图...
                </div>
              }
            >
              {subView === 'projects' && (
                <WorkspacePage
                  activeThreadId={activeThreadId}
                  activeThreadTitle={activeThread?.title}
                  onOpenChatSession={({ sessionId, projectId }) => {
                    setSubView('chat');
                    onLaunchChat({ sessionId, projectId });
                  }}
                />
              )}
              {subView === 'usage' && (
                <TokenUsagePage
                  onOpenThread={({ threadId, employeeId }) => {
                    setSubView('chat');
                    onLaunchChat({ sessionId: threadId, employeeId });
                  }}
                />
              )}
              {subView === 'schedules' && (
                <div className="mx-auto max-w-7xl space-y-4 p-6">
                  <div className="flex flex-wrap items-center gap-2 border-b border-[var(--border-subtle)] pb-3">
                    <button
                      type="button"
                      onClick={() => setScheduleMode('tasks')}
                      className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
                        scheduleMode === 'tasks'
                          ? 'bg-[var(--brand)] text-white'
                          : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
                      }`}
                    >
                      <Clock className="h-3.5 w-3.5" />
                      定时任务调度
                    </button>
                    <button
                      type="button"
                      onClick={() => setScheduleMode('signals')}
                      className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
                        scheduleMode === 'signals'
                          ? 'bg-[var(--brand)] text-white'
                          : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
                      }`}
                    >
                      <Sparkles className="h-3.5 w-3.5" />
                      主动信号与简报
                    </button>
                  </div>
                  {scheduleMode === 'tasks' ? (
                    <ScheduledTasksPanel
                      defaultThreadId={activeThreadId}
                      onOpenThread={(threadId) => {
                        setSubView('chat');
                        onLaunchChat({ sessionId: threadId });
                      }}
                    />
                  ) : (
                    <ProactiveSignalsPage
                      onOpenThread={(threadId) => {
                        setSubView('chat');
                        onLaunchChat({ sessionId: threadId });
                      }}
                      onWakeDigestSession={({ sessionId, employeeId, title, summaryMarkdown }) => {
                        setSubView('chat');
                        onLaunchChat({
                          sessionId,
                          employeeId,
                          initialBriefing: `### ${title}\n\n${summaryMarkdown}`,
                          prompt:
                            '请基于上面这条主动感知简报，继续深入排查并给出具体的处理建议。',
                        });
                      }}
                    />
                  )}
                </div>
              )}
              {subView === 'memory' && (
                <CapabilitiesMemoryPage mode="memory" defaultProjectId={activeThread?.projectId} />
              )}
              {subView === 'capabilities' && (
                <CapabilitiesMemoryPage
                  mode="capabilities"
                  defaultProjectId={activeThread?.projectId}
                />
              )}
            </Suspense>
          )}
        </main>
      </div>

      {/* 右栏：可折叠/可切换宽度的 Artifact 预览与编辑工作台 */}
      {artifactOpen && (
        <Suspense fallback={null}>
          <ArtifactInspectorPane
            threadId={canQueryProtected ? activeThreadId : ''}
            artifacts={threadArtifacts}
            projects={projects}
            currentProjectId={activeThread?.projectId}
            isFetching={fetchingArtifacts}
            widthMode={artifactWidthMode}
            onToggleWidthMode={() =>
              setArtifactWidthMode((m) => (m === 'normal' ? 'wide' : 'normal'))
            }
            onRefresh={() => void refetchArtifacts()}
            onClose={() => setArtifactOpen(false)}
          />
        </Suspense>
      )}

      {/* 全局搜索与命令面板 (⌘K / Ctrl+K) */}
      <ResearchCommandPalette
        open={paletteOpen}
        onClose={() => setPaletteOpen(false)}
        threads={threads}
        projects={projects}
        activeThreadId={activeThreadId}
        currentMode={currentMode}
        dark={dark}
        onSelectThread={handleSelectThreadFromPalette}
        onNewChat={handleNewResearchChat}
        onSelectMode={handlePaletteSelectMode}
        onOpenSubView={setSubView}
        onOpenSettings={onOpenSettings}
        onToggleDark={onToggleDark}
        onSwitchToConsole={onSwitchToConsole}
      />

      {/* 删除会话确认弹窗（带完整会话标题） */}
      {deleteTargetThread && (
        <div
          className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 px-4 backdrop-blur-xs"
          onClick={() => setDeleteTargetThread(null)}
          role="dialog"
          aria-modal="true"
          aria-label="确认删除会话"
        >
          <div
            className="w-full max-w-md rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-surface)] p-5 shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="flex items-start gap-3">
              <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl bg-rose-500/12 text-rose-600 dark:text-rose-400">
                <AlertTriangle className="h-5 w-5" />
              </div>
              <div className="min-w-0 flex-1">
                <h2 className="text-sm font-semibold text-[var(--text-primary)]">
                  确认删除研究会话？
                </h2>
                <p className="mt-1.5 text-xs leading-relaxed text-[var(--text-secondary)]">
                  即将永久删除会话{' '}
                  <span className="font-semibold text-[var(--text-primary)]">
                    「{deleteTargetThread.title}」
                  </span>
                  （共 {deleteTargetThread.messages.length} 条本地消息），删除后将无法恢复。
                </p>
              </div>
            </div>
            <div className="mt-5 flex justify-end gap-2">
              <button
                type="button"
                onClick={() => setDeleteTargetThread(null)}
                className="rounded-xl border border-[var(--border-subtle)] px-3.5 py-1.5 text-xs font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
              >
                取消
              </button>
              <button
                type="button"
                onClick={handleConfirmDeleteThread}
                className="inline-flex items-center gap-1.5 rounded-xl bg-rose-600 px-3.5 py-1.5 text-xs font-medium text-white shadow-xs hover:bg-rose-700"
              >
                <Trash2 className="h-3.5 w-3.5" />
                <span>确认删除</span>
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
