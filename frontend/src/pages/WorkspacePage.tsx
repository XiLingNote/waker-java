import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertTriangle,
  Archive,
  ArrowUpRight,
  Brain,
  Download,
  ExternalLink,
  FileText,
  FolderKanban,
  Loader2,
  MessageSquare,
  Paperclip,
  Pencil,
  Plus,
  RotateCcw,
  Save,
  Trash2,
  Upload,
  X,
} from 'lucide-react';
import {
  downloadAuthorizedFile,
  openAuthorizedInNewTab,
  wakerApi,
} from '../api/client';
import { StatusBadge, formatBytes, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';

export function computeUtf8ByteLength(text: string): number {
  return new TextEncoder().encode(text || '').length;
}

export interface InstructionsQuotaStatus {
  usedBytes: number;
  maxBytes: number;
  ratio: number;
  level: 'ok' | 'warning' | 'exceeded';
}

export function evaluateInstructionsQuota(
  text: string,
  maxBytes: number,
): InstructionsQuotaStatus {
  const safeMax = maxBytes > 0 ? maxBytes : 16_384;
  const usedBytes = computeUtf8ByteLength(text);
  const ratio = usedBytes / safeMax;
  const level: 'ok' | 'warning' | 'exceeded' =
    usedBytes > safeMax ? 'exceeded' : ratio >= 0.85 ? 'warning' : 'ok';
  return { usedBytes, maxBytes: safeMax, ratio, level };
}

interface WorkspacePageProps {
  activeThreadId?: string;
  activeThreadTitle?: string;
  onOpenChatSession: (opts: { sessionId: string; projectId?: string }) => void;
}

export function WorkspacePage({
  activeThreadId,
  activeThreadTitle,
  onOpenChatSession,
}: WorkspacePageProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [tab, setTab] = useState<'projects' | 'trash'>('projects');
  const [statusFilter, setStatusFilter] = useState<'active' | 'archived'>('active');
  const [selectedId, setSelectedId] = useState('');

  // 新建项目表单
  const [newName, setNewName] = useState('');
  const [newDesc, setNewDesc] = useState('');

  // 编辑项目基本信息（名称 / 描述）
  const [editingMeta, setEditingMeta] = useState(false);
  const [editNameDraft, setEditNameDraft] = useState('');
  const [editDescDraft, setEditDescDraft] = useState('');
  const [savingMeta, setSavingMeta] = useState(false);

  // 编辑项目指令
  const [instDraft, setInstDraft] = useState<string | null>(null);
  const [savingInstructions, setSavingInstructions] = useState(false);
  const [memFactInput, setMemFactInput] = useState('');

  // 文档上传 / 挂载 / 回收站操作态
  const [uploadingDoc, setUploadingDoc] = useState(false);
  const [attachingDocId, setAttachingDocId] = useState<string | null>(null);
  const [selectedAttachThreadId, setSelectedAttachThreadId] = useState('');
  const [restoreTargetByDoc, setRestoreTargetByDoc] = useState<Record<string, string>>({});
  const [busyTrashId, setBusyTrashId] = useState<string | null>(null);
  const [purgingAll, setPurgingAll] = useState(false);

  const { data: projectConfig } = useQuery({
    queryKey: ['project-config'],
    queryFn: wakerApi.getProjectConfig,
    staleTime: 60_000,
  });

  const { data: projects = [] } = useQuery({
    queryKey: ['projects', statusFilter],
    queryFn: () => wakerApi.listProjects(statusFilter),
  });

  const { data: activeProjectsForRestore = [] } = useQuery({
    queryKey: ['projects', 'active'],
    queryFn: () => wakerApi.listProjects('active'),
    enabled: tab === 'trash',
  });

  const activeProject = projects.find((p) => p.id === selectedId) ?? projects[0] ?? null;

  const { data: documents = [] } = useQuery({
    queryKey: ['project-docs', activeProject?.id],
    queryFn: () => wakerApi.listProjectDocuments(activeProject!.id),
    enabled: Boolean(activeProject?.id) && tab === 'projects',
  });

  const { data: projectThreads = [] } = useQuery({
    queryKey: ['project-threads', activeProject?.id],
    queryFn: () => wakerApi.listProjectThreads(activeProject!.id),
    enabled: Boolean(activeProject?.id) && tab === 'projects',
  });

  const { data: projectMemories = [] } = useQuery({
    queryKey: ['project-memories', activeProject?.id],
    queryFn: () => wakerApi.listProjectMemories(activeProject!.id),
    enabled: Boolean(activeProject?.id) && tab === 'projects',
  });

  const { data: trashDocs = [] } = useQuery({
    queryKey: ['trash-documents'],
    queryFn: wakerApi.listTrashDocuments,
    enabled: tab === 'trash',
  });

  const effectiveInstructions = instDraft ?? activeProject?.instructions ?? '';
  const instructionsMaxBytes = projectConfig?.instructions_max_bytes ?? 16_384;
  const quota = evaluateInstructionsQuota(effectiveInstructions, instructionsMaxBytes);

  // 决定挂载目标线程：优先显式下拉选择，其次当前活跃研究线程，再其次项目关联的首个线程
  const effectiveAttachThreadId =
    selectedAttachThreadId || activeThreadId || projectThreads[0]?.thread_id || '';

  const handleCreateProject = async () => {
    if (!newName.trim()) {
      notify('请输入项目名称', 'error');
      return;
    }
    try {
      const created = await wakerApi.createProject({
        name: newName.trim(),
        description: newDesc.trim(),
      });
      setNewName('');
      setNewDesc('');
      setStatusFilter('active');
      setSelectedId(created.id);
      setEditingMeta(false);
      setInstDraft(null);
      notify(`已创建项目工作区：${created.name}`);
      void queryClient.invalidateQueries({ queryKey: ['projects'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建项目失败', 'error');
    }
  };

  const handleStartEditMeta = () => {
    if (!activeProject) return;
    setEditNameDraft(activeProject.name);
    setEditDescDraft(activeProject.description || '');
    setEditingMeta(true);
  };

  const handleSaveProjectMeta = async () => {
    if (!activeProject) return;
    if (!editNameDraft.trim()) {
      notify('项目名称不能为空', 'error');
      return;
    }
    setSavingMeta(true);
    try {
      await wakerApi.patchProject(activeProject.id, {
        name: editNameDraft.trim(),
        description: editDescDraft.trim(),
      });
      setEditingMeta(false);
      notify('项目名称与说明已更新');
      void queryClient.invalidateQueries({ queryKey: ['projects'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '更新项目信息失败', 'error');
    } finally {
      setSavingMeta(false);
    }
  };

  const handleSaveInstructions = async () => {
    if (!activeProject || instDraft === null) return;
    if (quota.level === 'exceeded') {
      notify(
        `项目指令超出字节上限（${formatBytes(quota.usedBytes)} / ${formatBytes(quota.maxBytes)}），请精简后再保存`,
        'error',
      );
      return;
    }
    setSavingInstructions(true);
    try {
      await wakerApi.patchProject(activeProject.id, { instructions: instDraft });
      setInstDraft(null);
      notify('项目全局指令已保存');
      void queryClient.invalidateQueries({ queryKey: ['projects'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '保存失败', 'error');
    } finally {
      setSavingInstructions(false);
    }
  };

  const handleUploadDoc = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(e.target.files ?? []);
    if (files.length === 0 || !activeProject) return;
    setUploadingDoc(true);
    try {
      for (const file of files) {
        const res = await wakerApi.uploadProjectDocument(activeProject.id, file);
        notify(
          res.deduplicated
            ? `文件已存在（SHA-256 去重复用）：${res.document.name}`
            : `已上传文档：${res.document.name}`,
        );
      }
      void queryClient.invalidateQueries({ queryKey: ['project-docs', activeProject.id] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '上传文档失败', 'error');
    } finally {
      setUploadingDoc(false);
      e.target.value = '';
    }
  };

  const handleAddMemory = async () => {
    if (!activeProject || !memFactInput.trim()) return;
    try {
      await wakerApi.createProjectMemory(activeProject.id, { fact_text: memFactInput.trim() });
      setMemFactInput('');
      notify('已添加项目长期记忆');
      void queryClient.invalidateQueries({ queryKey: ['project-memories', activeProject.id] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '添加记忆失败', 'error');
    }
  };

  const handlePromoteMemory = async (factId: string, factText: string) => {
    if (!activeProject) return;
    const baseText = activeProject.instructions || '';
    const projected = baseText.trim() ? `${baseText}\n- ${factText}` : `- ${factText}`;
    const projectedQuota = evaluateInstructionsQuota(projected, instructionsMaxBytes);
    if (projectedQuota.level === 'exceeded') {
      notify(
        `晋升后指令将超出配额上限（预计 ${formatBytes(projectedQuota.usedBytes)} / ${formatBytes(projectedQuota.maxBytes)}），请先精简项目指令`,
        'error',
      );
      return;
    }
    try {
      await wakerApi.promoteFactToInstructions(activeProject.id, factId, baseText);
      setInstDraft(null);
      notify('记忆已晋升并追加到项目 Instructions');
      void queryClient.invalidateQueries({ queryKey: ['projects'] });
      void queryClient.invalidateQueries({
        queryKey: ['project-memories', activeProject.id],
      });
    } catch (err) {
      notify(err instanceof Error ? err.message : '晋升项目指令失败', 'error');
    }
  };

  const handlePreviewDocument = async (projectId: string, docId: string) => {
    const url = `/api/projects/${encodeURIComponent(projectId)}/documents/${encodeURIComponent(docId)}/content`;
    try {
      await openAuthorizedInNewTab(url);
    } catch (err) {
      notify(err instanceof Error ? err.message : '预览文档失败', 'error');
    }
  };

  const handleDownloadDocument = async (projectId: string, docId: string, filename: string) => {
    const url = `/api/projects/${encodeURIComponent(projectId)}/documents/${encodeURIComponent(docId)}/content?download=true`;
    try {
      await downloadAuthorizedFile(url, filename);
    } catch (err) {
      notify(err instanceof Error ? err.message : '下载文档失败', 'error');
    }
  };

  const handleAttachDocToThread = async (projectId: string, docId: string) => {
    if (!effectiveAttachThreadId) {
      notify('请先选择或打开一个研究线程后再挂载文档', 'error');
      return;
    }
    setAttachingDocId(docId);
    try {
      const res = await wakerApi.attachProjectDocToThread(
        projectId,
        docId,
        effectiveAttachThreadId,
      );
      notify(`已挂载「${res.filename}」到线程（${res.virtual_path}）`);
      void queryClient.invalidateQueries({
        queryKey: ['thread-uploads', effectiveAttachThreadId],
      });
      void queryClient.invalidateQueries({
        queryKey: ['thread-artifacts', effectiveAttachThreadId],
      });
    } catch (err) {
      notify(err instanceof Error ? err.message : '挂载文档到线程失败', 'error');
    } finally {
      setAttachingDocId(null);
    }
  };

  const handleRestoreTrashDoc = async (docId: string) => {
    setBusyTrashId(docId);
    try {
      const targetProjectId = restoreTargetByDoc[docId] || undefined;
      const res = await wakerApi.restoreTrashDocument(docId, targetProjectId);
      notify(`已恢复文档：${res.document.name}`);
      void queryClient.invalidateQueries({ queryKey: ['trash-documents'] });
      void queryClient.invalidateQueries({ queryKey: ['project-docs'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '恢复文档失败', 'error');
    } finally {
      setBusyTrashId(null);
    }
  };

  const handlePurgeTrashDoc = async (docId: string) => {
    setBusyTrashId(docId);
    try {
      await wakerApi.purgeTrashDocument(docId);
      notify('文档已永久清除');
      void queryClient.invalidateQueries({ queryKey: ['trash-documents'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '彻底删除失败', 'error');
    } finally {
      setBusyTrashId(null);
    }
  };

  const handlePurgeAllTrash = async () => {
    if (purgingAll) return;
    setPurgingAll(true);
    try {
      const r = await wakerApi.purgeAllTrash();
      notify(`已彻底清空回收站（共 ${r.purged} 份文档）`);
      void queryClient.invalidateQueries({ queryKey: ['trash-documents'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '清空回收站失败', 'error');
    } finally {
      setPurgingAll(false);
    }
  };

  return (
    <div className="mx-auto max-w-7xl space-y-5 p-6">
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] pb-3">
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => setTab('projects')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'projects'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
            }`}
          >
            <FolderKanban className="h-3.5 w-3.5" />
            项目工作区 ({projects.length})
          </button>
          <button
            type="button"
            onClick={() => setTab('trash')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'trash'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
            }`}
          >
            <Trash2 className="h-3.5 w-3.5" />
            文档回收站
          </button>
        </div>

        {tab === 'projects' && (
          <div className="flex rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-0.5 text-xs">
            <button
              type="button"
              onClick={() => {
                setStatusFilter('active');
                setSelectedId('');
              }}
              className={`rounded-md px-3 py-1 ${
                statusFilter === 'active'
                  ? 'bg-[var(--brand-soft)] font-medium text-[var(--brand)]'
                  : 'text-[var(--text-muted)]'
              }`}
            >
              活跃项目
            </button>
            <button
              type="button"
              onClick={() => {
                setStatusFilter('archived');
                setSelectedId('');
              }}
              className={`rounded-md px-3 py-1 ${
                statusFilter === 'archived'
                  ? 'bg-[var(--brand-soft)] font-medium text-[var(--brand)]'
                  : 'text-[var(--text-muted)]'
              }`}
            >
              已归档
            </button>
          </div>
        )}
      </div>

      {tab === 'trash' ? (
        <section className="space-y-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h3 className="text-sm font-semibold">已软删除的项目文档 ({trashDocs.length})</h3>
              {projectConfig?.trash_retention_days ? (
                <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                  回收站文档最长保留 {projectConfig.trash_retention_days} 天，到期后自动清理；可还原至原属项目或指定活跃项目。
                </p>
              ) : null}
            </div>
            {trashDocs.length > 0 && (
              <button
                type="button"
                onClick={() => void handlePurgeAllTrash()}
                disabled={purgingAll}
                className="inline-flex items-center gap-1.5 rounded-lg border border-rose-500/35 px-3 py-1.5 text-xs font-medium text-rose-600 hover:bg-rose-500/10 disabled:opacity-50"
              >
                {purgingAll && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
                清空回收站
              </button>
            )}
          </div>
          {trashDocs.length === 0 ? (
            <div className="rounded-xl bg-[var(--bg-subtle)] p-6 text-center text-xs text-[var(--text-muted)]">
              回收站为空
            </div>
          ) : (
            <div className="space-y-2">
              {trashDocs.map((doc) => {
                const isBusy = busyTrashId === doc.id;
                return (
                  <div
                    key={doc.id}
                    className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-4 py-3 text-xs"
                  >
                    <div className="min-w-0 flex-1">
                      <div className="truncate font-semibold">{doc.name}</div>
                      <div className="text-[11px] text-[var(--text-muted)]">
                        {formatBytes(doc.size_bytes)} · 原属项目：
                        {doc.trash_origin?.project_name || doc.trash_origin?.project_id || '-'} · 删除于{' '}
                        {formatTime(doc.trashed_at)}
                      </div>
                    </div>
                    <div className="flex flex-wrap items-center gap-2">
                      {activeProjectsForRestore.length > 0 && (
                        <select
                          value={restoreTargetByDoc[doc.id] || ''}
                          onChange={(e) =>
                            setRestoreTargetByDoc((prev) => ({
                              ...prev,
                              [doc.id]: e.target.value,
                            }))
                          }
                          className="max-w-44 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] text-[var(--text-secondary)] outline-none focus:border-[var(--brand)]"
                          title="选择恢复目标项目（默认还原回原属项目）"
                        >
                          <option value="">还原至原项目</option>
                          {activeProjectsForRestore.map((p) => (
                            <option key={p.id} value={p.id}>
                              还原到：{p.name}
                            </option>
                          ))}
                        </select>
                      )}
                      <button
                        type="button"
                        onClick={() => void handleRestoreTrashDoc(doc.id)}
                        disabled={isBusy}
                        className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                      >
                        {isBusy ? (
                          <Loader2 className="h-3 w-3 animate-spin" />
                        ) : (
                          <RotateCcw className="h-3 w-3" />
                        )}
                        恢复
                      </button>
                      <button
                        type="button"
                        onClick={() => void handlePurgeTrashDoc(doc.id)}
                        disabled={isBusy}
                        className="rounded-lg border border-rose-500/30 px-3 py-1 text-rose-600 hover:bg-rose-500/10 disabled:opacity-50"
                      >
                        彻底删除
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </section>
      ) : (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-3">
          {/* 左侧：创建与项目列表 */}
          <div className="space-y-4">
            <section className="space-y-2.5 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 text-xs">
              <h3 className="text-sm font-semibold">新建项目工作区</h3>
              <input
                type="text"
                value={newName}
                onChange={(e) => setNewName(e.target.value)}
                placeholder="项目名称（如：核心订单稳定性专项）"
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <input
                type="text"
                value={newDesc}
                onChange={(e) => setNewDesc(e.target.value)}
                placeholder="简要描述..."
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <button
                type="button"
                onClick={() => void handleCreateProject()}
                className="inline-flex w-full items-center justify-center gap-1 rounded-lg bg-[var(--brand)] py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
              >
                <Plus className="h-3.5 w-3.5" />
                创建项目
              </button>
            </section>

            <section className="space-y-2">
              {projects.map((proj) => {
                const selected = activeProject?.id === proj.id;
                return (
                  <button
                    key={proj.id}
                    type="button"
                    onClick={() => {
                      setSelectedId(proj.id);
                      setEditingMeta(false);
                      setInstDraft(null);
                    }}
                    className={`w-full rounded-xl border p-3.5 text-left transition ${
                      selected
                        ? 'border-[var(--brand)] bg-[var(--brand-soft)]'
                        : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] hover:border-[var(--border-strong)]'
                    }`}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="truncate text-sm font-semibold">{proj.name}</span>
                      <StatusBadge status={proj.status} />
                    </div>
                    <p className="mt-1 line-clamp-2 text-xs text-[var(--text-muted)]">
                      {proj.description || '无描述'}
                    </p>
                  </button>
                );
              })}
            </section>
          </div>

          {/* 右侧：项目详情、文档、线程、记忆 */}
          <div className="space-y-5 lg:col-span-2">
            {!activeProject ? (
              <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-12 text-center text-sm text-[var(--text-muted)]">
                暂无项目，请在左侧创建一个新项目工作区。
              </div>
            ) : (
              <>
                <section className="space-y-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="flex flex-wrap items-start justify-between gap-3 border-b border-[var(--border-subtle)] pb-3">
                    {editingMeta ? (
                      <div className="min-w-0 flex-1 space-y-2 text-xs">
                        <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                          <input
                            type="text"
                            value={editNameDraft}
                            onChange={(e) => setEditNameDraft(e.target.value)}
                            placeholder="项目名称"
                            className="rounded-lg border border-[var(--brand)] bg-[var(--bg-canvas)] px-3 py-1.5 text-sm font-semibold outline-none"
                          />
                          <input
                            type="text"
                            value={editDescDraft}
                            onChange={(e) => setEditDescDraft(e.target.value)}
                            placeholder="项目说明（可选）"
                            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                          />
                        </div>
                        <div className="flex items-center gap-2">
                          <button
                            type="button"
                            disabled={savingMeta}
                            onClick={() => void handleSaveProjectMeta()}
                            className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                          >
                            <Save className="h-3.5 w-3.5" />
                            {savingMeta ? '保存中...' : '保存信息'}
                          </button>
                          <button
                            type="button"
                            onClick={() => setEditingMeta(false)}
                            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1 hover:bg-[var(--bg-subtle)]"
                          >
                            <X className="h-3.5 w-3.5" />
                            取消
                          </button>
                        </div>
                      </div>
                    ) : (
                      <div>
                        <div className="flex items-center gap-2">
                          <h2 className="text-base font-semibold">{activeProject.name}</h2>
                          <StatusBadge status={activeProject.status} />
                        </div>
                        <p className="mt-1 text-xs text-[var(--text-secondary)]">
                          {activeProject.description || '无项目说明'} · ID:{' '}
                          <code className="font-mono-num">{activeProject.id}</code>
                        </p>
                      </div>
                    )}
                    <div className="flex gap-2 text-xs">
                      {!editingMeta && (
                        <button
                          type="button"
                          onClick={handleStartEditMeta}
                          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                        >
                          <Pencil className="h-3.5 w-3.5" />
                          编辑信息
                        </button>
                      )}
                      {activeProject.status === 'active' ? (
                        <button
                          type="button"
                          onClick={() =>
                            void wakerApi.archiveProject(activeProject.id).then(() => {
                              notify('项目已归档');
                              void queryClient.invalidateQueries({ queryKey: ['projects'] });
                            })
                          }
                          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                        >
                          <Archive className="h-3.5 w-3.5" />
                          归档
                        </button>
                      ) : (
                        <button
                          type="button"
                          onClick={() =>
                            void wakerApi.restoreProject(activeProject.id).then(() => {
                              notify('项目已恢复');
                              void queryClient.invalidateQueries({ queryKey: ['projects'] });
                            })
                          }
                          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                        >
                          <RotateCcw className="h-3.5 w-3.5" />
                          还原
                        </button>
                      )}
                      <button
                        type="button"
                        onClick={() =>
                          void wakerApi.deleteProject(activeProject.id).then(() => {
                            notify('项目已删除');
                            setSelectedId('');
                            void queryClient.invalidateQueries({ queryKey: ['projects'] });
                          })
                        }
                        className="rounded-lg border border-rose-500/30 px-3 py-1.5 text-rose-600 hover:bg-rose-500/10"
                      >
                        删除
                      </button>
                    </div>
                  </div>

                  {/* Project Instructions + UTF-8 字节配额进度 */}
                  <div className="space-y-2 text-xs">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="font-semibold">
                        项目全局指令 (Project Context Instructions)
                      </span>
                      <div className="flex items-center gap-2">
                        <span
                          className={`font-mono-num rounded-md px-2 py-0.5 text-[11px] font-medium ${
                            quota.level === 'exceeded'
                              ? 'bg-rose-500/12 text-rose-600 dark:text-rose-300'
                              : quota.level === 'warning'
                                ? 'bg-amber-500/12 text-amber-700 dark:text-amber-300'
                                : 'bg-[var(--bg-subtle)] text-[var(--text-muted)]'
                          }`}
                          title="按 UTF-8 字节数统计，与后端 ProjectService 校验一致"
                        >
                          {formatBytes(quota.usedBytes)} / {formatBytes(quota.maxBytes)}
                        </span>
                        {instDraft !== null && (
                          <button
                            type="button"
                            onClick={() => void handleSaveInstructions()}
                            disabled={savingInstructions || quota.level === 'exceeded'}
                            className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 font-medium text-white disabled:opacity-50"
                          >
                            {savingInstructions ? (
                              <Loader2 className="h-3 w-3 animate-spin" />
                            ) : (
                              <Save className="h-3 w-3" />
                            )}
                            保存指令
                          </button>
                        )}
                      </div>
                    </div>

                    {/* 配额进度条 */}
                    <div className="h-1.5 w-full overflow-hidden rounded-full bg-[var(--bg-subtle)]">
                      <div
                        className={`h-full transition-all ${
                          quota.level === 'exceeded'
                            ? 'bg-rose-500'
                            : quota.level === 'warning'
                              ? 'bg-amber-500'
                              : 'bg-[var(--brand)]'
                        }`}
                        style={{ width: `${Math.min(100, Math.round(quota.ratio * 100))}%` }}
                      />
                    </div>

                    {quota.level !== 'ok' && (
                      <div
                        className={`flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-[11px] ${
                          quota.level === 'exceeded'
                            ? 'border border-rose-500/30 bg-rose-500/10 text-rose-600 dark:text-rose-300'
                            : 'border border-amber-500/30 bg-amber-500/10 text-amber-700 dark:text-amber-300'
                        }`}
                      >
                        <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                        <span>
                          {quota.level === 'exceeded'
                            ? `已超出项目指令 UTF-8 字节上限（超出 ${formatBytes(quota.usedBytes - quota.maxBytes)}），请精简后再保存。`
                            : `即将达到项目指令字节上限（已用 ${Math.round(quota.ratio * 100)}%），建议保留精炼的核心约束。`}
                        </span>
                      </div>
                    )}

                    <textarea
                      rows={4}
                      value={effectiveInstructions}
                      onChange={(e) => setInstDraft(e.target.value)}
                      placeholder="填写该项目的背景规范、术语定义或执行约束..."
                      className={`w-full rounded-xl border bg-[var(--bg-canvas)] p-3 outline-none ${
                        quota.level === 'exceeded'
                          ? 'border-rose-500/60 focus:border-rose-500'
                          : 'border-[var(--border-subtle)] focus:border-[var(--brand)]'
                      }`}
                    />
                  </div>
                </section>

                {/* 书架文档管理 */}
                <section className="space-y-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div>
                      <h3 className="text-sm font-semibold">书架知识文档 ({documents.length})</h3>
                      <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                        支持 PAT 鉴权预览与下载，并可一键挂载到研究线程作为对话素材。
                      </p>
                    </div>
                    <div className="flex flex-wrap items-center gap-2">
                      {(activeThreadId || projectThreads.length > 0) && (
                        <select
                          value={effectiveAttachThreadId}
                          onChange={(e) => setSelectedAttachThreadId(e.target.value)}
                          className="max-w-48 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1.5 text-[11px] text-[var(--text-secondary)] outline-none focus:border-[var(--brand)]"
                          title="选择文档挂载的目标研究线程"
                        >
                          {activeThreadId && (
                            <option value={activeThreadId}>
                              当前线程：{activeThreadTitle || activeThreadId.slice(0, 14)}
                            </option>
                          )}
                          {projectThreads
                            .filter((th) => th.thread_id !== activeThreadId)
                            .map((th) => (
                              <option key={th.thread_id} value={th.thread_id}>
                                关联线程：{th.display_name || th.thread_id.slice(0, 14)}
                              </option>
                            ))}
                        </select>
                      )}
                      <label className="inline-flex cursor-pointer items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)]">
                        {uploadingDoc ? (
                          <Loader2 className="h-3.5 w-3.5 animate-spin" />
                        ) : (
                          <Upload className="h-3.5 w-3.5" />
                        )}
                        {uploadingDoc ? '上传中...' : '上传文档'}
                        <input
                          type="file"
                          multiple
                          disabled={uploadingDoc}
                          className="hidden"
                          onChange={(e) => void handleUploadDoc(e)}
                        />
                      </label>
                    </div>
                  </div>
                  {documents.length === 0 ? (
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-4 text-[var(--text-muted)]">
                      暂无文档，支持上传 TXT/MD/PDF/代码文件（支持 SHA-256 去重与沙箱安全预览）。
                    </div>
                  ) : (
                    <div className="space-y-2">
                      {documents.map((doc) => {
                        const isAttaching = attachingDocId === doc.id;
                        return (
                          <div
                            key={doc.id}
                            className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3.5 py-2.5"
                          >
                            <div className="min-w-0 flex-1">
                              <button
                                type="button"
                                onClick={() => void handlePreviewDocument(activeProject.id, doc.id)}
                                className="inline-flex max-w-full items-center gap-1.5 text-left font-semibold hover:text-[var(--brand)]"
                              >
                                <FileText className="h-3.5 w-3.5 shrink-0" />
                                <span className="truncate">{doc.name}</span>
                              </button>
                              <div className="font-mono-num text-[10px] text-[var(--text-muted)]">
                                {formatBytes(doc.size_bytes)} · {doc.mime_type} ·{' '}
                                {formatTime(doc.created_at)}
                              </div>
                            </div>
                            <div className="flex shrink-0 items-center gap-1">
                              <button
                                type="button"
                                onClick={() =>
                                  void handleAttachDocToThread(activeProject.id, doc.id)
                                }
                                disabled={!effectiveAttachThreadId || isAttaching}
                                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-45"
                                title={
                                  effectiveAttachThreadId
                                    ? `挂载到研究线程 ${effectiveAttachThreadId}`
                                    : '暂无可挂载的研究线程'
                                }
                              >
                                {isAttaching ? (
                                  <Loader2 className="h-3 w-3 animate-spin" />
                                ) : (
                                  <Paperclip className="h-3 w-3" />
                                )}
                                <span>挂载到线程</span>
                              </button>
                              <button
                                type="button"
                                onClick={() => void handlePreviewDocument(activeProject.id, doc.id)}
                                className="rounded p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--brand)]"
                                title="带鉴权新窗口预览"
                              >
                                <ExternalLink className="h-3.5 w-3.5" />
                              </button>
                              <button
                                type="button"
                                onClick={() =>
                                  void handleDownloadDocument(activeProject.id, doc.id, doc.name)
                                }
                                className="rounded p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--brand)]"
                                title="带鉴权下载文档"
                              >
                                <Download className="h-3.5 w-3.5" />
                              </button>
                              <button
                                type="button"
                                onClick={() =>
                                  void wakerApi
                                    .deleteProjectDocument(activeProject.id, doc.id)
                                    .then(() => {
                                      notify('文档已移入回收站');
                                      void queryClient.invalidateQueries({
                                        queryKey: ['project-docs', activeProject.id],
                                      });
                                      void queryClient.invalidateQueries({
                                        queryKey: ['trash-documents'],
                                      });
                                    })
                                }
                                className="rounded p-1.5 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-600"
                                title="移入回收站"
                              >
                                <Trash2 className="h-3.5 w-3.5" />
                              </button>
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  )}
                </section>

                {/* 项目长期记忆 */}
                <section className="space-y-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs">
                  <div className="flex items-center justify-between">
                    <div className="flex items-center gap-2">
                      <Brain className="h-4 w-4 text-[var(--brand)]" />
                      <h3 className="text-sm font-semibold">
                        项目长期记忆 ({projectMemories.length})
                      </h3>
                    </div>
                    <button
                      type="button"
                      onClick={() =>
                        void wakerApi
                          .toggleProjectMemory(activeProject.id, !activeProject.memory_enabled)
                          .then(() => {
                            notify(
                              activeProject.memory_enabled ? '已关闭项目记忆' : '已开启项目记忆',
                            );
                            void queryClient.invalidateQueries({ queryKey: ['projects'] });
                          })
                      }
                      className="rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
                    >
                      {activeProject.memory_enabled ? '记忆已启用' : '记忆已关闭'}
                    </button>
                  </div>

                  <div className="flex gap-2">
                    <input
                      type="text"
                      value={memFactInput}
                      onChange={(e) => setMemFactInput(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter') void handleAddMemory();
                      }}
                      placeholder="录入项目级核心事实或偏好..."
                      className="flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                    />
                    <button
                      type="button"
                      onClick={() => void handleAddMemory()}
                      className="rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white"
                    >
                      新增记忆
                    </button>
                  </div>

                  {projectMemories.length > 0 && (
                    <div className="space-y-2">
                      {projectMemories.map((m) => (
                        <div
                          key={m.id}
                          className="flex items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2"
                        >
                          <span className="flex-1">{m.fact_text || m.content}</span>
                          <div className="flex items-center gap-1.5">
                            <button
                              type="button"
                              onClick={() =>
                                void handlePromoteMemory(m.id, m.fact_text || m.content || '')
                              }
                              className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] px-2 py-0.5 text-[11px] text-[var(--brand)] hover:bg-[var(--brand-soft)]"
                              title="晋升到项目全局指令"
                            >
                              <ArrowUpRight className="h-3 w-3" />
                              晋升指令
                            </button>
                            <button
                              type="button"
                              onClick={() =>
                                void wakerApi
                                  .deleteProjectMemory(activeProject.id, m.id)
                                  .then(() => {
                                    notify('记忆已删除');
                                    void queryClient.invalidateQueries({
                                      queryKey: ['project-memories', activeProject.id],
                                    });
                                  })
                              }
                              className="rounded p-1 text-[var(--text-muted)] hover:text-rose-600"
                            >
                              <Trash2 className="h-3 w-3" />
                            </button>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </section>

                {/* 项目关联线程 */}
                <section className="space-y-2.5 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs">
                  <h3 className="text-sm font-semibold">关联对话线程 ({projectThreads.length})</h3>
                  {projectThreads.length === 0 ? (
                    <div className="text-[var(--text-muted)]">暂无关联线程</div>
                  ) : (
                    <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                      {projectThreads.map((th) => (
                        <button
                          key={th.thread_id}
                          type="button"
                          onClick={() =>
                            onOpenChatSession({
                              sessionId: th.thread_id,
                              projectId: activeProject.id,
                            })
                          }
                          className="flex items-center justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-left hover:border-[var(--brand)]"
                        >
                          <div className="min-w-0">
                            <div className="truncate font-semibold">
                              {th.display_name || th.thread_id}
                            </div>
                            <div className="font-mono-num text-[10px] text-[var(--text-muted)]">
                              {formatTime(th.updated_at)}
                            </div>
                          </div>
                          <MessageSquare className="h-3.5 w-3.5 text-[var(--brand)]" />
                        </button>
                      ))}
                    </div>
                  )}
                </section>
              </>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
