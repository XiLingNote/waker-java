import { useEffect, useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  ArrowDownToLine,
  Check,
  CheckCircle2,
  Clock,
  Copy,
  Download,
  FileText,
  Layers,
  Loader2,
  Pause,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  Sparkles,
  Square,
  Trash2,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { MarkdownView } from './MarkdownView';
import { formatTime } from './StatusBadge';
import { useToast } from './ToastProvider';
import {
  SUBAGENT_BATCH_PRESETS,
  computeBatchProgress,
  getBatchStatusMeta,
} from '../utils/researchAdvancedHelpers';
import type {
  DigitalEmployee,
  ModelInfo,
  SubagentBatchItem,
  SubagentBatchSummary,
} from '../types/waker';

export interface SubagentBatchDrawerProps {
  open: boolean;
  threadId: string;
  employees: readonly DigitalEmployee[];
  models: readonly ModelInfo[];
  onInsertConclusion?: (text: string) => void;
  onClose: () => void;
}

interface DraftBatchItemRow {
  localId: string;
  item_key: string;
  role_name: string;
  model_name: string;
  prompt: string;
  depends_on: string[];
}

function createEmptyRow(index: number, defaultRole = 'research-analyst'): DraftBatchItemRow {
  return {
    localId: `row-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
    item_key: `task-${index}`,
    role_name: defaultRole,
    model_name: '',
    prompt: '',
    depends_on: [],
  };
}

export function SubagentBatchDrawer({
  open,
  threadId,
  employees,
  models,
  onInsertConclusion,
  onClose,
}: SubagentBatchDrawerProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [creatingMode, setCreatingMode] = useState(false);
  const [selectedBatchId, setSelectedBatchId] = useState<string | null>(null);
  const [reportItem, setReportItem] = useState<SubagentBatchItem | null>(null);
  const [actionBusyId, setActionBusyId] = useState<string | null>(null);
  const [copiedReport, setCopiedReport] = useState(false);

  // 新建表单状态
  const [title, setTitle] = useState('');
  const [maxConcurrency, setMaxConcurrency] = useState(3);
  const [draftRows, setDraftRows] = useState<DraftBatchItemRow[]>(() => [
    createEmptyRow(1),
    createEmptyRow(2),
  ]);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    setSelectedBatchId(null);
    setReportItem(null);
    setCreatingMode(false);
  }, [threadId]);

  const {
    data: batches = [],
    isLoading: loadingBatches,
    refetch: refetchBatches,
  } = useQuery({
    queryKey: ['subagent-batches', threadId],
    queryFn: () => wakerApi.listSubagentBatches(threadId),
    enabled: open && Boolean(threadId),
    refetchInterval: (query) => {
      const list = (query.state.data ?? []) as SubagentBatchSummary[];
      const hasActive = list.some((b) => b.status === 'running' || b.status === 'pending');
      return hasActive ? 2500 : false;
    },
  });

  // 默认选中最新一条批次
  useEffect(() => {
    if (!open || creatingMode) return;
    if (!selectedBatchId && batches.length > 0) {
      setSelectedBatchId(batches[0]!.id);
    } else if (selectedBatchId && batches.length > 0 && !batches.some((b) => b.id === selectedBatchId)) {
      setSelectedBatchId(batches[0]!.id);
    }
  }, [batches, creatingMode, open, selectedBatchId]);

  const {
    data: batchDetail,
    isLoading: loadingDetail,
    refetch: refetchDetail,
  } = useQuery({
    queryKey: ['subagent-batch-detail', threadId, selectedBatchId],
    queryFn: () => wakerApi.getSubagentBatch(threadId, selectedBatchId!),
    enabled: open && Boolean(threadId) && Boolean(selectedBatchId) && !creatingMode,
    refetchInterval: (query) => {
      const detail = query.state.data;
      if (detail && (detail.status === 'running' || detail.status === 'pending')) {
        return 2000;
      }
      return false;
    },
  });

  const employeeOptions = useMemo(() => {
    if (employees.length > 0) {
      return employees.map((e) => ({ id: e.employee_id, label: `${e.name} (${e.employee_id})` }));
    }
    return [
      { id: 'research-analyst', label: '研究分析师 (research-analyst)' },
      { id: 'general-assistant', label: '通用助手 (general-assistant)' },
    ];
  }, [employees]);

  if (!open) {
    return null;
  }

  const invalidateAll = () => {
    void queryClient.invalidateQueries({ queryKey: ['subagent-batches', threadId] });
    if (selectedBatchId) {
      void queryClient.invalidateQueries({
        queryKey: ['subagent-batch-detail', threadId, selectedBatchId],
      });
    }
  };

  const handleApplyPreset = (presetId: string) => {
    const preset = SUBAGENT_BATCH_PRESETS.find((p) => p.id === presetId);
    if (!preset) return;
    setTitle(preset.title);
    setMaxConcurrency(preset.maxConcurrency);
    setDraftRows(
      preset.items.map((item, idx) => ({
        localId: `preset-${idx}-${Date.now()}`,
        item_key: item.item_key,
        role_name: item.role_name,
        model_name: '',
        prompt: item.prompt,
        depends_on: [...item.depends_on],
      })),
    );
    notify(`已载入「${preset.label}」批处理模板`, 'info');
  };

  const handleCreateBatch = async () => {
    const validItems = draftRows
      .map((r) => ({
        item_key: r.item_key.trim(),
        role_name: r.role_name.trim() || 'general-assistant',
        model_name: r.model_name.trim() || undefined,
        prompt: r.prompt.trim(),
        depends_on: r.depends_on.filter(Boolean),
      }))
      .filter((r) => Boolean(r.prompt));

    if (validItems.length === 0) {
      notify('请至少填写 1 条子任务提示词', 'error');
      return;
    }

    setSubmitting(true);
    try {
      const created = await wakerApi.createSubagentBatch(threadId, {
        title: title.trim() || undefined,
        max_concurrency: maxConcurrency,
        items: validItems,
      });
      notify(`批处理已启动（共 ${created.total_items} 个并行子任务）`);
      setCreatingMode(false);
      setSelectedBatchId(created.id);
      setTitle('');
      setDraftRows([createEmptyRow(1), createEmptyRow(2)]);
      invalidateAll();
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建批处理失败', 'error');
    } finally {
      setSubmitting(false);
    }
  };

  const runBatchAction = async (
    key: string,
    fn: () => Promise<unknown>,
    successMsg: string,
  ) => {
    setActionBusyId(key);
    try {
      await fn();
      notify(successMsg);
      invalidateAll();
    } catch (err) {
      notify(err instanceof Error ? err.message : '批处理操作失败', 'error');
    } finally {
      setActionBusyId(null);
    }
  };

  const handleExportJsonl = async (batchId: string) => {
    setActionBusyId(`export:${batchId}`);
    try {
      await wakerApi.downloadSubagentBatchJsonl(threadId, batchId);
      notify(`已导出批次 JSONL 文件`);
    } catch (err) {
      notify(err instanceof Error ? err.message : '导出 JSONL 失败', 'error');
    } finally {
      setActionBusyId(null);
    }
  };

  const handleCopyReport = async (text: string) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopiedReport(true);
      notify('已复制子任务报告');
      window.setTimeout(() => setCopiedReport(false), 1600);
    } catch {
      notify('复制失败', 'error');
    }
  };

  return (
    <>
      <aside
        aria-label="Subagent 批处理面板"
        className="flex w-[440px] max-w-[95vw] shrink-0 flex-col border-l border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-xl"
      >
        {/* 顶栏 */}
        <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] px-3.5 py-2.5">
          <div className="flex items-center gap-1.5 text-xs font-semibold text-[var(--text-primary)]">
            <Layers className="h-4 w-4 text-[var(--brand)]" />
            <span>Subagent 批处理</span>
            <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] font-normal text-[var(--text-muted)]">
              {batches.length}
            </span>
          </div>
          <div className="flex items-center gap-1">
            <button
              type="button"
              onClick={() => setCreatingMode((v) => !v)}
              className={`inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11px] font-medium transition ${
                creatingMode
                  ? 'border border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)]'
                  : 'bg-[var(--brand)] text-white hover:bg-[var(--brand-hover)]'
              }`}
            >
              {creatingMode ? (
                <span>返回列表</span>
              ) : (
                <>
                  <Plus className="h-3.5 w-3.5" />
                  <span>新建批处理</span>
                </>
              )}
            </button>
            <button
              type="button"
              onClick={() => {
                void refetchBatches();
                if (selectedBatchId) void refetchDetail();
              }}
              className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
              title="刷新批次状态"
            >
              <RefreshCw className="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              onClick={onClose}
              className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
              title="关闭批处理面板"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>

        {/* 主体区域 */}
        <div className="min-h-0 flex-1 overflow-y-auto p-3">
          {creatingMode ? (
            <div className="space-y-3 text-xs">
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-2.5">
                <span className="font-medium text-[var(--text-secondary)]">快速套用预设 DAG</span>
                {SUBAGENT_BATCH_PRESETS.map((preset) => (
                  <button
                    key={preset.id}
                    type="button"
                    onClick={() => handleApplyPreset(preset.id)}
                    className="inline-flex items-center gap-1 rounded-lg border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-2 py-1 text-[11px] font-medium text-[var(--brand)] hover:opacity-90"
                  >
                    <Sparkles className="h-3 w-3" />
                    <span>{preset.label}</span>
                  </button>
                ))}
              </div>

              <div className="grid grid-cols-3 gap-2">
                <div className="col-span-2">
                  <label className="mb-1 block text-[11px] font-medium text-[var(--text-secondary)]">
                    批次标题
                  </label>
                  <input
                    type="text"
                    value={title}
                    onChange={(e) => setTitle(e.target.value)}
                    placeholder="如：Q4 竞品多维并行研究"
                    className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-xs outline-none focus:border-[var(--brand)]"
                  />
                </div>
                <div>
                  <label className="mb-1 block text-[11px] font-medium text-[var(--text-secondary)]">
                    并发度 (1-8)
                  </label>
                  <input
                    type="number"
                    min={1}
                    max={8}
                    value={maxConcurrency}
                    onChange={(e) =>
                      setMaxConcurrency(Math.max(1, Math.min(8, Number(e.target.value) || 1)))
                    }
                    className="font-mono-num w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-xs outline-none focus:border-[var(--brand)]"
                  />
                </div>
              </div>

              <div className="space-y-2">
                <div className="flex items-center justify-between">
                  <span className="text-[11px] font-semibold text-[var(--text-secondary)]">
                    子任务条目 ({draftRows.length})
                  </span>
                  <button
                    type="button"
                    onClick={() =>
                      setDraftRows((prev) => [...prev, createEmptyRow(prev.length + 1)])
                    }
                    className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2 py-0.5 text-[11px] text-[var(--brand)] hover:bg-[var(--brand-soft)]"
                  >
                    <Plus className="h-3 w-3" />
                    <span>添加子任务</span>
                  </button>
                </div>

                {draftRows.map((row, idx) => {
                  const otherKeys = draftRows
                    .filter((other) => other.localId !== row.localId && other.item_key.trim())
                    .map((other) => other.item_key.trim());
                  return (
                    <div
                      key={row.localId}
                      className="space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-2.5"
                    >
                      <div className="flex items-center gap-1.5">
                        <input
                          type="text"
                          value={row.item_key}
                          onChange={(e) =>
                            setDraftRows((prev) =>
                              prev.map((r) =>
                                r.localId === row.localId ? { ...r, item_key: e.target.value } : r,
                              ),
                            )
                          }
                          placeholder={`task-${idx + 1}`}
                          className="font-mono-num w-28 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] outline-none focus:border-[var(--brand)]"
                          title="子任务唯一标识（供下游 depends_on 引用）"
                        />
                        <select
                          value={row.role_name}
                          onChange={(e) =>
                            setDraftRows((prev) =>
                              prev.map((r) =>
                                r.localId === row.localId ? { ...r, role_name: e.target.value } : r,
                              ),
                            )
                          }
                          className="min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] outline-none focus:border-[var(--brand)]"
                        >
                          {employeeOptions.map((opt) => (
                            <option key={opt.id} value={opt.id}>
                              {opt.label}
                            </option>
                          ))}
                        </select>
                        {draftRows.length > 1 && (
                          <button
                            type="button"
                            onClick={() =>
                              setDraftRows((prev) => prev.filter((r) => r.localId !== row.localId))
                            }
                            className="rounded p-1 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-500"
                            title="删除该子任务"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                          </button>
                        )}
                      </div>

                      {models.length > 0 && (
                        <select
                          value={row.model_name}
                          onChange={(e) =>
                            setDraftRows((prev) =>
                              prev.map((r) =>
                                r.localId === row.localId
                                  ? { ...r, model_name: e.target.value }
                                  : r,
                              ),
                            )
                          }
                          className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] text-[var(--text-secondary)] outline-none focus:border-[var(--brand)]"
                        >
                          <option value="">跟随默认模型</option>
                          {models.map((m) => (
                            <option key={m.name} value={m.name}>
                              {m.display_name || m.name}
                            </option>
                          ))}
                        </select>
                      )}

                      <textarea
                        rows={2}
                        value={row.prompt}
                        onChange={(e) =>
                          setDraftRows((prev) =>
                            prev.map((r) =>
                              r.localId === row.localId ? { ...r, prompt: e.target.value } : r,
                            ),
                          )
                        }
                        placeholder="输入该子智能体的研究任务提示词..."
                        className="w-full resize-y rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2 text-xs outline-none focus:border-[var(--brand)]"
                      />

                      {otherKeys.length > 0 && (
                        <div className="flex flex-wrap items-center gap-1 text-[10px]">
                          <span className="text-[var(--text-muted)]">依赖前置：</span>
                          {otherKeys.map((depKey) => {
                            const checked = row.depends_on.includes(depKey);
                            return (
                              <button
                                key={depKey}
                                type="button"
                                onClick={() =>
                                  setDraftRows((prev) =>
                                    prev.map((r) => {
                                      if (r.localId !== row.localId) return r;
                                      const nextDeps = checked
                                        ? r.depends_on.filter((d) => d !== depKey)
                                        : [...r.depends_on, depKey];
                                      return { ...r, depends_on: nextDeps };
                                    }),
                                  )
                                }
                                className={`font-mono-num rounded-md border px-1.5 py-0.5 transition ${
                                  checked
                                    ? 'border-[var(--brand)] bg-[var(--brand-soft)] font-semibold text-[var(--brand)]'
                                    : 'border-[var(--border-subtle)] text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]'
                                }`}
                              >
                                {depKey}
                              </button>
                            );
                          })}
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>

              <div className="flex justify-end gap-2 pt-1">
                <button
                  type="button"
                  onClick={() => setCreatingMode(false)}
                  className="rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 text-xs text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
                >
                  取消
                </button>
                <button
                  type="button"
                  disabled={submitting}
                  onClick={() => void handleCreateBatch()}
                  className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-1.5 text-xs font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                >
                  {submitting ? (
                    <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <Play className="h-3.5 w-3.5" />
                  )}
                  <span>启动虚拟线程批处理</span>
                </button>
              </div>
            </div>
          ) : loadingBatches ? (
            <div className="flex items-center justify-center gap-2 py-10 text-xs text-[var(--text-muted)]">
              <Loader2 className="h-4 w-4 animate-spin text-[var(--brand)]" />
              <span>正在加载当前线程批处理记录...</span>
            </div>
          ) : batches.length === 0 ? (
            <div className="mt-6 rounded-xl border border-dashed border-[var(--border-strong)] bg-[var(--bg-canvas)] p-5 text-center text-xs text-[var(--text-muted)]">
              <Layers className="mx-auto mb-2 h-7 w-7 text-[var(--brand)] opacity-80" />
              <div className="font-semibold text-[var(--text-secondary)]">暂无子智能体批处理任务</div>
              <p className="mt-1 text-[11px] leading-relaxed">
                将复杂研究拆解为多个子任务并在后端 JDK 21 虚拟线程中并行执行，支持 DAG 依赖、暂停恢复、单条重试与 JSONL 导出。
              </p>
              <button
                type="button"
                onClick={() => setCreatingMode(true)}
                className="mt-3 inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 text-xs font-medium text-white hover:bg-[var(--brand-hover)]"
              >
                <Plus className="h-3.5 w-3.5" />
                <span>新建批量研究任务</span>
              </button>
            </div>
          ) : (
            <div className="space-y-3">
              {/* 批次列表卡片 */}
              <div className="space-y-2">
                {batches.map((batch) => {
                  const progress = computeBatchProgress(batch);
                  const meta = getBatchStatusMeta(batch.status);
                  const isSelected = selectedBatchId === batch.id;
                  return (
                    <div
                      key={batch.id}
                      onClick={() => setSelectedBatchId(batch.id)}
                      className={`cursor-pointer rounded-xl border p-3 text-xs transition ${
                        isSelected
                          ? 'border-[var(--brand)] bg-[var(--brand-soft)]/25 shadow-xs'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] hover:border-[var(--border-strong)]'
                      }`}
                    >
                      <div className="flex items-start justify-between gap-2">
                        <div className="min-w-0">
                          <div className="truncate font-semibold text-[var(--text-primary)]">
                            {batch.title}
                          </div>
                          <div className="font-mono-num mt-0.5 text-[10px] text-[var(--text-muted)]">
                            {formatTime(batch.created_at)} · 并发 {batch.max_concurrency}
                          </div>
                        </div>
                        <span
                          className={`shrink-0 rounded-full border px-2 py-0.5 text-[10px] font-medium ${meta.toneClass}`}
                        >
                          {meta.label}
                        </span>
                      </div>

                      {/* 进度条 completed/total */}
                      <div className="mt-2.5">
                        <div className="mb-1 flex items-center justify-between text-[10px] text-[var(--text-muted)]">
                          <span className="font-mono-num">
                            完成 {batch.completed_items} / {batch.total_items}
                            {batch.failed_items > 0 && (
                              <span className="ml-1.5 text-rose-500">
                                失败 {batch.failed_items}
                              </span>
                            )}
                            {batch.running_items > 0 && (
                              <span className="ml-1.5 text-sky-500">
                                运行 {batch.running_items}
                              </span>
                            )}
                          </span>
                          <span className="font-mono-num font-semibold text-[var(--text-secondary)]">
                            {progress.percent}%
                          </span>
                        </div>
                        <div className="h-1.5 w-full overflow-hidden rounded-full bg-[var(--bg-subtle)]">
                          <div
                            className={`h-full rounded-full transition-all ${
                              batch.failed_items > 0
                                ? 'bg-amber-500'
                                : batch.status === 'completed'
                                  ? 'bg-emerald-500'
                                  : 'bg-[var(--brand)]'
                            }`}
                            style={{ width: `${Math.max(progress.isActive ? 6 : 0, progress.percent)}%` }}
                          />
                        </div>
                      </div>

                      {/* 批次控制按钮 */}
                      <div
                        className="mt-2.5 flex flex-wrap items-center gap-1.5"
                        onClick={(e) => e.stopPropagation()}
                      >
                        {(batch.status === 'running' || batch.status === 'pending') && (
                          <button
                            type="button"
                            disabled={actionBusyId === `pause:${batch.id}`}
                            onClick={() =>
                              void runBatchAction(
                                `pause:${batch.id}`,
                                () => wakerApi.pauseSubagentBatch(threadId, batch.id),
                                '已暂停批处理派发',
                              )
                            }
                            className="inline-flex items-center gap-1 rounded-lg border border-amber-500/35 bg-amber-500/10 px-2 py-0.5 text-[10px] font-medium text-amber-700 hover:bg-amber-500/20 dark:text-amber-300"
                          >
                            <Pause className="h-3 w-3" />
                            <span>暂停</span>
                          </button>
                        )}
                        {batch.status === 'paused' && (
                          <button
                            type="button"
                            disabled={actionBusyId === `resume:${batch.id}`}
                            onClick={() =>
                              void runBatchAction(
                                `resume:${batch.id}`,
                                () => wakerApi.resumeSubagentBatch(threadId, batch.id),
                                '已恢复批处理执行',
                              )
                            }
                            className="inline-flex items-center gap-1 rounded-lg border border-emerald-500/35 bg-emerald-500/10 px-2 py-0.5 text-[10px] font-medium text-emerald-700 hover:bg-emerald-500/20 dark:text-emerald-300"
                          >
                            <Play className="h-3 w-3" />
                            <span>继续</span>
                          </button>
                        )}
                        {(batch.status === 'running' ||
                          batch.status === 'pending' ||
                          batch.status === 'paused') && (
                          <button
                            type="button"
                            disabled={actionBusyId === `cancel:${batch.id}`}
                            onClick={() =>
                              void runBatchAction(
                                `cancel:${batch.id}`,
                                () => wakerApi.cancelSubagentBatch(threadId, batch.id),
                                '已取消该批处理任务',
                              )
                            }
                            className="inline-flex items-center gap-1 rounded-lg border border-rose-500/35 bg-rose-500/10 px-2 py-0.5 text-[10px] font-medium text-rose-600 hover:bg-rose-500/20 dark:text-rose-300"
                          >
                            <Square className="h-2.5 w-2.5 fill-current" />
                            <span>取消</span>
                          </button>
                        )}
                        <button
                          type="button"
                          disabled={actionBusyId === `export:${batch.id}`}
                          onClick={() => void handleExportJsonl(batch.id)}
                          className="ml-auto inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[10px] font-medium text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                        >
                          <Download className="h-3 w-3" />
                          <span>导出 JSONL</span>
                        </button>
                      </div>
                    </div>
                  );
                })}
              </div>

              {/* 选中批次条目明细 */}
              {selectedBatchId && (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3">
                  <div className="mb-2 flex items-center justify-between text-xs font-semibold text-[var(--text-primary)]">
                    <span>子任务条目详情</span>
                    {loadingDetail && <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--brand)]" />}
                  </div>

                  {!batchDetail ? (
                    <div className="py-4 text-center text-[11px] text-[var(--text-muted)]">
                      正在读取条目明细...
                    </div>
                  ) : (
                    <div className="space-y-2">
                      {batchDetail.items.map((item) => {
                        const statusMeta = getBatchStatusMeta(item.status);
                        const canRetry = item.status === 'failed' || item.status === 'cancelled';
                        return (
                          <div
                            key={item.id}
                            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 text-xs"
                          >
                            <div className="flex items-center justify-between gap-2">
                              <div className="flex min-w-0 items-center gap-1.5">
                                {item.status === 'completed' ? (
                                  <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-emerald-500" />
                                ) : item.status === 'running' ? (
                                  <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin text-sky-500" />
                                ) : item.status === 'failed' ? (
                                  <AlertCircle className="h-3.5 w-3.5 shrink-0 text-rose-500" />
                                ) : (
                                  <Clock className="h-3.5 w-3.5 shrink-0 text-[var(--text-muted)]" />
                                )}
                                <span className="font-mono-num truncate font-semibold text-[var(--text-primary)]">
                                  {item.item_key}
                                </span>
                                <span className="truncate rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                                  {item.role_name}
                                </span>
                              </div>
                              <span
                                className={`shrink-0 rounded-full border px-1.5 py-0.5 text-[10px] ${statusMeta.toneClass}`}
                              >
                                {statusMeta.label}
                              </span>
                            </div>

                            {item.depends_on.length > 0 && (
                              <div className="font-mono-num mt-1 text-[10px] text-[var(--text-muted)]">
                                依赖：{item.depends_on.join(', ')}
                              </div>
                            )}

                            <p className="mt-1 line-clamp-2 text-[11px] text-[var(--text-secondary)]">
                              {item.prompt}
                            </p>

                            {item.error_message && (
                              <div className="mt-1.5 rounded-lg border border-rose-500/30 bg-rose-500/8 px-2 py-1 text-[10px] text-rose-600 dark:text-rose-300">
                                {item.error_message}
                              </div>
                            )}

                            {item.result_summary && (
                              <div className="mt-1.5 line-clamp-2 rounded-lg bg-[var(--bg-canvas)] px-2 py-1.5 text-[11px] text-[var(--text-secondary)]">
                                {item.result_summary}
                              </div>
                            )}

                            <div className="mt-2 flex items-center justify-end gap-1.5">
                              {item.result_summary && (
                                <button
                                  type="button"
                                  onClick={() => setReportItem(item)}
                                  className="inline-flex items-center gap-1 rounded-md border border-[var(--border-subtle)] px-2 py-0.5 text-[10px] font-medium text-[var(--brand)] hover:border-[var(--brand)] hover:bg-[var(--brand-soft)]"
                                >
                                  <FileText className="h-3 w-3" />
                                  <span>查看报告</span>
                                </button>
                              )}
                              {canRetry && (
                                <button
                                  type="button"
                                  disabled={actionBusyId === `retry:${item.id}`}
                                  onClick={() =>
                                    void runBatchAction(
                                      `retry:${item.id}`,
                                      () =>
                                        wakerApi.retrySubagentBatchItem(
                                          threadId,
                                          batchDetail.id,
                                          item.id,
                                        ),
                                      `已重新排队执行子任务 ${item.item_key}`,
                                    )
                                  }
                                  className="inline-flex items-center gap-1 rounded-md border border-amber-500/40 bg-amber-500/10 px-2 py-0.5 text-[10px] font-medium text-amber-700 hover:bg-amber-500/20 dark:text-amber-300"
                                >
                                  <RotateCcw className="h-3 w-3" />
                                  <span>重试</span>
                                </button>
                              )}
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      </aside>

      {/* 子任务结果报告详情弹窗 */}
      {reportItem && (
        <div
          role="dialog"
          aria-modal="true"
          aria-label={`子任务报告 - ${reportItem.item_key}`}
          className="fixed inset-0 z-50 flex items-center justify-center bg-black/50 p-4 backdrop-blur-xs"
          onClick={() => setReportItem(null)}
        >
          <div
            className="flex max-h-[82vh] w-full max-w-2xl flex-col overflow-hidden rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] px-4 py-3">
              <div className="min-w-0">
                <div className="flex items-center gap-2 text-sm font-semibold">
                  <FileText className="h-4 w-4 text-[var(--brand)]" />
                  <span className="font-mono-num truncate">{reportItem.item_key}</span>
                  <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[11px] font-normal text-[var(--text-muted)]">
                    {reportItem.role_name}
                  </span>
                </div>
                <div className="mt-0.5 truncate text-[11px] text-[var(--text-muted)]">
                  {reportItem.prompt}
                </div>
              </div>
              <button
                type="button"
                onClick={() => setReportItem(null)}
                className="rounded-lg p-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
              >
                <X className="h-4 w-4" />
              </button>
            </div>
            <div className="min-h-0 flex-1 overflow-y-auto px-5 py-4 text-sm">
              <MarkdownView content={reportItem.result_summary || '（暂无输出内容）'} />
            </div>
            <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] px-4 py-2.5 text-xs">
              <button
                type="button"
                onClick={() => void handleCopyReport(reportItem.result_summary)}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
              >
                {copiedReport ? (
                  <>
                    <Check className="h-3.5 w-3.5 text-emerald-500" />
                    <span>已复制</span>
                  </>
                ) : (
                  <>
                    <Copy className="h-3.5 w-3.5" />
                    <span>复制报告</span>
                  </>
                )}
              </button>
              {onInsertConclusion && (
                <button
                  type="button"
                  onClick={() => {
                    onInsertConclusion(
                      `[子任务 ${reportItem.item_key} 结论]\n${reportItem.result_summary}`,
                    );
                    setReportItem(null);
                  }}
                  className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)]"
                >
                  <ArrowDownToLine className="h-3.5 w-3.5" />
                  <span>插入主输入框</span>
                </button>
              )}
            </div>
          </div>
        </div>
      )}
    </>
  );
}
