import { useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  CalendarClock,
  ChevronDown,
  ChevronRight,
  Clock,
  Copy,
  Edit3,
  ExternalLink,
  Link2,
  Pause,
  Play,
  Plus,
  RefreshCw,
  Save,
  Search,
  ShieldCheck,
  Sparkles,
  Trash2,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import type { ScheduledTask, ScheduledTaskScheduleType } from '../types/waker';
import {
  MIN_INTERVAL_SECONDS,
  SCHEDULED_TASK_TEMPLATES,
  WEEKDAYS,
  WEEKDAY_LABELS,
  classifyTaskStatusGroup,
  defaultOnceDateTimeLocal,
  describeCronZh,
  describeIntervalZh,
  describeTaskScheduleZh,
  filterScheduledTasks,
  intervalToSeconds,
  isoToDateTimeLocal,
  orderedWeekdays,
  pad2,
  parseCronPreset,
  secondsToInterval,
  serializeCronPreset,
  toIsoRunAt,
  validateInterval,
  type CronParts,
  type CronPreset,
  type IntervalUnit,
  type ScheduledTaskTemplate,
  type TaskStatusFilter,
  type Weekday,
} from '../utils/scheduledTaskHelpers';
import { StatusBadge, formatTime } from './StatusBadge';
import { useToast } from './ToastProvider';

export { defaultOnceDateTimeLocal, toIsoRunAt };

export interface ScheduledTasksPanelProps {
  defaultThreadId?: string;
  onOpenThread?: (threadId: string) => void;
}

const DEFAULT_CRON_PARTS: CronParts = {
  minute: 0,
  hour: 9,
  weekdays: ['mon'],
  dayOfMonth: 1,
  raw: '0 9 * * *',
};

const CRON_PRESET_OPTIONS: Array<{ key: CronPreset; label: string }> = [
  { key: 'hourly', label: '每小时' },
  { key: 'daily', label: '每天' },
  { key: 'weekly', label: '每周' },
  { key: 'monthly', label: '每月' },
  { key: 'custom', label: '自定义 Cron' },
];

export function ScheduledTasksPanel({
  defaultThreadId,
  onOpenThread,
}: ScheduledTasksPanelProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();
  const formSectionRef = useRef<HTMLElement | null>(null);

  const localTz = useMemo(
    () => Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC',
    [],
  );

  // 编辑模式 ID（空表示新建模式）
  const [editingTaskId, setEditingTaskId] = useState<string | null>(null);
  const [editingOriginStatus, setEditingOriginStatus] = useState<string>('');
  const [reactivateOnSave, setReactivateOnSave] = useState(false);

  // 创建/编辑复用表单状态
  const [taskName, setTaskName] = useState('');
  const [taskType, setTaskType] = useState<ScheduledTaskScheduleType>('cron');
  const [cronPreset, setCronPreset] = useState<CronPreset>('daily');
  const [cronParts, setCronParts] = useState<CronParts>(DEFAULT_CRON_PARTS);
  const [intervalAmount, setIntervalAmount] = useState<number>(30);
  const [intervalUnit, setIntervalUnit] = useState<IntervalUnit>('minutes');
  const [taskRunAt, setTaskRunAt] = useState(() => defaultOnceDateTimeLocal());
  const [taskTimezone, setTaskTimezone] = useState(localTz);
  const [taskThreadId, setTaskThreadId] = useState('');
  const [taskPrompt, setTaskPrompt] = useState('');
  const [taskStopCond, setTaskStopCond] = useState('');
  const [taskMaxRuns, setTaskMaxRuns] = useState('');
  const [taskEndAt, setTaskEndAt] = useState('');

  // Cron 预览与提交状态
  const [cronPreview, setCronPreview] = useState<string[]>([]);
  const [normalizedCron, setNormalizedCron] = useState('');
  const [previewingCron, setPreviewingCron] = useState(false);
  const [submitting, setSubmitting] = useState(false);

  // 顶部筛选与搜索
  const [statusFilter, setStatusFilter] = useState<TaskStatusFilter>('all');
  const [searchKeyword, setSearchKeyword] = useState('');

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

  const statusCounts = useMemo(() => {
    const counts = { all: tasks.length, active: 0, paused: 0, ended: 0 };
    for (const t of tasks) {
      counts[classifyTaskStatusGroup(t.status)] += 1;
    }
    return counts;
  }, [tasks]);

  const filteredTasks = useMemo(
    () => filterScheduledTasks(tasks, statusFilter, searchKeyword),
    [tasks, statusFilter, searchKeyword],
  );

  const activeTaskId =
    (expandedTaskId && tasks.some((t) => t.id === expandedTaskId) ? expandedTaskId : '') ||
    filteredTasks[0]?.id ||
    tasks[0]?.id ||
    '';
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

  const effectiveCronExpression = useMemo(
    () => (cronPreset === 'custom' ? cronParts.raw.trim() : serializeCronPreset(cronPreset, cronParts)),
    [cronPreset, cronParts],
  );

  const intervalValidationError = useMemo(
    () => (taskType === 'interval' ? validateInterval(intervalAmount, intervalUnit) : null),
    [taskType, intervalAmount, intervalUnit],
  );

  const resetFormToCreate = () => {
    setEditingTaskId(null);
    setEditingOriginStatus('');
    setReactivateOnSave(false);
    setTaskName('');
    setTaskType('cron');
    setCronPreset('daily');
    setCronParts(DEFAULT_CRON_PARTS);
    setIntervalAmount(30);
    setIntervalUnit('minutes');
    setTaskRunAt(defaultOnceDateTimeLocal());
    setTaskTimezone(localTz);
    setTaskThreadId('');
    setTaskPrompt('');
    setTaskStopCond('');
    setTaskMaxRuns('');
    setTaskEndAt('');
    setCronPreview([]);
    setNormalizedCron('');
  };

  const populateFormFromTask = (task: ScheduledTask, mode: 'edit' | 'duplicate') => {
    if (mode === 'edit') {
      setEditingTaskId(task.id);
      setEditingOriginStatus(task.status);
      setReactivateOnSave(false);
      setTaskName(task.name);
    } else {
      setEditingTaskId(null);
      setEditingOriginStatus('');
      setReactivateOnSave(false);
      setTaskName(task.name.endsWith('（副本）') ? task.name : `${task.name}（副本）`);
    }

    const normalizedType: ScheduledTaskScheduleType =
      task.schedule_type === 'interval' || task.schedule_type === 'once' ? task.schedule_type : 'cron';
    setTaskType(normalizedType);

    const resolvedTaskTz = task.timezone || localTz;
    if (normalizedType === 'cron') {
      const parsed = parseCronPreset(task.cron_expression || '0 9 * * *');
      setCronPreset(parsed.preset);
      setCronParts(parsed.parts);
    } else if (normalizedType === 'interval') {
      const converted = secondsToInterval(task.interval_seconds || 300);
      setIntervalAmount(converted.amount);
      setIntervalUnit(converted.unit);
    } else {
      setTaskRunAt(
        isoToDateTimeLocal(task.run_at, resolvedTaskTz) ||
          defaultOnceDateTimeLocal(Date.now(), resolvedTaskTz),
      );
    }

    setTaskTimezone(resolvedTaskTz);
    setTaskThreadId(task.thread_id || '');
    setTaskPrompt(task.prompt);
    setTaskStopCond(task.stop_condition || '');
    setTaskMaxRuns(task.max_runs ? String(task.max_runs) : '');
    setTaskEndAt(isoToDateTimeLocal(task.end_at, resolvedTaskTz));
    setCronPreview([]);
    setNormalizedCron('');

    formSectionRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' });
    notify(
      mode === 'edit'
        ? `已载入任务「${task.name}」进入编辑模式`
        : `已复制任务「${task.name}」配置到新建表单，可直接修改后创建`,
      'info',
    );
  };

  const handleApplyTemplate = (tpl: ScheduledTaskTemplate) => {
    setEditingTaskId(null);
    setEditingOriginStatus('');
    setReactivateOnSave(false);
    setTaskName(tpl.title);
    setTaskType(tpl.scheduleType);
    if (tpl.scheduleType === 'cron') {
      const preset = tpl.cronPreset ?? 'daily';
      const parts: CronParts = {
        ...DEFAULT_CRON_PARTS,
        ...(tpl.cronParts ?? {}),
      };
      parts.raw = serializeCronPreset(preset, parts);
      setCronPreset(preset);
      setCronParts(parts);
    } else if (tpl.scheduleType === 'interval') {
      setIntervalAmount(tpl.intervalAmount ?? 2);
      setIntervalUnit(tpl.intervalUnit ?? 'hours');
    } else {
      setTaskRunAt(defaultOnceDateTimeLocal());
    }
    setTaskTimezone(localTz);
    setTaskPrompt(tpl.prompt);
    setTaskStopCond(tpl.stopCondition ?? '');
    setTaskMaxRuns(tpl.maxRuns ? String(tpl.maxRuns) : '');
    setTaskEndAt('');
    setCronPreview([]);
    setNormalizedCron('');
    formSectionRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' });
    notify(`已应用模板「${tpl.title}」，按需微调后点击创建即可`, 'info');
  };

  const handlePresetChange = (nextPreset: CronPreset) => {
    setCronParts((prev) => {
      const next = { ...prev };
      if (nextPreset === 'weekly' && next.weekdays.length === 0) {
        next.weekdays = ['mon'];
      }
      if (nextPreset === 'custom' && cronPreset !== 'custom') {
        next.raw = serializeCronPreset(cronPreset, prev);
      }
      return next;
    });
    setCronPreset(nextPreset);
    setCronPreview([]);
    setNormalizedCron('');
  };

  const toggleWeekday = (day: Weekday) => {
    setCronParts((prev) => {
      const set = new Set(prev.weekdays);
      if (set.has(day)) {
        if (set.size <= 1) return prev;
        set.delete(day);
      } else {
        set.add(day);
      }
      return { ...prev, weekdays: orderedWeekdays([...set]) };
    });
  };

  const handlePreviewCron = async () => {
    if (!effectiveCronExpression) {
      notify('请先填写 Cron 表达式', 'error');
      return;
    }
    setPreviewingCron(true);
    try {
      const res = await wakerApi.previewCron(effectiveCronExpression, taskTimezone.trim() || 'UTC');
      setCronPreview(res.next_runs ?? []);
      setNormalizedCron(res.cron_expression || effectiveCronExpression);
    } catch (err) {
      setCronPreview([]);
      setNormalizedCron('');
      notify(err instanceof Error ? err.message : 'Cron 表达式解析失败', 'error');
    } finally {
      setPreviewingCron(false);
    }
  };

  const handleSubmitForm = async () => {
    if (!taskName.trim() || !taskPrompt.trim()) {
      notify('请填写任务名称与执行提示词', 'error');
      return;
    }

    const effectiveTimezone = taskTimezone.trim() || localTz;

    let isoRunAt: string | undefined;
    let intervalSeconds: number | undefined;
    let cronExprToSend = '';

    if (taskType === 'once') {
      const converted = toIsoRunAt(taskRunAt, effectiveTimezone);
      if (!converted) {
        notify('请选择有效的单次执行时间或检查时区格式（如 Asia/Shanghai）', 'error');
        return;
      }
      isoRunAt = converted;
    } else if (taskType === 'interval') {
      const err = validateInterval(intervalAmount, intervalUnit);
      if (err) {
        notify(err, 'error');
        return;
      }
      intervalSeconds = intervalToSeconds(intervalAmount, intervalUnit);
    } else {
      if (!effectiveCronExpression) {
        notify('请填写 Cron 表达式', 'error');
        return;
      }
      cronExprToSend = effectiveCronExpression;
    }

    let parsedMaxRuns: number | null = null;
    if (taskMaxRuns.trim()) {
      const n = Number(taskMaxRuns.trim());
      if (!Number.isInteger(n) || n < 1) {
        notify('最大运行次数必须为大于等于 1 的整数', 'error');
        return;
      }
      parsedMaxRuns = n;
    }

    let isoEndAt: string | null = null;
    if (taskEndAt.trim()) {
      const convertedEnd = toIsoRunAt(taskEndAt, effectiveTimezone);
      if (!convertedEnd) {
        notify('结束时间或时区格式无效', 'error');
        return;
      }
      isoEndAt = convertedEnd;
    }

    setSubmitting(true);
    try {
      if (editingTaskId) {
        const updated = await wakerApi.updateScheduledTask(editingTaskId, {
          name: taskName.trim(),
          thread_id: taskThreadId.trim() || null,
          schedule_type: taskType,
          cron_expression: taskType === 'cron' ? cronExprToSend : '',
          run_at: taskType === 'once' ? (isoRunAt ?? null) : null,
          interval_seconds: taskType === 'interval' ? (intervalSeconds ?? null) : null,
          timezone: effectiveTimezone,
          prompt: taskPrompt.trim(),
          stop_condition: taskStopCond.trim() || null,
          max_runs: parsedMaxRuns,
          end_at: isoEndAt,
          ...(reactivateOnSave ? { status: 'active' as const } : {}),
        });
        setExpandedTaskId(updated.id);
        resetFormToCreate();
        notify(`定时任务已更新：${updated.name}`);
      } else {
        const created = await wakerApi.createScheduledTask({
          name: taskName.trim(),
          thread_id: taskThreadId.trim() || undefined,
          schedule_type: taskType,
          cron_expression: taskType === 'cron' ? cronExprToSend : '',
          run_at: taskType === 'once' ? isoRunAt : undefined,
          interval_seconds: taskType === 'interval' ? intervalSeconds : undefined,
          timezone: effectiveTimezone,
          prompt: taskPrompt.trim(),
          stop_condition: taskStopCond.trim() || undefined,
          max_runs: parsedMaxRuns ?? undefined,
          end_at: isoEndAt ?? undefined,
        });
        setExpandedTaskId(created.id);
        resetFormToCreate();
        notify(`定时任务已创建：${created.name}`);
      }
      void queryClient.invalidateQueries({ queryKey: ['scheduled-tasks'] });
    } catch (err) {
      notify(
        err instanceof Error ? err.message : editingTaskId ? '更新定时任务失败' : '创建定时任务失败',
        'error',
      );
    } finally {
      setSubmitting(false);
    }
  };

  const handleTrigger = async (taskId: string) => {
    setTriggeringId(taskId);
    try {
      const run = await wakerApi.triggerScheduledTask(taskId);
      setExpandedTaskId(taskId);
      notify(`已手动试运行一次（状态：${run.status}）`);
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
      {/* 快速创建模板卡片栏 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <Sparkles className="h-4 w-4 text-[var(--brand)]" />
            <h3 className="text-sm font-semibold">快速创建模板</h3>
            <span className="text-[11px] text-[var(--text-muted)]">
              点击卡片一键填充下方调度表单
            </span>
          </div>
        </div>
        <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2 xl:grid-cols-4">
          {SCHEDULED_TASK_TEMPLATES.map((tpl) => (
            <button
              key={tpl.id}
              type="button"
              onClick={() => handleApplyTemplate(tpl)}
              className="group flex flex-col justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 text-left transition hover:border-[var(--brand)]/60 hover:bg-[var(--brand-soft)]/35"
            >
              <div className="space-y-1">
                <div className="flex items-center justify-between gap-2">
                  <span className="font-semibold text-[var(--text-primary)] group-hover:text-[var(--brand)]">
                    {tpl.title}
                  </span>
                  <span className="font-mono-num shrink-0 rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                    {tpl.badge}
                  </span>
                </div>
                <p className="line-clamp-2 text-[11px] leading-relaxed text-[var(--text-muted)]">
                  {tpl.description}
                </p>
              </div>
              <div className="mt-2 flex items-center justify-between text-[10px] text-[var(--brand)]">
                <span>一键填充</span>
                <Plus className="h-3 w-3" />
              </div>
            </button>
          ))}
        </div>
      </section>

      {/* 创建 / 编辑复用表单 */}
      <section
        ref={formSectionRef}
        className={`rounded-2xl border bg-[var(--bg-surface)] p-5 space-y-4 ${
          editingTaskId
            ? 'border-[var(--brand)] shadow-xs'
            : 'border-[var(--border-subtle)]'
        }`}
      >
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h3 className="flex items-center gap-2 text-sm font-semibold">
            <Clock className="h-4 w-4 text-[var(--brand)]" />
            {editingTaskId ? `编辑定时任务 · ${taskName || editingTaskId}` : '新建定时巡检任务'}
          </h3>
          <div className="flex items-center gap-2">
            <span className="font-mono-num text-[11px] text-[var(--text-muted)]">
              时区：{taskTimezone || localTz}
            </span>
            {editingTaskId && (
              <button
                type="button"
                onClick={resetFormToCreate}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[11px] hover:bg-[var(--bg-subtle)]"
              >
                <X className="h-3 w-3" />
                取消编辑
              </button>
            )}
          </div>
        </div>

        {/* 名称 + 调度方式分段切换 + 时区 */}
        <div className="grid grid-cols-1 gap-3 lg:grid-cols-12">
          <div className="lg:col-span-4">
            <label className="mb-1 block text-[11px] text-[var(--text-muted)]">任务名称</label>
            <input
              type="text"
              value={taskName}
              onChange={(e) => setTaskName(e.target.value)}
              placeholder="如：每日晨会健康巡检"
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>

          <div className="lg:col-span-5">
            <label className="mb-1 block text-[11px] text-[var(--text-muted)]">调度方式</label>
            <div className="grid grid-cols-3 gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-1">
              {(
                [
                  { key: 'cron' as const, label: '重复 (Cron)' },
                  { key: 'interval' as const, label: '间隔 (Interval)' },
                  { key: 'once' as const, label: '单次 (Once)' },
                ] as const
              ).map((opt) => (
                <button
                  key={opt.key}
                  type="button"
                  onClick={() => {
                    setTaskType(opt.key);
                    if (opt.key === 'once' && !taskRunAt) {
                      setTaskRunAt(defaultOnceDateTimeLocal());
                    }
                    if (opt.key !== 'cron') {
                      setCronPreview([]);
                      setNormalizedCron('');
                    }
                  }}
                  className={`rounded-md px-2 py-1.5 text-[11px] font-medium transition ${
                    taskType === opt.key
                      ? 'bg-[var(--brand)] text-white shadow-xs'
                      : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                  }`}
                >
                  {opt.label}
                </button>
              ))}
            </div>
          </div>

          <div className="lg:col-span-3">
            <label className="mb-1 block text-[11px] text-[var(--text-muted)]">时区</label>
            <input
              type="text"
              value={taskTimezone}
              onChange={(e) => setTaskTimezone(e.target.value)}
              placeholder="Asia/Shanghai 或 UTC"
              className="font-mono-num w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>
        </div>

        {/* 调度详情配置块 */}
        <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-3">
          {taskType === 'cron' && (
            <>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-1.5">
                  {CRON_PRESET_OPTIONS.map((p) => (
                    <button
                      key={p.key}
                      type="button"
                      onClick={() => handlePresetChange(p.key)}
                      className={`rounded-lg border px-2.5 py-1 text-[11px] font-medium transition ${
                        cronPreset === p.key
                          ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                      }`}
                    >
                      {p.label}
                    </button>
                  ))}
                </div>
                <button
                  type="button"
                  disabled={previewingCron}
                  onClick={() => void handlePreviewCron()}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                >
                  <CalendarClock className="h-3.5 w-3.5 text-[var(--brand)]" />
                  {previewingCron ? '解析中...' : '预览未来 5 次触发'}
                </button>
              </div>

              <div className="flex flex-wrap items-center gap-3">
                {cronPreset === 'hourly' && (
                  <label className="flex items-center gap-2">
                    <span className="text-[var(--text-muted)]">每小时第</span>
                    <input
                      type="number"
                      min={0}
                      max={59}
                      value={cronParts.minute}
                      onChange={(e) =>
                        setCronParts((prev) => ({
                          ...prev,
                          minute: Math.max(0, Math.min(59, Number(e.target.value) || 0)),
                        }))
                      }
                      className="font-mono-num w-20 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none focus:border-[var(--brand)]"
                    />
                    <span className="text-[var(--text-muted)]">分钟触发</span>
                  </label>
                )}

                {(cronPreset === 'daily' ||
                  cronPreset === 'weekly' ||
                  cronPreset === 'monthly') && (
                  <label className="flex items-center gap-2">
                    <span className="text-[var(--text-muted)]">执行时刻</span>
                    <input
                      type="time"
                      value={`${pad2(cronParts.hour)}:${pad2(cronParts.minute)}`}
                      onChange={(e) => {
                        const [h, m] = e.target.value.split(':').map(Number);
                        setCronParts((prev) => ({
                          ...prev,
                          hour: Number.isFinite(h) ? h : prev.hour,
                          minute: Number.isFinite(m) ? m : prev.minute,
                        }));
                      }}
                      className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none focus:border-[var(--brand)]"
                    />
                  </label>
                )}

                {cronPreset === 'monthly' && (
                  <label className="flex items-center gap-2">
                    <span className="text-[var(--text-muted)]">每月第</span>
                    <input
                      type="number"
                      min={1}
                      max={31}
                      value={cronParts.dayOfMonth}
                      onChange={(e) =>
                        setCronParts((prev) => ({
                          ...prev,
                          dayOfMonth: Math.max(1, Math.min(31, Number(e.target.value) || 1)),
                        }))
                      }
                      className="font-mono-num w-20 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none focus:border-[var(--brand)]"
                    />
                    <span className="text-[var(--text-muted)]">日</span>
                  </label>
                )}

                {cronPreset === 'weekly' && (
                  <div className="flex flex-wrap items-center gap-1">
                    {WEEKDAYS.map((day) => {
                      const active = cronParts.weekdays.includes(day);
                      return (
                        <button
                          key={day}
                          type="button"
                          onClick={() => toggleWeekday(day)}
                          className={`rounded-md border px-2 py-1 text-[11px] font-medium transition ${
                            active
                              ? 'border-[var(--brand)] bg-[var(--brand)] text-white'
                              : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                          }`}
                        >
                          {WEEKDAY_LABELS[day]}
                        </button>
                      );
                    })}
                  </div>
                )}

                {cronPreset === 'custom' && (
                  <input
                    type="text"
                    value={cronParts.raw}
                    onChange={(e) =>
                      setCronParts((prev) => ({ ...prev, raw: e.target.value }))
                    }
                    placeholder="支持 5 段（如 */15 * * * *）或 6 段（如 0 0 9 * * *）"
                    className="font-mono-num min-w-64 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                  />
                )}
              </div>

              <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-[var(--text-muted)]">
                <span>
                  调度说明：<strong className="text-[var(--text-primary)]">{describeCronZh(effectiveCronExpression)}</strong>
                </span>
                <span className="font-mono-num">
                  表达式：<code>{effectiveCronExpression || '-'}</code>
                </span>
              </div>
            </>
          )}

          {taskType === 'interval' && (
            <div className="space-y-2">
              <div className="flex flex-wrap items-center gap-2.5">
                <span className="text-[var(--text-muted)]">每隔</span>
                <input
                  type="number"
                  min={intervalUnit === 'seconds' ? MIN_INTERVAL_SECONDS : 1}
                  value={intervalAmount}
                  onChange={(e) => setIntervalAmount(Number(e.target.value))}
                  aria-label="间隔数值"
                  className="font-mono-num w-28 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                />
                <select
                  value={intervalUnit}
                  onChange={(e) => {
                    const nextUnit = e.target.value as IntervalUnit;
                    setIntervalUnit(nextUnit);
                    if (nextUnit === 'seconds' && intervalAmount < MIN_INTERVAL_SECONDS) {
                      setIntervalAmount(MIN_INTERVAL_SECONDS);
                    }
                  }}
                  aria-label="间隔单位"
                  className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                >
                  <option value="seconds">秒</option>
                  <option value="minutes">分钟</option>
                  <option value="hours">小时</option>
                </select>
                <span className="text-[11px] text-[var(--text-muted)]">
                  执行一次（最短间隔 {MIN_INTERVAL_SECONDS} 秒）
                </span>
              </div>
              {intervalValidationError ? (
                <div className="text-[11px] text-rose-600">{intervalValidationError}</div>
              ) : (
                <div className="font-mono-num text-[11px] text-[var(--text-muted)]">
                  等效周期：{describeIntervalZh(intervalToSeconds(intervalAmount, intervalUnit))}（共{' '}
                  {intervalToSeconds(intervalAmount, intervalUnit)} 秒）
                </div>
              )}
            </div>
          )}

          {taskType === 'once' && (
            <div className="flex flex-wrap items-center gap-3">
              <label className="flex items-center gap-2">
                <span className="text-[var(--text-muted)]">单次执行时间</span>
                <input
                  type="datetime-local"
                  required
                  value={taskRunAt}
                  onChange={(e) => setTaskRunAt(e.target.value)}
                  aria-label="单次执行时间"
                  className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                />
              </label>
              <span className="text-[11px] text-[var(--text-muted)]">
                单次任务执行完成后自动标记为 completed。
              </span>
            </div>
          )}
        </div>

        {/* 保险上限与关联/终止条件 */}
        <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2 lg:grid-cols-4">
          <div className="flex gap-1.5">
            <input
              type="text"
              value={taskThreadId}
              onChange={(e) => setTaskThreadId(e.target.value)}
              placeholder="关联线程 ID（可选）"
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
                绑定
              </button>
            )}
          </div>

          <input
            type="text"
            value={taskStopCond}
            onChange={(e) => setTaskStopCond(e.target.value)}
            placeholder="自动终止条件（可选，如：连续 3 次无异常）"
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          />

          <div className="flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3">
            <ShieldCheck className="h-3.5 w-3.5 shrink-0 text-[var(--text-muted)]" />
            <input
              type="number"
              min={1}
              value={taskMaxRuns}
              onChange={(e) => setTaskMaxRuns(e.target.value)}
              placeholder="最大运行次数（留空不限）"
              aria-label="最大运行次数"
              className="font-mono-num w-full bg-transparent py-2 outline-none"
            />
          </div>

          <div className="flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5">
            <span className="shrink-0 text-[10px] text-[var(--text-muted)]">结束时间</span>
            <input
              type="datetime-local"
              value={taskEndAt}
              onChange={(e) => setTaskEndAt(e.target.value)}
              aria-label="结束时间"
              className="font-mono-num min-w-0 flex-1 bg-transparent py-1.5 outline-none"
            />
          </div>
        </div>

        <textarea
          rows={3}
          value={taskPrompt}
          onChange={(e) => setTaskPrompt(e.target.value)}
          placeholder="调度触发时下发给数字员工的执行提示词..."
          className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 outline-none focus:border-[var(--brand)]"
        />

        {cronPreview.length > 0 && (
          <div className="rounded-xl border border-[var(--brand)]/25 bg-[var(--brand-soft)]/50 p-3 space-y-1">
            <div className="font-mono-num text-[11px] font-semibold text-[var(--brand)]">
              Cron 规范化：{normalizedCron || effectiveCronExpression}（{taskTimezone || 'UTC'}）
            </div>
            <div className="font-mono-num text-[11px] text-[var(--text-secondary)]">
              未来 {cronPreview.length} 次触发窗口：{cronPreview.map((t) => formatTime(t)).join('  |  ')}
            </div>
          </div>
        )}

        <div className="flex flex-wrap items-center gap-3">
          <button
            type="button"
            disabled={submitting || Boolean(intervalValidationError)}
            onClick={() => void handleSubmitForm()}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
          >
            {editingTaskId ? <Save className="h-3.5 w-3.5" /> : <Plus className="h-3.5 w-3.5" />}
            {submitting
              ? editingTaskId
                ? '保存中...'
                : '创建中...'
              : editingTaskId
                ? '保存任务修改'
                : '创建定时任务'}
          </button>

          {editingTaskId && editingOriginStatus !== 'active' && (
            <label className="inline-flex cursor-pointer items-center gap-1.5 text-[11px] text-[var(--text-secondary)]">
              <input
                type="checkbox"
                checked={reactivateOnSave}
                onChange={(e) => setReactivateOnSave(e.target.checked)}
              />
              <span>保存后同时恢复为已启用（active）状态</span>
            </label>
          )}
        </div>
      </section>

      {/* 任务列表与执行历史 */}
      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="text-sm font-semibold">
              任务列表 ({filteredTasks.length} / {tasks.length})
            </h3>
            <button
              type="button"
              onClick={() => void refetchTasks()}
              className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
            >
              <RefreshCw className={`h-3 w-3 ${fetchingTasks ? 'animate-spin' : ''}`} />
              刷新
            </button>
          </div>

          {/* 顶部状态筛选 Tab + 关键词搜索 */}
          <div className="space-y-2.5">
            <div className="flex flex-wrap gap-1.5">
              {(
                [
                  { key: 'all' as const, label: '全部', count: statusCounts.all },
                  { key: 'active' as const, label: '已启用', count: statusCounts.active },
                  { key: 'paused' as const, label: '已暂停', count: statusCounts.paused },
                  { key: 'ended' as const, label: '已结束', count: statusCounts.ended },
                ] as const
              ).map((item) => (
                <button
                  key={item.key}
                  type="button"
                  onClick={() => setStatusFilter(item.key)}
                  className={`inline-flex items-center gap-1.5 rounded-lg border px-2.5 py-1 text-[11px] font-medium transition ${
                    statusFilter === item.key
                      ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                      : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                  }`}
                >
                  <span>{item.label}</span>
                  <span className="font-mono-num rounded-full bg-[var(--bg-surface)] px-1.5 text-[10px]">
                    {item.count}
                  </span>
                </button>
              ))}
            </div>

            <div className="relative">
              <Search className="pointer-events-none absolute top-2.5 left-3 h-3.5 w-3.5 text-[var(--text-muted)]" />
              <input
                type="text"
                value={searchKeyword}
                onChange={(e) => setSearchKeyword(e.target.value)}
                placeholder="按任务名称、提示词、Cron 或终止条件搜索..."
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] py-1.5 pr-8 pl-8 outline-none focus:border-[var(--brand)]"
              />
              {searchKeyword && (
                <button
                  type="button"
                  onClick={() => setSearchKeyword('')}
                  aria-label="清空搜索"
                  className="absolute top-2 right-2 text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              )}
            </div>
          </div>

          {filteredTasks.length === 0 ? (
            <div className="rounded-xl border border-dashed border-[var(--border-subtle)] p-6 text-center text-[var(--text-muted)]">
              {tasks.length === 0
                ? '暂无定时任务，可点击上方快速模板或填写表单创建任务。'
                : '当前筛选条件下没有匹配的定时任务。'}
            </div>
          ) : (
            <div className="space-y-2.5">
              {filteredTasks.map((t) => {
                const isSelected = activeTaskId === t.id;
                const isTriggering = triggeringId === t.id;
                const isEditingThis = editingTaskId === t.id;
                const runCount = t.run_count ?? 0;
                return (
                  <div
                    key={t.id}
                    onClick={() => setExpandedTaskId(t.id)}
                    className={`cursor-pointer rounded-xl border p-3.5 transition ${
                      isEditingThis
                        ? 'border-amber-500/70 bg-amber-500/5'
                        : isSelected
                          ? 'border-[var(--brand)] bg-[var(--brand-soft)]/50'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] hover:border-[var(--brand)]/40'
                    }`}
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="flex min-w-0 items-center gap-1.5">
                        {isSelected ? (
                          <ChevronDown className="h-3.5 w-3.5 shrink-0 text-[var(--brand)]" />
                        ) : (
                          <ChevronRight className="h-3.5 w-3.5 shrink-0 text-[var(--text-muted)]" />
                        )}
                        <span className="truncate font-semibold">{t.name}</span>
                        {isEditingThis && (
                          <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-[10px] text-amber-700 dark:text-amber-300">
                            编辑中
                          </span>
                        )}
                      </div>
                      <StatusBadge status={t.status} />
                    </div>

                    <div className="font-mono-num mt-1.5 space-y-0.5 text-[11px] text-[var(--text-muted)]">
                      <div>
                        <span className="rounded bg-[var(--bg-subtle)] px-1 py-0.5 text-[10px] uppercase">
                          {t.schedule_type}
                        </span>{' '}
                        {describeTaskScheduleZh(t)}
                        {t.schedule_type === 'once' && t.run_at ? ` · ${formatTime(t.run_at)}` : ''}
                      </div>
                      <div>
                        上次: {formatTime(t.last_run_at)} · 下次: {formatTime(t.next_run_at)}
                      </div>
                      <div className="flex flex-wrap gap-2 pt-0.5">
                        <span>
                          已运行: <strong>{runCount}</strong>
                          {t.max_runs ? ` / ${t.max_runs} 次` : ' 次'}
                        </span>
                        {t.end_at && <span>· 截止: {formatTime(t.end_at)}</span>}
                      </div>
                      {t.stop_condition && (
                        <div className="text-[10px] text-amber-600 dark:text-amber-300">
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
                        {isTriggering ? '执行中' : '立即试运行'}
                      </button>

                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          populateFormFromTask(t, 'edit');
                        }}
                        className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 hover:bg-[var(--bg-subtle)]"
                      >
                        <Edit3 className="h-3 w-3" />
                        编辑
                      </button>

                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          populateFormFromTask(t, 'duplicate');
                        }}
                        className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 hover:bg-[var(--bg-subtle)]"
                      >
                        <Copy className="h-3 w-3" />
                        复制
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
                          className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 hover:bg-[var(--bg-subtle)]"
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
                          className="rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 hover:bg-[var(--bg-subtle)]"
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
                          className="inline-flex items-center gap-1 rounded border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-2 py-1 text-[var(--brand)] hover:bg-[var(--brand)] hover:text-white"
                          title={`跳回关联线程 ${t.thread_id}`}
                        >
                          <ExternalLink className="h-3 w-3" />
                          线程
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
                              if (editingTaskId === t.id) resetFormToCreate();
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
              该任务尚未有执行记录，可点击左侧「立即试运行」进行首次测试。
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
