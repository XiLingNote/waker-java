import type {
  AgentSessionMode,
  KnowledgeScopeSelection,
  ModelInfo,
  ReasoningEffort,
  ToolApprovalMode,
} from '../types/waker';

export const RESEARCH_PREFS_STORAGE_KEY = 'waker-research-composer-prefs';
export const MODEL_FAVORITES_STORAGE_KEY = 'waker-model-favorites';
export const MODEL_RECENT_STORAGE_KEY = 'waker-model-recent';
export const MAX_RECENT_MODELS = 5;

export interface AgentModeMeta {
  value: AgentSessionMode;
  label: string;
  shortLabel: string;
  description: string;
  guidance: string;
  requiresThinking: boolean;
  defaultEffort: ReasoningEffort;
}

export const AGENT_MODE_OPTIONS: readonly AgentModeMeta[] = [
  {
    value: 'flash',
    label: '闪速',
    shortLabel: '闪速',
    description: '快速且高效地完成任务，直接给出简洁结论',
    guidance: '适合事实检索、轻度改写与快速问答，减少不必要步骤与工具往返。',
    requiresThinking: false,
    defaultEffort: 'minimal',
  },
  {
    value: 'thinking',
    label: '思考',
    shortLabel: '思考',
    description: '先深度分析再作答，在时间与准确性之间取得平衡',
    guidance: '适合分析推理、问题排查与技术方案权衡。',
    requiresThinking: true,
    defaultEffort: 'low',
  },
  {
    value: 'pro',
    label: 'Pro',
    shortLabel: 'Pro',
    description: '先制定分步计划并核验后再交付，结果更精准',
    guidance: '适合结构化调研、多步代码/文档任务与高质量交付，可能需要更多时间。',
    requiresThinking: true,
    defaultEffort: 'medium',
  },
  {
    value: 'ultra',
    label: 'Ultra',
    shortLabel: 'Ultra',
    description: '复杂任务深度分解、充分调用工具与多维度交叉验证',
    guidance: '继承 Pro 规划能力并强化多源核验与反推复核，适合端到端复杂深度研究。',
    requiresThinking: true,
    defaultEffort: 'high',
  },
];

export interface ReasoningEffortMeta {
  value: ReasoningEffort;
  label: string;
  description: string;
}

export const REASONING_EFFORT_OPTIONS: readonly ReasoningEffortMeta[] = [
  { value: 'minimal', label: '最低', description: '检索 + 直接输出' },
  { value: 'low', label: '低', description: '简单逻辑校验 + 浅层推演' },
  { value: 'medium', label: '中', description: '多层逻辑分析 + 基础验证' },
  { value: 'high', label: '高', description: '全维度逻辑推演 + 多路径验证 + 反推校验' },
];

export interface ApprovalModeMeta {
  value: ToolApprovalMode;
  label: string;
  description: string;
  dangerous?: boolean;
}

export const APPROVAL_MODE_OPTIONS: readonly ApprovalModeMeta[] = [
  {
    value: 'ask',
    label: '请求批准',
    description: '高危或变更类工具调用均先挂起审批，由你批准后再执行。',
  },
  {
    value: 'auto',
    label: '自动审批',
    description: '标准策略：常规操作自动执行，命中风险规则或策略时再请求批准。',
  },
  {
    value: 'full',
    label: '完全访问',
    description: '跳过本次运行审批拦截，仍受安全红线与允许工具限制。',
    dangerous: true,
  },
];

export function parseAgentMode(value: unknown): AgentSessionMode | null {
  if (typeof value !== 'string') return null;
  const normalized = value.trim().toLowerCase();
  if (
    normalized === 'flash' ||
    normalized === 'thinking' ||
    normalized === 'pro' ||
    normalized === 'ultra'
  ) {
    return normalized;
  }
  return null;
}

export function parseReasoningEffort(value: unknown): ReasoningEffort | null {
  if (typeof value !== 'string') return null;
  const normalized = value.trim().toLowerCase();
  if (
    normalized === 'minimal' ||
    normalized === 'low' ||
    normalized === 'medium' ||
    normalized === 'high'
  ) {
    return normalized;
  }
  return null;
}

export function parseApprovalMode(value: unknown): ToolApprovalMode | null {
  if (typeof value !== 'string') return null;
  const normalized = value.trim().toLowerCase();
  if (normalized === 'ask' || normalized === 'auto' || normalized === 'full') {
    return normalized;
  }
  return null;
}

export function supportsThinkingModel(
  model: Pick<ModelInfo, 'supports_thinking'> | null | undefined,
): boolean {
  return model ? Boolean(model.supports_thinking) : true;
}

/**
 * Clamp a requested session mode to what the active model supports:
 * models without `supports_thinking` always resolve to `flash`.
 */
export function getResolvedMode(
  mode: AgentSessionMode | undefined,
  model: Pick<ModelInfo, 'supports_thinking'> | null | undefined,
): AgentSessionMode {
  if (model && !model.supports_thinking) {
    return 'flash';
  }
  return mode ?? 'pro';
}

export function isModeAvailableForModel(
  mode: AgentSessionMode,
  model: Pick<ModelInfo, 'supports_thinking'> | null | undefined,
): boolean {
  if (mode === 'flash') {
    return true;
  }
  return supportsThinkingModel(model);
}

export function defaultReasoningEffortForMode(mode: AgentSessionMode): ReasoningEffort {
  switch (mode) {
    case 'flash':
      return 'minimal';
    case 'thinking':
      return 'low';
    case 'pro':
      return 'medium';
    case 'ultra':
      return 'high';
  }
}

export function isThinkingEnabledForMode(
  mode: AgentSessionMode,
  model: Pick<ModelInfo, 'supports_thinking'> | null | undefined,
): boolean {
  return getResolvedMode(mode, model) !== 'flash';
}

export function getAgentModeMeta(mode: AgentSessionMode): AgentModeMeta {
  return AGENT_MODE_OPTIONS.find((item) => item.value === mode) ?? AGENT_MODE_OPTIONS[2];
}

export function getReasoningEffortMeta(effort: ReasoningEffort): ReasoningEffortMeta {
  return REASONING_EFFORT_OPTIONS.find((item) => item.value === effort) ?? REASONING_EFFORT_OPTIONS[2];
}

export function getApprovalModeMeta(mode: ToolApprovalMode): ApprovalModeMeta {
  return APPROVAL_MODE_OPTIONS.find((item) => item.value === mode) ?? APPROVAL_MODE_OPTIONS[1];
}

export function filterModels(
  models: readonly ModelInfo[],
  query: string,
  provider: string,
): ModelInfo[] {
  const kw = query.trim().toLowerCase();
  const prov = provider.trim().toLowerCase();
  return models.filter((model) => {
    if (prov && model.provider.toLowerCase() !== prov) {
      return false;
    }
    if (!kw) {
      return true;
    }
    return (
      model.name.toLowerCase().includes(kw) ||
      (model.display_name || '').toLowerCase().includes(kw) ||
      model.provider.toLowerCase().includes(kw)
    );
  });
}

export interface GroupedModels {
  favorites: ModelInfo[];
  recent: ModelInfo[];
  others: ModelInfo[];
}

export function groupModelsForPicker(
  models: readonly ModelInfo[],
  favoriteNames: readonly string[],
  recentNames: readonly string[],
): GroupedModels {
  const favSet = new Set(favoriteNames);
  const byName = new Map(models.map((m) => [m.name, m]));

  const favorites = models.filter((m) => favSet.has(m.name));
  const recent: ModelInfo[] = [];
  const recentUsedSet = new Set<string>();
  for (const name of recentNames) {
    if (favSet.has(name) || recentUsedSet.has(name)) continue;
    const found = byName.get(name);
    if (found) {
      recent.push(found);
      recentUsedSet.add(name);
    }
  }
  const others = models.filter((m) => !favSet.has(m.name) && !recentUsedSet.has(m.name));
  return { favorites, recent, others };
}

export function recordRecentModel(
  existing: readonly string[],
  modelName: string,
  maxItems = MAX_RECENT_MODELS,
): string[] {
  const trimmed = modelName.trim();
  if (!trimmed) return [...existing];
  return [trimmed, ...existing.filter((item) => item !== trimmed)].slice(0, maxItems);
}

export function toggleFavoriteModel(
  existing: readonly string[],
  modelName: string,
): string[] {
  const trimmed = modelName.trim();
  if (!trimmed) return [...existing];
  if (existing.includes(trimmed)) {
    return existing.filter((item) => item !== trimmed);
  }
  return [trimmed, ...existing];
}

export interface LocalResearchPrefs {
  mode?: AgentSessionMode;
  reasoningEffort?: ReasoningEffort;
  modelName?: string;
  approvalMode?: ToolApprovalMode;
}

export function loadLocalResearchPrefs(): LocalResearchPrefs {
  try {
    const raw = localStorage.getItem(RESEARCH_PREFS_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    return {
      mode: parseAgentMode(parsed.mode) ?? undefined,
      reasoningEffort: parseReasoningEffort(parsed.reasoningEffort) ?? undefined,
      modelName: typeof parsed.modelName === 'string' ? parsed.modelName.trim() : undefined,
      approvalMode: parseApprovalMode(parsed.approvalMode) ?? undefined,
    };
  } catch {
    return {};
  }
}

export function saveLocalResearchPrefs(patch: LocalResearchPrefs): void {
  try {
    const current = loadLocalResearchPrefs();
    const next: LocalResearchPrefs = { ...current, ...patch };
    localStorage.setItem(RESEARCH_PREFS_STORAGE_KEY, JSON.stringify(next));
  } catch {
    // Ignore storage unavailability
  }
}

export function loadStoredModelList(key: string): string[] {
  try {
    const raw = localStorage.getItem(key);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as unknown;
    if (!Array.isArray(parsed)) return [];
    return parsed.filter((item): item is string => typeof item === 'string' && item.trim().length > 0);
  } catch {
    return [];
  }
}

export function saveStoredModelList(key: string, items: readonly string[]): void {
  try {
    localStorage.setItem(key, JSON.stringify(items));
  } catch {
    // Ignore storage unavailability
  }
}

export function buildAguiForwardedProps(params: {
  projectId?: string;
  mode: AgentSessionMode;
  modelName?: string;
  reasoningEffort?: ReasoningEffort;
  approvalMode: ToolApprovalMode;
  thinkingEnabled: boolean;
  knowledgeScope?: KnowledgeScopeSelection;
}): Record<string, unknown> {
  const forwardedProps: Record<string, unknown> = {
    mode: params.mode,
    approvalMode: params.approvalMode,
    thinkingEnabled: params.thinkingEnabled,
  };
  if (params.projectId && params.projectId.trim()) {
    forwardedProps.projectId = params.projectId.trim();
  }
  if (params.modelName && params.modelName.trim()) {
    forwardedProps.modelName = params.modelName.trim();
  }
  if (params.reasoningEffort) {
    forwardedProps.reasoningEffort = params.reasoningEffort;
  }
  if (params.knowledgeScope) {
    const mode = params.knowledgeScope.mode;
    forwardedProps.knowledgeScope = {
      mode,
      datasetIds: mode === 'selected' ? [...params.knowledgeScope.datasetIds] : [],
      projectIds: mode === 'selected' ? [...params.knowledgeScope.projectIds] : [],
    };
  }
  return forwardedProps;
}
