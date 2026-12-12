import { describe, expect, it } from 'vitest';
import {
  MAX_MEMORY_FACT_LENGTH,
  MAX_MEMORY_IMPORT_ITEMS,
  buildMemoryExportFilename,
  computeMemorySummary,
  parseLocalePreference,
  parseMemoryBackupJson,
  parseThemePreference,
} from './settingsHelpers';

describe('settingsHelpers — preferences & memory backup parsing', () => {
  it('parses theme and locale preferences safely', () => {
    expect(parseThemePreference('system')).toBe('system');
    expect(parseThemePreference('dark')).toBe('dark');
    expect(parseThemePreference('light')).toBe('light');
    expect(parseThemePreference('unknown')).toBeNull();

    expect(parseLocalePreference('zh-CN')).toBe('zh-CN');
    expect(parseLocalePreference('zh')).toBe('zh-CN');
    expect(parseLocalePreference('en-US')).toBe('en-US');
    expect(parseLocalePreference('en')).toBe('en-US');
    expect(parseLocalePreference('fr-FR')).toBeNull();
  });

  it('computes memory summary stats and export filename', () => {
    const stats = computeMemorySummary([
      {
        id: 'm1',
        agent_name: 'default',
        fact_text: 'Use Simplified Chinese',
        confidence: 0.9,
        updated_at: '2026-12-10T10:00:00Z',
      },
      {
        id: 'm2',
        agent_name: 'coder',
        fact_text: 'Avoid synchronized with virtual threads',
        confidence: 0.8,
        updated_at: '2026-12-12T04:00:00Z',
      },
    ]);
    expect(stats.total).toBe(2);
    expect(stats.agents).toEqual(['coder', 'default']);
    expect(stats.avgConfidence).toBe(0.85);
    expect(stats.latestUpdatedAt).toBe('2026-12-12T04:00:00Z');

    const filename = buildMemoryExportFilename(new Date(2026, 11, 12, 9, 5, 8));
    expect(filename).toBe('waker-memory-backup-20261212-090508.json');
  });

  it('validates and normalizes valid memory backup JSON formats', () => {
    const res1 = parseMemoryBackupJson(
      JSON.stringify({
        version: 1,
        items: [
          { agent_name: 'Coder', fact_text: 'Prefer ReentrantLock', confidence: 0.92 },
          { content: 'Legacy alias content', correctionBoost: 0.25 },
        ],
      }),
    );
    expect(res1.ok).toBe(true);
    if (res1.ok) {
      expect(res1.items).toHaveLength(2);
      expect(res1.items[0]?.agent_name).toBe('coder');
      expect(res1.items[1]?.agent_name).toBe('default');
      expect(res1.items[1]?.fact_text).toBe('Legacy alias content');
      expect(res1.agentCount).toBe(2);
    }

    const res2 = parseMemoryBackupJson(JSON.stringify([{ fact: 'Array format fact' }]));
    expect(res2.ok).toBe(true);
  });

  it('rejects malformed, oversized, or out-of-range memory backup payloads', () => {
    expect(parseMemoryBackupJson('').ok).toBe(false);
    expect(parseMemoryBackupJson('{bad-json').ok).toBe(false);
    expect(parseMemoryBackupJson(JSON.stringify({ hello: 'world' })).ok).toBe(false);
    expect(parseMemoryBackupJson(JSON.stringify({ items: [{ fact_text: '   ' }] })).ok).toBe(false);
    expect(
      parseMemoryBackupJson(
        JSON.stringify({ items: [{ fact_text: 'a'.repeat(MAX_MEMORY_FACT_LENGTH + 1) }] }),
      ).ok,
    ).toBe(false);
    expect(
      parseMemoryBackupJson(
        JSON.stringify({ items: [{ fact_text: 'ok', confidence: 1.5 }] }),
      ).ok,
    ).toBe(false);

    const tooMany = Array.from({ length: MAX_MEMORY_IMPORT_ITEMS + 1 }, (_, i) => ({
      fact_text: `fact-${i}`,
    }));
    expect(parseMemoryBackupJson(JSON.stringify({ items: tooMany })).ok).toBe(false);
  });
});
