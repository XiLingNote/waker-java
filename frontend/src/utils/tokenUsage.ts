import type { ChatTimelineMessage, ChatToolCall, TokenUsagePreset } from '../types/waker';

export const TOKEN_USAGE_PRESET_STORAGE_KEY = 'waker_token_usage_preset';

export const TOKEN_USAGE_PRESETS: Array<{
  value: TokenUsagePreset;
  label: string;
  description: string;
}> = [
  { value: 'off', label: '关闭', description: '不在顶栏或消息中展开 Token 数值' },
  { value: 'summary', label: '总览', description: '在顶栏展示本会话累计 Token 总量' },
  { value: 'per_turn', label: '每轮', description: '顶栏总览 + 每条助手回复展示输入/输出 Token' },
  { value: 'debug', label: '调试', description: '展示完整模型、缓存命中、估算标记与 Run ID' },
];

export function parseTokenUsagePreset(raw: unknown): TokenUsagePreset | null {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim().toLowerCase();
  if (trimmed === 'off' || trimmed === 'summary' || trimmed === 'per_turn' || trimmed === 'debug') {
    return trimmed;
  }
  return null;
}

export function loadTokenUsagePreset(): TokenUsagePreset {
  try {
    return parseTokenUsagePreset(localStorage.getItem(TOKEN_USAGE_PRESET_STORAGE_KEY)) ?? 'summary';
  } catch {
    return 'summary';
  }
}

export function saveTokenUsagePreset(preset: TokenUsagePreset): void {
  try {
    localStorage.setItem(TOKEN_USAGE_PRESET_STORAGE_KEY, preset);
  } catch {
    // Ignore storage unavailability
  }
}

export function formatTokenCount(count: number | null | undefined, compact = false): string {
  if (count == null || !Number.isFinite(count)) {
    return '-';
  }
  const safe = Math.max(0, Math.round(count));
  if (!compact) {
    return safe.toLocaleString('en-US');
  }
  if (safe >= 1_000_000) {
    return `${(safe / 1_000_000).toFixed(safe >= 10_000_000 ? 1 : 2)}M`;
  }
  if (safe >= 10_000) {
    return `${(safe / 1_000).toFixed(1)}K`;
  }
  if (safe >= 1_000) {
    return `${(safe / 1_000).toFixed(2)}K`;
  }
  return String(safe);
}

export function formatDurationSeconds(durationMs: number | null | undefined): string | null {
  if (durationMs == null || !Number.isFinite(durationMs) || durationMs < 0) {
    return null;
  }
  if (durationMs < 1000) {
    const secs = Math.max(0.1, Math.round((durationMs / 1000) * 10) / 10);
    return `用时 ${secs.toFixed(1)} 秒`;
  }
  const totalSeconds = durationMs / 1000;
  if (totalSeconds < 60) {
    return `用时 ${totalSeconds.toFixed(1)} 秒`;
  }
  const mins = Math.floor(totalSeconds / 60);
  const rem = totalSeconds - mins * 60;
  return `用时 ${mins} 分 ${rem.toFixed(1)} 秒`;
}

export interface ContextWindowMeter {
  usedTokens: number;
  contextWindow: number;
  percentage: number;
  formattedPercentage: string;
  level: 'normal' | 'warning' | 'danger';
}

export function calculateContextUsage(
  contextTokens: number | null | undefined,
  contextWindow: number | null | undefined,
): ContextWindowMeter {
  const safeWindow =
    contextWindow != null && Number.isFinite(contextWindow) && contextWindow > 0
      ? Math.round(contextWindow)
      : 128_000;
  const safeUsed =
    contextTokens != null && Number.isFinite(contextTokens) && contextTokens > 0
      ? Math.round(contextTokens)
      : 0;
  const rawPct = (safeUsed / safeWindow) * 100;
  const clamped = Math.max(0, Math.min(100, rawPct));
  const formatted =
    clamped === 0
      ? '0%'
      : clamped < 1
        ? '<1%'
        : `${clamped >= 10 ? Math.round(clamped) : clamped.toFixed(1)}%`;
  const level: ContextWindowMeter['level'] =
    clamped >= 85 ? 'danger' : clamped >= 65 ? 'warning' : 'normal';
  return {
    usedTokens: safeUsed,
    contextWindow: safeWindow,
    percentage: clamped,
    formattedPercentage: formatted,
    level,
  };
}

/**
 * Fallback local token estimator for offline / pre-sync context window display.
 */
export function estimateLocalMessagesTokens(messages: readonly ChatTimelineMessage[]): number {
  let total = 0;
  for (const m of messages) {
    if (!m || m.role === 'system') continue;
    total += 4 + estimateTextTokens(m.content);
    if (m.reasoning) {
      total += estimateTextTokens(m.reasoning);
    }
  }
  return total;
}

export function estimateTextTokens(text: string | null | undefined): number {
  if (!text) return 0;
  let cjk = 0;
  let other = 0;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if ((code >= 0x4e00 && code <= 0x9fff) || (code >= 0x3000 && code <= 0x303f)) {
      cjk += 1;
    } else {
      other += 1;
    }
  }
  return Math.max(1, Math.ceil(cjk / 1.5 + other / 4));
}

export interface CitationSourceItem {
  id: string;
  title: string;
  kind: 'knowledge' | 'web' | 'document';
  url?: string;
  domain?: string;
  snippet?: string;
  count: number;
}

function safeDomainFromUrl(rawUrl: string): string | undefined {
  try {
    const parsed = new URL(rawUrl);
    return parsed.hostname.replace(/^www\./, '');
  } catch {
    return undefined;
  }
}

/**
 * Extracts knowledge-base citations, inline `[cite:...]` / `[来源:...]` markers, markdown footnote references,
 * and `knowledge_search` / `memory_search` tool results from an assistant message.
 */
export function extractMessageCitations(
  content: string,
  toolCalls?: readonly ChatToolCall[],
): CitationSourceItem[] {
  const byKey = new Map<string, CitationSourceItem>();

  const register = (item: Omit<CitationSourceItem, 'count'>) => {
    const key = `${item.kind}:${(item.url || item.title).toLowerCase()}`;
    const existing = byKey.get(key);
    if (existing) {
      existing.count += 1;
      if (!existing.snippet && item.snippet) {
        existing.snippet = item.snippet;
      }
      return;
    }
    byKey.set(key, { ...item, count: 1 });
  };

  if (content) {
    // 1. [cite:Title](url) or [Title](kb://...) / [Title](doc://...) / [Title](https://...)
    const mdLinkRegex = /\[([^\]]{1,160})\]\(((?:https?:\/\/|kb:\/\/|doc:\/\/|knowledge:\/\/)[^)\s]+)\)/gi;
    let match: RegExpExecArray | null;
    while ((match = mdLinkRegex.exec(content)) !== null) {
      const rawLabel = match[1].trim();
      const url = match[2].trim();
      const isCitePrefix = /^cite\s*[:：]/i.test(rawLabel);
      const isKbScheme = /^(kb|doc|knowledge):\/\//i.test(url);
      const title = rawLabel.replace(/^cite\s*[:：]\s*/i, '').trim() || url;
      register({
        id: `link-${byKey.size + 1}`,
        title,
        kind: isKbScheme ? 'knowledge' : isCitePrefix ? 'web' : 'web',
        url: isKbScheme ? undefined : url,
        domain: isKbScheme ? '项目知识库' : safeDomainFromUrl(url),
      });
    }

    // 2. Explicit inline citation tags: [来源: xxx] / 【来源：xxx】 / [知识库: xxx] / [cite: xxx] (without URL)
    const tagRegex = /(?:\[|【)(?:来源|引用|知识库|文档|cite|source)\s*[:：]\s*([^\]】\n]{2,120})(?:\]|】)(?!\()/gi;
    while ((match = tagRegex.exec(content)) !== null) {
      const label = match[1].trim();
      if (!label) continue;
      register({
        id: `tag-${byKey.size + 1}`,
        title: label,
        kind: 'knowledge',
        domain: '知识库引文',
      });
    }

    // 3. Reference list lines like `[1]: Title - https://...` or `[^1]: 文档名`
    const footnoteRegex = /^\s*\[\^?(\d+)\]\s*[:：]\s*(.+)$/gm;
    while ((match = footnoteRegex.exec(content)) !== null) {
      const refBody = match[2].trim();
      if (!refBody) continue;
      const urlMatch = /(https?:\/\/\S+)/i.exec(refBody);
      const url = urlMatch?.[1]?.replace(/[.,;)]+$/, '');
      const title = url ? refBody.replace(url, '').replace(/[-–—|]+$/, '').trim() || url : refBody;
      register({
        id: `ref-${match[1]}`,
        title: title.slice(0, 120),
        kind: url ? 'web' : 'document',
        url,
        domain: url ? safeDomainFromUrl(url) : '参考来源',
      });
    }
  }

  // 4. Knowledge / memory retrieval tool results
  if (toolCalls && toolCalls.length > 0) {
    for (const tc of toolCalls) {
      const nameLower = (tc.name || '').toLowerCase();
      if (
        !nameLower.includes('knowledge') &&
        !nameLower.includes('memory_search') &&
        !nameLower.includes('search')
      ) {
        continue;
      }
      if (!tc.result || !tc.result.trim()) continue;
      try {
        const parsed = JSON.parse(tc.result) as unknown;
        const rows = Array.isArray(parsed)
          ? parsed
          : typeof parsed === 'object' && parsed !== null
            ? ((parsed as Record<string, unknown>).results ??
                (parsed as Record<string, unknown>).hits ??
                (parsed as Record<string, unknown>).documents ??
                (parsed as Record<string, unknown>).items)
            : null;
        if (Array.isArray(rows)) {
          for (const entry of rows) {
            if (typeof entry !== 'object' || entry === null) continue;
            const rec = entry as Record<string, unknown>;
            const title = String(
              rec.document_name ?? rec.name ?? rec.title ?? rec.source ?? '',
            ).trim();
            if (!title) continue;
            const url = typeof rec.url === 'string' && rec.url.startsWith('http') ? rec.url : undefined;
            const snippet = String(rec.snippet ?? rec.content ?? rec.fact_text ?? rec.excerpt ?? '')
              .trim()
              .slice(0, 220);
            register({
              id: `tool-${tc.id}-${byKey.size + 1}`,
              title,
              kind: url ? 'web' : 'knowledge',
              url,
              domain: url ? safeDomainFromUrl(url) : nameLower.includes('memory') ? '长期记忆' : '项目知识库',
              snippet: snippet || undefined,
            });
          }
        }
      } catch {
        // Non-JSON tool output: ignore gracefully
      }
    }
  }

  return Array.from(byKey.values());
}
