import {
  navigateOrOpenTab,
  openHtmlInSandboxedTab,
  openPlaceholderTab,
  openTextInUtf8Tab,
  prepareHtmlPreview,
} from '../utils/htmlPreview';
import type {
  AdminUserItem,
  ArtifactItem,
  AuthSession,
  AuthUser,
  ChannelConnection,
  ChannelProviderInfo,
  ConsoleRunsResponse,
  CreateScheduledTaskPayload,
  CreateSubagentBatchPayload,
  CustomSkillDiagnostic,
  DigitalEmployee,
  DwsAutoReplyLogItem,
  DwsAutoReplyLogsResponse,
  DwsAutoReplySettings,
  DwsDeviceLoginSnapshot,
  DwsRuntimeState,
  DwsStatusResponse,
  FeaturesInfo,
  GenerateDigestActionResult,
  HealthInfo,
  HitlExecutionOutcome,
  InputPolishResult,
  KnowledgeCatalogResponse,
  LarkAssistantSettings,
  LarkAuthSessionInfo,
  LarkAutoReplyLogItem,
  LarkAutoReplyLogsResponse,
  LarkChatListResponse,
  LarkProfileClearResult,
  LarkProfileInitResult,
  LarkRuntimeState,
  LarkStatusInfo,
  McpHealthReport,
  McpServer,
  MemoryClearResult,
  MemoryExportBackup,
  MemoryImportPayload,
  MemoryImportResult,
  MemoryItem,
  MemoryMarkdownResponse,
  ModelInfo,
  OutboxRecord,
  PatItem,
  PeerReviewItem,
  ProactiveDigest,
  ProjectConfig,
  ProjectDocument,
  ProjectRecord,
  ProjectThreadMeta,
  PromoteFromThreadPayload,
  PromoteFromThreadResult,
  PublicShareSnapshot,
  RemoteThreadItem,
  ResolvedModelInfo,
  RevokeSessionGrantsResult,
  RunFeedbackListResponse,
  RunFeedbackRecord,
  RunFeedbackStats,
  ScheduledTask,
  ScheduledTaskRun,
  SetupStatus,
  ShareRecord,
  SignalEvent,
  SignalIngestionResult,
  SignalSource,
  SkillDocument,
  SkillMetadata,
  SubagentBatchDetail,
  SubagentBatchSummary,
  TeamTask,
  ThreadCompactResult,
  ThreadGoalResponse,
  ThreadUsageResponse,
  ThreadWorkspaceChangesResponse,
  ToolApproval,
  UpdateDwsAutoReplySettingsPayload,
  UpdateLarkAssistantSettingsPayload,
  UpdateScheduledTaskPayload,
  UploadFileInfo,
  UploadLimits,
  UpsertThreadPayload,
  UsageSummaryResponse,
  UserPreferences,
  WechatQrSession,
} from '../types/waker';

const TOKEN_STORAGE_KEY = 'waker_access_token';

export function getStoredAccessToken(): string | null {
  try {
    return localStorage.getItem(TOKEN_STORAGE_KEY);
  } catch {
    return null;
  }
}

export function setStoredAccessToken(token: string | null): void {
  try {
    if (token && token.trim()) {
      localStorage.setItem(TOKEN_STORAGE_KEY, token.trim());
    } else {
      localStorage.removeItem(TOKEN_STORAGE_KEY);
    }
  } catch {
    // Ignore storage unavailability
  }
}

export class ApiError extends Error {
  status: number;
  code?: string;
  traceId?: string;

  constructor(message: string, status: number, code?: string, traceId?: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.traceId = traceId;
  }
}

export async function apiRequest<T>(url: string, options: RequestInit = {}): Promise<T> {
  const isFormData = options.body instanceof FormData;
  const token = getStoredAccessToken();
  const headers: Record<string, string> = {
    ...(isFormData ? {} : { 'Content-Type': 'application/json' }),
    ...(token ? { Authorization: `Bearer ${token}` } : {}),
    ...((options.headers as Record<string, string> | undefined) ?? {}),
  };

  const resp = await fetch(url, {
    credentials: 'same-origin',
    ...options,
    headers,
  });

  if (resp.status === 204) {
    return undefined as T;
  }

  const text = await resp.text();
  let data: unknown = {};
  try {
    data = text ? JSON.parse(text) : {};
  } catch {
    data = { message: text };
  }

  if (!resp.ok) {
    const obj = (typeof data === 'object' && data !== null ? data : {}) as Record<string, unknown>;
    const msg =
      (typeof obj.message === 'string' && obj.message) ||
      (typeof obj.detail === 'string' && obj.detail) ||
      (typeof obj.error === 'string' && obj.error) ||
      `HTTP ${resp.status}`;
    const errCode = typeof obj.error === 'string' ? obj.error : undefined;
    const traceId = typeof obj.trace_id === 'string' ? obj.trace_id : undefined;

    if (
      resp.status === 401 &&
      !url.includes('/api/auth/login') &&
      !url.includes('/api/auth/initialize') &&
      !url.includes('/api/auth/register')
    ) {
      window.dispatchEvent(new CustomEvent('waker:auth-required', { detail: msg }));
    }
    throw new ApiError(msg, resp.status, errCode, traceId);
  }

  return data as T;
}

function buildAuthHeaders(extra?: Record<string, string>): Record<string, string> {
  const token = getStoredAccessToken();
  return {
    ...(token ? { Authorization: `Bearer ${token}` } : {}),
    ...(extra ?? {}),
  };
}

function parseFilenameFromDisposition(header: string | null): string | undefined {
  if (!header) return undefined;
  const utf8Match = /filename\*\s*=\s*UTF-8''([^;]+)/i.exec(header);
  if (utf8Match?.[1]) {
    try {
      return decodeURIComponent(utf8Match[1].trim());
    } catch {
      return utf8Match[1].trim();
    }
  }
  const plainMatch = /filename\s*=\s*"?([^";]+)"?/i.exec(header);
  return plainMatch?.[1]?.trim() || undefined;
}

export async function fetchAuthorizedResponse(
  url: string,
  options: RequestInit = {},
): Promise<Response> {
  const headers = buildAuthHeaders(options.headers as Record<string, string> | undefined);
  const resp = await fetch(url, {
    credentials: 'same-origin',
    ...options,
    headers,
  });

  if (!resp.ok) {
    const text = await resp.text();
    let msg = `HTTP ${resp.status}`;
    let errCode: string | undefined;
    let traceId: string | undefined;
    try {
      const parsed = text ? (JSON.parse(text) as Record<string, unknown>) : {};
      msg =
        (typeof parsed.message === 'string' && parsed.message) ||
        (typeof parsed.detail === 'string' && parsed.detail) ||
        (typeof parsed.error === 'string' && parsed.error) ||
        msg;
      errCode = typeof parsed.error === 'string' ? parsed.error : undefined;
      traceId = typeof parsed.trace_id === 'string' ? parsed.trace_id : undefined;
    } catch {
      if (text.trim()) msg = text.trim();
    }
    if (resp.status === 401) {
      window.dispatchEvent(new CustomEvent('waker:auth-required', { detail: msg }));
    }
    throw new ApiError(msg, resp.status, errCode, traceId);
  }
  return resp;
}

export async function fetchAuthorizedText(url: string): Promise<string> {
  const resp = await fetchAuthorizedResponse(url);
  return resp.text();
}

export async function fetchAuthorizedTextWithMeta(
  url: string,
): Promise<{ text: string; etag?: string; contentType: string }> {
  const resp = await fetchAuthorizedResponse(url);
  const contentType = resp.headers.get('Content-Type') || 'text/plain';
  const rawEtag = resp.headers.get('ETag');
  const etag = rawEtag ? rawEtag.replace(/^W\//i, '').replace(/^"+|"+$/g, '').trim() : undefined;
  const text = await resp.text();
  return { text, etag: etag || undefined, contentType };
}

export async function fetchAuthorizedBlob(
  url: string,
): Promise<{ blob: Blob; contentType: string; filename?: string }> {
  const resp = await fetchAuthorizedResponse(url);
  const contentType = resp.headers.get('Content-Type') || 'application/octet-stream';
  const filename = parseFilenameFromDisposition(resp.headers.get('Content-Disposition'));
  const blob = await resp.blob();
  return { blob, contentType, filename };
}

export async function openAuthorizedInNewTab(url: string): Promise<void> {
  // Open the tab synchronously within the user gesture, then fill it after the authorized fetch.
  const placeholder = openPlaceholderTab();
  try {
    await fillAuthorizedPreview(url, placeholder);
  } catch (err) {
    placeholder?.close();
    throw err;
  }
}

async function fillAuthorizedPreview(url: string, placeholder: Window | null): Promise<void> {
  const { blob, contentType, filename } = await fetchAuthorizedBlob(url);
  const lowerMime = contentType.toLowerCase();
  const cleanUrlPath = url.split('?')[0].toLowerCase();
  const isHtmlContent =
    lowerMime.includes('text/html') ||
    lowerMime.includes('application/xhtml+xml') ||
    cleanUrlPath.endsWith('.html') ||
    cleanUrlPath.endsWith('.htm');

  if (isHtmlContent) {
    const rawHtml = await blob.text();
    const prepared = await prepareHtmlPreview(rawHtml, url, (assetUrl, signal) =>
      fetchAuthorizedResponse(assetUrl, { signal }),
    );
    openHtmlInSandboxedTab(prepared.content, filename || 'HTML 沙箱预览', placeholder);
    return;
  }

  const isUtf8TextPreview =
    lowerMime.startsWith('text/') ||
    lowerMime.includes('application/json') ||
    lowerMime.includes('application/xml') ||
    lowerMime.includes('application/x-yaml') ||
    lowerMime.includes('application/yaml') ||
    lowerMime.includes('application/javascript') ||
    /\.(md|markdown|txt|log|json|csv|tsv|yaml|yml|xml)$/i.test(cleanUrlPath);

  if (isUtf8TextPreview) {
    const rawText = await blob.text();
    openTextInUtf8Tab(rawText, filename || '文档预览', placeholder);
    return;
  }

  const blobUrl = URL.createObjectURL(blob);
  navigateOrOpenTab(blobUrl, placeholder);
  window.setTimeout(() => URL.revokeObjectURL(blobUrl), 60_000);
}

export async function downloadAuthorizedFile(
  url: string,
  fallbackFilename: string,
): Promise<void> {
  const { blob, filename } = await fetchAuthorizedBlob(url);
  const blobUrl = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = blobUrl;
  anchor.download = filename || fallbackFilename;
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  window.setTimeout(() => URL.revokeObjectURL(blobUrl), 10_000);
}

export const wakerApi = {
  // 鉴权与系统状态
  getSetupStatus: () => apiRequest<SetupStatus>('/api/auth/setup-status'),
  initializeAdmin: async (payload: {
    username: string;
    email?: string;
    password: string;
    bootstrap_token?: string;
  }) => {
    const res = await apiRequest<AuthSession>('/api/auth/initialize', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
    setStoredAccessToken(res.access_token);
    return res;
  },
  loginLocal: async (payload: { username: string; password: string }) => {
    const res = await apiRequest<AuthSession>('/api/auth/login/local', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
    setStoredAccessToken(res.access_token);
    return res;
  },
  registerUser: async (payload: { username: string; email?: string; password: string }) => {
    const res = await apiRequest<AuthSession>('/api/auth/register', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
    setStoredAccessToken(res.access_token);
    return res;
  },
  loginWithPat: async (pat: string) => {
    setStoredAccessToken(pat);
    try {
      return await apiRequest<AuthUser>('/api/auth/me');
    } catch (err) {
      setStoredAccessToken(null);
      throw err;
    }
  },
  getMe: () => apiRequest<AuthUser>('/api/auth/me'),
  getPreferences: async (expectedUserId?: string): Promise<UserPreferences | null> => {
    try {
      return await apiRequest<UserPreferences>('/api/auth/preferences', {
        headers: expectedUserId ? { 'X-Expected-User-Id': expectedUserId } : undefined,
      });
    } catch {
      return null;
    }
  },
  patchPreferences: async (
    payload: Partial<UserPreferences>,
    expectedUserId?: string,
  ): Promise<boolean> => {
    try {
      await apiRequest<void>('/api/auth/preferences', {
        method: 'PATCH',
        headers: expectedUserId ? { 'X-Expected-User-Id': expectedUserId } : undefined,
        body: JSON.stringify(payload),
      });
      return true;
    } catch {
      return false;
    }
  },
  logout: async () => {
    try {
      await apiRequest<{ status: string }>('/api/auth/logout', { method: 'POST' });
    } finally {
      setStoredAccessToken(null);
    }
  },
  changePassword: async (payload: { current_password: string; new_password: string }) => {
    const res = await apiRequest<AuthSession>('/api/auth/change-password', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
    setStoredAccessToken(res.access_token);
    return res;
  },
  listPats: () => apiRequest<{ items: PatItem[] }>('/api/auth/pats').then((r) => r.items ?? []),
  createPat: (payload: { name: string; scopes?: string[]; expires_in_days?: number }) =>
    apiRequest<{ pat: PatItem; token: string }>('/api/auth/pats', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  revokePat: (patId: string) =>
    apiRequest<{ status: string; id: string }>(`/api/auth/pats/${encodeURIComponent(patId)}`, {
      method: 'DELETE',
    }),

  // 管理员用户管理
  listAdminUsers: () =>
    apiRequest<{ users?: AdminUserItem[]; items?: AdminUserItem[]; total: number }>(
      '/api/admin/users',
    ).then((r) => r.users ?? r.items ?? []),
  disableAdminUser: (userId: string) =>
    apiRequest<AdminUserItem>(`/api/admin/users/${encodeURIComponent(userId)}/disable`, {
      method: 'POST',
    }),
  enableAdminUser: (userId: string) =>
    apiRequest<AdminUserItem>(`/api/admin/users/${encodeURIComponent(userId)}/enable`, {
      method: 'POST',
    }),

  getHealth: () => apiRequest<HealthInfo>('/api/health/ready'),
  getFeatures: () => apiRequest<FeaturesInfo>('/api/features'),
  listModels: () =>
    apiRequest<{ models: ModelInfo[]; default_model: string; llm_base_url: string }>('/api/models'),
  resolveModel: (payload?: { model_name?: string; thinking_enabled?: boolean }) =>
    apiRequest<ResolvedModelInfo>('/api/models/resolve', {
      method: 'POST',
      body: JSON.stringify(payload ?? {}),
    }),
  polishInput: (payload: { text: string; context?: string; language?: string; model_name?: string }) =>
    apiRequest<InputPolishResult>(
      '/api/input-polish',
      { method: 'POST', body: JSON.stringify(payload) },
    ),

  // 数字员工
  listEmployees: (params?: { enabled?: boolean; status?: string }) => {
    const q = new URLSearchParams();
    if (params?.enabled !== undefined) q.set('enabled', String(params.enabled));
    if (params?.status) q.set('status', params.status);
    const qs = q.toString();
    return apiRequest<{ employees: DigitalEmployee[]; total: number }>(
      `/api/employees${qs ? `?${qs}` : ''}`,
    ).then((r) => r.employees ?? []);
  },
  getEmployee: (employeeId: string) =>
    apiRequest<DigitalEmployee>(`/api/employees/${encodeURIComponent(employeeId)}`),
  createEmployee: (payload: Record<string, unknown>) =>
    apiRequest<DigitalEmployee>('/api/employees', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  updateEmployee: (employeeId: string, payload: Record<string, unknown>) =>
    apiRequest<DigitalEmployee>(`/api/employees/${encodeURIComponent(employeeId)}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    }),
  enableEmployee: (employeeId: string) =>
    apiRequest<DigitalEmployee>(`/api/employees/${encodeURIComponent(employeeId)}/enable`, {
      method: 'POST',
    }),
  disableEmployee: (employeeId: string) =>
    apiRequest<DigitalEmployee>(`/api/employees/${encodeURIComponent(employeeId)}/disable`, {
      method: 'POST',
    }),
  updateEmployeePolicy: (employeeId: string, payload: Record<string, unknown>) =>
    apiRequest<DigitalEmployee>(`/api/employees/${encodeURIComponent(employeeId)}/policy`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  deleteEmployee: (employeeId: string) =>
    apiRequest<{ employee_id: string; deleted: boolean }>(
      `/api/employees/${encodeURIComponent(employeeId)}`,
      { method: 'DELETE' },
    ),

  // 项目工作区、文档、回收站、上传、产物、分享、反馈
  getProjectConfig: () => apiRequest<ProjectConfig>('/api/projects/config'),
  listProjects: (status?: 'active' | 'archived') => {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    return apiRequest<{ projects: ProjectRecord[] }>(`/api/projects${qs}`).then(
      (r) => r.projects ?? [],
    );
  },
  createProject: (payload: { name: string; description?: string; instructions?: string }) =>
    apiRequest<ProjectRecord>('/api/projects', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  patchProject: (
    projectId: string,
    payload: { name?: string; description?: string; instructions?: string },
  ) =>
    apiRequest<ProjectRecord>(`/api/projects/${encodeURIComponent(projectId)}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    }),
  archiveProject: (projectId: string) =>
    apiRequest<ProjectRecord>(`/api/projects/${encodeURIComponent(projectId)}/archive`, {
      method: 'POST',
    }),
  restoreProject: (projectId: string) =>
    apiRequest<ProjectRecord>(`/api/projects/${encodeURIComponent(projectId)}/restore`, {
      method: 'POST',
    }),
  deleteProject: (projectId: string) =>
    apiRequest<void>(`/api/projects/${encodeURIComponent(projectId)}`, { method: 'DELETE' }),
  listProjectThreads: (projectId: string) =>
    apiRequest<ProjectThreadMeta[]>(
      `/api/projects/${encodeURIComponent(projectId)}/threads?limit=100`,
    ),
  toggleProjectMemory: (projectId: string, enabled: boolean) =>
    apiRequest<{ enabled: boolean; facts: Array<{ id: string; content: string; created_at: string }>; max_facts: number }>(
      `/api/projects/${encodeURIComponent(projectId)}/memory`,
      { method: 'PATCH', body: JSON.stringify({ enabled }) },
    ),
  promoteFactToInstructions: (projectId: string, factId: string, expectedInstructions?: string) =>
    apiRequest<{
      instructions: string;
      memory: {
        enabled: boolean;
        facts: Array<{ id: string; content: string; source_thread_id?: string; created_at: string }>;
        max_facts: number;
      };
    }>(
      `/api/projects/${encodeURIComponent(projectId)}/memory/${encodeURIComponent(factId)}/promote-to-instructions`,
      {
        method: 'POST',
        body: JSON.stringify(
          expectedInstructions !== undefined ? { expected_instructions: expectedInstructions } : {},
        ),
      },
    ),

  listProjectDocuments: (projectId: string) =>
    apiRequest<{ documents: ProjectDocument[]; total: number }>(
      `/api/projects/${encodeURIComponent(projectId)}/documents?limit=100`,
    ).then((r) => r.documents ?? []),
  uploadProjectDocument: (projectId: string, file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    return apiRequest<{ document: ProjectDocument; deduplicated: boolean }>(
      `/api/projects/${encodeURIComponent(projectId)}/documents`,
      { method: 'POST', body: fd },
    );
  },
  deleteProjectDocument: (projectId: string, docId: string) =>
    apiRequest<void>(
      `/api/projects/${encodeURIComponent(projectId)}/documents/${encodeURIComponent(docId)}`,
      { method: 'DELETE' },
    ),
  attachProjectDocToThread: (projectId: string, docId: string, threadId: string) =>
    apiRequest<{ filename: string; size: number; virtual_path: string; artifact_url: string }>(
      `/api/projects/${encodeURIComponent(projectId)}/documents/${encodeURIComponent(docId)}/attach-to-thread/${encodeURIComponent(threadId)}`,
      { method: 'POST' },
    ),
  saveThreadArtifactToProject: (projectId: string, payload: PromoteFromThreadPayload) =>
    apiRequest<PromoteFromThreadResult>(
      `/api/projects/${encodeURIComponent(projectId)}/documents/from-thread`,
      { method: 'POST', body: JSON.stringify(payload) },
    ),

  listTrashDocuments: () =>
    apiRequest<{ documents: ProjectDocument[]; total: number }>('/api/trash/documents?limit=100').then(
      (r) => r.documents ?? [],
    ),
  restoreTrashDocument: (docId: string, projectId?: string) =>
    apiRequest<{ outcome: string; document: ProjectDocument }>(
      `/api/trash/documents/${encodeURIComponent(docId)}/restore`,
      { method: 'POST', body: JSON.stringify(projectId ? { project_id: projectId } : {}) },
    ),
  purgeTrashDocument: (docId: string) =>
    apiRequest<void>(`/api/trash/documents/${encodeURIComponent(docId)}/purge`, { method: 'POST' }),
  purgeAllTrash: () => apiRequest<{ purged: number }>('/api/trash/purge', { method: 'POST' }),

  getUploadLimits: (threadId: string) =>
    apiRequest<UploadLimits>(`/api/threads/${encodeURIComponent(threadId)}/uploads/limits`),
  listThreadUploads: (threadId: string) =>
    apiRequest<{ files: UploadFileInfo[]; count: number }>(
      `/api/threads/${encodeURIComponent(threadId)}/uploads/list`,
    ).then((r) => r.files ?? []),
  uploadThreadFile: (threadId: string, file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    return apiRequest<{
      success: boolean;
      files: UploadFileInfo[];
      message: string;
      skipped_files?: string[];
    }>(
      `/api/threads/${encodeURIComponent(threadId)}/uploads`,
      { method: 'POST', body: fd },
    );
  },
  uploadThreadFiles: (threadId: string, files: File[]) => {
    const fd = new FormData();
    for (const file of files) {
      fd.append('files', file);
    }
    return apiRequest<{
      success: boolean;
      files: UploadFileInfo[];
      message: string;
      skipped_files?: string[];
    }>(
      `/api/threads/${encodeURIComponent(threadId)}/uploads`,
      { method: 'POST', body: fd },
    );
  },
  deleteThreadUpload: (threadId: string, filename: string) =>
    apiRequest<{ success: boolean }>(
      `/api/threads/${encodeURIComponent(threadId)}/uploads/${encodeURIComponent(filename)}`,
      { method: 'DELETE' },
    ),

  // 线程列表跨端持久化与全生命周期治理（/api/threads）
  listThreads: (params?: {
    project_id?: string;
    q?: string;
    include_archived?: boolean;
    archived_only?: boolean;
    limit?: number;
    offset?: number;
  }) => {
    const q = new URLSearchParams();
    if (params?.project_id) q.set('project_id', params.project_id);
    if (params?.q) q.set('q', params.q);
    if (params?.include_archived !== undefined) {
      q.set('include_archived', String(params.include_archived));
    }
    if (params?.archived_only !== undefined) {
      q.set('archived_only', String(params.archived_only));
    }
    if (params?.limit !== undefined) q.set('limit', String(params.limit));
    if (params?.offset !== undefined) q.set('offset', String(params.offset));
    const qs = q.toString();
    return apiRequest<{ threads: RemoteThreadItem[]; count: number }>(
      `/api/threads${qs ? `?${qs}` : ''}`,
    ).then((r) => r.threads ?? []);
  },
  getThreadMessages: (threadId: string) =>
    apiRequest<{ thread_id: string; messages: Array<{ id: string; role: 'user' | 'assistant'; content: string }>; count: number }>(
      `/api/threads/${encodeURIComponent(threadId)}/messages`,
    ),
  upsertThread: (threadId: string, payload: UpsertThreadPayload) =>
    apiRequest<RemoteThreadItem>(`/api/threads/${encodeURIComponent(threadId)}`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  pinThread: (threadId: string, pinned = true) =>
    apiRequest<RemoteThreadItem>(
      `/api/threads/${encodeURIComponent(threadId)}/${pinned ? 'pin' : 'unpin'}`,
      {
        method: 'POST',
        body: JSON.stringify({ pinned }),
      },
    ),
  archiveThread: (threadId: string, archived = true) =>
    apiRequest<RemoteThreadItem>(
      `/api/threads/${encodeURIComponent(threadId)}/${archived ? 'archive' : 'unarchive'}`,
      {
        method: 'POST',
        body: JSON.stringify({ archived }),
      },
    ),
  getThreadGoal: (threadId: string) =>
    apiRequest<ThreadGoalResponse>(`/api/threads/${encodeURIComponent(threadId)}/goal`),
  setThreadGoal: (threadId: string, objective: string) =>
    apiRequest<ThreadGoalResponse>(`/api/threads/${encodeURIComponent(threadId)}/goal`, {
      method: 'PUT',
      body: JSON.stringify({ objective }),
    }),
  clearThreadGoal: (threadId: string) =>
    apiRequest<{ thread_id: string; cleared: boolean; active: boolean; objective: null; goal: null }>(
      `/api/threads/${encodeURIComponent(threadId)}/goal`,
      { method: 'DELETE' },
    ),
  compactThread: (threadId: string, payload?: { keep_recent?: number; focus?: string }) =>
    apiRequest<ThreadCompactResult>(`/api/threads/${encodeURIComponent(threadId)}/compact`, {
      method: 'POST',
      body: JSON.stringify(payload ?? {}),
    }),
  deleteThread: (threadId: string) =>
    apiRequest<{ deleted: boolean; thread_id: string }>(
      `/api/threads/${encodeURIComponent(threadId)}`,
      { method: 'DELETE' },
    ),

  listThreadArtifacts: (threadId: string) =>
    apiRequest<{ artifacts: ArtifactItem[]; count: number }>(
      `/api/threads/${encodeURIComponent(threadId)}/artifacts`,
    ).then((r) => r.artifacts ?? []),
  updateThreadArtifact: (threadId: string, relPath: string, content: string, expectedSha256?: string) =>
    apiRequest<{ path: string; size: number; sha256: string; updated_at: string }>(
      `/api/threads/${encodeURIComponent(threadId)}/artifacts/${relPath.split('/').map(encodeURIComponent).join('/')}`,
      {
        method: 'PUT',
        body: JSON.stringify(
          expectedSha256 && expectedSha256.trim()
            ? { content, expected_sha256: expectedSha256.trim() }
            : { content },
        ),
      },
    ),

  createThreadShare: (
    threadId: string,
    payload?: { checkpoint_id?: string; expires_in_seconds?: number },
  ) =>
    apiRequest<ShareRecord>(`/api/threads/${encodeURIComponent(threadId)}/shares`, {
      method: 'POST',
      body: JSON.stringify(payload ?? {}),
    }),
  listThreadShares: (threadId: string) =>
    apiRequest<ShareRecord[]>(`/api/threads/${encodeURIComponent(threadId)}/shares`),
  revokeThreadShare: (threadId: string, shareId: string) =>
    apiRequest<void>(
      `/api/threads/${encodeURIComponent(threadId)}/shares/${encodeURIComponent(shareId)}`,
      { method: 'DELETE' },
    ),
  getPublicShare: async (shareToken: string): Promise<PublicShareSnapshot> => {
    const resp = await fetch(`/api/shares/${encodeURIComponent(shareToken)}`, {
      method: 'GET',
      credentials: 'omit',
      headers: { Accept: 'application/json' },
    });
    const text = await resp.text();
    let data: unknown = {};
    try {
      data = text ? JSON.parse(text) : {};
    } catch {
      data = { message: text };
    }
    if (!resp.ok) {
      const obj = (typeof data === 'object' && data !== null ? data : {}) as Record<string, unknown>;
      const msg =
        (typeof obj.message === 'string' && obj.message) ||
        (typeof obj.detail === 'string' && obj.detail) ||
        (typeof obj.error === 'string' && obj.error) ||
        `HTTP ${resp.status}`;
      const errCode = typeof obj.error === 'string' ? obj.error : undefined;
      const traceId = typeof obj.trace_id === 'string' ? obj.trace_id : undefined;
      throw new ApiError(msg, resp.status, errCode, traceId);
    }
    return data as PublicShareSnapshot;
  },
  forkPublicShare: (shareToken: string) =>
    apiRequest<{ thread_id: string; title: string; created_at: string }>(
      `/api/shares/${encodeURIComponent(shareToken)}/fork`,
      { method: 'POST', body: JSON.stringify({}) },
    ),
  getRunFeedback: (threadId: string, runId: string) =>
    apiRequest<RunFeedbackListResponse>(
      `/api/threads/${encodeURIComponent(threadId)}/runs/${encodeURIComponent(runId)}/feedback`,
    ),
  upsertRunFeedback: (threadId: string, runId: string, rating: number, comment?: string) =>
    apiRequest<RunFeedbackRecord>(
      `/api/threads/${encodeURIComponent(threadId)}/runs/${encodeURIComponent(runId)}/feedback`,
      { method: 'PUT', body: JSON.stringify({ rating, comment }) },
    ),
  deleteRunFeedback: (threadId: string, runId: string) =>
    apiRequest<void>(
      `/api/threads/${encodeURIComponent(threadId)}/runs/${encodeURIComponent(runId)}/feedback`,
      { method: 'DELETE' },
    ),
  getRunFeedbackStats: (threadId: string, runId: string) =>
    apiRequest<RunFeedbackStats>(
      `/api/threads/${encodeURIComponent(threadId)}/runs/${encodeURIComponent(runId)}/feedback/stats`,
    ),

  // 主动信号源、事件、简报与定时任务
  listSignalSources: (projectId?: string) => {
    const qs = projectId ? `?project_id=${encodeURIComponent(projectId)}` : '';
    return apiRequest<SignalSource[]>(`/api/signals/sources${qs}`);
  },
  createSignalSource: (payload: {
    project_id: string;
    employee_id: string;
    name: string;
    source_type: string;
    endpoint_url: string;
    config?: Record<string, unknown>;
    cron_expr?: string;
    relevance_threshold?: number;
    delivery_channel?: string;
    delivery_target?: string;
    enabled?: boolean;
  }) =>
    apiRequest<SignalSource>('/api/signals/sources', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  updateSignalSource: (sourceId: string, payload: Record<string, unknown>) =>
    apiRequest<SignalSource>(`/api/signals/sources/${encodeURIComponent(sourceId)}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    }),
  deleteSignalSource: (sourceId: string) =>
    apiRequest<{ status: string; source_id: string }>(
      `/api/signals/sources/${encodeURIComponent(sourceId)}`,
      { method: 'DELETE' },
    ),
  pollSignalSource: (sourceId: string) =>
    apiRequest<SignalIngestionResult>(
      `/api/signals/sources/${encodeURIComponent(sourceId)}/poll`,
      { method: 'POST' },
    ),
  listSignalEvents: (params?: { source_id?: string; decision?: string; limit?: number }) => {
    const q = new URLSearchParams();
    if (params?.source_id) q.set('source_id', params.source_id);
    if (params?.decision) q.set('decision', params.decision);
    if (params?.limit) q.set('limit', String(params.limit));
    const qs = q.toString();
    return apiRequest<SignalEvent[]>(`/api/signals/events${qs ? `?${qs}` : ''}`);
  },
  sendTestSignal: (payload: {
    project_id?: string;
    employee_id?: string;
    source_id?: string;
    title?: string;
    content?: string;
    url?: string;
    delivery_channel?: string;
    delivery_target?: string;
    bypass_threshold?: boolean;
    dispatch_now?: boolean;
  }) =>
    apiRequest<GenerateDigestActionResult>('/api/signals/test', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  generateDigestFromEvent: (
    eventId: string,
    payload?: {
      employee_id?: string;
      delivery_channel?: string;
      delivery_target?: string;
      dispatch_now?: boolean;
    },
  ) =>
    apiRequest<GenerateDigestActionResult>(
      `/api/signals/events/${encodeURIComponent(eventId)}/generate-digest`,
      {
        method: 'POST',
        body: JSON.stringify(payload ?? {}),
      },
    ),
  summarizeSkippedEvents: (payload: {
    event_ids?: string[];
    project_id?: string;
    employee_id?: string;
    title?: string;
    delivery_channel?: string;
    delivery_target?: string;
    dispatch_now?: boolean;
  }) =>
    apiRequest<GenerateDigestActionResult>('/api/signals/events/summarize', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  listSignalOutbox: (params?: { status?: string; limit?: number }) => {
    const q = new URLSearchParams();
    if (params?.status && params.status !== 'all') q.set('status', params.status);
    if (params?.limit) q.set('limit', String(params.limit));
    const qs = q.toString();
    return apiRequest<OutboxRecord[]>(`/api/signals/outbox${qs ? `?${qs}` : ''}`);
  },
  retrySignalOutbox: (
    outboxId: string,
    payload: {
      channel_type?: string;
      delivery_target?: string;
      external_chat_id?: string;
      external_user_id?: string;
      dispatch_now?: boolean;
    },
  ) =>
    apiRequest<OutboxRecord>(`/api/signals/outbox/${encodeURIComponent(outboxId)}/retry`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  dispatchDigestWithTarget: (
    digestId: string,
    payload: {
      channel_type?: string;
      delivery_target?: string;
      dispatch_now?: boolean;
    },
  ) =>
    apiRequest<OutboxRecord>(`/api/signals/digests/${encodeURIComponent(digestId)}/dispatch`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  listDigests: (params?: { project_id?: string; limit?: number }) => {
    const q = new URLSearchParams();
    if (params?.project_id) q.set('project_id', params.project_id);
    if (params?.limit) q.set('limit', String(params.limit));
    const qs = q.toString();
    return apiRequest<ProactiveDigest[]>(`/api/digests${qs ? `?${qs}` : ''}`);
  },
  ackDigest: (digestId: string) =>
    apiRequest<ProactiveDigest>(`/api/digests/${encodeURIComponent(digestId)}/ack`, {
      method: 'POST',
    }),
  dispatchDigestsToIm: (digestId?: string) =>
    apiRequest<Record<string, unknown>>('/api/channels/digests/dispatch', {
      method: 'POST',
      body: JSON.stringify(digestId ? { digest_id: digestId } : { limit: 20 }),
    }),

  previewCron: (cronExpression: string, timezone = 'UTC') =>
    apiRequest<{ cron_expression: string; timezone: string; next_runs: string[] }>(
      '/api/scheduled-tasks/preview-cron',
      { method: 'POST', body: JSON.stringify({ cron_expression: cronExpression, timezone, count: 5 }) },
    ),
  listScheduledTasks: () => apiRequest<ScheduledTask[]>('/api/scheduled-tasks'),
  createScheduledTask: (payload: CreateScheduledTaskPayload) =>
    apiRequest<ScheduledTask>('/api/scheduled-tasks', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  updateScheduledTask: (taskId: string, payload: UpdateScheduledTaskPayload) =>
    apiRequest<ScheduledTask>(`/api/scheduled-tasks/${encodeURIComponent(taskId)}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    }),
  pauseScheduledTask: (taskId: string) =>
    apiRequest<ScheduledTask>(`/api/scheduled-tasks/${encodeURIComponent(taskId)}/pause`, {
      method: 'POST',
    }),
  resumeScheduledTask: (taskId: string) =>
    apiRequest<ScheduledTask>(`/api/scheduled-tasks/${encodeURIComponent(taskId)}/resume`, {
      method: 'POST',
    }),
  triggerScheduledTask: (taskId: string) =>
    apiRequest<ScheduledTaskRun>(`/api/scheduled-tasks/${encodeURIComponent(taskId)}/trigger`, {
      method: 'POST',
    }),
  listScheduledTaskRuns: (taskId: string, limit = 20) =>
    apiRequest<ScheduledTaskRun[]>(
      `/api/scheduled-tasks/${encodeURIComponent(taskId)}/runs?limit=${encodeURIComponent(String(limit))}`,
    ),
  deleteScheduledTask: (taskId: string) =>
    apiRequest<{ status: string; task_id: string }>(
      `/api/scheduled-tasks/${encodeURIComponent(taskId)}`,
      { method: 'DELETE' },
    ),

  // HITL 高危工具审批
  listPendingApprovals: (sessionId?: string) => {
    const qs = sessionId ? `?session_id=${encodeURIComponent(sessionId)}` : '';
    return apiRequest<{ approvals: ToolApproval[]; total: number }>(`/api/approvals${qs}`).then(
      (r) => r.approvals ?? [],
    );
  },
  listSessionApprovals: (sessionId: string) =>
    apiRequest<{ session_id: string; approvals: ToolApproval[]; total: number }>(
      `/api/approvals/session/${encodeURIComponent(sessionId)}`,
    ).then((r) => r.approvals ?? []),
  revokeSessionApprovalGrants: (sessionId: string) =>
    apiRequest<RevokeSessionGrantsResult>(
      `/api/approvals/session/${encodeURIComponent(sessionId)}/revoke-grants`,
      { method: 'POST' },
    ),
  approveToolCall: (approvalId: string, note = '') =>
    apiRequest<HitlExecutionOutcome>(`/api/approvals/${encodeURIComponent(approvalId)}/approve`, {
      method: 'POST',
      body: JSON.stringify({ note }),
    }),
  rejectToolCall: (approvalId: string, note = '') =>
    apiRequest<HitlExecutionOutcome>(`/api/approvals/${encodeURIComponent(approvalId)}/reject`, {
      method: 'POST',
      body: JSON.stringify({ note }),
    }),
  expirePendingApprovals: () =>
    apiRequest<{ expired_count: number }>('/api/approvals/expire', { method: 'POST' }),
  executeWithHitl: (payload: {
    employee_id: string;
    session_id?: string;
    prompt: string;
    interrupt_on?: string[];
    priority?: string;
  }) =>
    apiRequest<HitlExecutionOutcome>('/api/approvals/execute', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  // 多员工协同与独立交叉复核
  listTeamTasks: () =>
    apiRequest<{ tasks: TeamTask[]; total: number }>('/api/teams/tasks').then((r) => r.tasks ?? []),
  getTeamTask: (taskId: string) =>
    apiRequest<TeamTask>(`/api/teams/tasks/${encodeURIComponent(taskId)}`),
  createAndExecuteTeamTask: (payload: {
    title: string;
    objective: string;
    coordinator_employee_id?: string;
    max_review_rounds?: number;
    subtasks: Array<{
      subtask_id?: string;
      title: string;
      description: string;
      assignee_employee_id: string;
      reviewer_employee_id?: string;
      depends_on?: string[];
      acceptance_criteria?: string[];
      require_review?: boolean;
    }>;
  }) =>
    apiRequest<TeamTask>('/api/teams/tasks', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  peerReviewArtifact: (payload: {
    task_id?: string;
    subtask_id?: string;
    assignee_employee_id: string;
    reviewer_employee_id: string;
    objective: string;
    acceptance_criteria?: string;
    artifact: string;
  }) =>
    apiRequest<PeerReviewItem>('/api/teams/review', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  // IM 渠道管理
  getChannelsStatus: () => apiRequest<Record<string, unknown>>('/api/channels'),
  listChannelProviders: () =>
    apiRequest<{ enabled: boolean; providers: ChannelProviderInfo[] }>('/api/channels/providers'),
  listChannelConnections: () =>
    apiRequest<{ connections: ChannelConnection[] }>('/api/channels/connections').then(
      (r) => r.connections ?? [],
    ),
  disconnectChannelConnection: (connectionId: string) =>
    apiRequest<void>(`/api/channels/connections/${encodeURIComponent(connectionId)}`, {
      method: 'DELETE',
    }),
  createConnectCode: (provider: string, groupName?: string) =>
    apiRequest<{
      provider: string;
      mode: string;
      code: string;
      instruction: string;
      expires_in: number;
    }>(`/api/channels/${encodeURIComponent(provider)}/connect`, {
      method: 'POST',
      body: JSON.stringify(groupName ? { group_name: groupName } : {}),
    }),
  configureChannelRuntime: (provider: string, values: Record<string, string>) =>
    apiRequest<Record<string, unknown>>(
      `/api/channels/${encodeURIComponent(provider)}/runtime-config`,
      { method: 'POST', body: JSON.stringify({ values }) },
    ),
  clearChannelRuntime: (provider: string) =>
    apiRequest<Record<string, unknown>>(
      `/api/channels/${encodeURIComponent(provider)}/runtime-config`,
      { method: 'DELETE' },
    ),
  restartChannel: (name: string) =>
    apiRequest<{ success: boolean; message: string }>(
      `/api/channels/${encodeURIComponent(name)}/restart`,
      { method: 'POST' },
    ),
  startWechatQrLogin: () =>
    apiRequest<WechatQrSession>('/api/channels/wechat/qr-login', { method: 'POST' }),
  pollWechatQrLogin: (sessionId: string, verifyCode?: string) =>
    apiRequest<WechatQrSession>(
      `/api/channels/wechat/qr-login/${encodeURIComponent(sessionId)}/poll`,
      { method: 'POST', body: JSON.stringify(verifyCode ? { verify_code: verifyCode } : {}) },
    ),
  cancelWechatQrLogin: (sessionId: string) =>
    apiRequest<void>(`/api/channels/wechat/qr-login/${encodeURIComponent(sessionId)}`, {
      method: 'DELETE',
    }),

  // 能力中心：Skills, MCP & DeerMem 长期记忆
  listSkills: () =>
    apiRequest<{ skills: SkillMetadata[]; total: number }>('/api/skills').then(
      (r) => r.skills ?? [],
    ),
  searchSkills: (q: string) =>
    apiRequest<{ results: Array<{ metadata: SkillMetadata; score: number }> }>(
      `/api/skills/search?q=${encodeURIComponent(q)}&top_k=10`,
    ).then((r) => r.results ?? []),
  describeSkill: (name: string) =>
    apiRequest<SkillDocument>(`/api/skills/${encodeURIComponent(name)}?include_disabled=true`),
  getCustomSkillDiagnostics: () =>
    apiRequest<{ diagnostics: CustomSkillDiagnostic[] }>('/api/skills/diagnostics/custom').then(
      (r) => r.diagnostics ?? [],
    ),
  installSkillArchive: (file: File, overwrite = true) => {
    const fd = new FormData();
    fd.append('file', file);
    return apiRequest<{ status: string; name: string; skill: SkillMetadata }>(
      `/api/skills/install?overwrite=${overwrite ? 'true' : 'false'}`,
      { method: 'POST', body: fd },
    );
  },
  toggleSkill: (name: string, enable: boolean) =>
    apiRequest<{ status: string; name: string; enabled: boolean }>(
      `/api/skills/${encodeURIComponent(name)}/${enable ? 'enable' : 'disable'}`,
      { method: 'POST' },
    ),
  reloadSkills: () =>
    apiRequest<{ status: string; total: number }>('/api/skills/reload', { method: 'POST' }),
  uninstallSkill: (name: string) =>
    apiRequest<{ status: string; name: string }>(`/api/skills/${encodeURIComponent(name)}`, {
      method: 'DELETE',
    }),

  listMcpServers: () =>
    apiRequest<{ servers: McpServer[]; total: number }>('/api/mcp/servers').then(
      (r) => r.servers ?? [],
    ),
  checkMcpHealth: (name: string) =>
    apiRequest<McpHealthReport>(`/api/mcp/servers/${encodeURIComponent(name)}/health`, {
      method: 'POST',
    }),

  listGlobalMemories: (agentName = 'default') =>
    apiRequest<{ agent_name: string; items: MemoryItem[] }>(
      `/api/memory?agent_name=${encodeURIComponent(agentName)}`,
    ).then((r) => r.items ?? []),
  createGlobalMemory: (payload: {
    agent_name: string;
    fact_text: string;
    confidence?: number;
    correction_boost?: number;
  }) =>
    apiRequest<MemoryItem>('/api/memory', { method: 'POST', body: JSON.stringify(payload) }),
  updateGlobalMemory: (
    memoryId: string,
    payload: { fact_text?: string; confidence?: number; correction_boost?: number },
  ) =>
    apiRequest<MemoryItem>(`/api/memory/${encodeURIComponent(memoryId)}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    }),
  deleteGlobalMemory: (memoryId: string) =>
    apiRequest<{ status: string; id: string }>(`/api/memory/${encodeURIComponent(memoryId)}`, {
      method: 'DELETE',
    }),
  exportGlobalMemories: (agentName?: string) => {
    const qs = agentName && agentName.trim() ? `?agent_name=${encodeURIComponent(agentName.trim())}` : '';
    return apiRequest<MemoryExportBackup>(`/api/memory/export${qs}`);
  },
  importGlobalMemories: (payload: MemoryImportPayload) =>
    apiRequest<MemoryImportResult>('/api/memory/import', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  clearGlobalMemories: (agentName?: string) => {
    const qs = agentName && agentName.trim() ? `?agent_name=${encodeURIComponent(agentName.trim())}` : '';
    return apiRequest<MemoryClearResult>(`/api/memory${qs}`, {
      method: 'DELETE',
    });
  },
  getMemoryMarkdown: (params?: {
    agent_name?: string;
    project_id?: string;
    max_items?: number;
  }) => {
    const q = new URLSearchParams();
    if (params?.agent_name) q.set('agent_name', params.agent_name);
    if (params?.project_id) q.set('project_id', params.project_id);
    if (params?.max_items !== undefined) q.set('max_items', String(params.max_items));
    const qs = q.toString();
    return apiRequest<MemoryMarkdownResponse>(`/api/memory/markdown${qs ? `?${qs}` : ''}`);
  },
  listProjectMemories: (projectId: string) =>
    apiRequest<{ project_id: string; items: MemoryItem[] }>(
      `/api/projects/${encodeURIComponent(projectId)}/memory`,
    ).then((r) => r.items ?? []),
  createProjectMemory: (
    projectId: string,
    payload: { fact_text: string; confidence?: number; correction_boost?: number },
  ) =>
    apiRequest<MemoryItem>(`/api/projects/${encodeURIComponent(projectId)}/memory`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  updateProjectMemory: (
    projectId: string,
    memoryId: string,
    payload: { fact_text?: string; confidence?: number; correction_boost?: number },
  ) =>
    apiRequest<MemoryItem>(
      `/api/projects/${encodeURIComponent(projectId)}/memory/${encodeURIComponent(memoryId)}`,
      { method: 'PATCH', body: JSON.stringify(payload) },
    ),
  deleteProjectMemory: (projectId: string, memoryId: string) =>
    apiRequest<{ status: string }>(
      `/api/projects/${encodeURIComponent(projectId)}/memory/${encodeURIComponent(memoryId)}`,
      { method: 'DELETE' },
    ),
  promoteProjectMemory: (projectId: string, memoryId: string, agentName = 'default') =>
    apiRequest<MemoryItem>(
      `/api/projects/${encodeURIComponent(projectId)}/memory/${encodeURIComponent(memoryId)}/promote`,
      { method: 'POST', body: JSON.stringify({ agent_name: agentName }) },
    ),

  // Token 用量仪表盘、运行历史与线程工作区变更 Diff
  getUsageSummary: (days: 7 | 30 = 7, tzOffsetMinutes?: number) => {
    const q = new URLSearchParams();
    q.set('days', String(days));
    const offset =
      tzOffsetMinutes !== undefined
        ? tzOffsetMinutes
        : typeof Date !== 'undefined'
          ? -new Date().getTimezoneOffset()
          : 0;
    q.set('tz_offset_minutes', String(offset));
    return apiRequest<UsageSummaryResponse>(`/api/console/usage?${q.toString()}`);
  },
  listConsoleRuns: (params?: { page?: number; size?: number; status?: string }) => {
    const q = new URLSearchParams();
    q.set('page', String(params?.page ?? 1));
    q.set('size', String(params?.size ?? 20));
    if (params?.status && params.status !== 'all') {
      q.set('status', params.status);
    }
    return apiRequest<ConsoleRunsResponse>(`/api/console/runs?${q.toString()}`);
  },
  getThreadUsage: (threadId: string, modelName?: string) => {
    const q = new URLSearchParams();
    if (modelName && modelName.trim()) {
      q.set('model_name', modelName.trim());
    }
    const qs = q.toString();
    return apiRequest<ThreadUsageResponse>(
      `/api/threads/${encodeURIComponent(threadId)}/usage${qs ? `?${qs}` : ''}`,
    );
  },
  getThreadWorkspaceChanges: (threadId: string) =>
    apiRequest<ThreadWorkspaceChangesResponse>(
      `/api/threads/${encodeURIComponent(threadId)}/changes`,
    ),

  // 对话级知识库目录与 Subagent 批处理
  getKnowledgeCatalog: (query?: string) => {
    const qs = query && query.trim() ? `?q=${encodeURIComponent(query.trim())}` : '';
    return apiRequest<KnowledgeCatalogResponse>(`/api/knowledge/catalog${qs}`);
  },
  listSubagentBatches: (threadId: string, limit = 50, offset = 0) =>
    apiRequest<{ batches: SubagentBatchSummary[]; total: number }>(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches?limit=${limit}&offset=${offset}`,
    ).then((r) => r.batches ?? []),
  createSubagentBatch: (threadId: string, payload: CreateSubagentBatchPayload) =>
    apiRequest<SubagentBatchDetail>(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches`,
      { method: 'POST', body: JSON.stringify(payload) },
    ),
  getSubagentBatch: (threadId: string, batchId: string) =>
    apiRequest<SubagentBatchDetail>(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches/${encodeURIComponent(batchId)}`,
    ),
  pauseSubagentBatch: (threadId: string, batchId: string) =>
    apiRequest<SubagentBatchDetail>(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches/${encodeURIComponent(batchId)}/pause`,
      { method: 'POST' },
    ),
  resumeSubagentBatch: (threadId: string, batchId: string) =>
    apiRequest<SubagentBatchDetail>(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches/${encodeURIComponent(batchId)}/resume`,
      { method: 'POST' },
    ),
  cancelSubagentBatch: (threadId: string, batchId: string) =>
    apiRequest<SubagentBatchDetail>(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches/${encodeURIComponent(batchId)}/cancel`,
      { method: 'POST' },
    ),
  retrySubagentBatchItem: (threadId: string, batchId: string, itemId: string) =>
    apiRequest<SubagentBatchDetail>(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches/${encodeURIComponent(batchId)}/items/${encodeURIComponent(itemId)}/retry`,
      { method: 'POST' },
    ),
  exportSubagentBatchJsonl: (threadId: string, batchId: string) =>
    fetchAuthorizedText(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches/${encodeURIComponent(batchId)}/export`,
    ),
  downloadSubagentBatchJsonl: (threadId: string, batchId: string) =>
    downloadAuthorizedFile(
      `/api/threads/${encodeURIComponent(threadId)}/subagent-batches/${encodeURIComponent(batchId)}/export`,
      `subagent-batch-${batchId}.jsonl`,
    ),
  getDwsStatus: () => apiRequest<DwsStatusResponse>('/api/dws/status'),
  initDwsProfile: () =>
    apiRequest<{ user_id: string; profile_initialized: boolean; credentials_present: boolean; status: string }>(
      '/api/dws/profile/init',
      { method: 'POST' },
    ),
  startDwsDeviceLogin: (intl = false) =>
    apiRequest<DwsDeviceLoginSnapshot>('/api/dws/auth/device/start', {
      method: 'POST',
      body: JSON.stringify({ intl }),
    }),
  pollDwsDeviceLogin: (sessionId: string) =>
    apiRequest<DwsDeviceLoginSnapshot>(`/api/dws/auth/device/${encodeURIComponent(sessionId)}`),
  cancelDwsDeviceLogin: (sessionId: string) =>
    apiRequest<DwsDeviceLoginSnapshot>(`/api/dws/auth/device/${encodeURIComponent(sessionId)}`, {
      method: 'DELETE',
    }),
  logoutDws: () =>
    apiRequest<{ success: boolean; status: string }>('/api/dws/auth/logout', { method: 'POST' }),
  getDwsAutoReplySettings: () => apiRequest<DwsAutoReplySettings>('/api/dws/auto-reply/settings'),
  updateDwsAutoReplySettings: (payload: UpdateDwsAutoReplySettingsPayload) =>
    apiRequest<DwsAutoReplySettings>('/api/dws/auto-reply/settings', {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  startDwsAssistant: () =>
    apiRequest<DwsRuntimeState>('/api/dws/auto-reply/start', { method: 'POST' }),
  stopDwsAssistant: () =>
    apiRequest<DwsRuntimeState>('/api/dws/auto-reply/stop', { method: 'POST' }),
  listDwsAutoReplyLogsResponse: (params?: { status?: string; q?: string; limit?: number }) => {
    const q = new URLSearchParams();
    if (params?.status && params.status !== 'all') q.set('status', params.status);
    if (params?.q && params.q.trim()) q.set('q', params.q.trim());
    q.set('limit', String(params?.limit ?? 30));
    return apiRequest<DwsAutoReplyLogsResponse>(`/api/dws/auto-reply/logs?${q.toString()}`);
  },
  listDwsAutoReplyLogs: (limit = 30) =>
    apiRequest<DwsAutoReplyLogsResponse>(`/api/dws/auto-reply/logs?limit=${limit}`).then(
      (r) => r.logs ?? [],
    ),
  sendDwsDraft: (logId: string, replyText?: string) =>
    apiRequest<DwsAutoReplyLogItem>(`/api/dws/auto-reply/logs/${encodeURIComponent(logId)}/send`, {
      method: 'POST',
      body: JSON.stringify(replyText !== undefined ? { reply_text: replyText } : {}),
    }),
  discardDwsDraft: (logId: string) =>
    apiRequest<DwsAutoReplyLogItem>(`/api/dws/auto-reply/logs/${encodeURIComponent(logId)}/discard`, {
      method: 'POST',
    }),
  listDwsChats: (q?: string) => {
    const params = new URLSearchParams();
    if (q && q.trim()) params.set('q', q.trim());
    const qs = params.toString();
    return apiRequest<LarkChatListResponse>(`/api/dws/chats${qs ? `?${qs}` : ''}`);
  },

  // 个人飞书（Lark CLI）自助授权与消息接管
  getLarkStatus: () => apiRequest<LarkStatusInfo>('/api/lark/status'),
  initLarkProfile: () =>
    apiRequest<LarkProfileInitResult>('/api/lark/profile/init', { method: 'POST' }),
  clearLarkProfile: () =>
    apiRequest<LarkProfileClearResult>('/api/lark/profile', { method: 'DELETE' }),
  startLarkConfigInitNew: () =>
    apiRequest<LarkAuthSessionInfo>('/api/lark/config/init-new', { method: 'POST' }),
  startLarkAuth: () =>
    apiRequest<LarkAuthSessionInfo>('/api/lark/auth/start', { method: 'POST' }),
  getLarkAuthSession: (loginId: string) =>
    apiRequest<LarkAuthSessionInfo>(`/api/lark/auth/sessions/${encodeURIComponent(loginId)}`),
  cancelLarkAuthSession: (loginId: string) =>
    apiRequest<LarkAuthSessionInfo>(`/api/lark/auth/sessions/${encodeURIComponent(loginId)}`, {
      method: 'DELETE',
    }),
  getLarkAssistantSettings: () =>
    apiRequest<LarkAssistantSettings>('/api/lark/assistant/settings'),
  updateLarkAssistantSettings: (payload: UpdateLarkAssistantSettingsPayload) =>
    apiRequest<LarkAssistantSettings>('/api/lark/assistant/settings', {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  startLarkAssistant: () =>
    apiRequest<LarkRuntimeState>('/api/lark/assistant/start', { method: 'POST' }),
  stopLarkAssistant: () =>
    apiRequest<LarkRuntimeState>('/api/lark/assistant/stop', { method: 'POST' }),
  listLarkAssistantLogs: (params?: { status?: string; q?: string; limit?: number }) => {
    const q = new URLSearchParams();
    if (params?.status && params.status !== 'all') q.set('status', params.status);
    if (params?.q && params.q.trim()) q.set('q', params.q.trim());
    q.set('limit', String(params?.limit ?? 30));
    return apiRequest<LarkAutoReplyLogsResponse>(`/api/lark/assistant/logs?${q.toString()}`);
  },
  sendLarkDraft: (logId: string, replyText?: string) =>
    apiRequest<LarkAutoReplyLogItem>(
      `/api/lark/assistant/logs/${encodeURIComponent(logId)}/send`,
      {
        method: 'POST',
        body: JSON.stringify(replyText !== undefined ? { reply_text: replyText } : {}),
      },
    ),
  discardLarkDraft: (logId: string) =>
    apiRequest<LarkAutoReplyLogItem>(
      `/api/lark/assistant/logs/${encodeURIComponent(logId)}/discard`,
      {
        method: 'POST',
      },
    ),
  listLarkChats: (query?: string) => {
    const qs = query && query.trim() ? `?q=${encodeURIComponent(query.trim())}` : '';
    return apiRequest<LarkChatListResponse>(`/api/lark/chats${qs}`);
  },
};
