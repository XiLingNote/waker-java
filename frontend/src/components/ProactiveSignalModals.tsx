import { useEffect, useState } from 'react';
import { FlaskConical, Layers, Loader2, Send, Sparkles, X } from 'lucide-react';
import { wakerApi } from '../api/client';
import type {
  DigitalEmployee,
  GenerateDigestActionResult,
  OutboxRecord,
  ProactiveDigest,
  ProjectRecord,
  SignalSource,
} from '../types/waker';
import {
  DEFAULT_TEST_SIGNAL_CONTENT,
  DEFAULT_TEST_SIGNAL_TITLE,
  DELIVERY_CHANNEL_OPTIONS,
  getDeliveryTargetHint,
  getDeliveryTargetPlaceholder,
} from '../utils/proactiveSignalHelpers';

interface TestSignalModalProps {
  open: boolean;
  projects: ProjectRecord[];
  employees: DigitalEmployee[];
  sources: SignalSource[];
  defaultProjectId: string;
  onClose: () => void;
  onSuccess: (result: GenerateDigestActionResult) => void;
  onError: (message: string) => void;
}

export function TestSignalModal({
  open,
  projects,
  employees,
  sources,
  defaultProjectId,
  onClose,
  onSuccess,
  onError,
}: TestSignalModalProps) {
  const [projectId, setProjectId] = useState('');
  const [employeeId, setEmployeeId] = useState('research-analyst');
  const [sourceId, setSourceId] = useState('');
  const [title, setTitle] = useState(DEFAULT_TEST_SIGNAL_TITLE);
  const [content, setContent] = useState(DEFAULT_TEST_SIGNAL_CONTENT);
  const [url, setUrl] = useState('');
  const [deliveryChannel, setDeliveryChannel] = useState('dws');
  const [deliveryTarget, setDeliveryTarget] = useState('');
  const [bypassThreshold, setBypassThreshold] = useState(true);
  const [dispatchNow, setDispatchNow] = useState(true);
  const [submitting, setSubmitting] = useState<'normal' | 'quick' | null>(null);

  useEffect(() => {
    if (!open) return;
    setProjectId(defaultProjectId || projects[0]?.id || '');
    setEmployeeId(employees[0]?.employee_id || 'research-analyst');
    setSourceId('');
    setTitle(DEFAULT_TEST_SIGNAL_TITLE);
    setContent(DEFAULT_TEST_SIGNAL_CONTENT);
    setUrl('');
    setDeliveryChannel('dws');
    setDeliveryTarget('');
    setBypassThreshold(true);
    setDispatchNow(true);
  }, [open, defaultProjectId, projects, employees]);

  if (!open) return null;

  const isWebOnly = deliveryChannel === 'web_only';

  const submitPayload = async (quickMode: boolean) => {
    if (submitting) return;
    const effectiveTitle = quickMode
      ? title.trim() || DEFAULT_TEST_SIGNAL_TITLE
      : title.trim();
    const effectiveContent = quickMode
      ? content.trim() || DEFAULT_TEST_SIGNAL_CONTENT
      : content.trim();

    if (!effectiveTitle) {
      onError('请填写测试信号标题');
      return;
    }

    setSubmitting(quickMode ? 'quick' : 'normal');
    try {
      const result = await wakerApi.sendTestSignal({
        project_id: projectId || projects[0]?.id || undefined,
        employee_id: employeeId || undefined,
        source_id: sourceId || undefined,
        title: effectiveTitle,
        content: effectiveContent || undefined,
        url: url.trim() || undefined,
        delivery_channel: deliveryChannel,
        delivery_target: isWebOnly ? undefined : deliveryTarget.trim() || undefined,
        bypass_threshold: quickMode ? true : bypassThreshold,
        dispatch_now: quickMode ? true : dispatchNow,
      });
      onSuccess(result);
      onClose();
    } catch (err) {
      onError(err instanceof Error ? err.message : '发送测试信号失败');
    } finally {
      setSubmitting(null);
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4 backdrop-blur-xs"
      onClick={() => {
        if (!submitting) onClose();
      }}
    >
      <div
        className="flex max-h-[90vh] w-full max-w-2xl flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-5 py-3.5">
          <div className="flex min-w-0 items-center gap-2.5">
            <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-[var(--brand-soft)] text-[var(--brand)]">
              <FlaskConical className="h-4 w-4" />
            </div>
            <div className="min-w-0">
              <h2 className="truncate text-sm font-semibold">发送测试信号 / 立即生成简报</h2>
              <p className="truncate text-[11px] text-[var(--text-muted)]">
                一键走通事件评估、主动简报生成、Outbox 入队与真实平台投递回执
              </p>
            </div>
          </div>
          <button
            type="button"
            disabled={Boolean(submitting)}
            onClick={onClose}
            className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)] disabled:opacity-50"
            title="关闭"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="min-h-0 flex-1 space-y-4 overflow-y-auto px-5 py-4 text-xs">
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
            <div className="space-y-1">
              <label className="block font-medium text-[var(--text-secondary)]">所属项目</label>
              <select
                value={projectId}
                onChange={(e) => setProjectId(e.target.value)}
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              >
                <option value="">默认项目（可选）</option>
                {projects.map((p) => (
                  <option key={p.id} value={p.id}>
                    {p.name}
                  </option>
                ))}
              </select>
            </div>

            <div className="space-y-1">
              <label className="block font-medium text-[var(--text-secondary)]">负责员工</label>
              <select
                value={employeeId}
                onChange={(e) => setEmployeeId(e.target.value)}
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              >
                {employees.length === 0 ? (
                  <option value="research-analyst">research-analyst</option>
                ) : (
                  employees.map((e) => (
                    <option key={e.employee_id} value={e.employee_id}>
                      {e.name}
                    </option>
                  ))
                )}
              </select>
            </div>

            <div className="space-y-1">
              <label className="block font-medium text-[var(--text-secondary)]">
                关联信号源（可选）
              </label>
              <select
                value={sourceId}
                onChange={(e) => {
                  const sid = e.target.value;
                  setSourceId(sid);
                  const matched = sources.find((s) => s.id === sid);
                  if (matched?.delivery_channel) {
                    setDeliveryChannel(matched.delivery_channel);
                    setDeliveryTarget(matched.delivery_target ?? '');
                  }
                }}
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              >
                <option value="">不绑定特定信号源</option>
                {sources.map((s) => (
                  <option key={s.id} value={s.id}>
                    {s.name} ({s.source_type})
                  </option>
                ))}
              </select>
            </div>
          </div>

          <div className="space-y-1">
            <label className="block font-medium text-[var(--text-secondary)]">测试信号标题</label>
            <input
              type="text"
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              placeholder="输入测试信号标题"
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>

          <div className="space-y-1">
            <label className="block font-medium text-[var(--text-secondary)]">测试信号正文</label>
            <textarea
              rows={4}
              value={content}
              onChange={(e) => setContent(e.target.value)}
              placeholder="输入要分析并生成简报的信号内容..."
              className="w-full resize-y rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 leading-relaxed outline-none focus:border-[var(--brand)]"
            />
          </div>

          <div className="space-y-1">
            <label className="block font-medium text-[var(--text-secondary)]">
              参考链接（可选）
            </label>
            <input
              type="text"
              value={url}
              onChange={(e) => setUrl(e.target.value)}
              placeholder="https://example.com/release-notes"
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>

          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="space-y-1">
              <label className="block font-medium text-[var(--text-secondary)]">投递渠道</label>
              <select
                value={deliveryChannel}
                onChange={(e) => {
                  const next = e.target.value;
                  setDeliveryChannel(next);
                  if (next === 'web_only') setDeliveryTarget('');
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

            <div className="space-y-1">
              <label className="block font-medium text-[var(--text-secondary)]">
                投递目标参数（可选）
              </label>
              <input
                type="text"
                value={deliveryTarget}
                disabled={isWebOnly}
                onChange={(e) => setDeliveryTarget(e.target.value)}
                placeholder={getDeliveryTargetPlaceholder(deliveryChannel)}
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)] disabled:cursor-not-allowed disabled:opacity-60"
              />
            </div>
          </div>

          <p className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-[11px] text-[var(--text-muted)]">
            {getDeliveryTargetHint(deliveryChannel)}
          </p>

          <div className="flex flex-wrap gap-x-5 gap-y-2 text-[var(--text-secondary)]">
            <label className="inline-flex items-center gap-2">
              <input
                type="checkbox"
                checked={bypassThreshold}
                onChange={(e) => setBypassThreshold(e.target.checked)}
              />
              <span>跳过相关性阈值门控（强制触发生成简报）</span>
            </label>
            <label className="inline-flex items-center gap-2">
              <input
                type="checkbox"
                checked={dispatchNow}
                onChange={(e) => setDispatchNow(e.target.checked)}
              />
              <span>立即投递并返回真实 Outbox 状态与回执</span>
            </label>
          </div>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-[var(--border-subtle)] px-5 py-3 text-xs">
          <button
            type="button"
            disabled={Boolean(submitting)}
            onClick={() => void submitPayload(true)}
            className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--brand)]/40 bg-[var(--brand-soft)] px-3.5 py-2 font-medium text-[var(--brand)] hover:opacity-90 disabled:opacity-50"
          >
            {submitting === 'quick' ? (
              <Loader2 className="h-3.5 w-3.5 animate-spin" />
            ) : (
              <Sparkles className="h-3.5 w-3.5" />
            )}
            <span>一键快捷发送</span>
          </button>

          <div className="flex items-center gap-2">
            <button
              type="button"
              disabled={Boolean(submitting)}
              onClick={onClose}
              className="rounded-lg border border-[var(--border-subtle)] px-3.5 py-2 font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
            >
              取消
            </button>
            <button
              type="button"
              disabled={Boolean(submitting)}
              onClick={() => void submitPayload(false)}
              className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-60"
            >
              {submitting === 'normal' ? (
                <Loader2 className="h-3.5 w-3.5 animate-spin" />
              ) : (
                <Send className="h-3.5 w-3.5" />
              )}
              <span>发送测试信号</span>
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}

interface DispatchDigestModalProps {
  digest: ProactiveDigest | null;
  onClose: () => void;
  onDispatched: (record: OutboxRecord) => void;
  onError: (message: string) => void;
}

export function DispatchDigestModal({
  digest,
  onClose,
  onDispatched,
  onError,
}: DispatchDigestModalProps) {
  const [channelType, setChannelType] = useState('dws');
  const [deliveryTarget, setDeliveryTarget] = useState('');
  const [dispatchNow, setDispatchNow] = useState(true);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (!digest) return;
    const ch = (digest.delivery_channel ?? '').trim().toLowerCase();
    setChannelType(
      ch === 'dingtalk' || ch === 'dws' || ch === 'feishu' || ch === 'web_only' ? ch : 'dws',
    );
    setDeliveryTarget('');
    setDispatchNow(true);
  }, [digest]);

  if (!digest) return null;

  const isWebOnly = channelType === 'web_only';

  const handleDispatch = async () => {
    if (submitting) return;
    setSubmitting(true);
    try {
      const record = await wakerApi.dispatchDigestWithTarget(digest.id, {
        channel_type: channelType,
        delivery_target: isWebOnly ? undefined : deliveryTarget.trim() || undefined,
        dispatch_now: dispatchNow,
      });
      onDispatched(record);
      onClose();
    } catch (err) {
      onError(err instanceof Error ? err.message : '推送简报失败');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4 backdrop-blur-xs"
      onClick={() => {
        if (!submitting) onClose();
      }}
    >
      <div
        className="flex w-full max-w-md flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-5 py-3.5">
          <div className="flex min-w-0 items-center gap-2">
            <Send className="h-4 w-4 shrink-0 text-[var(--brand)]" />
            <div className="min-w-0">
              <h2 className="truncate text-sm font-semibold">推送简报到 IM</h2>
              <p className="truncate text-[11px] text-[var(--text-muted)]">{digest.title}</p>
            </div>
          </div>
          <button
            type="button"
            disabled={submitting}
            onClick={onClose}
            className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="space-y-3.5 px-5 py-4 text-xs">
          <div className="space-y-1">
            <label className="block font-medium text-[var(--text-secondary)]">投递渠道</label>
            <select
              value={channelType}
              onChange={(e) => {
                const next = e.target.value;
                setChannelType(next);
                if (next === 'web_only') setDeliveryTarget('');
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

          <div className="space-y-1">
            <label className="block font-medium text-[var(--text-secondary)]">
              投递目标参数（可选）
            </label>
            <input
              type="text"
              value={deliveryTarget}
              disabled={isWebOnly}
              onChange={(e) => setDeliveryTarget(e.target.value)}
              placeholder={getDeliveryTargetPlaceholder(channelType)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)] disabled:cursor-not-allowed disabled:opacity-60"
            />
            <p className="text-[11px] text-[var(--text-muted)]">
              {getDeliveryTargetHint(channelType)}
            </p>
          </div>

          <label className="inline-flex items-center gap-2 text-[var(--text-secondary)]">
            <input
              type="checkbox"
              checked={dispatchNow}
              onChange={(e) => setDispatchNow(e.target.checked)}
            />
            <span>立即发送并展示平台回执或失败原因</span>
          </label>
        </div>

        <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] px-5 py-3 text-xs">
          <button
            type="button"
            disabled={submitting}
            onClick={onClose}
            className="rounded-lg border border-[var(--border-subtle)] px-3.5 py-1.5 font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
          >
            取消
          </button>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleDispatch()}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-60"
          >
            {submitting ? (
              <Loader2 className="h-3.5 w-3.5 animate-spin" />
            ) : (
              <Send className="h-3.5 w-3.5" />
            )}
            <span>立即推送</span>
          </button>
        </div>
      </div>
    </div>
  );
}

interface SummarizeEventsModalProps {
  open: boolean;
  eventIds: string[];
  modeLabel: string;
  projectId?: string;
  employees: DigitalEmployee[];
  onClose: () => void;
  onSummarized: (result: GenerateDigestActionResult) => void;
  onError: (message: string) => void;
}

export function SummarizeEventsModal({
  open,
  eventIds,
  modeLabel,
  projectId,
  employees,
  onClose,
  onSummarized,
  onError,
}: SummarizeEventsModalProps) {
  const [title, setTitle] = useState('');
  const [employeeId, setEmployeeId] = useState('research-analyst');
  const [deliveryChannel, setDeliveryChannel] = useState('web_only');
  const [deliveryTarget, setDeliveryTarget] = useState('');
  const [dispatchNow, setDispatchNow] = useState(true);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (!open) return;
    setTitle(`低分信号合并汇总（${eventIds.length} 条）`);
    setEmployeeId(employees[0]?.employee_id || 'research-analyst');
    setDeliveryChannel('web_only');
    setDeliveryTarget('');
    setDispatchNow(true);
  }, [open, eventIds.length, employees]);

  if (!open) return null;

  const isWebOnly = deliveryChannel === 'web_only';

  const handleConfirm = async () => {
    if (submitting || eventIds.length === 0) return;
    setSubmitting(true);
    try {
      const result = await wakerApi.summarizeSkippedEvents({
        event_ids: eventIds,
        project_id: projectId || undefined,
        employee_id: employeeId || undefined,
        title: title.trim() || undefined,
        delivery_channel: deliveryChannel,
        delivery_target: isWebOnly ? undefined : deliveryTarget.trim() || undefined,
        dispatch_now: dispatchNow,
      });
      onSummarized(result);
      onClose();
    } catch (err) {
      onError(err instanceof Error ? err.message : '合并汇总失败');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4 backdrop-blur-xs"
      onClick={() => {
        if (!submitting) onClose();
      }}
    >
      <div
        className="flex w-full max-w-lg flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-5 py-3.5">
          <div className="flex min-w-0 items-center gap-2">
            <Layers className="h-4 w-4 shrink-0 text-[var(--brand)]" />
            <div className="min-w-0">
              <h2 className="truncate text-sm font-semibold">{modeLabel}</h2>
              <p className="truncate text-[11px] text-[var(--text-muted)]">
                将把 {eventIds.length} 条低分事件合并生成 1 份汇总主动简报
              </p>
            </div>
          </div>
          <button
            type="button"
            disabled={submitting}
            onClick={onClose}
            className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="space-y-3.5 px-5 py-4 text-xs">
          <div className="space-y-1">
            <label className="block font-medium text-[var(--text-secondary)]">汇总简报标题</label>
            <input
              type="text"
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              placeholder="可选：留空由后端自动命名"
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>

          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="space-y-1">
              <label className="block font-medium text-[var(--text-secondary)]">负责员工</label>
              <select
                value={employeeId}
                onChange={(e) => setEmployeeId(e.target.value)}
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              >
                {employees.length === 0 ? (
                  <option value="research-analyst">research-analyst</option>
                ) : (
                  employees.map((e) => (
                    <option key={e.employee_id} value={e.employee_id}>
                      {e.name}
                    </option>
                  ))
                )}
              </select>
            </div>

            <div className="space-y-1">
              <label className="block font-medium text-[var(--text-secondary)]">投递渠道</label>
              <select
                value={deliveryChannel}
                onChange={(e) => {
                  const next = e.target.value;
                  setDeliveryChannel(next);
                  if (next === 'web_only') setDeliveryTarget('');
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
          </div>

          <div className="space-y-1">
            <label className="block font-medium text-[var(--text-secondary)]">
              投递目标参数（可选）
            </label>
            <input
              type="text"
              value={deliveryTarget}
              disabled={isWebOnly}
              onChange={(e) => setDeliveryTarget(e.target.value)}
              placeholder={getDeliveryTargetPlaceholder(deliveryChannel)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)] disabled:cursor-not-allowed disabled:opacity-60"
            />
            <p className="text-[11px] text-[var(--text-muted)]">
              {getDeliveryTargetHint(deliveryChannel)}
            </p>
          </div>

          <label className="inline-flex items-center gap-2 text-[var(--text-secondary)]">
            <input
              type="checkbox"
              checked={dispatchNow}
              onChange={(e) => setDispatchNow(e.target.checked)}
            />
            <span>生成后立即执行投递</span>
          </label>
        </div>

        <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] px-5 py-3 text-xs">
          <button
            type="button"
            disabled={submitting}
            onClick={onClose}
            className="rounded-lg border border-[var(--border-subtle)] px-3.5 py-1.5 font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
          >
            取消
          </button>
          <button
            type="button"
            disabled={submitting || eventIds.length === 0}
            onClick={() => void handleConfirm()}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-60"
          >
            {submitting ? (
              <Loader2 className="h-3.5 w-3.5 animate-spin" />
            ) : (
              <Layers className="h-3.5 w-3.5" />
            )}
            <span>确认合并汇总</span>
          </button>
        </div>
      </div>
    </div>
  );
}
