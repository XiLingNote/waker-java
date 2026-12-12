import type {
  KnowledgeCatalogResponse,
  KnowledgeScopeSelection,
  QueuedMessageMode,
  QueuedResearchMessage,
  SubagentBatchStatus,
  SubagentBatchSummary,
} from '../types/waker';

export const DEFAULT_KNOWLEDGE_SCOPE: KnowledgeScopeSelection = {
  mode: 'all',
  datasetIds: [],
  projectIds: [],
};

// ---------- Sidecar 侧边对话纯逻辑 ----------

/**
 * 构造符合后端 WorkspaceFileStore.SAFE_THREAD_ID 规范（^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$，不含 :: 或末尾 :）
 * 的独立子 sessionId：`sidecar:<threadId>:<id>`。
 */
export function buildSidecarSessionId(threadId: string, suffix?: string): string {
  const rawThread = (threadId || 'default').trim();
  const safeThread = rawThread
    .replace(/[^A-Za-z0-9._:-]/g, '-')
    .replace(/:{2,}/g, ':')
    .replace(/^[^A-Za-z0-9]+/, '')
    .replace(/:+$/, '')
    .slice(0, 72) || 'thread';

  const rawSuffix =
    suffix && suffix.trim()
      ? suffix.trim()
      : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
  const safeSuffix = rawSuffix
    .replace(/[^A-Za-z0-9._-]/g, '')
    .slice(0, 24) || 's1';

  return `sidecar:${safeThread}:${safeSuffix}`;
}

export function buildSidecarPromptWithQuote(question: string, quoteText?: string | null): string {
  const cleanQuestion = (question || '').trim();
  const cleanQuote = (quoteText || '').trim();
  if (!cleanQuote) {
    return cleanQuestion;
  }
  const boundedQuote = cleanQuote.length > 4000 ? `${cleanQuote.slice(0, 4000)}…` : cleanQuote;
  return `<selected_excerpt>\n${boundedQuote}\n</selected_excerpt>\n\n请基于以上引用片段回答我的侧边追问：\n${cleanQuestion}`;
}

export function mergeSidecarConclusionIntoInput(currentInput: string, conclusion: string): string {
  const cleanConclusion = (conclusion || '').trim();
  if (!cleanConclusion) {
    return currentInput;
  }
  const current = currentInput.trim();
  const snippet = `[侧边追问结论]\n${cleanConclusion}`;
  return current ? `${current}\n\n${snippet}` : snippet;
}

// ---------- 对话级知识库 Scope 纯逻辑 ----------

export function normalizeKnowledgeScope(
  scope?: Partial<KnowledgeScopeSelection> | null,
): KnowledgeScopeSelection {
  if (!scope) {
    return { ...DEFAULT_KNOWLEDGE_SCOPE };
  }
  const mode =
    scope.mode === 'disabled' || scope.mode === 'selected' || scope.mode === 'all'
      ? scope.mode
      : 'all';
  if (mode !== 'selected') {
    return { mode, datasetIds: [], projectIds: [] };
  }
  const dedupe = (list?: readonly string[]) => {
    const out: string[] = [];
    const seen = new Set<string>();
    for (const raw of list ?? []) {
      const clean = (raw || '').trim();
      if (clean && !seen.has(clean)) {
        seen.add(clean);
        out.push(clean);
      }
    }
    return out;
  };
  return {
    mode: 'selected',
    datasetIds: dedupe(scope.datasetIds),
    projectIds: dedupe(scope.projectIds),
  };
}

export function toggleScopeItemId(list: readonly string[], id: string): string[] {
  const clean = id.trim();
  if (!clean) return [...list];
  if (list.includes(clean)) {
    return list.filter((item) => item !== clean);
  }
  return [...list, clean];
}

export function formatKnowledgeScopeLabel(
  scope: KnowledgeScopeSelection,
  catalog?: KnowledgeCatalogResponse | null,
): string {
  if (scope.mode === 'disabled') {
    return '知识库 · 关闭';
  }
  if (scope.mode === 'all') {
    return '知识库 · 全部';
  }
  const totalSelected = scope.projectIds.length + scope.datasetIds.length;
  if (totalSelected === 0) {
    return '知识库 · 未选择来源';
  }
  if (totalSelected === 1 && catalog) {
    if (scope.projectIds.length === 1) {
      const proj = catalog.projects.find((p) => p.id === scope.projectIds[0]);
      if (proj) {
        return `知识库 · ${proj.name.slice(0, 12)}${proj.name.length > 12 ? '…' : ''}`;
      }
    }
    if (scope.datasetIds.length === 1) {
      const ds = catalog.datasets.find((d) => d.id === scope.datasetIds[0]);
      if (ds) {
        return `知识库 · ${ds.name.slice(0, 12)}${ds.name.length > 12 ? '…' : ''}`;
      }
    }
  }
  return `知识库 · 已选 ${totalSelected} 项`;
}

// ---------- 运行中补充消息队列（Queue / Steer） ----------

function sortQueuedMessages(items: readonly QueuedResearchMessage[]): QueuedResearchMessage[] {
  const steers = items.filter((item) => item.mode === 'steer');
  const normals = items.filter((item) => item.mode !== 'steer');
  return [...steers, ...normals];
}

export function enqueueResearchMessage(
  queue: readonly QueuedResearchMessage[],
  item: QueuedResearchMessage,
): QueuedResearchMessage[] {
  return sortQueuedMessages([...queue, item]);
}

export function removeQueuedResearchMessage(
  queue: readonly QueuedResearchMessage[],
  id: string,
): QueuedResearchMessage[] {
  return queue.filter((item) => item.id !== id);
}

export function toggleQueuedResearchMessageMode(
  queue: readonly QueuedResearchMessage[],
  id: string,
): QueuedResearchMessage[] {
  const updated = queue.map((item) =>
    item.id === id
      ? { ...item, mode: (item.mode === 'steer' ? 'queue' : 'steer') as QueuedMessageMode }
      : item,
  );
  return sortQueuedMessages(updated);
}

export function dequeueNextResearchMessage(queue: readonly QueuedResearchMessage[]): {
  next: QueuedResearchMessage | null;
  rest: QueuedResearchMessage[];
} {
  if (queue.length === 0) {
    return { next: null, rest: [] };
  }
  const ordered = sortQueuedMessages(queue);
  return { next: ordered[0] ?? null, rest: ordered.slice(1) };
}

export function buildPromptForQueuedMessage(item: QueuedResearchMessage): string {
  const base = item.promptToSend.trim();
  if (item.mode !== 'steer') {
    return base;
  }
  return `<steer_priority>\n用户在运行期间插入了一条优先纠偏/补充提示，请优先采纳并调整当前研究方向。\n</steer_priority>\n\n${base}`;
}

// ---------- Subagent 批处理进度与状态 ----------

export function computeBatchProgress(
  batch: Pick<
    SubagentBatchSummary,
    'total_items' | 'completed_items' | 'failed_items' | 'cancelled_items' | 'status'
  >,
): { percent: number; finishedCount: number; isActive: boolean } {
  const total = Math.max(0, batch.total_items || 0);
  const completed = Math.max(0, batch.completed_items || 0);
  const failed = Math.max(0, batch.failed_items || 0);
  const cancelled = Math.max(0, batch.cancelled_items || 0);
  const finishedCount = Math.min(total, completed + failed + cancelled);
  const percent = total === 0 ? 0 : Math.min(100, Math.round((completed / total) * 100));
  const isActive = batch.status === 'running' || batch.status === 'pending';
  return { percent, finishedCount, isActive };
}

export function getBatchStatusMeta(status: SubagentBatchStatus): {
  label: string;
  toneClass: string;
} {
  switch (status) {
    case 'running':
      return {
        label: '执行中',
        toneClass: 'border-sky-500/35 bg-sky-500/12 text-sky-700 dark:text-sky-300',
      };
    case 'paused':
      return {
        label: '已暂停',
        toneClass: 'border-amber-500/35 bg-amber-500/12 text-amber-700 dark:text-amber-300',
      };
    case 'completed':
      return {
        label: '已完成',
        toneClass: 'border-emerald-500/35 bg-emerald-500/12 text-emerald-700 dark:text-emerald-300',
      };
    case 'partial_failed':
      return {
        label: '部分失败',
        toneClass: 'border-orange-500/35 bg-orange-500/12 text-orange-700 dark:text-orange-300',
      };
    case 'failed':
      return {
        label: '执行失败',
        toneClass: 'border-rose-500/35 bg-rose-500/12 text-rose-700 dark:text-rose-300',
      };
    case 'cancelled':
      return {
        label: '已取消',
        toneClass: 'border-[var(--border-strong)] bg-[var(--bg-subtle)] text-[var(--text-muted)]',
      };
    default:
      return {
        label: '排队中',
        toneClass: 'border-[var(--border-subtle)] bg-[var(--bg-subtle)] text-[var(--text-secondary)]',
      };
  }
}

export interface SubagentBatchTemplatePreset {
  id: string;
  label: string;
  title: string;
  maxConcurrency: number;
  items: Array<{
    item_key: string;
    role_name: string;
    prompt: string;
    depends_on: string[];
  }>;
}

export const SUBAGENT_BATCH_PRESETS: readonly SubagentBatchTemplatePreset[] = [
  {
    id: 'tri-angle',
    label: '三维度并行调研 + 综合报告',
    title: '多维度并行深度研究',
    maxConcurrency: 3,
    items: [
      {
        item_key: 'market',
        role_name: 'research-analyst',
        prompt: '梳理该主题的行业现状、主流代表方案与关键量化指标，输出结构化要点。',
        depends_on: [],
      },
      {
        item_key: 'architecture',
        role_name: 'research-analyst',
        prompt: '深入拆解该主题的核心技术架构、工程权衡与典型落地瓶颈。',
        depends_on: [],
      },
      {
        item_key: 'risk',
        role_name: 'research-analyst',
        prompt: '识别该主题在安全合规、性能成本与运维治理方面的主要风险及缓释措施。',
        depends_on: [],
      },
      {
        item_key: 'synthesis',
        role_name: 'general-assistant',
        prompt: '结合 market、architecture 与 risk 三个上游子任务结论，整合成一份可执行决策简报。',
        depends_on: ['market', 'architecture', 'risk'],
      },
    ],
  },
];
