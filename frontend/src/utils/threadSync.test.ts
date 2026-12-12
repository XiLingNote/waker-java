import { afterEach, describe, expect, it, vi } from 'vitest';
import { wakerApi } from '../api/client';
import type { LocalThreadItem, RemoteThreadItem } from '../types/waker';
import {
  deleteThreadOnServer,
  extractMessagePreview,
  filterThreadsByArchiveState,
  mergeRemoteThreads,
  sortThreadsForDisplay,
  syncThreadArchiveToServer,
  syncThreadPinToServer,
  syncThreadToServer,
} from './threadSync';

describe('threadSync utilities', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('merges remote and local threads, preserves local messages, and sorts by updatedAt desc', () => {
    const local: LocalThreadItem[] = [
      {
        threadId: 'thr-1',
        title: '新研究对话',
        employeeId: 'general-assistant',
        updatedAt: '2026-12-12T01:00:00Z',
        messages: [
          {
            id: 'm-1',
            role: 'user',
            content: '本地历史消息',
            ts: '2026-12-12T01:00:00Z',
          },
        ],
      },
      {
        threadId: 'thr-local-only',
        title: '离线草稿',
        employeeId: 'ops-oncall',
        updatedAt: '2026-12-12T01:30:00Z',
        messages: [],
      },
    ];

    const remote: RemoteThreadItem[] = [
      {
        thread_id: 'thr-1',
        title: '跨端重命名标题',
        employee_id: 'research-analyst',
        project_id: 'proj-9',
        last_message_preview: '远端最新摘要',
        created_at: '2026-12-12T00:50:00Z',
        updated_at: '2026-12-12T02:00:00Z',
      },
      {
        thread_id: 'thr-remote-only',
        title: '另一台设备的会话',
        employee_id: 'research-analyst',
        project_id: null,
        last_message_preview: '跨设备同步内容',
        created_at: '2026-12-12T02:10:00Z',
        updated_at: '2026-12-12T02:10:00Z',
      },
    ];

    const merged = mergeRemoteThreads(local, remote);
    expect(merged.map((t) => t.threadId)).toEqual(['thr-remote-only', 'thr-1', 'thr-local-only']);

    const mergedThr1 = merged.find((t) => t.threadId === 'thr-1');
    expect(mergedThr1?.title).toBe('跨端重命名标题');
    expect(mergedThr1?.projectId).toBe('proj-9');
    expect(mergedThr1?.employeeId).toBe('research-analyst');
    expect(mergedThr1?.messages).toHaveLength(1);
    expect(mergedThr1?.messages[0]?.content).toBe('本地历史消息');

    const remoteOnly = merged.find((t) => t.threadId === 'thr-remote-only');
    expect(remoteOnly?.lastMessagePreview).toBe('跨设备同步内容');
    expect(remoteOnly?.messages).toEqual([]);
  });

  it('extracts normalized message preview from the latest non-empty message', () => {
    expect(
      extractMessagePreview([
        { id: '1', role: 'user', content: '第一句', ts: '2026-12-12T01:00:00Z' },
        { id: '2', role: 'assistant', content: '  第二句\n带换行  ', ts: '2026-12-12T01:01:00Z' },
      ]),
    ).toBe('第二句 带换行');
  });

  it('degrades gracefully when backend upsert or delete fails', async () => {
    vi.spyOn(wakerApi, 'upsertThread').mockRejectedValue(new Error('Network offline'));
    vi.spyOn(wakerApi, 'deleteThread').mockRejectedValue(new Error('Not found'));

    await expect(
      syncThreadToServer({
        threadId: 'thr-offline',
        title: '本地线程',
        employeeId: 'general-assistant',
        messages: [],
      }),
    ).resolves.toBeUndefined();

    await expect(deleteThreadOnServer('thr-offline')).resolves.toBeUndefined();
  });

  it('sorts pinned threads ahead of newer unpinned threads and filters active vs archived lists', () => {
    const threads: LocalThreadItem[] = [
      {
        threadId: 'thr-new',
        title: '最新普通会话',
        employeeId: 'general-assistant',
        pinned: false,
        archived: false,
        updatedAt: '2026-12-12T04:00:00Z',
        messages: [],
      },
      {
        threadId: 'thr-pinned-old',
        title: '较早置顶会话',
        employeeId: 'research-analyst',
        pinned: true,
        archived: false,
        updatedAt: '2026-12-12T01:00:00Z',
        messages: [],
      },
      {
        threadId: 'thr-archived',
        title: '已归档会话',
        employeeId: 'research-analyst',
        pinned: false,
        archived: true,
        updatedAt: '2026-12-12T05:00:00Z',
        messages: [],
      },
    ];

    expect(sortThreadsForDisplay(threads).map((t) => t.threadId)).toEqual([
      'thr-pinned-old',
      'thr-archived',
      'thr-new',
    ]);
    expect(filterThreadsByArchiveState(threads, 'active').map((t) => t.threadId)).toEqual([
      'thr-pinned-old',
      'thr-new',
    ]);
    expect(filterThreadsByArchiveState(threads, 'archived').map((t) => t.threadId)).toEqual([
      'thr-archived',
    ]);
  });

  it('merges remote pin/archive/goal/compact metadata and degrades gracefully on pin/archive failures', async () => {
    const merged = mergeRemoteThreads([], [
      {
        thread_id: 'thr-a',
        title: '普通会话',
        employee_id: 'general-assistant',
        pinned: false,
        archived: false,
        created_at: '2026-12-12T02:00:00Z',
        updated_at: '2026-12-12T03:00:00Z',
      },
      {
        thread_id: 'thr-b',
        title: '置顶含目标会话',
        employee_id: 'research-analyst',
        pinned: true,
        pinned_at: '2026-12-12T01:30:00Z',
        archived: false,
        goal: { active: true, objective: '完成竞品调研' },
        compact_count: 2,
        compacted_at: '2026-12-12T01:40:00Z',
        created_at: '2026-12-12T01:00:00Z',
        updated_at: '2026-12-12T01:50:00Z',
      },
    ]);

    expect(merged.map((t) => t.threadId)).toEqual(['thr-b', 'thr-a']);
    expect(merged[0]?.pinned).toBe(true);
    expect(merged[0]?.goal?.objective).toBe('完成竞品调研');
    expect(merged[0]?.compactCount).toBe(2);

    vi.spyOn(wakerApi, 'pinThread').mockRejectedValue(new Error('offline'));
    vi.spyOn(wakerApi, 'archiveThread').mockRejectedValue(new Error('offline'));
    vi.spyOn(wakerApi, 'upsertThread').mockRejectedValue(new Error('offline'));

    await expect(syncThreadPinToServer('thr-b', false)).resolves.toBeUndefined();
    await expect(syncThreadArchiveToServer('thr-a', true)).resolves.toBeUndefined();
  });
});
