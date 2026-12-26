import { RefreshCw, Search, Send, Trash2 } from 'lucide-react';
import {
  getPersonalImPlatformMeta,
  type PersonalImLogStatusFilter,
  type PersonalImPlatformFilter,
  type UnifiedPersonalImLogItem,
} from '../utils/personalImHelpers';
import { PlatformIcon } from './PlatformIcon';
import { formatTime } from './StatusBadge';

export const PERSONAL_IM_LOG_STATUS_LABELS: Record<string, { label: string; cls: string }> = {
  draft: { label: '待审批草稿', cls: 'bg-amber-500/15 text-amber-600 dark:text-amber-400' },
  sending: { label: '发送中', cls: 'bg-sky-500/15 text-sky-600 dark:text-sky-400' },
  sent: { label: '已发送', cls: 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400' },
  skipped: { label: '已跳过', cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]' },
  failed: { label: '发送失败', cls: 'bg-rose-500/15 text-rose-600 dark:text-rose-400' },
  discarded: { label: '已丢弃', cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]' },
};

export interface PersonalImUnifiedLogsSectionProps {
  filteredLogs: UnifiedPersonalImLogItem[];
  totalCount: number;
  totalPendingDrafts: number;
  isRefreshing: boolean;
  onRefresh: () => void;
  logPlatformFilter: PersonalImPlatformFilter;
  onPlatformFilterChange: (next: PersonalImPlatformFilter) => void;
  logStatusFilter: PersonalImLogStatusFilter;
  onStatusFilterChange: (next: PersonalImLogStatusFilter) => void;
  logSearchQuery: string;
  onSearchQueryChange: (next: string) => void;
  draftEdits: Record<string, string>;
  onDraftEditChange: (key: string, value: string) => void;
  isSendingDraft: boolean;
  onSendDraft: (item: UnifiedPersonalImLogItem, text: string) => void;
  isDiscardingDraft: boolean;
  onDiscardDraft: (item: UnifiedPersonalImLogItem) => void;
}

export function PersonalImUnifiedLogsSection({
  filteredLogs,
  totalCount,
  totalPendingDrafts,
  isRefreshing,
  onRefresh,
  logPlatformFilter,
  onPlatformFilterChange,
  logStatusFilter,
  onStatusFilterChange,
  logSearchQuery,
  onSearchQueryChange,
  draftEdits,
  onDraftEditChange,
  isSendingDraft,
  onSendDraft,
  isDiscardingDraft,
  onDiscardDraft,
}: PersonalImUnifiedLogsSectionProps) {
  return (
    <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3.5 text-xs">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <h4 className="text-sm font-semibold">
            跨平台草稿审批与接管日志（{filteredLogs.length}/{totalCount}）
          </h4>
          {totalPendingDrafts > 0 && (
            <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-[10px] font-semibold text-amber-700 dark:text-amber-300">
              {totalPendingDrafts} 条待审批
            </span>
          )}
        </div>
        <button
          type="button"
          onClick={onRefresh}
          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
        >
          <RefreshCw className={`h-3 w-3 ${isRefreshing ? 'animate-spin' : ''}`} />
          刷新日志
        </button>
      </div>

      {/* 筛选条：平台切换 + 状态筛选 + 关键词搜索 */}
      <div className="flex flex-wrap items-center gap-2">
        <div className="inline-flex rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-0.5">
          {(
            [
              { key: 'all', label: '全部平台' },
              { key: 'dingtalk', label: '个人钉钉' },
              { key: 'feishu', label: '个人飞书' },
            ] as const
          ).map((opt) => (
            <button
              key={opt.key}
              type="button"
              onClick={() => onPlatformFilterChange(opt.key)}
              className={`inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11px] font-medium transition ${
                logPlatformFilter === opt.key
                  ? 'bg-[var(--brand)] text-white'
                  : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
              }`}
            >
              {opt.key !== 'all' && <PlatformIcon platform={opt.key} size={13} />}
              {opt.label}
            </button>
          ))}
        </div>

        <select
          value={logStatusFilter}
          onChange={(e) => onStatusFilterChange(e.target.value as PersonalImLogStatusFilter)}
          aria-label="日志状态筛选"
          className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-[11px] outline-none focus:border-[var(--brand)]"
        >
          <option value="all">全部状态</option>
          <option value="draft">待审批草稿</option>
          <option value="sent">已发送</option>
          <option value="discarded">已丢弃</option>
          <option value="skipped">已跳过</option>
          <option value="failed">发送失败</option>
        </select>

        <div className="relative flex-1 min-w-[180px]">
          <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--text-muted)]" />
          <input
            type="text"
            value={logSearchQuery}
            onChange={(e) => onSearchQueryChange(e.target.value)}
            placeholder="搜索发件人、会话 ID、来信或回复内容..."
            className="w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] py-1.5 pl-8 pr-2.5 text-[11px] outline-none focus:border-[var(--brand)]"
          />
        </div>
      </div>

      {filteredLogs.length === 0 ? (
        <div className="rounded-xl border border-dashed border-[var(--border-subtle)] py-6 text-center text-[var(--text-muted)]">
          {totalCount === 0
            ? '暂无个人助手接管记录（DWS / Lark CLI）。授权个人钉钉或个人飞书并启用接管后，代答消息与草稿会汇总在此；企业机器人渠道（如钉钉机器人）的对话记录请前往左侧「对话」列表查看。'
            : '没有符合当前筛选条件的日志记录。'}
        </div>
      ) : (
        <div className="space-y-2.5 max-h-96 overflow-y-auto pr-1">
          {filteredLogs.map((item) => {
            const platformMeta = getPersonalImPlatformMeta(item.platform);
            const badge = PERSONAL_IM_LOG_STATUS_LABELS[item.status] ?? {
              label: item.status || '未知',
              cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]',
            };
            const isDraft = item.status === 'draft';
            const editedValue = draftEdits[item.key] ?? item.replyText;

            return (
              <div
                key={item.key}
                className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <PlatformIcon platform={item.platform} size={16} />
                    <span
                      className={`inline-flex rounded-md border px-1.5 py-0.5 text-[10px] font-semibold ${platformMeta.badgeClass}`}
                    >
                      {platformMeta.shortLabel}
                    </span>
                    <span className="font-semibold text-[var(--text-primary)]">
                      {item.senderName || item.senderOpenId || '未知发件人'}
                    </span>
                    {item.platform === 'dingtalk' && item.listenKind && (
                      <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                        {item.listenKind === 'at_me' ? '群聊 @我' : '单聊'}
                      </span>
                    )}
                    {item.conversationId && (
                      <span
                        className="max-w-[180px] truncate rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 font-mono text-[10px] text-[var(--text-muted)]"
                        title={item.conversationId}
                      >
                        {item.conversationId}
                      </span>
                    )}
                    <span className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${badge.cls}`}>
                      {badge.label}
                    </span>
                  </div>
                  <span className="text-[11px] text-[var(--text-muted)]">
                    {formatTime(item.createdAt)}
                  </span>
                </div>

                <div className="rounded-lg bg-[var(--bg-subtle)] px-2.5 py-1.5 text-[var(--text-secondary)]">
                  来信：{item.incomingText}
                </div>

                {isDraft ? (
                  <div className="space-y-2">
                    <textarea
                      rows={2}
                      value={editedValue}
                      onChange={(e) => onDraftEditChange(item.key, e.target.value)}
                      className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none focus:border-[var(--brand)]"
                    />
                    <div className="flex items-center justify-end gap-2">
                      <button
                        type="button"
                        disabled={isDiscardingDraft}
                        onClick={() => onDiscardDraft(item)}
                        className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                      >
                        <Trash2 className="h-3 w-3" />
                        丢弃
                      </button>
                      <button
                        type="button"
                        disabled={isSendingDraft || !editedValue.trim()}
                        onClick={() => onSendDraft(item, editedValue)}
                        className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 font-medium text-white hover:opacity-90 disabled:opacity-50"
                      >
                        <Send className="h-3 w-3" />
                        确认发送
                      </button>
                    </div>
                  </div>
                ) : (
                  <>
                    {item.replyText && (
                      <div className="rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5">
                        回复：{item.replyText}
                      </div>
                    )}
                    {item.detail && (
                      <div className="text-[11px] text-[var(--text-muted)]">{item.detail}</div>
                    )}
                  </>
                )}
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
}
