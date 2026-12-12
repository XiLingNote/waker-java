import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Archive,
  ArrowLeftRight,
  BarChart3,
  Brain,
  Clock,
  Command,
  Cpu,
  FolderKanban,
  Lightbulb,
  MessageSquare,
  Moon,
  Pin,
  Plus,
  Rocket,
  Search,
  Settings,
  Sparkles,
  Sun,
  Target,
  Terminal,
  X,
  Zap,
} from 'lucide-react';
import type {
  AgentSessionMode,
  LocalThreadItem,
  ProjectRecord,
  ResearchSubViewKey,
} from '../types/waker';
import { sortThreadsForDisplay } from '../utils/threadSync';
import type { SettingsTabKey } from './SettingsModal';

export interface ResearchCommandPaletteProps {
  open: boolean;
  onClose: () => void;
  threads: readonly LocalThreadItem[];
  projects: readonly ProjectRecord[];
  activeThreadId: string;
  currentMode: AgentSessionMode;
  dark: boolean;
  onSelectThread: (threadId: string) => void;
  onNewChat: () => void;
  onSelectMode: (mode: AgentSessionMode) => void;
  onOpenSubView: (view: ResearchSubViewKey) => void;
  onOpenSettings: (tab?: SettingsTabKey) => void;
  onToggleDark: () => void;
  onSwitchToConsole: () => void;
}

interface PaletteCommandItem {
  id: string;
  title: string;
  description: string;
  keywords: string;
  badge?: string;
  icon: React.ComponentType<{ className?: string }>;
  run: () => void;
}

export function ResearchCommandPalette({
  open,
  onClose,
  threads,
  projects,
  activeThreadId,
  currentMode,
  dark,
  onSelectThread,
  onNewChat,
  onSelectMode,
  onOpenSubView,
  onOpenSettings,
  onToggleDark,
  onSwitchToConsole,
}: ResearchCommandPaletteProps) {
  const [query, setQuery] = useState('');
  const [includeArchived, setIncludeArchived] = useState(false);
  const [selectedIndex, setSelectedIndex] = useState(0);
  const inputRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    if (!open) return;
    setQuery('');
    setSelectedIndex(0);
    window.setTimeout(() => inputRef.current?.focus(), 0);
  }, [open]);

  const projectNameMap = useMemo(() => {
    const map = new Map<string, string>();
    for (const p of projects) {
      map.set(p.id, p.name);
    }
    return map;
  }, [projects]);

  const isCommandMode = query.trimStart().startsWith('>');
  const normalizedTerm = isCommandMode
    ? query.trimStart().slice(1).trim().toLowerCase()
    : query.trim().toLowerCase();

  const commands = useMemo<PaletteCommandItem[]>(
    () => [
      {
        id: 'new-chat',
        title: '新建研究对话',
        description: '开启一个新的研究线程并清空当前上下文',
        keywords: 'new chat create 新建 对话',
        icon: Plus,
        run: () => {
          onNewChat();
          onClose();
        },
      },
      {
        id: 'mode-flash',
        title: '切换为闪速模式 (Flash)',
        description: '直接高效响应核心问题，跳过冗长推理步骤',
        keywords: 'mode flash fast 闪速 切换模式',
        badge: currentMode === 'flash' ? '当前' : undefined,
        icon: Zap,
        run: () => {
          onSelectMode('flash');
          onClose();
        },
      },
      {
        id: 'mode-thinking',
        title: '切换为思考模式 (Thinking)',
        description: '先系统推理问题结构与边界条件，再给出解答',
        keywords: 'mode thinking 思考 推理 切换模式',
        badge: currentMode === 'thinking' ? '当前' : undefined,
        icon: Lightbulb,
        run: () => {
          onSelectMode('thinking');
          onClose();
        },
      },
      {
        id: 'mode-pro',
        title: '切换为专业模式 (Pro)',
        description: '先规划分步研究路径并结合工具验证关键结论',
        keywords: 'mode pro plan 专业 规划 切换模式',
        badge: currentMode === 'pro' ? '当前' : undefined,
        icon: Sparkles,
        run: () => {
          onSelectMode('pro');
          onClose();
        },
      },
      {
        id: 'mode-ultra',
        title: '切换为 Ultra 模式 (深度协同)',
        description: '面向复杂多步骤研究任务的多维交叉验证与深度分解',
        keywords: 'mode ultra deep 深度协同 切换模式',
        badge: currentMode === 'ultra' ? '当前' : undefined,
        icon: Rocket,
        run: () => {
          onSelectMode('ultra');
          onClose();
        },
      },
      {
        id: 'token-usage',
        title: '打开 Token 用量仪表盘 (/workspace/usage)',
        description: '查看 7/30 天 Token 消耗趋势、模型分布与最近运行历史',
        keywords: 'token usage quota stats model 用量 监控 统计 仪表盘',
        icon: BarChart3,
        run: () => {
          onOpenSubView('usage');
          onClose();
        },
      },
      {
        id: 'open-schedules',
        title: '打开定时任务与主动信号',
        description: '管理周期巡检、单次任务与主动感知简报',
        keywords: 'schedule cron task signal 定时 任务 信号',
        icon: Clock,
        run: () => {
          onOpenSubView('schedules');
          onClose();
        },
      },
      {
        id: 'open-projects',
        title: '打开项目与回收站',
        description: '管理项目指令、资料文档库与文档回收站',
        keywords: 'project workspace trash docs 项目 回收站 文档',
        icon: FolderKanban,
        run: () => {
          onOpenSubView('projects');
          onClose();
        },
      },
      {
        id: 'open-memory',
        title: '打开长期记忆',
        description: '查看、编辑和沉淀全局与项目级长期记忆事实',
        keywords: 'memory fact 记忆 长期记忆',
        icon: Brain,
        run: () => {
          onOpenSubView('memory');
          onClose();
        },
      },
      {
        id: 'open-capabilities',
        title: '打开技能与 MCP 扩展',
        description: '浏览可用 Skill 与 MCP 工具服务健康状态',
        keywords: 'skills mcp tools capabilities 技能 工具',
        icon: Cpu,
        run: () => {
          onOpenSubView('capabilities');
          onClose();
        },
      },
      {
        id: 'open-settings',
        title: '打开系统设置与偏好',
        description: '配置工作台模式、IM 渠道绑定与账号 PAT',
        keywords: 'settings preferences config 设置 偏好 渠道',
        icon: Settings,
        run: () => {
          onOpenSettings('models');
          onClose();
        },
      },
      {
        id: 'toggle-theme',
        title: dark ? '切换为浅色主题' : '切换为深色主题',
        description: '切换界面外观配色并同步偏好',
        keywords: 'theme dark light 主题 深色 浅色',
        icon: dark ? Sun : Moon,
        run: () => {
          onToggleDark();
          onClose();
        },
      },
      {
        id: 'switch-console',
        title: '返回数字员工控制台',
        description: '切换至数字员工治理、审批与多员工协同控制台',
        keywords: 'console switch 控制台 数字员工',
        icon: ArrowLeftRight,
        run: () => {
          onSwitchToConsole();
          onClose();
        },
      },
    ],
    [
      currentMode,
      dark,
      onClose,
      onNewChat,
      onOpenSettings,
      onOpenSubView,
      onSelectMode,
      onSwitchToConsole,
      onToggleDark,
    ],
  );

  const filteredCommands = useMemo(() => {
    if (!normalizedTerm) return commands;
    return commands.filter(
      (cmd) =>
        cmd.title.toLowerCase().includes(normalizedTerm) ||
        cmd.description.toLowerCase().includes(normalizedTerm) ||
        cmd.keywords.toLowerCase().includes(normalizedTerm),
    );
  }, [commands, normalizedTerm]);

  const filteredThreads = useMemo(() => {
    const ordered = sortThreadsForDisplay(threads);
    return ordered.filter((t) => {
      if (!includeArchived && t.archived) {
        return false;
      }
      if (!normalizedTerm) return true;
      const projectName = t.projectId ? (projectNameMap.get(t.projectId) ?? '') : '';
      if (
        t.title.toLowerCase().includes(normalizedTerm) ||
        t.threadId.toLowerCase().includes(normalizedTerm) ||
        (t.lastMessagePreview && t.lastMessagePreview.toLowerCase().includes(normalizedTerm)) ||
        (t.goal?.objective && t.goal.objective.toLowerCase().includes(normalizedTerm)) ||
        projectName.toLowerCase().includes(normalizedTerm)
      ) {
        return true;
      }
      return t.messages.some((m) => m.content.toLowerCase().includes(normalizedTerm));
    });
  }, [includeArchived, normalizedTerm, projectNameMap, threads]);

  const itemCount = isCommandMode ? filteredCommands.length : filteredThreads.length;

  useEffect(() => {
    setSelectedIndex(0);
  }, [isCommandMode, normalizedTerm, includeArchived]);

  if (!open) return null;

  const handleKeyDown = (e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.key === 'Escape') {
      e.preventDefault();
      onClose();
      return;
    }
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      if (itemCount > 0) {
        setSelectedIndex((prev) => (prev + 1) % itemCount);
      }
      return;
    }
    if (e.key === 'ArrowUp') {
      e.preventDefault();
      if (itemCount > 0) {
        setSelectedIndex((prev) => (prev - 1 + itemCount) % itemCount);
      }
      return;
    }
    if (e.key === 'Enter') {
      e.preventDefault();
      if (isCommandMode) {
        filteredCommands[selectedIndex]?.run();
      } else {
        const chosen = filteredThreads[selectedIndex];
        if (chosen) {
          onSelectThread(chosen.threadId);
          onClose();
        }
      }
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-start justify-center bg-black/45 px-4 pt-20 backdrop-blur-xs"
      onClick={onClose}
      role="dialog"
      aria-modal="true"
      aria-label="全局搜索与命令面板"
    >
      <div
        className="w-full max-w-xl overflow-hidden rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        {/* 顶部搜索输入栏 */}
        <div className="flex items-center gap-2 border-b border-[var(--border-subtle)] px-4 py-3">
          {isCommandMode ? (
            <Terminal className="h-4 w-4 shrink-0 text-[var(--brand)]" />
          ) : (
            <Search className="h-4 w-4 shrink-0 text-[var(--text-muted)]" />
          )}
          <input
            ref={inputRef}
            type="text"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder={
              isCommandMode
                ? '输入快捷命令关键词（如 新建、模式、用量、设置、定时）...'
                : '搜索历史会话标题/摘要，或输入 > 切换快捷命令...'
            }
            className="min-w-0 flex-1 bg-transparent text-sm outline-none"
          />
          {query && (
            <button
              type="button"
              onClick={() => setQuery('')}
              className="rounded p-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
              aria-label="清空输入"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          )}
          <button
            type="button"
            onClick={onClose}
            className="rounded-md border border-[var(--border-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
          >
            ESC
          </button>
        </div>

        {/* 模式切换与过滤条 */}
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-canvas)]/70 px-4 py-2 text-[11px]">
          <div className="flex items-center gap-1.5">
            <button
              type="button"
              onClick={() => {
                if (isCommandMode) {
                  setQuery(query.trimStart().slice(1).trimStart());
                }
                inputRef.current?.focus();
              }}
              className={`inline-flex items-center gap-1 rounded-md px-2 py-0.5 font-medium transition ${
                !isCommandMode
                  ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                  : 'text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]'
              }`}
            >
              <MessageSquare className="h-3 w-3" />
              <span>历史会话 ({filteredThreads.length})</span>
            </button>
            <button
              type="button"
              onClick={() => {
                if (!isCommandMode) {
                  setQuery(`> ${query}`);
                }
                inputRef.current?.focus();
              }}
              className={`inline-flex items-center gap-1 rounded-md px-2 py-0.5 font-medium transition ${
                isCommandMode
                  ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                  : 'text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]'
              }`}
            >
              <Command className="h-3 w-3" />
              <span>快捷命令 (&gt;)</span>
            </button>
          </div>

          {!isCommandMode && (
            <label className="inline-flex cursor-pointer select-none items-center gap-1.5 text-[var(--text-secondary)]">
              <input
                type="checkbox"
                checked={includeArchived}
                onChange={(e) => setIncludeArchived(e.target.checked)}
                className="h-3.5 w-3.5 rounded accent-[var(--brand)]"
              />
              <span>包含已归档</span>
            </label>
          )}
        </div>

        {/* 结果列表 */}
        <div className="max-h-96 overflow-y-auto p-2">
          {isCommandMode ? (
            filteredCommands.length === 0 ? (
              <div className="py-10 text-center text-xs text-[var(--text-muted)]">
                未找到匹配的快捷命令
              </div>
            ) : (
              <div className="space-y-0.5">
                {filteredCommands.map((cmd, idx) => {
                  const Icon = cmd.icon;
                  const active = idx === selectedIndex;
                  return (
                    <button
                      key={cmd.id}
                      type="button"
                      onMouseEnter={() => setSelectedIndex(idx)}
                      onClick={cmd.run}
                      className={`flex w-full items-center justify-between gap-3 rounded-xl px-3 py-2 text-left transition ${
                        active
                          ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'hover:bg-[var(--bg-subtle)]'
                      }`}
                    >
                      <div className="flex min-w-0 items-center gap-2.5">
                        <Icon className="h-4 w-4 shrink-0" />
                        <div className="min-w-0">
                          <div className="truncate text-xs font-semibold">{cmd.title}</div>
                          <div className="truncate text-[11px] text-[var(--text-muted)]">
                            {cmd.description}
                          </div>
                        </div>
                      </div>
                      {cmd.badge && (
                        <span className="shrink-0 rounded-full bg-[var(--brand)]/15 px-2 py-0.5 text-[10px] font-semibold text-[var(--brand)]">
                          {cmd.badge}
                        </span>
                      )}
                    </button>
                  );
                })}
              </div>
            )
          ) : filteredThreads.length === 0 ? (
            <div className="py-10 text-center text-xs text-[var(--text-muted)]">
              {includeArchived
                ? '未找到匹配的历史会话'
                : '未找到匹配的近期会话，可勾选「包含已归档」继续搜索'}
            </div>
          ) : (
            <div className="space-y-0.5">
              {filteredThreads.map((t, idx) => {
                const active = idx === selectedIndex;
                const isCurrent = t.threadId === activeThreadId;
                const projectName = t.projectId ? projectNameMap.get(t.projectId) : undefined;
                return (
                  <button
                    key={t.threadId}
                    type="button"
                    onMouseEnter={() => setSelectedIndex(idx)}
                    onClick={() => {
                      onSelectThread(t.threadId);
                      onClose();
                    }}
                    className={`flex w-full items-start justify-between gap-3 rounded-xl px-3 py-2 text-left transition ${
                      active
                        ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                        : 'hover:bg-[var(--bg-subtle)]'
                    }`}
                  >
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center gap-1.5">
                        {t.pinned && (
                          <Pin className="h-3 w-3 shrink-0 fill-current text-amber-500" />
                        )}
                        <span className="truncate text-xs font-semibold">{t.title}</span>
                        {t.archived && (
                          <span className="inline-flex shrink-0 items-center gap-0.5 rounded bg-amber-500/15 px-1.5 py-0.5 text-[9px] font-medium text-amber-700 dark:text-amber-300">
                            <Archive className="h-2.5 w-2.5" />
                            已归档
                          </span>
                        )}
                        {t.goal?.active && (
                          <span
                            className="inline-flex shrink-0 items-center gap-0.5 rounded bg-emerald-500/12 px-1.5 py-0.5 text-[9px] font-medium text-emerald-700 dark:text-emerald-300"
                            title={`活动目标：${t.goal.objective}`}
                          >
                            <Target className="h-2.5 w-2.5" />
                            目标
                          </span>
                        )}
                        {isCurrent && (
                          <span className="shrink-0 rounded bg-[var(--brand)]/15 px-1.5 py-0.5 text-[9px] font-semibold text-[var(--brand)]">
                            当前
                          </span>
                        )}
                      </div>
                      <div className="mt-0.5 truncate text-[11px] text-[var(--text-muted)]">
                        {t.lastMessagePreview ||
                          (t.messages.length > 0
                            ? `${t.messages.length} 条消息 · ${t.employeeId}`
                            : `空会话 · ${t.employeeId}`)}
                      </div>
                    </div>
                    <div className="flex shrink-0 flex-col items-end gap-0.5 text-[10px] text-[var(--text-muted)]">
                      {projectName && (
                        <span className="max-w-28 truncate rounded bg-[var(--bg-canvas)] px-1.5 py-0.5">
                          {projectName}
                        </span>
                      )}
                      <span className="font-mono-num">{t.messages.length} 条</span>
                    </div>
                  </button>
                );
              })}
            </div>
          )}
        </div>

        {/* 底部快捷键提示 */}
        <div className="flex items-center justify-between border-t border-[var(--border-subtle)] bg-[var(--bg-canvas)]/60 px-4 py-2 text-[10px] text-[var(--text-muted)]">
          <span>输入 &gt; 切换快捷命令 · ↑↓ 导航 · Enter 确认</span>
          <span className="font-mono-num">⌘K / Ctrl+K</span>
        </div>
      </div>
    </div>
  );
}
