import { useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ChevronDown,
  ChevronRight,
  Clock,
  ExternalLink,
  Link2,
  Pause,
  Play,
  Plus,
  RefreshCw,
  Trash2,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { StatusBadge, formatTime } from './StatusBadge';
import { useToast } from './ToastProvider';

export interface ScheduledTasksPanelProps {
  defaultThreadId?: string;
  onOpenThread?: (threadId: string) => void;
}

export function defaultOnceDateTimeLocal(nowMs = Date.now()): string {
  const dt = new Date(nowMs + 10 * 60 * 1000);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${dt.getFullYear()}-${pad(dt.getMonth() + 1)}-${pad(dt.getDate())}T${pad(dt.getHours())}:${pad(dt.getMinutes())}`;
}

export function toIsoRunAt(dateTimeLocal: string): string | null {
  const trimmed = dateTimeLocal.trim();
  if (!trimmed) return null;
  const parsed = new Date(trimmed);
  if (Number.isNaN(parsed.getTime())) return null;
  return parsed.toISOString();
}

export function ScheduledTasksPanel({
  defaultThreadId,
  onOpenThread,
}: ScheduledTasksPanelProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const localTz = useMemo(
    () => Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC',
    [],
  );

  // 创建表单状态
  const [taskName, setTaskName] = useState('');
  const [taskType, setTaskType] = useState<'cron' | 'once'>('cron');
  const [taskCron, setTaskCron] = useState('0 0 9 * * *');
  const [taskRunAt, setTaskRunAt] = useState(() => defaultOnceDateTimeLocal());
  const [taskTimezone, setTaskTimezone] = useState(localTz);
  const [taskThreadId, setTaskThreadId] = useState('');
  const [taskPrompt, setTaskPrompt] = useState('');
  const [taskStopCond, setTaskStopCond] = useState('');
  const [cronPreview, setCronPreview] = useState<string[]>([]);
  const [normalizedCron, setNormalizedCron] = useState('');
  const [previewingCron, setPreviewingCron] = useState(false);
  const [submitting, setSubmitting] = useState(false);

  // 列表与运行历史状态
  const [expandedTaskId, setExpandedTaskId] = useState('');
  const [triggeringId, setTriggeringId] = useState<string | null>(null);

  const {
    data: tasks = [],
    isFetching: fetchingTasks,
    refetch: refetchTasks,
  } = useQuery({
    queryKey: ['scheduled-tasks'],
    queryFn: wakerApi.listScheduledTasks,
  });

  const activeTaskId = expandedTaskId || tasks[0]?.id || '';
  const activeTask = useMemo(
    () => tasks.find((t) => t.id === activeTaskId),
    [tasks, activeTaskId],
  );

  const {
    data: taskRuns = [],
    isFetching: fetchingRuns,
    refetch: refetchRuns,
  } = useQuery({
    queryKey: ['scheduled-task-runs', activeTaskId],
    queryFn: () => wakerApi.listScheduledTaskRuns(activeTaskId, 20),
    enabled: Boolean(activeTaskId),
  });

  const handlePreviewCron = async () => {
    if (!taskCron.trim()) {
      notify('请先填写 Cron 表达式', 'error');
      return;
    }
    setPreviewingCron(true);
    try {
      const res = await wakerApi.previewCron(taskCron.trim(), taskTimezone.trim() || 'UTC');
      setCronPreview(res.next_runs ?? []);
      setNormalizedCron(res.cron_expression || taskCron.trim());
    } catch (err) {
      setCronPreview([]);
      setNormalizedCron('');
      notify(err instanceof Error ? err.message : 'Cron 表达式解析失败', 'error');
    } finally {
      setPreviewingCron(false);
    }
  };

  const handleCreateTask = async () => {
    if (!taskName.trim() || !taskPrompt.trim()) {
      notify('请填写任务名称与执行提示词', 'error');
      return;
    }
    let isoRunAt: string | undefined;
    if (taskType === 'once') {
      const converted = toIsoRunAt(taskRunAt);
      if (!converted) {
        notify('请选择有效的单次执行时间', 'error');
        return;
      }
      isoRunAt = converted;
    } else if (!taskCron.trim()) {
      notify('请填写 Cron 表达式', 'error');
      return;
    }

    setSubmitting(true);
    try {
      const created = await wakerApi.createScheduledTask({
        name: taskName.trim(),
        thread_id: taskThreadId.trim() || undefined,
        schedule_type: taskType,
        cron_expression: taskType === 'cron' ? taskCron.trim() : '',
        run_at: isoRunAt,
        timezone: taskTimezone.trim() || localTz,
        prompt: taskPrompt.trim(),
        stop_condition: taskStopCond.trim() || undefined,
      });
      setTaskName('');
      setTaskPrompt('');
      setTaskStopCond('');
      setCronPreview([]);
      setNormalizedCron('');
      if (taskType === 'once') {
        setTaskRunAt(defaultOnceDateTimeLocal());
      }
      setExpandedTaskId(created.id);
      notify(`定时任务已创建：${created.name}`);
      void queryClient.invalidateQueries({ queryKey: ['scheduled-tasks'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建定时任务失败', 'error');
    } finally {
      setSubmitting(false);
    }
  };

  const handleTrigger = async (taskId: string) => {
    setTriggeringId(taskId);
    try {
      const run = await wakerApi.triggerScheduledTask(taskId);
      setExpandedTaskId(taskId);
      notify(`已手动触发一次运行（状态：${run.status}）`);
      void queryClient.invalidateQueries({ queryKey: ['scheduled-tasks'] });
      void queryClient.invalidateQueries({ queryKey: ['scheduled-task-runs', taskId] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '手动触发失败', 'error');
    } finally {
      setTriggeringId(null);
    }
  };

  return (
    <div className="space-y-6 text-xs">
      {/* 创建定时任务表单 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h3 className="flex items-center gap-2 text-sm font-semibold">
            <Clock className="h-4 w-4 text-[var(--brand)]" />
            创建定时巡检任务（支持 Cron 预览、Once 单次调度与 [STOP_SCHEDULE] 自动终止）
          </h3>
          <span className="font-mono-num text-[11px] text-[var(--text-muted)]">
            时区：{taskTimezone || localTz}
          </span>
        </div>

        <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2 lg:grid-cols-4">
          <input
            type="text"
            value={taskName}
            onChange={(e) => setTaskName(e.target.value)}
            placeholder="任务名称（如：每日晨会健康巡检）"
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          />
          <select
            value={taskType}
            onChange={(e) => {
              const nextType = e.target.value as 'cron' | 'once';
              setTaskType(nextType);
              if (nextType === 'once' && !taskRunAt) {
                setTaskRunAt(defaultOnceDateTimeLocal());
              }
              if (nextType === 'once') {
                setCronPreview([]);
                setNormalizedCron('');
              }
            }}
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          >
            <option value="cron">Cron 周期调度</option>
            <option value="once">Once 单次延迟</option>
          </select>

          {taskType === 'once' ? (
            <input
              type="datetime-local"
              required
              value={taskRunAt}
              onChange={(e) => setTaskRunAt(e.target.value)}
              aria-label="单次执行时间"
              className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
          ) : (
            <div className="flex gap-1.5">
              <input
                type="text"
                value={taskCron}
                onChange={(e) => setTaskCron(e.target.value)}
                placeholder="0 0 9 * * *"
                className="font-mono-num min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <button
                type="button"
                disabled={previewingCron}
                onClick={() => void handlePreviewCron()}
                className="shrink-0 rounded-lg border border-[var(--border-subtle)] px-2.5 hover:bg-[var(--bg-subtle)] disabled:opacity-50"
              >
                {previewingCron ? '解析中' : '预览'}
              </button>
            </div>
          )}

          <input
            type="text"
            value={taskTimezone}
            onChange={(e) => setTaskTimezone(e.target.value)}
            placeholder="时区（如 Asia/Shanghai 或 UTC）"
            className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          />
        </div>

        <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
          <div className="flex gap-1.5">
            <input
              type="text"
              value={taskThreadId}
              onChange={(e) => setTaskThreadId(e.target.value)}
              placeholder="关联线程 ID（可选，留空自动创建）"
              className="font-mono-num min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
            {defaultThreadId && (
              <button
                type="button"
                onClick={() => setTaskThreadId(defaultThreadId)}
                className="inline-flex shrink-0 items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 hover:bg-[var(--bg-subtle)]"
                title="绑定当前研究线程"
              >
                <Link2 className="h-3.5 w-3.5 text-[var(--brand)]" />
                绑定当前线程
              </button>
            )}
          </div>
          <input
            type="text"
            value={taskStopCond}
            onChange={(e) => setTaskStopCond(e.target.value)}
            placeholder="自动终止条件（可选，例如：连续 3 次无异常则停止）"
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          />
        </div>

        <textarea
          rows={2}
          value={taskPrompt}
          onChange={(e) => setTaskPrompt(e.target.value)}
          placeholder="调度触发时下发给数字员工的执行提示词..."
          className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 outline-none focus:border-[var(--brand)]"
        />

        {cronPreview.length > 0 && (
          <div className="rounded-xl border border-[var(--brand)]/25 bg-[var(--brand-soft)]/50 p-3 space-y-1">
            <div className="font-mono-num text-[11px] font-semibold text-[var(--brand)]">
              Cron 规范化：{normalizedCron || taskCron}（{taskTimezone || 'UTC'}）
            </div>
            <div className="font-mono-num text-[11px] text-[var(--text-secondary)]">
              未来 {cronPreview.length} 次触发窗口：{cronPreview.map((t) => formatTime(t)).join('  |  ')}
            </div>
          </div>
        )}

        <button
          type="button"
          disabled={submitting}
          onClick={() => void handleCreateTask()}
          className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
        >
          <Plus className="h-3.5 w-3.5" />
          {submitting ? '创建中...' : '创建定时任务'}
        </button>
      </section>

      {/* 任务列表与执行历史 */}
      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
          <div className="flex items-center justify-between">
            <h3 className="text-sm font-semibold">任务列表 ({tasks.length})</h3>
            <button
              type="button"
              onClick={() => void refetchTasks()}
              className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
            >
              <RefreshCw className={`h-3 w-3 ${fetchingTasks ? 'animate-spin' : ''}`} />
              刷新
            </button>
          </div>

          {tasks.length === 0 ? (
            <div className="rounded-xl border border-dashed border-[var(--border-subtle)] p-6 text-center text-[var(--text-muted)]">
              暂无定时任务，请在上方创建一个 Cron 周期任务或 Once 单次任务。
            </div>
          ) : (
            <div className="space-y-2.5">
              {tasks.map((t) => {
                const isSelected = activeTaskId === t.id;
                const isTriggering = triggeringId === t.id;
                return (
                  <div
                    key={t.id}
                    onClick={() => setExpandedTaskId(t.id)}
                    className={`cursor-pointer rounded-xl border p-3.5 transition ${
                      isSelected
                        ? 'border-[var(--brand)] bg-[var(--brand-soft)]/50'
                        : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] hover:border-[var(--brand)]/40'
                    }`}
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="flex items-center gap-1.5 min-w-0">
                        {isSelected ? (
                          <ChevronDown className="h-3.5 w-3.5 shrink-0 text-[var(--brand)]" />
                        ) : (
                          <ChevronRight className="h-3.5 w-3.5 shrink-0 text-[var(--text-muted)]" />
                        )}
                        <span className="truncate font-semibold">{t.name}</span>
                      </div>
                      <StatusBadge status={t.status} />
                    </div>

                    <div className="font-mono-num mt-1.5 space-y-0.5 text-[11px] text-[var(--text-muted)]">
                      <div>
                        {t.schedule_type} ·{' '}
                        {t.schedule_type === 'once'
                          ? `执行时间: ${formatTime(t.run_at)}`
                          : t.cron_expression}{' '}
                        ({t.timezone})
                      </div>
                      <div>
                        上次: {formatTime(t.last_run_at)} · 下次: {formatTime(t.next_run_at)}
                      </div>
                      {t.stop_condition && (
                        <div className="text-[10px] text-amber-600">
                          终止条件：{t.stop_condition}
                        </div>
                      )}
                    </div>

                    <p className="mt-1.5 line-clamp-2 text-[11px] text-[var(--text-secondary)]">
                      {t.prompt}
                    </p>

                    <div className="mt-2.5 flex flex-wrap items-center gap-1.5">
                      <button
                        type="button"
                        disabled={isTriggering}
                        onClick={(e) => {
                          e.stopPropagation();
                          void handleTrigger(t.id);
                        }}
                        className="inline-flex items-center gap-1 rounded bg-[var(--brand)] px-2.5 py-1 text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                      >
                        <Play className="h-3 w-3" />
                        {isTriggering ? '执行中' : '立即运行'}
                      </button>

                      {t.status === 'active' ? (
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            void wakerApi
                              .pauseScheduledTask(t.id)
                              .then(() => {
                                notify('任务已暂停');
                                void queryClient.invalidateQueries({
                                  queryKey: ['scheduled-tasks'],
                                });
                              })
                              .catch((err: Error) => notify(err.message, 'error'));
                          }}
                          className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
                        >
                          <Pause className="h-3 w-3" />
                          暂停
                        </button>
                      ) : (
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            void wakerApi
                              .resumeScheduledTask(t.id)
                              .then(() => {
                                notify('任务已恢复');
                                void queryClient.invalidateQueries({
                                  queryKey: ['scheduled-tasks'],
                                });
                              })
                              .catch((err: Error) => notify(err.message, 'error'));
                          }}
                          className="rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
                        >
                          恢复
                        </button>
                      )}

                      {t.thread_id && onOpenThread && (
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            if (t.thread_id) onOpenThread(t.thread_id);
                          }}
                          className="inline-flex items-center gap-1 rounded border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-2.5 py-1 text-[var(--brand)] hover:bg-[var(--brand)] hover:text-white"
                          title={`跳回关联线程 ${t.thread_id}`}
                        >
                          <ExternalLink className="h-3 w-3" />
                          关联线程
                        </button>
                      )}

                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          void wakerApi
                            .deleteScheduledTask(t.id)
                            .then(() => {
                              notify('任务已删除');
                              if (expandedTaskId === t.id) setExpandedTaskId('');
                              void queryClient.invalidateQueries({
                                queryKey: ['scheduled-tasks'],
                              });
                            })
                            .catch((err: Error) => notify(err.message, 'error'));
                        }}
                        className="inline-flex items-center gap-1 rounded border border-rose-500/30 px-2 py-1 text-rose-600 hover:bg-rose-500/10"
                      >
                        <Trash2 className="h-3 w-3" />
                        删除
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </section>

        {/* 运行历史详情 */}
        <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h3 className="text-sm font-semibold">
                运行历史详情 {activeTask ? `· ${activeTask.name}` : ''} ({taskRuns.length})
              </h3>
              {activeTask?.thread_id && (
                <div className="font-mono-num mt-0.5 text-[10px] text-[var(--text-muted)]">
                  关联线程：{activeTask.thread_id}
                </div>
              )}
            </div>
            <div className="flex items-center gap-1.5">
              {activeTask?.thread_id && onOpenThread && (
                <button
                  type="button"
                  onClick={() => {
                    if (activeTask.thread_id) onOpenThread(activeTask.thread_id);
                  }}
                  className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-2.5 py-1 font-medium text-white hover:bg-[var(--brand-hover)]"
                >
                  <ExternalLink className="h-3 w-3" />
                  跳回关联线程
                </button>
              )}
              {activeTaskId && (
                <button
                  type="button"
                  onClick={() => void refetchRuns()}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
                >
                  <RefreshCw className={`h-3 w-3 ${fetchingRuns ? 'animate-spin' : ''}`} />
                  刷新
                </button>
              )}
            </div>
          </div>

          {!activeTaskId ? (
            <div className="rounded-xl border border-dashed border-[var(--border-subtle)] p-6 text-center text-[var(--text-muted)]">
              请在左侧选择一个定时任务查看运行历史
            </div>
          ) : fetchingRuns && taskRuns.length === 0 ? (
            <div className="py-8 text-center text-[var(--text-muted)]">正在加载运行历史...</div>
          ) : taskRuns.length === 0 ? (
            <div className="rounded-xl border border-dashed border-[var(--border-subtle)] p-6 text-center text-[var(--text-muted)]">
              该任务尚未有执行记录，可点击左侧「立即运行」进行首次测试。
            </div>
          ) : (
            <div className="max-h-[540px] space-y-2.5 overflow-y-auto pr-1">
              {taskRuns.map((r) => (
                <div
                  key={r.id}
                  className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2">
                      <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] font-semibold">
                        {r.trigger_type}
                      </span>
                      <StatusBadge status={r.status} />
                      {r.stop_triggered && (
                        <StatusBadge status="stopped" label="触发 STOP_SCHEDULE" />
                      )}
                    </div>
                    {activeTask?.thread_id && onOpenThread && (
                      <button
                        type="button"
                        onClick={() => {
                          if (activeTask.thread_id) onOpenThread(activeTask.thread_id);
                        }}
                        className="inline-flex items-center gap-1 text-[11px] text-[var(--brand)] hover:underline"
                      >
                        <ExternalLink className="h-3 w-3" />
                        查看线程
                      </button>
                    )}
                  </div>

                  {r.output_summary && (
                    <div className="rounded-lg bg-[var(--bg-surface)] p-2.5 text-[11px] leading-relaxed text-[var(--text-secondary)]">
                      {r.output_summary}
                    </div>
                  )}

                  {r.error_message && (
                    <div className="rounded-lg border border-rose-500/30 bg-rose-500/5 p-2.5 font-mono-num text-[11px] text-rose-600">
                      错误：{r.error_message}
                    </div>
                  )}

                  {!r.output_summary && !r.error_message && (
                    <div className="text-[11px] text-[var(--text-muted)]">无输出摘要</div>
                  )}

                  <div className="font-mono-num flex flex-wrap gap-3 text-[10px] text-[var(--text-muted)]">
                    <span>开始：{formatTime(r.started_at)}</span>
                    {r.finished_at && <span>结束：{formatTime(r.finished_at)}</span>}
                  </div>
                </div>
              ))}
            </div>
          )}
        </section>
      </div>
    </div>
  );
}
