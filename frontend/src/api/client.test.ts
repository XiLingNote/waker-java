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

  it('reads and patches user preferences and handles unauthenticated failures gracefully', async () => {
    setStoredAccessToken('wkp_pref_token');
    const mockFetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            notification_enabled: true,
            model_name: 'gpt-4.1',
            mode: 'research',
            reasoning_effort: null,
            locale: 'zh-CN',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ error: 'UNAUTHORIZED', message: 'Not logged in' }), {
          status: 401,
        }),
      );
    vi.stubGlobal('fetch', mockFetch);

    const prefs = await wakerApi.getPreferences('user-1');
    expect(prefs?.mode).toBe('research');
    const [getUrl, getInit] = mockFetch.mock.calls[0] as [string, RequestInit];
    expect(getUrl).toBe('/api/auth/preferences');
    expect((getInit.headers as Record<string, string>)['X-Expected-User-Id']).toBe('user-1');

    const patched = await wakerApi.patchPreferences({ mode: 'console' }, 'user-1');
    expect(patched).toBe(true);
    const [patchUrl, patchInit] = mockFetch.mock.calls[1] as [string, RequestInit];
    expect(patchUrl).toBe('/api/auth/preferences');
    expect(patchInit.method).toBe('PATCH');
    expect(patchInit.body).toBe(JSON.stringify({ mode: 'console' }));

    const fallbackPrefs = await wakerApi.getPreferences();
    expect(fallbackPrefs).toBeNull();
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
});
