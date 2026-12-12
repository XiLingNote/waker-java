import { wakerApi } from '../api/client';
import type {
  ChatTimelineMessage,
  LocalThreadItem,
  RemoteThreadItem,
  UpsertThreadPayload,
} from '../types/waker';

export const THREADS_STORAGE_KEY = 'waker_java_chat_threads_v1';

const DEFAULT_TITLES = new Set(['', '新研究对话', '新协作会话']);

export function loadLocalThreads(): LocalThreadItem[] {
  try {
    const raw = localStorage.getItem(THREADS_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as unknown;
    return Array.isArray(parsed) ? (parsed as LocalThreadItem[]) : [];
  } catch {
    return [];
  }
}

export function saveLocalThreads(threads: LocalThreadItem[], maxItems = 60): void {
  try {
    localStorage.setItem(THREADS_STORAGE_KEY, JSON.stringify(threads.slice(0, maxItems)));
  } catch {
    // 忽略本地存储配额异常
  }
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
 * 将后端持久化的线程列表与本地缓存合并去重：
 * - 保留本地已缓存的 messages 时间线；
 * - 两端均有记录时以 updatedAt 较新的一方为准，若远端已有自定义标题且本地仍为默认标题则优先采纳远端标题；
 * - 最终按 updatedAt 倒序排列。
 */
export function mergeRemoteThreads(
  localThreads: LocalThreadItem[],
  remoteThreads: RemoteThreadItem[],
): LocalThreadItem[] {
  const byId = new Map<string, LocalThreadItem>();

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

    const existing = byId.get(remote.thread_id);
    if (!existing) {
      byId.set(remote.thread_id, {
        threadId: remote.thread_id,
        title: remoteTitle || `研究会话 ${remote.thread_id.slice(0, 10)}`,
        employeeId: remoteEmployeeId,
        projectId: remoteProjectId,
        lastMessagePreview: remotePreview,
        updatedAt: remoteUpdatedAt,
        messages: [],
      });
      continue;
    }

    const remoteTs = parseTimestamp(remoteUpdatedAt);
    const localTs = parseTimestamp(existing.updatedAt);
    const localIsDefaultTitle = DEFAULT_TITLES.has((existing.title || '').trim());

    if (remoteTs > localTs) {
      byId.set(remote.thread_id, {
        ...existing,
        title: remoteTitle || existing.title,
        employeeId: remoteEmployeeId || existing.employeeId,
        projectId: remoteProjectId,
        lastMessagePreview: remotePreview || existing.lastMessagePreview,
        updatedAt: remoteUpdatedAt,
      });
    } else {
      byId.set(remote.thread_id, {
        ...existing,
        title: localIsDefaultTitle && remoteTitle ? remoteTitle : existing.title,
        employeeId: existing.employeeId || remoteEmployeeId,
        projectId: existing.projectId ?? remoteProjectId,
        lastMessagePreview: existing.lastMessagePreview || remotePreview,
      });
    }
  }

  return Array.from(byId.values()).sort(
    (a, b) => parseTimestamp(b.updatedAt) - parseTimestamp(a.updatedAt),
  );
}

/**
 * 静默同步线程元数据至后端 /api/threads/{threadId}，失败时优雅降级不阻断本地交互。
 */
export async function syncThreadToServer(
  thread: Pick<
    LocalThreadItem,
    'threadId' | 'title' | 'employeeId' | 'projectId' | 'messages' | 'lastMessagePreview'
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
  try {
    await wakerApi.upsertThread(thread.threadId, payload);
  } catch {
    // 离线或未登录时优雅降级，保留本地状态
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
