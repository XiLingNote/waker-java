import { describe, expect, it } from 'vitest';
import type { OutboxRecord, SignalEvent, SignalSource } from '../types/waker';
import {
  DEFAULT_RELEVANCE_THRESHOLD,
  DELIVERY_CHANNEL_OPTIONS,
  countOutboxByStatus,
  filterOutboxRecords,
  filterSkippedEvents,
  formatDeliveryTargetDisplay,
  formatDigestActionOutcome,
  formatOutboxOutcome,
  formatScoreThreshold,
  getDeliveryChannelLabel,
  getDeliveryTargetHint,
  getDeliveryTargetPlaceholder,
  isOutboxRetryable,
  parseRelevanceThresholdInput,
  resolveEventSourceInfo,
} from './proactiveSignalHelpers';

describe('proactiveSignalHelpers — delivery channel options & helpers', () => {
  it('defines all four supported delivery channels in order', () => {
    expect(DELIVERY_CHANNEL_OPTIONS.map((o) => o.value)).toEqual([
      'web_only',
      'dingtalk',
      'dws',
      'feishu',
    ]);
    expect(getDeliveryChannelLabel('web_only')).toContain('站内');
    expect(getDeliveryChannelLabel('dingtalk')).toContain('钉钉机器人');
    expect(getDeliveryChannelLabel('dws')).toContain('DWS');
    expect(getDeliveryChannelLabel('feishu')).toContain('飞书');
    expect(getDeliveryChannelLabel('custom_im')).toBe('custom_im');
    expect(getDeliveryChannelLabel('')).toBe('仅站内');
  });

  it('returns channel-specific placeholders, hints, and display text', () => {
    expect(getDeliveryTargetPlaceholder('dingtalk')).toContain('manager4993');
    expect(getDeliveryTargetPlaceholder('dws')).toContain('本人');
    expect(getDeliveryTargetPlaceholder('feishu')).toContain('oc_');
    expect(getDeliveryTargetHint('dws')).toContain('默认发给本人');
    expect(getDeliveryTargetHint('feishu')).toContain('ou_');

    expect(formatDeliveryTargetDisplay('web_only', 'abc')).toBe('无需目标');
    expect(formatDeliveryTargetDisplay('dws', '')).toBe('默认本人');
    expect(formatDeliveryTargetDisplay('dws', 'user-1')).toBe('user-1');
    expect(formatDeliveryTargetDisplay('dingtalk', null)).toBe('默认绑定');
  });
});

describe('proactiveSignalHelpers — threshold parsing and score formatting', () => {
  it('validates relevance threshold in [0.0, 1.0] and rounds to 2 decimals', () => {
    expect(parseRelevanceThresholdInput('')).toEqual({
      value: DEFAULT_RELEVANCE_THRESHOLD,
      error: null,
    });
    expect(parseRelevanceThresholdInput('0.725')).toEqual({ value: 0.73, error: null });
    expect(parseRelevanceThresholdInput('0')).toEqual({ value: 0, error: null });
    expect(parseRelevanceThresholdInput('1')).toEqual({ value: 1, error: null });
    expect(parseRelevanceThresholdInput('-0.1').error).toBeTruthy();
    expect(parseRelevanceThresholdInput('1.2').error).toBeTruthy();
    expect(parseRelevanceThresholdInput('abc').error).toBeTruthy();
  });

  it('formats score / threshold cleanly with fallback support', () => {
    expect(formatScoreThreshold(0.1, 0.65)).toBe('0.10 / 0.65');
    expect(formatScoreThreshold(null, 0.65)).toBe('- / 0.65');
    expect(formatScoreThreshold(0.812, undefined, 0.5)).toBe('0.81 / 0.50');
    expect(formatScoreThreshold(0.4, null, null)).toBe('0.40 / -');
  });

  it('resolves event source name and threshold from event or source map', () => {
    const src: SignalSource = {
      id: 'src-1',
      user_id: 'u1',
      project_id: 'p1',
      employee_id: 'emp-1',
      name: 'GitHub Releases',
      source_type: 'git',
      endpoint_url: 'https://example.com',
      config: {},
      relevance_threshold: 0.7,
      delivery_channel: 'dws',
      enabled: true,
      created_at: '2026-12-26T00:00:00Z',
      updated_at: '2026-12-26T00:00:00Z',
    };
    const map = new Map<string, SignalSource>([[src.id, src]]);

    expect(resolveEventSourceInfo({ source_id: 'src-1' }, map)).toEqual({
      sourceName: 'GitHub Releases',
      threshold: 0.7,
    });
    expect(
      resolveEventSourceInfo(
        { source_id: 'src-1', source_name: '覆盖源名', relevance_threshold: 0.4 },
        map,
      ),
    ).toEqual({
      sourceName: '覆盖源名',
      threshold: 0.4,
    });
  });
});

describe('proactiveSignalHelpers — outbox filtering, counting and outcome formatting', () => {
  const makeOutbox = (overrides: Partial<OutboxRecord>): OutboxRecord => ({
    id: 'ob-1',
    user_id: 'u1',
    channel_type: 'dws',
    status: 'pending',
    retry_count: 0,
    max_retries: 5,
    created_at: '2026-12-26T00:00:00Z',
    updated_at: '2026-12-26T00:00:00Z',
    ...overrides,
  });

  it('filters and counts outbox records accurately', () => {
    const records = [
      makeOutbox({ id: '1', status: 'pending' }),
      makeOutbox({ id: '2', status: 'sent', delivery_receipt: 'msg-123' }),
      makeOutbox({ id: '3', status: 'failed', last_error: 'timeout' }),
      makeOutbox({ id: '4', status: 'dead_letter', last_error: 'invalid target' }),
    ];

    expect(countOutboxByStatus(records)).toEqual({
      all: 4,
      pending: 1,
      sent: 1,
      failed: 1,
      dead_letter: 1,
    });
    expect(filterOutboxRecords(records, 'all')).toHaveLength(4);
    expect(filterOutboxRecords(records, 'failed').map((r) => r.id)).toEqual(['3']);
    expect(filterOutboxRecords(records, 'dead_letter').map((r) => r.id)).toEqual(['4']);

    expect(isOutboxRetryable('sent')).toBe(false);
    expect(isOutboxRetryable('failed')).toBe(true);
    expect(isOutboxRetryable('dead_letter')).toBe(true);
    expect(isOutboxRetryable('pending')).toBe(true);
  });

  it('filters skipped events by gate decision and optional project id', () => {
    const sources: SignalSource[] = [
      {
        id: 's1',
        user_id: 'u1',
        project_id: 'p1',
        employee_id: 'emp',
        name: 'S1',
        source_type: 'rss',
        endpoint_url: 'https://a.test',
        config: {},
        enabled: true,
        created_at: '',
        updated_at: '',
      },
      {
        id: 's2',
        user_id: 'u1',
        project_id: 'p2',
        employee_id: 'emp',
        name: 'S2',
        source_type: 'rss',
        endpoint_url: 'https://b.test',
        config: {},
        enabled: true,
        created_at: '',
        updated_at: '',
      },
    ];
    const events: SignalEvent[] = [
      {
        id: 'e1',
        source_id: 's1',
        content_hash: 'h1',
        title: 'Skip P1',
        gate_decision: 'skip',
        gate_reason: 'low score',
        created_at: '',
      },
      {
        id: 'e2',
        source_id: 's2',
        content_hash: 'h2',
        title: 'Skip P2',
        gate_decision: 'skip',
        gate_reason: 'low score',
        created_at: '',
      },
      {
        id: 'e3',
        source_id: 's1',
        content_hash: 'h3',
        title: 'Trigger P1',
        gate_decision: 'trigger',
        gate_reason: 'ok',
        created_at: '',
      },
    ];

    expect(filterSkippedEvents(events, '', sources).map((e) => e.id)).toEqual(['e1', 'e2']);
    expect(filterSkippedEvents(events, 'p1', sources).map((e) => e.id)).toEqual(['e1']);
  });

  it('formats real receipt and error messages for digest actions and outbox retries', () => {
    expect(
      formatDigestActionOutcome('测试信号已生成简报', {
        delivery_channel: 'dws',
        outbox_status: 'sent',
        delivery_receipt: 'rcpt-889',
      }),
    ).toEqual({
      message: '测试信号已生成简报（DWS 私聊 已发送，回执：rcpt-889）',
      level: 'success',
    });

    const failDigest = formatDigestActionOutcome('简报已生成', {
      delivery_channel: 'dingtalk',
      outbox_status: 'failed',
      last_error: 'userId not found',
    });
    expect(failDigest.level).toBe('error');
    expect(failDigest.message).toContain('userId not found');

    const sentOutbox = formatOutboxOutcome('重试完成', {
      status: 'sent',
      channel_type: 'feishu',
      delivery_receipt: 'om_999',
    });
    expect(sentOutbox).toEqual({
      message: '重试完成：已发送（飞书机器人，回执：om_999）',
      level: 'success',
    });

    const dlqOutbox = formatOutboxOutcome('推送结果', {
      status: 'dead_letter',
      channel_type: 'dingtalk',
      last_error: 'bot forbidden',
    });
    expect(dlqOutbox.level).toBe('error');
    expect(dlqOutbox.message).toContain('死信');
    expect(dlqOutbox.message).toContain('bot forbidden');
  });
});
