import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  ApiError,
  apiRequest,
  fetchAuthorizedBlob,
  fetchAuthorizedText,
  fetchAuthorizedTextWithMeta,
  setStoredAccessToken,
  wakerApi,
} from './client';

describe('wakerApi client request helper', () => {
  const dispatchEventMock = vi.fn();

  beforeEach(() => {
    const store = new Map<string, string>();
    dispatchEventMock.mockReset();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => {
        store.set(k, v);
      },
      removeItem: (k: string) => {
        store.delete(k);
      },
    });
    vi.stubGlobal('window', { dispatchEvent: dispatchEventMock });
    vi.stubGlobal(
      'CustomEvent',
      class CustomEventPolyfill {
        type: string;
        detail: unknown;
        constructor(type: string, init?: { detail?: unknown }) {
          this.type = type;
          this.detail = init?.detail;
        }
      },
    );
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('attaches Bearer token and parses JSON response', async () => {
    setStoredAccessToken('wkp_demo_token');
    const mockFetch = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ status: 'UP' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
    vi.stubGlobal('fetch', mockFetch);

    const data = await apiRequest<{ status: string }>('/api/health');
    expect(data.status).toBe('UP');
    const [, init] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect((init.headers as Record<string, string>).Authorization).toBe('Bearer wkp_demo_token');
  });

  it('extracts WakerException message and dispatches auth-required on 401', async () => {
    const mockFetch = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          error: 'UNAUTHORIZED',
          message: 'Authentication required',
          trace_id: 'tr-123',
        }),
        { status: 401 },
      ),
    );
    vi.stubGlobal('fetch', mockFetch);

    await expect(apiRequest('/api/employees')).rejects.toMatchObject({
      name: 'ApiError',
      status: 401,
      code: 'UNAUTHORIZED',
      traceId: 'tr-123',
      message: 'Authentication required',
    } satisfies Partial<ApiError>);

    expect(dispatchEventMock).toHaveBeenCalledTimes(1);
  });

  it('fetches protected artifact text and blob with Bearer token for PAT sessions', async () => {
    setStoredAccessToken('wkp_pat_session_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response('# Artifact Content\n', {
          status: 200,
          headers: { 'Content-Type': 'text/markdown' },
        }),
      )
      .mockResolvedValueOnce(
        new Response('PK\x03\x04zipdata', {
          status: 200,
          headers: {
            'Content-Type': 'application/zip',
            'Content-Disposition': 'attachment; filename="thread-1-artifacts.zip"',
          },
        }),
      );
    vi.stubGlobal('fetch', mockFetch);

    const text = await fetchAuthorizedText('/api/threads/t1/artifacts/outputs/report.md');
    expect(text).toBe('# Artifact Content\n');
    const [, firstInit] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect((firstInit.headers as Record<string, string>).Authorization).toBe(
      'Bearer wkp_pat_session_token',
    );

    const blobRes = await fetchAuthorizedBlob('/api/threads/t1/artifacts/archive');
    expect(blobRes.contentType).toBe('application/zip');
    expect(blobRes.filename).toBe('thread-1-artifacts.zip');
    const [, secondInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect((secondInit.headers as Record<string, string>).Authorization).toBe(
      'Bearer wkp_pat_session_token',
    );
  });

  it('dispatches auth-required when protected file request fails with 401', async () => {
    const mockFetch = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ error: 'UNAUTHORIZED', message: 'Invalid PAT' }), {
        status: 401,
      }),
    );
    vi.stubGlobal('fetch', mockFetch);

    await expect(
      fetchAuthorizedText('/api/projects/p1/documents/d1/content'),
    ).rejects.toMatchObject({
      status: 401,
      message: 'Invalid PAT',
    });
    expect(dispatchEventMock).toHaveBeenCalledTimes(1);
  });

  it('reads and patches decoupled user preferences and handles unauthenticated failures gracefully', async () => {
    setStoredAccessToken('wkp_pref_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            notification_enabled: true,
            model_name: 'gemini-4-hydrogen',
            mode: 'pro',
            reasoning_effort: 'medium',
            locale: 'zh-CN',
            workspace_mode: 'research',
            theme: 'dark',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ error: 'UNAUTHORIZED', message: 'Not logged in' }), {
          status: 401,
        }),
      );
    vi.stubGlobal('fetch', mockFetch);

    const prefs = await wakerApi.getPreferences('user-1');
    expect(prefs?.workspace_mode).toBe('research');
    expect(prefs?.mode).toBe('pro');
    expect(prefs?.reasoning_effort).toBe('medium');
    expect(prefs?.theme).toBe('dark');
    const [getUrl, getInit] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect(getUrl).toBe('/api/auth/preferences');
    expect((getInit.headers as Record<string, string>)['X-Expected-User-Id']).toBe('user-1');

    const patchedWorkspace = await wakerApi.patchPreferences(
      { workspace_mode: 'console' },
      'user-1',
    );
    expect(patchedWorkspace).toBe(true);
    const [patchUrl, patchInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect(patchUrl).toBe('/api/auth/preferences');
    expect(patchInit.method).toBe('PATCH');
    expect(patchInit.body).toBe(JSON.stringify({ workspace_mode: 'console' }));

    const patchedTier = await wakerApi.patchPreferences(
      { mode: 'ultra', reasoning_effort: 'high', model_name: 'gemini-4-hydrogen' },
      'user-1',
    );
    expect(patchedTier).toBe(true);
    const [, patchTierInit] = mockFetch.mock.calls[2] as [string, RequestInit];
    expect(patchTierInit.body).toBe(
      JSON.stringify({ mode: 'ultra', reasoning_effort: 'high', model_name: 'gemini-4-hydrogen' }),
    );

    const fallbackPrefs = await wakerApi.getPreferences();
    expect(fallbackPrefs).toBeNull();
  });

  it('revokes session tool approval grants via POST /api/approvals/session/{sessionId}/revoke-grants', async () => {
    setStoredAccessToken('wkp_approval_token');
    const mockFetch = vi.fn().mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          session_id: 'thr-approve-1',
          revoked_count: 2,
          status: 'revoked',
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    );
    vi.stubGlobal('fetch', mockFetch);

    const result = await wakerApi.revokeSessionApprovalGrants('thr-approve-1');
    expect(result).toEqual({
      session_id: 'thr-approve-1',
      revoked_count: 2,
      status: 'revoked',
    });
    const [url, init] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('/api/approvals/session/thr-approve-1/revoke-grants');
    expect(init.method).toBe('POST');
  });

  it('fetches thread upload limits and uploads multiple files', async () => {
    setStoredAccessToken('wkp_upload_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            max_files: 10,
            max_file_size: 10485760,
            max_total_size: 52428800,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            success: true,
            files: [{ filename: 'a.txt', size: 3 }, { filename: 'b.md', size: 5 }],
            message: 'Uploaded 2 file(s)',
            skipped_files: [],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const limits = await wakerApi.getUploadLimits('thr-1');
    expect(limits).toEqual({
      max_files: 10,
      max_file_size: 10485760,
      max_total_size: 52428800,
    });
    expect(mockFetch.mock.calls[0]?.[0]).toBe('/api/threads/thr-1/uploads/limits');

    const f1 = new File(['abc'], 'a.txt', { type: 'text/plain' });
    const f2 = new File(['# hi\n'], 'b.md', { type: 'text/markdown' });
    const batch = await wakerApi.uploadThreadFiles('thr-1', [f1, f2]);
    expect(batch.success).toBe(true);
    expect(batch.files).toHaveLength(2);
    const [uploadUrl, uploadInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect(uploadUrl).toBe('/api/threads/thr-1/uploads');
    expect(uploadInit.method).toBe('POST');
    expect(uploadInit.body).toBeInstanceOf(FormData);
  });

  it('gets, upserts, stats, and deletes run feedback', async () => {
    setStoredAccessToken('wkp_fb_token');
    const record = {
      id: 'fb-1',
      run_id: 'run-9',
      thread_id: 'thr-9',
      user_id: 'u-1',
      message_id: null,
      rating: 1,
      comment: '结构清晰',
      created_at: '2026-12-12T00:00:00Z',
      updated_at: '2026-12-12T00:00:00Z',
    };
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ items: [record], total: 1 }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(record), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({ run_id: 'run-9', total: 1, positive: 1, negative: 0 }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(new Response(null, { status: 204 }));
    vi.stubGlobal('fetch', mockFetch);

    const list = await wakerApi.getRunFeedback('thr-9', 'run-9');
    expect(list.total).toBe(1);
    expect(list.items[0]?.comment).toBe('结构清晰');
    expect(mockFetch.mock.calls[0]?.[0]).toBe('/api/threads/thr-9/runs/run-9/feedback');

    const saved = await wakerApi.upsertRunFeedback('thr-9', 'run-9', 1, '结构清晰');
    expect(saved.rating).toBe(1);
    const [, putInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect(putInit.method).toBe('PUT');
    expect(putInit.body).toBe(JSON.stringify({ rating: 1, comment: '结构清晰' }));

    const stats = await wakerApi.getRunFeedbackStats('thr-9', 'run-9');
    expect(stats).toEqual({ run_id: 'run-9', total: 1, positive: 1, negative: 0 });
    expect(mockFetch.mock.calls[2]?.[0]).toBe('/api/threads/thr-9/runs/run-9/feedback/stats');

    await wakerApi.deleteRunFeedback('thr-9', 'run-9');
    const [delUrl, delInit] = mockFetch.mock.calls[3] as [string, RequestInit];
    expect(delUrl).toBe('/api/threads/thr-9/runs/run-9/feedback');
    expect(delInit.method).toBe('DELETE');
  });

  it('resolves model capabilities and polishes input prompts', async () => {
    setStoredAccessToken('wkp_model_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            model_name: 'deepseek-r1',
            display_name: 'DeepSeek R1',
            provider: 'litellm',
            supports_thinking: true,
            supports_vision: false,
            thinking_enabled: true,
            llm_base_url: 'https://llm.example.com/v1',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            original: '查一下架构',
            polished: '请系统调研当前项目的架构演进与核心瓶颈',
            changed: true,
            model: 'deepseek-r1',
            fallback: false,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const resolved = await wakerApi.resolveModel({
      model_name: 'deepseek-r1',
      thinking_enabled: true,
    });
    expect(resolved.display_name).toBe('DeepSeek R1');
    expect(resolved.thinking_enabled).toBe(true);
    const [resolveUrl, resolveInit] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect(resolveUrl).toBe('/api/models/resolve');
    expect(resolveInit.method).toBe('POST');
    expect(resolveInit.body).toBe(
      JSON.stringify({ model_name: 'deepseek-r1', thinking_enabled: true }),
    );

    const polished = await wakerApi.polishInput({
      text: '查一下架构',
      language: 'zh-CN',
      model_name: 'deepseek-r1',
    });
    expect(polished.changed).toBe(true);
    expect(polished.polished).toContain('架构演进');
  });

  it('fetches artifact text with ETag, updates with expected_sha256, handles 409 conflict, and promotes to project', async () => {
    setStoredAccessToken('wkp_artifact_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response('# Draft\n', {
          status: 200,
          headers: {
            'Content-Type': 'text/markdown',
            ETag: '"abc123def456"',
          },
        }),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            path: 'outputs/report.md',
            size: 10,
            sha256: 'newsha999',
            updated_at: '2026-12-12T03:00:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            error: 'CONFLICT',
            message: 'Artifact changed concurrently',
          }),
          { status: 409, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            document: {
              id: 'doc-1',
              name: 'report.md',
              size_bytes: 10,
              sha256: 'newsha999',
              mime_type: 'text/markdown',
              source_thread_id: 'thr-1',
              source_kind: 'artifact',
              source_name: 'report.md',
              created_at: '2026-12-12T03:00:00Z',
              updated_at: '2026-12-12T03:00:00Z',
            },
            deduplicated: false,
          }),
          { status: 201, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const meta = await fetchAuthorizedTextWithMeta('/api/threads/thr-1/artifacts/outputs/report.md');
    expect(meta.text).toBe('# Draft\n');
    expect(meta.etag).toBe('abc123def456');

    const updated = await wakerApi.updateThreadArtifact(
      'thr-1',
      'outputs/report.md',
      '# Updated\n',
      'abc123def456',
    );
    expect(updated.sha256).toBe('newsha999');
    const [putUrl, putInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect(putUrl).toBe('/api/threads/thr-1/artifacts/outputs/report.md');
    expect(putInit.method).toBe('PUT');
    expect(putInit.body).toBe(
      JSON.stringify({ content: '# Updated\n', expected_sha256: 'abc123def456' }),
    );

    await expect(
      wakerApi.updateThreadArtifact('thr-1', 'outputs/report.md', '# Stale\n', 'oldsha'),
    ).rejects.toMatchObject({
      name: 'ApiError',
      status: 409,
      code: 'CONFLICT',
      message: 'Artifact changed concurrently',
    });

    const promoted = await wakerApi.saveThreadArtifactToProject('proj-1', {
      thread_id: 'thr-1',
      kind: 'artifact',
      path: 'report.md',
    });
    expect(promoted.deduplicated).toBe(false);
    expect(promoted.document.id).toBe('doc-1');
    const [promoteUrl, promoteInit] = mockFetch.mock.calls[3] as [string, RequestInit];
    expect(promoteUrl).toBe('/api/projects/proj-1/documents/from-thread');
    expect(promoteInit.method).toBe('POST');
    expect(promoteInit.body).toBe(
      JSON.stringify({ thread_id: 'thr-1', kind: 'artifact', path: 'report.md' }),
    );
  });

  it('creates, lists, revokes thread shares and reads public share without auth side effects', async () => {
    setStoredAccessToken('wkp_share_token');
    const shareRecord = {
      id: 'sh-1',
      share_token: 'tok_abc123',
      thread_id: 'thr-8',
      checkpoint_id: null,
      seq: 4,
      created_at: '2026-12-12T01:00:00Z',
      expires_at: '2026-12-19T01:00:00Z',
    };
    const publicSnapshot = {
      title: '架构调研',
      messages: [
        { id: 'm1', role: 'user', content: '分析当前瓶颈' },
        { id: 'm2', role: 'assistant', content: '## 结论\n一切正常' },
      ],
      checkpoint_id: null,
      seq: 4,
      created_at: '2026-12-12T01:00:00Z',
      expires_at: '2026-12-19T01:00:00Z',
      artifacts: [],
    };
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(JSON.stringify(shareRecord), {
          status: 201,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify([shareRecord]), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(publicSnapshot), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ error: 'NOT_FOUND', message: 'Share unavailable' }), {
          status: 404,
          headers: { 'Content-Type': 'application/json' },
        }),
      );
    vi.stubGlobal('fetch', mockFetch);

    const created = await wakerApi.createThreadShare('thr-8', { expires_in_seconds: 86400 });
    expect(created.share_token).toBe('tok_abc123');
    const [createUrl, createInit] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect(createUrl).toBe('/api/threads/thr-8/shares');
    expect(createInit.method).toBe('POST');
    expect(createInit.body).toBe(JSON.stringify({ expires_in_seconds: 86400 }));

    const listed = await wakerApi.listThreadShares('thr-8');
    expect(listed).toHaveLength(1);
    expect(mockFetch.mock.calls[1]?.[0]).toBe('/api/threads/thr-8/shares');

    const snapshot = await wakerApi.getPublicShare('tok_abc123');
    expect(snapshot.title).toBe('架构调研');
    expect(snapshot.messages).toHaveLength(2);
    const [pubUrl, pubInit] = mockFetch.mock.calls[2] as [string, RequestInit];
    expect(pubUrl).toBe('/api/shares/tok_abc123');
    expect(pubInit.credentials).toBe('omit');
    expect((pubInit.headers as Record<string, string>).Authorization).toBeUndefined();

    await wakerApi.revokeThreadShare('thr-8', 'sh-1');
    const [revokeUrl, revokeInit] = mockFetch.mock.calls[3] as [string, RequestInit];
    expect(revokeUrl).toBe('/api/threads/thr-8/shares/sh-1');
    expect(revokeInit.method).toBe('DELETE');

    await expect(wakerApi.getPublicShare('tok_abc123')).rejects.toMatchObject({
      name: 'ApiError',
      status: 404,
      code: 'NOT_FOUND',
      message: 'Share unavailable',
    });
    expect(dispatchEventMock).not.toHaveBeenCalled();
  });

  it('fetches project config, attaches shelf document to thread, and restores trash document', async () => {
    setStoredAccessToken('wkp_proj_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({ instructions_max_bytes: 16384, trash_retention_days: 30 }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            filename: 'spec.md',
            size: 120,
            virtual_path: '/mnt/user-data/uploads/spec.md',
            artifact_url: '/api/threads/thr-2/artifacts/uploads/spec.md',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            outcome: 'restored',
            document: {
              id: 'doc-9',
              name: 'spec.md',
              size_bytes: 120,
              sha256: 'sha9',
              created_at: '2026-12-12T00:00:00Z',
              updated_at: '2026-12-12T00:00:00Z',
            },
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const cfg = await wakerApi.getProjectConfig();
    expect(cfg).toEqual({ instructions_max_bytes: 16384, trash_retention_days: 30 });
    expect(mockFetch.mock.calls[0]?.[0]).toBe('/api/projects/config');

    const attached = await wakerApi.attachProjectDocToThread('proj-1', 'doc-9', 'thr-2');
    expect(attached.virtual_path).toBe('/mnt/user-data/uploads/spec.md');
    expect(mockFetch.mock.calls[1]?.[0]).toBe(
      '/api/projects/proj-1/documents/doc-9/attach-to-thread/thr-2',
    );

    const restored = await wakerApi.restoreTrashDocument('doc-9', 'proj-2');
    expect(restored.outcome).toBe('restored');
    const [restoreUrl, restoreInit] = mockFetch.mock.calls[2] as [string, RequestInit];
    expect(restoreUrl).toBe('/api/trash/documents/doc-9/restore');
    expect(restoreInit.body).toBe(JSON.stringify({ project_id: 'proj-2' }));
  });

  it('updates global/project memories, fetches memory markdown, and promotes project memory', async () => {
    setStoredAccessToken('wkp_mem_token');
    const memResp = {
      id: 'mem-1',
      agent_name: 'default',
      scope: 'global',
      fact_text: '更新后的长期记忆',
      confidence: 0.92,
      created_at: '2026-12-12T00:00:00Z',
    };
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(JSON.stringify(memResp), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ ...memResp, id: 'mem-2', project_id: 'proj-1', scope: 'project' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ agent_name: 'default', markdown: '# DeerMem\n- 事实A' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(memResp), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      );
    vi.stubGlobal('fetch', mockFetch);

    const updatedGlobal = await wakerApi.updateGlobalMemory('mem-1', {
      fact_text: '更新后的长期记忆',
      confidence: 0.92,
    });
    expect(updatedGlobal.confidence).toBe(0.92);
    const [gUrl, gInit] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect(gUrl).toBe('/api/memory/mem-1');
    expect(gInit.method).toBe('PATCH');
    expect(gInit.body).toBe(JSON.stringify({ fact_text: '更新后的长期记忆', confidence: 0.92 }));

    const updatedProj = await wakerApi.updateProjectMemory('proj-1', 'mem-2', {
      fact_text: '项目事实修改',
      confidence: 0.88,
    });
    expect(updatedProj.project_id).toBe('proj-1');
    const [pUrl, pInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect(pUrl).toBe('/api/projects/proj-1/memory/mem-2');
    expect(pInit.method).toBe('PATCH');

    const md = await wakerApi.getMemoryMarkdown({
      agent_name: 'default',
      project_id: 'proj-1',
      max_items: 50,
    });
    expect(md.markdown).toContain('事实A');
    expect(mockFetch.mock.calls[2]?.[0]).toBe(
      '/api/memory/markdown?agent_name=default&project_id=proj-1&max_items=50',
    );

    const promoted = await wakerApi.promoteProjectMemory('proj-1', 'mem-2', 'research-analyst');
    expect(promoted.id).toBe('mem-1');
    const [prUrl, prInit] = mockFetch.mock.calls[3] as [string, RequestInit];
    expect(prUrl).toBe('/api/projects/proj-1/memory/mem-2/promote');
    expect(prInit.method).toBe('POST');
    expect(prInit.body).toBe(JSON.stringify({ agent_name: 'research-analyst' }));
  });

  it('fetches custom skill diagnostics, installs skill archive with overwrite flag, and checks MCP health', async () => {
    setStoredAccessToken('wkp_cap_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            diagnostics: [{ name: 'bad-skill', severity: 'warning', message: 'missing description' }],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            status: 'installed',
            name: 'demo-skill',
            skill: { name: 'demo-skill', description: 'demo', enabled: true },
          }),
          { status: 201, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            server_name: 'docs-mcp',
            owner_key: 'u-1',
            status: 'HEALTHY',
            healthy: true,
            reconnect_attempts: 0,
            tool_count: 6,
            checked_at: '2026-12-12T02:00:00Z',
            message: 'ok',
            detail: 'ok',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const diags = await wakerApi.getCustomSkillDiagnostics();
    expect(diags).toHaveLength(1);
    expect(diags[0]?.name).toBe('bad-skill');
    expect(mockFetch.mock.calls[0]?.[0]).toBe('/api/skills/diagnostics/custom');

    const zipFile = new File(['zip'], 'demo.zip', { type: 'application/zip' });
    const installed = await wakerApi.installSkillArchive(zipFile, false);
    expect(installed.name).toBe('demo-skill');
    const [installUrl, installInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect(installUrl).toBe('/api/skills/install?overwrite=false');
    expect(installInit.method).toBe('POST');
    expect(installInit.body).toBeInstanceOf(FormData);

    const health = await wakerApi.checkMcpHealth('docs-mcp');
    expect(health.healthy).toBe(true);
    expect(health.tool_count).toBe(6);
    expect(health.reconnect_attempts).toBe(0);
    expect(mockFetch.mock.calls[2]?.[0]).toBe('/api/mcp/servers/docs-mcp/health');
  });

  it('previews cron, creates once scheduled task with thread_id, and fetches runs with limit', async () => {
    setStoredAccessToken('wkp_sched_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            cron_expression: '0 0 9 * * *',
            timezone: 'Asia/Shanghai',
            next_runs: ['2026-12-13T01:00:00Z'],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            id: 'task-1',
            user_id: 'u-1',
            thread_id: 'thr-5',
            name: '单次复盘',
            schedule_type: 'once',
            cron_expression: '',
            run_at: '2026-12-12T10:00:00Z',
            timezone: 'Asia/Shanghai',
            prompt: '总结进展',
            status: 'active',
            created_at: '2026-12-12T02:00:00Z',
            updated_at: '2026-12-12T02:00:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify([
            {
              id: 'run-1',
              task_id: 'task-1',
              trigger_type: 'manual',
              status: 'succeeded',
              output_summary: '已完成复盘',
              error_message: null,
              stop_triggered: true,
              started_at: '2026-12-12T02:05:00Z',
              finished_at: '2026-12-12T02:05:05Z',
            },
          ]),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const preview = await wakerApi.previewCron('0 0 9 * * *', 'Asia/Shanghai');
    expect(preview.next_runs).toHaveLength(1);
    const [prevUrl, prevInit] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect(prevUrl).toBe('/api/scheduled-tasks/preview-cron');
    expect(prevInit.body).toBe(
      JSON.stringify({ cron_expression: '0 0 9 * * *', timezone: 'Asia/Shanghai', count: 5 }),
    );

    const created = await wakerApi.createScheduledTask({
      name: '单次复盘',
      thread_id: 'thr-5',
      schedule_type: 'once',
      cron_expression: '',
      run_at: '2026-12-12T10:00:00Z',
      timezone: 'Asia/Shanghai',
      prompt: '总结进展',
    });
    expect(created.thread_id).toBe('thr-5');

    const runs = await wakerApi.listScheduledTaskRuns('task-1', 15);
    expect(runs[0]?.stop_triggered).toBe(true);
    expect(mockFetch.mock.calls[2]?.[0]).toBe('/api/scheduled-tasks/task-1/runs?limit=15');
  });

  it('lists, upserts, and deletes persisted user threads via /api/threads', async () => {
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            threads: [
              {
                thread_id: 'thr-sync-1',
                title: 'AI 竞品研究',
                employee_id: 'research-analyst',
                project_id: 'proj-1',
                last_message_preview: '已完成核心指标对比',
                created_at: '2026-12-12T01:00:00Z',
                updated_at: '2026-12-12T02:00:00Z',
              },
            ],
            count: 1,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-sync-1',
            title: 'AI 竞品研究 v2',
            employee_id: 'research-analyst',
            project_id: null,
            last_message_preview: '最新摘要',
            created_at: '2026-12-12T01:00:00Z',
            updated_at: '2026-12-12T02:30:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ deleted: true, thread_id: 'thr-sync-1' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      );
    vi.stubGlobal('fetch', mockFetch);

    const listed = await wakerApi.listThreads({ project_id: 'proj-1', q: '竞品', limit: 50 });
    expect(listed).toHaveLength(1);
    expect(listed[0]?.thread_id).toBe('thr-sync-1');
    expect(mockFetch.mock.calls[0]?.[0]).toBe(
      '/api/threads?project_id=proj-1&q=%E7%AB%9E%E5%93%81&limit=50',
    );

    const updated = await wakerApi.upsertThread('thr-sync-1', {
      title: 'AI 竞品研究 v2',
      employee_id: 'research-analyst',
      project_id: null,
      last_message_preview: '最新摘要',
    });
    expect(updated.title).toBe('AI 竞品研究 v2');
    const [putUrl, putInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect(putUrl).toBe('/api/threads/thr-sync-1');
    expect(putInit.method).toBe('PUT');

    const deleted = await wakerApi.deleteThread('thr-sync-1');
    expect(deleted.deleted).toBe(true);
    const [delUrl, delInit] = mockFetch.mock.calls[2] as [string, RequestInit];
    expect(delUrl).toBe('/api/threads/thr-sync-1');
    expect(delInit.method).toBe('DELETE');
  });

  it('calls thread pin, archive, include_archived list, goal CRUD, and compact endpoints', async () => {
    setStoredAccessToken('wkp_life_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ threads: [], count: 0 }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-1',
            title: 'Demo',
            employee_id: 'general-assistant',
            pinned: true,
            archived: false,
            created_at: '2026-12-12T00:00:00Z',
            updated_at: '2026-12-12T00:01:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-1',
            title: 'Demo',
            employee_id: 'general-assistant',
            pinned: true,
            archived: true,
            created_at: '2026-12-12T00:00:00Z',
            updated_at: '2026-12-12T00:02:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-1',
            active: true,
            objective: '产出技术评审报告',
            goal: { active: true, objective: '产出技术评审报告' },
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-1',
            active: true,
            objective: '产出技术评审报告',
            goal: { active: true, objective: '产出技术评审报告' },
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-1',
            cleared: true,
            active: false,
            objective: null,
            goal: null,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-1',
            compacted: true,
            status: 'compacted',
            state_trimmed: true,
            original_messages: 12,
            retained_messages: 6,
            removed_messages: 6,
            summary: '摘要内容',
            compacted_at: '2026-12-12T00:05:00Z',
            compact_count: 1,
            message: '上下文已压缩',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    await wakerApi.listThreads({ include_archived: true, archived_only: false, limit: 200 });
    expect(mockFetch.mock.calls[0]?.[0]).toBe(
      '/api/threads?include_archived=true&archived_only=false&limit=200',
    );

    const pinned = await wakerApi.pinThread('thr-1', true);
    expect(pinned.pinned).toBe(true);
    expect(mockFetch.mock.calls[1]?.[0]).toBe('/api/threads/thr-1/pin');

    const archived = await wakerApi.archiveThread('thr-1', true);
    expect(archived.archived).toBe(true);
    expect(mockFetch.mock.calls[2]?.[0]).toBe('/api/threads/thr-1/archive');

    const setGoal = await wakerApi.setThreadGoal('thr-1', '产出技术评审报告');
    expect(setGoal.objective).toBe('产出技术评审报告');
    const [goalPutUrl, goalPutInit] = mockFetch.mock.calls[3] as [string, RequestInit];
    expect(goalPutUrl).toBe('/api/threads/thr-1/goal');
    expect(goalPutInit.method).toBe('PUT');
    expect(goalPutInit.body).toBe(JSON.stringify({ objective: '产出技术评审报告' }));

    const gotGoal = await wakerApi.getThreadGoal('thr-1');
    expect(gotGoal.active).toBe(true);
    expect(mockFetch.mock.calls[4]?.[0]).toBe('/api/threads/thr-1/goal');

    const clearedGoal = await wakerApi.clearThreadGoal('thr-1');
    expect(clearedGoal.cleared).toBe(true);
    const [goalDelUrl, goalDelInit] = mockFetch.mock.calls[5] as [string, RequestInit];
    expect(goalDelUrl).toBe('/api/threads/thr-1/goal');
    expect(goalDelInit.method).toBe('DELETE');

    const compacted = await wakerApi.compactThread('thr-1', { keep_recent: 6, focus: '保留决策' });
    expect(compacted.compacted).toBe(true);
    expect(compacted.retained_messages).toBe(6);
    const [compactUrl, compactInit] = mockFetch.mock.calls[6] as [string, RequestInit];
    expect(compactUrl).toBe('/api/threads/thr-1/compact');
    expect(compactInit.method).toBe('POST');
    expect(compactInit.body).toBe(JSON.stringify({ keep_recent: 6, focus: '保留决策' }));
  });

  it('fetches usage summary, console runs, thread usage, and workspace diff changes', async () => {
    setStoredAccessToken('wkp_usage_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            period_days: 30,
            totals: {
              runs: 5,
              input_tokens: 4200,
              output_tokens: 1300,
              cached_tokens: 600,
              total_tokens: 5500,
            },
            daily: [
              {
                date: '2026-12-12',
                runs: 5,
                input_tokens: 4200,
                output_tokens: 1300,
                cached_tokens: 600,
                total_tokens: 5500,
              },
            ],
            models: [
              {
                model_name: 'gemini-3.5-flash-lite',
                runs: 5,
                input_tokens: 4200,
                output_tokens: 1300,
                cached_tokens: 600,
                total_tokens: 5500,
              },
            ],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            items: [
              {
                run_id: 'run-1',
                thread_id: 'thr-9',
                thread_title: 'Q4 调研',
                status: 'failed',
                model_name: 'gemini-4-hydrogen',
                input_tokens: 500,
                output_tokens: 100,
                cached_tokens: 0,
                total_tokens: 600,
                estimated: true,
              },
            ],
            total: 1,
            page: 2,
            size: 20,
            has_more: false,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-9',
            model_name: 'gemini-3.5-flash-lite',
            context_window: 1048576,
            context_tokens: 2400,
            context_percentage: 0.23,
            context_estimated: false,
            runs_count: 2,
            totals: {
              input_tokens: 3000,
              output_tokens: 900,
              cached_tokens: 200,
              total_tokens: 3900,
              estimated: false,
            },
            latest_run: null,
            runs: [],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            thread_id: 'thr-9',
            summary: {
              total_files: 1,
              added: 0,
              modified: 1,
              additions: 3,
              deletions: 1,
              ignored_sensitive: 0,
              ignored_large: 0,
            },
            changes: [
              {
                path: 'outputs/report.md',
                filename: 'report.md',
                category: 'output',
                status: 'modified',
                size: 120,
                binary: false,
                truncated: false,
                additions: 3,
                deletions: 1,
                summary: '新增 3 行，删除 1 行',
                diff: '--- a/outputs/report.md\n+++ b/outputs/report.md\n@@ -1,1 +1,3 @@\n-old\n+new\n',
              },
            ],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const summary = await wakerApi.getUsageSummary(30, 480);
    expect(summary.period_days).toBe(30);
    expect(summary.totals.total_tokens).toBe(5500);
    expect(mockFetch.mock.calls[0]?.[0]).toBe('/api/console/usage?days=30&tz_offset_minutes=480');

    const runs = await wakerApi.listConsoleRuns({ page: 2, size: 20, status: 'failed' });
    expect(runs.total).toBe(1);
    expect(runs.items[0]?.run_id).toBe('run-1');
    expect(mockFetch.mock.calls[1]?.[0]).toBe('/api/console/runs?page=2&size=20&status=failed');

    const threadUsage = await wakerApi.getThreadUsage('thr-9', 'gemini-3.5-flash-lite');
    expect(threadUsage.context_window).toBe(1048576);
    expect(threadUsage.totals.total_tokens).toBe(3900);
    expect(mockFetch.mock.calls[2]?.[0]).toBe(
      '/api/threads/thr-9/usage?model_name=gemini-3.5-flash-lite',
    );

    const changes = await wakerApi.getThreadWorkspaceChanges('thr-9');
    expect(changes.summary.modified).toBe(1);
    expect(changes.changes[0]?.diff).toContain('+new');
    expect(mockFetch.mock.calls[3]?.[0]).toBe('/api/threads/thr-9/changes');
  });

  it('calls admin user management, memory export/import/clear, and scheduled task PATCH APIs', async () => {
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            users: [
              {
                id: 'u-1',
                username: 'admin',
                email: 'admin@local',
                role: 'admin',
                is_active: true,
                created_at: '2026-12-12T00:00:00Z',
              },
              {
                id: 'u-2',
                username: 'alice',
                email: 'alice@local',
                role: 'user',
                is_active: true,
                created_at: '2026-12-12T01:00:00Z',
              },
            ],
            total: 2,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            id: 'u-2',
            username: 'alice',
            email: 'alice@local',
            role: 'user',
            is_active: false,
            disabled: true,
            created_at: '2026-12-12T01:00:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            id: 'u-2',
            username: 'alice',
            email: 'alice@local',
            role: 'user',
            is_active: true,
            disabled: false,
            created_at: '2026-12-12T01:00:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            version: 1,
            exported_at: '2026-12-12T02:00:00Z',
            agent_name: 'all',
            count: 1,
            items: [{ id: 'm-1', agent_name: 'default', fact_text: 'Use Chinese', confidence: 0.9 }],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            status: 'ok',
            mode: 'replace',
            deleted_count: 1,
            imported_count: 2,
            total_count: 2,
            items: [],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            status: 'cleared',
            deleted_count: 2,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            id: 'task-1',
            user_id: 'u-1',
            name: 'Updated Interval Task',
            schedule_type: 'interval',
            cron_expression: '',
            interval_seconds: 600,
            max_runs: 10,
            run_count: 0,
            timezone: 'Asia/Shanghai',
            prompt: 'Check status',
            status: 'active',
            created_at: '2026-12-12T02:00:00Z',
            updated_at: '2026-12-12T02:05:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const users = await wakerApi.listAdminUsers();
    expect(users).toHaveLength(2);
    expect(mockFetch.mock.calls[0]?.[0]).toBe('/api/admin/users');

    const disabled = await wakerApi.disableAdminUser('u-2');
    expect(disabled.is_active).toBe(false);
    expect(mockFetch.mock.calls[1]?.[0]).toBe('/api/admin/users/u-2/disable');
    expect(mockFetch.mock.calls[1]?.[1]?.method).toBe('POST');

    const enabled = await wakerApi.enableAdminUser('u-2');
    expect(enabled.is_active).toBe(true);
    expect(mockFetch.mock.calls[2]?.[0]).toBe('/api/admin/users/u-2/enable');

    const exported = await wakerApi.exportGlobalMemories();
    expect(exported.count).toBe(1);
    expect(mockFetch.mock.calls[3]?.[0]).toBe('/api/memory/export');

    const imported = await wakerApi.importGlobalMemories({
      mode: 'replace',
      items: [{ agent_name: 'default', fact_text: 'Restored fact', confidence: 0.9 }],
    });
    expect(imported.deleted_count).toBe(1);
    expect(imported.imported_count).toBe(2);
    expect(mockFetch.mock.calls[4]?.[0]).toBe('/api/memory/import');
    expect(mockFetch.mock.calls[4]?.[1]?.method).toBe('POST');

    const cleared = await wakerApi.clearGlobalMemories();
    expect(cleared.deleted_count).toBe(2);
    expect(mockFetch.mock.calls[5]?.[0]).toBe('/api/memory');
    expect(mockFetch.mock.calls[5]?.[1]?.method).toBe('DELETE');

    const patchedTask = await wakerApi.updateScheduledTask('task-1', {
      name: 'Updated Interval Task',
      schedule_type: 'interval',
      interval_seconds: 600,
      max_runs: 10,
    });
    expect(patchedTask.interval_seconds).toBe(600);
    expect(patchedTask.max_runs).toBe(10);
    expect(mockFetch.mock.calls[6]?.[0]).toBe('/api/scheduled-tasks/task-1');
    expect(mockFetch.mock.calls[6]?.[1]?.method).toBe('PATCH');
  });

  it('calls Wave B5 knowledge catalog and subagent batch endpoints with auth headers', async () => {
    setStoredAccessToken('wkp_wave5_token');
    const mockBatch = {
      id: 'batch-1',
      thread_id: 'thr-1',
      run_id: 'run-1',
      title: 'Multi-angle Research',
      status: 'running',
      summary_text: '1/2 completed',
      max_concurrency: 2,
      total_items: 2,
      completed_items: 1,
      failed_items: 0,
      running_items: 1,
      pending_items: 0,
      cancelled_items: 0,
      created_at: '2026-12-12T04:00:00Z',
      updated_at: '2026-12-12T04:01:00Z',
      items: [
        {
          id: 'item-1',
          batch_id: 'batch-1',
          item_key: 'market',
          role_name: 'research-analyst',
          prompt: 'Study market',
          depends_on: [],
          status: 'completed',
          result_summary: 'Market done',
          created_at: '2026-12-12T04:00:00Z',
          updated_at: '2026-12-12T04:01:00Z',
        },
      ],
    };

    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            projects: [],
            providers: [{ name: 'project_document', type: 'project_document', enabled: true, available: true, capabilities: ['retrieve'], datasets: [] }],
            datasets: [],
            total_projects: 0,
            total_documents: 0,
            total_datasets: 0,
            enabled_external_providers: [],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ batches: [mockBatch], total: 1 }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(mockBatch), {
          status: 201,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ ...mockBatch, status: 'paused' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ ...mockBatch, status: 'running' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ ...mockBatch, status: 'cancelled' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ ...mockBatch, status: 'running' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response('{"batch_id":"batch-1","item_key":"market"}\n', {
          status: 200,
          headers: { 'Content-Type': 'application/x-ndjson; charset=utf-8' },
        }),
      );
    vi.stubGlobal('fetch', mockFetch);

    const catalog = await wakerApi.getKnowledgeCatalog('latency');
    expect(catalog.providers).toHaveLength(1);
    expect(mockFetch.mock.calls[0]?.[0]).toBe('/api/knowledge/catalog?q=latency');

    const listed = await wakerApi.listSubagentBatches('thr-1');
    expect(listed).toHaveLength(1);
    expect(mockFetch.mock.calls[1]?.[0]).toBe('/api/threads/thr-1/subagent-batches?limit=50&offset=0');

    const created = await wakerApi.createSubagentBatch('thr-1', {
      title: 'Multi-angle Research',
      max_concurrency: 2,
      items: [{ item_key: 'market', prompt: 'Study market' }],
    });
    expect(created.id).toBe('batch-1');
    expect(mockFetch.mock.calls[2]?.[0]).toBe('/api/threads/thr-1/subagent-batches');
    expect(mockFetch.mock.calls[2]?.[1]?.method).toBe('POST');

    const paused = await wakerApi.pauseSubagentBatch('thr-1', 'batch-1');
    expect(paused.status).toBe('paused');
    expect(mockFetch.mock.calls[3]?.[0]).toBe('/api/threads/thr-1/subagent-batches/batch-1/pause');

    const resumed = await wakerApi.resumeSubagentBatch('thr-1', 'batch-1');
    expect(resumed.status).toBe('running');
    expect(mockFetch.mock.calls[4]?.[0]).toBe('/api/threads/thr-1/subagent-batches/batch-1/resume');

    const cancelled = await wakerApi.cancelSubagentBatch('thr-1', 'batch-1');
    expect(cancelled.status).toBe('cancelled');
    expect(mockFetch.mock.calls[5]?.[0]).toBe('/api/threads/thr-1/subagent-batches/batch-1/cancel');

    const retried = await wakerApi.retrySubagentBatchItem('thr-1', 'batch-1', 'item-1');
    expect(retried.status).toBe('running');
    expect(mockFetch.mock.calls[6]?.[0]).toBe(
      '/api/threads/thr-1/subagent-batches/batch-1/items/item-1/retry',
    );

    const jsonl = await wakerApi.exportSubagentBatchJsonl('thr-1', 'batch-1');
    expect(jsonl).toContain('"item_key":"market"');
    expect(mockFetch.mock.calls[7]?.[0]).toBe('/api/threads/thr-1/subagent-batches/batch-1/export');
  });

  it('calls unified personal IM assistant endpoints for DingTalk (/api/dws/*) and Feishu (/api/lark/*)', async () => {
    setStoredAccessToken('wkp_personal_im_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            user_id: 'u-1',
            dws_installed: true,
            authenticated: true,
            pending_drafts: 1,
            listener_running: true,
            listener_state: 'listening',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ running: true, state: 'listening', active_kinds: ['direct'], last_error: '' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            logs: [
              {
                id: 'dwsr_1',
                event_key: 'ev-1',
                listen_kind: 'direct',
                conversation_id: 'cid-1',
                sender_open_id: 'odid-1',
                sender_name: '张三',
                incoming_text: '评审会几点？',
                reply_text: '三点半。',
                status: 'draft',
                detail: '',
                created_at: '2026-12-13T04:00:00Z',
                updated_at: '2026-12-13T04:00:00Z',
              },
            ],
            total: 1,
            pending_drafts: 1,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            user_id: 'u-1',
            lark_installed: true,
            feishu_app_configured: true,
            authenticated: true,
            pending_drafts: 2,
            listener_running: true,
            listener_state: 'polling',
            runtime: {
              running: true,
              state: 'polling',
              watched_chats: ['oc_1'],
              poll_interval_seconds: 20,
              last_error: '',
            },
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            user_id: 'u-1',
            enabled: true,
            mode: 'whitelist_auto',
            watch_chat_ids: 'oc_1',
            poll_interval_seconds: 20,
            allowed_chat_ids: 'oc_1',
            allowed_sender_ids: 'ou_boss',
            excluded_senders: ['HR通知'],
            custom_prompt: '礼貌简短',
            reply_suffix: '-- 飞书助手',
            max_daily_replies: 50,
            conversation_cooldown_seconds: 30,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            logs: [
              {
                id: 'lrkr_1',
                event_key: 'om_1',
                chat_id: 'oc_1',
                message_id: 'om_1',
                sender_open_id: 'ou_li',
                sender_name: '李四',
                incoming_text: '周报发一下',
                reply_text: '好的，稍后发。',
                status: 'draft',
                detail: '',
                created_at: '2026-12-13T04:05:00Z',
                updated_at: '2026-12-13T04:05:00Z',
              },
            ],
            total: 1,
            pending_drafts: 2,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            id: 'lrkr_1',
            status: 'sent',
            reply_text: '已发送最新版周报。',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            chats: [{ chat_id: 'oc_1', name: '核心研发群', chat_mode: 'group', description: '' }],
            total: 1,
            notice: '',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            login_id: 'lrkc_demo',
            session_id: 'lrkc_demo',
            kind: 'config_init_new',
            status: 'awaiting_user',
            verification_url: 'https://open.feishu.cn/app/init',
            user_code: '',
            message: '请打开浏览器链接并在飞书中确认创建应用',
            expires_at: '2026-12-13T05:00:00Z',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    vi.stubGlobal('fetch', mockFetch);

    const dwsStatus = await wakerApi.getDwsStatus();
    expect(dwsStatus.pending_drafts).toBe(1);
    expect(mockFetch.mock.calls[0]?.[0]).toBe('/api/dws/status');

    const dwsRt = await wakerApi.startDwsAssistant();
    expect(dwsRt.running).toBe(true);
    expect(mockFetch.mock.calls[1]?.[0]).toBe('/api/dws/auto-reply/start');
    expect(mockFetch.mock.calls[1]?.[1]?.method).toBe('POST');

    const dwsLogs = await wakerApi.listDwsAutoReplyLogsResponse({ status: 'draft', q: '评审', limit: 50 });
    expect(dwsLogs.pending_drafts).toBe(1);
    expect(dwsLogs.logs).toHaveLength(1);
    expect(mockFetch.mock.calls[2]?.[0]).toBe('/api/dws/auto-reply/logs?status=draft&q=%E8%AF%84%E5%AE%A1&limit=50');

    const larkStatus = await wakerApi.getLarkStatus();
    expect(larkStatus.feishu_app_configured).toBe(true);
    expect(larkStatus.pending_drafts).toBe(2);
    expect(mockFetch.mock.calls[3]?.[0]).toBe('/api/lark/status');

    const larkSettings = await wakerApi.updateLarkAssistantSettings({
      enabled: true,
      mode: 'whitelist_auto',
      watch_chat_ids: 'oc_1',
      reply_suffix: '-- 飞书助手',
    });
    expect(larkSettings.mode).toBe('whitelist_auto');
    expect(mockFetch.mock.calls[4]?.[0]).toBe('/api/lark/assistant/settings');
    expect(mockFetch.mock.calls[4]?.[1]?.method).toBe('PUT');

    const larkLogs = await wakerApi.listLarkAssistantLogs({ status: 'draft', q: '周报', limit: 100 });
    expect(larkLogs.pending_drafts).toBe(2);
    expect(mockFetch.mock.calls[5]?.[0]).toBe('/api/lark/assistant/logs?status=draft&q=%E5%91%A8%E6%8A%A5&limit=100');

    const sentDraft = await wakerApi.sendLarkDraft('lrkr_1', '已发送最新版周报。');
    expect(sentDraft.status).toBe('sent');
    expect(mockFetch.mock.calls[6]?.[0]).toBe('/api/lark/assistant/logs/lrkr_1/send');
    expect(mockFetch.mock.calls[6]?.[1]?.body).toBe(JSON.stringify({ reply_text: '已发送最新版周报。' }));

    const chats = await wakerApi.listLarkChats('研发');
    expect(chats.chats[0]?.chat_id).toBe('oc_1');
    expect(mockFetch.mock.calls[7]?.[0]).toBe('/api/lark/chats?q=%E7%A0%94%E5%8F%91');

    const initNew = await wakerApi.startLarkConfigInitNew();
    expect(initNew.kind).toBe('config_init_new');
    expect(initNew.verification_url).toBe('https://open.feishu.cn/app/init');
    expect(mockFetch.mock.calls[8]?.[0]).toBe('/api/lark/config/init-new');
    expect(mockFetch.mock.calls[8]?.[1]?.method).toBe('POST');
  });

  it('calls proactive signal closure endpoints (test, generate-digest, summarize, outbox, retry, dispatch)', async () => {
    setStoredAccessToken('wkp_signal_token');
    const mockDigestResult = {
      digest_id: 'dg-1',
      session_id: 'sig-sess-1',
      delivery_channel: 'dws',
      delivery_target: 'user-1',
      outbox_id: 'ob-1',
      outbox_status: 'sent',
      delivery_receipt: 'rcpt-101',
    };
    const mockOutbox = {
      id: 'ob-1',
      user_id: 'u-1',
      digest_id: 'dg-1',
      title: '测试简报',
      channel_type: 'dws',
      delivery_target: '',
      status: 'sent',
      retry_count: 1,
      max_retries: 5,
      delivery_receipt: 'rcpt-202',
      created_at: '2026-12-26T00:00:00Z',
      updated_at: '2026-12-26T00:01:00Z',
    };
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            id: 'src-1',
            user_id: 'u-1',
            project_id: 'p-1',
            employee_id: 'research-analyst',
            name: 'Tech RSS',
            source_type: 'rss',
            endpoint_url: 'https://example.com/rss',
            config: {},
            relevance_threshold: 0.75,
            delivery_channel: 'dingtalk',
            delivery_target: 'manager4993',
            enabled: true,
            created_at: '2026-12-26T00:00:00Z',
            updated_at: '2026-12-26T00:00:00Z',
          }),
          { status: 201, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(mockDigestResult), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ ...mockDigestResult, event_id: 'ev-1' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({ ...mockDigestResult, merged_event_ids: ['ev-2', 'ev-3'] }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify([mockOutbox]), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(mockOutbox), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(mockOutbox), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      );
    vi.stubGlobal('fetch', mockFetch);

    const createdSrc = await wakerApi.createSignalSource({
      project_id: 'p-1',
      employee_id: 'research-analyst',
      name: 'Tech RSS',
      source_type: 'rss',
      endpoint_url: 'https://example.com/rss',
      relevance_threshold: 0.75,
      delivery_channel: 'dingtalk',
      delivery_target: 'manager4993',
    });
    expect(createdSrc.relevance_threshold).toBe(0.75);
    expect(createdSrc.delivery_channel).toBe('dingtalk');
    expect(createdSrc.delivery_target).toBe('manager4993');

    const testRes = await wakerApi.sendTestSignal({
      project_id: 'p-1',
      title: 'Test',
      delivery_channel: 'dws',
      bypass_threshold: true,
      dispatch_now: true,
    });
    expect(testRes.delivery_receipt).toBe('rcpt-101');
    expect(mockFetch.mock.calls[1]?.[0]).toBe('/api/signals/test');
    expect(mockFetch.mock.calls[1]?.[1]?.method).toBe('POST');

    const genRes = await wakerApi.generateDigestFromEvent('ev/1', { dispatch_now: true });
    expect(genRes.event_id).toBe('ev-1');
    expect(mockFetch.mock.calls[2]?.[0]).toBe('/api/signals/events/ev%2F1/generate-digest');
    expect(mockFetch.mock.calls[2]?.[1]?.method).toBe('POST');

    const sumRes = await wakerApi.summarizeSkippedEvents({
      event_ids: ['ev-2', 'ev-3'],
      title: '汇总',
      delivery_channel: 'web_only',
    });
    expect(sumRes.merged_event_ids).toEqual(['ev-2', 'ev-3']);
    expect(mockFetch.mock.calls[3]?.[0]).toBe('/api/signals/events/summarize');
    expect(mockFetch.mock.calls[3]?.[1]?.method).toBe('POST');

    const outboxList = await wakerApi.listSignalOutbox({ status: 'failed', limit: 20 });
    expect(outboxList).toHaveLength(1);
    expect(mockFetch.mock.calls[4]?.[0]).toBe('/api/signals/outbox?status=failed&limit=20');

    const retried = await wakerApi.retrySignalOutbox('ob-1', {
      channel_type: 'dws',
      delivery_target: '',
      dispatch_now: true,
    });
    expect(retried.delivery_receipt).toBe('rcpt-202');
    expect(mockFetch.mock.calls[5]?.[0]).toBe('/api/signals/outbox/ob-1/retry');
    expect(mockFetch.mock.calls[5]?.[1]?.body).toBe(
      JSON.stringify({ channel_type: 'dws', delivery_target: '', dispatch_now: true }),
    );

    const dispatched = await wakerApi.dispatchDigestWithTarget('dg-1', {
      channel_type: 'feishu',
      delivery_target: 'oc_123',
      dispatch_now: true,
    });
    expect(dispatched.status).toBe('sent');
    expect(mockFetch.mock.calls[6]?.[0]).toBe('/api/signals/digests/dg-1/dispatch');
    expect(mockFetch.mock.calls[6]?.[1]?.body).toBe(
      JSON.stringify({ channel_type: 'feishu', delivery_target: 'oc_123', dispatch_now: true }),
    );
  });
});
