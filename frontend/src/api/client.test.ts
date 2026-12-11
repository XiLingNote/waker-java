import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, apiRequest, setStoredAccessToken } from './client';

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
});
