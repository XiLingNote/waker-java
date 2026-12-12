import { describe, expect, it } from 'vitest';
import type { KnowledgeCatalogResponse, QueuedResearchMessage } from '../types/waker';
import {
  DEFAULT_KNOWLEDGE_SCOPE,
  buildPromptForQueuedMessage,
  buildSidecarPromptWithQuote,
  buildSidecarSessionId,
  computeBatchProgress,
  dequeueNextResearchMessage,
  enqueueResearchMessage,
  formatKnowledgeScopeLabel,
  getBatchStatusMeta,
  mergeSidecarConclusionIntoInput,
  normalizeKnowledgeScope,
  removeQueuedResearchMessage,
  toggleQueuedResearchMessageMode,
  toggleScopeItemId,
} from './researchAdvancedHelpers';
import { getComposerSubmitAction } from './researchComposerHelpers';
import { buildAguiForwardedProps } from './researchPreferences';

const SAMPLE_CATALOG: KnowledgeCatalogResponse = {
  projects: [
    {
      id: 'proj-alpha',
      name: 'Alpha 架构文档库',
      description: '核心架构资料',
      document_count: 3,
      documents: [],
    },
    {
      id: 'proj-beta',
      name: 'Beta 产品调研',
      description: '产品资料',
      document_count: 1,
      documents: [],
    },
  ],
  providers: [
    {
      name: 'project_document',
      type: 'project_document',
      enabled: true,
      available: true,
      capabilities: ['retrieve', 'scoped_retrieve'],
      datasets: [],
    },
    {
      name: 'ragflow',
      type: 'ragflow',
      enabled: true,
      available: true,
      capabilities: ['catalog', 'retrieve'],
      datasets: [
        {
          id: 'ds-sla',
          name: 'SLA 规范库',
          provider: 'ragflow',
          document_count: 12,
        },
      ],
    },
  ],
  datasets: [
    {
      id: 'ds-sla',
      name: 'SLA 规范库',
      provider: 'ragflow',
      document_count: 12,
    },
  ],
  total_projects: 2,
  total_documents: 4,
  total_datasets: 1,
  enabled_external_providers: ['ragflow'],
};

describe('researchAdvancedHelpers (Sidecar, KnowledgeScope, Queue/Steer, SubagentBatch)', () => {
  it('builds safe sidecar session IDs matching backend threadId rules and formats quotes', () => {
    const sid = buildSidecarSessionId('proactive:proj-1:evt-9', 'abc123');
    expect(sid).toBe('sidecar:proactive:proj-1:evt-9:abc123');
    expect(sid.length).toBeLessThanOrEqual(128);
    expect(/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(sid)).toBe(true);
    expect(sid.includes('::')).toBe(false);

    const sanitized = buildSidecarSessionId('::bad//thread::', 'id_1');
    expect(sanitized.startsWith('sidecar:')).toBe(true);
    expect(sanitized.includes('::')).toBe(false);
    expect(/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(sanitized)).toBe(true);

    const quotedPrompt = buildSidecarPromptWithQuote('这段指标怎么计算？', 'P99 延迟需控制在 42ms 以内');
    expect(quotedPrompt).toContain('<selected_excerpt>');
    expect(quotedPrompt).toContain('P99 延迟需控制在 42ms 以内');
    expect(quotedPrompt).toContain('这段指标怎么计算？');

    expect(buildSidecarPromptWithQuote('直接追问', '')).toBe('直接追问');

    expect(mergeSidecarConclusionIntoInput('', '确认采用方案 B')).toBe('[侧边追问结论]\n确认采用方案 B');
    expect(mergeSidecarConclusionIntoInput('继续完善报告', '确认采用方案 B')).toBe(
      '继续完善报告\n\n[侧边追问结论]\n确认采用方案 B',
    );
  });

  it('normalizes knowledge scopes, toggles IDs, formats labels, and passes forwardedProps', () => {
    expect(normalizeKnowledgeScope(undefined)).toEqual(DEFAULT_KNOWLEDGE_SCOPE);
    expect(
      normalizeKnowledgeScope({ mode: 'disabled', datasetIds: ['ds-1'], projectIds: ['p-1'] }),
    ).toEqual({ mode: 'disabled', datasetIds: [], projectIds: [] });

    const selected = normalizeKnowledgeScope({
      mode: 'selected',
      datasetIds: ['ds-sla', ' ds-sla ', ''],
      projectIds: ['proj-alpha'],
    });
    expect(selected).toEqual({
      mode: 'selected',
      datasetIds: ['ds-sla'],
      projectIds: ['proj-alpha'],
    });

    expect(toggleScopeItemId(['a'], 'b')).toEqual(['a', 'b']);
    expect(toggleScopeItemId(['a', 'b'], 'a')).toEqual(['b']);

    expect(formatKnowledgeScopeLabel(DEFAULT_KNOWLEDGE_SCOPE, SAMPLE_CATALOG)).toBe('知识库 · 全部');
    expect(
      formatKnowledgeScopeLabel({ mode: 'disabled', datasetIds: [], projectIds: [] }, SAMPLE_CATALOG),
    ).toBe('知识库 · 关闭');
    expect(
      formatKnowledgeScopeLabel(
        { mode: 'selected', datasetIds: [], projectIds: ['proj-alpha'] },
        SAMPLE_CATALOG,
      ),
    ).toBe('知识库 · Alpha 架构文档库');
    expect(formatKnowledgeScopeLabel(selected, SAMPLE_CATALOG)).toBe('知识库 · 已选 2 项');

    const forwarded = buildAguiForwardedProps({
      projectId: 'proj-alpha',
      mode: 'pro',
      modelName: 'test-model',
      reasoningEffort: 'medium',
      approvalMode: 'auto',
      thinkingEnabled: true,
      knowledgeScope: selected,
    });
    expect(forwarded.knowledgeScope).toEqual({
      mode: 'selected',
      datasetIds: ['ds-sla'],
      projectIds: ['proj-alpha'],
    });
  });

  it('orders steer messages ahead of queued messages and supports streaming queue submit action', () => {
    expect(
      getComposerSubmitAction({
        text: '补充最新约束',
        mentionCount: 0,
        streaming: true,
        allowQueueWhileStreaming: true,
      }),
    ).toEqual({ kind: 'queue' });

    const q1: QueuedResearchMessage = {
      id: 'q1',
      promptToSend: '第一条普通排队',
      displayText: '第一条普通排队',
      mode: 'queue',
      createdAt: '2026-12-12T04:00:00Z',
    };
    const q2: QueuedResearchMessage = {
      id: 'q2',
      promptToSend: '紧急纠偏指令',
      displayText: '紧急纠偏指令',
      mode: 'steer',
      createdAt: '2026-12-12T04:00:01Z',
    };
    const q3: QueuedResearchMessage = {
      id: 'q3',
      promptToSend: '第二条普通排队',
      displayText: '第二条普通排队',
      mode: 'queue',
      createdAt: '2026-12-12T04:00:02Z',
    };

    let list = enqueueResearchMessage([], q1);
    list = enqueueResearchMessage(list, q2);
    list = enqueueResearchMessage(list, q3);
    expect(list.map((i) => i.id)).toEqual(['q2', 'q1', 'q3']);

    // 将 q3 切换为 steer，自动升序排在 q2 之后、q1 之前
    list = toggleQueuedResearchMessageMode(list, 'q3');
    expect(list.map((i) => `${i.id}:${i.mode}`)).toEqual(['q2:steer', 'q3:steer', 'q1:queue']);

    const { next, rest } = dequeueNextResearchMessage(list);
    expect(next?.id).toBe('q2');
    expect(buildPromptForQueuedMessage(next!)).toContain('<steer_priority>');
    expect(buildPromptForQueuedMessage(q1)).toBe('第一条普通排队');

    const afterRemove = removeQueuedResearchMessage(rest, 'q3');
    expect(afterRemove.map((i) => i.id)).toEqual(['q1']);
  });

  it('computes subagent batch progress and status badge metadata accurately', () => {
    expect(
      computeBatchProgress({
        total_items: 4,
        completed_items: 2,
        failed_items: 1,
        cancelled_items: 0,
        status: 'running',
      }),
    ).toEqual({ percent: 50, finishedCount: 3, isActive: true });

    expect(
      computeBatchProgress({
        total_items: 3,
        completed_items: 3,
        failed_items: 0,
        cancelled_items: 0,
        status: 'completed',
      }),
    ).toEqual({ percent: 100, finishedCount: 3, isActive: false });

    expect(getBatchStatusMeta('running').label).toBe('执行中');
    expect(getBatchStatusMeta('paused').label).toBe('已暂停');
    expect(getBatchStatusMeta('partial_failed').label).toBe('部分失败');
    expect(getBatchStatusMeta('cancelled').label).toBe('已取消');
  });
});
