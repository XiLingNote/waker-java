import type {
  MemoryExportItem,
  MemoryImportPayload,
  ThemePreference,
  WorkspaceMode,
} from '../types/waker';

export const THEME_STORAGE_KEY = 'waker-theme';
export const LOCALE_STORAGE_KEY = 'waker-locale';
export const NOTIFICATION_STORAGE_KEY = 'waker-notification-enabled';
export const WORKSPACE_MODE_STORAGE_KEY = 'waker-workspace-mode';

export type LocalePreference = 'zh-CN' | 'en-US';

export type SettingsTabKey =
  | 'models'
  | 'users'
  | 'account'
  | 'appearance'
  | 'notification'
  | 'channels'
  | 'dws'
  | 'memory'
  | 'subagents'
  | 'about'
  | 'security';

export function parseWorkspaceMode(value: unknown): WorkspaceMode | null {
  return value === 'console' || value === 'research' ? value : null;
}

export const MAX_MEMORY_IMPORT_ITEMS = 500;
export const MAX_MEMORY_FACT_LENGTH = 2000;

export function parseThemePreference(value: unknown): ThemePreference | null {
  return value === 'system' || value === 'light' || value === 'dark' ? value : null;
}

export function parseLocalePreference(value: unknown): LocalePreference | null {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim().toLowerCase();
  if (trimmed === 'zh' || trimmed === 'zh-cn') return 'zh-CN';
  if (trimmed === 'en' || trimmed === 'en-us') return 'en-US';
  return null;
}

export function resolveEffectiveDark(theme: ThemePreference): boolean {
  if (theme === 'dark') return true;
  if (theme === 'light') return false;
  if (typeof window !== 'undefined' && typeof window.matchMedia === 'function') {
    return window.matchMedia('(prefers-color-scheme: dark)').matches;
  }
  return false;
}

export function readStoredThemePreference(): ThemePreference {
  try {
    return parseThemePreference(localStorage.getItem(THEME_STORAGE_KEY)) ?? 'system';
  } catch {
    return 'system';
  }
}

export function readStoredLocalePreference(): LocalePreference {
  try {
    return parseLocalePreference(localStorage.getItem(LOCALE_STORAGE_KEY)) ?? 'zh-CN';
  } catch {
    return 'zh-CN';
  }
}

export function isDesktopNotificationSupported(): boolean {
  return typeof window !== 'undefined' && 'Notification' in window;
}

export function getDesktopNotificationPermission(): NotificationPermission | 'unsupported' {
  if (!isDesktopNotificationSupported()) return 'unsupported';
  return Notification.permission;
}

export interface MemorySummaryStats {
  total: number;
  agents: string[];
  avgConfidence: number;
  latestUpdatedAt: string | null;
}

export function computeMemorySummary(items: MemoryExportItem[]): MemorySummaryStats {
  if (!items.length) {
    return { total: 0, agents: [], avgConfidence: 0, latestUpdatedAt: null };
  }
  const agentSet = new Set<string>();
  let confSum = 0;
  let confCount = 0;
  let latestMs = -1;
  let latestIso: string | null = null;

  for (const item of items) {
    agentSet.add((item.agent_name || 'default').trim() || 'default');
    if (typeof item.confidence === 'number' && Number.isFinite(item.confidence)) {
      confSum += item.confidence;
      confCount += 1;
    }
    const ts = item.updated_at || item.last_accessed_at || item.created_at;
    if (ts) {
      const ms = Date.parse(ts);
      if (Number.isFinite(ms) && ms > latestMs) {
        latestMs = ms;
        latestIso = ts;
      }
    }
  }

  return {
    total: items.length,
    agents: [...agentSet].sort(),
    avgConfidence: confCount > 0 ? Math.round((confSum / confCount) * 100) / 100 : 0,
    latestUpdatedAt: latestIso,
  };
}

export function buildMemoryExportFilename(now = new Date()): string {
  const pad = (n: number) => String(n).padStart(2, '0');
  const stamp = `${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}-${pad(now.getHours())}${pad(now.getMinutes())}${pad(now.getSeconds())}`;
  return `waker-memory-backup-${stamp}.json`;
}

export type ParsedMemoryBackupResult =
  | {
      ok: true;
      items: MemoryImportPayload['items'];
      agentCount: number;
    }
  | {
      ok: false;
      error: string;
    };

export function parseMemoryBackupJson(rawText: string): ParsedMemoryBackupResult {
  const trimmed = rawText.trim();
  if (!trimmed) {
    return { ok: false, error: '导入文件内容为空' };
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return { ok: false, error: 'JSON 格式无效，请检查备份文件' };
  }

  let rawList: unknown;
  if (Array.isArray(parsed)) {
    rawList = parsed;
  } else if (parsed && typeof parsed === 'object') {
    const obj = parsed as Record<string, unknown>;
    rawList = Array.isArray(obj.items) ? obj.items : Array.isArray(obj.facts) ? obj.facts : null;
  }

  if (!Array.isArray(rawList)) {
    return { ok: false, error: 'JSON 备份必须包含 items 或 facts 数组' };
  }
  if (rawList.length > MAX_MEMORY_IMPORT_ITEMS) {
    return {
      ok: false,
      error: `记忆条数超出上限（当前 ${rawList.length} 条，最多允许 ${MAX_MEMORY_IMPORT_ITEMS} 条）`,
    };
  }

  const normalized: MemoryImportPayload['items'] = [];
  const agents = new Set<string>();

  for (let i = 0; i < rawList.length; i++) {
    const entry = rawList[i];
    if (!entry || typeof entry !== 'object') {
      return { ok: false, error: `第 ${i + 1} 条记忆格式错误（必须为 JSON 对象）` };
    }
    const rec = entry as Record<string, unknown>;
    const rawTextCandidate =
      typeof rec.fact_text === 'string'
        ? rec.fact_text
        : typeof rec.factText === 'string'
          ? rec.factText
          : typeof rec.content === 'string'
            ? rec.content
            : typeof rec.fact === 'string'
              ? rec.fact
              : '';
    const factText = rawTextCandidate.trim();
    if (!factText) {
      return { ok: false, error: `第 ${i + 1} 条记忆缺少有效的 fact_text 内容` };
    }
    if (factText.length > MAX_MEMORY_FACT_LENGTH) {
      return {
        ok: false,
        error: `第 ${i + 1} 条记忆长度超过 ${MAX_MEMORY_FACT_LENGTH} 字符限制`,
      };
    }

    const rawAgent =
      typeof rec.agent_name === 'string'
        ? rec.agent_name
        : typeof rec.agentName === 'string'
          ? rec.agentName
          : 'default';
    const agentName = rawAgent.trim().toLowerCase() || 'default';
    if (!/^[a-z0-9._-]{1,128}$/.test(agentName)) {
      return { ok: false, error: `第 ${i + 1} 条记忆的 agent_name「${rawAgent}」格式不合法` };
    }

    let confidence: number | undefined;
    if (rec.confidence !== undefined && rec.confidence !== null) {
      if (
        typeof rec.confidence !== 'number' ||
        !Number.isFinite(rec.confidence) ||
        rec.confidence < 0 ||
        rec.confidence > 1
      ) {
        return { ok: false, error: `第 ${i + 1} 条记忆的 confidence 必须在 0 到 1 之间` };
      }
      confidence = rec.confidence;
    }

    const rawBoost = rec.correction_boost ?? rec.correctionBoost;
    let correctionBoost: number | undefined;
    if (rawBoost !== undefined && rawBoost !== null) {
      if (typeof rawBoost !== 'number' || !Number.isFinite(rawBoost) || rawBoost < 0 || rawBoost > 5) {
        return { ok: false, error: `第 ${i + 1} 条记忆的 correction_boost 必须在 0 到 5 之间` };
      }
      correctionBoost = rawBoost;
    }

    const rawHalfLife = rec.half_life_days ?? rec.halfLifeDays;
    let halfLifeDays: number | undefined;
    if (rawHalfLife !== undefined && rawHalfLife !== null) {
      if (
        typeof rawHalfLife !== 'number' ||
        !Number.isFinite(rawHalfLife) ||
        rawHalfLife < 1 ||
        rawHalfLife > 3650
      ) {
        return { ok: false, error: `第 ${i + 1} 条记忆的 half_life_days 必须在 1 到 3650 之间` };
      }
      halfLifeDays = rawHalfLife;
    }

    const metadata =
      rec.metadata && typeof rec.metadata === 'object' && !Array.isArray(rec.metadata)
        ? (rec.metadata as Record<string, unknown>)
        : undefined;

    agents.add(agentName);
    normalized.push({
      agent_name: agentName,
      fact_text: factText,
      ...(confidence !== undefined ? { confidence } : {}),
      ...(correctionBoost !== undefined ? { correction_boost: correctionBoost } : {}),
      ...(halfLifeDays !== undefined ? { half_life_days: halfLifeDays } : {}),
      ...(metadata ? { metadata } : {}),
    });
  }

  return {
    ok: true,
    items: normalized,
    agentCount: agents.size,
  };
}
