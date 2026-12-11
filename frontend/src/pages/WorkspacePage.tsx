import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Archive,
  ArrowUpRight,
  Brain,
  FileText,
  FolderKanban,
  MessageSquare,
  Plus,
  RotateCcw,
  Save,
  Trash2,
  Upload,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { StatusBadge, formatBytes, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';

interface WorkspacePageProps {
  onOpenChatSession: (opts: { sessionId: string; projectId?: string }) => void;
}

export function WorkspacePage({ onOpenChatSession }: WorkspacePageProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [tab, setTab] = useState<'projects' | 'trash'>('projects');
  const [statusFilter, setStatusFilter] = useState<'active' | 'archived'>('active');
  const [selectedId, setSelectedId] = useState('');

  // 新建项目表单
  const [newName, setNewName] = useState('');
  const [newDesc, setNewDesc] = useState('');

  // 编辑项目指令
  const [instDraft, setInstDraft] = useState<string | null>(null);
  const [memFactInput, setMemFactInput] = useState('');

  const { data: projects = [] } = useQuery({
    queryKey: ['projects', statusFilter],
    queryFn: () => wakerApi.listProjects(statusFilter),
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
      setInstDraft(null);
      notify(`已创建项目工作区：${created.name}`);
      void queryClient.invalidateQueries({ queryKey: ['projects'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建项目失败', 'error');
    }
  };

  const handleSaveInstructions = async () => {
    if (!activeProject || instDraft === null) return;
    try {
      await wakerApi.patchProject(activeProject.id, { instructions: instDraft });
      setInstDraft(null);
      notify('项目全局指令已保存');
      void queryClient.invalidateQueries({ queryKey: ['projects'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '保存失败', 'error');
    }
  };

  const handleUploadDoc = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file || !activeProject) return;
    try {
      const res = await wakerApi.uploadProjectDocument(activeProject.id, file);
      notify(res.deduplicated ? `文件已存在（SHA-256 去重复用）：${res.document.name}` : `已上传文档：${res.document.name}`);
      void queryClient.invalidateQueries({ queryKey: ['project-docs', activeProject.id] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '上传文档失败', 'error');
    } finally {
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
        <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4">
          <div className="flex items-center justify-between">
            <h3 className="text-sm font-semibold">已软删除的项目文档 ({trashDocs.length})</h3>
            {trashDocs.length > 0 && (
              <button
                type="button"
                onClick={() =>
                  void wakerApi.purgeAllTrash().then((r) => {
                    notify(`已彻底清空回收站（共 ${r.purged} 份文档）`);
                    void queryClient.invalidateQueries({ queryKey: ['trash-documents'] });
                  })
                }
                className="rounded-lg border border-rose-500/35 px-3 py-1.5 text-xs font-medium text-rose-600 hover:bg-rose-500/10"
              >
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
              {trashDocs.map((doc) => (
                <div
                  key={doc.id}
                  className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-4 py-3 text-xs"
                >
                  <div>
                    <div className="font-semibold">{doc.name}</div>
                    <div className="text-[11px] text-[var(--text-muted)]">
                      {formatBytes(doc.size_bytes)} · 原属项目：
                      {doc.trash_origin?.project_name || doc.trash_origin?.project_id || '-'} · 删除于{' '}
                      {formatTime(doc.trashed_at)}
                    </div>
                  </div>
                  <div className="flex gap-2">
                    <button
                      type="button"
                      onClick={() =>
                        void wakerApi.restoreTrashDocument(doc.id).then((r) => {
                          notify(`已恢复文档：${r.document.name}`);
                          void queryClient.invalidateQueries({ queryKey: ['trash-documents'] });
                          void queryClient.invalidateQueries({ queryKey: ['project-docs'] });
                        })
                      }
                      className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 text-white hover:bg-[var(--brand-hover)]"
                    >
                      <RotateCcw className="h-3 w-3" />
                      恢复
                    </button>
                    <button
                      type="button"
                      onClick={() =>
                        void wakerApi.purgeTrashDocument(doc.id).then(() => {
                          notify('文档已永久清除');
                          void queryClient.invalidateQueries({ queryKey: ['trash-documents'] });
                        })
                      }
                      className="rounded-lg border border-rose-500/30 px-3 py-1 text-rose-600 hover:bg-rose-500/10"
                    >
                      彻底删除
                    </button>
                  </div>
                </div>
              ))}
            </div>
          )}
        </section>
      ) : (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-3">
          {/* 左侧：创建与项目列表 */}
          <div className="space-y-4">
            <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-2.5 text-xs">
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
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4">
                  <div className="flex flex-wrap items-start justify-between gap-3 border-b border-[var(--border-subtle)] pb-3">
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
                    <div className="flex gap-2 text-xs">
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

                  {/* Project Instructions */}
                  <div className="space-y-2 text-xs">
                    <div className="flex items-center justify-between">
                      <span className="font-semibold">项目全局指令 (Project Context Instructions)</span>
                      {instDraft !== null && (
                        <button
                          type="button"
                          onClick={() => void handleSaveInstructions()}
                          className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 font-medium text-white"
                        >
                          <Save className="h-3 w-3" />
                          保存指令
                        </button>
                      )}
                    </div>
                    <textarea
                      rows={3}
                      value={instDraft ?? activeProject.instructions}
                      onChange={(e) => setInstDraft(e.target.value)}
                      placeholder="填写该项目的背景规范、术语定义或执行约束..."
                      className="w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 outline-none focus:border-[var(--brand)]"
                    />
                  </div>
                </section>

                {/* 书架文档管理 */}
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
                  <div className="flex items-center justify-between">
                    <h3 className="text-sm font-semibold">书架知识文档 ({documents.length})</h3>
                    <label className="inline-flex cursor-pointer items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)]">
                      <Upload className="h-3.5 w-3.5" />
                      上传文档
                      <input type="file" className="hidden" onChange={(e) => void handleUploadDoc(e)} />
                    </label>
                  </div>
                  {documents.length === 0 ? (
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-4 text-[var(--text-muted)]">
                      暂无文档，支持上传 TXT/MD/PDF/代码文件（支持 SHA-256 去重与沙箱安全预览）。
                    </div>
                  ) : (
                    <div className="space-y-2">
                      {documents.map((doc) => (
                        <div
                          key={doc.id}
                          className="flex items-center justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3.5 py-2.5"
                        >
                          <div className="min-w-0 flex-1">
                            <a
                              href={`/api/projects/${encodeURIComponent(activeProject.id)}/documents/${encodeURIComponent(doc.id)}/content`}
                              target="_blank"
                              rel="noopener noreferrer"
                              className="inline-flex items-center gap-1.5 font-semibold hover:text-[var(--brand)]"
                            >
                              <FileText className="h-3.5 w-3.5" />
                              <span className="truncate">{doc.name}</span>
                            </a>
                            <div className="font-mono-num text-[10px] text-[var(--text-muted)]">
                              {formatBytes(doc.size_bytes)} · {doc.mime_type} · {formatTime(doc.created_at)}
                            </div>
                          </div>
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
                                })
                            }
                            className="rounded p-1.5 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-600"
                            title="移入回收站"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                          </button>
                        </div>
                      ))}
                    </div>
                  )}
                </section>

                {/* 项目长期记忆 */}
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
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
                            notify(activeProject.memory_enabled ? '已关闭项目记忆' : '已开启项目记忆');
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
                                void wakerApi
                                  .promoteFactToInstructions(activeProject.id, m.id)
                                  .then(() => {
                                    setInstDraft(null);
                                    notify('记忆已晋升并追加到项目 Instructions');
                                    void queryClient.invalidateQueries({ queryKey: ['projects'] });
                                    void queryClient.invalidateQueries({
                                      queryKey: ['project-memories', activeProject.id],
                                    });
                                  })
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
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-2.5 text-xs">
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
