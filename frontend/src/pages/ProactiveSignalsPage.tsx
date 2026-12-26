import { useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  BellRing,
  Check,
  Clock,
  Copy,
  ExternalLink,
  FlaskConical,
  Inbox,
  Layers,
  Loader2,
  MessageSquare,
  Plus,
  Power,
  Radio,
  RefreshCw,
  RotateCcw,
  Send,
  Sparkles,
  Trash2,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { OutboxRetryModal } from '../components/OutboxRetryModal';
import {
  DispatchDigestModal,
  SummarizeEventsModal,
  TestSignalModal,
} from '../components/ProactiveSignalModals';
import { ScheduledTasksPanel } from '../components/ScheduledTasksPanel';
import { StatusBadge, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';
import type {
  GenerateDigestActionResult,
  OutboxRecord,
  ProactiveDigest,
  SignalSource,
} from '../types/waker';
import {
  DEFAULT_RELEVANCE_THRESHOLD,
  DELIVERY_CHANNEL_OPTIONS,
  MAX_SUMMARIZE_EVENTS,
  OUTBOX_STATUS_FILTER_OPTIONS,
  type OutboxStatusFilter,
  countOutboxByStatus,
  filterSkippedEvents,
  formatDeliveryTargetDisplay,
  formatDigestActionOutcome,
  formatOutboxOutcome,
  formatScoreThreshold,
  getDeliveryChannelLabel,
  getDeliveryChannelShortLabel,
  getDeliveryTargetHint,
  getDeliveryTargetPlaceholder,
  isOutboxRetryable,
  parseRelevanceThresholdInput,
  resolveEventSourceInfo,
} from '../utils/proactiveSignalHelpers';

interface ProactiveSignalsPageProps {
  onWakeDigestSession: (opts: {
    sessionId: string;
    employeeId: string;
    title: string;
    summaryMarkdown: string;
  }) => void;
  onOpenThread?: (threadId: string) => void;
}

type SignalsTab = 'digests' | 'sources' | 'pending_pool' | 'outbox' | 'scheduler';

interface LatestReceiptBanner {
  title: string;
  level: 'success' | 'error';
  channel: string;
  status?: string | null;
  receipt?: string | null;
  lastError?: string | null;
}

export function ProactiveSignalsPage({
  onWakeDigestSession,
  onOpenThread,
}: ProactiveSignalsPageProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [tab, setTab] = useState<SignalsTab>('digests');
  const [filterProjectId, setFilterProjectId] = useState('');

  // 新建信号源表单
  const [srcName, setSrcName] = useState('');
  const [srcType, setSrcType] = useState<'rss' | 'git' | 'web_diff' | 'webhook'>('rss');
  const [srcUrl, setSrcUrl] = useState('');
  const [srcProjectId, setSrcProjectId] = useState('');
  const [srcEmpId, setSrcEmpId] = useState('research-analyst');
  const [srcCron, setSrcCron] = useState('0 */30 * * * *');
  const [srcThreshold, setSrcThreshold] = useState(String(DEFAULT_RELEVANCE_THRESHOLD));
  const [srcChannel, setSrcChannel] = useState('web_only');
  const [srcTarget, setSrcTarget] = useState('');
  const [srcSecret, setSrcSecret] = useState('');
  const [srcEnabled, setSrcEnabled] = useState(true);
  const [pollingId, setPollingId] = useState('');
  const [togglingId, setTogglingId] = useState('');

  // 事件生成 & 待汇总池
  const [generatingEventId, setGeneratingEventId] = useState('');
  const [selectedEventIds, setSelectedEventIds] = useState<string[]>([]);
  const [summarizeModalState, setSummarizeModalState] = useState<{
    open: boolean;
    eventIds: string[];
    modeLabel: string;
  }>({ open: false, eventIds: [], modeLabel: '合并生成汇总简报' });

  // 弹窗与反馈横幅
  const [testModalOpen, setTestModalOpen] = useState(false);
  const [dispatchDigestTarget, setDispatchDigestTarget] = useState<ProactiveDigest | null>(null);
  const [retryOutboxTarget, setRetryOutboxTarget] = useState<OutboxRecord | null>(null);
  const [outboxFilter, setOutboxFilter] = useState<OutboxStatusFilter>('all');
  const [copiedReceipt, setCopiedReceipt] = useState('');
  const [latestBanner, setLatestBanner] = useState<LatestReceiptBanner | null>(null);

  const { data: features } = useQuery({
    queryKey: ['features'],
    queryFn: wakerApi.getFeatures,
    staleTime: 60_000,
  });

  const { data: projects = [] } = useQuery({
    queryKey: ['projects', 'active'],
    queryFn: () => wakerApi.listProjects('active'),
  });

  const { data: employees = [] } = useQuery({
    queryKey: ['employees', 'enabled'],
    queryFn: () => wakerApi.listEmployees({ enabled: true }),
  });

  const { data: digests = [] } = useQuery({
    queryKey: ['digests', filterProjectId],
    queryFn: () =>
      wakerApi.listDigests({ project_id: filterProjectId || undefined, limit: 40 }),
    refetchInterval: 15_000,
  });

  const { data: sources = [] } = useQuery({
    queryKey: ['signal-sources', filterProjectId],
    queryFn: () => wakerApi.listSignalSources(filterProjectId || undefined),
  });

  const { data: allSources = [] } = useQuery({
    queryKey: ['signal-sources', 'all'],
    queryFn: () => wakerApi.listSignalSources(),
    enabled: Boolean(filterProjectId),
  });

  const {
    data: events = [],
    isFetching: eventsFetching,
    refetch: refetchEvents,
  } = useQuery({
    queryKey: ['signal-events'],
    queryFn: () => wakerApi.listSignalEvents({ limit: 100 }),
    refetchInterval: tab === 'pending_pool' || tab === 'sources' ? 15_000 : false,
  });

  // 全量 Outbox 用于徽标计数与各状态统计
  const {
    data: allOutbox = [],
    isFetching: allOutboxFetching,
    refetch: refetchAllOutbox,
  } = useQuery({
    queryKey: ['signal-outbox', 'all'],
    queryFn: () => wakerApi.listSignalOutbox({ limit: 100 }),
    refetchInterval: tab === 'outbox' ? 15_000 : 30_000,
  });

  // 当选择具体状态筛选时真实调用服务端状态筛选参数
  const {
    data: filteredOutboxQuery = [],
    isFetching: filteredOutboxFetching,
    refetch: refetchFilteredOutbox,
  } = useQuery({
    queryKey: ['signal-outbox', outboxFilter],
    queryFn: () =>
      wakerApi.listSignalOutbox({
        status: outboxFilter === 'all' ? undefined : outboxFilter,
        limit: 100,
      }),
    enabled: tab === 'outbox' && outboxFilter !== 'all',
  });

  const effectiveAllSources = filterProjectId ? allSources : sources;
  const sourceMap = useMemo(() => {
    const map = new Map<string, SignalSource>();
    for (const s of effectiveAllSources) {
      map.set(s.id, s);
    }
    return map;
  }, [effectiveAllSources]);

  const skippedEvents = useMemo(
    () => filterSkippedEvents(events, filterProjectId, effectiveAllSources),
    [events, filterProjectId, effectiveAllSources],
  );

  const visibleOutbox = outboxFilter === 'all' ? allOutbox : filteredOutboxQuery;
  const outboxCounts = useMemo(() => countOutboxByStatus(allOutbox), [allOutbox]);
  const outboxAlertCount = outboxCounts.failed + outboxCounts.dead_letter;
  const outboxFetching = outboxFilter === 'all' ? allOutboxFetching : filteredOutboxFetching;

  const thresholdCheck = parseRelevanceThresholdInput(srcThreshold);
  const selectedSkippedSet = useMemo(() => new Set(selectedEventIds), [selectedEventIds]);
  const validSelectedIds = useMemo(
    () => skippedEvents.filter((e) => selectedSkippedSet.has(e.id)).map((e) => e.id),
    [skippedEvents, selectedSkippedSet],
  );
  const allSkippedSelected =
    skippedEvents.length > 0 && validSelectedIds.length === skippedEvents.length;

  const invalidateAllProactiveData = () => {
    void queryClient.invalidateQueries({ queryKey: ['digests'] });
    void queryClient.invalidateQueries({ queryKey: ['signal-sources'] });
    void queryClient.invalidateQueries({ queryKey: ['signal-events'] });
    void queryClient.invalidateQueries({ queryKey: ['signal-outbox'] });
  };

  const applyDigestActionResult = (prefix: string, result: GenerateDigestActionResult) => {
    const outcome = formatDigestActionOutcome(prefix, result);
    notify(
      outcome.message,
      outcome.level === 'error' ? 'error' : 'ok',
      outcome.level === 'error' ? { durationMs: 6500 } : undefined,
    );
    setLatestBanner({
      title: prefix,
      level: outcome.level,
      channel: result.delivery_channel,
      status: result.outbox_status,
      receipt: result.delivery_receipt,
      lastError: result.last_error,
    });
    invalidateAllProactiveData();
  };

  const applyOutboxActionResult = (prefix: string, record: OutboxRecord) => {
    const outcome = formatOutboxOutcome(prefix, record);
    notify(
      outcome.message,
      outcome.level === 'error' ? 'error' : 'ok',
      outcome.level === 'error' ? { durationMs: 6500 } : undefined,
    );
    setLatestBanner({
      title: prefix,
      level: outcome.level,
      channel: record.channel_type,
      status: record.status,
      receipt: record.delivery_receipt,
      lastError: record.last_error,
    });
    invalidateAllProactiveData();
  };

  const copyReceiptText = async (text: string) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopiedReceipt(text);
      notify('回执 ID 已复制到剪贴板');
      window.setTimeout(() => setCopiedReceipt((prev) => (prev === text ? '' : prev)), 1800);
    } catch {
      notify('复制失败，请手动复制回执 ID', 'error');
    }
  };

  const handleCreateSource = async () => {
    const pid = srcProjectId || projects[0]?.id;
    if (!pid) {
      notify('请先在「项目工作区」创建一个项目后再挂载信号源', 'error');
      return;
    }
    if (!srcName.trim()) {
      notify('请填写信号源名称', 'error');
      return;
    }
    if (thresholdCheck.error) {
      notify(thresholdCheck.error, 'error');
      return;
    }
    try {
      await wakerApi.createSignalSource({
        project_id: pid,
        employee_id: srcEmpId,
        name: srcName.trim(),
        source_type: srcType,
        endpoint_url: srcUrl.trim(),
        cron_expr: srcCron.trim() || undefined,
        relevance_threshold: thresholdCheck.value,
        delivery_channel: srcChannel,
        delivery_target: srcChannel === 'web_only' ? undefined : srcTarget.trim() || undefined,
        enabled: srcEnabled,
        config: srcType === 'webhook' && srcSecret.trim() ? { secret: srcSecret.trim() } : {},
      });
      setSrcName('');
      setSrcUrl('');
      setSrcSecret('');
      setSrcTarget('');
      setSrcThreshold(String(DEFAULT_RELEVANCE_THRESHOLD));
      setSrcChannel('web_only');
      setSrcEnabled(true);
      notify(srcEnabled ? '信号源已创建并启用' : '信号源已创建（当前为停用态，可随时手动轮询或启用）');
      invalidateAllProactiveData();
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建信号源失败', 'error');
    }
  };

  const handlePollSource = async (sourceId: string) => {
    setPollingId(sourceId);
    try {
      const res = await wakerApi.pollSignalSource(sourceId);
      notify(
        `轮询完成：抓取 ${res.fetched_count} 条，新增 ${res.new_count}，去重 ${res.deduplicated_count}，触发简报 ${res.triggered_count}，跳过 ${res.skipped_count}`,
      );
      invalidateAllProactiveData();
    } catch (err) {
      notify(err instanceof Error ? err.message : '轮询失败', 'error');
    } finally {
      setPollingId('');
    }
  };

  const handleToggleSourceEnabled = async (sourceId: string, nextEnabled: boolean) => {
    setTogglingId(sourceId);
    try {
      await wakerApi.updateSignalSource(sourceId, { enabled: nextEnabled });
      notify(nextEnabled ? '信号源已启用自动轮询' : '信号源已停用');
      void queryClient.invalidateQueries({ queryKey: ['signal-sources'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '切换信号源状态失败', 'error');
    } finally {
      setTogglingId('');
    }
  };

  const handleGenerateFromEvent = async (eventId: string) => {
    if (generatingEventId) return;
    setGeneratingEventId(eventId);
    try {
      const result = await wakerApi.generateDigestFromEvent(eventId, { dispatch_now: true });
      applyDigestActionResult('已从事件生成简报', result);
    } catch (err) {
      notify(err instanceof Error ? err.message : '从事件生成简报失败', 'error');
    } finally {
      setGeneratingEventId('');
    }
  };

  const toggleSelectEvent = (eventId: string) => {
    setSelectedEventIds((prev) =>
      prev.includes(eventId) ? prev.filter((id) => id !== eventId) : [...prev, eventId],
    );
  };

  const toggleSelectAllSkipped = () => {
    if (allSkippedSelected) {
      setSelectedEventIds([]);
    } else {
      setSelectedEventIds(skippedEvents.map((e) => e.id));
    }
  };

  const openSummarizeSelected = () => {
    if (validSelectedIds.length === 0) {
      notify('请先勾选至少一条待汇总的低分事件', 'error');
      return;
    }
    if (validSelectedIds.length > MAX_SUMMARIZE_EVENTS) {
      notify(`单次最多合并汇总 ${MAX_SUMMARIZE_EVENTS} 条事件，当前将截取前 ${MAX_SUMMARIZE_EVENTS} 条`, 'info');
    }
    const targetIds = validSelectedIds.slice(0, MAX_SUMMARIZE_EVENTS);
    setSummarizeModalState({
      open: true,
      eventIds: targetIds,
      modeLabel: `合并生成汇总简报（已选 ${targetIds.length} 条）`,
    });
  };

  const openSummarizeAll = () => {
    if (skippedEvents.length === 0) {
      notify('当前待汇总池为空', 'info');
      return;
    }
    const targetIds = skippedEvents.slice(0, MAX_SUMMARIZE_EVENTS).map((e) => e.id);
    if (skippedEvents.length > MAX_SUMMARIZE_EVENTS) {
      notify(`待汇总池共 ${skippedEvents.length} 条，本次将一键汇总前 ${MAX_SUMMARIZE_EVENTS} 条`, 'info');
    }
    setSummarizeModalState({
      open: true,
      eventIds: targetIds,
      modeLabel: `一键汇总全部待汇总事件（${targetIds.length} / ${skippedEvents.length}）`,
    });
  };

  const handleRefreshOutbox = () => {
    void refetchAllOutbox();
    if (outboxFilter !== 'all') {
      void refetchFilteredOutbox();
    }
  };

  return (
    <div className="mx-auto max-w-7xl space-y-5 p-6">
      {/* 顶部 Tab 与快捷操作工具栏 */}
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-[var(--border-subtle)] pb-3">
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={() => setTab('digests')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'digests'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
            }`}
          >
            <BellRing className="h-3.5 w-3.5" />
            主动简报 ({digests.length})
          </button>

          <button
            type="button"
            onClick={() => setTab('sources')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'sources'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
            }`}
          >
            <Radio className="h-3.5 w-3.5" />
            信号源与 RelevanceGate
          </button>

          <button
            type="button"
            onClick={() => setTab('pending_pool')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'pending_pool'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
            }`}
          >
            <Layers className="h-3.5 w-3.5" />
            待汇总池
            <span
              className={`font-mono-num rounded-full px-1.5 py-0.2 text-[10px] font-semibold ${
                tab === 'pending_pool'
                  ? 'bg-white/25 text-white'
                  : skippedEvents.length > 0
                    ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                    : 'bg-[var(--bg-subtle)] text-[var(--text-muted)]'
              }`}
            >
              {skippedEvents.length}
            </span>
          </button>

          <button
            type="button"
            onClick={() => setTab('outbox')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'outbox'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
            }`}
          >
            <Inbox className="h-3.5 w-3.5" />
            投递回执与 Outbox
            <span
              className={`font-mono-num rounded-full px-1.5 py-0.2 text-[10px] font-semibold ${
                tab === 'outbox'
                  ? 'bg-white/25 text-white'
                  : outboxAlertCount > 0
                    ? 'bg-rose-500/15 text-rose-700 dark:text-rose-300'
                    : 'bg-[var(--bg-subtle)] text-[var(--text-muted)]'
              }`}
            >
              {outboxAlertCount > 0 ? `${outboxAlertCount} 异常` : allOutbox.length}
            </span>
          </button>

          <button
            type="button"
            onClick={() => setTab('scheduler')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'scheduler'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
            }`}
          >
            <Clock className="h-3.5 w-3.5" />
            定时调度器
          </button>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {tab !== 'scheduler' && tab !== 'outbox' && (
            <select
              value={filterProjectId}
              onChange={(e) => setFilterProjectId(e.target.value)}
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 text-xs outline-none"
            >
              <option value="">全部项目</option>
              {projects.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name}
                </option>
              ))}
            </select>
          )}
          <button
            type="button"
            onClick={() => setTestModalOpen(true)}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-1.5 text-xs font-medium text-white shadow-xs hover:bg-[var(--brand-hover)]"
          >
            <FlaskConical className="h-3.5 w-3.5" />
            发送测试信号
          </button>
        </div>
      </div>

      {/* 最新操作投递回执横幅 */}
      {latestBanner && (
        <div
          className={`flex flex-wrap items-start justify-between gap-3 rounded-2xl border px-4 py-3 text-xs ${
            latestBanner.level === 'error'
              ? 'border-rose-500/30 bg-rose-500/8 text-rose-800 dark:text-rose-200'
              : 'border-emerald-500/30 bg-emerald-500/8 text-emerald-800 dark:text-emerald-200'
          }`}
        >
          <div className="min-w-0 flex-1 space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              {latestBanner.level === 'error' ? (
                <AlertCircle className="h-4 w-4 shrink-0" />
              ) : (
                <Check className="h-4 w-4 shrink-0" />
              )}
              <span className="font-semibold">{latestBanner.title}</span>
              {latestBanner.status && <StatusBadge status={latestBanner.status} />}
              <span className="rounded bg-[var(--bg-surface)]/80 px-2 py-0.5 text-[11px] text-[var(--text-secondary)]">
                渠道：{getDeliveryChannelLabel(latestBanner.channel)}
              </span>
            </div>
            {latestBanner.receipt && (
              <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                <span className="font-medium">平台回执 ID：</span>
                <code className="font-mono-num rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[var(--text-primary)]">
                  {latestBanner.receipt}
                </code>
                <button
                  type="button"
                  onClick={() => void copyReceiptText(latestBanner.receipt ?? '')}
                  className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] text-[var(--text-secondary)] hover:text-[var(--brand)]"
                >
                  <Copy className="h-3 w-3" />
                  {copiedReceipt === latestBanner.receipt ? '已复制' : '复制'}
                </button>
              </div>
            )}
            {latestBanner.lastError && (
              <div className="break-all whitespace-pre-wrap text-[11px]">
                <span className="font-semibold">失败原因：</span>
                {latestBanner.lastError}
              </div>
            )}
          </div>
          <div className="flex items-center gap-1.5">
            {tab !== 'outbox' && (
              <button
                type="button"
                onClick={() => setTab('outbox')}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] font-medium text-[var(--text-primary)] hover:bg-[var(--bg-subtle)]"
              >
                查看 Outbox 队列
              </button>
            )}
            <button
              type="button"
              onClick={() => setLatestBanner(null)}
              className="rounded-lg p-1 text-[var(--text-muted)] hover:bg-[var(--bg-surface)]"
              title="关闭提示"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>
      )}

      {/* Tab 1: 主动简报 */}
      {tab === 'digests' && (
        <div className="space-y-4">
          {digests.length === 0 ? (
            <div className="space-y-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-10 text-center">
              <div className="mx-auto flex h-11 w-11 items-center justify-center rounded-2xl bg-[var(--brand-soft)] text-[var(--brand)]">
                <Sparkles className="h-5 w-5" />
              </div>
              <div className="space-y-1">
                <h3 className="text-sm font-semibold text-[var(--text-primary)]">暂无主动简报</h3>
                <p className="text-xs text-[var(--text-muted)]">
                  可立即发送一条测试信号验证全链路闭环，或在「信号源与 RelevanceGate」接入 RSS / Git / Webhook 信号源。
                </p>
              </div>
              <div className="flex flex-wrap items-center justify-center gap-2 text-xs">
                <button
                  type="button"
                  onClick={() => setTestModalOpen(true)}
                  className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                >
                  <FlaskConical className="h-3.5 w-3.5" />
                  发送测试信号
                </button>
                <button
                  type="button"
                  onClick={() => setTab('sources')}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-4 py-2 font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
                >
                  <Radio className="h-3.5 w-3.5" />
                  前往配置信号源
                </button>
              </div>
            </div>
          ) : (
            digests.map((d) => (
              <article
                key={d.id}
                className="space-y-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5"
              >
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div>
                    <div className="flex flex-wrap items-center gap-2">
                      <h3 className="text-sm font-semibold">{d.title}</h3>
                      <StatusBadge status={d.delivery_status} />
                      <span className="rounded bg-[var(--bg-subtle)] px-2 py-0.5 text-[11px] text-[var(--text-secondary)]">
                        {getDeliveryChannelShortLabel(d.delivery_channel)}
                      </span>
                      <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-2 py-0.5 text-[11px] text-[var(--text-muted)]">
                        {d.employee_id} · urgency={d.urgency}
                      </span>
                    </div>
                    <div className="font-mono-num mt-1 text-[11px] text-[var(--text-muted)]">
                      session: {d.session_id} · 创建 {formatTime(d.created_at)}
                      {d.delivered_at ? ` · 送达 ${formatTime(d.delivered_at)}` : ''}
                    </div>
                  </div>

                  <div className="flex flex-wrap gap-2 text-xs">
                    <button
                      type="button"
                      onClick={() =>
                        onWakeDigestSession({
                          sessionId: d.session_id,
                          employeeId: d.employee_id,
                          title: d.title,
                          summaryMarkdown: d.summary_markdown,
                        })
                      }
                      className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)]"
                    >
                      <MessageSquare className="h-3.5 w-3.5" />
                      在同 Session 唤醒对话
                    </button>
                    <button
                      type="button"
                      onClick={() => setDispatchDigestTarget(d)}
                      className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                    >
                      <Send className="h-3.5 w-3.5" />
                      推送 IM
                    </button>
                    {d.delivery_status !== 'acknowledged' && (
                      <button
                        type="button"
                        onClick={() =>
                          void wakerApi.ackDigest(d.id).then(() => {
                            notify('已标记已读确认');
                            void queryClient.invalidateQueries({ queryKey: ['digests'] });
                          })
                        }
                        className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                      >
                        <Check className="h-3.5 w-3.5" />
                        已读确认
                      </button>
                    )}
                  </div>
                </div>
                <div className="rounded-xl bg-[var(--bg-canvas)] p-4">
                  <MarkdownView content={d.summary_markdown} />
                </div>
              </article>
            ))
          )}
        </div>
      )}

      {/* Tab 2: 信号源与 RelevanceGate */}
      {tab === 'sources' && (
        <div className="space-y-6">
          <section className="space-y-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h3 className="text-sm font-semibold">
                新增信号感知源（支持 0-Token Content-Hash 去重 + SSRF 防护 + RelevanceGate 价值打分）
              </h3>
              <span className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)]">
                全局投递状态：
                {features?.proactive_im_dispatch_enabled
                  ? 'Web 站内简报 + 外部 IM 渠道主动推送'
                  : '仅站内简报（未开启全局外部 IM 自动推送）'}
              </span>
            </div>

            <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3 lg:grid-cols-6">
              <input
                type="text"
                value={srcName}
                onChange={(e) => setSrcName(e.target.value)}
                placeholder="信号源名称"
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <select
                value={srcType}
                onChange={(e) =>
                  setSrcType(e.target.value as 'rss' | 'git' | 'web_diff' | 'webhook')
                }
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              >
                <option value="rss">RSS / Atom</option>
                <option value="git">Git Releases/Commits</option>
                <option value="web_diff">Web 页面 Diff</option>
                <option value="webhook">签名 Webhook</option>
              </select>
              <select
                value={srcProjectId || projects[0]?.id || ''}
                onChange={(e) => setSrcProjectId(e.target.value)}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              >
                {projects.length === 0 ? (
                  <option value="">请先创建项目</option>
                ) : (
                  projects.map((p) => (
                    <option key={p.id} value={p.id}>
                      项目: {p.name}
                    </option>
                  ))
                )}
              </select>
              <select
                value={srcEmpId}
                onChange={(e) => setSrcEmpId(e.target.value)}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              >
                {employees.map((e) => (
                  <option key={e.employee_id} value={e.employee_id}>
                    值守: {e.name}
                  </option>
                ))}
              </select>
              <input
                type="text"
                value={srcUrl}
                onChange={(e) => setSrcUrl(e.target.value)}
                placeholder={srcType === 'webhook' ? 'webhook://auto (可留空)' : 'https://... 公网地址'}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <input
                type="text"
                value={srcCron}
                onChange={(e) => setSrcCron(e.target.value)}
                placeholder="Cron 表达式 (6段)"
                className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
            </div>

            {/* 阈值与投递路由配置行 */}
            <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3 lg:grid-cols-6">
              <div className="space-y-1">
                <label className="block text-[11px] text-[var(--text-muted)]">
                  相关性阈值 (0.0 ~ 1.0)
                </label>
                <input
                  type="number"
                  min={0}
                  max={1}
                  step={0.05}
                  value={srcThreshold}
                  onChange={(e) => setSrcThreshold(e.target.value)}
                  className={`font-mono-num w-full rounded-lg border bg-[var(--bg-canvas)] px-3 py-2 outline-none ${
                    thresholdCheck.error
                      ? 'border-rose-500 focus:border-rose-500'
                      : 'border-[var(--border-subtle)] focus:border-[var(--brand)]'
                  }`}
                />
              </div>

              <div className="space-y-1 lg:col-span-2">
                <label className="block text-[11px] text-[var(--text-muted)]">投递渠道</label>
                <select
                  value={srcChannel}
                  onChange={(e) => {
                    const next = e.target.value;
                    setSrcChannel(next);
                    if (next === 'web_only') setSrcTarget('');
                  }}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                >
                  {DELIVERY_CHANNEL_OPTIONS.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </select>
              </div>

              <div className="space-y-1 lg:col-span-3">
                <label className="block text-[11px] text-[var(--text-muted)]">
                  可选投递目标参数
                </label>
                <input
                  type="text"
                  value={srcTarget}
                  disabled={srcChannel === 'web_only'}
                  onChange={(e) => setSrcTarget(e.target.value)}
                  placeholder={getDeliveryTargetPlaceholder(srcChannel)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)] disabled:cursor-not-allowed disabled:opacity-60"
                />
              </div>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-[var(--text-muted)]">
              <span>{getDeliveryTargetHint(srcChannel)}</span>
              {thresholdCheck.error && (
                <span className="font-medium text-rose-600 dark:text-rose-400">
                  {thresholdCheck.error}
                </span>
              )}
            </div>

            {srcType === 'webhook' && (
              <input
                type="password"
                value={srcSecret}
                onChange={(e) => setSrcSecret(e.target.value)}
                placeholder="Webhook HMAC-SHA256 签名密钥（匿名调用必填）"
                className="w-full max-w-md rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              />
            )}

            <div className="flex flex-wrap items-center justify-between gap-3 pt-1">
              <label className="inline-flex items-center gap-2 text-[var(--text-secondary)]">
                <input
                  type="checkbox"
                  checked={srcEnabled}
                  onChange={(e) => setSrcEnabled(e.target.checked)}
                />
                <span>创建后立即启用后台定时采集（创建后也可在下方列表随时停用/启用）</span>
              </label>
              <button
                type="button"
                onClick={() => void handleCreateSource()}
                className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
              >
                <Plus className="h-3.5 w-3.5" />
                添加信号源
              </button>
            </div>
          </section>

          <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
            {/* 信号源列表 */}
            <section className="space-y-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs">
              <h3 className="text-sm font-semibold">已注册信号源 ({sources.length})</h3>
              {sources.length === 0 ? (
                <div className="text-[var(--text-muted)]">暂无信号源</div>
              ) : (
                sources.map((s) => {
                  const thresholdLabel =
                    s.relevance_threshold !== undefined && s.relevance_threshold !== null
                      ? s.relevance_threshold.toFixed(2)
                      : DEFAULT_RELEVANCE_THRESHOLD.toFixed(2);
                  const channelLabel = getDeliveryChannelShortLabel(s.delivery_channel);
                  const targetLabel = formatDeliveryTargetDisplay(
                    s.delivery_channel,
                    s.delivery_target,
                  );

                  return (
                    <div
                      key={s.id}
                      className="space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5"
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="font-semibold">{s.name}</span>
                          <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px]">
                            {s.source_type}
                          </span>
                          <StatusBadge status={s.enabled ? 'active' : 'disabled'} />
                        </div>
                        <div className="flex items-center gap-1.5">
                          <button
                            type="button"
                            disabled={togglingId === s.id}
                            onClick={() => void handleToggleSourceEnabled(s.id, !s.enabled)}
                            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                            title={s.enabled ? '暂停该信号源的定时轮询' : '恢复该信号源的定时轮询'}
                          >
                            <Power className="h-3 w-3" />
                            {s.enabled ? '停用' : '启用'}
                          </button>
                          <button
                            type="button"
                            disabled={pollingId === s.id}
                            onClick={() => void handlePollSource(s.id)}
                            className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-2.5 py-1 text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                          >
                            <RefreshCw
                              className={`h-3 w-3 ${pollingId === s.id ? 'animate-spin' : ''}`}
                            />
                            立即轮询
                          </button>
                          <button
                            type="button"
                            onClick={() =>
                              void wakerApi.deleteSignalSource(s.id).then(() => {
                                notify('信号源已删除');
                                invalidateAllProactiveData();
                              })
                            }
                            className="rounded p-1 text-[var(--text-muted)] hover:text-rose-600"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                          </button>
                        </div>
                      </div>

                      <div className="flex flex-wrap items-center gap-2 text-[11px]">
                        <span className="font-mono-num rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[var(--text-secondary)]">
                          阈值：{thresholdLabel}
                        </span>
                        <span className="rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[var(--text-secondary)]">
                          投递渠道：{channelLabel}
                        </span>
                        <span className="max-w-full break-all rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[var(--text-secondary)]">
                          目标参数：{targetLabel}
                        </span>
                      </div>

                      <div className="font-mono-num truncate text-[11px] text-[var(--text-muted)]">
                        {s.endpoint_url} · 员工: {s.employee_id} · 上次轮询:{' '}
                        {formatTime(s.last_polled_at)}
                      </div>
                      {s.source_type === 'webhook' && (
                        <div className="font-mono-num text-[10px] text-[var(--brand)]">
                          Webhook Ingress: POST /api/signals/webhook/{s.id}
                        </div>
                      )}
                    </div>
                  );
                })
              )}
            </section>

            {/* 信号事件流水 */}
            <section className="space-y-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs">
              <div className="flex items-center justify-between gap-2">
                <h3 className="text-sm font-semibold">信号事件流水 ({events.length})</h3>
                <button
                  type="button"
                  onClick={() => void refetchEvents()}
                  disabled={eventsFetching}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                >
                  <RefreshCw className={`h-3 w-3 ${eventsFetching ? 'animate-spin' : ''}`} />
                  刷新
                </button>
              </div>
              {events.length === 0 ? (
                <div className="text-[var(--text-muted)]">暂无采集到的信号事件</div>
              ) : (
                <div className="max-h-[34rem] space-y-2.5 overflow-y-auto pr-1">
                  {events.map((ev) => {
                    const { sourceName, threshold } = resolveEventSourceInfo(ev, sourceMap);
                    const isGenerating = generatingEventId === ev.id;
                    const decisionLower = (ev.gate_decision ?? '').toLowerCase();
                    const isIssueReason =
                      decisionLower === 'error' ||
                      decisionLower === 'budget_exceeded' ||
                      decisionLower === 'deferred';

                    return (
                      <div
                        key={ev.id}
                        className="space-y-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3"
                      >
                        <div className="flex flex-wrap items-start justify-between gap-2">
                          <div className="flex min-w-0 flex-1 items-center gap-1.5">
                            <span className="truncate font-semibold">{ev.title || ev.id}</span>
                            {ev.url && (
                              <a
                                href={ev.url}
                                target="_blank"
                                rel="noopener noreferrer"
                                className="shrink-0 text-[var(--text-muted)] hover:text-[var(--brand)]"
                                title="打开原文链接"
                              >
                                <ExternalLink className="h-3 w-3" />
                              </a>
                            )}
                          </div>
                          <StatusBadge status={ev.gate_decision} />
                        </div>

                        <div className="flex flex-wrap items-center gap-2 text-[11px] text-[var(--text-secondary)]">
                          <span className="rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                            来源：{sourceName}
                          </span>
                          <span className="font-mono-num rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-semibold text-[var(--text-primary)]">
                            评分 / 阈值：{formatScoreThreshold(ev.relevance_score, threshold)}
                          </span>
                          {ev.digest_id && (
                            <span className="font-mono-num rounded bg-emerald-500/10 px-1.5 py-0.5 text-[10px] text-emerald-700 dark:text-emerald-300">
                              已生成简报: {ev.digest_id.slice(0, 12)}
                            </span>
                          )}
                        </div>

                        <div
                          className={`break-words whitespace-pre-wrap rounded-lg px-2.5 py-1.5 text-[11px] leading-relaxed ${
                            isIssueReason
                              ? 'border border-amber-500/25 bg-amber-500/8 text-amber-800 dark:text-amber-200'
                              : 'bg-[var(--bg-surface)] text-[var(--text-secondary)]'
                          }`}
                        >
                          <span className="font-medium text-[var(--text-muted)]">决策原因：</span>
                          {ev.gate_reason || '（无详细原因）'}
                        </div>

                        <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
                          <span className="font-mono-num text-[10px] text-[var(--text-muted)]">
                            hash: {ev.content_hash.slice(0, 14)} · {formatTime(ev.created_at)}
                          </span>
                          {!ev.digest_id && (
                            <button
                              type="button"
                              disabled={Boolean(generatingEventId)}
                              onClick={() => void handleGenerateFromEvent(ev.id)}
                              className="inline-flex items-center gap-1 rounded-lg border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-2.5 py-1 text-[11px] font-medium text-[var(--brand)] hover:opacity-90 disabled:opacity-50"
                            >
                              {isGenerating ? (
                                <Loader2 className="h-3 w-3 animate-spin" />
                              ) : (
                                <Sparkles className="h-3 w-3" />
                              )}
                              立即生成简报
                            </button>
                          )}
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </section>
          </div>
        </div>
      )}

      {/* Tab 3: 待汇总池（低分未触发） */}
      {tab === 'pending_pool' && (
        <div className="space-y-4 text-xs">
          <section className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4">
            <div className="flex flex-wrap items-center gap-3">
              <label className="inline-flex cursor-pointer items-center gap-2 font-medium text-[var(--text-secondary)]">
                <input
                  type="checkbox"
                  checked={allSkippedSelected}
                  disabled={skippedEvents.length === 0}
                  onChange={toggleSelectAllSkipped}
                />
                <span>
                  全选（已选 {validSelectedIds.length} / {skippedEvents.length}）
                </span>
              </label>
              <span className="text-[11px] text-[var(--text-muted)]">
                展示被 RelevanceGate 判定为 <code className="font-mono-num">skip</code> 的低分事件，支持单条补生成或批量合并为一份汇总简报（单次最多 {MAX_SUMMARIZE_EVENTS} 条）。
              </span>
            </div>

            <div className="flex flex-wrap items-center gap-2">
              <button
                type="button"
                onClick={() => void refetchEvents()}
                disabled={eventsFetching}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
              >
                <RefreshCw className={`h-3.5 w-3.5 ${eventsFetching ? 'animate-spin' : ''}`} />
                刷新
              </button>
              <button
                type="button"
                disabled={validSelectedIds.length === 0}
                onClick={openSummarizeSelected}
                className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--brand)]/40 bg-[var(--brand-soft)] px-3.5 py-1.5 font-medium text-[var(--brand)] hover:opacity-90 disabled:cursor-not-allowed disabled:opacity-45"
              >
                <Layers className="h-3.5 w-3.5" />
                合并生成汇总简报 ({validSelectedIds.length})
              </button>
              <button
                type="button"
                disabled={skippedEvents.length === 0}
                onClick={openSummarizeAll}
                className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)] disabled:cursor-not-allowed disabled:opacity-45"
              >
                <Sparkles className="h-3.5 w-3.5" />
                一键汇总全部（最多 {MAX_SUMMARIZE_EVENTS} 条）
              </button>
            </div>
          </section>

          {skippedEvents.length === 0 ? (
            <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-10 text-center text-[var(--text-muted)]">
              当前没有待汇总的低分跳过事件。
            </div>
          ) : (
            <div className="space-y-2.5">
              {skippedEvents.map((ev) => {
                const { sourceName, threshold } = resolveEventSourceInfo(ev, sourceMap);
                const checked = selectedSkippedSet.has(ev.id);
                const isGenerating = generatingEventId === ev.id;

                return (
                  <div
                    key={ev.id}
                    className={`flex flex-wrap items-start gap-3 rounded-2xl border p-4 transition ${
                      checked
                        ? 'border-[var(--brand)]/50 bg-[var(--brand-soft)]/35'
                        : 'border-[var(--border-subtle)] bg-[var(--bg-surface)]'
                    }`}
                  >
                    <input
                      type="checkbox"
                      checked={checked}
                      onChange={() => toggleSelectEvent(ev.id)}
                      className="mt-1 shrink-0"
                    />
                    <div className="min-w-0 flex-1 space-y-1.5">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex min-w-0 flex-wrap items-center gap-2">
                          <span className="text-sm font-semibold text-[var(--text-primary)]">
                            {ev.title || ev.id}
                          </span>
                          <StatusBadge status={ev.gate_decision} />
                          {ev.url && (
                            <a
                              href={ev.url}
                              target="_blank"
                              rel="noopener noreferrer"
                              className="inline-flex items-center gap-1 text-[11px] text-[var(--brand)] hover:underline"
                            >
                              原文 <ExternalLink className="h-3 w-3" />
                            </a>
                          )}
                        </div>
                        <button
                          type="button"
                          disabled={Boolean(generatingEventId)}
                          onClick={() => void handleGenerateFromEvent(ev.id)}
                          className="inline-flex items-center gap-1 rounded-lg border border-[var(--brand)]/35 bg-[var(--bg-surface)] px-3 py-1.5 text-[11px] font-medium text-[var(--brand)] hover:bg-[var(--brand-soft)] disabled:opacity-50"
                        >
                          {isGenerating ? (
                            <Loader2 className="h-3 w-3 animate-spin" />
                          ) : (
                            <Sparkles className="h-3 w-3" />
                          )}
                          立即生成简报
                        </button>
                      </div>

                      <div className="flex flex-wrap items-center gap-2 text-[11px] text-[var(--text-secondary)]">
                        <span className="rounded bg-[var(--bg-canvas)] px-2 py-0.5">
                          来源：{sourceName}
                        </span>
                        <span className="font-mono-num rounded bg-[var(--bg-canvas)] px-2 py-0.5 font-semibold text-[var(--text-primary)]">
                          评分 / 阈值：{formatScoreThreshold(ev.relevance_score, threshold)}
                        </span>
                        <span className="font-mono-num text-[var(--text-muted)]">
                          {formatTime(ev.created_at)}
                        </span>
                      </div>

                      <div className="break-words whitespace-pre-wrap rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-[11px] leading-relaxed text-[var(--text-secondary)]">
                        <span className="font-medium text-[var(--text-muted)]">跳过原因：</span>
                        {ev.gate_reason || '（无详细跳过原因）'}
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* Tab 4: 投递回执与 Outbox 队列 */}
      {tab === 'outbox' && (
        <div className="space-y-4 text-xs">
          <section className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4">
            <div className="flex flex-wrap items-center gap-1.5">
              {OUTBOX_STATUS_FILTER_OPTIONS.map((opt) => {
                const active = outboxFilter === opt.value;
                return (
                  <button
                    key={opt.value}
                    type="button"
                    onClick={() => setOutboxFilter(opt.value)}
                    className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium transition ${
                      active
                        ? 'bg-[var(--brand)] text-white'
                        : 'border border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                    }`}
                  >
                    <span>{opt.label}</span>
                    <span
                      className={`font-mono-num rounded-full px-1.5 text-[10px] ${
                        active
                          ? 'bg-white/25 text-white'
                          : opt.value === 'failed' || opt.value === 'dead_letter'
                            ? outboxCounts[opt.value] > 0
                              ? 'bg-rose-500/15 text-rose-700 dark:text-rose-300'
                              : 'bg-[var(--bg-subtle)] text-[var(--text-muted)]'
                            : 'bg-[var(--bg-subtle)] text-[var(--text-muted)]'
                      }`}
                    >
                      {outboxCounts[opt.value]}
                    </span>
                  </button>
                );
              })}
            </div>

            <button
              type="button"
              onClick={handleRefreshOutbox}
              disabled={outboxFetching}
              className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${outboxFetching ? 'animate-spin' : ''}`} />
              刷新队列
            </button>
          </section>

          {visibleOutbox.length === 0 ? (
            <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-10 text-center text-[var(--text-muted)]">
              当前筛选条件下暂无 Outbox 投递记录。
            </div>
          ) : (
            <div className="space-y-3">
              {visibleOutbox.map((rec) => {
                const retryable = isOutboxRetryable(rec.status);
                const statusLower = (rec.status ?? '').toLowerCase();
                const isErrorRow = statusLower === 'failed' || statusLower === 'dead_letter';

                return (
                  <article
                    key={rec.id}
                    className={`space-y-2.5 rounded-2xl border bg-[var(--bg-surface)] p-4 ${
                      isErrorRow ? 'border-rose-500/35' : 'border-[var(--border-subtle)]'
                    }`}
                  >
                    <div className="flex flex-wrap items-start justify-between gap-2">
                      <div className="min-w-0 space-y-1">
                        <div className="flex flex-wrap items-center gap-2">
                          <StatusBadge status={rec.status} />
                          <span className="text-sm font-semibold text-[var(--text-primary)]">
                            {rec.title || rec.digest_id || rec.task_id || `投递记录 ${rec.id}`}
                          </span>
                        </div>
                        <div className="font-mono-num flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-[var(--text-muted)]">
                          <span>id: {rec.id}</span>
                          {rec.digest_id && <span>digest: {rec.digest_id}</span>}
                          {rec.task_id && <span>task: {rec.task_id}</span>}
                        </div>
                      </div>

                      {retryable && (
                        <button
                          type="button"
                          onClick={() => setRetryOutboxTarget(rec)}
                          className={`inline-flex shrink-0 items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium ${
                            isErrorRow
                              ? 'bg-[var(--brand)] text-white hover:bg-[var(--brand-hover)]'
                              : 'border border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-primary)] hover:bg-[var(--bg-subtle)]'
                          }`}
                        >
                          <RotateCcw className="h-3.5 w-3.5" />
                          修改参数并重试
                        </button>
                      )}
                    </div>

                    <div className="grid grid-cols-1 gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 sm:grid-cols-2 lg:grid-cols-4">
                      <div>
                        <div className="text-[10px] text-[var(--text-muted)]">投递渠道</div>
                        <div className="mt-0.5 font-medium text-[var(--text-primary)]">
                          {getDeliveryChannelLabel(rec.channel_type)}
                          <span className="font-mono-num ml-1.5 text-[10px] text-[var(--text-muted)]">
                            ({rec.channel_type})
                          </span>
                        </div>
                      </div>

                      <div>
                        <div className="text-[10px] text-[var(--text-muted)]">目标参数</div>
                        <div className="font-mono-num mt-0.5 break-all text-[var(--text-primary)]">
                          {formatDeliveryTargetDisplay(rec.channel_type, rec.delivery_target)}
                        </div>
                      </div>

                      <div>
                        <div className="text-[10px] text-[var(--text-muted)]">重试次数</div>
                        <div className="font-mono-num mt-0.5 font-semibold text-[var(--text-primary)]">
                          {rec.retry_count} / {rec.max_retries}
                        </div>
                      </div>

                      <div>
                        <div className="text-[10px] text-[var(--text-muted)]">送达时间</div>
                        <div className="font-mono-num mt-0.5 text-[var(--text-primary)]">
                          {rec.delivered_at ? formatTime(rec.delivered_at) : '-'}
                        </div>
                      </div>
                    </div>

                    {/* 真实平台回执 ID */}
                    <div className="flex flex-wrap items-center gap-2 text-[11px]">
                      <span className="text-[var(--text-muted)]">真实平台回执 ID：</span>
                      {rec.delivery_receipt ? (
                        <>
                          <code className="font-mono-num break-all rounded-md border border-emerald-500/25 bg-emerald-500/8 px-2 py-0.5 text-emerald-700 dark:text-emerald-300">
                            {rec.delivery_receipt}
                          </code>
                          <button
                            type="button"
                            onClick={() => void copyReceiptText(rec.delivery_receipt ?? '')}
                            className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-secondary)] hover:text-[var(--brand)]"
                          >
                            <Copy className="h-3 w-3" />
                            {copiedReceipt === rec.delivery_receipt ? '已复制' : '复制'}
                          </button>
                        </>
                      ) : (
                        <span className="text-[var(--text-muted)]">-</span>
                      )}
                      <span className="font-mono-num ml-auto text-[10px] text-[var(--text-muted)]">
                        创建：{formatTime(rec.created_at)} · 更新：{formatTime(rec.updated_at)}
                      </span>
                    </div>

                    {/* 完整失败原因 */}
                    {rec.last_error && (
                      <div className="flex items-start gap-2 rounded-xl border border-rose-500/25 bg-rose-500/8 p-3 text-[11px] text-rose-700 dark:text-rose-300">
                        <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                        <div className="min-w-0 break-all whitespace-pre-wrap">
                          <span className="font-semibold">完整失败原因：</span>
                          {rec.last_error}
                        </div>
                      </div>
                    )}
                  </article>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* Tab 5: 定时调度器 */}
      {tab === 'scheduler' && <ScheduledTasksPanel onOpenThread={onOpenThread} />}

      {/* 弹窗集合 */}
      <TestSignalModal
        open={testModalOpen}
        projects={projects}
        employees={employees}
        sources={effectiveAllSources}
        defaultProjectId={filterProjectId}
        onClose={() => setTestModalOpen(false)}
        onSuccess={(result) => applyDigestActionResult('测试信号已生成简报', result)}
        onError={(msg) => notify(msg, 'error')}
      />

      <DispatchDigestModal
        digest={dispatchDigestTarget}
        onClose={() => setDispatchDigestTarget(null)}
        onDispatched={(record) => applyOutboxActionResult('简报推送结果', record)}
        onError={(msg) => notify(msg, 'error')}
      />

      <SummarizeEventsModal
        open={summarizeModalState.open}
        eventIds={summarizeModalState.eventIds}
        modeLabel={summarizeModalState.modeLabel}
        projectId={filterProjectId || undefined}
        employees={employees}
        onClose={() => setSummarizeModalState((prev) => ({ ...prev, open: false }))}
        onSummarized={(result) => {
          setSelectedEventIds([]);
          applyDigestActionResult(
            `已合并 ${result.merged_event_ids?.length ?? summarizeModalState.eventIds.length} 条低分事件并生成汇总简报`,
            result,
          );
        }}
        onError={(msg) => notify(msg, 'error')}
      />

      <OutboxRetryModal
        record={retryOutboxTarget}
        onClose={() => setRetryOutboxTarget(null)}
        onRetried={(updated) => applyOutboxActionResult('重试结果', updated)}
        onError={(msg) => notify(msg, 'error')}
      />
    </div>
  );
}
