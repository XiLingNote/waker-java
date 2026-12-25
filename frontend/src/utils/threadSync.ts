import { wakerApi } from '../api/client';
import type {
  ChatTimelineMessage,
  LocalThreadItem,
  RemoteThreadItem,
  UpsertThreadPayload,
} from '../types/waker';

export const THREADS_STORAGE_KEY = 'waker_java_chat_threads_v1';
export const SCOPED_THREADS_STORAGE_PREFIX = 'waker_java_chat_threads_v2:';

const DEFAULT_TITLES = new Set(['', '新研究对话', '新协作会话']);

/**
 * 解析当前用户作用域对应的本地会话存储 Key：
 * - `userScope === null` 或空串：鉴权尚未就绪/未登录，返回 `null`（禁止读写他人缓存）；
 * - `userScope === undefined`：向后兼容未显式传入作用域的默认调用；
 * - 非空字符串（如 `user.id` 或免鉴权 `'anonymous'`）：按用户隔离分桶存储。
 */
export function resolveThreadsStorageKey(userScope?: string | null): string | null {
  if (userScope === undefined) {
    return THREADS_STORAGE_KEY;
  }
  if (userScope === null) {
    return null;
  }
  const normalized = userScope.trim();
  if (!normalized) {
    return null;
  }
  return `${SCOPED_THREADS_STORAGE_PREFIX}${normalized}`;
}

export function loadLocalThreads(userScope?: string | null): LocalThreadItem[] {
  const storageKey = resolveThreadsStorageKey(userScope);
  if (!storageKey) return [];
  try {
    const raw = localStorage.getItem(storageKey);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as unknown;
    return Array.isArray(parsed) ? sortThreadsForDisplay(parsed as LocalThreadItem[]) : [];
  } catch {
    return [];
  }
}

/**
 * 只读旧版全局共享缓存（v1），仅用于在拉回当前登录用户本人 `/api/threads` 列表后，
 * 按本人已拥有的 `thread_id` 白名单无损恢复本地消息时间线，绝不跨账号混入其他用户的线程。
 */
export function loadLegacySharedThreads(): LocalThreadItem[] {
  try {
    const raw = localStorage.getItem(THREADS_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as unknown;
    return Array.isArray(parsed) ? (parsed as LocalThreadItem[]) : [];
  } catch {
    return [];
  }
}

export function saveLocalThreads(
  threads: LocalThreadItem[],
  maxItems = 60,
  userScope?: string | null,
): void {
  const storageKey = resolveThreadsStorageKey(userScope);
  if (!storageKey) return;
  try {
    localStorage.setItem(storageKey, JSON.stringify(threads.slice(0, maxItems)));
  } catch {
    // 忽略本地存储配额异常
  }
}

/**
 * 判断错误对象或错误消息是否为后端跨用户隔离/不存在抛出的 `Thread not found`。
 */
export function isThreadNotFoundError(errOrMessage: unknown): boolean {
  const raw =
    typeof errOrMessage === 'string'
      ? errOrMessage
      : errOrMessage instanceof Error
        ? errOrMessage.message
        : errOrMessage !== null && errOrMessage !== undefined
          ? String(errOrMessage)
          : '';
  return /thread not found(?::|\b)/i.test(raw);
}

export function extractMessagePreview(
  messages: ChatTimelineMessage[] | undefined,
  fallback?: string,
): string {
  if (messages && messages.length > 0) {
    for (let i = messages.length - 1; i >= 0; i -= 1) {
      const content = (messages[i]?.content || '').replace(/\s+/g, ' ').trim();
      if (content) {
        return content.slice(0, 160);
      }
    }
  }
  return (fallback || '').replace(/\s+/g, ' ').trim().slice(0, 160);
}

function parseTimestamp(iso?: string): number {
  if (!iso) return 0;
  const t = Date.parse(iso);
  return Number.isNaN(t) ? 0 : t;
}

/**
 * 统一线程展示排序：置顶会话优先排在前面，同组内按 updatedAt 倒序排列。
 */
export function sortThreadsForDisplay(threads: readonly LocalThreadItem[]): LocalThreadItem[] {
  return [...threads].sort((a, b) => {
    const aPinned = Boolean(a.pinned);
    const bPinned = Boolean(b.pinned);
    if (aPinned !== bPinned) {
      return aPinned ? -1 : 1;
    }
    const timeDiff = parseTimestamp(b.updatedAt) - parseTimestamp(a.updatedAt);
    if (timeDiff !== 0) {
      return timeDiff;
    }
    return a.threadId.localeCompare(b.threadId);
  });
}

/**
 * 按近期/已归档分区筛选线程，并保持置顶优先与时间倒序。
 */
export function filterThreadsByArchiveState(
  threads: readonly LocalThreadItem[],
  mode: 'active' | 'archived' | 'all',
): LocalThreadItem[] {
  const filtered = threads.filter((t) => {
    const isArchived = Boolean(t.archived);
    if (mode === 'active') return !isArchived;
    if (mode === 'archived') return isArchived;
    return true;
  });
  return sortThreadsForDisplay(filtered);
}

/**
 * 将后端持久化的线程列表与本地缓存合并去重：
 * - 保留本地已缓存的 messages 时间线；
 * - 同步置顶、归档、目标、压缩元信息；
 * - 最终按「置顶优先 + updatedAt 倒序」排列。
 */
export function mergeRemoteThreads(
  localThreads: LocalThreadItem[],
  remoteThreads: RemoteThreadItem[],
  options?: { legacyFallbackThreads?: readonly LocalThreadItem[] },
): LocalThreadItem[] {
  const byId = new Map<string, LocalThreadItem>();
  const legacyMessagesById = new Map<string, ChatTimelineMessage[]>();

  if (options?.legacyFallbackThreads) {
    for (const legacy of options.legacyFallbackThreads) {
      if (legacy?.threadId && Array.isArray(legacy.messages) && legacy.messages.length > 0) {
        legacyMessagesById.set(legacy.threadId, legacy.messages);
      }
    }
  }

  for (const item of localThreads) {
    if (!item?.threadId) continue;
    byId.set(item.threadId, item);
  }

  for (const remote of remoteThreads) {
    if (!remote?.thread_id) continue;
    const remoteUpdatedAt = remote.updated_at || remote.created_at || new Date().toISOString();
    const remoteTitle = (remote.title || '').trim();
    const remoteEmployeeId = (remote.employee_id || '').trim() || 'general-assistant';
    const remoteProjectId = remote.project_id ? remote.project_id.trim() : undefined;
    const remotePreview = (remote.last_message_preview || '').trim() || undefined;
    const remoteSource = (remote.source || '').trim() || undefined;
    const remoteChannelType = (remote.channel_type || '').trim() || undefined;
    const remotePinned = typeof remote.pinned === 'boolean' ? remote.pinned : undefined;
    const remotePinnedAt = remote.pinned_at || undefined;
    const remoteArchived = typeof remote.archived === 'boolean' ? remote.archived : undefined;
    const remoteArchivedAt = remote.archived_at || undefined;
    const remoteGoal = remote.goal !== undefined ? remote.goal : undefined;
    const remoteCompactedAt = remote.compacted_at || undefined;
    const remoteCompactCount =
      typeof remote.compact_count === 'number' ? remote.compact_count : undefined;

    const rescuedMessages = legacyMessagesById.get(remote.thread_id) ?? [];
    const existing = byId.get(remote.thread_id);
    if (!existing) {
      byId.set(remote.thread_id, {
        threadId: remote.thread_id,
        title: remoteTitle || `研究会话 ${remote.thread_id.slice(0, 10)}`,
        employeeId: remoteEmployeeId,
        projectId: remoteProjectId,
        lastMessagePreview: remotePreview,
        source: remoteSource,
        channelType: remoteChannelType,
        pinned: Boolean(remotePinned),
        pinnedAt: remotePinned ? remotePinnedAt : undefined,
        archived: Boolean(remoteArchived),
        archivedAt: remoteArchived ? remoteArchivedAt : undefined,
        goal: remoteGoal ?? null,
        compactedAt: remoteCompactedAt,
        compactCount: remoteCompactCount,
        updatedAt: remoteUpdatedAt,
        messages: rescuedMessages,
      });
      continue;
    }

    const effectiveMessages =
      existing.messages && existing.messages.length > 0 ? existing.messages : rescuedMessages;
    const remoteTs = parseTimestamp(remoteUpdatedAt);
    const localTs = parseTimestamp(existing.updatedAt);
    const localIsDefaultTitle = DEFAULT_TITLES.has((existing.title || '').trim());

    if (remoteTs > localTs) {
      byId.set(remote.thread_id, {
        ...existing,
        messages: effectiveMessages,
        title: remoteTitle || existing.title,
        employeeId: remoteEmployeeId || existing.employeeId,
        projectId: remoteProjectId,
        lastMessagePreview: remotePreview || existing.lastMessagePreview,
        source: remoteSource ?? existing.source,
        channelType: remoteChannelType ?? existing.channelType,
        pinned: remotePinned !== undefined ? remotePinned : existing.pinned,
        pinnedAt:
          remotePinned !== undefined
            ? remotePinned
              ? remotePinnedAt
              : undefined
            : existing.pinnedAt,
        archived: remoteArchived !== undefined ? remoteArchived : existing.archived,
        archivedAt:
          remoteArchived !== undefined
            ? remoteArchived
              ? remoteArchivedAt
              : undefined
            : existing.archivedAt,
        goal: remoteGoal !== undefined ? remoteGoal : existing.goal,
        compactedAt: remoteCompactedAt ?? existing.compactedAt,
        compactCount: remoteCompactCount ?? existing.compactCount,
        updatedAt: remoteUpdatedAt,
      });
    } else {
      byId.set(remote.thread_id, {
        ...existing,
        messages: effectiveMessages,
        title: localIsDefaultTitle && remoteTitle ? remoteTitle : existing.title,
        employeeId: existing.employeeId || remoteEmployeeId,
        projectId: existing.projectId ?? remoteProjectId,
        lastMessagePreview: existing.lastMessagePreview || remotePreview,
        source: existing.source ?? remoteSource,
        channelType: existing.channelType ?? remoteChannelType,
        pinned: existing.pinned !== undefined ? existing.pinned : Boolean(remotePinned),
        pinnedAt: existing.pinnedAt ?? (remotePinned ? remotePinnedAt : undefined),
        archived: existing.archived !== undefined ? existing.archived : Boolean(remoteArchived),
        archivedAt: existing.archivedAt ?? (remoteArchived ? remoteArchivedAt : undefined),
        goal: existing.goal !== undefined ? existing.goal : (remoteGoal ?? null),
        compactedAt: existing.compactedAt ?? remoteCompactedAt,
        compactCount: existing.compactCount ?? remoteCompactCount,
      });
    }
  }

  return sortThreadsForDisplay(Array.from(byId.values()));
}

/**
 * 静默同步线程元数据至后端 /api/threads/{threadId}，失败时优雅降级不阻断本地交互。
 */
export async function syncThreadToServer(
  thread: Pick<
    LocalThreadItem,
    | 'threadId'
    | 'title'
    | 'employeeId'
    | 'projectId'
    | 'messages'
    | 'lastMessagePreview'
    | 'pinned'
    | 'archived'
  > & { updatedAt?: string },
  options?: { includeProjectId?: boolean },
): Promise<void> {
  if (!thread.threadId) return;
  const payload: UpsertThreadPayload = {
    title: thread.title,
    employee_id: thread.employeeId || 'general-assistant',
    last_message_preview: extractMessagePreview(thread.messages, thread.lastMessagePreview),
  };
  if (options?.includeProjectId !== false) {
    payload.project_id = thread.projectId ? thread.projectId : null;
  }
  if (typeof thread.pinned === 'boolean') {
    payload.pinned = thread.pinned;
  }
  if (typeof thread.archived === 'boolean') {
    payload.archived = thread.archived;
  }
  try {
    await wakerApi.upsertThread(thread.threadId, payload);
  } catch {
    // 离线或未登录时优雅降级，保留本地状态
  }
}

/**
 * 静默同步置顶状态至后端，失败时优雅降级不阻断本地交互。
 */
export async function syncThreadPinToServer(threadId: string, pinned: boolean): Promise<void> {
  if (!threadId) return;
  try {
    await wakerApi.pinThread(threadId, pinned);
  } catch {
    try {
      await wakerApi.upsertThread(threadId, { pinned });
    } catch {
      // 忽略离线降级错误
    }
  }
}

/**
 * 静默同步归档状态至后端，失败时优雅降级不阻断本地交互。
 */
export async function syncThreadArchiveToServer(
  threadId: string,
  archived: boolean,
): Promise<void> {
  if (!threadId) return;
  try {
    await wakerApi.archiveThread(threadId, archived);
  } catch {
    try {
      await wakerApi.upsertThread(threadId, { archived });
    } catch {
      // 忽略离线降级错误
    }
  }
}

/**
 * 静默删除后端线程，失败时优雅降级不阻断本地删除。
 */
export async function deleteThreadOnServer(threadId: string): Promise<void> {
  if (!threadId) return;
  try {
    await wakerApi.deleteThread(threadId);
  } catch {
    // 忽略未同步到远端的本地线程删除错误
  }
}
