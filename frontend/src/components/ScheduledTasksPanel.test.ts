import { describe, expect, it } from 'vitest';
import { clampConfidence, formatDiagnosticSummary } from '../pages/CapabilitiesMemoryPage';
import { defaultOnceDateTimeLocal, toIsoRunAt } from './ScheduledTasksPanel';

describe('ScheduledTasksPanel helpers', () => {
  it('formats defaultOnceDateTimeLocal as YYYY-MM-DDTHH:mm', () => {
    const fixed = Date.UTC(2026, 11, 12, 8, 30, 0);
    const value = defaultOnceDateTimeLocal(fixed);
    expect(value).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/);
  });

  it('converts valid datetime-local string to ISO-8601 and rejects invalid inputs', () => {
    const iso = toIsoRunAt('2026-12-12T14:30');
    expect(iso).toBeTruthy();
    expect(iso?.endsWith('Z')).toBe(true);
    expect(toIsoRunAt('')).toBeNull();
    expect(toIsoRunAt('not-a-date')).toBeNull();
  });
});

describe('CapabilitiesMemoryPage helpers', () => {
  it('clamps confidence within [0, 1] and falls back on NaN', () => {
    expect(clampConfidence(0.85)).toBe(0.85);
    expect(clampConfidence(1.5)).toBe(1);
    expect(clampConfidence(-0.2)).toBe(0);
    expect(clampConfidence(Number.NaN, 0.85)).toBe(0.85);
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
