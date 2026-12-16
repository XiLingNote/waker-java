import { useEffect, useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  ArrowUpRight,
  BookOpen,
  Brain,
  Check,
  Copy,
  Download,
  FileCode2,
  FileText,
  FolderKanban,
  Pencil,
  Plug,
  Power,
  RefreshCw,
  Search,
  Sparkles,
  Stethoscope,
  Trash2,
  Upload,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { StatusBadge, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';
import type {
  CustomSkillDiagnostic,
  McpHealthReport,
  MemoryItem,
  SkillDocument,
} from '../types/waker';

export interface CapabilitiesMemoryPageProps {
  mode?: 'all' | 'memory' | 'capabilities';
  defaultProjectId?: string;
}

export function clampConfidence(value: number, fallback = 0.85): number {
  if (!Number.isFinite(value)) return fallback;
  return Math.min(1, Math.max(0, Math.round(value * 100) / 100));
}

export function filterMemoryItems(items: MemoryItem[], keyword: string): MemoryItem[] {
  const q = keyword.trim().toLowerCase();
  if (!q) return items;
  return items.filter((item) => {
    const haystack = [item.fact_text, item.id, item.agent_name ?? '', item.project_id ?? '']
      .join(' ')
      .toLowerCase();
    return haystack.includes(q);
  });
}

export function formatDiagnosticSummary(item: CustomSkillDiagnostic): {
  title: string;
  level: string;
  detail: string;
  path?: string;
} {
  const title =
    item.name || item.skill || item.code || (item.path ? String(item.path) : '自定义 Skill 诊断');
  const level = String(item.severity || item.level || 'warning').toLowerCase();
  const detail = item.message || item.detail || JSON.stringify(item);
  return {
    title: String(title),
    level,
    detail: String(detail),
    path: item.path ? String(item.path) : undefined,
  };
}

export function CapabilitiesMemoryPage({
  mode = 'all',
  defaultProjectId,
}: CapabilitiesMemoryPageProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [tab, setTab] = useState<'skills' | 'mcp' | 'memory'>(() =>
    mode === 'memory' ? 'memory' : 'skills',
  );

  useEffect(() => {
    if (mode === 'memory') {
      setTab('memory');
    } else if (mode === 'capabilities' && tab === 'memory') {
      setTab('skills');
    }
  }, [mode, tab]);

  // Skills 状态
  const [skillQuery, setSkillQuery] = useState('');
  const [overwriteOnInstall, setOverwriteOnInstall] = useState(true);
  const [selectedSkillDoc, setSelectedSkillDoc] = useState<SkillDocument | null>(null);
  const [loadingSkillName, setLoadingSkillName] = useState<string | null>(null);
  const [diagDrawerOpen, setDiagDrawerOpen] = useState(false);

  // MCP 状态
  const [mcpHealthMap, setMcpHealthMap] = useState<Record<string, McpHealthReport>>({});
  const [checkingMcpName, setCheckingMcpName] = useState<string | null>(null);
  const [checkingAllMcp, setCheckingAllMcp] = useState(false);

  // DeerMem 状态
  const [memoryScopeTab, setMemoryScopeTab] = useState<'global' | 'project'>('global');
  const [memorySearchQuery, setMemorySearchQuery] = useState('');
  const [memAgentName, setMemAgentName] = useState('default');
  const [memText, setMemText] = useState('');
  const [memConfidence, setMemConfidence] = useState('0.85');
  const [selectedProjectId, setSelectedProjectId] = useState(defaultProjectId || '');
  const [projectMemText, setProjectMemText] = useState('');
  const [projectMemConfidence, setProjectMemConfidence] = useState('0.85');
  const [promoteTargetAgent, setPromoteTargetAgent] = useState('default');

  // 记忆在线编辑状态
  const [editingMemoryId, setEditingMemoryId] = useState<string | null>(null);
  const [editingFactText, setEditingFactText] = useState('');
  const [editingConfidence, setEditingConfidence] = useState('0.85');
  const [savingEdit, setSavingEdit] = useState(false);

  // Markdown 全景视图抽屉状态
  const [mdDrawerOpen, setMdDrawerOpen] = useState(false);
  const [mdMaxItems, setMdMaxItems] = useState(20);
  const [mdIncludeProject, setMdIncludeProject] = useState(true);
  const [mdRawMode, setMdRawMode] = useState(false);
  const [mdCopied, setMdCopied] = useState(false);

  useEffect(() => {
    if (defaultProjectId) {
      setSelectedProjectId(defaultProjectId);
    }
  }, [defaultProjectId]);

  const { data: skills = [], isFetching: fetchingSkills } = useQuery({
    queryKey: ['skills'],
    queryFn: wakerApi.listSkills,
    enabled: mode !== 'memory',
  });

  const { data: searchResults = [] } = useQuery({
    queryKey: ['skills-search', skillQuery.trim()],
    queryFn: () => wakerApi.searchSkills(skillQuery.trim()),
    enabled: tab === 'skills' && Boolean(skillQuery.trim()),
  });

  const {
    data: skillDiagnostics = [],
    isFetching: fetchingDiagnostics,
    refetch: refetchDiagnostics,
  } = useQuery({
    queryKey: ['skills-diagnostics-custom'],
    queryFn: wakerApi.getCustomSkillDiagnostics,
    enabled: diagDrawerOpen,
  });

  const {
    data: mcpServers = [],
    isFetching: fetchingMcp,
    refetch: refetchMcpServers,
  } = useQuery({
    queryKey: ['mcp-servers'],
    queryFn: wakerApi.listMcpServers,
    enabled: tab === 'mcp',
  });

  const { data: projects = [] } = useQuery({
    queryKey: ['projects', 'active'],
    queryFn: () => wakerApi.listProjects('active'),
    enabled: tab === 'memory',
  });

  const effectiveProjectId = selectedProjectId || projects[0]?.id || '';
  const activeProject = useMemo(
    () => projects.find((p) => p.id === effectiveProjectId),
    [projects, effectiveProjectId],
  );

  const { data: globalMemories = [], isFetching: fetchingGlobalMem } = useQuery({
    queryKey: ['global-memories', memAgentName],
    queryFn: () => wakerApi.listGlobalMemories(memAgentName),
    enabled: tab === 'memory',
  });

  const { data: projectMemories = [], isFetching: fetchingProjectMem } = useQuery({
    queryKey: ['project-memories', effectiveProjectId],
    queryFn: () => wakerApi.listProjectMemories(effectiveProjectId),
    enabled: tab === 'memory' && Boolean(effectiveProjectId),
  });

  const filteredGlobalMemories = useMemo(
    () => filterMemoryItems(globalMemories, memorySearchQuery),
    [globalMemories, memorySearchQuery],
  );

  const filteredProjectMemories = useMemo(
    () => filterMemoryItems(projectMemories, memorySearchQuery),
    [projectMemories, memorySearchQuery],
  );

  const {
    data: memoryMarkdown,
    isFetching: fetchingMemoryMd,
    refetch: refetchMemoryMd,
  } = useQuery({
    queryKey: [
      'memory-markdown',
      memAgentName.trim() || 'default',
      mdIncludeProject ? effectiveProjectId : '',
      mdMaxItems,
    ],
    queryFn: () =>
      wakerApi.getMemoryMarkdown({
        agent_name: memAgentName.trim() || 'default',
        project_id: mdIncludeProject && effectiveProjectId ? effectiveProjectId : undefined,
        max_items: mdMaxItems,
      }),
    enabled: mdDrawerOpen,
  });

  const handleOpenSkillDetail = async (name: string) => {
    setLoadingSkillName(name);
    try {
      const doc = await wakerApi.describeSkill(name);
      setSelectedSkillDoc(doc);
    } catch (err) {
      notify(err instanceof Error ? err.message : '加载 Skill 详情失败', 'error');
    } finally {
      setLoadingSkillName(null);
    }
  };

  const handleInstallZip = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    try {
      const res = await wakerApi.installSkillArchive(file, overwriteOnInstall);
      notify(`技能已安全校验并安装：${res.name}`);
      void queryClient.invalidateQueries({ queryKey: ['skills'] });
      if (diagDrawerOpen) {
        void refetchDiagnostics();
      }
    } catch (err) {
      notify(err instanceof Error ? err.message : '安装 Skill ZIP 失败', 'error');
    } finally {
      e.target.value = '';
    }
  };

  const handleCheckMcpHealth = async (serverName: string) => {
    setCheckingMcpName(serverName);
    try {
      const report = await wakerApi.checkMcpHealth(serverName);
      setMcpHealthMap((prev) => ({ ...prev, [serverName]: report }));
      notify(
        `MCP ${report.server_name}: ${report.status}（发现工具 ${report.tool_count} 个）`,
        report.healthy ? 'info' : 'error',
      );
    } catch (err) {
      notify(err instanceof Error ? err.message : '健康探测失败', 'error');
    } finally {
      setCheckingMcpName(null);
    }
  };

  const handleCheckAllMcpHealth = async () => {
    if (mcpServers.length === 0) return;
    setCheckingAllMcp(true);
    try {
      const results = await Promise.allSettled(
        mcpServers.map((s) => wakerApi.checkMcpHealth(s.name)),
      );
      const nextMap: Record<string, McpHealthReport> = {};
      let okCount = 0;
      results.forEach((res, idx) => {
        const srv = mcpServers[idx];
        if (!srv) return;
        if (res.status === 'fulfilled') {
          nextMap[srv.name] = res.value;
          if (res.value.healthy) okCount += 1;
        } else {
          nextMap[srv.name] = {
            server_name: srv.name,
            status: 'ERROR',
            healthy: false,
            tool_count: 0,
            message: res.reason instanceof Error ? res.reason.message : '探测异常',
            checked_at: new Date().toISOString(),
          };
        }
      });
      setMcpHealthMap((prev) => ({ ...prev, ...nextMap }));
      notify(`已完成全部 ${mcpServers.length} 个 MCP 服务探测，健康 ${okCount} 个`);
    } finally {
      setCheckingAllMcp(false);
    }
  };

  const handleAddGlobalMemory = async () => {
    if (!memText.trim()) return;
    const confidence = clampConfidence(Number.parseFloat(memConfidence), 0.85);
    try {
      await wakerApi.createGlobalMemory({
        agent_name: memAgentName.trim() || 'default',
        fact_text: memText.trim(),
        confidence,
      });
      setMemText('');
      notify('已录入全局长期记忆');
      void queryClient.invalidateQueries({ queryKey: ['global-memories', memAgentName] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '新增全局记忆失败', 'error');
    }
  };

  const handleAddProjectMemory = async () => {
    if (!effectiveProjectId || !projectMemText.trim()) return;
    const confidence = clampConfidence(Number.parseFloat(projectMemConfidence), 0.85);
    try {
      await wakerApi.createProjectMemory(effectiveProjectId, {
        fact_text: projectMemText.trim(),
        confidence,
      });
      setProjectMemText('');
      notify('已录入项目长期记忆');
      void queryClient.invalidateQueries({ queryKey: ['project-memories', effectiveProjectId] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '新增项目记忆失败', 'error');
    }
  };

  const startEditingMemory = (item: MemoryItem) => {
    setEditingMemoryId(item.id);
    setEditingFactText(item.fact_text);
    setEditingConfidence((item.confidence ?? 0.85).toFixed(2));
  };

  const cancelEditingMemory = () => {
    setEditingMemoryId(null);
    setEditingFactText('');
    setEditingConfidence('0.85');
  };

  const handleSaveMemoryEdit = async (scope: 'global' | 'project', memoryId: string) => {
    if (!editingFactText.trim()) {
      notify('记忆事实内容不能为空', 'error');
      return;
    }
    const confidence = clampConfidence(Number.parseFloat(editingConfidence), 0.85);
    setSavingEdit(true);
    try {
      if (scope === 'global') {
        await wakerApi.updateGlobalMemory(memoryId, {
          fact_text: editingFactText.trim(),
          confidence,
        });
        void queryClient.invalidateQueries({ queryKey: ['global-memories', memAgentName] });
      } else {
        if (!effectiveProjectId) return;
        await wakerApi.updateProjectMemory(effectiveProjectId, memoryId, {
          fact_text: editingFactText.trim(),
          confidence,
        });
        void queryClient.invalidateQueries({ queryKey: ['project-memories', effectiveProjectId] });
      }
      cancelEditingMemory();
      notify('记忆条目已更新');
    } catch (err) {
      notify(err instanceof Error ? err.message : '更新记忆失败', 'error');
    } finally {
      setSavingEdit(false);
    }
  };

  const handlePromoteToGlobal = async (memoryId: string) => {
    if (!effectiveProjectId) return;
    const targetAgent = promoteTargetAgent.trim() || 'default';
    try {
      await wakerApi.promoteProjectMemory(effectiveProjectId, memoryId, targetAgent);
      notify(`已晋升为全局记忆（作用域：${targetAgent}）`);
      void queryClient.invalidateQueries({ queryKey: ['global-memories'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '晋升全局记忆失败', 'error');
    }
  };

  const handlePromoteToInstructions = async (memoryId: string) => {
    if (!effectiveProjectId) return;
    try {
      await wakerApi.promoteFactToInstructions(
        effectiveProjectId,
        memoryId,
        activeProject?.instructions,
      );
      notify('已晋升为项目系统指令');
      void queryClient.invalidateQueries({ queryKey: ['projects'] });
      void queryClient.invalidateQueries({ queryKey: ['project-memories', effectiveProjectId] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '晋升为项目指令失败', 'error');
    }
  };

  const handleCopyMarkdown = async () => {
    const text = memoryMarkdown?.markdown ?? '';
    if (!text) return;
    try {
      await navigator.clipboard.writeText(text);
      setMdCopied(true);
      notify('已复制记忆 Markdown 全景文本');
      window.setTimeout(() => setMdCopied(false), 1800);
    } catch {
      notify('复制失败，请手动选中复制', 'error');
    }
  };

  const handleDownloadMarkdown = () => {
    const text = memoryMarkdown?.markdown ?? '';
    if (!text) return;
    const blob = new Blob([text], { type: 'text/markdown;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    const scopeName = (memAgentName.trim() || 'default').replace(/[^a-zA-Z0-9_-]/g, '_');
    a.href = url;
    a.download = `deermem-${scopeName}.md`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 5000);
  };

  const displayedSkills = skillQuery.trim()
    ? searchResults.map((r) => r.metadata)
    : skills;

  const showSkillsTab = mode === 'all' || mode === 'capabilities';
  const showMcpTab = mode === 'all' || mode === 'capabilities';
  const showMemoryTab = mode === 'all';

  return (
    <div className="mx-auto max-w-7xl space-y-5 p-6">
      {(showSkillsTab || showMcpTab || showMemoryTab) && (
        <div className="flex flex-wrap items-center gap-2 border-b border-[var(--border-subtle)] pb-3">
          {showSkillsTab && (
            <button
              type="button"
              onClick={() => setTab('skills')}
              className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
                tab === 'skills'
                  ? 'bg-[var(--brand)] text-white'
                  : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
              }`}
            >
              <BookOpen className="h-3.5 w-3.5" />
              Skills 渐进技能库 ({skills.length})
            </button>
          )}
          {showMcpTab && (
            <button
              type="button"
              onClick={() => setTab('mcp')}
              className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
                tab === 'mcp'
                  ? 'bg-[var(--brand)] text-white'
                  : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
              }`}
            >
              <Plug className="h-3.5 w-3.5" />
              MCP 工具服务
            </button>
          )}
          {showMemoryTab && (
            <button
              type="button"
              onClick={() => setTab('memory')}
              className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
                tab === 'memory'
                  ? 'bg-[var(--brand)] text-white'
                  : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
              }`}
            >
              <Brain className="h-3.5 w-3.5" />
              DeerMem 长期记忆
            </button>
          )}
        </div>
      )}

      {/* ==================== Skills 治理 ==================== */}
      {tab === 'skills' && (
        <div className="space-y-4 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex flex-wrap items-center gap-2">
              <div className="relative">
                <Search className="absolute top-2.5 left-3 h-3.5 w-3.5 text-[var(--text-muted)]" />
                <input
                  type="text"
                  value={skillQuery}
                  onChange={(e) => setSkillQuery(e.target.value)}
                  placeholder="按意图搜索 Skill..."
                  className="w-64 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] py-2 pr-3 pl-8 outline-none focus:border-[var(--brand)]"
                />
              </div>
              <button
                type="button"
                onClick={() =>
                  void wakerApi
                    .reloadSkills()
                    .then((r) => {
                      notify(`已重新扫描技能目录（共 ${r.total} 个）`);
                      void queryClient.invalidateQueries({ queryKey: ['skills'] });
                    })
                    .catch((e: Error) => notify(e.message, 'error'))
                }
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-2 hover:bg-[var(--bg-subtle)]"
              >
                <RefreshCw className={`h-3.5 w-3.5 ${fetchingSkills ? 'animate-spin' : ''}`} />
                重载目录
              </button>
              <button
                type="button"
                onClick={() => setDiagDrawerOpen(true)}
                className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-2 hover:bg-[var(--bg-subtle)]"
              >
                <Stethoscope className="h-3.5 w-3.5 text-[var(--brand)]" />
                自定义 Skill 诊断报告
              </button>
            </div>

            <div className="flex flex-wrap items-center gap-3">
              <label className="inline-flex cursor-pointer items-center gap-1.5 text-[11px] text-[var(--text-secondary)]">
                <input
                  type="checkbox"
                  checked={overwriteOnInstall}
                  onChange={(e) => setOverwriteOnInstall(e.target.checked)}
                  className="h-3.5 w-3.5 rounded accent-[var(--brand)]"
                />
                覆盖同名 Skill
              </label>
              <label className="inline-flex cursor-pointer items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-2 font-medium text-white hover:bg-[var(--brand-hover)]">
                <Upload className="h-3.5 w-3.5" />
                安全安装 Skill ZIP (防 ZipSlip)
                <input
                  type="file"
                  accept=".zip"
                  className="hidden"
                  onChange={(e) => void handleInstallZip(e)}
                />
              </label>
            </div>
          </div>

          <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
            {displayedSkills.length === 0 ? (
              <div className="col-span-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
                暂无匹配的 Skill
              </div>
            ) : (
              displayedSkills.map((sk) => (
                <div
                  key={sk.name}
                  className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-2.5 transition hover:border-[var(--brand)]/40"
                >
                  <div className="flex items-start justify-between gap-2">
                    <button
                      type="button"
                      onClick={() => void handleOpenSkillDetail(sk.name)}
                      className="text-left"
                    >
                      <div className="font-mono-num text-sm font-semibold hover:text-[var(--brand)]">
                        {sk.name}
                        {loadingSkillName === sk.name && (
                          <span className="ml-2 text-[10px] font-normal text-[var(--text-muted)]">
                            加载中...
                          </span>
                        )}
                      </div>
                      <div className="mt-0.5 flex flex-wrap items-center gap-1.5 text-[10px] text-[var(--text-muted)]">
                        {sk.category && (
                          <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5">
                            {sk.category}
                          </span>
                        )}
                        {sk.version && (
                          <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5">
                            v{sk.version}
                          </span>
                        )}
                        {sk.source && (
                          <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5">
                            {sk.source}
                          </span>
                        )}
                      </div>
                    </button>
                    <div className="flex shrink-0 items-center gap-1.5">
                      <StatusBadge status={sk.enabled ? 'active' : 'disabled'} />
                      <button
                        type="button"
                        onClick={() => void handleOpenSkillDetail(sk.name)}
                        className="rounded border border-[var(--border-subtle)] px-2 py-1 text-[11px] hover:bg-[var(--bg-subtle)]"
                      >
                        详情
                      </button>
                      <button
                        type="button"
                        onClick={() =>
                          void wakerApi
                            .toggleSkill(sk.name, !sk.enabled)
                            .then(() => {
                              notify(`技能 ${sk.name} 已${sk.enabled ? '停用' : '启用'}`);
                              void queryClient.invalidateQueries({ queryKey: ['skills'] });
                            })
                            .catch((e: Error) => notify(e.message, 'error'))
                        }
                        className="rounded border border-[var(--border-subtle)] p-1 hover:bg-[var(--bg-subtle)]"
                        title={sk.enabled ? '停用' : '启用'}
                      >
                        <Power className="h-3.5 w-3.5" />
                      </button>
                      <button
                        type="button"
                        onClick={() =>
                          void wakerApi
                            .uninstallSkill(sk.name)
                            .then(() => {
                              notify(`已卸载技能 ${sk.name}`);
                              if (selectedSkillDoc?.metadata.name === sk.name) {
                                setSelectedSkillDoc(null);
                              }
                              void queryClient.invalidateQueries({ queryKey: ['skills'] });
                            })
                            .catch((e: Error) => notify(e.message, 'error'))
                        }
                        className="rounded border border-[var(--border-subtle)] p-1 text-rose-600 hover:bg-rose-500/10"
                        title="卸载 Skill"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                      </button>
                    </div>
                  </div>
                  <p className="text-[var(--text-secondary)]">{sk.description || '无描述'}</p>
                  {sk.tags && sk.tags.length > 0 && (
                    <div className="flex flex-wrap gap-1">
                      {sk.tags.map((tag) => (
                        <span
                          key={tag}
                          className="rounded-md bg-[var(--brand-soft)] px-1.5 py-0.5 text-[10px] text-[var(--brand)]"
                        >
                          #{tag}
                        </span>
                      ))}
                    </div>
                  )}
                </div>
              ))
            )}
          </div>
        </div>
      )}

      {/* ==================== MCP 工具服务 ==================== */}
      {tab === 'mcp' && (
        <div className="space-y-4 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="text-[var(--text-secondary)]">
              已注册 MCP 服务：<span className="font-mono-num font-semibold">{mcpServers.length}</span>
            </div>
            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={() => void refetchMcpServers()}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
              >
                <RefreshCw className={`h-3.5 w-3.5 ${fetchingMcp ? 'animate-spin' : ''}`} />
                刷新状态
              </button>
              <button
                type="button"
                disabled={checkingAllMcp || mcpServers.length === 0}
                onClick={() => void handleCheckAllMcpHealth()}
                className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
              >
                <Activity className={`h-3.5 w-3.5 ${checkingAllMcp ? 'animate-pulse' : ''}`} />
                {checkingAllMcp ? '探测中...' : '全部健康探测'}
              </button>
            </div>
          </div>

          {mcpServers.length === 0 ? (
            <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
              当前未配置外部 MCP Server（可在环境变量或 YAML 中配置 waker.runtime.mcp.servers）。
            </div>
          ) : (
            <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
              {mcpServers.map((s) => {
                const report = mcpHealthMap[s.name];
                const isChecking = checkingMcpName === s.name;
                return (
                  <div
                    key={s.name}
                    className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-3"
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="space-y-1">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="font-mono-num text-sm font-semibold">{s.name}</span>
                          <StatusBadge status={s.enabled ? 'active' : 'disabled'} />
                          <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px]">
                            {s.transport} · {s.scope}
                          </span>
                          {s.oauth_enabled && (
                            <span className="rounded bg-amber-500/10 px-1.5 py-0.5 text-[10px] text-amber-600">
                              OAuth
                            </span>
                          )}
                        </div>
                        {s.url && (
                          <div className="font-mono-num break-all text-[11px] text-[var(--text-muted)]">
                            {s.url}
                          </div>
                        )}
                      </div>
                      <button
                        type="button"
                        disabled={isChecking}
                        onClick={() => void handleCheckMcpHealth(s.name)}
                        className="inline-flex shrink-0 items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5 hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                      >
                        <Activity className={`h-3.5 w-3.5 ${isChecking ? 'animate-spin' : ''}`} />
                        {isChecking ? '探测中' : '健康探测'}
                      </button>
                    </div>

                    <div className="flex flex-wrap gap-2 text-[10px] text-[var(--text-muted)]">
                      <span>工具名前缀：{s.prefix_tool_names ? '已启用' : '关闭'}</span>
                      {s.allow_tools && s.allow_tools.length > 0 && (
                        <span>白名单：{s.allow_tools.join(', ')}</span>
                      )}
                      {s.deny_tools && s.deny_tools.length > 0 && (
                        <span>黑名单：{s.deny_tools.join(', ')}</span>
                      )}
                    </div>

                    {report && (
                      <div
                        className={`rounded-xl border p-3 space-y-1.5 ${
                          report.healthy
                            ? 'border-emerald-500/30 bg-emerald-500/5'
                            : 'border-rose-500/30 bg-rose-500/5'
                        }`}
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <div className="flex items-center gap-2">
                            <StatusBadge
                              status={report.healthy ? 'active' : 'failed'}
                              label={report.status}
                            />
                            <span className="font-mono-num text-[11px] font-medium">
                              工具数: {report.tool_count}
                            </span>
                            {report.reconnect_attempts !== undefined && (
                              <span className="font-mono-num text-[11px] text-[var(--text-muted)]">
                                重连次数: {report.reconnect_attempts}
                              </span>
                            )}
                          </div>
                          {report.checked_at && (
                            <span className="font-mono-num text-[10px] text-[var(--text-muted)]">
                              探测于 {formatTime(report.checked_at)}
                            </span>
                          )}
                        </div>
                        {(report.detail || report.message) && (
                          <div className="text-[11px] text-[var(--text-secondary)]">
                            {report.detail || report.message}
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* ==================== DeerMem 长期记忆 ==================== */}
      {tab === 'memory' && (
        <div className="space-y-4 text-xs">
          {/* 顶部作用域切换与 Markdown 全景视图入口 */}
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4">
            <div className="flex flex-wrap items-center gap-2">
              <button
                type="button"
                onClick={() => {
                  setMemoryScopeTab('global');
                  cancelEditingMemory();
                }}
                className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium ${
                  memoryScopeTab === 'global'
                    ? 'bg-[var(--brand)] text-white'
                    : 'border border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)]'
                }`}
              >
                <Brain className="h-3.5 w-3.5" />
                全局 / 员工记忆 ({globalMemories.length})
              </button>
              <button
                type="button"
                onClick={() => {
                  setMemoryScopeTab('project');
                  cancelEditingMemory();
                }}
                className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium ${
                  memoryScopeTab === 'project'
                    ? 'bg-[var(--brand)] text-white'
                    : 'border border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)]'
                }`}
              >
                <FolderKanban className="h-3.5 w-3.5" />
                项目记忆 ({projectMemories.length})
              </button>
            </div>

            <div className="flex flex-wrap items-center gap-2">
              <div className="relative">
                <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--text-muted)]" />
                <input
                  type="text"
                  value={memorySearchQuery}
                  onChange={(e) => setMemorySearchQuery(e.target.value)}
                  placeholder="搜索长期记忆关键词..."
                  className="w-56 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] py-1.5 pl-8 pr-7 text-xs outline-none focus:border-[var(--brand)]"
                />
                {memorySearchQuery && (
                  <button
                    type="button"
                    onClick={() => setMemorySearchQuery('')}
                    className="absolute right-2 top-1/2 -translate-y-1/2 text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                    title="清空搜索"
                  >
                    <X className="h-3.5 w-3.5" />
                  </button>
                )}
              </div>

              <button
                type="button"
                onClick={() => setMdDrawerOpen(true)}
                className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--brand)]/40 bg-[var(--brand-soft)] px-3 py-1.5 font-medium text-[var(--brand)] hover:bg-[var(--brand)] hover:text-white"
              >
                <FileText className="h-3.5 w-3.5" />
                Markdown 全景视图
              </button>
            </div>
          </div>

          {memoryScopeTab === 'global' ? (
            <div className="space-y-4">
              <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                <div className="flex items-center justify-between">
                  <h3 className="text-sm font-semibold">DeerMem 全局 / 员工长期记忆</h3>
                  {fetchingGlobalMem && (
                    <span className="text-[11px] text-[var(--text-muted)]">同步中...</span>
                  )}
                </div>
                <div className="flex flex-wrap gap-2">
                  <input
                    type="text"
                    value={memAgentName}
                    onChange={(e) => setMemAgentName(e.target.value)}
                    placeholder="作用域 (default 或 employeeId)"
                    className="font-mono-num w-44 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                  />
                  <input
                    type="text"
                    value={memText}
                    onChange={(e) => setMemText(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') void handleAddGlobalMemory();
                    }}
                    placeholder="写入新的高价值长期记忆事实..."
                    className="min-w-64 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                  />
                  <input
                    type="number"
                    min="0"
                    max="1"
                    step="0.05"
                    value={memConfidence}
                    onChange={(e) => setMemConfidence(e.target.value)}
                    title="置信度 (0.0 ~ 1.0)"
                    className="font-mono-num w-24 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                  />
                  <button
                    type="button"
                    onClick={() => void handleAddGlobalMemory()}
                    className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                  >
                    保存记忆
                  </button>
                </div>
              </div>

              <div className="space-y-2">
                {globalMemories.length === 0 ? (
                  <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
                    作用域 &ldquo;{memAgentName}&rdquo; 暂无长期记忆条目
                  </div>
                ) : filteredGlobalMemories.length === 0 ? (
                  <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
                    未找到匹配「{memorySearchQuery.trim()}」的全局记忆条目
                  </div>
                ) : (
                  filteredGlobalMemories.map((m) => {
                    const isEditing = editingMemoryId === m.id;
                    return (
                      <div
                        key={m.id}
                        className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-4 py-3"
                      >
                        {isEditing ? (
                          <div className="space-y-2.5">
                            <textarea
                              rows={2}
                              value={editingFactText}
                              onChange={(e) => setEditingFactText(e.target.value)}
                              className="w-full rounded-lg border border-[var(--brand)] bg-[var(--bg-canvas)] p-2.5 text-sm outline-none"
                            />
                            <div className="flex flex-wrap items-center justify-between gap-2">
                              <label className="inline-flex items-center gap-2 text-[11px] text-[var(--text-secondary)]">
                                置信度：
                                <input
                                  type="number"
                                  min="0"
                                  max="1"
                                  step="0.05"
                                  value={editingConfidence}
                                  onChange={(e) => setEditingConfidence(e.target.value)}
                                  className="font-mono-num w-24 rounded border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 outline-none"
                                />
                              </label>
                              <div className="flex items-center gap-2">
                                <button
                                  type="button"
                                  disabled={savingEdit}
                                  onClick={() => void handleSaveMemoryEdit('global', m.id)}
                                  className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                                >
                                  <Check className="h-3.5 w-3.5" />
                                  保存修改
                                </button>
                                <button
                                  type="button"
                                  onClick={cancelEditingMemory}
                                  className="rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                                >
                                  取消
                                </button>
                              </div>
                            </div>
                          </div>
                        ) : (
                          <div className="flex items-start justify-between gap-3">
                            <div className="min-w-0 flex-1">
                              <div className="text-sm leading-relaxed">{m.fact_text}</div>
                              <div className="font-mono-num mt-1 text-[10px] text-[var(--text-muted)]">
                                confidence={m.confidence?.toFixed(2) ?? '-'} · half_life=
                                {m.half_life_days ?? 30}d · 创建 {formatTime(m.created_at)}
                                {m.updated_at ? ` · 更新 ${formatTime(m.updated_at)}` : ''}
                              </div>
                            </div>
                            <div className="flex shrink-0 items-center gap-1">
                              <button
                                type="button"
                                onClick={() => startEditingMemory(m)}
                                className="rounded p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                                title="在线编辑记忆"
                              >
                                <Pencil className="h-3.5 w-3.5" />
                              </button>
                              <button
                                type="button"
                                onClick={() =>
                                  void wakerApi
                                    .deleteGlobalMemory(m.id)
                                    .then(() => {
                                      notify('记忆条目已删除');
                                      void queryClient.invalidateQueries({
                                        queryKey: ['global-memories', memAgentName],
                                      });
                                    })
                                    .catch((e: Error) => notify(e.message, 'error'))
                                }
                                className="rounded p-1.5 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-600"
                                title="删除记忆"
                              >
                                <Trash2 className="h-3.5 w-3.5" />
                              </button>
                            </div>
                          </div>
                        )}
                      </div>
                    );
                  })
                )}
              </div>
            </div>
          ) : (
            <div className="space-y-4">
              <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <h3 className="text-sm font-semibold">DeerMem 项目作用域记忆与晋升治理</h3>
                  <div className="flex flex-wrap items-center gap-2">
                    <select
                      value={effectiveProjectId}
                      onChange={(e) => {
                        setSelectedProjectId(e.target.value);
                        cancelEditingMemory();
                      }}
                      className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 text-xs outline-none focus:border-[var(--brand)]"
                    >
                      {projects.length === 0 ? (
                        <option value="">暂无活跃项目</option>
                      ) : (
                        projects.map((p) => (
                          <option key={p.id} value={p.id}>
                            项目：{p.name}
                          </option>
                        ))
                      )}
                    </select>
                    <input
                      type="text"
                      value={promoteTargetAgent}
                      onChange={(e) => setPromoteTargetAgent(e.target.value)}
                      placeholder="晋升目标作用域 (default)"
                      title="一键晋升全局记忆的目标 agent_name"
                      className="font-mono-num w-44 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-xs outline-none focus:border-[var(--brand)]"
                    />
                  </div>
                </div>

                <div className="flex flex-wrap gap-2">
                  <input
                    type="text"
                    disabled={!effectiveProjectId}
                    value={projectMemText}
                    onChange={(e) => setProjectMemText(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') void handleAddProjectMemory();
                    }}
                    placeholder={
                      effectiveProjectId
                        ? '为当前项目写入一条长期记忆事实...'
                        : '请先在项目工作区创建一个项目'
                    }
                    className="min-w-64 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)] disabled:opacity-60"
                  />
                  <input
                    type="number"
                    min="0"
                    max="1"
                    step="0.05"
                    disabled={!effectiveProjectId}
                    value={projectMemConfidence}
                    onChange={(e) => setProjectMemConfidence(e.target.value)}
                    title="置信度 (0.0 ~ 1.0)"
                    className="font-mono-num w-24 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)] disabled:opacity-60"
                  />
                  <button
                    type="button"
                    disabled={!effectiveProjectId}
                    onClick={() => void handleAddProjectMemory()}
                    className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                  >
                    添加项目记忆
                  </button>
                </div>
              </div>

              <div className="space-y-2">
                {!effectiveProjectId ? (
                  <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
                    暂无可用项目，请先在「项目与回收站」创建项目。
                  </div>
                ) : fetchingProjectMem ? (
                  <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
                    正在加载项目记忆...
                  </div>
                ) : projectMemories.length === 0 ? (
                  <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
                    当前项目暂无记忆条目
                  </div>
                ) : filteredProjectMemories.length === 0 ? (
                  <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
                    未找到匹配「{memorySearchQuery.trim()}」的项目记忆条目
                  </div>
                ) : (
                  filteredProjectMemories.map((m) => {
                    const isEditing = editingMemoryId === m.id;
                    return (
                      <div
                        key={m.id}
                        className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-4 py-3"
                      >
                        {isEditing ? (
                          <div className="space-y-2.5">
                            <textarea
                              rows={2}
                              value={editingFactText}
                              onChange={(e) => setEditingFactText(e.target.value)}
                              className="w-full rounded-lg border border-[var(--brand)] bg-[var(--bg-canvas)] p-2.5 text-sm outline-none"
                            />
                            <div className="flex flex-wrap items-center justify-between gap-2">
                              <label className="inline-flex items-center gap-2 text-[11px] text-[var(--text-secondary)]">
                                置信度：
                                <input
                                  type="number"
                                  min="0"
                                  max="1"
                                  step="0.05"
                                  value={editingConfidence}
                                  onChange={(e) => setEditingConfidence(e.target.value)}
                                  className="font-mono-num w-24 rounded border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 outline-none"
                                />
                              </label>
                              <div className="flex items-center gap-2">
                                <button
                                  type="button"
                                  disabled={savingEdit}
                                  onClick={() => void handleSaveMemoryEdit('project', m.id)}
                                  className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                                >
                                  <Check className="h-3.5 w-3.5" />
                                  保存修改
                                </button>
                                <button
                                  type="button"
                                  onClick={cancelEditingMemory}
                                  className="rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                                >
                                  取消
                                </button>
                              </div>
                            </div>
                          </div>
                        ) : (
                          <div className="flex flex-wrap items-start justify-between gap-3">
                            <div className="min-w-0 flex-1">
                              <div className="text-sm leading-relaxed">{m.fact_text}</div>
                              <div className="font-mono-num mt-1 text-[10px] text-[var(--text-muted)]">
                                confidence={m.confidence?.toFixed(2) ?? '-'} · half_life=
                                {m.half_life_days ?? 30}d · {formatTime(m.created_at)}
                              </div>
                            </div>
                            <div className="flex flex-wrap items-center gap-1.5">
                              <button
                                type="button"
                                onClick={() => void handlePromoteToGlobal(m.id)}
                                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[11px] hover:bg-[var(--bg-subtle)]"
                                title="一键晋升为全局长期记忆"
                              >
                                <ArrowUpRight className="h-3 w-3 text-[var(--brand)]" />
                                晋升全局
                              </button>
                              <button
                                type="button"
                                onClick={() => void handlePromoteToInstructions(m.id)}
                                className="inline-flex items-center gap-1 rounded-lg border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-2.5 py-1 text-[11px] font-medium text-[var(--brand)] hover:bg-[var(--brand)] hover:text-white"
                                title="一键晋升并追加为项目系统指令"
                              >
                                <Sparkles className="h-3 w-3" />
                                晋升项目指令
                              </button>
                              <button
                                type="button"
                                onClick={() => startEditingMemory(m)}
                                className="rounded p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                                title="在线编辑项目记忆"
                              >
                                <Pencil className="h-3.5 w-3.5" />
                              </button>
                              <button
                                type="button"
                                onClick={() =>
                                  void wakerApi
                                    .deleteProjectMemory(effectiveProjectId, m.id)
                                    .then(() => {
                                      notify('项目记忆已删除');
                                      void queryClient.invalidateQueries({
                                        queryKey: ['project-memories', effectiveProjectId],
                                      });
                                    })
                                    .catch((e: Error) => notify(e.message, 'error'))
                                }
                                className="rounded p-1.5 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-600"
                                title="删除项目记忆"
                              >
                                <Trash2 className="h-3.5 w-3.5" />
                              </button>
                            </div>
                          </div>
                        )}
                      </div>
                    );
                  })
                )}
              </div>
            </div>
          )}
        </div>
      )}

      {/* ==================== Skill 完整详情抽屉 ==================== */}
      {selectedSkillDoc && (
        <div
          className="fixed inset-0 z-50 flex justify-end bg-black/40 backdrop-blur-[1px]"
          onClick={() => setSelectedSkillDoc(null)}
        >
          <div
            className="flex h-full w-full max-w-2xl flex-col border-l border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-5 py-4">
              <div className="min-w-0">
                <div className="flex items-center gap-2">
                  <h3 className="font-mono-num truncate text-base font-semibold">
                    {selectedSkillDoc.metadata.name}
                  </h3>
                  <StatusBadge
                    status={selectedSkillDoc.metadata.enabled ? 'active' : 'disabled'}
                  />
                </div>
                <p className="mt-0.5 text-xs text-[var(--text-muted)]">
                  {selectedSkillDoc.metadata.description || '无描述'}
                </p>
              </div>
              <button
                type="button"
                onClick={() => setSelectedSkillDoc(null)}
                className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
              >
                <X className="h-4 w-4" />
              </button>
            </div>

            <div className="min-h-0 flex-1 space-y-4 overflow-y-auto p-5 text-xs">
              <div className="grid grid-cols-2 gap-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 sm:grid-cols-4">
                <div>
                  <div className="text-[10px] text-[var(--text-muted)]">分类</div>
                  <div className="mt-0.5 font-medium">
                    {selectedSkillDoc.metadata.category || '-'}
                  </div>
                </div>
                <div>
                  <div className="text-[10px] text-[var(--text-muted)]">版本</div>
                  <div className="font-mono-num mt-0.5 font-medium">
                    {selectedSkillDoc.metadata.version || '-'}
                  </div>
                </div>
                <div>
                  <div className="text-[10px] text-[var(--text-muted)]">来源</div>
                  <div className="mt-0.5 font-medium">
                    {selectedSkillDoc.metadata.source || '-'}
                  </div>
                </div>
                <div>
                  <div className="text-[10px] text-[var(--text-muted)]">许可证</div>
                  <div className="mt-0.5 font-medium">
                    {selectedSkillDoc.metadata.license || '-'}
                  </div>
                </div>
              </div>

              {selectedSkillDoc.metadata.tags && selectedSkillDoc.metadata.tags.length > 0 && (
                <div className="flex flex-wrap gap-1.5">
                  {selectedSkillDoc.metadata.tags.map((t) => (
                    <span
                      key={t}
                      className="rounded-md bg-[var(--brand-soft)] px-2 py-0.5 text-[11px] text-[var(--brand)]"
                    >
                      #{t}
                    </span>
                  ))}
                </div>
              )}

              {selectedSkillDoc.auxiliary_files && selectedSkillDoc.auxiliary_files.length > 0 && (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-1.5">
                  <div className="font-semibold text-[var(--text-secondary)]">
                    附属资源文件 ({selectedSkillDoc.auxiliary_files.length})
                  </div>
                  <ul className="font-mono-num space-y-1 text-[11px] text-[var(--text-muted)]">
                    {selectedSkillDoc.auxiliary_files.map((f) => (
                      <li key={f} className="truncate">
                        • {f}
                      </li>
                    ))}
                  </ul>
                </div>
              )}

              <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-4">
                <div className="mb-2 text-[11px] font-semibold text-[var(--text-muted)]">
                  SKILL.md 正文
                </div>
                <MarkdownView content={selectedSkillDoc.body_markdown || '_正文为空_'} />
              </div>
            </div>
          </div>
        </div>
      )}

      {/* ==================== 自定义 Skill 诊断报告抽屉 ==================== */}
      {diagDrawerOpen && (
        <div
          className="fixed inset-0 z-50 flex justify-end bg-black/40 backdrop-blur-[1px]"
          onClick={() => setDiagDrawerOpen(false)}
        >
          <div
            className="flex h-full w-full max-w-xl flex-col border-l border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-5 py-4">
              <div>
                <h3 className="flex items-center gap-2 text-sm font-semibold">
                  <Stethoscope className="h-4 w-4 text-[var(--brand)]" />
                  自定义 Skill 诊断报告
                </h3>
                <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                  来源于 GET /api/skills/diagnostics/custom，检查自定义技能包结构与元数据异常
                </p>
              </div>
              <div className="flex items-center gap-1.5">
                <button
                  type="button"
                  onClick={() => void refetchDiagnostics()}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-xs hover:bg-[var(--bg-subtle)]"
                >
                  <RefreshCw className={`h-3.5 w-3.5 ${fetchingDiagnostics ? 'animate-spin' : ''}`} />
                  刷新
                </button>
                <button
                  type="button"
                  onClick={() => setDiagDrawerOpen(false)}
                  className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                >
                  <X className="h-4 w-4" />
                </button>
              </div>
            </div>

            <div className="min-h-0 flex-1 overflow-y-auto p-5 text-xs">
              {fetchingDiagnostics ? (
                <div className="py-12 text-center text-[var(--text-muted)]">
                  正在获取诊断报告...
                </div>
              ) : skillDiagnostics.length === 0 ? (
                <div className="rounded-2xl border border-emerald-500/30 bg-emerald-500/5 p-8 text-center space-y-2">
                  <div className="text-sm font-semibold text-emerald-600">
                    全部自定义 Skill 状态健康
                  </div>
                  <p className="text-[var(--text-muted)]">
                    未检测到格式错误、缺失 SKILL.md 或不安全路径等诊断告警。
                  </p>
                </div>
              ) : (
                <div className="space-y-3">
                  {skillDiagnostics.map((item, idx) => {
                    const summary = formatDiagnosticSummary(item);
                    return (
                      <div
                        key={`${summary.title}-${idx}`}
                        className="rounded-xl border border-amber-500/30 bg-amber-500/5 p-3.5 space-y-1.5"
                      >
                        <div className="flex items-center justify-between gap-2">
                          <span className="font-mono-num font-semibold">{summary.title}</span>
                          <StatusBadge
                            status={summary.level === 'error' ? 'failed' : 'pending'}
                            label={summary.level}
                          />
                        </div>
                        {summary.path && (
                          <div className="font-mono-num text-[11px] text-[var(--text-muted)]">
                            {summary.path}
                          </div>
                        )}
                        <div className="text-[var(--text-secondary)]">{summary.detail}</div>
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          </div>
        </div>
      )}

      {/* ==================== DeerMem Markdown 全景视图抽屉 ==================== */}
      {mdDrawerOpen && (
        <div
          className="fixed inset-0 z-50 flex justify-end bg-black/40 backdrop-blur-[1px]"
          onClick={() => setMdDrawerOpen(false)}
        >
          <div
            className="flex h-full w-full max-w-2xl flex-col border-l border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] px-5 py-4">
              <div>
                <h3 className="flex items-center gap-2 text-sm font-semibold">
                  <FileText className="h-4 w-4 text-[var(--brand)]" />
                  DeerMem Markdown 全景视图
                </h3>
                <p className="font-mono-num mt-0.5 text-[11px] text-[var(--text-muted)]">
                  agent={memAgentName.trim() || 'default'}
                  {mdIncludeProject && activeProject ? ` · project=${activeProject.name}` : ''}
                </p>
              </div>
              <button
                type="button"
                onClick={() => setMdDrawerOpen(false)}
                className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
              >
                <X className="h-4 w-4" />
              </button>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-5 py-2.5 text-xs">
              <div className="flex flex-wrap items-center gap-3">
                <label className="inline-flex items-center gap-1.5 text-[11px]">
                  上限：
                  <select
                    value={mdMaxItems}
                    onChange={(e) => setMdMaxItems(Number(e.target.value))}
                    className="rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] outline-none"
                  >
                    <option value={10}>10 条</option>
                    <option value={20}>20 条</option>
                    <option value={50}>50 条</option>
                    <option value={100}>100 条</option>
                  </select>
                </label>
                {effectiveProjectId && (
                  <label className="inline-flex cursor-pointer items-center gap-1.5 text-[11px]">
                    <input
                      type="checkbox"
                      checked={mdIncludeProject}
                      onChange={(e) => setMdIncludeProject(e.target.checked)}
                      className="h-3.5 w-3.5 accent-[var(--brand)]"
                    />
                    包含当前项目记忆
                  </label>
                )}
              </div>

              <div className="flex items-center gap-1.5">
                <button
                  type="button"
                  onClick={() => setMdRawMode((v) => !v)}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] hover:bg-[var(--bg-subtle)]"
                >
                  <FileCode2 className="h-3.5 w-3.5" />
                  {mdRawMode ? '渲染预览' : '查看源码'}
                </button>
                <button
                  type="button"
                  onClick={() => void refetchMemoryMd()}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] hover:bg-[var(--bg-subtle)]"
                >
                  <RefreshCw className={`h-3 w-3 ${fetchingMemoryMd ? 'animate-spin' : ''}`} />
                  刷新
                </button>
                <button
                  type="button"
                  disabled={!memoryMarkdown?.markdown}
                  onClick={() => void handleCopyMarkdown()}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                >
                  {mdCopied ? <Check className="h-3 w-3 text-emerald-600" /> : <Copy className="h-3 w-3" />}
                  {mdCopied ? '已复制' : '复制'}
                </button>
                <button
                  type="button"
                  disabled={!memoryMarkdown?.markdown}
                  onClick={handleDownloadMarkdown}
                  className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-2.5 py-1 text-[11px] font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                >
                  <Download className="h-3 w-3" />
                  下载 .md
                </button>
              </div>
            </div>

            <div className="min-h-0 flex-1 overflow-y-auto p-5 text-xs">
              {fetchingMemoryMd ? (
                <div className="py-12 text-center text-[var(--text-muted)]">
                  正在生成记忆 Markdown 全景块...
                </div>
              ) : !memoryMarkdown?.markdown ? (
                <div className="py-12 text-center text-[var(--text-muted)]">
                  当前作用域下暂无可导出的长期记忆内容
                </div>
              ) : mdRawMode ? (
                <pre className="font-mono-num whitespace-pre-wrap rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-4 text-[12px] leading-relaxed">
                  {memoryMarkdown.markdown}
                </pre>
              ) : (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-4">
                  <MarkdownView content={memoryMarkdown.markdown} />
                </div>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
