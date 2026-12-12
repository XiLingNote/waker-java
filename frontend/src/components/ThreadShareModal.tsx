import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  CalendarClock,
  Check,
  Copy,
  ExternalLink,
  Link2,
  Loader2,
  Plus,
  RefreshCw,
  Share2,
  Trash2,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { buildPublicShareUrl } from '../pages/PublicSharePage';
import { formatTime } from './StatusBadge';
import { useToast } from './ToastProvider';

export const SHARE_TTL_OPTIONS = [
  { label: '1 小时', seconds: 3600 },
  { label: '24 小时', seconds: 86_400 },
  { label: '7 天（默认）', seconds: 7 * 86_400 },
  { label: '30 天（最长）', seconds: 30 * 86_400 },
] as const;

export function isShareExpired(expiresAt: string, nowMs = Date.now()): boolean {
  if (!expiresAt) return false;
  const parsed = Date.parse(expiresAt);
  if (Number.isNaN(parsed)) return false;
  return parsed <= nowMs;
}

interface ThreadShareModalProps {
  open: boolean;
  threadId: string;
  threadTitle?: string;
  onClose: () => void;
}

export function ThreadShareModal({
  open,
  threadId,
  threadTitle,
  onClose,
}: ThreadShareModalProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [ttlSeconds, setTtlSeconds] = useState<number>(7 * 86_400);
  const [creating, setCreating] = useState(false);
  const [revokingId, setRevokingId] = useState<string | null>(null);
  const [copiedId, setCopiedId] = useState<string | null>(null);
  const [latestUrl, setLatestUrl] = useState('');

  const {
    data: shares = [],
    isLoading,
    isFetching,
    refetch,
  } = useQuery({
    queryKey: ['thread-shares', threadId],
    queryFn: () => wakerApi.listThreadShares(threadId),
    enabled: open && Boolean(threadId),
  });

  if (!open) return null;

  const copyShareUrl = async (shareId: string, token: string) => {
    const url = buildPublicShareUrl(window.location.origin, token);
    try {
      await navigator.clipboard.writeText(url);
      setCopiedId(shareId);
      notify('分享链接已复制到剪贴板');
      window.setTimeout(() => setCopiedId((prev) => (prev === shareId ? null : prev)), 1800);
    } catch {
      notify('复制失败，请手动复制链接', 'error');
    }
  };

  const handleCreateShare = async () => {
    if (!threadId || creating) return;
    setCreating(true);
    try {
      const created = await wakerApi.createThreadShare(threadId, {
        expires_in_seconds: ttlSeconds,
      });
      const url = buildPublicShareUrl(window.location.origin, created.share_token);
      setLatestUrl(url);
      try {
        await navigator.clipboard.writeText(url);
        setCopiedId(created.id);
        window.setTimeout(() => setCopiedId((prev) => (prev === created.id ? null : prev)), 1800);
        notify('已生成新的只读分享链接并自动复制');
      } catch {
        notify('已生成新的只读分享链接');
      }
      void queryClient.invalidateQueries({ queryKey: ['thread-shares', threadId] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建分享链接失败', 'error');
    } finally {
      setCreating(false);
    }
  };

  const handleRevokeShare = async (shareId: string) => {
    if (!threadId || revokingId) return;
    setRevokingId(shareId);
    try {
      await wakerApi.revokeThreadShare(threadId, shareId);
      notify('已撤销该分享链接，公开访问将立即失效');
      void queryClient.invalidateQueries({ queryKey: ['thread-shares', threadId] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '撤销分享链接失败', 'error');
    } finally {
      setRevokingId(null);
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4 backdrop-blur-xs"
      onClick={onClose}
    >
      <div
        className="flex max-h-[85vh] w-full max-w-xl flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        {/* 弹窗头部 */}
        <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-5 py-3.5">
          <div className="flex min-w-0 items-center gap-2.5">
            <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-[var(--brand-soft)] text-[var(--brand)]">
              <Share2 className="h-4 w-4" />
            </div>
            <div className="min-w-0">
              <h2 className="truncate text-sm font-semibold">分享管理（只读快照）</h2>
              <p className="truncate text-[11px] text-[var(--text-muted)]">
                {threadTitle || threadId} · 持有链接者无需登录即可只读查看
              </p>
            </div>
          </div>
          <button
            type="button"
            onClick={onClose}
            className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
            title="关闭"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* 创建新分享区 */}
        <div className="space-y-3 border-b border-[var(--border-subtle)] bg-[var(--bg-canvas)]/60 px-5 py-4 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-2">
              <span className="font-medium text-[var(--text-secondary)]">链接有效期</span>
              <select
                value={ttlSeconds}
                onChange={(e) => setTtlSeconds(Number(e.target.value))}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-xs outline-none focus:border-[var(--brand)]"
              >
                {SHARE_TTL_OPTIONS.map((opt) => (
                  <option key={opt.seconds} value={opt.seconds}>
                    {opt.label}
                  </option>
                ))}
              </select>
            </div>

            <button
              type="button"
              onClick={() => void handleCreateShare()}
              disabled={creating}
              className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-1.5 font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)] disabled:opacity-60"
            >
              {creating ? (
                <Loader2 className="h-3.5 w-3.5 animate-spin" />
              ) : (
                <Plus className="h-3.5 w-3.5" />
              )}
              <span>生成新分享链接</span>
            </button>
          </div>

          {latestUrl && (
            <div className="flex items-center justify-between gap-2 rounded-xl border border-[var(--brand)]/30 bg-[var(--brand-soft)] px-3 py-2">
              <div className="flex min-w-0 items-center gap-1.5">
                <Link2 className="h-3.5 w-3.5 shrink-0 text-[var(--brand)]" />
                <code className="font-mono-num truncate text-[11px] text-[var(--brand)]">
                  {latestUrl}
                </code>
              </div>
              <a
                href={latestUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex shrink-0 items-center gap-1 rounded-md bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--brand)] hover:underline"
              >
                <span>打开</span>
                <ExternalLink className="h-3 w-3" />
              </a>
            </div>
          )}
        </div>

        {/* 历史分享列表 */}
        <div className="min-h-0 flex-1 overflow-y-auto px-5 py-4">
          <div className="mb-2.5 flex items-center justify-between text-xs">
            <span className="font-semibold text-[var(--text-secondary)]">
              历史分享链接 ({shares.length})
            </span>
            <button
              type="button"
              onClick={() => void refetch()}
              disabled={isFetching}
              className="inline-flex items-center gap-1 rounded-md px-2 py-1 text-[11px] text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
            >
              <RefreshCw className={`h-3 w-3 ${isFetching ? 'animate-spin' : ''}`} />
              <span>刷新</span>
            </button>
          </div>

          {isLoading ? (
            <div className="flex items-center justify-center py-10 text-xs text-[var(--text-muted)]">
              <Loader2 className="mr-2 h-4 w-4 animate-spin" />
              正在加载分享记录...
            </div>
          ) : shares.length === 0 ? (
            <div className="rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)]/60 p-6 text-center text-xs text-[var(--text-muted)]">
              该线程尚未创建分享链接，点击上方「生成新分享链接」即可生成只读快照。
            </div>
          ) : (
            <div className="space-y-2.5">
              {shares.map((share) => {
                const shareUrl = buildPublicShareUrl(window.location.origin, share.share_token);
                const expired = isShareExpired(share.expires_at);
                const isCopied = copiedId === share.id;
                const isRevoking = revokingId === share.id;

                return (
                  <div
                    key={share.id}
                    className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 text-xs"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex min-w-0 items-center gap-2">
                        <span
                          className={`inline-flex items-center rounded-full px-2 py-0.5 text-[10px] font-medium ${
                            expired
                              ? 'bg-amber-500/12 text-amber-700 dark:text-amber-300'
                              : 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                          }`}
                        >
                          {expired ? '已过期' : '生效中'}
                        </span>
                        <span className="font-mono-num text-[11px] text-[var(--text-muted)]">
                          seq #{share.seq}
                        </span>
                        {share.checkpoint_id && (
                          <span className="font-mono-num truncate text-[10px] text-[var(--text-muted)]">
                            cp: {share.checkpoint_id.slice(0, 12)}
                          </span>
                        )}
                      </div>

                      <div className="flex items-center gap-1">
                        <button
                          type="button"
                          onClick={() => void copyShareUrl(share.id, share.share_token)}
                          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                        >
                          {isCopied ? (
                            <>
                              <Check className="h-3 w-3 text-emerald-500" />
                              <span>已复制</span>
                            </>
                          ) : (
                            <>
                              <Copy className="h-3 w-3" />
                              <span>复制</span>
                            </>
                          )}
                        </button>
                        <a
                          href={shareUrl}
                          target="_blank"
                          rel="noopener noreferrer"
                          className="inline-flex items-center justify-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1 text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                          title="新窗口查看公开快照"
                        >
                          <ExternalLink className="h-3.5 w-3.5" />
                        </a>
                        <button
                          type="button"
                          onClick={() => void handleRevokeShare(share.id)}
                          disabled={isRevoking}
                          className="inline-flex items-center gap-1 rounded-lg border border-rose-500/30 px-2 py-1 text-[11px] font-medium text-rose-600 hover:bg-rose-500/10 disabled:opacity-50"
                          title="撤销该分享链接"
                        >
                          {isRevoking ? (
                            <Loader2 className="h-3 w-3 animate-spin" />
                          ) : (
                            <Trash2 className="h-3 w-3" />
                          )}
                          <span>撤销</span>
                        </button>
                      </div>
                    </div>

                    <div className="mt-2 truncate rounded-lg bg-[var(--bg-subtle)]/70 px-2.5 py-1 font-mono-num text-[11px] text-[var(--text-secondary)]">
                      {shareUrl}
                    </div>

                    <div className="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-1 text-[10px] text-[var(--text-muted)]">
                      <span className="inline-flex items-center gap-1">
                        <CalendarClock className="h-3 w-3" />
                        创建：{formatTime(share.created_at)}
                      </span>
                      {share.expires_at && <span>过期：{formatTime(share.expires_at)}</span>}
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
