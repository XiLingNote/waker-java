import type {
  DwsAutoReplyLogItem,
  LarkAutoReplyLogItem,
  PersonalImPlatform,
} from '../types/waker';

export type PersonalImPlatformFilter = 'all' | PersonalImPlatform;

export type PersonalImLogStatusFilter =
  | 'all'
  | 'draft'
  | 'sending'
  | 'sent'
  | 'discarded'
  | 'skipped'
  | 'failed';

export interface UnifiedPersonalImLogItem {
  /** 跨平台唯一键，避免两端 log id 撞车 */
  key: string;
  id: string;
  platform: PersonalImPlatform;
  eventKey: string;
  conversationId: string;
  messageId?: string;
  listenKind?: string;
  senderOpenId: string;
  senderName: string;
  incomingText: string;
  replyText: string;
  status: string;
  detail: string;
  createdAt: string;
  updatedAt: string;
}

export interface UnifiedPersonalImLogFilter {
  platform?: PersonalImPlatformFilter;
  status?: PersonalImLogStatusFilter | string;
  query?: string;
}

export interface PersonalImPlatformMeta {
  platform: PersonalImPlatform;
  title: string;
  shortLabel: string;
  cliLabel: string;
  badgeClass: string;
}

export function getPersonalImPlatformMeta(platform: PersonalImPlatform): PersonalImPlatformMeta {
  if (platform === 'feishu') {
    return {
      platform: 'feishu',
      title: '个人飞书 (Lark CLI)',
      shortLabel: '个人飞书',
      cliLabel: 'lark-cli',
      badgeClass: 'bg-teal-500/12 text-teal-700 dark:text-teal-300 border-teal-500/25',
    };
  }
  return {
    platform: 'dingtalk',
    title: '个人钉钉 (DWS)',
    shortLabel: '个人钉钉',
    cliLabel: 'dws',
    badgeClass: 'bg-sky-500/12 text-sky-700 dark:text-sky-300 border-sky-500/25',
  };
}

export function normalizeDwsLogItem(item: DwsAutoReplyLogItem): UnifiedPersonalImLogItem {
  return {
    key: `dingtalk:${item.id}`,
    id: item.id,
    platform: 'dingtalk',
    eventKey: item.event_key ?? '',
    conversationId: item.conversation_id ?? '',
    listenKind: item.listen_kind ?? '',
    senderOpenId: item.sender_open_id ?? '',
    senderName: item.sender_name ?? '',
    incomingText: item.incoming_text ?? '',
    replyText: item.reply_text ?? '',
    status: (item.status ?? '').toLowerCase(),
    detail: item.detail ?? '',
    createdAt: item.created_at ?? '',
    updatedAt: item.updated_at ?? '',
  };
}

export function normalizeLarkLogItem(item: LarkAutoReplyLogItem): UnifiedPersonalImLogItem {
  return {
    key: `feishu:${item.id}`,
    id: item.id,
    platform: 'feishu',
    eventKey: item.event_key ?? '',
    conversationId: item.chat_id ?? '',
    messageId: item.message_id ?? '',
    senderOpenId: item.sender_open_id ?? '',
    senderName: item.sender_name ?? '',
    incomingText: item.incoming_text ?? '',
    replyText: item.reply_text ?? '',
    status: (item.status ?? '').toLowerCase(),
    detail: item.detail ?? '',
    createdAt: item.created_at ?? '',
    updatedAt: item.updated_at ?? '',
  };
}

function parseTimestampMs(raw: string): number {
  if (!raw) return -Infinity;
  const ts = Date.parse(raw);
  return Number.isNaN(ts) ? -Infinity : ts;
}

/**
 * 合并个人钉钉与个人飞书日志，按 createdAt 倒序排列（最新在前）。
 */
export function mergeUnifiedPersonalImLogs(
  dwsLogs: readonly DwsAutoReplyLogItem[] = [],
  larkLogs: readonly LarkAutoReplyLogItem[] = [],
): UnifiedPersonalImLogItem[] {
  const merged: UnifiedPersonalImLogItem[] = [
    ...dwsLogs.map(normalizeDwsLogItem),
    ...larkLogs.map(normalizeLarkLogItem),
  ];

  merged.sort((a, b) => {
    const diff = parseTimestampMs(b.createdAt) - parseTimestampMs(a.createdAt);
    if (diff !== 0 && !Number.isNaN(diff)) {
      return diff;
    }
    return b.key.localeCompare(a.key);
  });

  return merged;
}

/**
 * 按平台、状态、关键词过滤统一日志列表。
 */
export function filterUnifiedPersonalImLogs(
  logs: readonly UnifiedPersonalImLogItem[],
  filter: UnifiedPersonalImLogFilter = {},
): UnifiedPersonalImLogItem[] {
  const platform = filter.platform ?? 'all';
  const status = (filter.status ?? 'all').trim().toLowerCase();
  const q = (filter.query ?? '').trim().toLowerCase();

  return logs.filter((item) => {
    if (platform !== 'all' && item.platform !== platform) {
      return false;
    }
    if (status && status !== 'all' && item.status.toLowerCase() !== status) {
      return false;
    }
    if (q) {
      const haystack = [
        item.senderName,
        item.senderOpenId,
        item.conversationId,
        item.incomingText,
        item.replyText,
        item.detail,
        item.platform === 'feishu' ? '飞书 feishu lark' : '钉钉 dingtalk dws',
      ]
        .join(' ')
        .toLowerCase();
      if (!haystack.includes(q)) {
        return false;
      }
    }
    return true;
  });
}

/**
 * 解析逗号 / 中文逗号 / 换行分隔的 ID 列表，去除空白项并保序去重。
 */
export function parseCsvIdList(raw: string | undefined | null): string[] {
  if (!raw) return [];
  const seen = new Set<string>();
  const result: string[] = [];
  for (const part of raw.split(/[,，\n]/)) {
    const trimmed = part.trim();
    if (!trimmed || seen.has(trimmed)) continue;
    seen.add(trimmed);
    result.push(trimmed);
  }
  return result;
}

export function formatCsvIdList(ids: readonly string[]): string {
  return ids
    .map((id) => id.trim())
    .filter(Boolean)
    .join(', ');
}

export function hasWatchChatId(currentRaw: string, chatId: string): boolean {
  const target = chatId.trim();
  if (!target) return false;
  return parseCsvIdList(currentRaw).includes(target);
}

/**
 * 向关注会话 ID 逗号列表去重追加一个 chatId。
 */
export function addWatchChatId(currentRaw: string, chatId: string): string {
  const target = chatId.trim();
  const list = parseCsvIdList(currentRaw);
  if (!target) return formatCsvIdList(list);
  if (!list.includes(target)) {
    list.push(target);
  }
  return formatCsvIdList(list);
}

/**
 * 从关注会话 ID 逗号列表中移除指定 chatId。
 */
export function removeWatchChatId(currentRaw: string, chatId: string): string {
  const target = chatId.trim();
  const list = parseCsvIdList(currentRaw);
  if (!target) return formatCsvIdList(list);
  return formatCsvIdList(list.filter((id) => id !== target));
}

export function countPendingDrafts(logs: ReadonlyArray<{ status?: string }>): number {
  let count = 0;
  for (const item of logs) {
    if ((item.status ?? '').toLowerCase() === 'draft') {
      count += 1;
    }
  }
  return count;
}
