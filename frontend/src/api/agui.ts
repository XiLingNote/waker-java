import { getStoredAccessToken } from './client';
import type { ChatToolCall } from '../types/waker';

export interface AguiEventPayload {
  type: string;
  threadId?: string;
  runId?: string;
  messageId?: string;
  role?: string;
  delta?: string;
  toolCallId?: string;
  toolCallName?: string;
  content?: string;
  message?: string;
  code?: string;
  outcome?: unknown;
  [key: string]: unknown;
}

export interface AguiStreamState {
  text: string;
  reasoning: string;
  toolCalls: ChatToolCall[];
  runId: string;
  finished: boolean;
  error?: string;
}

export function createInitialAguiState(runId: string): AguiStreamState {
  return {
    text: '',
    reasoning: '',
    toolCalls: [],
    runId,
    finished: false,
  };
}

export function parseAguiSseLine(rawLine: string): AguiEventPayload | null {
  const line = rawLine.trim();
  if (!line || line.startsWith(':')) {
    return null;
  }
  const payload = line.startsWith('data:') ? line.slice(5).trim() : line;
  if (!payload || payload === '[DONE]') {
    return null;
  }
  try {
    const parsed = JSON.parse(payload) as unknown;
    if (typeof parsed === 'object' && parsed !== null && 'type' in parsed) {
      return parsed as AguiEventPayload;
    }
    return null;
  } catch {
    return null;
  }
}

export function reduceAguiEvent(
  prev: AguiStreamState,
  event: AguiEventPayload,
): AguiStreamState {
  const next: AguiStreamState = {
    ...prev,
    toolCalls: prev.toolCalls.map((tc) => ({ ...tc })),
  };

  switch (event.type) {
    case 'RUN_STARTED':
      if (event.runId) {
        next.runId = String(event.runId);
      }
      break;

    case 'REASONING_MESSAGE_CONTENT':
    case 'REASONING_MESSAGE_CHUNK':
      if (typeof event.delta === 'string') {
        next.reasoning += event.delta;
      }
      break;

    case 'TEXT_MESSAGE_CONTENT':
    case 'TEXT_MESSAGE_CHUNK':
      if (typeof event.delta === 'string') {
        next.text += event.delta;
      }
      break;

    case 'TOOL_CALL_START': {
      const id = String(event.toolCallId ?? `tc-${next.toolCalls.length + 1}`);
      const name = String(event.toolCallName ?? 'tool');
      if (!next.toolCalls.some((tc) => tc.id === id)) {
        next.toolCalls.push({ id, name, args: '', finished: false });
      }
      break;
    }

    case 'TOOL_CALL_ARGS': {
      const id = String(event.toolCallId ?? '');
      const tc = next.toolCalls.find((item) => item.id === id);
      if (tc && typeof event.delta === 'string') {
        tc.args += event.delta;
      }
      break;
    }

    case 'TOOL_CALL_END': {
      const id = String(event.toolCallId ?? '');
      const tc = next.toolCalls.find((item) => item.id === id);
      if (tc) {
        tc.finished = true;
      }
      break;
    }

    case 'TOOL_CALL_RESULT': {
      const id = String(event.toolCallId ?? '');
      const tc = next.toolCalls.find((item) => item.id === id);
      if (tc) {
        tc.result = typeof event.content === 'string' ? event.content : JSON.stringify(event.content ?? '');
        tc.finished = true;
      }
      break;
    }

    case 'RUN_FINISHED':
      next.finished = true;
      break;

    case 'RUN_ERROR':
      next.finished = true;
      next.error =
        typeof event.message === 'string' && event.message
          ? event.message
          : 'AG-UI 运行出错';
      break;

    case 'RAW': {
      const rawPayload = event.event;
      if (
        typeof rawPayload === 'object' &&
        rawPayload !== null &&
        'error' in rawPayload &&
        typeof (rawPayload as { error?: unknown }).error === 'string'
      ) {
        next.error = (rawPayload as { error: string }).error;
      }
      break;
    }

    default:
      break;
  }

  return next;
}

export interface RunAguiOptions {
  employeeId: string;
  threadId: string;
  runId: string;
  messageText: string;
  forwardedProps?: Record<string, unknown>;
  signal?: AbortSignal;
  onEvent?: (event: AguiEventPayload, state: AguiStreamState) => void;
}

export async function streamAguiRun(options: RunAguiOptions): Promise<AguiStreamState> {
  const token = getStoredAccessToken();
  const url = `/agui/run/${encodeURIComponent(options.employeeId)}`;
  const body = {
    threadId: options.threadId,
    runId: options.runId,
    messages: [
      {
        id: `msg-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
        role: 'user',
        content: options.messageText,
      },
    ],
    ...(options.forwardedProps ? { forwardedProps: options.forwardedProps } : {}),
  };

  const resp = await fetch(url, {
    method: 'POST',
    credentials: 'same-origin',
    signal: options.signal,
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      'X-Agent-Id': options.employeeId,
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify(body),
  });

  if (!resp.ok) {
    const errText = await resp.text();
    throw new Error(errText || `AG-UI HTTP ${resp.status}`);
  }

  if (!resp.body) {
    throw new Error('AG-UI 响应体为空');
  }

  const reader = resp.body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';
  let state = createInitialAguiState(options.runId);

  while (true) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split(/\r?\n/);
    buffer = lines.pop() ?? '';
    for (const line of lines) {
      const event = parseAguiSseLine(line);
      if (event) {
        state = reduceAguiEvent(state, event);
        options.onEvent?.(event, state);
      }
    }
  }

  if (buffer.trim()) {
    const trailingEvent = parseAguiSseLine(buffer);
    if (trailingEvent) {
      state = reduceAguiEvent(state, trailingEvent);
      options.onEvent?.(trailingEvent, state);
    }
  }

  return state;
}
