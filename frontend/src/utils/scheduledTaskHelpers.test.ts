import { describe, expect, it } from 'vitest';
import type { ScheduledTask } from '../types/waker';
import {
  MAX_INTERVAL_SECONDS,
  MIN_INTERVAL_SECONDS,
  SCHEDULED_TASK_TEMPLATES,
  describeCronZh,
  describeIntervalZh,
  describeTaskScheduleZh,
  filterScheduledTasks,
  intervalToSeconds,
  parseCronPreset,
  secondsToInterval,
  serializeCronPreset,
  validateInterval,
} from './scheduledTaskHelpers';

describe('scheduledTaskHelpers — Cron presets and round-trip parsing', () => {
  it('generates canonical 5-field cron expressions for hourly, daily, weekly, monthly, and custom', () => {
    expect(serializeCronPreset('hourly', { minute: 15 })).toBe('15 * * * *');
    expect(serializeCronPreset('daily', { hour: 9, minute: 30 })).toBe('30 9 * * *');
    expect(
      serializeCronPreset('weekly', { hour: 17, minute: 45, weekdays: ['fri', 'mon'] }),
    ).toBe('45 17 * * 1,5');
    expect(serializeCronPreset('monthly', { hour: 8, minute: 0, dayOfMonth: 15 })).toBe(
      '0 8 15 * *',
    );
    expect(serializeCronPreset('custom', { raw: '*/10 * * * *' })).toBe('*/10 * * * *');
  });

  it('parses both 5-field Unix cron and 6-field Spring cron back to presets', () => {
    const daily6 = parseCronPreset('0 30 9 * * *');
    expect(daily6.preset).toBe('daily');
    expect(daily6.parts.hour).toBe(9);
    expect(daily6.parts.minute).toBe(30);

    const weekly6 = parseCronPreset('0 0 18 * * 1,5');
    expect(weekly6.preset).toBe('weekly');
    expect(weekly6.parts.weekdays).toEqual(['mon', 'fri']);

    const monthly5 = parseCronPreset('5 10 20 * *');
    expect(monthly5.preset).toBe('monthly');
    expect(monthly5.parts.dayOfMonth).toBe(20);

    const hourly5 = parseCronPreset('45 * * * *');
    expect(hourly5.preset).toBe('hourly');
    expect(hourly5.parts.minute).toBe(45);

    const custom = parseCronPreset('*/15 9-18 * * 1-5');
    expect(custom.preset).toBe('custom');
    expect(custom.parts.raw).toBe('*/15 9-18 * * 1-5');
  });

  it('produces readable Chinese descriptions for cron and interval schedules', () => {
    expect(describeCronZh('0 9 * * *')).toBe('每天 09:00');
    expect(describeCronZh('30 17 * * 5')).toBe('每周 周五 17:30');
    expect(describeIntervalZh(300)).toBe('每 5 分钟');
    expect(describeIntervalZh(7200)).toBe('每 2 小时');
    expect(describeIntervalZh(90)).toBe('每 90 秒');
  });
});

describe('scheduledTaskHelpers — interval conversion & validation', () => {
  it('converts between units and seconds cleanly', () => {
    expect(intervalToSeconds(90, 'seconds')).toBe(90);
    expect(intervalToSeconds(5, 'minutes')).toBe(300);
    expect(intervalToSeconds(2, 'hours')).toBe(7200);

    expect(secondsToInterval(7200)).toEqual({ amount: 2, unit: 'hours' });
    expect(secondsToInterval(300)).toEqual({ amount: 5, unit: 'minutes' });
    expect(secondsToInterval(90)).toEqual({ amount: 90, unit: 'seconds' });
  });

  it('enforces minimum 60 seconds and maximum 30 days bounds', () => {
    expect(validateInterval(59, 'seconds')).toContain(String(MIN_INTERVAL_SECONDS));
    expect(validateInterval(60, 'seconds')).toBeNull();
    expect(validateInterval(1, 'minutes')).toBeNull();
    expect(validateInterval(1, 'hours')).toBeNull();
    expect(validateInterval(0, 'minutes')).toBeTruthy();
    expect(validateInterval(1.5, 'minutes')).toBeTruthy();
    expect(validateInterval(MAX_INTERVAL_SECONDS + 1, 'seconds')).toBeTruthy();
  });
});

describe('scheduledTaskHelpers — filtering and quick templates', () => {
  const sampleTasks: ScheduledTask[] = [
    {
      id: 't1',
      user_id: 'u1',
      name: 'GitHub Trending 日榜',
      schedule_type: 'cron',
      cron_expression: '0 0 9 * * *',
      timezone: 'Asia/Shanghai',
      prompt: '整理 GitHub Trending',
      status: 'active',
      created_at: '2026-12-12T00:00:00Z',
      updated_at: '2026-12-12T00:00:00Z',
    },
    {
      id: 't2',
      user_id: 'u1',
      name: 'Issue 分诊',
      schedule_type: 'interval',
      cron_expression: '',
      interval_seconds: 7200,
      timezone: 'UTC',
      prompt: '分诊未标记优先级的 Issue',
      status: 'paused',
      created_at: '2026-12-12T00:00:00Z',
      updated_at: '2026-12-12T00:00:00Z',
    },
    {
      id: 't3',
      user_id: 'u1',
      name: '单次上线复盘',
      schedule_type: 'once',
      cron_expression: '',
      run_at: '2026-12-12T10:00:00Z',
      timezone: 'UTC',
      prompt: '输出复盘总结',
      status: 'completed',
      created_at: '2026-12-12T00:00:00Z',
      updated_at: '2026-12-12T00:00:00Z',
    },
  ];

  it('filters by status tab and keyword', () => {
    expect(filterScheduledTasks(sampleTasks, 'all', '')).toHaveLength(3);
    expect(filterScheduledTasks(sampleTasks, 'active', '').map((t) => t.id)).toEqual(['t1']);
    expect(filterScheduledTasks(sampleTasks, 'paused', '').map((t) => t.id)).toEqual(['t2']);
    expect(filterScheduledTasks(sampleTasks, 'ended', '').map((t) => t.id)).toEqual(['t3']);
    expect(filterScheduledTasks(sampleTasks, 'all', '分诊').map((t) => t.id)).toEqual(['t2']);
    expect(describeTaskScheduleZh(sampleTasks[1])).toContain('每 2 小时');
  });

  it('ships the 4 required quick-create templates', () => {
    const titles = SCHEDULED_TASK_TEMPLATES.map((t) => t.title);
    expect(titles).toEqual([
      'GitHub Trending 日榜',
      '每日科技新闻摘要',
      'GitHub Issue 分诊',
      '每周周报',
    ]);
    for (const tpl of SCHEDULED_TASK_TEMPLATES) {
      expect(tpl.prompt.length).toBeGreaterThan(20);
      if (tpl.scheduleType === 'interval') {
        expect(validateInterval(tpl.intervalAmount ?? 0, tpl.intervalUnit ?? 'seconds')).toBeNull();
      }
    }
  });
});
