import type {
  GenerateDigestActionResult,
  OutboxRecord,
  SignalEvent,
  SignalSource,
} from '../types/waker';

export type DeliveryChannelType = 'web_only' | 'dingtalk' | 'dws' | 'feishu';

export interface DeliveryChannelOption {
  value: DeliveryChannelType;
  label: string;
  shortLabel: string;
  description: string;
  targetPlaceholder: string;
  targetHint: string;
  supportsTarget: boolean;
}

export const DEFAULT_RELEVANCE_THRESHOLD = 0.65;
export const MAX_SUMMARIZE_EVENTS = 20;

export const DEFAULT_TEST_SIGNAL_TITLE = '【测试信号】主动感知闭环端到端验证';
export const DEFAULT_TEST_SIGNAL_CONTENT =
  '这是一条手动触发的测试信号，用于验证 RelevanceGate 评估、主动简报生成、Outbox 入队以及真实平台回执返回。';

export const DELIVERY_CHANNEL_OPTIONS: DeliveryChannelOption[] = [
  {
    value: 'web_only',
    label: '仅站内（Web 简报）',
    shortLabel: '仅站内',
    description: '仅生成站内主动简报，不向外部 IM 发送消息',
    targetPlaceholder: '无需填写投递目标',
    targetHint: '仅站内投递，无需填写外部目标参数。',
    supportsTarget: false,
  },
  {
    value: 'dingtalk',
    label: '企业钉钉机器人',
    shortLabel: '钉钉机器人',
    description: '通过企业钉钉机器人推送单聊或群消息',
    targetPlaceholder: 'staffId（如 manager4993）或群 cid',
    targetHint: '请填写钉钉接收人 staffId（如 manager4993）或群 cid；留空时使用默认绑定目标。',
    supportsTarget: true,
  },
  {
    value: 'dws',
    label: '个人钉钉 DWS 私聊',
    shortLabel: 'DWS 私聊',
    description: '通过个人钉钉 DWS 通道发送私聊消息',
    targetPlaceholder: '留空默认发给本人，也可填用户/会话 ID',
    targetHint: 'dws 留空默认发给本人；如需发给指定对象，请填写目标用户 ID 或会话 ID。',
    supportsTarget: true,
  },
  {
    value: 'feishu',
    label: '飞书机器人',
    shortLabel: '飞书机器人',
    description: '通过飞书机器人推送群聊或单聊消息',
    targetPlaceholder: '群聊 oc_... 或用户 ou_...',
    targetHint: '请填写飞书群聊 ID（oc_ 开头）或用户 Open ID（ou_ 开头）；留空时使用默认绑定目标。',
    supportsTarget: true,
  },
];

export function getDeliveryChannelOption(channel?: string | null): DeliveryChannelOption | null {
  const key = (channel ?? '').trim().toLowerCase();
  return DELIVERY_CHANNEL_OPTIONS.find((opt) => opt.value === key) ?? null;
}

export function getDeliveryChannelLabel(channel?: string | null): string {
  const trimmed = (channel ?? '').trim();
  if (!trimmed) return '仅站内';
  const matched = getDeliveryChannelOption(trimmed);
  return matched ? matched.label : trimmed;
}

export function getDeliveryChannelShortLabel(channel?: string | null): string {
  const trimmed = (channel ?? '').trim();
  if (!trimmed) return '仅站内';
  const matched = getDeliveryChannelOption(trimmed);
  return matched ? matched.shortLabel : trimmed;
}

export function getDeliveryTargetPlaceholder(channel?: string | null): string {
  const matched = getDeliveryChannelOption(channel);
  return matched ? matched.targetPlaceholder : '可选投递目标参数';
}

export function getDeliveryTargetHint(channel?: string | null): string {
  const matched = getDeliveryChannelOption(channel);
  return matched ? matched.targetHint : '可选填写外部渠道投递目标参数，留空将尝试使用默认绑定。';
}

export function formatDeliveryTargetDisplay(
  channel?: string | null,
  target?: string | null,
): string {
  const ch = (channel ?? '').trim().toLowerCase();
  const t = (target ?? '').trim();
  if (ch === 'web_only') return '无需目标';
  if (t) return t;
  if (ch === 'dws') return '默认本人';
  return '默认绑定';
}

export function parseRelevanceThresholdInput(raw: string): {
  value: number;
  error: string | null;
} {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { value: DEFAULT_RELEVANCE_THRESHOLD, error: null };
  }
  const num = Number(trimmed);
  if (!Number.isFinite(num)) {
    return { value: DEFAULT_RELEVANCE_THRESHOLD, error: '相关性阈值必须是 0.0 ~ 1.0 之间的数字' };
  }
  if (num < 0 || num > 1) {
    return { value: DEFAULT_RELEVANCE_THRESHOLD, error: '相关性阈值必须在 0.0 ~ 1.0 之间' };
  }
  return { value: Math.round(num * 100) / 100, error: null };
}

export function formatScoreValue(value?: number | null): string {
  if (value === null || value === undefined || !Number.isFinite(value)) return '-';
  return value.toFixed(2);
}

export function formatScoreThreshold(
  score?: number | null,
  threshold?: number | null,
  fallbackThreshold?: number | null,
): string {
  const effectiveThreshold =
    threshold !== null && threshold !== undefined && Number.isFinite(threshold)
      ? threshold
      : fallbackThreshold;
  return `${formatScoreValue(score)} / ${formatScoreValue(effectiveThreshold)}`;
}

export type OutboxStatusFilter = 'all' | 'pending' | 'sent' | 'failed' | 'dead_letter';

export interface OutboxStatusFilterOption {
  value: OutboxStatusFilter;
  label: string;
}

export const OUTBOX_STATUS_FILTER_OPTIONS: OutboxStatusFilterOption[] = [
  { value: 'all', label: '全部' },
  { value: 'pending', label: '待处理' },
  { value: 'sent', label: '已发送' },
  { value: 'failed', label: '失败' },
  { value: 'dead_letter', label: '死信' },
];

export function filterOutboxRecords(
  records: OutboxRecord[],
  status: OutboxStatusFilter,
): OutboxRecord[] {
  if (status === 'all') return records;
  const target = status.toLowerCase();
  return records.filter((rec) => (rec.status ?? '').toLowerCase() === target);
}

export function countOutboxByStatus(
  records: OutboxRecord[],
): Record<OutboxStatusFilter, number> {
  const counts: Record<OutboxStatusFilter, number> = {
    all: records.length,
    pending: 0,
    sent: 0,
    failed: 0,
    dead_letter: 0,
  };
  for (const rec of records) {
    const s = (rec.status ?? '').toLowerCase();
    if (s === 'pending' || s === 'sent' || s === 'failed' || s === 'dead_letter') {
      counts[s] += 1;
    }
  }
  return counts;
}

export function isOutboxRetryable(status?: string | null): boolean {
  return (status ?? '').trim().toLowerCase() !== 'sent';
}

export function filterSkippedEvents(
  events: SignalEvent[],
  projectId: string,
  sources: SignalSource[],
): SignalEvent[] {
  const skipped = events.filter((ev) => (ev.gate_decision ?? '').toLowerCase() === 'skip');
  if (!projectId) return skipped;
  const allowedSourceIds = new Set(
    sources.filter((s) => s.project_id === projectId).map((s) => s.id),
  );
  return skipped.filter((ev) => allowedSourceIds.has(ev.source_id));
}

export function getOutboxStatusText(status?: string | null): string {
  switch ((status ?? '').trim().toLowerCase()) {
    case 'sent':
      return '已发送';
    case 'pending':
      return '待处理';
    case 'failed':
      return '发送失败';
    case 'dead_letter':
      return '死信';
    default:
      return (status ?? '').trim() || '未入队';
  }
}

export function formatDigestActionOutcome(
  prefix: string,
  result: Pick<
    GenerateDigestActionResult,
    'delivery_channel' | 'delivery_target' | 'outbox_status' | 'delivery_receipt' | 'last_error'
  >,
): { message: string; level: 'success' | 'error' } {
  const status = (result.outbox_status ?? '').trim().toLowerCase();
  const channelLabel = getDeliveryChannelShortLabel(result.delivery_channel);
  const receipt = (result.delivery_receipt ?? '').trim();
  const lastError = (result.last_error ?? '').trim();

  if (status === 'failed' || status === 'dead_letter') {
    const errDetail = lastError || '请前往「投递回执与 Outbox」查看详情并重试';
    return {
      message: `${prefix}，但投递${getOutboxStatusText(status)}（${channelLabel}）：${errDetail}`,
      level: 'error',
    };
  }
  if (status === 'sent') {
    return {
      message: `${prefix}（${channelLabel} 已发送${receipt ? `，回执：${receipt}` : ''}）`,
      level: 'success',
    };
  }
  if (status === 'pending') {
    return {
      message: `${prefix}（${channelLabel} 已入队等待投递）`,
      level: 'success',
    };
  }
  return {
    message: `${prefix}（渠道：${channelLabel}${receipt ? `，回执：${receipt}` : ''}）`,
    level: 'success',
  };
}

export function formatOutboxOutcome(
  prefix: string,
  record: Pick<OutboxRecord, 'status' | 'channel_type' | 'delivery_receipt' | 'last_error'>,
): { message: string; level: 'success' | 'error' } {
  const status = (record.status ?? '').trim().toLowerCase();
  const channelLabel = getDeliveryChannelShortLabel(record.channel_type);
  const receipt = (record.delivery_receipt ?? '').trim();
  const lastError = (record.last_error ?? '').trim();

  if (status === 'failed' || status === 'dead_letter') {
    return {
      message: `${prefix}：${getOutboxStatusText(status)}（${channelLabel}）${lastError ? ` - ${lastError}` : ''}`,
      level: 'error',
    };
  }
  if (status === 'sent') {
    return {
      message: `${prefix}：已发送（${channelLabel}${receipt ? `，回执：${receipt}` : ''}）`,
      level: 'success',
    };
  }
  return {
    message: `${prefix}：当前状态 ${getOutboxStatusText(status)}（${channelLabel}）`,
    level: 'success',
  };
}

export function resolveEventSourceInfo(
  ev: Pick<SignalEvent, 'source_id' | 'source_name' | 'relevance_threshold'>,
  sourceMap: Map<string, SignalSource>,
): { sourceName: string; threshold: number | undefined } {
  const source = sourceMap.get(ev.source_id);
  const sourceName = (ev.source_name ?? '').trim() || source?.name || ev.source_id;
  const threshold =
    ev.relevance_threshold !== undefined && ev.relevance_threshold !== null
      ? ev.relevance_threshold
      : source?.relevance_threshold;
  return { sourceName, threshold };
}
