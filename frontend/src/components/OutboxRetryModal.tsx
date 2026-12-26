import { useEffect, useState } from 'react';
import { AlertCircle, Eraser, Loader2, RotateCcw, X } from 'lucide-react';
import { wakerApi } from '../api/client';
import type { OutboxRecord } from '../types/waker';
import {
  DELIVERY_CHANNEL_OPTIONS,
  getDeliveryTargetHint,
  getDeliveryTargetPlaceholder,
} from '../utils/proactiveSignalHelpers';
import { StatusBadge, formatTime } from './StatusBadge';

interface OutboxRetryModalProps {
  record: OutboxRecord | null;
  onClose: () => void;
  onRetried: (updated: OutboxRecord) => void;
  onError: (message: string) => void;
}

export function OutboxRetryModal({
  record,
  onClose,
  onRetried,
  onError,
}: OutboxRetryModalProps) {
  const [channelType, setChannelType] = useState('dws');
  const [deliveryTarget, setDeliveryTarget] = useState('');
  const [dispatchNow, setDispatchNow] = useState(true);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (!record) return;
    setChannelType(record.channel_type || 'web_only');
    setDeliveryTarget(record.delivery_target ?? '');
    setDispatchNow(true);
  }, [record]);

  if (!record) return null;

  const isKnownChannel = DELIVERY_CHANNEL_OPTIONS.some(
    (opt) => opt.value === channelType.toLowerCase(),
  );
  const isWebOnly = channelType.toLowerCase() === 'web_only';

  const handleSubmit = async () => {
    if (submitting) return;
    setSubmitting(true);
    try {
      const updated = await wakerApi.retrySignalOutbox(record.id, {
        channel_type: channelType,
        // 显式传空字符串以便后端区分“清空目标参数”与“未提供该字段”
        delivery_target: isWebOnly ? '' : deliveryTarget.trim(),
        dispatch_now: dispatchNow,
      });
      onRetried(updated);
      onClose();
    } catch (err) {
      onError(err instanceof Error ? err.message : '重试投递失败');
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
        className="flex max-h-[88vh] w-full max-w-lg flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-5 py-3.5">
          <div className="flex min-w-0 items-center gap-2.5">
            <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-[var(--brand-soft)] text-[var(--brand)]">
              <RotateCcw className="h-4 w-4" />
            </div>
            <div className="min-w-0">
              <h2 className="truncate text-sm font-semibold">修改参数并重试投递</h2>
              <p className="font-mono-num truncate text-[11px] text-[var(--text-muted)]">
                outbox: {record.id} · 重试 {record.retry_count} / {record.max_retries}
              </p>
            </div>
          </div>
          <button
            type="button"
            disabled={submitting}
            onClick={onClose}
            className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)] disabled:opacity-50"
            title="关闭"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="min-h-0 flex-1 space-y-4 overflow-y-auto px-5 py-4 text-xs">
          <div className="space-y-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="font-semibold text-[var(--text-primary)]">
                {record.title || record.digest_id || record.task_id || record.id}
              </span>
              <StatusBadge status={record.status} />
            </div>
            <div className="font-mono-num text-[11px] text-[var(--text-muted)]">
              创建：{formatTime(record.created_at)}
              {record.digest_id ? ` · digest: ${record.digest_id}` : ''}
            </div>
            {record.last_error && (
              <div className="mt-2 flex items-start gap-2 rounded-lg border border-rose-500/25 bg-rose-500/8 p-2.5 text-[11px] text-rose-700 dark:text-rose-300">
                <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                <div className="min-w-0 break-all whitespace-pre-wrap">
                  <span className="font-semibold">上次失败原因：</span>
                  {record.last_error}
                </div>
              </div>
            )}
          </div>

          <div className="space-y-1.5">
            <label className="block font-medium text-[var(--text-secondary)]">投递渠道</label>
            <select
              value={channelType}
              onChange={(e) => {
                const next = e.target.value;
                setChannelType(next);
                if (next === 'web_only') {
                  setDeliveryTarget('');
                }
              }}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-xs outline-none focus:border-[var(--brand)]"
            >
              {!isKnownChannel && (
                <option value={channelType}>当前渠道：{channelType}</option>
              )}
              {DELIVERY_CHANNEL_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </div>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between gap-2">
              <label className="font-medium text-[var(--text-secondary)]">
                投递目标参数（可选）
              </label>
              <button
                type="button"
                disabled={isWebOnly || !deliveryTarget}
                onClick={() => setDeliveryTarget('')}
                className="inline-flex items-center gap-1 rounded-md border border-[var(--border-subtle)] px-2 py-0.5 text-[11px] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:cursor-not-allowed disabled:opacity-45"
              >
                <Eraser className="h-3 w-3" />
                清空目标
              </button>
            </div>
            <input
              type="text"
              value={deliveryTarget}
              disabled={isWebOnly}
              onChange={(e) => setDeliveryTarget(e.target.value)}
              placeholder={getDeliveryTargetPlaceholder(channelType)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-xs outline-none focus:border-[var(--brand)] disabled:cursor-not-allowed disabled:opacity-60"
            />
            <p className="text-[11px] leading-relaxed text-[var(--text-muted)]">
              {getDeliveryTargetHint(channelType)}
            </p>
          </div>

          <label className="inline-flex items-center gap-2 text-[var(--text-secondary)]">
            <input
              type="checkbox"
              checked={dispatchNow}
              onChange={(e) => setDispatchNow(e.target.checked)}
            />
            <span>提交后立即执行投递（返回最新真实状态与平台回执）</span>
          </label>
        </div>

        <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] px-5 py-3 text-xs">
          <button
            type="button"
            disabled={submitting}
            onClick={onClose}
            className="rounded-lg border border-[var(--border-subtle)] px-3.5 py-2 font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
          >
            取消
          </button>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleSubmit()}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-60"
          >
            {submitting ? (
              <Loader2 className="h-3.5 w-3.5 animate-spin" />
            ) : (
              <RotateCcw className="h-3.5 w-3.5" />
            )}
            <span>确认重试</span>
          </button>
        </div>
      </div>
    </div>
  );
}
