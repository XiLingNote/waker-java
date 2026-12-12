import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  ArrowLeftRight,
  Brain,
  Check,
  Clock,
  Cpu,
  FolderKanban,
  Layers,
  LogOut,
  MessageSquare,
  Moon,
  PanelRightClose,
  PanelRightOpen,
  Pencil,
  Plus,
  Search,
  Settings,
  Sparkles,
  Sun,
  Trash2,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { CapabilitiesMemoryPage } from '../pages/CapabilitiesMemoryPage';
import type { ChatLaunchDraft } from '../pages/ChatWorkspacePage';
import { ProactiveSignalsPage } from '../pages/ProactiveSignalsPage';
import { ResearchChatView } from '../pages/ResearchChatView';
import { WorkspacePage } from '../pages/WorkspacePage';
import { ArtifactInspectorPane } from './ArtifactInspectorPane';
import { ScheduledTasksPanel } from './ScheduledTasksPanel';
import {
  deleteThreadOnServer,
  loadLocalThreads,
  mergeRemoteThreads,
  saveLocalThreads,
  syncThreadToServer,
} from '../utils/threadSync';
import type {
  ChatTimelineMessage,
  HealthInfo,
  LocalThreadItem,
  ResearchSubViewKey,
} from '../types/waker';
import type { SettingsTabKey } from './SettingsModal';

interface ResearchWorkbenchShellProps {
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
  { key: 'schedules', label: '定时任务', desc: '周期巡检与信号触发', icon: Clock },
  { key: 'memory', label: '长期记忆', desc: '事实沉淀与上下文记忆', icon: Brain },
  { key: 'capabilities', label: '技能与 MCP', desc: '工具扩展与插件能力', icon: Cpu },
];

function createThreadId(): string {
  return `thr-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
}

export function ResearchWorkbenchShell({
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
  const [subView, setSubView] = useState<ResearchSubViewKey>('chat');
  const [scheduleMode, setScheduleMode] = useState<'tasks' | 'signals'>('tasks');
  const [artifactOpen, setArtifactOpen] = useState(true);
  const [artifactWidthMode, setArtifactWidthMode] = useState<'normal' | 'wide'>('normal');

  // 研究线程状态（与控制台共享本地线程存储，并与后端 /api/threads 跨端同步）
  const [threads, setThreads] = useState<LocalThreadItem[]>(loadLocalThreads);
  const threadsRef = useRef<LocalThreadItem[]>(threads);
  threadsRef.current = threads;

  const [activeThreadId, setActiveThreadId] = useState<string>(() => {
    const existing = loadLocalThreads();
    return existing[0]?.threadId || createThreadId();
  });
  const [pendingPrompt, setPendingPrompt] = useState<string | undefined>(undefined);

  // 左栏搜索、筛选、分组与内联重命名状态
  const [searchQuery, setSearchQuery] = useState('');
  const [projectFilter, setProjectFilter] = useState<string>('all');
  const [groupByProject, setGroupByProject] = useState(true);
  const [renamingThreadId, setRenamingThreadId] = useState<string | null>(null);
  const [renameDraft, setRenameDraft] = useState('');

  const { data: projects = [] } = useQuery({
    queryKey: ['projects', 'active'],
    queryFn: () => wakerApi.listProjects('active'),
  });

  const {
    data: threadArtifacts = [],
    refetch: refetchArtifacts,
    isFetching: fetchingArtifacts,
  } = useQuery({
    queryKey: ['thread-artifacts', activeThreadId],
    queryFn: () => wakerApi.listThreadArtifacts(activeThreadId),
    enabled: Boolean(activeThreadId),
  });

  useEffect(() => {
    saveLocalThreads(threads, 60);
  }, [threads]);

  // 登录后自动拉取后端线程列表并与本地缓存合并去重（失败时优雅降级）
  useEffect(() => {
    if (authEnabled && !isAuthenticated) return;
    let cancelled = false;
    void wakerApi
      .listThreads({ limit: 100 })
      .then((remote) => {
        if (cancelled || remote.length === 0) return;
        setThreads((prev) => mergeRemoteThreads(prev, remote));
      })
      .catch(() => {
        // 离线或后端不可达时保留本地线程列表
      });
    return () => {
      cancelled = true;
    };
  }, [authEnabled, isAuthenticated]);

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
      if (chatDraft.projectId && existing.projectId !== chatDraft.projectId) {
        const nextItem: LocalThreadItem = {
          ...existing,
          projectId: chatDraft.projectId,
          updatedAt: new Date().toISOString(),
        };
        setThreads((prev) => prev.map((t) => (t.threadId === tid ? nextItem : t)));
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
      updatedAt: new Date().toISOString(),
      messages: initialMsgs,
    };
    setThreads((prev) => (prev.some((t) => t.threadId === tid) ? prev : [created, ...prev]));
    void syncThreadToServer(created, { includeProjectId: true });
  }, [chatDraft]);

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

  const filteredThreads = useMemo(() => {
    const kw = searchQuery.trim().toLowerCase();
    return threads.filter((t) => {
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
  }, [threads, searchQuery, projectFilter]);

  const groupedThreads = useMemo(() => {
    if (!groupByProject) {
      return [{ groupKey: '__all__', label: '全部会话', items: filteredThreads }];
    }
    const groups = new Map<string, { groupKey: string; label: string; items: LocalThreadItem[] }>();
    for (const t of filteredThreads) {
      const pid = t.projectId || '__unbound__';
      const label = t.projectId ? projectNameMap.get(t.projectId) || `项目 ${t.projectId.slice(0, 8)}` : '未绑定项目';
      const existing = groups.get(pid);
      if (existing) {
        existing.items.push(t);
      } else {
        groups.set(pid, { groupKey: pid, label, items: [t] });
      }
    }
    return Array.from(groups.values()).sort((a, b) => {
      if (a.groupKey === '__unbound__') return 1;
      if (b.groupKey === '__unbound__') return -1;
      return a.label.localeCompare(b.label, 'zh-CN');
    });
  }, [filteredThreads, groupByProject, projectNameMap]);

  const handleNewResearchChat = () => {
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
      updatedAt: new Date().toISOString(),
      messages: [],
    };
    setThreads((prev) => [item, ...prev]);
    setActiveThreadId(tid);
    setSubView('chat');
    void syncThreadToServer(item, { includeProjectId: true });
  };

  const handleUpdateThread = useCallback(
    (threadId: string, updater: (prev: LocalThreadItem | undefined) => LocalThreadItem) => {
      const current = threadsRef.current.find((t) => t.threadId === threadId);
      const nextItem = updater(current);
      setThreads((prev) => {
        const idx = prev.findIndex((t) => t.threadId === threadId);
        if (idx === -1) {
          return [nextItem, ...prev];
        }
        const next = [...prev];
        next[idx] = updater(next[idx]);
        return next;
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
        return [nextItem, ...prev];
      }
      return prev.map((t) =>
        t.threadId === threadId
          ? { ...t, projectId: projectId || undefined, updatedAt: now }
          : t,
      );
    });
    void syncThreadToServer(nextItem, { includeProjectId: true });
  }, []);

  const handleStartRename = (thread: LocalThreadItem) => {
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
        prev.map((t) =>
          t.threadId === renamingThreadId ? { ...t, title: clipped, updatedAt: now } : t,
        ),
      );
      if (target) {
        void syncThreadToServer({ ...target, title: clipped, updatedAt: now }, { includeProjectId: true });
      }
    }
    setRenamingThreadId(null);
    setRenameDraft('');
  };

  const handleDeleteThread = (threadId: string) => {
    setThreads((prev) => {
      const next = prev.filter((t) => t.threadId !== threadId);
      if (activeThreadId === threadId) {
        setActiveThreadId(next[0]?.threadId || createThreadId());
      }
      return next;
    });
    if (renamingThreadId === threadId) {
      setRenamingThreadId(null);
    }
    void deleteThreadOnServer(threadId);
  };

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-[var(--bg-canvas)] text-[var(--text-primary)]">
      {/* 左栏：导航与研究会话列表 */}
      <aside className="flex w-68 shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--bg-surface)]">
        <div className="space-y-2.5 border-b border-[var(--border-subtle)] p-3">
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
          <div className="mb-2 flex items-center justify-between px-1">
            <span className="text-[11px] font-semibold text-[var(--text-secondary)]">
              研究线程 ({filteredThreads.length}/{threads.length})
            </span>
            <button
              type="button"
              onClick={() => setGroupByProject((v) => !v)}
              className={`inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[10px] transition ${
                groupByProject
                  ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                  : 'text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]'
              }`}
              title="按关联项目分组展示"
            >
              <Layers className="h-3 w-3" />
              <span>分组</span>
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
                placeholder="搜索线程标题或内容..."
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
                <MessageSquare className="mb-1.5 h-4 w-4 text-[var(--text-muted)]/70" />
                <div className="text-[11px] font-medium text-[var(--text-secondary)]">
                  {threads.length === 0 ? '暂无研究线程' : '无匹配结果'}
                </div>
                <p className="mt-1 text-[10px] leading-relaxed text-[var(--text-muted)]">
                  {threads.length === 0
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
                    return (
                      <div
                        key={thread.threadId}
                        className={`group rounded-xl border px-2 py-1.5 text-xs transition ${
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
                              <div className="truncate font-medium leading-snug">
                                {thread.title}
                              </div>
                              <div className="font-mono-num mt-0.5 truncate text-[10px] text-[var(--text-muted)]">
                                {thread.messages.length > 0
                                  ? `${thread.messages.length} 条 · ${thread.employeeId}`
                                  : thread.lastMessagePreview
                                    ? thread.lastMessagePreview
                                    : `${thread.messages.length} 条 · ${thread.employeeId}`}
                              </div>
                            </button>
                            <div className="flex shrink-0 items-center gap-0.5 opacity-0 transition group-hover:opacity-100">
                              <button
                                type="button"
                                onClick={() => handleStartRename(thread)}
                                className="rounded p-1 text-[var(--text-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--text-primary)]"
                                title="重命名线程"
                              >
                                <Pencil className="h-3 w-3" />
                              </button>
                              <button
                                type="button"
                                onClick={() => handleDeleteThread(thread.threadId)}
                                className="rounded p-1 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-600"
                                title="删除线程"
                              >
                                <Trash2 className="h-3 w-3" />
                              </button>
                            </div>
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
            <h1 className="truncate text-sm font-semibold">
              {subView === 'chat' && activeThread?.title ? activeThread.title : activeNav.label}
            </h1>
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
              projects={projects}
              initialPrompt={pendingPrompt}
              onConsumeInitialPrompt={() => setPendingPrompt(undefined)}
              onUpdateThread={handleUpdateThread}
              onSelectProjectForThread={handleSelectProjectForThread}
              onOpenArtifactPanel={() => setArtifactOpen(true)}
              onArtifactsUpdated={() => void refetchArtifacts()}
              artifactCount={threadArtifacts.length}
            />
          )}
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
                      prompt: '请基于上面这条主动感知简报，继续深入排查并给出具体的处理建议。',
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
        </main>
      </div>

      {/* 右栏：可折叠/可切换宽度的 Artifact 预览与编辑工作台 */}
      {artifactOpen && (
        <ArtifactInspectorPane
          threadId={activeThreadId}
          artifacts={threadArtifacts}
          isFetching={fetchingArtifacts}
          projects={projects}
          currentProjectId={activeThread?.projectId}
          widthMode={artifactWidthMode}
          onToggleWidthMode={() =>
            setArtifactWidthMode((m) => (m === 'normal' ? 'wide' : 'normal'))
          }
          onClose={() => setArtifactOpen(false)}
          onRefresh={() => void refetchArtifacts()}
        />
      )}
    </div>
  );
}
