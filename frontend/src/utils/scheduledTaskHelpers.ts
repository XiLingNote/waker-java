import type { ScheduledTask, ScheduledTaskScheduleType } from '../types/waker';

export type CronPreset = 'hourly' | 'daily' | 'weekly' | 'monthly' | 'custom';
export type Weekday = 'mon' | 'tue' | 'wed' | 'thu' | 'fri' | 'sat' | 'sun';
export type IntervalUnit = 'seconds' | 'minutes' | 'hours';
export type TaskStatusFilter = 'all' | 'active' | 'paused' | 'ended';

export const MIN_INTERVAL_SECONDS = 60;
export const MAX_INTERVAL_SECONDS = 30 * 24 * 3600;

export const WEEKDAYS: Weekday[] = ['mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'];

export const WEEKDAY_LABELS: Record<Weekday, string> = {
  mon: '周一',
  tue: '周二',
  wed: '周三',
  thu: '周四',
  fri: '周五',
  sat: '周六',
  sun: '周日',
};

const WEEKDAY_TO_CRON: Record<Weekday, string> = {
  mon: '1',
  tue: '2',
  wed: '3',
  thu: '4',
  fri: '5',
  sat: '6',
  sun: '0',
};

const CRON_TO_WEEKDAY: Record<string, Weekday> = {
  '0': 'sun',
  '1': 'mon',
  '2': 'tue',
  '3': 'wed',
  '4': 'thu',
  '5': 'fri',
  '6': 'sat',
  '7': 'sun',
  SUN: 'sun',
  MON: 'mon',
  TUE: 'tue',
  WED: 'wed',
  THU: 'thu',
  FRI: 'fri',
  SAT: 'sat',
};

export interface CronParts {
  minute: number;
  hour: number;
  weekdays: Weekday[];
  dayOfMonth: number;
  raw: string;
}

export function pad2(n: number): string {
  return String(Math.trunc(Number.isFinite(n) ? n : 0)).padStart(2, '0');
}

function clampInt(value: number, min: number, max: number, fallback: number): number {
  if (!Number.isFinite(value)) return fallback;
  return Math.max(min, Math.min(max, Math.trunc(value)));
}

export function orderedWeekdays(days: Weekday[]): Weekday[] {
  const set = new Set(days);
  return WEEKDAYS.filter((w) => set.has(w));
}

export function serializeCronPreset(preset: CronPreset, parts: Partial<CronParts>): string {
  const minute = clampInt(parts.minute ?? 0, 0, 59, 0);
  const hour = clampInt(parts.hour ?? 9, 0, 23, 9);
  switch (preset) {
    case 'hourly':
      return `${minute} * * * *`;
    case 'daily':
      return `${minute} ${hour} * * *`;
    case 'weekly': {
      const days = orderedWeekdays(parts.weekdays && parts.weekdays.length > 0 ? parts.weekdays : ['mon']);
      const dow = days.map((d) => WEEKDAY_TO_CRON[d]).join(',');
      return `${minute} ${hour} * * ${dow}`;
    }
    case 'monthly': {
      const dom = clampInt(parts.dayOfMonth ?? 1, 1, 31, 1);
      return `${minute} ${hour} ${dom} * *`;
    }
    case 'custom':
      return (parts.raw ?? '').trim() || '0 9 * * *';
  }
}

function parseCronInt(token: string, min: number, max: number): number | null {
  if (!/^\d+$/.test(token)) return null;
  const num = Number(token);
  return num >= min && num <= max ? num : null;
}

/**
 * Parses both 5-field Unix cron and 6-field Spring cron (with leading "0" seconds)
 * back into preset + parts, falling back to `custom` for advanced expressions.
 */
export function parseCronPreset(rawExpr: string): { preset: CronPreset; parts: CronParts } {
  const expr = (rawExpr ?? '').trim().replace(/\s+/g, ' ');
  const fallback: CronParts = {
    minute: 0,
    hour: 9,
    weekdays: ['mon'],
    dayOfMonth: 1,
    raw: expr || '0 9 * * *',
  };
  if (!expr) {
    return { preset: 'daily', parts: fallback };
  }
  const fields = expr.split(' ');
  let fiveFields = fields;
  if (fields.length === 6 && fields[0] === '0') {
    fiveFields = fields.slice(1);
  } else if (fields.length !== 5) {
    return { preset: 'custom', parts: { ...fallback, raw: expr } };
  }

  const [mF, hF, domF, monF, dowF] = fiveFields;
  const minute = parseCronInt(mF, 0, 59);
  const hour = parseCronInt(hF, 0, 23);
  const dom = parseCronInt(domF, 1, 31);
  const isWildcardDom = domF === '*' || domF === '?';
  const isWildcardDow = dowF === '*' || dowF === '?';

  if (minute !== null && hF === '*' && isWildcardDom && monF === '*' && isWildcardDow) {
    return {
      preset: 'hourly',
      parts: { ...fallback, minute, raw: `${minute} * * * *` },
    };
  }
  if (minute !== null && hour !== null && isWildcardDom && monF === '*' && isWildcardDow) {
    return {
      preset: 'daily',
      parts: { ...fallback, minute, hour, raw: `${minute} ${hour} * * *` },
    };
  }
  if (minute !== null && hour !== null && isWildcardDom && monF === '*' && !isWildcardDow) {
    const tokens = dowF.split(',');
    if (tokens.every((tok) => Boolean(CRON_TO_WEEKDAY[tok.toUpperCase()]))) {
      const days = orderedWeekdays(tokens.map((tok) => CRON_TO_WEEKDAY[tok.toUpperCase()]));
      if (days.length > 0) {
        return {
          preset: 'weekly',
          parts: { ...fallback, minute, hour, weekdays: days, raw: fiveFields.join(' ') },
        };
      }
    }
  }
  if (minute !== null && hour !== null && dom !== null && monF === '*' && isWildcardDow) {
    return {
      preset: 'monthly',
      parts: { ...fallback, minute, hour, dayOfMonth: dom, raw: `${minute} ${hour} ${dom} * *` },
    };
  }
  return { preset: 'custom', parts: { ...fallback, raw: expr } };
}

export function intervalToSeconds(amount: number, unit: IntervalUnit): number {
  const safe = Math.trunc(amount);
  if (unit === 'hours') return safe * 3600;
  if (unit === 'minutes') return safe * 60;
  return safe;
}

export function secondsToInterval(seconds: number): { amount: number; unit: IntervalUnit } {
  if (!Number.isFinite(seconds) || seconds <= 0) {
    return { amount: 30, unit: 'minutes' };
  }
  const intSec = Math.trunc(seconds);
  if (intSec >= 3600 && intSec % 3600 === 0) {
    return { amount: intSec / 3600, unit: 'hours' };
  }
  if (intSec >= 60 && intSec % 60 === 0) {
    return { amount: intSec / 60, unit: 'minutes' };
  }
  return { amount: intSec, unit: 'seconds' };
}

export function validateInterval(amount: number, unit: IntervalUnit): string | null {
  if (!Number.isFinite(amount) || !Number.isInteger(amount) || amount <= 0) {
    return '间隔数值必须为正整数';
  }
  const totalSeconds = intervalToSeconds(amount, unit);
  if (totalSeconds < MIN_INTERVAL_SECONDS) {
    return `间隔周期最短为 ${MIN_INTERVAL_SECONDS} 秒（当前 ${totalSeconds} 秒）`;
  }
  if (totalSeconds > MAX_INTERVAL_SECONDS) {
    return '间隔周期不能超过 30 天（2592000 秒）';
  }
  return null;
}

export function describeIntervalZh(seconds?: number | null): string {
  if (!seconds || seconds <= 0) return '间隔未配置';
  const { amount, unit } = secondsToInterval(seconds);
  if (unit === 'hours') return amount === 1 ? '每小时' : `每 ${amount} 小时`;
  if (unit === 'minutes') return amount === 1 ? '每分钟' : `每 ${amount} 分钟`;
  return `每 ${amount} 秒`;
}

export function describeCronZh(cronExpression: string): string {
  const { preset, parts } = parseCronPreset(cronExpression);
  const hhmm = `${pad2(parts.hour)}:${pad2(parts.minute)}`;
  switch (preset) {
    case 'hourly':
      return `每小时第 ${parts.minute} 分钟`;
    case 'daily':
      return `每天 ${hhmm}`;
    case 'weekly':
      return `每周 ${parts.weekdays.map((d) => WEEKDAY_LABELS[d]).join('、')} ${hhmm}`;
    case 'monthly':
      return `每月 ${parts.dayOfMonth} 日 ${hhmm}`;
    case 'custom':
      return `自定义 Cron: ${cronExpression}`;
  }
}

export function describeTaskScheduleZh(task: Pick<ScheduledTask, 'schedule_type' | 'cron_expression' | 'interval_seconds' | 'run_at' | 'timezone'>): string {
  if (task.schedule_type === 'interval') {
    return `${describeIntervalZh(task.interval_seconds)} (${task.timezone || 'UTC'})`;
  }
  if (task.schedule_type === 'once') {
    return `单次执行 (${task.timezone || 'UTC'})`;
  }
  return `${describeCronZh(task.cron_expression)} (${task.timezone || 'UTC'})`;
}

function buildZonedPartsFormatter(timeZone: string): Intl.DateTimeFormat | null {
  try {
    return new Intl.DateTimeFormat('en-US', {
      timeZone,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hourCycle: 'h23',
    });
  } catch {
    return null;
  }
}

function extractZonedParts(
  utcMs: number,
  formatter: Intl.DateTimeFormat,
): { year: number; month: number; day: number; hour: number; minute: number; second: number } {
  const parts = formatter.formatToParts(new Date(utcMs));
  const map: Record<string, number> = {};
  for (const part of parts) {
    if (part.type !== 'literal') {
      map[part.type] = Number(part.value);
    }
  }
  return {
    year: map.year ?? 1970,
    month: map.month ?? 1,
    day: map.day ?? 1,
    hour: (map.hour ?? 0) % 24,
    minute: map.minute ?? 0,
    second: map.second ?? 0,
  };
}

function zonedOffsetMs(utcMs: number, formatter: Intl.DateTimeFormat): number {
  const p = extractZonedParts(utcMs, formatter);
  const zonedWallAsUtc = Date.UTC(p.year, p.month - 1, p.day, p.hour, p.minute, p.second);
  return zonedWallAsUtc - Math.trunc(utcMs / 1000) * 1000;
}

export function defaultOnceDateTimeLocal(nowMs = Date.now(), timeZone?: string): string {
  const targetMs = nowMs + 10 * 60 * 1000;
  const cleanTz = timeZone?.trim();
  if (cleanTz) {
    const formatter = buildZonedPartsFormatter(cleanTz);
    if (formatter) {
      const p = extractZonedParts(targetMs, formatter);
      return `${p.year}-${pad2(p.month)}-${pad2(p.day)}T${pad2(p.hour)}:${pad2(p.minute)}`;
    }
  }
  const dt = new Date(targetMs);
  return `${dt.getFullYear()}-${pad2(dt.getMonth() + 1)}-${pad2(dt.getDate())}T${pad2(dt.getHours())}:${pad2(dt.getMinutes())}`;
}

export function isoToDateTimeLocal(iso?: string | null, timeZone?: string): string {
  if (!iso) return '';
  const dt = new Date(iso);
  if (Number.isNaN(dt.getTime())) return '';
  const cleanTz = timeZone?.trim();
  if (cleanTz) {
    const formatter = buildZonedPartsFormatter(cleanTz);
    if (formatter) {
      const p = extractZonedParts(dt.getTime(), formatter);
      return `${p.year}-${pad2(p.month)}-${pad2(p.day)}T${pad2(p.hour)}:${pad2(p.minute)}`;
    }
  }
  return `${dt.getFullYear()}-${pad2(dt.getMonth() + 1)}-${pad2(dt.getDate())}T${pad2(dt.getHours())}:${pad2(dt.getMinutes())}`;
}

export function toIsoRunAt(dateTimeLocal: string, timeZone?: string): string | null {
  const trimmed = dateTimeLocal.trim();
  if (!trimmed) return null;

  const cleanTz = timeZone?.trim();
  const localMatch = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?$/.exec(trimmed);
  if (cleanTz && localMatch) {
    const formatter = buildZonedPartsFormatter(cleanTz);
    if (!formatter) {
      return null;
    }
    const year = Number(localMatch[1]);
    const month = Number(localMatch[2]);
    const day = Number(localMatch[3]);
    const hour = Number(localMatch[4]);
    const minute = Number(localMatch[5]);
    const second = localMatch[6] ? Number(localMatch[6]) : 0;

    const wallAsUtcMs = Date.UTC(year, month - 1, day, hour, minute, second);
    const check = new Date(wallAsUtcMs);
    if (
      check.getUTCFullYear() !== year ||
      check.getUTCMonth() + 1 !== month ||
      check.getUTCDate() !== day ||
      check.getUTCHours() !== hour ||
      check.getUTCMinutes() !== minute ||
      check.getUTCSeconds() !== second
    ) {
      return null;
    }

    const firstGuess = wallAsUtcMs - zonedOffsetMs(wallAsUtcMs, formatter);
    const refinedUtcMs = wallAsUtcMs - zonedOffsetMs(firstGuess, formatter);
    return new Date(refinedUtcMs).toISOString();
  }

  const parsed = new Date(trimmed);
  if (Number.isNaN(parsed.getTime())) return null;
  return parsed.toISOString();
}

export function classifyTaskStatusGroup(status: string): Exclude<TaskStatusFilter, 'all'> {
  const s = (status || '').toLowerCase();
  if (s === 'active') return 'active';
  if (s === 'paused') return 'paused';
  return 'ended';
}

export function filterScheduledTasks(
  tasks: ScheduledTask[],
  statusFilter: TaskStatusFilter,
  keyword: string,
): ScheduledTask[] {
  const q = keyword.trim().toLowerCase();
  return tasks.filter((task) => {
    if (statusFilter !== 'all' && classifyTaskStatusGroup(task.status) !== statusFilter) {
      return false;
    }
    if (!q) return true;
    const haystack = [
      task.name,
      task.prompt,
      task.cron_expression,
      task.stop_condition ?? '',
      task.schedule_type,
      task.timezone,
      describeTaskScheduleZh(task),
    ]
      .join(' ')
      .toLowerCase();
    return haystack.includes(q);
  });
}

export interface ScheduledTaskTemplate {
  id: string;
  title: string;
  badge: string;
  description: string;
  scheduleType: ScheduledTaskScheduleType;
  cronPreset?: CronPreset;
  cronParts?: Partial<CronParts>;
  intervalAmount?: number;
  intervalUnit?: IntervalUnit;
  maxRuns?: number;
  stopCondition?: string;
  prompt: string;
}

export const SCHEDULED_TASK_TEMPLATES: ScheduledTaskTemplate[] = [
  {
    id: 'github-trending',
    title: 'GitHub Trending 日榜',
    badge: '每天 09:00',
    description: '追踪开源社区热点项目与技术趋势，输出结构化精选日榜。',
    scheduleType: 'cron',
    cronPreset: 'daily',
    cronParts: { hour: 9, minute: 0 },
    prompt:
      '请整理今日 GitHub Trending 热门开源项目 Top 10（重点关注 AI Agent、Java、TypeScript 与开发者工具方向），列出仓库名、核心亮点、适用场景以及是否值得团队跟进评估，输出为简洁 Markdown 日榜。',
  },
  {
    id: 'daily-tech-news',
    title: '每日科技新闻摘要',
    badge: '每天 08:30',
    description: '汇总过去 24 小时 AI、大模型与云原生领域关键动态。',
    scheduleType: 'cron',
    cronPreset: 'daily',
    cronParts: { hour: 8, minute: 30 },
    prompt:
      '请汇总过去 24 小时内 AI、大语言模型、软件工程与云计算领域最重要的 5-8 条科技新闻。每条包含事件摘要、影响评估与原始来源链接，并在结尾给出 3 条行动建议。',
  },
  {
    id: 'github-issue-triage',
    title: 'GitHub Issue 分诊',
    badge: '每 2 小时',
    description: '定时巡检新提交 Issue，自动归类优先级、模块归属与复现建议。',
    scheduleType: 'interval',
    intervalAmount: 2,
    intervalUnit: 'hours',
    maxRuns: 30,
    stopCondition: '当前仓库无未分诊的新建 Issue 且连续 3 次无新变更',
    prompt:
      '请巡检最近新增且尚未标记优先级的 GitHub Issues：按 Bug / Feature / Question 分类，评估严重程度（P0-P3），指出可能涉及的代码模块，并起草礼貌且清晰的首次回复或追问清单。',
  },
  {
    id: 'weekly-report',
    title: '每周周报',
    badge: '每周五 17:30',
    description: '自动汇总本周里程碑进展、关键产出、风险与下周计划。',
    scheduleType: 'cron',
    cronPreset: 'weekly',
    cronParts: { hour: 17, minute: 30, weekdays: ['fri'] },
    prompt:
      '请基于本周的工作区记录、代码变更与对话上下文，生成一份结构化项目周报：1) 本周核心交付与量化成果；2) 进行中事项与进度百分比；3) 风险阻塞与所需协调支持；4) 下周 Top 3 优先计划。',
  },
];
