import { describe, expect, it } from 'vitest';
import { formatStructuredPayload } from './ResearchMessageFolds';
import { PERSONAL_IM_LOG_STATUS_LABELS } from './PersonalImUnifiedLogsSection';

describe('ResearchMessageFolds & PersonalImUnifiedLogsSection helpers', () => {
  it('formats JSON tool payloads with 2-space indentation and preserves plain text', () => {
    expect(formatStructuredPayload('')).toBe('');
    expect(formatStructuredPayload('   ')).toBe('');
    expect(formatStructuredPayload('{"query":"waker","limit":5}')).toBe(
      '{\n  "query": "waker",\n  "limit": 5\n}',
    );
    expect(formatStructuredPayload('non-json plain output')).toBe('non-json plain output');
  });

  it('defines localized status badges for all personal IM log lifecycle states', () => {
    expect(PERSONAL_IM_LOG_STATUS_LABELS.draft.label).toBe('待审批草稿');
    expect(PERSONAL_IM_LOG_STATUS_LABELS.sent.label).toBe('已发送');
    expect(PERSONAL_IM_LOG_STATUS_LABELS.discarded.label).toBe('已丢弃');
    expect(PERSONAL_IM_LOG_STATUS_LABELS.skipped.label).toBe('已跳过');
    expect(PERSONAL_IM_LOG_STATUS_LABELS.failed.label).toBe('发送失败');
  });
});
