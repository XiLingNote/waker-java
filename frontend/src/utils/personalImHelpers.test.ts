import { describe, expect, it } from 'vitest';
import type { DwsAutoReplyLogItem, LarkAutoReplyLogItem } from '../types/waker';
import {
  addWatchChatId,
  countPendingDrafts,
  filterUnifiedPersonalImLogs,
  formatCsvIdList,
  getPersonalImPlatformMeta,
  hasWatchChatId,
  mergeUnifiedPersonalImLogs,
  normalizeDwsLogItem,
  normalizeLarkLogItem,
  parseCsvIdList,
  removeWatchChatId,
} from './personalImHelpers';

const DWS_LOGS: DwsAutoReplyLogItem[] = [
  {
    id: 'dws_1',
    event_key: 'evt_d1',
    listen_kind: 'direct',
    conversation_id: 'cid_ding_01',
    sender_open_id: 'uid_alice',
    sender_name: '张三',
    incoming_text: '请问下午的评审会改到几点？',
    reply_text: '您好，下午评审会调整为 15:30 在 3 楼会议室。',
    status: 'draft',
    detail: '',
    created_at: '2026-04-01T10:00:00Z',
    updated_at: '2026-04-01T10:00:05Z',
  },
  {
    id: 'dws_2',
    event_key: 'evt_d2',
    listen_kind: 'at_me',
    conversation_id: 'cid_ding_02',
    sender_open_id: 'uid_bob',
    sender_name: '李四',
    incoming_text: '@我 帮忙看一下发布单',
    reply_text: '已收到，正在核查发布单。',
    status: 'sent',
    detail: '发送成功',
    created_at: '2026-04-01T08:30:00Z',
    updated_at: '2026-04-01T08:30:10Z',
  },
];

const LARK_LOGS: LarkAutoReplyLogItem[] = [
  {
    id: 'lrk_1',
    event_key: 'evt_l1',
    chat_id: 'oc_feishu_100',
    message_id: 'om_msg_1',
    sender_open_id: 'ou_wang',
    sender_name: '王五',
    incoming_text: '本周周报模板发一下',
    reply_text: '周报模板已整理好，稍后发到群里。',
    status: 'draft',
    detail: '',
    created_at: '2026-04-01T11:15:00Z',
    updated_at: '2026-04-01T11:15:02Z',
  },
  {
    id: 'lrk_2',
    event_key: 'evt_l2',
    chat_id: 'oc_feishu_200',
    message_id: 'om_msg_2',
    sender_open_id: 'ou_zhao',
    sender_name: '赵六',
    incoming_text: '收到',
    reply_text: '',
    status: 'skipped',
    detail: '命中免打扰或冷却规则',
    created_at: '2026-04-01T09:15:00Z',
    updated_at: '2026-04-01T09:15:01Z',
  },
  {
    id: 'lrk_3',
    event_key: 'evt_l3',
    chat_id: 'oc_feishu_300',
    message_id: 'om_msg_3',
    sender_open_id: 'ou_sun',
    sender_name: '孙七',
    incoming_text: '线上接口告警了',
    reply_text: '',
    status: 'failed',
    detail: 'lark-cli token expired',
    created_at: '2026-04-01T07:00:00Z',
    updated_at: '2026-04-01T07:00:02Z',
  },
];

describe('personalImHelpers', () => {
  it('normalizes DWS and Lark log items into unified schema', () => {
    const dws = normalizeDwsLogItem(DWS_LOGS[0]);
    expect(dws.key).toBe('dingtalk:dws_1');
    expect(dws.platform).toBe('dingtalk');
    expect(dws.conversationId).toBe('cid_ding_01');
    expect(dws.listenKind).toBe('direct');
    expect(dws.status).toBe('draft');

    const lark = normalizeLarkLogItem(LARK_LOGS[0]);
    expect(lark.key).toBe('feishu:lrk_1');
    expect(lark.platform).toBe('feishu');
    expect(lark.conversationId).toBe('oc_feishu_100');
    expect(lark.messageId).toBe('om_msg_1');
    expect(lark.status).toBe('draft');
  });

  it('merges cross-platform logs sorted by createdAt descending', () => {
    const merged = mergeUnifiedPersonalImLogs(DWS_LOGS, LARK_LOGS);
    expect(merged.map((item) => item.key)).toEqual([
      'feishu:lrk_1', // 11:15
      'dingtalk:dws_1', // 10:00
      'feishu:lrk_2', // 09:15
      'dingtalk:dws_2', // 08:30
      'feishu:lrk_3', // 07:00
    ]);
    expect(countPendingDrafts(merged)).toBe(2);
  });

  it('places items with invalid or empty timestamps at the end deterministically', () => {
    const invalidLog: LarkAutoReplyLogItem = {
      ...LARK_LOGS[0],
      id: 'lrk_bad_ts',
      created_at: '',
    };
    const merged = mergeUnifiedPersonalImLogs([DWS_LOGS[0]], [invalidLog]);
    expect(merged.map((item) => item.id)).toEqual(['dws_1', 'lrk_bad_ts']);
  });

  it('filters unified logs by platform, status, and case-insensitive search query', () => {
    const merged = mergeUnifiedPersonalImLogs(DWS_LOGS, LARK_LOGS);

    expect(filterUnifiedPersonalImLogs(merged, { platform: 'feishu' }).map((i) => i.id)).toEqual([
      'lrk_1',
      'lrk_2',
      'lrk_3',
    ]);

    expect(filterUnifiedPersonalImLogs(merged, { status: 'draft' }).map((i) => i.id)).toEqual([
      'lrk_1',
      'dws_1',
    ]);

    expect(
      filterUnifiedPersonalImLogs(merged, { platform: 'feishu', status: 'draft' }).map((i) => i.id),
    ).toEqual(['lrk_1']);

    expect(filterUnifiedPersonalImLogs(merged, { query: '周报' }).map((i) => i.id)).toEqual([
      'lrk_1',
    ]);

    expect(filterUnifiedPersonalImLogs(merged, { query: 'OC_FEISHU_300' }).map((i) => i.id)).toEqual(
      ['lrk_3'],
    );

    expect(filterUnifiedPersonalImLogs(merged, { query: 'EXPIRED' }).map((i) => i.id)).toEqual([
      'lrk_3',
    ]);

    expect(filterUnifiedPersonalImLogs(merged, { query: '张三' }).map((i) => i.id)).toEqual([
      'dws_1',
    ]);
  });

  it('parses, adds, checks, and removes watch_chat_ids CSV lists cleanly with deduplication', () => {
    expect(parseCsvIdList('oc_1, oc_2，oc_1\noc_3 , ')).toEqual(['oc_1', 'oc_2', 'oc_3']);
    expect(parseCsvIdList('')).toEqual([]);
    expect(formatCsvIdList(['oc_1', ' oc_2 ', ''])).toBe('oc_1, oc_2');

    let current = '';
    current = addWatchChatId(current, 'oc_alpha');
    expect(current).toBe('oc_alpha');
    expect(hasWatchChatId(current, 'oc_alpha')).toBe(true);

    // 追加重复项不会产生重复
    current = addWatchChatId(current, ' oc_alpha ');
    expect(current).toBe('oc_alpha');

    // 追加新项
    current = addWatchChatId(current, 'oc_beta');
    expect(current).toBe('oc_alpha, oc_beta');
    expect(hasWatchChatId(current, 'oc_beta')).toBe(true);

    // 追加空白不破坏已有列表
    expect(addWatchChatId(current, '   ')).toBe('oc_alpha, oc_beta');

    // 移除中间或首尾项
    current = removeWatchChatId('oc_alpha, oc_beta, oc_gamma', 'oc_beta');
    expect(current).toBe('oc_alpha, oc_gamma');
    expect(hasWatchChatId(current, 'oc_beta')).toBe(false);
  });

  it('returns distinct platform metadata for dingtalk and feishu', () => {
    const dt = getPersonalImPlatformMeta('dingtalk');
    const fs = getPersonalImPlatformMeta('feishu');
    expect(dt.shortLabel).toBe('个人钉钉');
    expect(dt.cliLabel).toBe('dws');
    expect(fs.shortLabel).toBe('个人飞书');
    expect(fs.cliLabel).toBe('lark-cli');
    expect(dt.badgeClass).not.toBe(fs.badgeClass);
  });
});
