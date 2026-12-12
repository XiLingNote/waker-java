import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  AlertTriangle,
  ArrowUpRight,
  BarChart3,
  ChevronLeft,
  ChevronRight,
  Coins,
  Cpu,
  DatabaseZap,
  Download,
  ExternalLink,
  Layers,
  RefreshCw,
  Upload,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { StatusBadge, formatTime } from '../components/StatusBadge';
import type { ConsoleRunItem, DailyUsageItem } from '../types/waker';
import { formatDurationSeconds, formatTokenCount } from '../utils/tokenUsage';

export interface TokenUsagePageProps {
  onOpenThread?: (target: { threadId: string; employeeId?: string }) => void;
}

type UsagePeriodDays = 7 | 30;
type RunStatusFilter = 'all' | 'completed' | 'failed' | 'running' | 'interrupted';

const PAGE_SIZE = 20;

const STATUS_OPTIONS: Array<{ value: RunStatusFilter; label: string }> = [
  { value: 'all', label: '全部状态' },
  { value: 'completed', label: '已完成' },
  { value: 'failed', label: '失败' },
  { value: 'running', label: '运行中' },
  { value: 'interrupted', label: '已中断' },
];

function formatShortDate(isoDate: string): string {
  const parts = isoDate.split('-');
  if (parts.length === 3) {
    return `${parts[1]}/${parts[2]}`;
  }
  return isoDate;
}

export function TokenUsagePage({ onOpenThread }: TokenUsagePageProps) {
  const [period, setPeriod] = useState<UsagePeriodDays>(7);
  const [statusFilter, setStatusFilter] = useState<RunStatusFilter>('all');
  const [page, setPage] = useState(1);
  const [showAllDailyRows, setShowAllDailyRows] = useState(false);

  const tzOffsetMinutes = useMemo(() => -new Date().getTimezoneOffset(), []);

  const usageQuery = useQuery({
    queryKey: ['console-usage', period, tzOffsetMinutes],
    queryFn: () => wakerApi.getUsageSummary(period, tzOffsetMinutes),
    staleTime: 30_000,
  });

  const runsQuery = useQuery({
    queryKey: ['console-runs', page, PAGE_SIZE, statusFilter],
    queryFn: () =>
      wakerApi.listConsoleRuns({
        page,
        size: PAGE_SIZE,
        status: statusFilter === 'all' ? undefined : statusFilter,
      }),
    staleTime: 15_000,
  });

  const busy = usageQuery.isFetching || runsQuery.isFetching;
  const usage = usageQuery.data;
  const runsData = runsQuery.data;

  const maxDailyTokens = useMemo(() => {
    if (!usage?.daily || usage.daily.length === 0) return 0;
    return usage.daily.reduce((max, item) => Math.max(max, item.total_tokens || 0), 0);
  }, [usage?.daily]);

  const dailyTableRows = useMemo<DailyUsageItem[]>(() => {
    const raw = usage?.daily ? [...usage.daily].reverse() : [];
    if (showAllDailyRows) return raw;
    const nonZero = raw.filter((d) => d.runs > 0 || d.total_tokens > 0);
    return nonZero.length > 0 ? nonZero : raw.slice(0, 7);
  }, [usage?.daily, showAllDailyRows]);

  const totalModelTokens = useMemo(() => {
    if (!usage?.models) return 0;
    return usage.models.reduce((sum, m) => sum + (m.total_tokens || 0), 0);
  }, [usage?.models]);

  const totalPages = runsData ? Math.max(1, Math.ceil(runsData.total / runsData.size)) : 1;
  const hasMore = runsData
    ? runsData.has_more ?? runsData.page * runsData.size < runsData.total
    : false;

  const handleRefresh = () => {
    void usageQuery.refetch();
    void runsQuery.refetch();
  };

  const cacheHitRate =
    usage && usage.totals.input_tokens > 0
      ? Math.min(100, (usage.totals.cached_tokens / usage.totals.input_tokens) * 100)
      : 0;

  return (
    <div className="mx-auto max-w-7xl space-y-6 p-6 pb-12">
      {/* 顶栏标题与周期切换 */}
      <header className="flex flex-wrap items-start justify-between gap-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-5 py-4">
        <div>
          <div className="flex items-center gap-2">
            <BarChart3 className="h-5 w-5 text-[var(--brand)]" />
            <h1 className="text-base font-semibold tracking-tight">Token 用量仪表盘</h1>
            <span className="font-mono-num rounded-full bg-[var(--brand-soft)] px-2 py-0.5 text-[10px] font-medium text-[var(--brand)]">
              /workspace/usage
            </span>
          </div>
          <p className="mt-1 text-xs text-[var(--text-secondary)]">
            按当前账号统计近 {period} 天 AG-UI 与 HITL 运行的 Token 消耗分布与最近运行明细。缓存命中输入属于输入 Token 的子集；未返回上游计数的运行将按字符自动估算并标记。
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <div
            role="group"
            aria-label="统计周期"
            className="inline-flex rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-0.5 text-xs"
          >
            {([7, 30] as const).map((days) => (
              <button
                key={days}
                type="button"
                aria-pressed={period === days}
                onClick={() => setPeriod(days)}
                className={`rounded-lg px-3 py-1.5 font-medium transition ${
                  period === days
                    ? 'bg-[var(--brand)] text-white shadow-2xs'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                }`}
              >
                近 {days} 天
              </button>
            ))}
          </div>

          <button
            type="button"
            disabled={busy}
            onClick={handleRefresh}
            className="inline-flex items-center gap-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 text-xs font-medium text-[var(--text-secondary)] transition hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
          >
            <RefreshCw className={`h-3.5 w-3.5 ${busy ? 'animate-spin' : ''}`} />
            <span>刷新</span>
          </button>
        </div>
      </header>

      {/* 用量总览区（KPI + 每日柱状图 + 模型分布） */}
      {usageQuery.isError ? (
        <div
          role="alert"
          className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-rose-500/35 bg-rose-500/8 p-4 text-xs text-rose-700 dark:text-rose-300"
        >
          <div className="flex items-center gap-2">
            <AlertTriangle className="h-4 w-4 shrink-0" />
            <span>
              加载 Token 用量统计失败：
              {usageQuery.error instanceof Error ? usageQuery.error.message : '请求异常'}
            </span>
          </div>
          <button
            type="button"
            onClick={() => void usageQuery.refetch()}
            className="rounded-lg bg-rose-600 px-3 py-1 font-medium text-white hover:bg-rose-700"
          >
            重试加载
          </button>
        </div>
      ) : usageQuery.isLoading || !usage ? (
        <div className="grid grid-cols-2 gap-3.5 lg:grid-cols-5">
          {Array.from({ length: 5 }).map((_, idx) => (
            <div
              key={idx}
              className="h-24 animate-pulse rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)]"
            />
          ))}
        </div>
      ) : (
        <>
          {/* 5 张汇总 KPI 卡片 */}
          <section
            aria-label="Token 用量核心指标"
            className="grid grid-cols-2 gap-3.5 lg:grid-cols-5"
          >
            <KpiCard
              title="Token 总量"
              value={formatTokenCount(usage.totals.total_tokens)}
              sub={
                usage.totals.estimated_runs && usage.totals.estimated_runs > 0
                  ? `含 ${usage.totals.estimated_runs} 次估算运行`
                  : `近 ${usage.period_days} 天累计`
              }
              icon={Coins}
              accent="brand"
            />
            <KpiCard
              title="运行次数"
              value={formatTokenCount(usage.totals.runs)}
              sub={
                usage.totals.runs > 0
                  ? `均次 ${formatTokenCount(Math.round(usage.totals.total_tokens / usage.totals.runs), true)} tok`
                  : '暂无运行记录'
              }
              icon={Layers}
            />
            <KpiCard
              title="输入 Token"
              value={formatTokenCount(usage.totals.input_tokens)}
              sub={
                usage.totals.total_tokens > 0
                  ? `占总量 ${((usage.totals.input_tokens / usage.totals.total_tokens) * 100).toFixed(1)}%`
                  : 'Prompt 与上下文输入'
              }
              icon={Upload}
            />
            <KpiCard
              title="输出 Token"
              value={formatTokenCount(usage.totals.output_tokens)}
              sub={
                usage.totals.total_tokens > 0
                  ? `占总量 ${((usage.totals.output_tokens / usage.totals.total_tokens) * 100).toFixed(1)}%`
                  : '模型推理与文本生成'
              }
              icon={Download}
            />
            <KpiCard
              title="缓存命中输入"
              value={formatTokenCount(usage.totals.cached_tokens)}
              sub={
                usage.totals.input_tokens > 0
                  ? `命中率 ${cacheHitRate.toFixed(1)}%`
                  : '提示缓存复用计数'
              }
              icon={DatabaseZap}
              accent="emerald"
            />
          </section>

          {/* 每日趋势柱状图 + 模型分布 */}
          <div className="grid grid-cols-1 gap-6 lg:grid-cols-3">
            {/* 每日 Token 用量柱状图与明细表 */}
            <section className="space-y-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 lg:col-span-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div>
                  <h2 className="text-sm font-semibold">每日 Token 消耗趋势</h2>
                  <p className="text-[11px] text-[var(--text-muted)]">
                    柱条按输入（主题色）+ 输出（翠绿色）堆叠展示，悬停可查看当日明细
                  </p>
                </div>
                <div className="flex items-center gap-3 text-[11px] text-[var(--text-muted)]">
                  <span className="inline-flex items-center gap-1.5">
                    <span className="h-2.5 w-2.5 rounded-xs bg-[var(--brand)]" />
                    输入
                  </span>
                  <span className="inline-flex items-center gap-1.5">
                    <span className="h-2.5 w-2.5 rounded-xs bg-emerald-500" />
                    输出
                  </span>
                </div>
              </div>

              {maxDailyTokens === 0 ? (
                <div className="flex h-44 flex-col items-center justify-center rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-center text-xs text-[var(--text-muted)]">
                  <BarChart3 className="mb-2 h-6 w-6 opacity-50" />
                  <div>近 {period} 天暂无 Token 消耗记录</div>
                  <div className="mt-1 text-[11px]">
                    发起研究对话或 HITL 运行后，将自动实时汇总至此仪表盘。
                  </div>
                </div>
              ) : (
                <div className="overflow-x-auto pb-1">
                  <div
                    className="flex h-48 items-end gap-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 pt-5 pb-2"
                    style={{ minWidth: period === 30 ? '640px' : '100%' }}
                  >
                    {usage.daily.map((day) => {
                      const heightPct =
                        maxDailyTokens > 0
                          ? Math.max(day.total_tokens > 0 ? 4 : 0, (day.total_tokens / maxDailyTokens) * 100)
                          : 0;
                      const inputRatio =
                        day.total_tokens > 0 ? (day.input_tokens / day.total_tokens) * 100 : 100;
                      const outputRatio = Math.max(0, 100 - inputRatio);
                      const tooltip = `${day.date} · 运行 ${day.runs} 次 · 总量 ${formatTokenCount(day.total_tokens)}（输入 ${formatTokenCount(day.input_tokens)} / 输出 ${formatTokenCount(day.output_tokens)} / 缓存 ${formatTokenCount(day.cached_tokens)}）`;

                      return (
                        <div
                          key={day.date}
                          title={tooltip}
                          className="group flex h-full min-w-0 flex-1 flex-col items-center justify-end gap-1"
                        >
                          <div className="font-mono-num text-[9px] text-[var(--text-muted)] opacity-0 transition group-hover:opacity-100">
                            {day.total_tokens > 0 ? formatTokenCount(day.total_tokens, true) : ''}
                          </div>
                          <div className="flex w-full max-w-9 flex-1 items-end justify-center">
                            {day.total_tokens > 0 ? (
                              <div
                                className="flex w-full flex-col overflow-hidden rounded-t-md shadow-2xs transition group-hover:brightness-110"
                                style={{ height: `${heightPct}%` }}
                              >
                                {outputRatio > 0 && (
                                  <div
                                    className="w-full bg-emerald-500"
                                    style={{ height: `${outputRatio}%` }}
                                  />
                                )}
                                <div
                                  className="w-full flex-1 bg-[var(--brand)]"
                                  style={{ height: `${inputRatio}%` }}
                                />
                              </div>
                            ) : (
                              <div className="h-0.5 w-full rounded bg-[var(--border-subtle)]" />
                            )}
                          </div>
                          <span className="font-mono-num truncate text-[10px] text-[var(--text-muted)]">
                            {formatShortDate(day.date)}
                          </span>
                        </div>
                      );
                    })}
                  </div>
                </div>
              )}

              {/* 每日明细表 */}
              <div className="space-y-2">
                <div className="flex items-center justify-between text-xs">
                  <span className="font-medium text-[var(--text-secondary)]">每日用量明细</span>
                  {usage.daily.length > 7 && (
                    <button
                      type="button"
                      onClick={() => setShowAllDailyRows((v) => !v)}
                      className="text-[11px] text-[var(--brand)] hover:underline"
                    >
                      {showAllDailyRows ? '仅显示有记录日期' : `展开全部 ${usage.daily.length} 天`}
                    </button>
                  )}
                </div>
                <div className="max-h-56 overflow-auto rounded-xl border border-[var(--border-subtle)]">
                  <table className="w-full border-collapse text-left text-xs">
                    <thead className="sticky top-0 bg-[var(--bg-subtle)] text-[11px] text-[var(--text-muted)]">
                      <tr>
                        <th className="px-3 py-2 font-medium">日期</th>
                        <th className="px-3 py-2 text-right font-medium">运行</th>
                        <th className="px-3 py-2 text-right font-medium">输入</th>
                        <th className="px-3 py-2 text-right font-medium">输出</th>
                        <th className="px-3 py-2 text-right font-medium">缓存命中</th>
                        <th className="px-3 py-2 text-right font-medium">总量</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-[var(--border-subtle)] bg-[var(--bg-canvas)]">
                      {dailyTableRows.map((d) => (
                        <tr key={d.date} className="hover:bg-[var(--bg-subtle)]/50">
                          <td className="font-mono-num px-3 py-1.5 font-medium">{d.date}</td>
                          <td className="font-mono-num px-3 py-1.5 text-right">{d.runs}</td>
                          <td className="font-mono-num px-3 py-1.5 text-right text-[var(--text-secondary)]">
                            {formatTokenCount(d.input_tokens)}
                          </td>
                          <td className="font-mono-num px-3 py-1.5 text-right text-emerald-600 dark:text-emerald-400">
                            {formatTokenCount(d.output_tokens)}
                          </td>
                          <td className="font-mono-num px-3 py-1.5 text-right text-[var(--text-muted)]">
                            {formatTokenCount(d.cached_tokens)}
                          </td>
                          <td className="font-mono-num px-3 py-1.5 text-right font-semibold">
                            {formatTokenCount(d.total_tokens)}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            </section>

            {/* 按模型用量分布 */}
            <section className="space-y-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
              <div className="flex items-center gap-2">
                <Cpu className="h-4 w-4 text-[var(--brand)]" />
                <h2 className="text-sm font-semibold">模型用量分布</h2>
              </div>

              {usage.models.length === 0 ? (
                <div className="rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-6 text-center text-xs text-[var(--text-muted)]">
                  当前周期内暂无模型调用统计
                </div>
              ) : (
                <div className="space-y-3">
                  {usage.models.map((m) => {
                    const sharePct =
                      totalModelTokens > 0 ? (m.total_tokens / totalModelTokens) * 100 : 0;
                    return (
                      <div
                        key={m.model_name}
                        className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3"
                      >
                        <div className="flex items-center justify-between gap-2">
                          <span
                            className="font-mono-num truncate text-xs font-semibold text-[var(--text-primary)]"
                            title={m.model_name}
                          >
                            {m.model_name}
                          </span>
                          <span className="font-mono-num shrink-0 text-xs font-semibold text-[var(--brand)]">
                            {formatTokenCount(m.total_tokens, true)}
                          </span>
                        </div>
                        <div className="mt-2 h-1.5 w-full overflow-hidden rounded-full bg-[var(--bg-subtle)]">
                          <div
                            className="h-full rounded-full bg-[var(--brand)] transition-all"
                            style={{ width: `${Math.max(sharePct > 0 ? 3 : 0, sharePct)}%` }}
                          />
                        </div>
                        <div className="font-mono-num mt-2 flex flex-wrap items-center justify-between gap-1 text-[10px] text-[var(--text-muted)]">
                          <span>
                            {m.runs} 次运行 · {sharePct.toFixed(1)}%
                          </span>
                          <span>
                            入 {formatTokenCount(m.input_tokens, true)} / 出{' '}
                            {formatTokenCount(m.output_tokens, true)}
                          </span>
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </section>
          </div>
        </>
      )}

      {/* 最近运行历史表格 */}
      <section className="space-y-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="text-sm font-semibold">最近运行历史</h2>
            <p className="text-[11px] text-[var(--text-muted)]">
              按时间倒序展示全部 AG-UI 与 HITL 执行记录；点击会话名称可直接跳转打开对应研究线程。
            </p>
          </div>

          <label className="flex items-center gap-2 text-xs text-[var(--text-secondary)]">
            <span>状态筛选</span>
            <select
              value={statusFilter}
              onChange={(e) => {
                setStatusFilter(e.target.value as RunStatusFilter);
                setPage(1);
              }}
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-xs outline-none focus:border-[var(--brand)]"
            >
              {STATUS_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </label>
        </div>

        {runsQuery.isError ? (
          <div
            role="alert"
            className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-rose-500/35 bg-rose-500/8 p-3.5 text-xs text-rose-700 dark:text-rose-300"
          >
            <span>
              加载运行历史失败：
              {runsQuery.error instanceof Error ? runsQuery.error.message : '请求异常'}
            </span>
            <button
              type="button"
              onClick={() => void runsQuery.refetch()}
              className="rounded-lg bg-rose-600 px-2.5 py-1 font-medium text-white hover:bg-rose-700"
            >
              重试
            </button>
          </div>
        ) : runsQuery.isLoading || !runsData ? (
          <div className="h-40 animate-pulse rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)]" />
        ) : runsData.items.length === 0 ? (
          <div className="rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-8 text-center text-xs text-[var(--text-muted)]">
            {statusFilter === 'all'
              ? '暂无运行记录，发起研究对话后将自动记录于此。'
              : `当前没有状态为「${STATUS_OPTIONS.find((o) => o.value === statusFilter)?.label}」的运行记录。`}
          </div>
        ) : (
          <div className="overflow-x-auto rounded-xl border border-[var(--border-subtle)]">
            <table className="w-full border-collapse text-left text-xs">
              <thead className="bg-[var(--bg-subtle)] text-[11px] text-[var(--text-muted)]">
                <tr>
                  <th className="px-3.5 py-2.5 font-medium">会话 / Run ID</th>
                  <th className="px-3 py-2.5 font-medium">模型</th>
                  <th className="px-3 py-2.5 font-medium">状态</th>
                  <th className="px-3 py-2.5 text-right font-medium">输入</th>
                  <th className="px-3 py-2.5 text-right font-medium">输出</th>
                  <th className="px-3 py-2.5 text-right font-medium">缓存</th>
                  <th className="px-3 py-2.5 text-right font-medium">总量</th>
                  <th className="px-3 py-2.5 text-right font-medium">耗时</th>
                  <th className="px-3 py-2.5 text-right font-medium">开始时间</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[var(--border-subtle)] bg-[var(--bg-canvas)]">
                {runsData.items.map((run: ConsoleRunItem) => {
                  const durationLabel = formatDurationSeconds(run.duration_ms);
                  const threadLabel =
                    run.thread_title && run.thread_title.trim()
                      ? run.thread_title.trim()
                      : run.thread_id;
                  return (
                    <tr key={run.run_id} className="hover:bg-[var(--bg-subtle)]/50">
                      <td className="max-w-xs px-3.5 py-2.5">
                        {onOpenThread ? (
                          <button
                            type="button"
                            onClick={() =>
                              onOpenThread({
                                threadId: run.thread_id,
                                employeeId: run.employee_id,
                              })
                            }
                            className="group inline-flex max-w-full items-center gap-1 text-left font-medium text-[var(--brand)] hover:underline"
                            title={`点击打开研究线程 ${run.thread_id}`}
                          >
                            <span className="truncate">{threadLabel}</span>
                            <ExternalLink className="h-3 w-3 shrink-0 opacity-65 group-hover:opacity-100" />
                          </button>
                        ) : (
                          <div className="truncate font-medium">{threadLabel}</div>
                        )}
                        <div className="font-mono-num mt-0.5 truncate text-[10px] text-[var(--text-muted)]">
                          {run.run_id}
                        </div>
                        {run.error_message && (
                          <div
                            className="mt-1 line-clamp-2 text-[10px] text-rose-600 dark:text-rose-400"
                            title={run.error_message}
                          >
                            {run.error_message}
                          </div>
                        )}
                      </td>
                      <td className="font-mono-num px-3 py-2.5 text-[11px] text-[var(--text-secondary)]">
                        {run.model_name || '-'}
                      </td>
                      <td className="px-3 py-2.5">
                        <StatusBadge status={run.status} />
                      </td>
                      <td className="font-mono-num px-3 py-2.5 text-right text-[var(--text-secondary)]">
                        {formatTokenCount(run.input_tokens)}
                      </td>
                      <td className="font-mono-num px-3 py-2.5 text-right text-emerald-600 dark:text-emerald-400">
                        {formatTokenCount(run.output_tokens)}
                      </td>
                      <td className="font-mono-num px-3 py-2.5 text-right text-[var(--text-muted)]">
                        {formatTokenCount(run.cached_tokens)}
                      </td>
                      <td className="font-mono-num px-3 py-2.5 text-right font-semibold">
                        <div className="inline-flex items-center justify-end gap-1">
                          <span>{formatTokenCount(run.total_tokens)}</span>
                          {run.estimated && (
                            <span
                              title="上游未返回精确计数，已按字符估算"
                              className="rounded bg-amber-500/15 px-1 py-0.5 text-[9px] font-medium text-amber-700 dark:text-amber-300"
                            >
                              估算
                            </span>
                          )}
                        </div>
                      </td>
                      <td className="font-mono-num px-3 py-2.5 text-right text-[11px] text-[var(--text-muted)]">
                        {durationLabel ? durationLabel.replace(/^用时\s*/, '') : '-'}
                      </td>
                      <td className="font-mono-num px-3 py-2.5 text-right text-[11px] text-[var(--text-muted)]">
                        {run.started_at || run.created_at
                          ? formatTime(run.started_at || run.created_at || '')
                          : '-'}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}

        {/* 分页控件 */}
        {runsData && (
          <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-[var(--text-muted)]">
            <span className="font-mono-num">
              共 {runsData.total} 条记录 · 第 {runsData.page} / {totalPages} 页
            </span>
            <div className="flex items-center gap-1.5">
              <button
                type="button"
                disabled={page <= 1 || runsQuery.isFetching}
                onClick={() => setPage((p) => Math.max(1, p - 1))}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-xs font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:opacity-40"
              >
                <ChevronLeft className="h-3.5 w-3.5" />
                <span>上一页</span>
              </button>
              <button
                type="button"
                disabled={!hasMore || runsQuery.isFetching || runsQuery.isError}
                onClick={() => setPage((p) => p + 1)}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-xs font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:opacity-40"
              >
                <span>下一页</span>
                <ChevronRight className="h-3.5 w-3.5" />
              </button>
            </div>
          </div>
        )}
      </section>
    </div>
  );
}

function KpiCard({
  title,
  value,
  sub,
  icon: Icon,
  accent,
}: {
  title: string;
  value: string;
  sub: string;
  icon: React.ComponentType<{ className?: string }>;
  accent?: 'brand' | 'emerald';
}) {
  return (
    <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4">
      <div className="flex items-center justify-between text-xs text-[var(--text-muted)]">
        <span>{title}</span>
        <Icon
          className={`h-4 w-4 ${
            accent === 'emerald'
              ? 'text-emerald-500'
              : accent === 'brand'
                ? 'text-[var(--brand)]'
                : 'text-[var(--text-muted)]'
          }`}
        />
      </div>
      <div className="font-mono-num mt-2 text-2xl font-bold tracking-tight text-[var(--text-primary)]">
        {value}
      </div>
      <div className="mt-0.5 flex items-center gap-1 text-[11px] text-[var(--text-muted)]">
        <span>{sub}</span>
        {accent === 'brand' && <ArrowUpRight className="h-3 w-3 text-[var(--brand)]" />}
      </div>
    </div>
  );
}
