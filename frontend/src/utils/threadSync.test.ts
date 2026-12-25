import { afterEach, describe, expect, it, vi } from 'vitest';
import { wakerApi } from '../api/client';
import type { LocalThreadItem, RemoteThreadItem } from '../types/waker';
import {
  SCOPED_THREADS_STORAGE_PREFIX,
  THREADS_STORAGE_KEY,
  deleteThreadOnServer,
  extractMessagePreview,
  filterThreadsByArchiveState,
  isThreadNotFoundError,
  loadLegacySharedThreads,
  loadLocalThreads,
  mergeRemoteThreads,
  resolveThreadsStorageKey,
  saveLocalThreads,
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

  it('isolates localStorage thread buckets per userScope and blocks unauthenticated reads/writes', () => {
    const store = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => {
        store.set(k, v);
      },
      removeItem: (k: string) => {
        store.delete(k);
      },
      clear: () => store.clear(),
    });

    expect(resolveThreadsStorageKey(null)).toBeNull();
    expect(resolveThreadsStorageKey('  ')).toBeNull();
    expect(resolveThreadsStorageKey('user-a')).toBe(`${SCOPED_THREADS_STORAGE_PREFIX}user-a`);
    expect(resolveThreadsStorageKey(undefined)).toBe(THREADS_STORAGE_KEY);

    const userAThread: LocalThreadItem = {
      threadId: 'thr-user-a-only',
      title: '用户A的私有会话',
      employeeId: 'general-assistant',
      projectId: 'proj-user-a',
      updatedAt: '2026-12-25T01:00:00Z',
      messages: [{ id: '1', role: 'user', content: 'A的秘密', ts: '2026-12-25T01:00:00Z' }],
    };
    const userBThread: LocalThreadItem = {
      threadId: 'thr-user-b-only',
      title: '用户B的私有会话',
      employeeId: 'research-analyst',
      updatedAt: '2026-12-25T02:00:00Z',
      messages: [],
    };

    saveLocalThreads([userAThread], 60, 'user-a');
    saveLocalThreads([userBThread], 60, 'user-b');
    // 未登录态（null）写入应被忽略，读取应为空
    saveLocalThreads([userAThread], 60, null);

    expect(loadLocalThreads(null)).toEqual([]);
    expect(loadLocalThreads('user-a').map((t) => t.threadId)).toEqual(['thr-user-a-only']);
    expect(loadLocalThreads('user-b').map((t) => t.threadId)).toEqual(['thr-user-b-only']);
  });

  it('rescues legacy v1 message history only for threads confirmed in current user remote list', () => {
    const store = new Map<string, string>();
    store.set(
      THREADS_STORAGE_KEY,
      JSON.stringify([
        {
          threadId: 'thr-other-user-stale',
          title: '其他账号残留会话',
          employeeId: 'general-assistant',
          projectId: 'proj-other-user',
          updatedAt: '2026-12-12T05:00:00Z',
          messages: [{ id: 'x', role: 'user', content: '跨账号残留', ts: '2026-12-12T05:00:00Z' }],
        },
        {
          threadId: 'thr-current-user-owned',
          title: '当前账号已有会话',
          employeeId: 'general-assistant',
          updatedAt: '2026-12-25T03:00:00Z',
          messages: [{ id: 'm1', role: 'user', content: '本人历史消息', ts: '2026-12-25T03:00:00Z' }],
        },
      ] satisfies LocalThreadItem[]),
    );
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => {
        store.set(k, v);
      },
      removeItem: (k: string) => {
        store.delete(k);
      },
      clear: () => store.clear(),
    });

    const legacy = loadLegacySharedThreads();
    const remoteForUserB: RemoteThreadItem[] = [
      {
        thread_id: 'thr-current-user-owned',
        title: '当前账号已有会话',
        employee_id: 'general-assistant',
        created_at: '2026-12-25T03:00:00Z',
        updated_at: '2026-12-25T03:05:00Z',
      },
    ];

    const merged = mergeRemoteThreads([], remoteForUserB, { legacyFallbackThreads: legacy });
    expect(merged.map((t) => t.threadId)).toEqual(['thr-current-user-owned']);
    expect(merged[0]?.messages).toHaveLength(1);
    expect(merged[0]?.messages[0]?.content).toBe('本人历史消息');
  });

  it('detects Thread not found errors reliably', () => {
    expect(isThreadNotFoundError('Thread not found: thr-mxjxpt40-crl2ig')).toBe(true);
    expect(isThreadNotFoundError(new Error('Client error: Thread not found: thr-1'))).toBe(true);
    expect(isThreadNotFoundError('Project not found: proj-1')).toBe(false);
    expect(isThreadNotFoundError('network timeout')).toBe(false);
  });
});
