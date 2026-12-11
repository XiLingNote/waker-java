import type {
  ArtifactItem,
  AuthSession,
  AuthUser,
  ChannelConnection,
  ChannelProviderInfo,
  DigitalEmployee,
  FeaturesInfo,
  HealthInfo,
  HitlExecutionOutcome,
  McpHealthReport,
  McpServer,
  MemoryItem,
  ModelInfo,
  PatItem,
  PeerReviewItem,
  ProactiveDigest,
  ProjectDocument,
  ProjectRecord,
  ProjectThreadMeta,
  ScheduledTask,
  ScheduledTaskRun,
  SetupStatus,
  ShareRecord,
  SignalEvent,
  SignalIngestionResult,
  SignalSource,
  SkillMetadata,
  TeamTask,
  ToolApproval,
  UploadFileInfo,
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

export const wakerApi = {
  // 鉴权与系统状态
  getSetupStatus: () => apiRequest<SetupStatus>('/api/auth/setup-status'),
  initializeAdmin: async (payload: { username: string; email?: string; password: string }) => {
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

  getHealth: () => apiRequest<HealthInfo>('/api/health/ready'),
  getFeatures: () => apiRequest<FeaturesInfo>('/api/features'),
  listModels: () =>
    apiRequest<{ models: ModelInfo[]; default_model: string; llm_base_url: string }>('/api/models'),
  polishInput: (payload: { text: string; context?: string; language?: string; model_name?: string }) =>
    apiRequest<{ original: string; polished: string; changed: boolean; model: string; fallback: boolean }>(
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
    apiRequest<{ instructions: string }>(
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

  listThreadUploads: (threadId: string) =>
    apiRequest<{ files: UploadFileInfo[]; count: number }>(
      `/api/threads/${encodeURIComponent(threadId)}/uploads/list`,
    ).then((r) => r.files ?? []),
  uploadThreadFile: (threadId: string, file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    return apiRequest<{ success: boolean; files: UploadFileInfo[]; message: string }>(
      `/api/threads/${encodeURIComponent(threadId)}/uploads`,
      { method: 'POST', body: fd },
    );
  },
  deleteThreadUpload: (threadId: string, filename: string) =>
    apiRequest<{ success: boolean }>(
      `/api/threads/${encodeURIComponent(threadId)}/uploads/${encodeURIComponent(filename)}`,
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
        body: JSON.stringify({ content, expected_sha256: expectedSha256 }),
      },
    ),

  createThreadShare: (threadId: string) =>
    apiRequest<ShareRecord>(`/api/threads/${encodeURIComponent(threadId)}/shares`, {
      method: 'POST',
      body: JSON.stringify({}),
    }),
  listThreadShares: (threadId: string) =>
    apiRequest<ShareRecord[]>(`/api/threads/${encodeURIComponent(threadId)}/shares`),
  upsertRunFeedback: (threadId: string, runId: string, rating: number, comment?: string) =>
    apiRequest<Record<string, unknown>>(
      `/api/threads/${encodeURIComponent(threadId)}/runs/${encodeURIComponent(runId)}/feedback`,
      { method: 'PUT', body: JSON.stringify({ rating, comment }) },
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
  createScheduledTask: (payload: {
    name: string;
    thread_id?: string;
    schedule_type: 'cron' | 'once';
    cron_expression: string;
    run_at?: string;
    timezone?: string;
    prompt: string;
    stop_condition?: string;
  }) =>
    apiRequest<ScheduledTask>('/api/scheduled-tasks', {
      method: 'POST',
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
  listScheduledTaskRuns: (taskId: string) =>
    apiRequest<ScheduledTaskRun[]>(`/api/scheduled-tasks/${encodeURIComponent(taskId)}/runs`),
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
  restartChannel: (name: string) =>
    apiRequest<{ success: boolean; message: string }>(
      `/api/channels/${encodeURIComponent(name)}/restart`,
      { method: 'POST' },
    ),
  startWechatQrLogin: () =>
    apiRequest<Record<string, unknown>>('/api/channels/wechat/qr-login', { method: 'POST' }),
  pollWechatQrLogin: (sessionId: string, verifyCode?: string) =>
    apiRequest<Record<string, unknown>>(
      `/api/channels/wechat/qr-login/${encodeURIComponent(sessionId)}/poll`,
      { method: 'POST', body: JSON.stringify(verifyCode ? { verify_code: verifyCode } : {}) },
    ),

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
    apiRequest<{ metadata: SkillMetadata; body_markdown: string; auxiliary_files: string[] }>(
      `/api/skills/${encodeURIComponent(name)}?include_disabled=true`,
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
  createGlobalMemory: (payload: { agent_name: string; fact_text: string; confidence?: number }) =>
    apiRequest<MemoryItem>('/api/memory', { method: 'POST', body: JSON.stringify(payload) }),
  deleteGlobalMemory: (memoryId: string) =>
    apiRequest<{ status: string; id: string }>(`/api/memory/${encodeURIComponent(memoryId)}`, {
      method: 'DELETE',
    }),
  listProjectMemories: (projectId: string) =>
    apiRequest<{ project_id: string; items: MemoryItem[] }>(
      `/api/projects/${encodeURIComponent(projectId)}/memory`,
    ).then((r) => r.items ?? []),
  createProjectMemory: (projectId: string, payload: { fact_text: string; confidence?: number }) =>
    apiRequest<MemoryItem>(`/api/projects/${encodeURIComponent(projectId)}/memory`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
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
};
