import type { ChatTimelineMessage } from '../types/waker';

export const MAX_GOAL_OBJECTIVE_CHARS = 4000;
export const GOAL_OBJECTIVE_COUNTER_VISIBLE_AT = Math.floor(MAX_GOAL_OBJECTIVE_CHARS * 0.9);
export const CONVERSATION_CHAPTER_TITLE_MAX_LENGTH = 48;
export const DRAFT_STORAGE_PREFIX = 'waker_research_draft_v1:';

export type GoalCommand =
  | { kind: 'status' }
  | { kind: 'clear' }
  | { kind: 'set'; objective: string };

export type ComposerSubmitAction =
  | { kind: 'goal'; command: GoalCommand }
  | { kind: 'compact'; focus?: string }
  | { kind: 'stop' }
  | { kind: 'queue' }
  | { kind: 'empty' }
  | { kind: 'message' };

export interface SlashCommandSuggestion {
  id: string;
  command: string;
  insertText: string;
  label: string;
  description: string;
  submitImmediately?: boolean;
}

export const SLASH_COMMAND_SUGGESTIONS: readonly SlashCommandSuggestion[] = [
  {
    id: 'goal-set',
    command: '/goal <完成条件>',
    insertText: '/goal ',
    label: '设定会话目标',
    description: '设置跨轮持久化完成条件，自动注入到每轮研究上下文',
  },
  {
    id: 'goal-status',
    command: '/goal',
    insertText: '/goal',
    label: '查看当前目标',
    description: '查询当前会话正在生效的活动目标状态',
    submitImmediately: true,
  },
  {
    id: 'goal-clear',
    command: '/goal clear',
    insertText: '/goal clear',
    label: '清除会话目标',
    description: '清除当前线程的持久化目标，后续轮次不再注入',
    submitImmediately: true,
  },
  {
    id: 'compact',
    command: '/compact',
    insertText: '/compact',
    label: '压缩上下文',
    description: '归档早期对话历史为结构化摘要，释放上下文窗口',
    submitImmediately: true,
  },
];

export function parseGoalCommand(value: string): GoalCommand | null {
  const trimmed = value.trim();
  const match = /^\/goal(?:\s+|$)/i.exec(trimmed);
  if (!match) {
    return null;
  }
  const args = trimmed.slice(match[0].length).trim();
  if (!args) {
    return { kind: 'status' };
  }
  if (['clear', 'reset', 'off'].includes(args.toLowerCase())) {
    return { kind: 'clear' };
  }
  return { kind: 'set', objective: args };
}

export function parseCompactCommand(value: string): { matched: true; focus?: string } | null {
  const trimmed = value.trim();
  const match = /^\/(?:compact|context\s+compact)(?:\s+(.*))?$/i.exec(trimmed);
  if (!match) {
    return null;
  }
  const focus = (match[1] ?? '').trim();
  return focus ? { matched: true, focus } : { matched: true };
}

export function isGoalObjectiveTooLong(objective: string): boolean {
  return objective.length > MAX_GOAL_OBJECTIVE_CHARS;
}

export interface GoalObjectiveCounter {
  length: number;
  max: number;
  overLimit: boolean;
}

export function getGoalObjectiveCounter(value: string): GoalObjectiveCounter | null {
  const cmd = parseGoalCommand(value);
  if (cmd?.kind !== 'set') {
    return null;
  }
  const length = cmd.objective.length;
  if (length < GOAL_OBJECTIVE_COUNTER_VISIBLE_AT) {
    return null;
  }
  return {
    length,
    max: MAX_GOAL_OBJECTIVE_CHARS,
    overLimit: length > MAX_GOAL_OBJECTIVE_CHARS,
  };
}

export function canPolishComposerInput(value: string): boolean {
  const trimmed = value.trim();
  if (!trimmed) return false;
  return parseGoalCommand(trimmed) === null && parseCompactCommand(trimmed) === null;
}

export function getLeadingSlashCommandQuery(value: string): string | null {
  if (!value.startsWith('/')) {
    return null;
  }
  const body = value.slice(1);
  if (body.includes('\n')) {
    return null;
  }
  // 允许输入 "/goal c" 时仍继续提示 "/goal clear"
  if (/^goal\s+\S*$/i.test(body)) {
    return body.toLowerCase();
  }
  if (/\s/.test(body)) {
    return null;
  }
  return body.toLowerCase();
}

export function getMatchingSlashCommands(query: string): SlashCommandSuggestion[] {
  const q = query.trim().toLowerCase();
  if (!q) {
    return [...SLASH_COMMAND_SUGGESTIONS];
  }
  return SLASH_COMMAND_SUGGESTIONS.filter(
    (item) =>
      item.command.toLowerCase().includes(q) ||
      item.label.toLowerCase().includes(q) ||
      item.description.toLowerCase().includes(q),
  );
}

export function getComposerSubmitAction(params: {
  text: string;
  mentionCount?: number;
  streaming: boolean;
  allowQueueWhileStreaming?: boolean;
}): ComposerSubmitAction {
  const mentionCount = params.mentionCount ?? 0;
  const hasPayload = Boolean(params.text.trim()) || mentionCount > 0;
  const goalCommand = parseGoalCommand(params.text);
  if (goalCommand && mentionCount === 0) {
    return { kind: 'goal', command: goalCommand };
  }
  const compactCommand = parseCompactCommand(params.text);
  if (compactCommand && mentionCount === 0) {
    return { kind: 'compact', focus: compactCommand.focus };
  }
  if (params.streaming) {
    if (params.allowQueueWhileStreaming && hasPayload) {
      return { kind: 'queue' };
    }
    return { kind: 'stop' };
  }
  if (!hasPayload) {
    return { kind: 'empty' };
  }
  return { kind: 'message' };
}

// ---------- 欢迎态快捷建议模板与占位符检测 ----------

export interface SuggestionTemplateItem {
  id: 'writing' | 'research' | 'collect' | 'learn' | 'webpage' | 'skill';
  label: string;
  badge: string;
  prompt: string;
}

export const SUGGESTION_TEMPLATES: readonly SuggestionTemplateItem[] = [
  {
    id: 'writing',
    label: '写作',
    badge: '结构化文章',
    prompt: '撰写一篇关于[主题]的深度技术博客文章，包含背景洞察、核心拆解与实践案例。',
  },
  {
    id: 'research',
    label: '研究',
    badge: '深度调研',
    prompt: '深入浅出地研究一下[主题]，对比主流方案并总结核心发现与落地建议。',
  },
  {
    id: 'collect',
    label: '收集',
    badge: '情报汇总',
    prompt: '从[来源]收集最新数据与一手事实，整理为结构化分析报告与关键指标表。',
  },
  {
    id: 'learn',
    label: '学习',
    badge: '体系教程',
    prompt: '系统学习关于[主题]的核心原理，并为我生成一份循序渐进的实战教程与练习清单。',
  },
  {
    id: 'webpage',
    label: '网页',
    badge: '交互原型',
    prompt: '设计并生成一个关于[主题]的高颜值单页交互展示网页，输出完整代码与预览说明。',
  },
  {
    id: 'skill',
    label: '技能创建',
    badge: '能力沉淀',
    prompt: '帮我基于[主题]的工作流沉淀一个可复用的 Skill 规范（含 SKILL.md、触发条件与验证步骤）。',
  },
];

export const SUGGESTION_TEMPLATE_PLACEHOLDER_PATTERN = /\[(?:主题|来源|topic|source)\]/i;

export function findSuggestionTemplatePlaceholder(
  text: string,
): { start: number; end: number; token: string } | null {
  const match = SUGGESTION_TEMPLATE_PLACEHOLDER_PATTERN.exec(text);
  if (!match) {
    return null;
  }
  return {
    start: match.index,
    end: match.index + match[0].length,
    token: match[0],
  };
}

// ---------- @ 引用触发解析与上下文拼接 ----------

export interface ComposerMentionItem {
  kind: 'skill' | 'document' | 'thread';
  id: string;
  label: string;
  subtitle?: string;
  projectId?: string;
  docId?: string;
  attachedPath?: string;
}

export interface ActiveMentionTrigger {
  start: number;
  end: number;
  query: string;
}

export function detectActiveMentionTrigger(
  value: string,
  cursorPos: number,
): ActiveMentionTrigger | null {
  const safeCursor = Math.max(0, Math.min(cursorPos, value.length));
  const beforeCursor = value.slice(0, safeCursor);
  const atIndex = beforeCursor.lastIndexOf('@');
  if (atIndex === -1) {
    return null;
  }
  // 仅允许 @ 出现在文本起始位置或空白/标点分隔符之后，避免误触邮箱地址
  if (atIndex > 0 && !/[\s(（[【,，;；:：]/.test(beforeCursor[atIndex - 1]!)) {
    return null;
  }
  const query = beforeCursor.slice(atIndex + 1);
  if (/[\s\n]/.test(query)) {
    return null;
  }
  return {
    start: atIndex,
    end: safeCursor,
    query,
  };
}

export function buildPromptWithMentions(
  rawPrompt: string,
  mentions: readonly ComposerMentionItem[],
): string {
  const body = rawPrompt.trim();
  if (mentions.length === 0) {
    return body;
  }
  const refLines = mentions.map((item) => {
    if (item.kind === 'skill') {
      return `- [Skill] ${item.label}${item.subtitle ? `：${item.subtitle}` : ''}`;
    }
    if (item.kind === 'document') {
      const pathHint = item.attachedPath ? `（已挂载至工作区：${item.attachedPath}）` : '';
      return `- [项目文档] ${item.label}${pathHint}`;
    }
    return `- [历史会话] ${item.label}${item.subtitle ? `（摘要：${item.subtitle}）` : ''}`;
  });
  const block = `<referenced_context>\n${refLines.join('\n')}\n</referenced_context>`;
  return body ? `${block}\n\n${body}` : block;
}

// ---------- 对话章节大纲（Outline） ----------

export interface ConversationOutlineChapter {
  id: string;
  turnNumber: number;
  messageIndex: number;
  title: string;
  ts: string;
}

export function buildConversationOutline(
  messages: readonly ChatTimelineMessage[],
  fallbackTitle = '用户提问',
): ConversationOutlineChapter[] {
  const chapters: ConversationOutlineChapter[] = [];
  let turnNumber = 0;

  messages.forEach((msg, index) => {
    if (msg.role !== 'user') return;
    turnNumber += 1;
    const cleaned = (msg.content || '')
      .replace(/<referenced_context>[\s\S]*?<\/referenced_context>\s*/gi, '')
      .replace(/\s+/g, ' ')
      .trim();
    const chars = Array.from(cleaned);
    const title =
      chars.length === 0
        ? `${fallbackTitle} #${turnNumber}`
        : chars.length <= CONVERSATION_CHAPTER_TITLE_MAX_LENGTH
          ? cleaned
          : `${chars.slice(0, CONVERSATION_CHAPTER_TITLE_MAX_LENGTH).join('')}…`;

    chapters.push({
      id: msg.id || `turn-${index}`,
      turnNumber,
      messageIndex: index,
      title,
      ts: msg.ts,
    });
  });

  return chapters;
}

// ---------- 对话导出格式化（Markdown & JSON） ----------

export interface ThreadExportMeta {
  threadId: string;
  title: string;
  employeeId?: string;
  projectId?: string;
  goalObjective?: string | null;
  exportedAt?: string;
}

export function sanitizeExportFilename(title: string, fallback = 'conversation'): string {
  const cleaned = (title || '')
    .replace(/[\\/:*?"<>|]/g, '')
    .replace(/\s+/g, '-')
    .replace(/-+/g, '-')
    .replace(/^-|-$/g, '')
    .slice(0, 64);
  return cleaned || fallback;
}

export function formatThreadAsMarkdown(
  meta: ThreadExportMeta,
  messages: readonly ChatTimelineMessage[],
): string {
  const title = (meta.title || '').trim() || `研究会话 ${meta.threadId}`;
  const exportedAt = meta.exportedAt || new Date().toISOString();
  const lines: string[] = [
    `# ${title}`,
    '',
    `- **Thread ID**: \`${meta.threadId}\``,
    ...(meta.employeeId ? [`- **研究员**: \`${meta.employeeId}\``] : []),
    ...(meta.goalObjective ? [`- **活动目标**: ${meta.goalObjective}`] : []),
    `- **导出时间**: ${exportedAt}`,
    '',
    '---',
    '',
  ];

  for (const msg of messages) {
    if (msg.role === 'system') {
      continue;
    }
    const content = (msg.content || '').trim();
    if (!content) {
      continue;
    }
    const heading = msg.role === 'user' ? '## User' : '## Assistant';
    lines.push(heading, '', content, '', '---', '');
  }

  return `${lines.join('\n').trimEnd()}\n`;
}

export function formatThreadAsJson(
  meta: ThreadExportMeta,
  messages: readonly ChatTimelineMessage[],
): string {
  const exportedAt = meta.exportedAt || new Date().toISOString();
  const payload = {
    thread_id: meta.threadId,
    title: (meta.title || '').trim() || `研究会话 ${meta.threadId}`,
    employee_id: meta.employeeId ?? null,
    project_id: meta.projectId ?? null,
    goal: meta.goalObjective ?? null,
    exported_at: exportedAt,
    messages: messages
      .filter((m) => m.role !== 'system' && Boolean((m.content || '').trim()))
      .map((m) => ({
        id: m.id,
        role: m.role,
        content: m.content,
        ts: m.ts,
        ...(m.runId ? { run_id: m.runId } : {}),
      })),
  };
  return `${JSON.stringify(payload, null, 2)}\n`;
}

export function downloadTextFile(content: string, filename: string, mimeType: string): void {
  const blob = new Blob([content], { type: mimeType });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename;
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 5000);
}

// ---------- 按 threadId 保存/恢复输入草稿（sessionStorage） ----------

export function getDraftStorageKey(threadId: string): string {
  return `${DRAFT_STORAGE_PREFIX}${threadId}`;
}

export function loadThreadDraft(threadId: string): string {
  if (!threadId) return '';
  try {
    return sessionStorage.getItem(getDraftStorageKey(threadId)) ?? '';
  } catch {
    return '';
  }
}

export function saveThreadDraft(threadId: string, draft: string): void {
  if (!threadId) return;
  try {
    if (!draft) {
      sessionStorage.removeItem(getDraftStorageKey(threadId));
    } else {
      sessionStorage.setItem(getDraftStorageKey(threadId), draft);
    }
  } catch {
    // 忽略隐私模式或配额限制
  }
}

export function clearThreadDraft(threadId: string): void {
  if (!threadId) return;
  try {
    sessionStorage.removeItem(getDraftStorageKey(threadId));
  } catch {
    // 忽略存储异常
  }
}
