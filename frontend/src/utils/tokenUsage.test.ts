import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  TOKEN_USAGE_PRESET_STORAGE_KEY,
  calculateContextUsage,
  extractMessageCitations,
  formatDurationSeconds,
  formatTokenCount,
  loadTokenUsagePreset,
  saveTokenUsagePreset,
} from './tokenUsage';

describe('tokenUsage formatting, context meter, presets, and citation extractor', () => {
  beforeEach(() => {
    const store = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => {
        store.set(k, v);
      },
      removeItem: (k: string) => {
        store.delete(k);
      },
    });
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('formats token counts in full and compact forms', () => {
    expect(formatTokenCount(null)).toBe('-');
    expect(formatTokenCount(0)).toBe('0');
    expect(formatTokenCount(950, true)).toBe('950');
    expect(formatTokenCount(1_250, false)).toBe('1,250');
    expect(formatTokenCount(1_250, true)).toBe('1.25K');
    expect(formatTokenCount(42_600, true)).toBe('42.6K');
    expect(formatTokenCount(1_550_000, true)).toBe('1.55M');
  });

  it('persists and loads 4-tier token usage presets cleanly', () => {
    expect(loadTokenUsagePreset()).toBe('summary');
    saveTokenUsagePreset('debug');
    expect(localStorage.getItem(TOKEN_USAGE_PRESET_STORAGE_KEY)).toBe('debug');
    expect(loadTokenUsagePreset()).toBe('debug');

    localStorage.setItem(TOKEN_USAGE_PRESET_STORAGE_KEY, 'unknown_value');
    expect(loadTokenUsagePreset()).toBe('summary');
  });

  it('formats execution durations in human-readable Chinese labels', () => {
    expect(formatDurationSeconds(null)).toBeNull();
    expect(formatDurationSeconds(420)).toBe('用时 0.4 秒');
    expect(formatDurationSeconds(3200)).toBe('用时 3.2 秒');
    expect(formatDurationSeconds(72_500)).toBe('用时 1 分 12.5 秒');
  });

  it('computes context window utilization percentage and alert level', () => {
    const low = calculateContextUsage(2_000, 1_000_000);
    expect(low.formattedPercentage).toBe('<1%');
    expect(low.level).toBe('normal');

    const warn = calculateContextUsage(70_000, 100_000);
    expect(warn.formattedPercentage).toBe('70%');
    expect(warn.level).toBe('warning');

    const danger = calculateContextUsage(92_000, 100_000);
    expect(danger.formattedPercentage).toBe('92%');
    expect(danger.level).toBe('danger');
  });

  it('extracts deduplicated citations from inline tags, links, footnotes, and knowledge_search tools', () => {
    const content = [
      '根据 [来源: 架构评审白皮书] 与 [cite:官方文档](https://docs.example.com/guide) 可知系统稳定。',
      '再次引用 [来源: 架构评审白皮书] 的延迟结论。',
      '[1]: 性能压测报告 - https://bench.example.com/q4',
    ].join('\n');

    const toolCalls = [
      {
        id: 'tc-1',
        name: 'knowledge_search',
        args: '{"query":"SLA"}',
        result: JSON.stringify({
          results: [
            {
              document_name: '生产 SLA 规范.md',
              snippet: '核心接口可用性目标为 99.95%。',
            },
          ],
        }),
        finished: true,
      },
    ];

    const citations = extractMessageCitations(content, toolCalls);
    expect(citations).toHaveLength(4);

    const whitepaper = citations.find((c) => c.title === '架构评审白皮书');
    expect(whitepaper?.count).toBe(2);
    expect(whitepaper?.kind).toBe('knowledge');

    const officialDoc = citations.find((c) => c.title === '官方文档');
    expect(officialDoc?.url).toBe('https://docs.example.com/guide');
    expect(officialDoc?.domain).toBe('docs.example.com');

    const kbTool = citations.find((c) => c.title === '生产 SLA 规范.md');
    expect(kbTool?.domain).toBe('项目知识库');
    expect(kbTool?.snippet).toContain('99.95%');
  });
});
