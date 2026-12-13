import type { ChannelCredentialField, ChannelProviderItem } from '../types/waker';

export const MASKED_SECRET_VALUE = '********';

export function isMaskedSecretValue(value: string | undefined | null): boolean {
  return (value ?? '').trim() === MASKED_SECRET_VALUE;
}

/**
 * 基于后端返回的 credential_fields 和 credential_values 构建动态表单初值。
 * 密码字段若已配置会保留后端返回的脱敏值（"********"），未修改直接提交时后端会自动保留原密钥。
 */
export function buildInitialChannelFormValues(
  provider?: ChannelProviderItem | null,
): Record<string, string> {
  const result: Record<string, string> = {};
  if (!provider) return result;

  const existing = provider.credential_values ?? {};
  const fields = provider.credential_fields ?? [];

  for (const field of fields) {
    const raw = existing[field.name];
    result[field.name] = typeof raw === 'string' ? raw : '';
  }

  return result;
}

export interface ChannelFormSubmission {
  payload: Record<string, string>;
  missingRequired: ChannelCredentialField[];
}

/**
 * 清洗并校验通道凭据表单提交载荷。
 * - 自动对各字段值执行 trim；
 * - 校验 required 字段是否非空（保留 "********" 脱敏占位符视为有效）；
 * - 非必填字段留空时传空字符串，允许用户清空例如 allowed_users 等白名单。
 */
export function prepareChannelFormSubmission(
  fields: ChannelCredentialField[],
  values: Record<string, string>,
): ChannelFormSubmission {
  const payload: Record<string, string> = {};
  const missingRequired: ChannelCredentialField[] = [];

  for (const field of fields) {
    const trimmed = (values[field.name] ?? '').trim();
    if (field.required && !trimmed) {
      missingRequired.push(field);
    }
    payload[field.name] = trimmed;
  }

  return { payload, missingRequired };
}

export function hasChannelFormChanges(
  fields: ChannelCredentialField[],
  current: Record<string, string>,
  initial: Record<string, string>,
): boolean {
  for (const field of fields) {
    const a = (current[field.name] ?? '').trim();
    const b = (initial[field.name] ?? '').trim();
    if (a !== b) return true;
  }
  return false;
}

export interface ChannelPlatformMeta {
  title: string;
  shortLabel: string;
  connectHint: string;
  accentClass: string;
}

export function getChannelPlatformMeta(
  provider: string,
  displayName?: string,
): ChannelPlatformMeta {
  const key = provider.trim().toLowerCase();
  switch (key) {
    case 'dingtalk':
      return {
        title: '钉钉 (DingTalk)',
        shortLabel: '钉钉',
        connectHint: '在钉钉私聊或群聊中 @机器人 发送上述 /connect 指令即可完成绑定。',
        accentClass: 'bg-sky-500/12 text-sky-700 dark:text-sky-300 border-sky-500/25',
      };
    case 'feishu':
      return {
        title: '飞书 (Feishu / Lark)',
        shortLabel: '飞书',
        connectHint: '在飞书私聊或群聊中向机器人发送上述 /connect 指令（群聊需 @机器人）即可完成绑定。',
        accentClass: 'bg-indigo-500/12 text-indigo-700 dark:text-indigo-300 border-indigo-500/25',
      };
    case 'wechat':
      return {
        title: '微信 (WeChat)',
        shortLabel: '微信',
        connectHint: '在微信中向已扫码登录的机器人账号发送上述 /connect 指令即可完成绑定。',
        accentClass: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
      };
    default:
      return {
        title: displayName?.trim() || provider,
        shortLabel: displayName?.trim() || provider,
        connectHint: `在 ${displayName?.trim() || provider} 中向机器人发送上述 /connect 指令即可完成绑定。`,
        accentClass: 'bg-slate-500/12 text-slate-600 dark:text-slate-300 border-slate-500/25',
      };
  }
}

export function getProviderRunBadge(provider: ChannelProviderItem): {
  status: string;
  label: string;
} {
  if (provider.running) {
    return { status: 'active', label: '运行中' };
  }
  if (provider.configured) {
    return { status: 'paused', label: '已配置未运行' };
  }
  return { status: 'disabled', label: '未配置' };
}

export function getProviderConnectionBadge(connectionStatus?: string): {
  status: string;
  label: string;
} {
  const key = (connectionStatus ?? '').trim().toLowerCase();
  if (key === 'connected') {
    return { status: 'connected', label: '已绑定' };
  }
  if (key === 'disconnected') {
    return { status: 'paused', label: '连接已断开' };
  }
  return { status: 'archived', label: '未绑定' };
}

export interface ChannelDiagnosticRow {
  name: string;
  running?: boolean;
  connected?: boolean;
  status?: string;
  lastError?: string | null;
  extraSummary: Array<{ key: string; value: string }>;
}

const KNOWN_DIAGNOSTIC_KEYS = new Set([
  'name',
  'provider',
  'running',
  'connected',
  'status',
  'last_error',
  'lastError',
  'error',
]);

function stringifyCompact(value: unknown): string {
  if (value === null || value === undefined) return '-';
  if (typeof value === 'boolean') return value ? 'true' : 'false';
  if (typeof value === 'number' || typeof value === 'string') return String(value);
  try {
    return JSON.stringify(value);
  } catch {
    return String(value);
  }
}

function toDiagnosticRow(name: string, obj: Record<string, unknown>): ChannelDiagnosticRow {
  const running = typeof obj.running === 'boolean' ? obj.running : undefined;
  const connected = typeof obj.connected === 'boolean' ? obj.connected : undefined;
  const status = typeof obj.status === 'string' ? obj.status : undefined;
  const rawErr = obj.last_error ?? obj.lastError ?? obj.error;
  const lastError = typeof rawErr === 'string' && rawErr.trim() ? rawErr.trim() : null;

  const extraSummary: Array<{ key: string; value: string }> = [];
  for (const [k, v] of Object.entries(obj)) {
    if (KNOWN_DIAGNOSTIC_KEYS.has(k) || v === null || v === undefined || v === '') continue;
    if (typeof v === 'object') continue;
    extraSummary.push({ key: k, value: stringifyCompact(v) });
  }

  return {
    name,
    running,
    connected,
    status,
    lastError,
    extraSummary,
  };
}

/**
 * 将 /api/channels 返回的实时状态 JSON 归一化为结构化诊断行，兼容 channels map / channels array / 顶层扁平结构。
 */
export function extractChannelDiagnostics(
  statusData?: Record<string, unknown> | null,
): ChannelDiagnosticRow[] {
  if (!statusData || typeof statusData !== 'object') return [];

  const channelsField = statusData.channels;
  if (Array.isArray(channelsField)) {
    return channelsField
      .filter((item): item is Record<string, unknown> => Boolean(item) && typeof item === 'object')
      .map((item, idx) => {
        const name =
          (typeof item.provider === 'string' && item.provider) ||
          (typeof item.name === 'string' && item.name) ||
          `channel-${idx + 1}`;
        return toDiagnosticRow(name, item);
      });
  }

  if (channelsField && typeof channelsField === 'object') {
    return Object.entries(channelsField as Record<string, unknown>)
      .filter(([, v]) => Boolean(v) && typeof v === 'object' && !Array.isArray(v))
      .map(([k, v]) => toDiagnosticRow(k, v as Record<string, unknown>));
  }

  // 回退：扫描顶层对象值（排除布尔、数字、字符串元数据）
  return Object.entries(statusData)
    .filter(([, v]) => Boolean(v) && typeof v === 'object' && !Array.isArray(v))
    .map(([k, v]) => toDiagnosticRow(k, v as Record<string, unknown>));
}
