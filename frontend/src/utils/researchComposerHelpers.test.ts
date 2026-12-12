import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ChatTimelineMessage } from '../types/waker';
import {
  MAX_GOAL_OBJECTIVE_CHARS,
  SUGGESTION_TEMPLATES,
  buildConversationOutline,
  buildPromptWithMentions,
  canPolishComposerInput,
  clearThreadDraft,
  detectActiveMentionTrigger,
  findSuggestionTemplatePlaceholder,
  formatThreadAsJson,
  formatThreadAsMarkdown,
  getComposerSubmitAction,
  getGoalObjectiveCounter,
  getLeadingSlashCommandQuery,
  getMatchingSlashCommands,
  isGoalObjectiveTooLong,
  loadThreadDraft,
  parseCompactCommand,
  parseGoalCommand,
  sanitizeExportFilename,
  saveThreadDraft,
} from './researchComposerHelpers';

describe('researchComposerHelpers', () => {
  beforeEach(() => {
    const store = new Map<string, string>();
    vi.stubGlobal('sessionStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => {
        store.set(k, v);
      },
      removeItem: (k: string) => {
        store.delete(k);
      },
    });
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('parses /goal and /compact slash commands accurately and guards polishing', () => {
    expect(parseGoalCommand('/goal')).toEqual({ kind: 'status' });
    expect(parseGoalCommand('  /GOAL  ')).toEqual({ kind: 'status' });
    expect(parseGoalCommand('/goal clear')).toEqual({ kind: 'clear' });
    expect(parseGoalCommand('/goal reset')).toEqual({ kind: 'clear' });
    expect(parseGoalCommand('/goal off')).toEqual({ kind: 'clear' });
    expect(parseGoalCommand('/goal 输出包含引用和行动项的竞品报告')).toEqual({
      kind: 'set',
      objective: '输出包含引用和行动项的竞品报告',
    });
    expect(parseGoalCommand('普通问题 /goal 不触发')).toBeNull();

    expect(parseCompactCommand('/compact')).toEqual({ matched: true });
    expect(parseCompactCommand('/compact 保留架构决策')).toEqual({
      matched: true,
      focus: '保留架构决策',
    });
    expect(parseCompactCommand('/context compact')).toEqual({ matched: true });
    expect(parseCompactCommand('请帮我压缩一下')).toBeNull();

    expect(canPolishComposerInput('/goal 完成调研')).toBe(false);
    expect(canPolishComposerInput('/compact')).toBe(false);
    expect(canPolishComposerInput('分析当前架构瓶颈')).toBe(true);
    expect(canPolishComposerInput('   ')).toBe(false);
  });

  it('enforces 4000-char goal limit counter and submit action routing', () => {
    const nearLimit = `/goal ${'a'.repeat(3650)}`;
    const counter = getGoalObjectiveCounter(nearLimit);
    expect(counter).toEqual({
      length: 3650,
      max: MAX_GOAL_OBJECTIVE_CHARS,
      overLimit: false,
    });

    const overLimitObjective = 'b'.repeat(4001);
    expect(isGoalObjectiveTooLong(overLimitObjective)).toBe(true);
    expect(getGoalObjectiveCounter(`/goal ${overLimitObjective}`)?.overLimit).toBe(true);

    expect(
      getComposerSubmitAction({ text: '/goal 完成分析', mentionCount: 0, streaming: false }),
    ).toEqual({
      kind: 'goal',
      command: { kind: 'set', objective: '完成分析' },
    });
    expect(
      getComposerSubmitAction({ text: '/compact', mentionCount: 0, streaming: false }),
    ).toEqual({
      kind: 'compact',
      focus: undefined,
    });
    expect(
      getComposerSubmitAction({ text: '继续分析', mentionCount: 0, streaming: true }),
    ).toEqual({
      kind: 'stop',
    });
    expect(getComposerSubmitAction({ text: '   ', mentionCount: 0, streaming: false })).toEqual({
      kind: 'empty',
    });
    expect(getComposerSubmitAction({ text: '研究主题', mentionCount: 1, streaming: false })).toEqual(
      { kind: 'message' },
    );

    expect(getLeadingSlashCommandQuery('/go')).toBe('go');
    expect(getLeadingSlashCommandQuery('/goal cl')).toBe('goal cl');
    expect(getLeadingSlashCommandQuery('/goal 完成目标')).toBe('goal 完成目标');
    expect(getMatchingSlashCommands('compact').map((c) => c.id)).toEqual(['compact']);
  });

  it('detects @ mention triggers without colliding with email addresses and formats context', () => {
    expect(detectActiveMentionTrigger('@deep', 5)).toEqual({ start: 0, end: 5, query: 'deep' });
    expect(detectActiveMentionTrigger('请使用 @skill', 10)).toEqual({
      start: 4,
      end: 10,
      query: 'skill',
    });
    expect(detectActiveMentionTrigger('user@example.com', 16)).toBeNull();
    expect(detectActiveMentionTrigger('@done 后续问题', 10)).toBeNull();

    const prompt = buildPromptWithMentions('请对比核心差异', [
      { kind: 'skill', id: 'deep-research', label: 'deep-research', subtitle: '深度调研技能' },
      {
        kind: 'document',
        id: 'doc-1',
        label: 'Q4-report.pdf',
        attachedPath: '/uploads/Q4-report.pdf',
      },
      { kind: 'thread', id: 'thr-9', label: '历史架构复盘', subtitle: '讨论了虚拟线程方案' },
    ]);
    expect(prompt).toContain('<referenced_context>');
    expect(prompt).toContain('[Skill] deep-research：深度调研技能');
    expect(prompt).toContain('[项目文档] Q4-report.pdf（已挂载至工作区：/uploads/Q4-report.pdf）');
    expect(prompt).toContain('[历史会话] 历史架构复盘（摘要：讨论了虚拟线程方案）');
    expect(prompt).toContain('请对比核心差异');
  });

  it('provides 6 welcome templates and detects [主题]/[来源] placeholders', () => {
    expect(SUGGESTION_TEMPLATES.map((t) => t.label)).toEqual([
      '写作',
      '研究',
      '收集',
      '学习',
      '网页',
      '技能创建',
    ]);
    for (const tpl of SUGGESTION_TEMPLATES) {
      const placeholder = findSuggestionTemplatePlaceholder(tpl.prompt);
      expect(placeholder).not.toBeNull();
      expect(['[主题]', '[来源]']).toContain(placeholder?.token);
    }
    expect(findSuggestionTemplatePlaceholder('分析 Spring AI 与 AgentScope 差异')).toBeNull();
  });

  it('exports conversations as clean Markdown and JSON while building chapter outline', () => {
    const messages: ChatTimelineMessage[] = [
      {
        id: 'u-1',
        role: 'user',
        content: '<referenced_context>\n- [Skill] research\n</referenced_context>\n\n第一问：分析多模型路由策略',
        ts: '2026-12-12T03:00:00Z',
      },
      {
        id: 'a-1',
        role: 'assistant',
        content: '## 结论\n建议通过 LiteLLM 统一网关。',
        runId: 'run-1',
        ts: '2026-12-12T03:00:10Z',
      },
      {
        id: 's-1',
        role: 'system',
        content: '上下文压缩完成',
        ts: '2026-12-12T03:01:00Z',
      },
      {
        id: 'u-2',
        role: 'user',
        content:
          '第二问：给出具体的成本优化指标体系、多活容灾演练策略、季度里程碑规划方案以及详细风险回滚说明用于高层汇报展示',
        ts: '2026-12-12T03:02:00Z',
      },
    ];

    const md = formatThreadAsMarkdown(
      {
        threadId: 'thr-exp-1',
        title: '架构研究: Q4/评审',
        employeeId: 'research-analyst',
        goalObjective: '输出可执行路线图',
        exportedAt: '2026-12-12T04:00:00Z',
      },
      messages,
    );
    expect(md).toContain('# 架构研究: Q4/评审');
    expect(md).toContain('**活动目标**: 输出可执行路线图');
    expect(md).toContain('## User');
    expect(md).toContain('## Assistant');
    expect(md).not.toContain('上下文压缩完成');

    const json = JSON.parse(
      formatThreadAsJson(
        {
          threadId: 'thr-exp-1',
          title: '架构研究',
          employeeId: 'research-analyst',
          goalObjective: '输出可执行路线图',
          exportedAt: '2026-12-12T04:00:00Z',
        },
        messages,
      ),
    ) as {
      thread_id: string;
      goal: string;
      messages: Array<{ id: string; role: string }>;
    };
    expect(json.thread_id).toBe('thr-exp-1');
    expect(json.goal).toBe('输出可执行路线图');
    expect(json.messages.map((m) => m.id)).toEqual(['u-1', 'a-1', 'u-2']);

    expect(sanitizeExportFilename('架构研究: Q4/评审?')).toBe('架构研究-Q4评审');

    const outline = buildConversationOutline(messages);
    expect(outline).toHaveLength(2);
    expect(outline[0]?.turnNumber).toBe(1);
    expect(outline[0]?.title).toBe('第一问：分析多模型路由策略');
    expect(outline[1]?.turnNumber).toBe(2);
    expect(outline[1]?.title.endsWith('…')).toBe(true);
  });

  it('persists, restores, and clears per-thread drafts in sessionStorage', () => {
    expect(loadThreadDraft('thr-draft-1')).toBe('');
    saveThreadDraft('thr-draft-1', '未发送的研究草稿');
    saveThreadDraft('thr-draft-2', '另一个会话草稿');
    expect(loadThreadDraft('thr-draft-1')).toBe('未发送的研究草稿');
    expect(loadThreadDraft('thr-draft-2')).toBe('另一个会话草稿');

    clearThreadDraft('thr-draft-1');
    expect(loadThreadDraft('thr-draft-1')).toBe('');
    expect(loadThreadDraft('thr-draft-2')).toBe('另一个会话草稿');
  });
});
