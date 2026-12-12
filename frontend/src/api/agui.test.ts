import { describe, expect, it } from 'vitest';
import { createInitialAguiState, parseAguiSseLine, reduceAguiEvent } from './agui';

describe('AG-UI SSE parser & reducer', () => {
  it('parses valid SSE data lines and ignores comments/DONE', () => {
    expect(parseAguiSseLine(': keep-alive')).toBeNull();
    expect(parseAguiSseLine('')).toBeNull();
    expect(parseAguiSseLine('data: [DONE]')).toBeNull();
    const parsed = parseAguiSseLine(
      'data: {"type":"TEXT_MESSAGE_CONTENT","messageId":"m1","delta":"Hello"}',
    );
    expect(parsed).toEqual({
      type: 'TEXT_MESSAGE_CONTENT',
      messageId: 'm1',
      delta: 'Hello',
    });
  });

  it('accumulates reasoning, text deltas, and tool call lifecycle', () => {
    let state = createInitialAguiState('run-1');
    state = reduceAguiEvent(state, { type: 'RUN_STARTED', runId: 'run-real-1' });
    state = reduceAguiEvent(state, {
      type: 'REASONING_MESSAGE_CONTENT',
      delta: 'Checking files... ',
    });
    state = reduceAguiEvent(state, {
      type: 'TOOL_CALL_START',
      toolCallId: 'tc-1',
      toolCallName: 'read_file',
    });
    state = reduceAguiEvent(state, {
      type: 'TOOL_CALL_ARGS',
      toolCallId: 'tc-1',
      delta: '{"path":"README.md"}',
    });
    state = reduceAguiEvent(state, {
      type: 'TOOL_CALL_RESULT',
      toolCallId: 'tc-1',
      content: 'ok',
    });
    state = reduceAguiEvent(state, {
      type: 'TEXT_MESSAGE_CONTENT',
      delta: 'Done!',
    });
    state = reduceAguiEvent(state, { type: 'RUN_FINISHED' });

    expect(state.runId).toBe('run-real-1');
    expect(state.reasoning).toBe('Checking files... ');
    expect(state.text).toBe('Done!');
    expect(state.finished).toBe(true);
    expect(state.toolCalls).toEqual([
      {
        id: 'tc-1',
        name: 'read_file',
        args: '{"path":"README.md"}',
        result: 'ok',
        finished: true,
      },
    ]);
  });

  it('captures RUN_ERROR messages cleanly', () => {
    let state = createInitialAguiState('run-2');
    state = reduceAguiEvent(state, {
      type: 'RUN_ERROR',
      message: 'LLM concurrency timeout',
      code: 'RATE_LIMITED',
    });
    expect(state.finished).toBe(true);
    expect(state.error).toBe('LLM concurrency timeout');
  });

  it('captures RAW event error payloads cleanly', () => {
    let state = createInitialAguiState('run-3');
    state = reduceAguiEvent(state, {
      type: 'RAW',
      event: { error: 'Thread not found: t-missing' },
    });
    expect(state.error).toBe('Thread not found: t-missing');
  });
});
