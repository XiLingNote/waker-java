import { describe, expect, it } from 'vitest';
import {
  clampConfidence,
  filterMemoryItems,
  formatDiagnosticSummary,
} from '../pages/CapabilitiesMemoryPage';
import { isoToDateTimeLocal } from '../utils/scheduledTaskHelpers';
import { defaultOnceDateTimeLocal, toIsoRunAt } from './ScheduledTasksPanel';

describe('ScheduledTasksPanel helpers', () => {
  it('formats defaultOnceDateTimeLocal as YYYY-MM-DDTHH:mm and respects explicit timezone', () => {
    const fixed = Date.UTC(2026, 11, 16, 5, 35, 0); // 05:35Z -> +10m = 05:45Z = 13:45 Asia/Shanghai
    expect(defaultOnceDateTimeLocal(fixed)).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/);
    expect(defaultOnceDateTimeLocal(fixed, 'Asia/Shanghai')).toBe('2026-12-16T13:45');
    expect(defaultOnceDateTimeLocal(fixed, 'UTC')).toBe('2026-12-16T05:45');
  });

  it('converts datetime-local string using the selected IANA timezone and rejects invalid inputs', () => {
    expect(toIsoRunAt('2026-12-16T13:45', 'Asia/Shanghai')).toBe('2026-12-16T05:45:00.000Z');
    expect(toIsoRunAt('2026-12-16T13:45', 'UTC')).toBe('2026-12-16T13:45:00.000Z');
    expect(isoToDateTimeLocal('2026-12-16T05:45:00.000Z', 'Asia/Shanghai')).toBe(
      '2026-12-16T13:45',
    );
    expect(isoToDateTimeLocal('2026-12-16T05:45:00.000Z', 'UTC')).toBe('2026-12-16T05:45');

    const localIso = toIsoRunAt('2026-12-12T14:30');
    expect(localIso).toBeTruthy();
    expect(localIso?.endsWith('Z')).toBe(true);
    expect(toIsoRunAt('')).toBeNull();
    expect(toIsoRunAt('not-a-date')).toBeNull();
    expect(toIsoRunAt('2026-02-31T10:00', 'Asia/Shanghai')).toBeNull();
    expect(toIsoRunAt('2026-12-16T13:45', 'Invalid/Timezone_Name')).toBeNull();
  });
});

describe('CapabilitiesMemoryPage helpers', () => {
  it('clamps confidence within [0, 1] and falls back on NaN', () => {
    expect(clampConfidence(0.85)).toBe(0.85);
    expect(clampConfidence(1.5)).toBe(1);
    expect(clampConfidence(-0.2)).toBe(0);
    expect(clampConfidence(Number.NaN, 0.85)).toBe(0.85);
  });

  it('filters memory items case-insensitively by keyword', () => {
    const items = [
      {
        id: 'm1',
        fact_text: '偏好使用简体中文输出技术报告',
        confidence: 0.9,
        created_at: '2026-12-16T05:42:00Z',
      },
      {
        id: 'm2',
        fact_text: 'WAKER-MEMORY-20261216 专项标记',
        confidence: 0.85,
        created_at: '2026-12-16T05:42:30Z',
      },
    ];
    expect(filterMemoryItems(items, '')).toHaveLength(2);
    expect(filterMemoryItems(items, 'waker-memory').map((i) => i.id)).toEqual(['m2']);
    expect(filterMemoryItems(items, '简体中文').map((i) => i.id)).toEqual(['m1']);
    expect(filterMemoryItems(items, '不存在的词')).toHaveLength(0);
  });

  it('formats custom skill diagnostic entries with fallback fields', () => {
    const formatted = formatDiagnosticSummary({
      skill: 'custom-analyzer',
      severity: 'ERROR',
      path: 'skills/custom-analyzer/SKILL.md',
      message: 'Frontmatter YAML invalid',
    });
    expect(formatted).toEqual({
      title: 'custom-analyzer',
      level: 'error',
      detail: 'Frontmatter YAML invalid',
      path: 'skills/custom-analyzer/SKILL.md',
    });
  });
});
