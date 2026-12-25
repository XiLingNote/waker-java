import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertTriangle,
  Archive,
  ArchiveRestore,
  ArrowRight,
  AtSign,
  BarChart3,
  BookOpen,
  Brain,
  Check,
  ChevronDown,
  ChevronRight,
  Clock,
  Coins,
  Compass,
  Copy,
  Cpu,
  Database,
  Download,
  ExternalLink,
  Eye,
  FileCode2,
  FileJson,
  FileText,
  FolderKanban,
  Gauge,
  GraduationCap,
  Languages,
  Layers,
  ListOrdered,
  ListTree,
  Loader2,
  MessageSquare,
  MessageSquarePlus,
  MessageSquareText,
  Mic,
  MicOff,
  Microscope,
  Paperclip,
  PenLine,
  Pencil,
  Play,
  RefreshCw,
  RotateCcw,
  Send,
  Shapes,
  Share2,
  Slash,
  Sparkles,
  Square,
  Target,
  ThumbsDown,
  ThumbsUp,
  Trash2,
  Undo2,
  UploadCloud,
  Wand2,
  Wrench,
  X,
  Zap,
} from 'lucide-react';
import { streamAguiRun } from '../api/agui';
import { wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { ResearchComposerControls } from '../components/ResearchComposerControls';
import { SidecarChatDrawer } from '../components/SidecarChatDrawer';
import { StatusBadge, formatBytes, formatTime } from '../components/StatusBadge';
import { SubagentBatchDrawer } from '../components/SubagentBatchDrawer';
import { ThreadShareModal } from '../components/ThreadShareModal';
import { useToast } from '../components/ToastProvider';
import { formatAguiExecutionError } from '../utils/llmErrorFormatting';
import { isThreadNotFoundError } from '../utils/threadSync';
import {
  DEFAULT_KNOWLEDGE_SCOPE,
  buildPromptForQueuedMessage,
  dequeueNextResearchMessage,
  enqueueResearchMessage,
  formatKnowledgeScopeLabel,
  mergeSidecarConclusionIntoInput,
  normalizeKnowledgeScope,
  removeQueuedResearchMessage,
  toggleQueuedResearchMessageMode,
  toggleScopeItemId,
} from '../utils/researchAdvancedHelpers';
import {
  MAX_GOAL_OBJECTIVE_CHARS,
  SUGGESTION_TEMPLATES,
  buildConversationOutline,
  buildPromptWithMentions,
  canPolishComposerInput,
  clearThreadDraft,
  detectActiveMentionTrigger,
  downloadTextFile,
  findSuggestionTemplatePlaceholder,
  formatThreadAsJson,
  formatThreadAsMarkdown,
  getComposerSubmitAction,
  getGoalObjectiveCounter,
  getLeadingSlashCommandQuery,
  getMatchingSlashCommands,
  isGoalObjectiveTooLong,
  loadThreadDraft,
  sanitizeExportFilename,
  saveThreadDraft,
  type ActiveMentionTrigger,
  type ComposerMentionItem,
  type SlashCommandSuggestion,
  type SuggestionTemplateItem,
} from '../utils/researchComposerHelpers';
import {
  MODEL_FAVORITES_STORAGE_KEY,
  MODEL_RECENT_STORAGE_KEY,
  buildAguiForwardedProps,
  defaultReasoningEffortForMode,
  getAgentModeMeta,
  getApprovalModeMeta,
  getReasoningEffortMeta,
  getResolvedMode,
  isThinkingEnabledForMode,
  loadLocalResearchPrefs,
  loadStoredModelList,
  parseAgentMode,
  parseReasoningEffort,
  recordRecentModel,
  saveLocalResearchPrefs,
  saveStoredModelList,
  toggleFavoriteModel,
} from '../utils/researchPreferences';
import {
  TOKEN_USAGE_PRESETS,
  calculateContextUsage,
  estimateLocalMessagesTokens,
  extractMessageCitations,
  formatDurationSeconds,
  formatTokenCount,
  loadTokenUsagePreset,
  saveTokenUsagePreset,
  type CitationSourceItem,
} from '../utils/tokenUsage';
import type {
  AgentSessionMode,
  ChatTimelineMessage,
  ChatToolCall,
  InputPolishResult,
  KnowledgeScopeSelection,
  LocalThreadItem,
  ProjectRecord,
  QueuedMessageMode,
  QueuedResearchMessage,
  ReasoningEffort,
  RunFeedbackRecord,
  SidecarQuoteContext,
  ThreadGoalState,
  ThreadRunUsageItem,
  TokenUsagePreset,
  ToolApprovalMode,
} from '../types/waker';

export interface ResearchChatViewProps {
  activeThreadId: string;
  activeThread?: LocalThreadItem;
  allThreads?: readonly LocalThreadItem[];
  projects: ProjectRecord[];
  projectsLoaded?: boolean;
  sessionReady?: boolean;
  initialPrompt?: string;
  onConsumeInitialPrompt?: () => void;
  onUpdateThread: (
    threadId: string,
    updater: (prev: LocalThreadItem | undefined) => LocalThreadItem,
  ) => void;
  onInvalidateThread?: (
    invalidThreadId: string,
    replacementThread?: LocalThreadItem,
  ) => string;
  onSelectProjectForThread: (threadId: string, projectId: string) => void;
  onRestoreArchivedThread?: (threadId: string) => void;
  modeOverrideRequest?: { mode: AgentSessionMode; nonce: number } | null;
  onModeSynced?: (mode: AgentSessionMode) => void;
  onOpenArtifactPanel: () => void;
  onOpenUsageDashboard?: () => void;
  onArtifactsUpdated: () => void;
  artifactCount: number;
}

const POLISH_LANGUAGES = [
  { value: 'zh-CN', label: '中文' },
  { value: 'en-US', label: 'English' },
  { value: 'auto', label: '自动保持' },
];

interface BrowserSpeechRecognitionEvent {
  resultIndex: number;
  results: ArrayLike<{
    isFinal: boolean;
    0?: { transcript?: string };
  }>;
}

interface BrowserSpeechRecognition {
  lang: string;
  continuous: boolean;
  interimResults: boolean;
  onresult: ((ev: BrowserSpeechRecognitionEvent) => void) | null;
  onerror: ((ev: { error?: string }) => void) | null;
  onend: (() => void) | null;
  start: () => void;
  stop: () => void;
}

type BrowserSpeechRecognitionCtor = new () => BrowserSpeechRecognition;

function getSpeechRecognitionCtor(): BrowserSpeechRecognitionCtor | null {
  if (typeof window === 'undefined') return null;
  const win = window as unknown as {
    SpeechRecognition?: BrowserSpeechRecognitionCtor;
    webkitSpeechRecognition?: BrowserSpeechRecognitionCtor;
  };
  return win.SpeechRecognition ?? win.webkitSpeechRecognition ?? null;
}

function formatStructuredPayload(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) return '';
  try {
    const parsed = JSON.parse(trimmed) as unknown;
    return JSON.stringify(parsed, null, 2);
  } catch {
    return trimmed;
  }
}

function TemplateIcon({
  id,
  className,
}: {
  id: SuggestionTemplateItem['id'];
  className?: string;
}) {
  switch (id) {
    case 'writing':
      return <PenLine className={className} />;
    case 'research':
      return <Microscope className={className} />;
    case 'collect':
      return <Shapes className={className} />;
    case 'learn':
      return <GraduationCap className={className} />;
    case 'webpage':
      return <Compass className={className} />;
    case 'skill':
      return <Wand2 className={className} />;
  }
}

export function ResearchChatView({
  activeThreadId,
  activeThread,
  allThreads = [],
  projects,
  projectsLoaded = false,
  sessionReady = true,
  initialPrompt,
  onConsumeInitialPrompt,
  onUpdateThread,
  onInvalidateThread,
  onSelectProjectForThread,
  onRestoreArchivedThread,
  modeOverrideRequest,
  onModeSynced,
  onOpenArtifactPanel,
  onOpenUsageDashboard,
  onArtifactsUpdated,
  artifactCount,
}: ResearchChatViewProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const initialLocalPrefs = useMemo(() => loadLocalResearchPrefs(), []);
  const [selectedEmpId, setSelectedEmpId] = useState('general-assistant');
  const [selectedModelName, setSelectedModelName] = useState<string>(
    () => initialLocalPrefs.modelName ?? '',
  );
  const [sessionMode, setSessionMode] = useState<AgentSessionMode>(
    () => initialLocalPrefs.mode ?? 'pro',
  );
  const [reasoningEffort, setReasoningEffort] = useState<ReasoningEffort>(
    () =>
      initialLocalPrefs.reasoningEffort ??
      defaultReasoningEffortForMode(initialLocalPrefs.mode ?? 'pro'),
  );
  const [approvalMode, setApprovalMode] = useState<ToolApprovalMode>(
    () => initialLocalPrefs.approvalMode ?? 'auto',
  );
  const [favoriteModels, setFavoriteModels] = useState<string[]>(() =>
    loadStoredModelList(MODEL_FAVORITES_STORAGE_KEY),
  );
  const [recentModels, setRecentModels] = useState<string[]>(() =>
    loadStoredModelList(MODEL_RECENT_STORAGE_KEY),
  );
  const [revokingGrants, setRevokingGrants] = useState(false);

  // 输入与草稿状态（按 threadId 从 sessionStorage 恢复）
  const [input, setInput] = useState(() => loadThreadDraft(activeThreadId));
  const [cursorPos, setCursorPos] = useState(0);
  const [selectedMentions, setSelectedMentions] = useState<ComposerMentionItem[]>([]);
  const [attachingDocId, setAttachingDocId] = useState<string | null>(null);
  const [mentionIndex, setMentionIndex] = useState(0);
  const [slashIndex, setSlashIndex] = useState(0);
  const [goalExpanded, setGoalExpanded] = useState(false);
  const [commandBusy, setCommandBusy] = useState(false);
  const [speechListening, setSpeechListening] = useState(false);

  // 顶栏增强：导出菜单、Token 预设菜单与对话章节大纲抽屉/弹层
  const [exportMenuOpen, setExportMenuOpen] = useState(false);
  const [tokenMenuOpen, setTokenMenuOpen] = useState(false);
  const [tokenUsagePreset, setTokenUsagePreset] = useState<TokenUsagePreset>(loadTokenUsagePreset);
  const [outlineOpen, setOutlineOpen] = useState(false);
  const [highlightedMsgId, setHighlightedMsgId] = useState<string | null>(null);

  // Wave B5 高阶能力状态：Sidecar 侧边追问、知识库 Scope、Subagent 批处理面板、运行中补充消息队列
  const [sidecarOpen, setSidecarOpen] = useState(false);
  const [sidecarQuote, setSidecarQuote] = useState<SidecarQuoteContext | null>(null);
  const [selectionBubble, setSelectionBubble] = useState<{
    text: string;
    messageId: string;
    top: number;
    left: number;
  } | null>(null);
  const [batchDrawerOpen, setBatchDrawerOpen] = useState(false);
  const [kbScopeMenuOpen, setKbScopeMenuOpen] = useState(false);
  const [kbScopeByThread, setKbScopeByThread] = useState<Record<string, KnowledgeScopeSelection>>({});
  const [queuedByThread, setQueuedByThread] = useState<Record<string, QueuedResearchMessage[]>>({});
  const [nextQueueMode, setNextQueueMode] = useState<QueuedMessageMode>('queue');
  const [queueAutoDispatchPaused, setQueueAutoDispatchPaused] = useState(false);

  // 编辑并重新运行用户消息状态
  const [editingUserMsgId, setEditingUserMsgId] = useState<string | null>(null);
  const [editingUserDraft, setEditingUserDraft] = useState('');

  const [polishLang, setPolishLang] = useState('zh-CN');
  const [polishing, setPolishing] = useState(false);
  const [polishPreview, setPolishPreview] = useState<InputPolishResult | null>(null);
  const [streaming, setStreaming] = useState(false);
  const [dragActive, setDragActive] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [shareModalOpen, setShareModalOpen] = useState(false);
  const [copiedMsgId, setCopiedMsgId] = useState<string | null>(null);
  const [liveAssistant, setLiveAssistant] = useState<{
    text: string;
    reasoning: string;
    toolCalls: ChatToolCall[];
    runId: string;
    startedAtMs: number;
  } | null>(null);
  const [liveElapsedMs, setLiveElapsedMs] = useState(0);

  // 后端反馈状态映射：runId -> RunFeedbackRecord | null
  const [feedbackMap, setFeedbackMap] = useState<Record<string, RunFeedbackRecord | null>>({});
  const [editingFeedbackRunId, setEditingFeedbackRunId] = useState<string | null>(null);
  const [feedbackCommentDraft, setFeedbackCommentDraft] = useState('');
  const [feedbackSubmittingRunId, setFeedbackSubmittingRunId] = useState<string | null>(null);

  const abortRef = useRef<AbortController | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);
  const bottomRef = useRef<HTMLDivElement | null>(null);
  const exportMenuRef = useRef<HTMLDivElement | null>(null);
  const tokenMenuRef = useRef<HTMLDivElement | null>(null);
  const kbScopeMenuRef = useRef<HTMLDivElement | null>(null);
  const messagesContainerRef = useRef<HTMLDivElement | null>(null);
  const speechRef = useRef<BrowserSpeechRecognition | null>(null);
  const messageNodeMapRef = useRef<Map<string, HTMLDivElement>>(new Map());
  const fetchedFeedbackRunsRef = useRef<Set<string>>(new Set());
  const prefsHydratedRef = useRef(false);
  const lastModeOverrideNonceRef = useRef<number>(0);
  const drainingQueueRef = useRef(false);

  const { data: employees = [] } = useQuery({
    queryKey: ['employees', 'enabled'],
    queryFn: () => wakerApi.listEmployees({ enabled: true }),
  });

  const { data: modelsData } = useQuery({
    queryKey: ['models'],
    queryFn: () => wakerApi.listModels(),
  });

  const { data: userPreferences } = useQuery({
    queryKey: ['auth-preferences'],
    queryFn: () => wakerApi.getPreferences(),
    retry: false,
  });

  const { data: skillsList = [] } = useQuery({
    queryKey: ['skills', 'list'],
    queryFn: () => wakerApi.listSkills(),
    staleTime: 60_000,
  });

  const { data: knowledgeCatalog } = useQuery({
    queryKey: ['knowledge-catalog'],
    queryFn: () => wakerApi.getKnowledgeCatalog(),
    staleTime: 30_000,
    retry: false,
  });

  const { data: threadBatches = [] } = useQuery({
    queryKey: ['subagent-batches', activeThreadId],
    queryFn: () => wakerApi.listSubagentBatches(activeThreadId),
    enabled: sessionReady && Boolean(activeThreadId),
    staleTime: 10_000,
    retry: false,
  });

  const activeBatchesCount = useMemo(
    () => threadBatches.filter((b) => b.status === 'running' || b.status === 'pending').length,
    [threadBatches],
  );

  const activeKnowledgeScope: KnowledgeScopeSelection = useMemo(
    () => normalizeKnowledgeScope(kbScopeByThread[activeThreadId] ?? DEFAULT_KNOWLEDGE_SCOPE),
    [activeThreadId, kbScopeByThread],
  );

  const updateActiveKnowledgeScope = useCallback(
    (updater: (prev: KnowledgeScopeSelection) => KnowledgeScopeSelection) => {
      setKbScopeByThread((prev) => {
        const current = normalizeKnowledgeScope(prev[activeThreadId] ?? DEFAULT_KNOWLEDGE_SCOPE);
        return {
          ...prev,
          [activeThreadId]: normalizeKnowledgeScope(updater(current)),
        };
      });
    },
    [activeThreadId],
  );

  const activeQueuedMessages: QueuedResearchMessage[] = useMemo(
    () => queuedByThread[activeThreadId] ?? [],
    [activeThreadId, queuedByThread],
  );

  const effectiveEmpId =
    activeThread?.employeeId || selectedEmpId || employees[0]?.employee_id || 'general-assistant';
  const rawProjectId = activeThread?.projectId || '';
  const effectiveProjectId = useMemo(() => {
    if (!rawProjectId) return '';
    if (projectsLoaded && !projects.some((p) => p.id === rawProjectId)) {
      return '';
    }
    return rawProjectId;
  }, [projects, projectsLoaded, rawProjectId]);

  const { data: projectDocs = [] } = useQuery({
    queryKey: ['project-documents', effectiveProjectId],
    queryFn: () => wakerApi.listProjectDocuments(effectiveProjectId),
    enabled: sessionReady && Boolean(effectiveProjectId),
    staleTime: 30_000,
    retry: false,
  });

  // 加载当前线程的活动目标（Goal）
  const {
    data: threadGoalData,
    refetch: refetchThreadGoal,
  } = useQuery({
    queryKey: ['thread-goal', activeThreadId],
    queryFn: () => wakerApi.getThreadGoal(activeThreadId),
    enabled: sessionReady && Boolean(activeThreadId),
    retry: false,
  });

  const activeGoal: ThreadGoalState | null = useMemo(() => {
    if (threadGoalData?.active && threadGoalData.objective) {
      return (
        threadGoalData.goal ?? {
          active: true,
          objective: threadGoalData.objective,
          set_at: threadGoalData.set_at,
          updated_at: threadGoalData.updated_at,
        }
      );
    }
    if (threadGoalData && !threadGoalData.active) {
      return null;
    }
    return activeThread?.goal?.active ? activeThread.goal : null;
  }, [activeThread?.goal, threadGoalData]);

  useEffect(() => {
    if (prefsHydratedRef.current || !userPreferences) return;
    prefsHydratedRef.current = true;
    const remoteMode = parseAgentMode(userPreferences.mode);
    const remoteEffort = parseReasoningEffort(userPreferences.reasoning_effort);
    const remoteModel =
      typeof userPreferences.model_name === 'string' ? userPreferences.model_name.trim() : '';
    if (remoteMode) {
      setSessionMode(remoteMode);
      onModeSynced?.(remoteMode);
      saveLocalResearchPrefs({ mode: remoteMode });
    }
    if (remoteEffort) {
      setReasoningEffort(remoteEffort);
      saveLocalResearchPrefs({ reasoningEffort: remoteEffort });
    } else if (remoteMode) {
      const preset = defaultReasoningEffortForMode(remoteMode);
      setReasoningEffort(preset);
      saveLocalResearchPrefs({ reasoningEffort: preset });
    }
    if (remoteModel) {
      setSelectedModelName(remoteModel);
      saveLocalResearchPrefs({ modelName: remoteModel });
    }
  }, [onModeSynced, userPreferences]);

  const modelsList = useMemo(() => modelsData?.models ?? [], [modelsData?.models]);
  const effectiveModelName =
    selectedModelName || modelsData?.default_model || modelsList[0]?.name || '';
  const activeModel = useMemo(
    () => modelsList.find((m) => m.name === effectiveModelName) ?? null,
    [modelsList, effectiveModelName],
  );
  const effectiveMode = useMemo(
    () => getResolvedMode(sessionMode, activeModel),
    [sessionMode, activeModel],
  );
  const effectiveThinkingEnabled = useMemo(
    () => isThinkingEnabledForMode(effectiveMode, activeModel),
    [effectiveMode, activeModel],
  );

  // 响应命令面板触发的模式切换
  useEffect(() => {
    if (!modeOverrideRequest || modeOverrideRequest.nonce === lastModeOverrideNonceRef.current) {
      return;
    }
    lastModeOverrideNonceRef.current = modeOverrideRequest.nonce;
    const clamped = getResolvedMode(modeOverrideRequest.mode, activeModel);
    const nextEffort = defaultReasoningEffortForMode(clamped);
    setSessionMode(clamped);
    setReasoningEffort(nextEffort);
    onModeSynced?.(clamped);
  }, [activeModel, modeOverrideRequest, onModeSynced]);

  const { data: resolvedModel, isFetching: resolvingModel } = useQuery({
    queryKey: ['models', 'resolve', effectiveModelName || 'default', effectiveThinkingEnabled],
    queryFn: () =>
      wakerApi.resolveModel({
        model_name: effectiveModelName || undefined,
        thinking_enabled: effectiveThinkingEnabled,
      }),
    staleTime: 30_000,
  });

  // 加载当前线程累计 Token 用量与上下文窗口估算
  const { data: threadUsage, refetch: refetchThreadUsage } = useQuery({
    queryKey: ['thread-usage', activeThreadId, effectiveModelName || 'default'],
    queryFn: () => wakerApi.getThreadUsage(activeThreadId, effectiveModelName || undefined),
    enabled: sessionReady && Boolean(activeThreadId),
    retry: false,
    staleTime: 10_000,
  });

  const handleSelectTokenPreset = useCallback((nextPreset: TokenUsagePreset) => {
    setTokenUsagePreset(nextPreset);
    saveTokenUsagePreset(nextPreset);
  }, []);

  const syncPreferencesQuietly = useCallback(
    (
      patch: Partial<{
        mode: AgentSessionMode;
        reasoning_effort: ReasoningEffort;
        model_name: string;
      }>,
    ) => {
      void wakerApi.patchPreferences(patch).then((ok) => {
        if (ok) {
          void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
        }
      });
    },
    [queryClient],
  );

  const handleModeChange = useCallback(
    (nextMode: AgentSessionMode) => {
      const clampedMode = getResolvedMode(nextMode, activeModel);
      const nextEffort = defaultReasoningEffortForMode(clampedMode);
      setSessionMode(clampedMode);
      setReasoningEffort(nextEffort);
      onModeSynced?.(clampedMode);
      saveLocalResearchPrefs({ mode: clampedMode, reasoningEffort: nextEffort });
      syncPreferencesQuietly({ mode: clampedMode, reasoning_effort: nextEffort });
    },
    [activeModel, onModeSynced, syncPreferencesQuietly],
  );

  const handleReasoningEffortChange = useCallback(
    (nextEffort: ReasoningEffort) => {
      setReasoningEffort(nextEffort);
      saveLocalResearchPrefs({ reasoningEffort: nextEffort });
      syncPreferencesQuietly({ reasoning_effort: nextEffort });
    },
    [syncPreferencesQuietly],
  );

  const handleModelSelect = useCallback(
    (modelName: string) => {
      const trimmed = modelName.trim();
      if (!trimmed) return;
      const targetModel = modelsList.find((m) => m.name === trimmed) ?? null;
      const clampedMode = getResolvedMode(sessionMode, targetModel);
      const nextThinking = isThinkingEnabledForMode(clampedMode, targetModel);

      setSelectedModelName(trimmed);
      setRecentModels((prev) => {
        const next = recordRecentModel(prev, trimmed);
        saveStoredModelList(MODEL_RECENT_STORAGE_KEY, next);
        return next;
      });
      saveLocalResearchPrefs({ modelName: trimmed, mode: clampedMode });

      const prefPatch: Partial<{
        model_name: string;
        mode: AgentSessionMode;
        reasoning_effort: ReasoningEffort;
      }> = { model_name: trimmed };

      if (clampedMode !== sessionMode) {
        const nextEffort = defaultReasoningEffortForMode(clampedMode);
        setSessionMode(clampedMode);
        setReasoningEffort(nextEffort);
        onModeSynced?.(clampedMode);
        saveLocalResearchPrefs({ mode: clampedMode, reasoningEffort: nextEffort });
        prefPatch.mode = clampedMode;
        prefPatch.reasoning_effort = nextEffort;
        notify('该模型不支持深度思考，已自动切换为「闪速」模式', 'info');
      }

      syncPreferencesQuietly(prefPatch);

      void wakerApi
        .resolveModel({ model_name: trimmed, thinking_enabled: nextThinking })
        .then((resolved) => {
          queryClient.setQueryData(['models', 'resolve', trimmed, nextThinking], resolved);
          notify(`已切换模型：${resolved.display_name || resolved.model_name}`);
        })
        .catch((err) => {
          notify(err instanceof Error ? err.message : '模型解析失败', 'error');
        });
    },
    [modelsList, notify, onModeSynced, queryClient, sessionMode, syncPreferencesQuietly],
  );

  const handleToggleFavoriteModel = useCallback((modelName: string) => {
    setFavoriteModels((prev) => {
      const next = toggleFavoriteModel(prev, modelName);
      saveStoredModelList(MODEL_FAVORITES_STORAGE_KEY, next);
      return next;
    });
  }, []);

  const handleApprovalModeChange = useCallback(
    (nextApproval: ToolApprovalMode) => {
      setApprovalMode(nextApproval);
      saveLocalResearchPrefs({ approvalMode: nextApproval });
      if (nextApproval === 'full') {
        notify('已切换为「完全访问」：跳过逐次审批，仍受安全红线与允许工具限制', 'info');
      }
    },
    [notify],
  );

  const handleRevokeSessionGrants = useCallback(() => {
    if (!activeThreadId || revokingGrants) return;
    setRevokingGrants(true);
    void wakerApi
      .revokeSessionApprovalGrants(activeThreadId)
      .then((res) => {
        void queryClient.invalidateQueries({ queryKey: ['approvals'] });
        void queryClient.invalidateQueries({ queryKey: ['session-approvals', activeThreadId] });
        if (res.revoked_count > 0) {
          notify(`已撤销本会话 ${res.revoked_count} 项已生效的工具授权`);
        } else {
          notify('当前会话暂无已生效的工具授权', 'info');
        }
      })
      .catch((err) => {
        notify(err instanceof Error ? err.message : '撤销会话授权失败', 'error');
      })
      .finally(() => {
        setRevokingGrants(false);
      });
  }, [activeThreadId, notify, queryClient, revokingGrants]);

  const { data: uploadLimits } = useQuery({
    queryKey: ['thread-upload-limits', activeThreadId],
    queryFn: () => wakerApi.getUploadLimits(activeThreadId),
    enabled: sessionReady && Boolean(activeThreadId),
    staleTime: 60_000,
    retry: false,
  });

  const { data: threadUploads = [], refetch: refetchUploads } = useQuery({
    queryKey: ['thread-uploads', activeThreadId],
    queryFn: () => wakerApi.listThreadUploads(activeThreadId),
    enabled: sessionReady && Boolean(activeThreadId),
    retry: false,
  });

  const totalUploadedSize = useMemo(
    () => threadUploads.reduce((acc, f) => acc + (f.size || 0), 0),
    [threadUploads],
  );

  // 点击外部关闭导出菜单 / Token 菜单 / 知识库 Scope 菜单
  useEffect(() => {
    if (!exportMenuOpen && !tokenMenuOpen && !kbScopeMenuOpen) return;
    const onMouseDown = (e: MouseEvent) => {
      if (exportMenuOpen && exportMenuRef.current && !exportMenuRef.current.contains(e.target as Node)) {
        setExportMenuOpen(false);
      }
      if (tokenMenuOpen && tokenMenuRef.current && !tokenMenuRef.current.contains(e.target as Node)) {
        setTokenMenuOpen(false);
      }
      if (kbScopeMenuOpen && kbScopeMenuRef.current && !kbScopeMenuRef.current.contains(e.target as Node)) {
        setKbScopeMenuOpen(false);
      }
    };
    document.addEventListener('mousedown', onMouseDown);
    return () => document.removeEventListener('mousedown', onMouseDown);
  }, [exportMenuOpen, kbScopeMenuOpen, tokenMenuOpen]);

  // 流式运行期间每秒更新一次实时用时
  useEffect(() => {
    if (!liveAssistant) {
      setLiveElapsedMs(0);
      return;
    }
    setLiveElapsedMs(Math.max(0, Date.now() - liveAssistant.startedAtMs));
    const timer = window.setInterval(() => {
      setLiveElapsedMs(Math.max(0, Date.now() - liveAssistant.startedAtMs));
    }, 200);
    return () => window.clearInterval(timer);
  }, [liveAssistant]);

  // 切换线程时恢复该线程 sessionStorage 草稿，并清理临时弹层和语音听写
  useEffect(() => {
    if (speechRef.current) {
      try {
        speechRef.current.stop();
      } catch {
        // 忽略停止异常
      }
      speechRef.current = null;
      setSpeechListening(false);
    }
    setShareModalOpen(false);
    setExportMenuOpen(false);
    setTokenMenuOpen(false);
    setKbScopeMenuOpen(false);
    setOutlineOpen(false);
    setSelectionBubble(null);
    setSidecarQuote(null);
    setQueueAutoDispatchPaused(false);
    setEditingUserMsgId(null);
    setEditingUserDraft('');
    setPolishPreview(null);
    setEditingFeedbackRunId(null);
    setFeedbackCommentDraft('');
    setSelectedMentions([]);
    setGoalExpanded(false);
    setHighlightedMsgId(null);
    const restoredDraft = loadThreadDraft(activeThreadId);
    setInput(restoredDraft);
    setCursorPos(restoredDraft.length);
  }, [activeThreadId]);

  // 按 threadId 300ms 防抖保存输入草稿到 sessionStorage
  useEffect(() => {
    if (!activeThreadId) return;
    const timer = window.setTimeout(() => {
      saveThreadDraft(activeThreadId, input);
    }, 300);
    return () => window.clearTimeout(timer);
  }, [activeThreadId, input]);

  // 组件卸载时确保关闭语音识别
  useEffect(() => {
    return () => {
      if (speechRef.current) {
        try {
          speechRef.current.stop();
        } catch {
          // 忽略
        }
        speechRef.current = null;
      }
    };
  }, []);

  // 当从外部注入初始 prompt（例如主动简报唤醒）时填充到输入框
  useEffect(() => {
    if (initialPrompt) {
      setInput(initialPrompt);
      setCursorPos(initialPrompt.length);
      onConsumeInitialPrompt?.();
    }
  }, [initialPrompt, onConsumeInitialPrompt]);

  const messages = useMemo(() => activeThread?.messages ?? [], [activeThread?.messages]);

  // 当切换到远程会话（特别是钉钉/飞书/微信机器人同步的会话）时，
  // 从后端 AgentStateStore 同步完整历史消息；若本地为空或少于后端消息数，则回填完整时间线。
  useEffect(() => {
    if (!sessionReady || !activeThreadId || !activeThread || streaming) return;
    const isChannelThread =
      Boolean(activeThread.channelType) || activeThread.source === 'channel';

    let cancelled = false;
    void wakerApi
      .getThreadMessages(activeThreadId)
      .then((res) => {
        if (cancelled) return;
        const remoteMsgs = res.messages ?? [];
        if (remoteMsgs.length === 0) return;
        const localMsgs = activeThread.messages ?? [];
        if (!isChannelThread && localMsgs.length >= remoteMsgs.length) {
          return;
        }
        if (
          isChannelThread &&
          localMsgs.length === remoteMsgs.length &&
          localMsgs[localMsgs.length - 1]?.content ===
            remoteMsgs[remoteMsgs.length - 1]?.content
        ) {
          return;
        }
        const mapped: ChatTimelineMessage[] = remoteMsgs.map((m) => ({
          id: m.id,
          role: m.role,
          content: m.content,
          ts: activeThread.updatedAt || new Date().toISOString(),
        }));
        onUpdateThread(activeThreadId, (existing) => {
          if (!existing) {
            return {
              ...activeThread,
              messages: mapped,
            };
          }
          if (!isChannelThread && existing.messages.length >= remoteMsgs.length) {
            return existing;
          }
          return {
            ...existing,
            messages: mapped,
          };
        });
      })
      .catch((err) => {
        if (!cancelled && isThreadNotFoundError(err)) {
          onInvalidateThread?.(activeThreadId);
        }
      });

    return () => {
      cancelled = true;
    };
  }, [
    sessionReady,
    activeThreadId,
    activeThread?.channelType,
    activeThread?.source,
    streaming,
    onUpdateThread,
    onInvalidateThread,
  ]);

  const outlineChapters = useMemo(() => buildConversationOutline(messages), [messages]);

  const lastAssistantMsgIndex = useMemo(() => {
    for (let i = messages.length - 1; i >= 0; i -= 1) {
      if (messages[i]?.role === 'assistant') {
        return i;
      }
    }
    return -1;
  }, [messages]);

  const threadRunUsageById = useMemo(() => {
    const map = new Map<string, ThreadRunUsageItem>();
    for (const r of threadUsage?.runs ?? []) {
      map.set(r.run_id, r);
    }
    return map;
  }, [threadUsage?.runs]);

  const localContextTokens = useMemo(() => estimateLocalMessagesTokens(messages), [messages]);
  const effectiveContextWindow =
    activeModel?.context_window || threadUsage?.context_window || 128_000;
  const effectiveContextTokens =
    threadUsage && threadUsage.context_tokens > 0
      ? threadUsage.context_tokens
      : localContextTokens;
  const contextMeter = useMemo(
    () => calculateContextUsage(effectiveContextTokens, effectiveContextWindow),
    [effectiveContextTokens, effectiveContextWindow],
  );
  const threadTotalTokens =
    threadUsage && threadUsage.totals.total_tokens > 0
      ? threadUsage.totals.total_tokens
      : localContextTokens;

  // 检测斜杠命令提示与 @ 引用触发
  const slashQuery = useMemo(() => getLeadingSlashCommandQuery(input), [input]);
  const matchingSlashCommands = useMemo(
    () => (slashQuery !== null ? getMatchingSlashCommands(slashQuery) : []),
    [slashQuery],
  );
  const slashMenuOpen = slashQuery !== null && matchingSlashCommands.length > 0;

  const activeMentionTrigger: ActiveMentionTrigger | null = useMemo(() => {
    if (slashQuery !== null) return null;
    return detectActiveMentionTrigger(input, cursorPos);
  }, [cursorPos, input, slashQuery]);

  const mentionCandidates = useMemo<ComposerMentionItem[]>(() => {
    if (!activeMentionTrigger) return [];
    const q = activeMentionTrigger.query.trim().toLowerCase();
    const selectedKeys = new Set(selectedMentions.map((m) => `${m.kind}:${m.id}`));
    const items: ComposerMentionItem[] = [];

    // 1. 可用技能
    for (const skill of skillsList) {
      if (!skill.enabled) continue;
      if (selectedKeys.has(`skill:${skill.name}`)) continue;
      if (
        !q ||
        skill.name.toLowerCase().includes(q) ||
        (skill.description && skill.description.toLowerCase().includes(q))
      ) {
        items.push({
          kind: 'skill',
          id: skill.name,
          label: skill.name,
          subtitle: skill.description,
        });
      }
    }

    // 2. 当前项目文档
    if (effectiveProjectId) {
      for (const doc of projectDocs) {
        if (selectedKeys.has(`document:${doc.id}`)) continue;
        if (
          !q ||
          doc.name.toLowerCase().includes(q) ||
          (doc.summary && doc.summary.toLowerCase().includes(q))
        ) {
          items.push({
            kind: 'document',
            id: doc.id,
            label: doc.name,
            subtitle: doc.summary || `${formatBytes(doc.size_bytes)} · 自动挂载至当前会话`,
            projectId: effectiveProjectId,
            docId: doc.id,
          });
        }
      }
    }

    // 3. 历史会话
    for (const thread of allThreads) {
      if (thread.threadId === activeThreadId) continue;
      if (selectedKeys.has(`thread:${thread.threadId}`)) continue;
      if (
        !q ||
        thread.title.toLowerCase().includes(q) ||
        (thread.lastMessagePreview && thread.lastMessagePreview.toLowerCase().includes(q))
      ) {
        items.push({
          kind: 'thread',
          id: thread.threadId,
          label: thread.title,
          subtitle:
            thread.lastMessagePreview ||
            `${thread.messages.length} 条消息${thread.archived ? ' · 已归档' : ''}`,
        });
      }
    }

    return items.slice(0, 18);
  }, [
    activeMentionTrigger,
    activeThreadId,
    allThreads,
    effectiveProjectId,
    projectDocs,
    selectedMentions,
    skillsList,
  ]);

  const mentionMenuOpen = activeMentionTrigger !== null;

  useEffect(() => {
    setSlashIndex(0);
  }, [slashQuery]);

  useEffect(() => {
    setMentionIndex(0);
  }, [activeMentionTrigger?.query]);

  const goalCounter = useMemo(() => getGoalObjectiveCounter(input), [input]);
  const templatePlaceholder = useMemo(() => findSuggestionTemplatePlaceholder(input), [input]);
  const polishAllowed = useMemo(() => canPolishComposerInput(input), [input]);

  // 自动回显后端已保存的 run 级反馈状态
  useEffect(() => {
    if (!activeThreadId || messages.length === 0) return;
    const runIds = Array.from(
      new Set(
        messages
          .filter((m) => m.role === 'assistant' && Boolean(m.runId))
          .map((m) => m.runId as string),
      ),
    );
    const pendingRunIds = runIds.filter(
      (rid) => !fetchedFeedbackRunsRef.current.has(`${activeThreadId}:${rid}`),
    );
    if (pendingRunIds.length === 0) return;

    let cancelled = false;
    void Promise.all(
      pendingRunIds.map(async (rid) => {
        fetchedFeedbackRunsRef.current.add(`${activeThreadId}:${rid}`);
        try {
          const res = await wakerApi.getRunFeedback(activeThreadId, rid);
          const latest = res.items?.[0] ?? null;
          if (!cancelled) {
            setFeedbackMap((prev) => ({ ...prev, [rid]: latest }));
          }
        } catch {
          // 忽略未产生后端记录或离线时的回显错误
        }
      }),
    );

    return () => {
      cancelled = true;
    };
  }, [activeThreadId, messages]);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages.length, liveAssistant?.text, liveAssistant?.reasoning]);

  const appendMessage = useCallback(
    (msg: ChatTimelineMessage, titleHint?: string, targetThreadId?: string) => {
      const targetId = targetThreadId || activeThreadId;
      const now = new Date().toISOString();
      const preview = (msg.content || '').replace(/\s+/g, ' ').trim().slice(0, 160);
      onUpdateThread(targetId, (existing) => {
        if (!existing) {
          return {
            threadId: targetId,
            title: titleHint ? titleHint.slice(0, 32) : '新研究对话',
            employeeId: effectiveEmpId,
            projectId: effectiveProjectId || undefined,
            lastMessagePreview: preview || undefined,
            updatedAt: now,
            messages: [msg],
          };
        }
        const isDefaultTitle =
          existing.title === '新研究对话' || existing.title === '新协作会话';
        return {
          ...existing,
          employeeId: effectiveEmpId,
          title: isDefaultTitle && titleHint ? titleHint.slice(0, 32) : existing.title,
          lastMessagePreview: preview || existing.lastMessagePreview,
          updatedAt: now,
          messages: [...existing.messages, msg],
        };
      });
    },
    [activeThreadId, effectiveEmpId, effectiveProjectId, onUpdateThread],
  );

  const syncThreadGoalLocally = useCallback(
    (goal: ThreadGoalState | null) => {
      onUpdateThread(activeThreadId, (existing) => {
        const now = new Date().toISOString();
        if (!existing) {
          return {
            threadId: activeThreadId,
            title: '新研究对话',
            employeeId: effectiveEmpId,
            projectId: effectiveProjectId || undefined,
            goal,
            updatedAt: now,
            messages: [],
          };
        }
        return { ...existing, goal };
      });
    },
    [activeThreadId, effectiveEmpId, effectiveProjectId, onUpdateThread],
  );

  const handleClearGoal = useCallback(async () => {
    if (!activeThreadId || commandBusy) return;
    setCommandBusy(true);
    try {
      await wakerApi.clearThreadGoal(activeThreadId);
      queryClient.setQueryData(['thread-goal', activeThreadId], {
        thread_id: activeThreadId,
        active: false,
        objective: null,
        goal: null,
      });
      syncThreadGoalLocally(null);
      notify('已清除当前会话的持久化目标');
    } catch (err) {
      notify(err instanceof Error ? err.message : '清除目标失败', 'error');
    } finally {
      setCommandBusy(false);
    }
  }, [activeThreadId, commandBusy, notify, queryClient, syncThreadGoalLocally]);

  const executeGoalCommand = useCallback(
    async (command: { kind: 'status' } | { kind: 'clear' } | { kind: 'set'; objective: string }) => {
      if (!activeThreadId || commandBusy) return;
      if (command.kind === 'set' && isGoalObjectiveTooLong(command.objective)) {
        notify(`目标描述超出 ${MAX_GOAL_OBJECTIVE_CHARS} 字符上限，请精简后再试`, 'error');
        return;
      }

      setCommandBusy(true);
      try {
        if (command.kind === 'status') {
          const res = await wakerApi.getThreadGoal(activeThreadId);
          queryClient.setQueryData(['thread-goal', activeThreadId], res);
          if (res.active && res.objective) {
            syncThreadGoalLocally(res.goal ?? { active: true, objective: res.objective });
            notify(`当前活动目标：${res.objective.slice(0, 60)}`, 'info');
            appendMessage({
              id: `sys-goal-status-${Date.now()}`,
              role: 'system',
              content: `**当前会话目标（已激活）**：\n\n${res.objective}`,
              ts: new Date().toISOString(),
            });
          } else {
            syncThreadGoalLocally(null);
            notify('当前会话尚未设定活动目标，可输入 `/goal <完成条件>` 进行设置', 'info');
            appendMessage({
              id: `sys-goal-empty-${Date.now()}`,
              role: 'system',
              content: '当前会话暂无活动目标。可使用 `/goal <完成条件>` 设定跨轮持久化的研究目标。',
              ts: new Date().toISOString(),
            });
          }
          setInput('');
          clearThreadDraft(activeThreadId);
          return;
        }

        if (command.kind === 'clear') {
          await wakerApi.clearThreadGoal(activeThreadId);
          queryClient.setQueryData(['thread-goal', activeThreadId], {
            thread_id: activeThreadId,
            active: false,
            objective: null,
            goal: null,
          });
          syncThreadGoalLocally(null);
          notify('已清除当前会话目标');
          appendMessage({
            id: `sys-goal-clear-${Date.now()}`,
            role: 'system',
            content: '已清除当前会话目标，后续轮次不再注入 `<thread_goal>` 上下文。',
            ts: new Date().toISOString(),
          });
          setInput('');
          clearThreadDraft(activeThreadId);
          return;
        }

        const saved = await wakerApi.setThreadGoal(activeThreadId, command.objective);
        queryClient.setQueryData(['thread-goal', activeThreadId], saved);
        syncThreadGoalLocally(
          saved.goal ?? {
            active: true,
            objective: saved.objective || command.objective,
            set_at: saved.set_at,
            updated_at: saved.updated_at,
          },
        );
        notify('会话目标已保存，将在后续轮次自动生效');
        appendMessage({
          id: `sys-goal-set-${Date.now()}`,
          role: 'system',
          content: `**已设定会话目标**（跨轮自动注入）：\n\n${saved.objective || command.objective}`,
          ts: new Date().toISOString(),
        });
        setInput('');
        clearThreadDraft(activeThreadId);
      } catch (err) {
        notify(err instanceof Error ? err.message : '执行 /goal 命令失败', 'error');
      } finally {
        setCommandBusy(false);
        void refetchThreadGoal();
      }
    },
    [
      activeThreadId,
      appendMessage,
      commandBusy,
      notify,
      queryClient,
      refetchThreadGoal,
      syncThreadGoalLocally,
    ],
  );

  const executeCompactCommand = useCallback(
    async (focus?: string) => {
      if (!activeThreadId || commandBusy) return;
      setCommandBusy(true);
      try {
        const res = await wakerApi.compactThread(activeThreadId, focus ? { focus } : undefined);
        onUpdateThread(activeThreadId, (existing) => {
          const now = new Date().toISOString();
          if (!existing) {
            return {
              threadId: activeThreadId,
              title: '新研究对话',
              employeeId: effectiveEmpId,
              projectId: effectiveProjectId || undefined,
              compactedAt: res.compacted_at,
              compactCount: res.compact_count,
              updatedAt: now,
              messages: [],
            };
          }
          return {
            ...existing,
            compactedAt: res.compacted_at,
            compactCount: res.compact_count,
          };
        });
        notify(res.message || `上下文压缩完成（保留 ${res.retained_messages} 条消息）`);
        appendMessage({
          id: `sys-compact-${Date.now()}`,
          role: 'system',
          content:
            `**上下文压缩完成**（累计第 ${res.compact_count} 次）\n\n` +
            `- ${res.message}\n` +
            `- 原始消息：${res.original_messages} 条 · 归档清理：${res.removed_messages} 条 · 保留近期：${res.retained_messages} 条` +
            (res.summary ? `\n\n> 摘要片段：${res.summary.slice(0, 260)}${res.summary.length > 260 ? '…' : ''}` : ''),
          ts: new Date().toISOString(),
        });
        setInput('');
        clearThreadDraft(activeThreadId);
        void refetchThreadUsage();
      } catch (err) {
        notify(err instanceof Error ? err.message : '手动上下文压缩失败', 'error');
      } finally {
        setCommandBusy(false);
      }
    },
    [
      activeThreadId,
      appendMessage,
      commandBusy,
      effectiveEmpId,
      effectiveProjectId,
      notify,
      onUpdateThread,
      refetchThreadUsage,
    ],
  );

  const runResearchPrompt = useCallback(
    async (promptText: string, appendUserBubble: boolean, displayBubbleText?: string) => {
      const content = promptText.trim();
      if (!content || streaming) return;

      const runId = `run-${Date.now().toString(36)}`;
      const startedAtMs = Date.now();
      const modelUsed = resolvedModel?.model_name || effectiveModelName || undefined;
      const visibleText = (displayBubbleText ?? content).trim();
      const userMessage: ChatTimelineMessage = {
        id: `usr-${Date.now()}`,
        role: 'user',
        content: visibleText,
        ts: new Date().toISOString(),
      };
      if (appendUserBubble) {
        appendMessage(userMessage, visibleText);
      }

      setStreaming(true);
      const controller = new AbortController();
      abortRef.current = controller;
      setLiveAssistant({ text: '', reasoning: '', toolCalls: [], runId, startedAtMs });

      const forwardedProps = buildAguiForwardedProps({
        projectId: effectiveProjectId || undefined,
        mode: effectiveMode,
        modelName: modelUsed,
        reasoningEffort,
        approvalMode,
        thinkingEnabled: resolvedModel ? resolvedModel.thinking_enabled : effectiveThinkingEnabled,
        knowledgeScope: activeKnowledgeScope,
      });

      let latestSnapshot = {
        text: '',
        reasoning: '',
        toolCalls: [] as ChatToolCall[],
        runId,
        startedAtMs,
      };
      let targetThreadId = activeThreadId;

      try {
        let finalState = await streamAguiRun({
          employeeId: effectiveEmpId,
          threadId: targetThreadId,
          runId,
          messageText: content,
          forwardedProps: Object.keys(forwardedProps).length > 0 ? forwardedProps : undefined,
          signal: controller.signal,
          onEvent: (_ev, state) => {
            latestSnapshot = {
              text: state.text,
              reasoning: state.reasoning,
              toolCalls: state.toolCalls,
              runId: state.runId,
              startedAtMs,
            };
            setLiveAssistant(latestSnapshot);
          },
        });

        if (
          finalState.error &&
          isThreadNotFoundError(finalState.error) &&
          onInvalidateThread
        ) {
          const freshThreadId = `thr-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
          const nowIso = new Date().toISOString();
          const replacementThread: LocalThreadItem = {
            threadId: freshThreadId,
            title: visibleText ? visibleText.slice(0, 32) : '新研究对话',
            employeeId: effectiveEmpId,
            projectId: effectiveProjectId || undefined,
            lastMessagePreview: visibleText.slice(0, 160) || undefined,
            updatedAt: nowIso,
            messages: [userMessage],
          };
          targetThreadId = onInvalidateThread(activeThreadId, replacementThread);
          const retryRunId = `run-${Date.now().toString(36)}`;
          finalState = await streamAguiRun({
            employeeId: effectiveEmpId,
            threadId: targetThreadId,
            runId: retryRunId,
            messageText: content,
            forwardedProps: Object.keys(forwardedProps).length > 0 ? forwardedProps : undefined,
            signal: controller.signal,
            onEvent: (_ev, state) => {
              latestSnapshot = {
                text: state.text,
                reasoning: state.reasoning,
                toolCalls: state.toolCalls,
                runId: state.runId,
                startedAtMs,
              };
              setLiveAssistant(latestSnapshot);
            },
          });
        }

        const elapsedMs = Math.max(0, Date.now() - startedAtMs);
        if (finalState.error) {
          appendMessage(
            {
              id: `err-${Date.now()}`,
              role: 'system',
              content: formatAguiExecutionError(finalState.error),
              runId: finalState.runId,
              durationMs: elapsedMs,
              ts: new Date().toISOString(),
            },
            undefined,
            targetThreadId,
          );
        } else {
          appendMessage(
            {
              id: `ast-${Date.now()}`,
              role: 'assistant',
              content: finalState.text || '（研究任务执行完成，无文本返回）',
              reasoning: finalState.reasoning || undefined,
              toolCalls: finalState.toolCalls.length > 0 ? finalState.toolCalls : undefined,
              runId: finalState.runId,
              durationMs: elapsedMs,
              modelName: modelUsed,
              ts: new Date().toISOString(),
            },
            undefined,
            targetThreadId,
          );
        }
      } catch (err) {
        const elapsedMs = Math.max(0, Date.now() - startedAtMs);
        if ((err as Error).name === 'AbortError') {
          if (
            latestSnapshot.text ||
            latestSnapshot.reasoning ||
            latestSnapshot.toolCalls.length > 0
          ) {
            appendMessage(
              {
                id: `ast-abort-${Date.now()}`,
                role: 'assistant',
                content: latestSnapshot.text || '（已在生成过程中手动中断）',
                reasoning: latestSnapshot.reasoning || undefined,
                toolCalls: latestSnapshot.toolCalls.length > 0 ? latestSnapshot.toolCalls : undefined,
                runId: latestSnapshot.runId,
                durationMs: elapsedMs,
                modelName: modelUsed,
                ts: new Date().toISOString(),
              },
              undefined,
              targetThreadId,
            );
          }
          appendMessage(
            {
              id: `abort-${Date.now()}`,
              role: 'system',
              content: '已手动中断本次流式生成，可点击下方按钮一键重试。',
              ts: new Date().toISOString(),
            },
            undefined,
            targetThreadId,
          );
        } else {
          notify(err instanceof Error ? err.message : '研究对话请求失败', 'error');
          appendMessage(
            {
              id: `err-${Date.now()}`,
              role: 'system',
              content: `请求失败：${err instanceof Error ? err.message : String(err)}`,
              ts: new Date().toISOString(),
            },
            undefined,
            targetThreadId,
          );
        }
      } finally {
        setLiveAssistant(null);
        abortRef.current = null;
        setStreaming(false);
        onArtifactsUpdated();
        void refetchThreadUsage();
        void queryClient.invalidateQueries({ queryKey: ['thread-changes', targetThreadId] });
        void queryClient.invalidateQueries({ queryKey: ['console-usage'] });
        void queryClient.invalidateQueries({ queryKey: ['console-runs'] });
      }
    },
    [
      activeKnowledgeScope,
      activeThreadId,
      appendMessage,
      approvalMode,
      effectiveEmpId,
      onInvalidateThread,
      effectiveMode,
      effectiveModelName,
      effectiveProjectId,
      effectiveThinkingEnabled,
      notify,
      onArtifactsUpdated,
      queryClient,
      reasoningEffort,
      refetchThreadUsage,
      resolvedModel,
      streaming,
    ],
  );

  // 当前回合结束后，若排队列表非空且未暂停自动派发，自动按序发送下一条消息（Steer 优先）
  useEffect(() => {
    if (streaming || queueAutoDispatchPaused || drainingQueueRef.current) {
      return;
    }
    if (activeQueuedMessages.length === 0) {
      return;
    }
    const { next, rest } = dequeueNextResearchMessage(activeQueuedMessages);
    if (!next) {
      return;
    }
    drainingQueueRef.current = true;
    setQueuedByThread((prev) => ({
      ...prev,
      [activeThreadId]: rest,
    }));
    const promptWithPriority = buildPromptForQueuedMessage(next);
    const bubbleText =
      next.mode === 'steer' ? `[优先插队提示] ${next.displayText}` : next.displayText;
    void Promise.resolve(runResearchPrompt(promptWithPriority, true, bubbleText)).finally(() => {
      drainingQueueRef.current = false;
    });
  }, [activeQueuedMessages, activeThreadId, queueAutoDispatchPaused, runResearchPrompt, streaming]);

  const handleOpenSidecarWithQuote = useCallback(
    (quoteText: string, sourceMessageId?: string) => {
      const cleaned = quoteText.trim();
      if (cleaned) {
        setSidecarQuote({
          id: `q-${Date.now()}-${Math.random().toString(36).slice(2, 5)}`,
          text: cleaned.length > 2000 ? `${cleaned.slice(0, 2000)}…` : cleaned,
          sourceMessageId,
        });
      }
      setSelectionBubble(null);
      setOutlineOpen(false);
      setBatchDrawerOpen(false);
      setSidecarOpen(true);
    },
    [],
  );

  const handleAssistantTextMouseUp = useCallback(
    (messageId: string, e: React.MouseEvent<HTMLDivElement>) => {
      const selection = window.getSelection();
      if (!selection || selection.isCollapsed) {
        setSelectionBubble(null);
        return;
      }
      const selectedText = selection.toString().trim();
      if (selectedText.length < 2) {
        setSelectionBubble(null);
        return;
      }
      const container = messagesContainerRef.current;
      if (!container) return;
      const anchorNode = selection.anchorNode;
      if (anchorNode && !e.currentTarget.contains(anchorNode)) {
        return;
      }
      const range = selection.rangeCount > 0 ? selection.getRangeAt(0) : null;
      const rect = range ? range.getBoundingClientRect() : null;
      const containerRect = container.getBoundingClientRect();
      if (!rect || (rect.width === 0 && rect.height === 0)) {
        setSelectionBubble(null);
        return;
      }
      const top = Math.max(8, rect.top - containerRect.top + container.scrollTop - 38);
      const left = Math.max(
        12,
        Math.min(
          containerRect.width - 176,
          rect.left - containerRect.left + rect.width / 2 - 78,
        ),
      );
      setSelectionBubble({ text: selectedText, messageId, top, left });
    },
    [],
  );

  const handleInsertConclusionIntoComposer = useCallback(
    (conclusion: string) => {
      setInput((prev) => {
        const merged = mergeSidecarConclusionIntoInput(prev, conclusion);
        setCursorPos(merged.length);
        return merged;
      });
      notify('已将结论插入主对话输入框');
      window.setTimeout(() => textareaRef.current?.focus(), 40);
    },
    [notify],
  );

  const selectPlaceholderRange = useCallback((range: { start: number; end: number }) => {
    window.setTimeout(() => {
      const el = textareaRef.current;
      if (!el) return;
      el.focus();
      el.setSelectionRange(range.start, range.end);
      setCursorPos(range.end);
    }, 0);
  }, []);

  const handleSelectSuggestionTemplate = (template: SuggestionTemplateItem) => {
    setInput(template.prompt);
    const placeholder = findSuggestionTemplatePlaceholder(template.prompt);
    if (placeholder) {
      selectPlaceholderRange(placeholder);
      notify(`已填入「${template.label}」模板，请替换 ${placeholder.token}`, 'info');
    } else {
      window.setTimeout(() => textareaRef.current?.focus(), 0);
    }
  };

  const handleSelectSlashSuggestion = (suggestion: SlashCommandSuggestion) => {
    if (suggestion.submitImmediately) {
      const action = getComposerSubmitAction({
        text: suggestion.insertText,
        mentionCount: 0,
        streaming,
      });
      if (action.kind === 'goal') {
        void executeGoalCommand(action.command);
        return;
      }
      if (action.kind === 'compact') {
        void executeCompactCommand(action.focus);
        return;
      }
    }
    setInput(suggestion.insertText);
    setCursorPos(suggestion.insertText.length);
    window.setTimeout(() => {
      const el = textareaRef.current;
      if (!el) return;
      el.focus();
      el.setSelectionRange(suggestion.insertText.length, suggestion.insertText.length);
    }, 0);
  };

  const handleSelectMention = async (item: ComposerMentionItem) => {
    // 清理输入框中的 @query
    if (activeMentionTrigger) {
      const nextText =
        input.slice(0, activeMentionTrigger.start) + input.slice(activeMentionTrigger.end);
      setInput(nextText);
      setCursorPos(activeMentionTrigger.start);
      window.setTimeout(() => {
        const el = textareaRef.current;
        if (el) {
          el.focus();
          el.setSelectionRange(activeMentionTrigger.start, activeMentionTrigger.start);
        }
      }, 0);
    }

    if (item.kind === 'document' && item.projectId && item.docId) {
      setAttachingDocId(item.docId);
      try {
        const attached = await wakerApi.attachProjectDocToThread(
          item.projectId,
          item.docId,
          activeThreadId,
        );
        setSelectedMentions((prev) =>
          prev.some((m) => m.kind === item.kind && m.id === item.id)
            ? prev
            : [...prev, { ...item, attachedPath: attached.virtual_path || attached.filename }],
        );
        notify(`已引用并挂载项目文档「${item.label}」到当前会话`);
        void refetchUploads();
        onArtifactsUpdated();
      } catch (err) {
        // 即使挂载失败，仍可作为文本引用加入芯片并提示原因
        setSelectedMentions((prev) =>
          prev.some((m) => m.kind === item.kind && m.id === item.id) ? prev : [...prev, item],
        );
        notify(
          err instanceof Error
            ? `已添加文档引用（自动挂载未成功：${err.message}）`
            : '已添加文档引用',
          'info',
        );
      } finally {
        setAttachingDocId(null);
      }
      return;
    }

    setSelectedMentions((prev) =>
      prev.some((m) => m.kind === item.kind && m.id === item.id) ? prev : [...prev, item],
    );
  };

  const handleRemoveMention = (kind: ComposerMentionItem['kind'], id: string) => {
    setSelectedMentions((prev) => prev.filter((m) => !(m.kind === kind && m.id === id)));
  };

  const handleInsertAtTrigger = () => {
    const el = textareaRef.current;
    const pos = el ? (el.selectionStart ?? input.length) : input.length;
    const prefix = input.slice(0, pos);
    const suffix = input.slice(pos);
    const needSpace = prefix.length > 0 && !/\s$/.test(prefix);
    const inserted = needSpace ? ' @' : '@';
    const nextValue = `${prefix}${inserted}${suffix}`;
    const nextCursor = pos + inserted.length;
    setInput(nextValue);
    setCursorPos(nextCursor);
    window.setTimeout(() => {
      if (!el) return;
      el.focus();
      el.setSelectionRange(nextCursor, nextCursor);
    }, 0);
  };

  const handleToggleSpeechInput = () => {
    if (speechListening) {
      try {
        speechRef.current?.stop();
      } catch {
        // 忽略
      }
      speechRef.current = null;
      setSpeechListening(false);
      notify('已停止语音输入', 'info');
      return;
    }

    const Ctor = getSpeechRecognitionCtor();
    if (!Ctor) {
      notify(
        '当前浏览器不支持 Web Speech API 语音输入，请使用最新版 Chrome / Edge 浏览器',
        'error',
      );
      return;
    }

    try {
      const recognition = new Ctor();
      recognition.lang = 'zh-CN';
      recognition.continuous = true;
      recognition.interimResults = false;
      recognition.onresult = (ev) => {
        let finalChunk = '';
        for (let i = ev.resultIndex; i < ev.results.length; i += 1) {
          const result = ev.results[i];
          if (result?.isFinal) {
            finalChunk += result[0]?.transcript ?? '';
          }
        }
        const trimmedChunk = finalChunk.trim();
        if (trimmedChunk) {
          setInput((prev) => {
            const sep = prev && !/\s$/.test(prev) ? ' ' : '';
            const next = `${prev}${sep}${trimmedChunk}`;
            setCursorPos(next.length);
            return next;
          });
        }
      };
      recognition.onerror = (ev) => {
        setSpeechListening(false);
        speechRef.current = null;
        if (ev.error && ev.error !== 'aborted' && ev.error !== 'no-speech') {
          notify(`语音识别异常：${ev.error}`, 'error');
        }
      };
      recognition.onend = () => {
        setSpeechListening(false);
        speechRef.current = null;
      };
      speechRef.current = recognition;
      recognition.start();
      setSpeechListening(true);
      notify('已开启语音听写（中文），再次点击麦克风结束', 'info');
    } catch (err) {
      setSpeechListening(false);
      speechRef.current = null;
      notify(err instanceof Error ? `无法启动语音输入：${err.message}` : '无法启动语音输入', 'error');
    }
  };

  const handleSend = () => {
    const action = getComposerSubmitAction({
      text: input,
      mentionCount: selectedMentions.length,
      streaming,
      allowQueueWhileStreaming: true,
    });

    if (action.kind === 'goal') {
      void executeGoalCommand(action.command);
      return;
    }
    if (action.kind === 'compact') {
      void executeCompactCommand(action.focus);
      return;
    }
    if (action.kind === 'stop') {
      return;
    }
    if (action.kind === 'empty') {
      return;
    }

    // 检查是否存在未替换的模板占位符 [主题] / [来源]
    const placeholder = findSuggestionTemplatePlaceholder(input);
    if (placeholder) {
      selectPlaceholderRange(placeholder);
      notify(`请先将模板占位符 ${placeholder.token} 替换为具体内容后再发送`, 'info');
      return;
    }

    const rawText = input.trim();
    const mentionsSnapshot = [...selectedMentions];
    const promptToSend = buildPromptWithMentions(rawText, mentionsSnapshot);
    const mentionTagLine =
      mentionsSnapshot.length > 0
        ? mentionsSnapshot.map((m) => `@${m.label}`).join(' ')
        : '';
    const displayText = mentionTagLine
      ? rawText
        ? `${mentionTagLine}\n\n${rawText}`
        : mentionTagLine
      : rawText;

    setInput('');
    setCursorPos(0);
    setSelectedMentions([]);
    setPolishPreview(null);
    clearThreadDraft(activeThreadId);

    if (action.kind === 'queue') {
      const queuedItem: QueuedResearchMessage = {
        id: `qmsg-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
        promptToSend,
        displayText,
        mode: nextQueueMode,
        createdAt: new Date().toISOString(),
      };
      setQueuedByThread((prev) => ({
        ...prev,
        [activeThreadId]: enqueueResearchMessage(prev[activeThreadId] ?? [], queuedItem),
      }));
      setQueueAutoDispatchPaused(false);
      notify(
        nextQueueMode === 'steer'
          ? '已加入「优先插队提示」队列，当前回合结束后将优先发送'
          : '已加入待发送队列，当前回合结束后将按序自动发送',
        'info',
      );
      return;
    }

    setQueueAutoDispatchPaused(false);
    void runResearchPrompt(promptToSend, true, displayText);
  };

  const handleAbort = () => {
    if (activeQueuedMessages.length > 0) {
      setQueueAutoDispatchPaused(true);
    }
    abortRef.current?.abort();
  };

  const handleExportConversation = (format: 'markdown' | 'json') => {
    setExportMenuOpen(false);
    const exportable = messages.filter((m) => m.role !== 'system' && m.content.trim());
    if (exportable.length === 0) {
      notify('当前会话暂无可导出的对话内容', 'info');
      return;
    }
    const meta = {
      threadId: activeThreadId,
      title: activeThread?.title || `研究会话-${activeThreadId.slice(0, 8)}`,
      employeeId: effectiveEmpId,
      projectId: effectiveProjectId || undefined,
      goalObjective: activeGoal?.objective ?? null,
    };
    const baseName = sanitizeExportFilename(meta.title, activeThreadId);
    if (format === 'markdown') {
      const md = formatThreadAsMarkdown(meta, messages);
      downloadTextFile(md, `${baseName}.md`, 'text/markdown;charset=utf-8');
      notify(`已导出 Markdown 文件：${baseName}.md`);
    } else {
      const json = formatThreadAsJson(meta, messages);
      downloadTextFile(json, `${baseName}.json`, 'application/json;charset=utf-8');
      notify(`已导出 JSON 文件：${baseName}.json`);
    }
  };

  const handleJumpToChapter = (messageId: string) => {
    const targetNode = messageNodeMapRef.current.get(messageId);
    if (!targetNode) return;
    targetNode.scrollIntoView({ behavior: 'smooth', block: 'center' });
    setHighlightedMsgId(messageId);
    window.setTimeout(() => {
      setHighlightedMsgId((curr) => (curr === messageId ? null : curr));
    }, 2200);
  };

  // 查找某条消息对应的最近一条用户提问，用于一键重试
  const findPromptForRetry = (msgIndex: number): string | null => {
    for (let i = msgIndex; i >= 0; i -= 1) {
      if (messages[i]?.role === 'user' && messages[i].content.trim()) {
        return messages[i].content;
      }
    }
    return null;
  };

  const handleRetryMessage = (msgIndex: number) => {
    const promptText = findPromptForRetry(msgIndex);
    if (!promptText) {
      notify('未找到可重试的用户提问', 'info');
      return;
    }
    void runResearchPrompt(promptText, false);
  };

  // 重新生成最新一条助手回复（替换该回复并重新以对应用户提问发起运行）
  const handleRegenerateLatestAssistant = (assistantIdx: number) => {
    if (streaming) return;
    const promptText = findPromptForRetry(assistantIdx);
    if (!promptText) {
      notify('未找到对应的用户提问，无法重新生成', 'info');
      return;
    }
    onUpdateThread(activeThreadId, (existing) => {
      if (!existing) {
        return {
          threadId: activeThreadId,
          title: '新研究对话',
          employeeId: effectiveEmpId,
          projectId: effectiveProjectId || undefined,
          updatedAt: new Date().toISOString(),
          messages: [],
        };
      }
      return {
        ...existing,
        updatedAt: new Date().toISOString(),
        messages: existing.messages.slice(0, assistantIdx),
      };
    });
    void runResearchPrompt(promptText, false);
  };

  const handleStartEditUserMessage = (msg: ChatTimelineMessage) => {
    if (streaming) return;
    setEditingUserMsgId(msg.id);
    setEditingUserDraft(msg.content);
  };

  const handleCancelEditUserMessage = () => {
    setEditingUserMsgId(null);
    setEditingUserDraft('');
  };

  const handleCommitEditAndRerun = (msgIndex: number, msgId: string) => {
    if (streaming) return;
    const nextPrompt = editingUserDraft.trim();
    if (!nextPrompt) {
      notify('修改后的提问内容不能为空', 'error');
      return;
    }
    const now = new Date().toISOString();
    onUpdateThread(activeThreadId, (existing) => {
      if (!existing) {
        return {
          threadId: activeThreadId,
          title: nextPrompt.slice(0, 32),
          employeeId: effectiveEmpId,
          projectId: effectiveProjectId || undefined,
          lastMessagePreview: nextPrompt.slice(0, 160),
          updatedAt: now,
          messages: [{ id: msgId, role: 'user', content: nextPrompt, ts: now }],
        };
      }
      const retained = existing.messages.slice(0, msgIndex + 1).map((item, idx) =>
        idx === msgIndex ? { ...item, content: nextPrompt, ts: now } : item,
      );
      return {
        ...existing,
        lastMessagePreview: nextPrompt.slice(0, 160),
        updatedAt: now,
        messages: retained,
      };
    });
    setEditingUserMsgId(null);
    setEditingUserDraft('');
    notify('已更新提问并重新运行（注意：之前已产生的文件或外部工具操作不会被撤销）', 'info');
    void runResearchPrompt(nextPrompt, false);
  };

  const handleUploadFiles = async (fileList: File[] | FileList | null) => {
    if (!fileList || fileList.length === 0 || !activeThreadId || uploading) return;
    const files = Array.from(fileList);

    if (uploadLimits) {
      if (files.length > uploadLimits.max_files) {
        notify(`单次最多上传 ${uploadLimits.max_files} 个文件`, 'error');
        return;
      }
      const oversized = files.find((f) => f.size > uploadLimits.max_file_size);
      if (oversized) {
        notify(
          `文件 ${oversized.name} 超过单文件上限 (${formatBytes(uploadLimits.max_file_size)})`,
          'error',
        );
        return;
      }
      const batchSize = files.reduce((sum, f) => sum + f.size, 0);
      if (batchSize > uploadLimits.max_total_size) {
        notify(
          `本次上传总大小 ${formatBytes(batchSize)} 超过上限 (${formatBytes(uploadLimits.max_total_size)})`,
          'error',
        );
        return;
      }
    }

    setUploading(true);
    try {
      const res = await wakerApi.uploadThreadFiles(activeThreadId, files);
      const count = res.files?.length ?? files.length;
      const skipped = res.skipped_files?.length ?? 0;
      notify(
        skipped > 0
          ? `已上传 ${count} 个文件，跳过 ${skipped} 个空文件`
          : `已上传 ${count} 个文件到当前研究工作区`,
      );
      void refetchUploads();
      onArtifactsUpdated();
    } catch (err) {
      notify(err instanceof Error ? err.message : '文件上传失败', 'error');
    } finally {
      setUploading(false);
    }
  };

  const handleDrop = (e: React.DragEvent) => {
    e.preventDefault();
    e.stopPropagation();
    setDragActive(false);
    if (e.dataTransfer.files && e.dataTransfer.files.length > 0) {
      void handleUploadFiles(e.dataTransfer.files);
    }
  };

  const handlePaste = (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
    const pastedFiles = Array.from(e.clipboardData.files || []);
    if (pastedFiles.length > 0) {
      e.preventDefault();
      void handleUploadFiles(pastedFiles);
    }
  };

  const handlePolish = async () => {
    const draft = input.trim();
    if (!draft || polishing || !polishAllowed) return;
    setPolishing(true);
    try {
      const res = await wakerApi.polishInput({
        text: draft,
        language: polishLang === 'auto' ? undefined : polishLang,
        model_name: resolvedModel?.model_name || selectedModelName || undefined,
      });
      setPolishPreview(res);
      if (!res.changed) {
        notify('提示词表达已较清晰，可在预览中查看对比');
      }
    } catch (err) {
      notify(err instanceof Error ? err.message : '提示词润色失败', 'error');
    } finally {
      setPolishing(false);
    }
  };

  const handleAdoptPolish = () => {
    if (!polishPreview) return;
    setInput(polishPreview.polished);
    setCursorPos(polishPreview.polished.length);
    setPolishPreview(null);
    notify('已采纳润色后的研究提示词');
  };

  const handleCopyMarkdown = async (msgId: string, content: string) => {
    try {
      await navigator.clipboard.writeText(content);
      setCopiedMsgId(msgId);
      notify('已复制 Markdown 内容');
      window.setTimeout(() => {
        setCopiedMsgId((curr) => (curr === msgId ? null : curr));
      }, 1800);
    } catch {
      notify('复制失败，请检查浏览器剪贴板权限', 'error');
    }
  };

  const syncLocalFeedback = (msgId: string, rating?: number, comment?: string) => {
    onUpdateThread(activeThreadId, (existing) => {
      if (!existing) {
        return {
          threadId: activeThreadId,
          title: '新研究对话',
          employeeId: effectiveEmpId,
          projectId: effectiveProjectId || undefined,
          updatedAt: new Date().toISOString(),
          messages: [],
        };
      }
      return {
        ...existing,
        messages: existing.messages.map((m) =>
          m.id === msgId
            ? { ...m, feedbackRating: rating, feedbackComment: comment }
            : m,
        ),
      };
    });
  };

  const handleRateFeedback = async (
    msg: ChatTimelineMessage,
    rating: 1 | -1,
    commentOverride?: string,
  ) => {
    if (!msg.runId || feedbackSubmittingRunId === msg.runId) return;
    const rid = msg.runId;
    const existingRecord = feedbackMap[rid];
    const comment =
      commentOverride !== undefined
        ? commentOverride
        : (existingRecord?.comment ?? msg.feedbackComment ?? undefined);

    setFeedbackSubmittingRunId(rid);
    try {
      const saved = await wakerApi.upsertRunFeedback(activeThreadId, rid, rating, comment);
      setFeedbackMap((prev) => ({ ...prev, [rid]: saved }));
      syncLocalFeedback(msg.id, saved.rating, saved.comment ?? undefined);
      notify(rating > 0 ? '已记录正向反馈' : '已记录负面反馈');
    } catch (err) {
      notify(err instanceof Error ? err.message : '提交反馈失败', 'error');
    } finally {
      setFeedbackSubmittingRunId(null);
    }
  };

  const handleSaveFeedbackComment = async (msg: ChatTimelineMessage) => {
    if (!msg.runId) return;
    const rid = msg.runId;
    const currentRating = feedbackMap[rid]?.rating ?? msg.feedbackRating ?? 1;
    await handleRateFeedback(msg, currentRating >= 0 ? 1 : -1, feedbackCommentDraft.trim());
    setEditingFeedbackRunId(null);
    setFeedbackCommentDraft('');
  };

  const handleDeleteFeedback = async (msg: ChatTimelineMessage) => {
    if (!msg.runId || feedbackSubmittingRunId === msg.runId) return;
    const rid = msg.runId;
    setFeedbackSubmittingRunId(rid);
    try {
      await wakerApi.deleteRunFeedback(activeThreadId, rid);
      setFeedbackMap((prev) => ({ ...prev, [rid]: null }));
      syncLocalFeedback(msg.id, undefined, undefined);
      if (editingFeedbackRunId === rid) {
        setEditingFeedbackRunId(null);
        setFeedbackCommentDraft('');
      }
      notify('已撤销本次反馈');
    } catch (err) {
      notify(err instanceof Error ? err.message : '撤销反馈失败', 'error');
    } finally {
      setFeedbackSubmittingRunId(null);
    }
  };

  const handleTextareaKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (slashMenuOpen) {
      if (e.key === 'ArrowDown') {
        e.preventDefault();
        setSlashIndex((prev) => (prev + 1) % matchingSlashCommands.length);
        return;
      }
      if (e.key === 'ArrowUp') {
        e.preventDefault();
        setSlashIndex(
          (prev) => (prev - 1 + matchingSlashCommands.length) % matchingSlashCommands.length,
        );
        return;
      }
      if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey)) {
        const chosen = matchingSlashCommands[slashIndex];
        if (chosen) {
          e.preventDefault();
          handleSelectSlashSuggestion(chosen);
          return;
        }
      }
    }

    if (mentionMenuOpen && mentionCandidates.length > 0) {
      if (e.key === 'ArrowDown') {
        e.preventDefault();
        setMentionIndex((prev) => (prev + 1) % mentionCandidates.length);
        return;
      }
      if (e.key === 'ArrowUp') {
        e.preventDefault();
        setMentionIndex(
          (prev) => (prev - 1 + mentionCandidates.length) % mentionCandidates.length,
        );
        return;
      }
      if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey)) {
        const chosen = mentionCandidates[mentionIndex];
        if (chosen) {
          e.preventDefault();
          void handleSelectMention(chosen);
          return;
        }
      }
    }

    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      handleSend();
    }
  };

  const canSendNow =
    !commandBusy &&
    (Boolean(input.trim()) || selectedMentions.length > 0) &&
    !goalCounter?.overLimit;

  return (
    <div
      className="relative flex h-full min-h-0 flex-col bg-[var(--bg-canvas)]"
      onDragOver={(e) => {
        e.preventDefault();
        if (!dragActive) setDragActive(true);
      }}
      onDragLeave={(e) => {
        if (e.currentTarget === e.target) {
          setDragActive(false);
        }
      }}
      onDrop={handleDrop}
    >
      {/* 拖拽上传覆盖层 */}
      {dragActive && (
        <div
          className="absolute inset-0 z-30 flex flex-col items-center justify-center border-2 border-dashed border-[var(--brand)] bg-[var(--bg-canvas)]/88 backdrop-blur-xs"
          onDragLeave={() => setDragActive(false)}
          onDrop={handleDrop}
        >
          <UploadCloud className="mb-2 h-10 w-10 text-[var(--brand)]" />
          <div className="text-sm font-semibold text-[var(--brand)]">
            释放以上传文件到当前研究线程
          </div>
          {uploadLimits && (
            <div className="mt-1 text-xs text-[var(--text-muted)]">
              单次最多 {uploadLimits.max_files} 个文件 · 单文件 ≤{' '}
              {formatBytes(uploadLimits.max_file_size)} · 总计 ≤{' '}
              {formatBytes(uploadLimits.max_total_size)}
            </div>
          )}
        </div>
      )}

      {/* 已归档会话顶部恢复提示条 */}
      {activeThread?.archived && (
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-amber-500/30 bg-amber-500/10 px-4 py-2 text-xs text-amber-800 dark:text-amber-200">
          <div className="flex items-center gap-2">
            <Archive className="h-3.5 w-3.5 shrink-0" />
            <span>
              当前正在查看已归档的研究会话，您可以随时将其恢复至「近期会话」继续推进。
            </span>
          </div>
          {onRestoreArchivedThread && (
            <button
              type="button"
              onClick={() => onRestoreArchivedThread(activeThreadId)}
              className="inline-flex items-center gap-1 rounded-lg bg-amber-600 px-2.5 py-1 text-[11px] font-medium text-white shadow-2xs transition hover:bg-amber-700"
            >
              <ArchiveRestore className="h-3 w-3" />
              <span>恢复至近期会话</span>
            </button>
          )}
        </div>
      )}

      {/* 顶部研究控制栏 */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface)] px-4 py-2 text-xs">
        <div className="flex flex-wrap items-center gap-2">
          {/* 研究助手（数字员工） */}
          <div className="flex items-center gap-1.5">
            <span className="text-[var(--text-muted)]">研究员</span>
            <select
              value={effectiveEmpId}
              onChange={(e) => {
                const nextEmp = e.target.value;
                setSelectedEmpId(nextEmp);
                onUpdateThread(activeThreadId, (existing) =>
                  existing
                    ? { ...existing, employeeId: nextEmp, updatedAt: new Date().toISOString() }
                    : {
                        threadId: activeThreadId,
                        title: '新研究对话',
                        employeeId: nextEmp,
                        projectId: effectiveProjectId || undefined,
                        updatedAt: new Date().toISOString(),
                        messages: [],
                      },
                );
              }}
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 text-xs font-medium outline-none focus:border-[var(--brand)]"
            >
              {employees.length === 0 && (
                <option value={effectiveEmpId}>{effectiveEmpId}</option>
              )}
              {employees.map((emp) => (
                <option key={emp.employee_id} value={emp.employee_id}>
                  {emp.name}
                </option>
              ))}
            </select>
          </div>

          {/* 关联项目切换 */}
          <div className="flex items-center gap-1.5">
            <FolderKanban className="h-3.5 w-3.5 text-[var(--text-muted)]" />
            <select
              value={effectiveProjectId}
              onChange={(e) => onSelectProjectForThread(activeThreadId, e.target.value)}
              className="max-w-44 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 text-xs outline-none focus:border-[var(--brand)]"
              title="绑定关联项目以注入项目指令、知识文档与记忆"
            >
              <option value="">未绑定项目</option>
              {projects.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name}
                </option>
              ))}
            </select>
          </div>
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          {/* 上下文窗口占用百分比徽章与进度条 */}
          <div
            role="status"
            aria-label={`上下文窗口占用 ${contextMeter.formattedPercentage}`}
            title={`上下文窗口估算：${formatTokenCount(contextMeter.usedTokens)} / ${formatTokenCount(contextMeter.contextWindow)} tokens (${contextMeter.formattedPercentage})${contextMeter.level === 'danger' ? ' — 建议输入 /compact 压缩上下文' : ''}`}
            className={`inline-flex items-center gap-1.5 rounded-lg border px-2 py-1 text-[11px] ${
              contextMeter.level === 'danger'
                ? 'border-rose-500/40 bg-rose-500/10 text-rose-700 dark:text-rose-300'
                : contextMeter.level === 'warning'
                  ? 'border-amber-500/40 bg-amber-500/10 text-amber-700 dark:text-amber-300'
                  : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)]'
            }`}
          >
            <Gauge className="h-3.5 w-3.5 shrink-0" />
            <span className="hidden md:inline">上下文</span>
            <div className="hidden h-1.5 w-12 overflow-hidden rounded-full bg-[var(--bg-subtle)] sm:block">
              <div
                className={`h-full rounded-full transition-all ${
                  contextMeter.level === 'danger'
                    ? 'bg-rose-500'
                    : contextMeter.level === 'warning'
                      ? 'bg-amber-500'
                      : 'bg-[var(--brand)]'
                }`}
                style={{ width: `${Math.max(contextMeter.usedTokens > 0 ? 4 : 0, contextMeter.percentage)}%` }}
              />
            </div>
            <span className="font-mono-num font-medium">{contextMeter.formattedPercentage}</span>
          </div>

          {/* Token 用量徽章与 4 档显示预设下拉 */}
          <div ref={tokenMenuRef} className="relative">
            <button
              type="button"
              onClick={() => setTokenMenuOpen((v) => !v)}
              aria-haspopup="menu"
              aria-expanded={tokenMenuOpen}
              className={`inline-flex items-center gap-1 rounded-lg border px-2 py-1 text-[11px] transition ${
                tokenMenuOpen
                  ? 'border-[var(--brand)]/40 bg-[var(--brand-soft)] text-[var(--brand)]'
                  : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
              }`}
              title="查看本会话 Token 用量并切换 4 档显示预设（关闭 / 总览 / 每轮 / 调试）"
            >
              <Coins className="h-3.5 w-3.5 text-[var(--brand)]" />
              <span className="font-mono-num font-medium">
                {tokenUsagePreset === 'off'
                  ? 'Token: 关'
                  : `${formatTokenCount(threadTotalTokens, true)} tok`}
              </span>
              <ChevronDown className="h-3 w-3 opacity-60" />
            </button>

            {tokenMenuOpen && (
              <div
                role="menu"
                className="absolute right-0 top-full z-40 mt-1.5 w-72 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] p-2 text-xs shadow-xl"
              >
                <div className="mb-2 flex items-center justify-between px-1.5">
                  <span className="font-semibold text-[var(--text-primary)]">本会话 Token 用量</span>
                  {threadUsage?.totals.estimated && (
                    <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300">
                      含字符估算
                    </span>
                  )}
                </div>

                <div className="mb-2.5 space-y-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-2.5 text-[11px]">
                  <div className="flex justify-between">
                    <span className="text-[var(--text-muted)]">输入 Token</span>
                    <span className="font-mono-num">
                      {formatTokenCount(threadUsage?.totals.input_tokens ?? 0)}
                    </span>
                  </div>
                  <div className="flex justify-between">
                    <span className="text-[var(--text-muted)]">输出 Token</span>
                    <span className="font-mono-num text-emerald-600 dark:text-emerald-400">
                      {formatTokenCount(threadUsage?.totals.output_tokens ?? 0)}
                    </span>
                  </div>
                  <div className="flex justify-between">
                    <span className="text-[var(--text-muted)]">缓存命中输入</span>
                    <span className="font-mono-num">
                      {formatTokenCount(threadUsage?.totals.cached_tokens ?? 0)}
                    </span>
                  </div>
                  <div className="flex justify-between border-t border-[var(--border-subtle)] pt-1 font-semibold">
                    <span>会话累计总计</span>
                    <span className="font-mono-num text-[var(--brand)]">
                      {formatTokenCount(threadTotalTokens)}
                    </span>
                  </div>
                  <div className="flex justify-between text-[10px] text-[var(--text-muted)]">
                    <span>上下文窗口</span>
                    <span className="font-mono-num">
                      {formatTokenCount(contextMeter.usedTokens)} /{' '}
                      {formatTokenCount(contextMeter.contextWindow)} ({contextMeter.formattedPercentage})
                    </span>
                  </div>
                </div>

                <div className="mb-1 px-1.5 text-[10px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                  显示预设（自动保存）
                </div>
                <div className="space-y-0.5">
                  {TOKEN_USAGE_PRESETS.map((preset) => {
                    const active = tokenUsagePreset === preset.value;
                    return (
                      <button
                        key={preset.value}
                        type="button"
                        role="menuitemradio"
                        aria-checked={active}
                        onClick={() => handleSelectTokenPreset(preset.value)}
                        className={`flex w-full items-start justify-between gap-2 rounded-lg px-2 py-1.5 text-left transition ${
                          active
                            ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                            : 'hover:bg-[var(--bg-subtle)]'
                        }`}
                      >
                        <div className="min-w-0">
                          <div className="text-[11px] font-semibold">{preset.label}</div>
                          <div className="text-[10px] text-[var(--text-muted)]">
                            {preset.description}
                          </div>
                        </div>
                        {active && <Check className="mt-0.5 h-3.5 w-3.5 shrink-0" />}
                      </button>
                    );
                  })}
                </div>

                {onOpenUsageDashboard && (
                  <button
                    type="button"
                    onClick={() => {
                      setTokenMenuOpen(false);
                      onOpenUsageDashboard();
                    }}
                    className="mt-2 flex w-full items-center justify-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-[11px] font-medium text-[var(--brand)] transition hover:border-[var(--brand)]"
                  >
                    <BarChart3 className="h-3.5 w-3.5" />
                    <span>打开 Token 用量仪表盘</span>
                  </button>
                )}
              </div>
            )}
          </div>

          {/* Subagent 批处理面板按钮 */}
          <button
            type="button"
            onClick={() => {
              setBatchDrawerOpen((v) => {
                const next = !v;
                if (next) {
                  setOutlineOpen(false);
                  setSidecarOpen(false);
                }
                return next;
              });
            }}
            className={`inline-flex items-center gap-1 rounded-lg border px-2.5 py-1 transition ${
              batchDrawerOpen
                ? 'border-[var(--brand)]/40 bg-[var(--brand-soft)] text-[var(--brand)]'
                : 'border-[var(--border-subtle)] hover:bg-[var(--bg-subtle)]'
            }`}
            title="打开 Subagent 批处理面板，管理虚拟线程并行研究批次"
          >
            <Layers className={`h-3.5 w-3.5 ${activeBatchesCount > 0 ? 'text-[var(--brand)]' : ''}`} />
            <span className="hidden sm:inline">批处理</span>
            {activeBatchesCount > 0 ? (
              <span className="font-mono-num inline-flex items-center gap-1 rounded bg-sky-500/15 px-1 text-[10px] font-semibold text-sky-600 dark:text-sky-300">
                <span className="h-1.5 w-1.5 animate-pulse rounded-full bg-sky-500" />
                {activeBatchesCount}
              </span>
            ) : (
              threadBatches.length > 0 && (
                <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1 text-[10px]">
                  {threadBatches.length}
                </span>
              )
            )}
          </button>

          {/* Sidecar 侧边追问按钮 */}
          <button
            type="button"
            onClick={() => {
              setSidecarOpen((v) => {
                const next = !v;
                if (next) {
                  setOutlineOpen(false);
                  setBatchDrawerOpen(false);
                }
                return next;
              });
            }}
            className={`inline-flex items-center gap-1 rounded-lg border px-2.5 py-1 transition ${
              sidecarOpen
                ? 'border-[var(--brand)]/40 bg-[var(--brand-soft)] text-[var(--brand)]'
                : 'border-[var(--border-subtle)] hover:bg-[var(--bg-subtle)]'
            }`}
            title="打开 Sidecar 侧边追问抽屉（独立子会话，不污染主对话）"
          >
            <MessageSquareText className="h-3.5 w-3.5" />
            <span className="hidden sm:inline">侧边追问</span>
          </button>

          {/* 对话章节大纲（Outline）按钮 */}
          <button
            type="button"
            onClick={() => {
              setOutlineOpen((v) => {
                const next = !v;
                if (next) {
                  setSidecarOpen(false);
                  setBatchDrawerOpen(false);
                }
                return next;
              });
            }}
            className={`inline-flex items-center gap-1 rounded-lg border px-2.5 py-1 transition ${
              outlineOpen
                ? 'border-[var(--brand)]/40 bg-[var(--brand-soft)] text-[var(--brand)]'
                : 'border-[var(--border-subtle)] hover:bg-[var(--bg-subtle)]'
            }`}
            title="打开对话章节大纲，快速定位全部用户提问"
          >
            <ListTree className="h-3.5 w-3.5" />
            <span className="hidden sm:inline">大纲</span>
            {outlineChapters.length > 0 && (
              <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1 text-[10px]">
                {outlineChapters.length}
              </span>
            )}
          </button>

          {/* 一键导出对话下拉菜单（Markdown / JSON） */}
          <div ref={exportMenuRef} className="relative">
            <button
              type="button"
              onClick={() => setExportMenuOpen((v) => !v)}
              aria-haspopup="menu"
              aria-expanded={exportMenuOpen}
              className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
              title="导出当前研究对话为 Markdown 或 JSON 文件"
            >
              <Download className="h-3.5 w-3.5" />
              <span className="hidden sm:inline">导出对话</span>
              <ChevronDown className="h-3 w-3 opacity-60" />
            </button>

            {exportMenuOpen && (
              <div
                role="menu"
                className="absolute right-0 top-full z-40 mt-1.5 w-48 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] p-1 text-xs shadow-xl"
              >
                <button
                  type="button"
                  role="menuitem"
                  onClick={() => handleExportConversation('markdown')}
                  className="flex w-full items-center gap-2 rounded-lg px-2.5 py-2 text-left hover:bg-[var(--bg-subtle)]"
                >
                  <FileText className="h-3.5 w-3.5 text-[var(--brand)]" />
                  <div>
                    <div className="font-medium">导出 Markdown (.md)</div>
                    <div className="text-[10px] text-[var(--text-muted)]">
                      适合阅读、归档与文档分享
                    </div>
                  </div>
                </button>
                <button
                  type="button"
                  role="menuitem"
                  onClick={() => handleExportConversation('json')}
                  className="flex w-full items-center gap-2 rounded-lg px-2.5 py-2 text-left hover:bg-[var(--bg-subtle)]"
                >
                  <FileJson className="h-3.5 w-3.5 text-emerald-500" />
                  <div>
                    <div className="font-medium">导出 JSON (.json)</div>
                    <div className="text-[10px] text-[var(--text-muted)]">
                      保留完整元数据与消息结构
                    </div>
                  </div>
                </button>
              </div>
            )}
          </div>

          <button
            type="button"
            onClick={() => setShareModalOpen(true)}
            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
            title="管理当前研究线程的公开只读分享链接"
          >
            <Share2 className="h-3.5 w-3.5" />
            <span className="hidden sm:inline">分享管理</span>
          </button>
          <button
            type="button"
            onClick={onOpenArtifactPanel}
            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
            title="在右侧预览当前研究产物"
          >
            <FileCode2 className="h-3.5 w-3.5 text-[var(--brand)]" />
            <span className="hidden sm:inline">产物</span>
            {artifactCount > 0 && (
              <span className="font-mono-num rounded bg-[var(--brand-soft)] px-1 text-[10px] font-semibold text-[var(--brand)]">
                {artifactCount}
              </span>
            )}
          </button>
        </div>
      </div>

      {/* 解析后的模型能力与当前执行配置状态条 */}
      {resolvedModel && (
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-subtle)]/55 px-4 py-1 text-[11px] text-[var(--text-muted)]">
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-medium text-[var(--text-secondary)]">
              当前模型：{resolvedModel.display_name || resolvedModel.model_name}
            </span>
            <span className="font-mono-num rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px]">
              {resolvedModel.provider}
            </span>
            <span className="rounded bg-[var(--brand-soft)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--brand)]">
              {getAgentModeMeta(effectiveMode).label} · 深度
              {getReasoningEffortMeta(reasoningEffort).label}
            </span>
            <span
              className={`rounded px-1.5 py-0.5 text-[10px] ${
                approvalMode === 'full'
                  ? 'bg-rose-500/12 text-rose-600 dark:text-rose-300'
                  : approvalMode === 'ask'
                    ? 'bg-amber-500/12 text-amber-700 dark:text-amber-300'
                    : 'bg-[var(--bg-surface)] text-[var(--text-muted)]'
              }`}
            >
              权限：{getApprovalModeMeta(approvalMode).label}
            </span>
            {resolvedModel.supports_thinking && (
              <span
                className={`inline-flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] ${
                  resolvedModel.thinking_enabled
                    ? 'bg-indigo-500/12 text-indigo-600 dark:text-indigo-300'
                    : 'bg-[var(--bg-surface)] text-[var(--text-muted)]'
                }`}
              >
                <Brain className="h-2.5 w-2.5" />
                {resolvedModel.thinking_enabled ? '深度思考已开启' : '闪速直达'}
              </span>
            )}
            {resolvedModel.supports_vision && (
              <span className="inline-flex items-center gap-0.5 rounded bg-emerald-500/12 px-1.5 py-0.5 text-[10px] text-emerald-700 dark:text-emerald-300">
                <Eye className="h-2.5 w-2.5" />
                多模态视觉
              </span>
            )}
            {resolvingModel && <Loader2 className="h-3 w-3 animate-spin" />}
          </div>
          <span className="font-mono-num hidden text-[10px] lg:inline">
            thread: {activeThreadId}
          </span>
        </div>
      )}

      {/* 消息流主体 + 可选对话章节大纲 / Sidecar / 批处理右侧抽屉 */}
      <div className="relative flex min-h-0 flex-1 overflow-hidden">
        <div
          ref={messagesContainerRef}
          onMouseDown={() => {
            if (selectionBubble) setSelectionBubble(null);
          }}
          className="relative min-h-0 flex-1 overflow-y-auto px-4 py-6"
        >
          {/* 划选助手回复文本时的浮动「在侧边聊天中提问」气泡 */}
          {selectionBubble && (
            <button
              type="button"
              onMouseDown={(e) => {
                e.preventDefault();
                e.stopPropagation();
                window.getSelection()?.removeAllRanges();
                handleOpenSidecarWithQuote(selectionBubble.text, selectionBubble.messageId);
              }}
              style={{ top: selectionBubble.top, left: selectionBubble.left }}
              className="absolute z-30 inline-flex items-center gap-1.5 rounded-full border border-[var(--brand)] bg-[var(--bg-surface)] px-3 py-1.5 text-xs font-medium text-[var(--brand)] shadow-lg transition hover:bg-[var(--brand)] hover:text-white"
            >
              <MessageSquareText className="h-3.5 w-3.5" />
              <span>在侧边聊天中提问</span>
            </button>
          )}

          <div className="mx-auto max-w-3xl space-y-5">
            {/* 空对话欢迎态：DeerFlow 6 类快捷建议模板 */}
            {messages.length === 0 && !liveAssistant && (
              <div className="mt-6 rounded-2xl border border-dashed border-[var(--border-strong)] bg-[var(--bg-surface)] p-7 text-center">
                <div className="mx-auto mb-3 flex h-11 w-11 items-center justify-center rounded-2xl bg-[var(--brand-soft)] text-[var(--brand)]">
                  <Sparkles className="h-5 w-5" />
                </div>
                <div className="text-base font-semibold tracking-tight">开启一段深度研究</div>
                <p className="mx-auto mt-1.5 max-w-lg text-xs leading-relaxed text-[var(--text-muted)]">
                  选择下方快捷模板直接起草，或在输入框键入 <code className="rounded bg-[var(--bg-subtle)] px-1 py-0.5 font-mono-num text-[11px]">@</code> 引用技能/文档/会话、键入{' '}
                  <code className="rounded bg-[var(--bg-subtle)] px-1 py-0.5 font-mono-num text-[11px]">/goal</code> 设定跨轮目标、键入{' '}
                  <code className="rounded bg-[var(--bg-subtle)] px-1 py-0.5 font-mono-num text-[11px]">/compact</code> 手动压缩上下文。
                </p>

                <div className="mt-5 grid gap-2.5 text-left sm:grid-cols-2 lg:grid-cols-3">
                  {SUGGESTION_TEMPLATES.map((tpl) => (
                    <button
                      key={tpl.id}
                      type="button"
                      onClick={() => handleSelectSuggestionTemplate(tpl)}
                      className="group flex flex-col justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 transition hover:border-[var(--brand)] hover:bg-[var(--brand-soft)]/30"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="inline-flex items-center gap-1.5 text-xs font-semibold text-[var(--text-primary)] group-hover:text-[var(--brand)]">
                          <TemplateIcon id={tpl.id} className="h-3.5 w-3.5 text-[var(--brand)]" />
                          <span>{tpl.label}</span>
                        </span>
                        <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                          {tpl.badge}
                        </span>
                      </div>
                      <p className="mt-2 line-clamp-2 text-[11px] leading-relaxed text-[var(--text-muted)]">
                        {tpl.prompt}
                      </p>
                    </button>
                  ))}
                </div>
              </div>
            )}

            {messages.map((m, idx) => {
              const backendFeedback = m.runId ? feedbackMap[m.runId] : undefined;
              const effectiveRating =
                backendFeedback !== undefined
                  ? (backendFeedback?.rating ?? undefined)
                  : m.feedbackRating;
              const effectiveComment =
                backendFeedback !== undefined
                  ? (backendFeedback?.comment ?? undefined)
                  : m.feedbackComment;
              const isEditingFeedback = Boolean(m.runId && editingFeedbackRunId === m.runId);
              const isSubmittingFeedback = Boolean(m.runId && feedbackSubmittingRunId === m.runId);
              const isHighlighted = highlightedMsgId === m.id;
              const isLatestAssistant = m.role === 'assistant' && idx === lastAssistantMsgIndex;
              const isEditingThisUserMsg = m.role === 'user' && editingUserMsgId === m.id;
              const runUsage = m.runId ? threadRunUsageById.get(m.runId) : undefined;
              const effectiveDurationMs = m.durationMs ?? runUsage?.duration_ms ?? undefined;
              const durationText = formatDurationSeconds(effectiveDurationMs);
              const msgCitations =
                m.role === 'assistant' ? extractMessageCitations(m.content, m.toolCalls) : [];

              return (
                <div
                  key={m.id}
                  ref={(node) => {
                    if (node) {
                      messageNodeMapRef.current.set(m.id, node);
                    } else {
                      messageNodeMapRef.current.delete(m.id);
                    }
                  }}
                  className={`flex scroll-mt-6 ${m.role === 'user' ? 'justify-end' : 'justify-start'}`}
                >
                  <div
                    className={`w-full rounded-2xl px-4 py-3.5 text-sm transition ${
                      isHighlighted ? 'ring-2 ring-[var(--brand)] ring-offset-2 ring-offset-[var(--bg-canvas)]' : ''
                    } ${
                      m.role === 'user'
                        ? 'max-w-2xl bg-[var(--brand)] text-white shadow-xs'
                        : m.role === 'system'
                          ? 'border border-amber-500/35 bg-amber-500/8 text-amber-800 dark:text-amber-200'
                          : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-2xs'
                    }`}
                  >
                    {m.reasoning && <ResearchReasoningFold text={m.reasoning} />}
                    {m.toolCalls && m.toolCalls.length > 0 && (
                      <ResearchToolCallsFold calls={m.toolCalls} />
                    )}

                    {m.role === 'user' ? (
                      isEditingThisUserMsg ? (
                        <div className="space-y-2.5 text-left">
                          <textarea
                            rows={3}
                            autoFocus
                            value={editingUserDraft}
                            onChange={(e) => setEditingUserDraft(e.target.value)}
                            onKeyDown={(e) => {
                              if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
                                e.preventDefault();
                                handleCommitEditAndRerun(idx, m.id);
                              } else if (e.key === 'Escape') {
                                handleCancelEditUserMessage();
                              }
                            }}
                            className="w-full resize-y rounded-xl border border-white/30 bg-white/15 p-2.5 text-sm text-white placeholder:text-white/60 outline-none focus:border-white"
                            placeholder="编辑提问内容..."
                          />
                          <div className="flex items-start gap-2 rounded-xl border border-amber-300/40 bg-amber-950/35 px-2.5 py-2 text-[11px] leading-relaxed text-amber-100">
                            <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-amber-300" />
                            <span>
                              重新运行会从本条消息重新向模型发起请求，但<strong>不会撤销</strong>此前已经执行的文件写入、产物生成或外部工具操作。
                            </span>
                          </div>
                          <div className="flex items-center justify-end gap-2 text-xs">
                            <button
                              type="button"
                              onClick={handleCancelEditUserMessage}
                              className="rounded-lg border border-white/30 px-2.5 py-1 font-medium text-white/90 hover:bg-white/15"
                            >
                              取消
                            </button>
                            <button
                              type="button"
                              onClick={() => handleCommitEditAndRerun(idx, m.id)}
                              className="inline-flex items-center gap-1 rounded-lg bg-white px-3 py-1 font-semibold text-[var(--brand)] shadow-xs hover:bg-white/90"
                            >
                              <RefreshCw className="h-3 w-3" />
                              <span>保存并重新运行</span>
                            </button>
                          </div>
                        </div>
                      ) : (
                        <div className="whitespace-pre-wrap leading-relaxed">{m.content}</div>
                      )
                    ) : (
                      <div
                        onMouseUp={
                          m.role === 'assistant'
                            ? (e) => handleAssistantTextMouseUp(m.id, e)
                            : undefined
                        }
                      >
                        <MarkdownView content={m.content} />
                        {msgCitations.length > 0 && (
                          <ResearchCitationsFold citations={msgCitations} />
                        )}
                      </div>
                    )}

                    {/* 每轮 / 调试 Token 明细条 */}
                    {m.role === 'assistant' &&
                      (tokenUsagePreset === 'per_turn' || tokenUsagePreset === 'debug') &&
                      (runUsage || m.tokenUsage) && (
                        <div className="font-mono-num mt-2 flex flex-wrap items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-[10px] text-[var(--text-muted)]">
                          <Coins className="h-3 w-3 text-[var(--brand)]" />
                          <span>
                            入 {formatTokenCount(runUsage?.input_tokens ?? m.tokenUsage?.input_tokens)}
                          </span>
                          <span>
                            出 {formatTokenCount(runUsage?.output_tokens ?? m.tokenUsage?.output_tokens)}
                          </span>
                          {(runUsage?.cached_tokens ?? m.tokenUsage?.cached_tokens ?? 0) > 0 && (
                            <span>
                              缓{' '}
                              {formatTokenCount(
                                runUsage?.cached_tokens ?? m.tokenUsage?.cached_tokens,
                              )}
                            </span>
                          )}
                          <span className="font-semibold text-[var(--text-secondary)]">
                            总 {formatTokenCount(runUsage?.total_tokens ?? m.tokenUsage?.total_tokens)} tok
                          </span>
                          {(runUsage?.estimated ?? m.tokenUsage?.estimated) && (
                            <span className="rounded bg-amber-500/15 px-1 text-amber-700 dark:text-amber-300">
                              估算
                            </span>
                          )}
                          {tokenUsagePreset === 'debug' && (
                            <>
                              <span className="opacity-50">|</span>
                              <span>{runUsage?.model_name || m.modelName || effectiveModelName}</span>
                              {m.runId && <span>run:{m.runId}</span>}
                            </>
                          )}
                        </div>
                      )}

                    {/* 消息底部操作条 */}
                    <div
                      className={`mt-2.5 flex flex-wrap items-center justify-between gap-2 border-t pt-2 text-[11px] ${
                        m.role === 'user'
                          ? 'border-white/15 text-white/80'
                          : 'border-[var(--border-subtle)] text-[var(--text-muted)]'
                      }`}
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="font-mono-num">{formatTime(m.ts)}</span>
                        {m.role === 'assistant' && durationText && (
                          <span className="font-mono-num inline-flex items-center gap-1 rounded bg-[var(--bg-canvas)] px-1.5 py-0.5 text-[10px] text-[var(--text-secondary)]">
                            <Clock className="h-2.5 w-2.5" />
                            <span>{durationText}</span>
                          </span>
                        )}
                      </div>
                      <div className="flex flex-wrap items-center gap-1">
                        <button
                          type="button"
                          onClick={() => void handleCopyMarkdown(m.id, m.content)}
                          className={`inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 transition ${
                            m.role === 'user'
                              ? 'hover:bg-white/15'
                              : 'hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]'
                          }`}
                          title="复制原始 Markdown"
                        >
                          {copiedMsgId === m.id ? (
                            <>
                              <Check className="h-3 w-3 text-emerald-500" />
                              <span>已复制</span>
                            </>
                          ) : (
                            <>
                              <Copy className="h-3 w-3" />
                              <span>复制</span>
                            </>
                          )}
                        </button>

                        {!streaming && m.role === 'user' && !isEditingThisUserMsg && (
                          <button
                            type="button"
                            onClick={() => handleStartEditUserMessage(m)}
                            className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 transition hover:bg-white/15"
                            title="编辑提问并重新运行（不会撤销已有文件或外部操作）"
                          >
                            <Pencil className="h-3 w-3" />
                            <span>编辑并重跑</span>
                          </button>
                        )}

                        {m.role === 'assistant' && (
                          <button
                            type="button"
                            onClick={() =>
                              handleOpenSidecarWithQuote(
                                m.content.length > 800 ? `${m.content.slice(0, 800)}…` : m.content,
                                m.id,
                              )
                            }
                            className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[var(--brand)] transition hover:bg-[var(--brand-soft)]"
                            title="在独立 Sidecar 侧边抽屉中针对此回复追问"
                          >
                            <MessageSquareText className="h-3 w-3" />
                            <span>侧边追问</span>
                          </button>
                        )}

                        {!streaming && isLatestAssistant && (
                          <button
                            type="button"
                            onClick={() => handleRegenerateLatestAssistant(idx)}
                            className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 font-medium text-[var(--brand)] transition hover:bg-[var(--brand-soft)]"
                            title="替换当前最新助手回复并重新生成"
                          >
                            <RefreshCw className="h-3 w-3" />
                            <span>重新生成</span>
                          </button>
                        )}

                        {!streaming && m.role !== 'system' && !isLatestAssistant && (
                          <button
                            type="button"
                            onClick={() => handleRetryMessage(idx)}
                            className={`inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 transition ${
                              m.role === 'user'
                                ? 'hover:bg-white/15'
                                : 'hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]'
                            }`}
                            title="使用相同提问重新生成"
                          >
                            <RotateCcw className="h-3 w-3" />
                            <span>重试</span>
                          </button>
                        )}

                        {m.role === 'assistant' && m.runId && (
                          <>
                            <span className="mx-0.5 text-[var(--border-strong)]">|</span>
                            <button
                              type="button"
                              disabled={isSubmittingFeedback}
                              onClick={() => void handleRateFeedback(m, 1)}
                              className={`inline-flex items-center gap-0.5 rounded-md px-1.5 py-0.5 transition hover:bg-[var(--bg-subtle)] ${
                                effectiveRating === 1
                                  ? 'bg-emerald-500/12 font-medium text-emerald-600 dark:text-emerald-400'
                                  : ''
                              }`}
                              title="点赞认可"
                            >
                              <ThumbsUp className="h-3 w-3" />
                              {effectiveRating === 1 && <span>已赞</span>}
                            </button>
                            <button
                              type="button"
                              disabled={isSubmittingFeedback}
                              onClick={() => void handleRateFeedback(m, -1)}
                              className={`inline-flex items-center gap-0.5 rounded-md px-1.5 py-0.5 transition hover:bg-[var(--bg-subtle)] ${
                                effectiveRating === -1
                                  ? 'bg-rose-500/12 font-medium text-rose-600 dark:text-rose-400'
                                  : ''
                              }`}
                              title="点踩反馈"
                            >
                              <ThumbsDown className="h-3 w-3" />
                              {effectiveRating === -1 && <span>已踩</span>}
                            </button>
                            <button
                              type="button"
                              disabled={isSubmittingFeedback}
                              onClick={() => {
                                if (isEditingFeedback) {
                                  setEditingFeedbackRunId(null);
                                } else {
                                  setEditingFeedbackRunId(m.runId ?? null);
                                  setFeedbackCommentDraft(effectiveComment || '');
                                }
                              }}
                              className="inline-flex items-center gap-0.5 rounded-md px-1.5 py-0.5 transition hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                              title="补充或修改反馈评语"
                            >
                              <MessageSquarePlus className="h-3 w-3" />
                              <span>评语</span>
                            </button>
                            {(effectiveRating !== undefined || Boolean(effectiveComment)) && (
                              <button
                                type="button"
                                disabled={isSubmittingFeedback}
                                onClick={() => void handleDeleteFeedback(m)}
                                className="inline-flex items-center gap-0.5 rounded-md px-1.5 py-0.5 text-rose-500 transition hover:bg-rose-500/10"
                                title="撤销当前反馈"
                              >
                                <Undo2 className="h-3 w-3" />
                                <span>撤销</span>
                              </button>
                            )}
                          </>
                        )}
                      </div>
                    </div>

                    {/* 已保存的反馈评语展示 */}
                    {m.role === 'assistant' && effectiveComment && !isEditingFeedback && (
                      <div className="mt-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-[11px] text-[var(--text-secondary)]">
                        <span className="font-medium text-[var(--text-muted)]">反馈评语：</span>
                        {effectiveComment}
                      </div>
                    )}

                    {/* 内联反馈评语编辑框 */}
                    {m.role === 'assistant' && isEditingFeedback && (
                      <div className="mt-2 flex items-center gap-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-2">
                        <input
                          type="text"
                          value={feedbackCommentDraft}
                          onChange={(e) => setFeedbackCommentDraft(e.target.value)}
                          onKeyDown={(e) => {
                            if (e.key === 'Enter') {
                              e.preventDefault();
                              void handleSaveFeedbackComment(m);
                            } else if (e.key === 'Escape') {
                              setEditingFeedbackRunId(null);
                            }
                          }}
                          placeholder="输入对本次研究回复的评语（Enter 提交）..."
                          className="min-w-0 flex-1 bg-transparent px-1.5 text-xs outline-none"
                        />
                        <button
                          type="button"
                          disabled={isSubmittingFeedback}
                          onClick={() => void handleSaveFeedbackComment(m)}
                          className="rounded-lg bg-[var(--brand)] px-2.5 py-1 text-[11px] font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                        >
                          保存
                        </button>
                        <button
                          type="button"
                          onClick={() => setEditingFeedbackRunId(null)}
                          className="rounded-lg p-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                          title="取消"
                        >
                          <X className="h-3.5 w-3.5" />
                        </button>
                      </div>
                    )}
                  </div>
                </div>
              );
            })}

            {/* 实时流式输出卡片 */}
            {liveAssistant && (
              <div className="flex justify-start">
                <div className="w-full rounded-2xl border border-[var(--brand)]/40 bg-[var(--bg-surface)] px-4 py-3.5 text-sm shadow-xs">
                  {liveAssistant.reasoning && (
                    <ResearchReasoningFold text={liveAssistant.reasoning} defaultOpen streaming />
                  )}
                  {liveAssistant.toolCalls.length > 0 && (
                    <ResearchToolCallsFold calls={liveAssistant.toolCalls} defaultOpen />
                  )}
                  {liveAssistant.text ? (
                    <MarkdownView content={liveAssistant.text} />
                  ) : (
                    <div className="flex items-center gap-2 text-xs text-[var(--text-muted)]">
                      <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--brand)]" />
                      <span>正在进行深度研究与推理...</span>
                    </div>
                  )}
                  <div className="font-mono-num mt-2 flex items-center justify-between border-t border-[var(--border-subtle)] pt-1.5 text-[10px] text-[var(--text-muted)]">
                    <span className="inline-flex items-center gap-1">
                      <Clock className="h-2.5 w-2.5" />
                      <span>{formatDurationSeconds(liveElapsedMs) ?? '用时 0.1 秒'}</span>
                    </span>
                    <span>run:{liveAssistant.runId}</span>
                  </div>
                </div>
              </div>
            )}

            <div ref={bottomRef} />
          </div>
        </div>

        {/* 对话章节大纲（Outline）侧抽屉 */}
        {outlineOpen && (
          <aside
            aria-label="对话章节大纲"
            className="flex w-72 shrink-0 flex-col border-l border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-lg"
          >
            <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-3.5 py-2.5">
              <div className="flex items-center gap-1.5 text-xs font-semibold">
                <ListTree className="h-3.5 w-3.5 text-[var(--brand)]" />
                <span>对话章节大纲</span>
                <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] font-normal text-[var(--text-muted)]">
                  {outlineChapters.length}
                </span>
              </div>
              <button
                type="button"
                onClick={() => setOutlineOpen(false)}
                className="rounded p-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                title="关闭大纲"
              >
                <X className="h-3.5 w-3.5" />
              </button>
            </div>
            <div className="min-h-0 flex-1 overflow-y-auto p-2">
              {outlineChapters.length === 0 ? (
                <div className="rounded-xl border border-dashed border-[var(--border-subtle)] p-4 text-center text-[11px] text-[var(--text-muted)]">
                  当前对话尚未产生用户提问节点。发送问题后将在此生成章节大纲目录。
                </div>
              ) : (
                <div className="space-y-1">
                  {outlineChapters.map((ch) => (
                    <button
                      key={ch.id}
                      type="button"
                      onClick={() => handleJumpToChapter(ch.id)}
                      className={`flex w-full items-start gap-2 rounded-xl px-2.5 py-2 text-left text-xs transition ${
                        highlightedMsgId === ch.id
                          ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'hover:bg-[var(--bg-subtle)]'
                      }`}
                    >
                      <span className="font-mono-num mt-0.5 inline-flex h-4 min-w-4 shrink-0 items-center justify-center rounded-full bg-[var(--bg-canvas)] px-1 text-[10px] font-semibold text-[var(--text-muted)]">
                        {ch.turnNumber}
                      </span>
                      <div className="min-w-0 flex-1">
                        <div className="line-clamp-2 font-medium leading-snug">{ch.title}</div>
                        <div className="font-mono-num mt-0.5 text-[10px] text-[var(--text-muted)]">
                          {formatTime(ch.ts)}
                        </div>
                      </div>
                    </button>
                  ))}
                </div>
              )}
            </div>
          </aside>
        )}

        {/* Sidecar 侧边对话抽屉 */}
        <SidecarChatDrawer
          open={sidecarOpen}
          threadId={activeThreadId}
          employeeId={effectiveEmpId}
          projectId={effectiveProjectId || undefined}
          mode={effectiveMode}
          modelName={resolvedModel?.model_name || effectiveModelName || undefined}
          reasoningEffort={reasoningEffort}
          approvalMode={approvalMode}
          thinkingEnabled={
            resolvedModel ? resolvedModel.thinking_enabled : effectiveThinkingEnabled
          }
          knowledgeScope={activeKnowledgeScope}
          quote={sidecarQuote}
          onClearQuote={() => setSidecarQuote(null)}
          onInsertConclusion={handleInsertConclusionIntoComposer}
          onClose={() => setSidecarOpen(false)}
        />

        {/* Subagent 批处理抽屉 */}
        <SubagentBatchDrawer
          open={batchDrawerOpen}
          threadId={activeThreadId}
          employees={employees}
          models={modelsList}
          onInsertConclusion={handleInsertConclusionIntoComposer}
          onClose={() => setBatchDrawerOpen(false)}
        />
      </div>

      {/* 底部输入区 */}
      <div className="border-t border-[var(--border-subtle)] bg-[var(--bg-surface)] px-4 py-3">
        <div className="mx-auto max-w-3xl space-y-2">
          {/* 活动目标状态条（Goal Bar） */}
          {activeGoal && (
            <div className="rounded-xl border border-emerald-500/35 bg-emerald-500/8 px-3 py-2 text-xs text-emerald-900 dark:text-emerald-100">
              <div className="flex items-start justify-between gap-2">
                <button
                  type="button"
                  onClick={() => setGoalExpanded((v) => !v)}
                  className="flex min-w-0 flex-1 items-start gap-2 text-left"
                >
                  <Target className="mt-0.5 h-3.5 w-3.5 shrink-0 text-emerald-600 dark:text-emerald-400" />
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-1.5 text-[11px] font-semibold text-emerald-700 dark:text-emerald-300">
                      <span>当前会话目标（跨轮生效）</span>
                      <span className="text-[10px] font-normal opacity-75">
                        {goalExpanded ? '点击收起' : '点击查看详情'}
                      </span>
                    </div>
                    <div
                      className={`mt-0.5 text-xs leading-relaxed ${
                        goalExpanded ? 'whitespace-pre-wrap' : 'truncate'
                      }`}
                    >
                      {activeGoal.objective}
                    </div>
                  </div>
                </button>
                <button
                  type="button"
                  disabled={commandBusy}
                  onClick={() => void handleClearGoal()}
                  className="inline-flex shrink-0 items-center gap-1 rounded-lg border border-emerald-500/30 bg-white/70 px-2 py-1 text-[11px] font-medium text-emerald-800 transition hover:bg-rose-500/12 hover:text-rose-600 disabled:opacity-50 dark:bg-black/20 dark:text-emerald-200 dark:hover:text-rose-300"
                  title="清除当前会话目标"
                >
                  <X className="h-3 w-3" />
                  <span>清除目标</span>
                </button>
              </div>
            </div>
          )}

          {/* 润色前后对比预览面板 */}
          {polishPreview && (
            <div className="rounded-xl border border-[var(--brand)]/35 bg-[var(--bg-canvas)] p-3 text-xs shadow-xs">
              <div className="mb-2 flex items-center justify-between gap-2">
                <div className="flex items-center gap-1.5 font-semibold text-[var(--brand)]">
                  <Sparkles className="h-3.5 w-3.5" />
                  <span>提示词润色对比预览</span>
                  {polishPreview.model && (
                    <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] font-normal text-[var(--text-muted)]">
                      {polishPreview.model}
                    </span>
                  )}
                  {polishPreview.fallback && (
                    <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-normal text-amber-600 dark:text-amber-300">
                      规则兜底
                    </span>
                  )}
                </div>
                <button
                  type="button"
                  onClick={() => setPolishPreview(null)}
                  className="rounded p-0.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                  title="关闭预览"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              </div>
              <div className="grid gap-2 md:grid-cols-2">
                <div className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5">
                  <div className="mb-1 text-[10px] font-medium text-[var(--text-muted)]">
                    原始输入
                  </div>
                  <div className="max-h-28 overflow-y-auto whitespace-pre-wrap text-[11px] leading-relaxed text-[var(--text-secondary)]">
                    {polishPreview.original}
                  </div>
                </div>
                <div className="rounded-lg border border-[var(--brand)]/30 bg-[var(--brand-soft)]/40 p-2.5">
                  <div className="mb-1 flex items-center gap-1 text-[10px] font-medium text-[var(--brand)]">
                    <ArrowRight className="h-2.5 w-2.5" />
                    <span>润色建议</span>
                  </div>
                  <div className="max-h-28 overflow-y-auto whitespace-pre-wrap text-[11px] leading-relaxed text-[var(--text-primary)]">
                    {polishPreview.polished}
                  </div>
                </div>
              </div>
              <div className="mt-2.5 flex justify-end gap-2">
                <button
                  type="button"
                  onClick={() => setPolishPreview(null)}
                  className="rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
                >
                  保留原文
                </button>
                <button
                  type="button"
                  onClick={handleAdoptPolish}
                  className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 text-[11px] font-medium text-white hover:bg-[var(--brand-hover)]"
                >
                  <Check className="h-3 w-3" />
                  <span>采纳润色结果</span>
                </button>
              </div>
            </div>
          )}

          {/* 已选 @ 引用芯片标签栏 */}
          {selectedMentions.length > 0 && (
            <div className="flex flex-wrap items-center gap-1.5">
              {selectedMentions.map((item) => (
                <span
                  key={`${item.kind}:${item.id}`}
                  className={`inline-flex items-center gap-1.5 rounded-lg border px-2 py-1 text-[11px] ${
                    item.kind === 'skill'
                      ? 'border-indigo-500/35 bg-indigo-500/10 text-indigo-700 dark:text-indigo-300'
                      : item.kind === 'document'
                        ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                        : 'border-sky-500/35 bg-sky-500/10 text-sky-700 dark:text-sky-300'
                  }`}
                >
                  {item.kind === 'skill' ? (
                    <Cpu className="h-3 w-3 shrink-0" />
                  ) : item.kind === 'document' ? (
                    <BookOpen className="h-3 w-3 shrink-0" />
                  ) : (
                    <MessageSquare className="h-3 w-3 shrink-0" />
                  )}
                  <span className="max-w-40 truncate font-medium">@{item.label}</span>
                  {item.attachedPath && (
                    <span className="text-[9px] opacity-75">已挂载</span>
                  )}
                  <button
                    type="button"
                    onClick={() => handleRemoveMention(item.kind, item.id)}
                    className="rounded p-0.5 opacity-70 hover:opacity-100"
                    title="移除引用"
                  >
                    <X className="h-3 w-3" />
                  </button>
                </span>
              ))}
            </div>
          )}

          {/* 已上传附件条 */}
          {threadUploads.length > 0 && (
            <div className="flex flex-wrap items-center gap-1.5">
              {threadUploads.map((file) => (
                <span
                  key={file.filename}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 text-[11px]"
                >
                  <FileText className="h-3 w-3 text-[var(--brand)]" />
                  <span className="max-w-36 truncate font-medium">{file.filename}</span>
                  <span className="font-mono-num text-[10px] text-[var(--text-muted)]">
                    {formatBytes(file.size)}
                  </span>
                  <button
                    type="button"
                    onClick={() =>
                      void wakerApi
                        .deleteThreadUpload(activeThreadId, file.filename)
                        .then(() => {
                          notify(`已移除附件：${file.filename}`);
                          void refetchUploads();
                          onArtifactsUpdated();
                        })
                        .catch((err) =>
                          notify(err instanceof Error ? err.message : '删除附件失败', 'error'),
                        )
                    }
                    className="rounded p-0.5 text-[var(--text-muted)] hover:text-rose-500"
                    title="删除附件"
                  >
                    <Trash2 className="h-3 w-3" />
                  </button>
                </span>
              ))}
            </div>
          )}

          {/* 模板占位符提醒条 */}
          {templatePlaceholder && (
            <div className="flex items-center justify-between gap-2 rounded-lg border border-amber-500/30 bg-amber-500/8 px-2.5 py-1 text-[11px] text-amber-800 dark:text-amber-200">
              <span>
                检测到模板占位符 <code className="font-mono-num font-semibold">{templatePlaceholder.token}</code>，建议替换为具体内容后再发送。
              </span>
              <button
                type="button"
                onClick={() => selectPlaceholderRange(templatePlaceholder)}
                className="shrink-0 rounded bg-amber-600/15 px-2 py-0.5 font-medium hover:bg-amber-600/25"
              >
                选中占位符
              </button>
            </div>
          )}

          {/* 运行中补充消息队列面板（Queue / Steer） */}
          {activeQueuedMessages.length > 0 && (
            <div className="rounded-xl border border-sky-500/35 bg-sky-500/8 px-3 py-2 text-xs">
              <div className="mb-1.5 flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-1.5 font-semibold text-sky-800 dark:text-sky-200">
                  <ListOrdered className="h-3.5 w-3.5 text-sky-600 dark:text-sky-400" />
                  <span>待发送消息队列</span>
                  <span className="font-mono-num rounded bg-sky-500/15 px-1.5 py-0.5 text-[10px]">
                    {activeQueuedMessages.length}
                  </span>
                  {queueAutoDispatchPaused && (
                    <span className="rounded bg-amber-500/20 px-1.5 py-0.5 text-[10px] font-medium text-amber-800 dark:text-amber-200">
                      已暂停自动发送
                    </span>
                  )}
                </div>
                <div className="flex items-center gap-1.5">
                  {queueAutoDispatchPaused && !streaming && (
                    <button
                      type="button"
                      onClick={() => setQueueAutoDispatchPaused(false)}
                      className="inline-flex items-center gap-1 rounded-md bg-sky-600 px-2 py-0.5 text-[10px] font-medium text-white hover:bg-sky-700"
                    >
                      <Play className="h-2.5 w-2.5" />
                      <span>继续按序发送</span>
                    </button>
                  )}
                  <button
                    type="button"
                    onClick={() => {
                      setQueuedByThread((prev) => ({ ...prev, [activeThreadId]: [] }));
                      setQueueAutoDispatchPaused(false);
                    }}
                    className="rounded-md px-1.5 py-0.5 text-[10px] text-[var(--text-muted)] hover:bg-[var(--bg-surface)] hover:text-rose-500"
                  >
                    清空队列
                  </button>
                </div>
              </div>
              <div className="space-y-1">
                {activeQueuedMessages.map((qItem, qIdx) => (
                  <div
                    key={qItem.id}
                    className="flex items-center justify-between gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[11px]"
                  >
                    <div className="flex min-w-0 flex-1 items-center gap-2">
                      <span className="font-mono-num text-[10px] text-[var(--text-muted)]">
                        #{qIdx + 1}
                      </span>
                      <button
                        type="button"
                        onClick={() =>
                          setQueuedByThread((prev) => ({
                            ...prev,
                            [activeThreadId]: toggleQueuedResearchMessageMode(
                              prev[activeThreadId] ?? [],
                              qItem.id,
                            ),
                          }))
                        }
                        className={`inline-flex shrink-0 items-center gap-1 rounded-md border px-1.5 py-0.5 text-[10px] font-medium transition ${
                          qItem.mode === 'steer'
                            ? 'border-amber-500/45 bg-amber-500/15 text-amber-700 dark:text-amber-300'
                            : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:border-[var(--brand)]'
                        }`}
                        title="点击切换「排队执行 Queue」与「优先插队提示 Steer」"
                      >
                        {qItem.mode === 'steer' ? (
                          <>
                            <Zap className="h-2.5 w-2.5" />
                            <span>优先插队 Steer</span>
                          </>
                        ) : (
                          <>
                            <ListOrdered className="h-2.5 w-2.5" />
                            <span>排队执行 Queue</span>
                          </>
                        )}
                      </button>
                      <span className="truncate text-[var(--text-primary)]">
                        {qItem.displayText}
                      </span>
                    </div>
                    <button
                      type="button"
                      onClick={() =>
                        setQueuedByThread((prev) => ({
                          ...prev,
                          [activeThreadId]: removeQueuedResearchMessage(
                            prev[activeThreadId] ?? [],
                            qItem.id,
                          ),
                        }))
                      }
                      className="shrink-0 rounded p-0.5 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-500"
                      title="移出队列"
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </div>
                ))}
              </div>
            </div>
          )}

          {/* 主输入卡片（含 / 斜杠命令与 @ 引用浮层） */}
          <div className="relative rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-canvas)] p-2.5 shadow-2xs focus-within:border-[var(--brand)]">
            {/* / 斜杠命令提示浮层 */}
            {slashMenuOpen && (
              <div
                role="listbox"
                aria-label="斜杠命令建议"
                className="absolute bottom-full left-0 right-0 z-40 mb-2 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-xl"
              >
                <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-3 py-1.5 text-[10px] font-semibold text-[var(--text-muted)]">
                  <span className="inline-flex items-center gap-1">
                    <Slash className="h-3 w-3 text-[var(--brand)]" />
                    <span>快捷斜杠命令</span>
                  </span>
                  <span>↑↓ 选择 · Tab/Enter 填入</span>
                </div>
                <div className="p-1">
                  {matchingSlashCommands.map((cmd, idx) => (
                    <button
                      key={cmd.id}
                      type="button"
                      role="option"
                      aria-selected={idx === slashIndex}
                      onMouseEnter={() => setSlashIndex(idx)}
                      onMouseDown={(e) => {
                        e.preventDefault();
                        handleSelectSlashSuggestion(cmd);
                      }}
                      className={`flex w-full items-center justify-between gap-3 rounded-lg px-2.5 py-2 text-left text-xs transition ${
                        idx === slashIndex
                          ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'hover:bg-[var(--bg-subtle)]'
                      }`}
                    >
                      <div className="min-w-0">
                        <div className="flex items-center gap-2">
                          <code className="font-mono-num font-semibold">{cmd.command}</code>
                          <span className="text-[11px] font-medium">{cmd.label}</span>
                        </div>
                        <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                          {cmd.description}
                        </div>
                      </div>
                      {cmd.submitImmediately && (
                        <span className="shrink-0 rounded bg-[var(--bg-canvas)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                          立即执行
                        </span>
                      )}
                    </button>
                  ))}
                </div>
              </div>
            )}

            {/* @ 引用选择器浮层 */}
            {mentionMenuOpen && (
              <div
                role="listbox"
                aria-label="@ 引用选择器"
                className="absolute bottom-full left-0 right-0 z-40 mb-2 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-xl"
              >
                <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-3 py-1.5 text-[10px] font-semibold text-[var(--text-muted)]">
                  <span className="inline-flex items-center gap-1">
                    <AtSign className="h-3 w-3 text-[var(--brand)]" />
                    <span>引用技能、项目文档或历史会话</span>
                    {activeMentionTrigger?.query && (
                      <span className="font-mono-num text-[var(--brand)]">
                        “{activeMentionTrigger.query}”
                      </span>
                    )}
                  </span>
                  <span>↑↓ 选择 · Enter 确认</span>
                </div>
                <div className="max-h-60 overflow-y-auto p-1">
                  {mentionCandidates.length === 0 ? (
                    <div className="px-3 py-4 text-center text-xs text-[var(--text-muted)]">
                      没有匹配的技能、项目文档或历史会话
                      {!effectiveProjectId && '（绑定项目后可引用项目文档）'}
                    </div>
                  ) : (
                    mentionCandidates.map((item, idx) => (
                      <button
                        key={`${item.kind}:${item.id}`}
                        type="button"
                        role="option"
                        aria-selected={idx === mentionIndex}
                        disabled={attachingDocId === item.docId}
                        onMouseEnter={() => setMentionIndex(idx)}
                        onMouseDown={(e) => {
                          e.preventDefault();
                          void handleSelectMention(item);
                        }}
                        className={`flex w-full items-center justify-between gap-2 rounded-lg px-2.5 py-1.5 text-left text-xs transition ${
                          idx === mentionIndex
                            ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                            : 'hover:bg-[var(--bg-subtle)]'
                        }`}
                      >
                        <div className="flex min-w-0 items-center gap-2">
                          {item.kind === 'skill' ? (
                            <Cpu className="h-3.5 w-3.5 shrink-0 text-indigo-500" />
                          ) : item.kind === 'document' ? (
                            <BookOpen className="h-3.5 w-3.5 shrink-0 text-emerald-500" />
                          ) : (
                            <MessageSquare className="h-3.5 w-3.5 shrink-0 text-sky-500" />
                          )}
                          <div className="min-w-0">
                            <div className="truncate font-medium">{item.label}</div>
                            {item.subtitle && (
                              <div className="truncate text-[10px] text-[var(--text-muted)]">
                                {item.subtitle}
                              </div>
                            )}
                          </div>
                        </div>
                        <span className="shrink-0 rounded bg-[var(--bg-canvas)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                          {item.kind === 'skill'
                            ? '技能'
                            : item.kind === 'document'
                              ? '项目文档'
                              : '历史会话'}
                        </span>
                      </button>
                    ))
                  )}
                </div>
              </div>
            )}

            <textarea
              ref={textareaRef}
              rows={3}
              value={input}
              onChange={(e) => {
                setInput(e.target.value);
                setCursorPos(e.target.selectionStart ?? e.target.value.length);
              }}
              onClick={(e) => setCursorPos(e.currentTarget.selectionStart ?? input.length)}
              onKeyUp={(e) => setCursorPos(e.currentTarget.selectionStart ?? input.length)}
              onPaste={handlePaste}
              onKeyDown={handleTextareaKeyDown}
              placeholder={
                streaming
                  ? '当前正在输出中：可继续输入并按 Enter 加入待发送队列（支持排队执行 / 优先插队提示）...'
                  : '输入研究问题；键入 @ 引用技能/文档/会话，键入 / 使用 /goal 或 /compact，支持拖拽或 Ctrl+V 粘贴文件...'
              }
              className="w-full resize-none bg-transparent px-1 text-sm leading-relaxed outline-none"
            />

            <div className="mt-2 flex flex-wrap items-center justify-between gap-2 border-t border-[var(--border-subtle)] pt-2">
              <div className="flex flex-wrap items-center gap-1.5 text-xs">
                <ResearchComposerControls
                  mode={effectiveMode}
                  onModeChange={handleModeChange}
                  reasoningEffort={reasoningEffort}
                  onReasoningEffortChange={handleReasoningEffortChange}
                  models={modelsList}
                  defaultModelName={modelsData?.default_model}
                  selectedModelName={effectiveModelName}
                  activeModel={activeModel}
                  resolvingModel={resolvingModel}
                  favoriteModels={favoriteModels}
                  recentModels={recentModels}
                  onModelSelect={handleModelSelect}
                  onToggleFavoriteModel={handleToggleFavoriteModel}
                  approvalMode={approvalMode}
                  onApprovalModeChange={handleApprovalModeChange}
                  sessionId={activeThreadId}
                  revokingGrants={revokingGrants}
                  onRevokeSessionGrants={handleRevokeSessionGrants}
                  disabled={streaming}
                />

                {/* 对话级知识库 Scope 选择器 */}
                <div ref={kbScopeMenuRef} className="relative">
                  <button
                    type="button"
                    onClick={() => setKbScopeMenuOpen((v) => !v)}
                    aria-haspopup="dialog"
                    aria-expanded={kbScopeMenuOpen}
                    className={`inline-flex items-center gap-1 rounded-lg border px-2 py-1 text-[11px] font-medium transition ${
                      activeKnowledgeScope.mode === 'disabled'
                        ? 'border-rose-500/35 bg-rose-500/8 text-rose-600 dark:text-rose-300'
                        : activeKnowledgeScope.mode === 'selected'
                          ? 'border-[var(--brand)]/45 bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                    }`}
                    title="设置当前研究对话的知识库检索范围（全部 / 关闭 / 指定项目或外部知识库）"
                  >
                    <Database className="h-3.5 w-3.5" />
                    <span className="max-w-36 truncate">
                      {formatKnowledgeScopeLabel(activeKnowledgeScope, knowledgeCatalog)}
                    </span>
                    <ChevronDown className="h-3 w-3 opacity-60" />
                  </button>

                  {kbScopeMenuOpen && (
                    <div
                      role="dialog"
                      aria-label="对话级知识库检索范围"
                      className="absolute bottom-full left-0 z-40 mb-2 w-80 max-w-[90vw] overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] p-2.5 text-xs shadow-xl"
                    >
                      <div className="mb-2 flex items-center justify-between">
                        <span className="font-semibold text-[var(--text-primary)]">
                          知识库检索范围 (Scope)
                        </span>
                        <span className="font-mono-num text-[10px] text-[var(--text-muted)]">
                          {knowledgeCatalog
                            ? `${knowledgeCatalog.total_projects} 项目 · ${knowledgeCatalog.total_datasets} 外部库`
                            : '加载目录中...'}
                        </span>
                      </div>

                      {/* 三态模式切换 */}
                      <div className="grid grid-cols-3 gap-1 rounded-lg bg-[var(--bg-canvas)] p-1 text-[11px]">
                        {(
                          [
                            { value: 'all', label: '全部' },
                            { value: 'disabled', label: '关闭' },
                            { value: 'selected', label: '指定来源' },
                          ] as const
                        ).map((opt) => {
                          const active = activeKnowledgeScope.mode === opt.value;
                          return (
                            <button
                              key={opt.value}
                              type="button"
                              onClick={() =>
                                updateActiveKnowledgeScope((prev) => ({
                                  ...prev,
                                  mode: opt.value,
                                }))
                              }
                              className={`rounded-md px-2 py-1 font-medium transition ${
                                active
                                  ? 'bg-[var(--brand)] text-white shadow-2xs'
                                  : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                              }`}
                            >
                              {opt.label}
                            </button>
                          );
                        })}
                      </div>

                      {activeKnowledgeScope.mode === 'all' && (
                        <p className="mt-2 rounded-lg bg-[var(--bg-canvas)] px-2.5 py-2 text-[11px] leading-relaxed text-[var(--text-muted)]">
                          自动检索当前用户已授权的项目文档与全部已启用的外部知识库（RAGFlow / LightRAG）。
                        </p>
                      )}

                      {activeKnowledgeScope.mode === 'disabled' && (
                        <p className="mt-2 rounded-lg border border-rose-500/25 bg-rose-500/8 px-2.5 py-2 text-[11px] leading-relaxed text-rose-700 dark:text-rose-300">
                          已关闭本轮知识库检索：将注入禁检索约束并阻断 <code className="font-mono-num">knowledge_search</code> 工具调用。
                        </p>
                      )}

                      {activeKnowledgeScope.mode === 'selected' && (
                        <div className="mt-2 max-h-60 space-y-2.5 overflow-y-auto pr-0.5">
                          {/* 个人项目文档库 */}
                          <div>
                            <div className="mb-1 text-[10px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                              个人项目文档库 ({knowledgeCatalog?.projects.length ?? 0})
                            </div>
                            {!knowledgeCatalog || knowledgeCatalog.projects.length === 0 ? (
                              <div className="rounded-lg border border-dashed border-[var(--border-subtle)] px-2.5 py-2 text-[11px] text-[var(--text-muted)]">
                                暂无可用项目文档库
                              </div>
                            ) : (
                              <div className="space-y-1">
                                {knowledgeCatalog.projects.map((proj) => {
                                  const checked = activeKnowledgeScope.projectIds.includes(proj.id);
                                  return (
                                    <label
                                      key={proj.id}
                                      className={`flex cursor-pointer items-start gap-2 rounded-lg border px-2 py-1.5 transition ${
                                        checked
                                          ? 'border-[var(--brand)]/45 bg-[var(--brand-soft)]/50'
                                          : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] hover:bg-[var(--bg-subtle)]'
                                      }`}
                                    >
                                      <input
                                        type="checkbox"
                                        checked={checked}
                                        onChange={() =>
                                          updateActiveKnowledgeScope((prev) => ({
                                            ...prev,
                                            mode: 'selected',
                                            projectIds: toggleScopeItemId(prev.projectIds, proj.id),
                                          }))
                                        }
                                        className="mt-0.5 accent-[var(--brand)]"
                                      />
                                      <div className="min-w-0 flex-1">
                                        <div className="flex items-center justify-between gap-1">
                                          <span className="truncate font-medium text-[var(--text-primary)]">
                                            {proj.name}
                                          </span>
                                          <span className="font-mono-num shrink-0 text-[10px] text-[var(--text-muted)]">
                                            {proj.document_count} 文档
                                          </span>
                                        </div>
                                        {proj.documents.length > 0 && (
                                          <div className="mt-0.5 truncate text-[10px] text-[var(--text-muted)]">
                                            {proj.documents
                                              .slice(0, 3)
                                              .map((d) => d.name)
                                              .join(' · ')}
                                          </div>
                                        )}
                                      </div>
                                    </label>
                                  );
                                })}
                              </div>
                            )}
                          </div>

                          {/* 外部知识库 Provider & 数据集 */}
                          <div>
                            <div className="mb-1 flex items-center justify-between text-[10px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                              <span>外部知识库数据集</span>
                              <div className="flex items-center gap-1">
                                {(knowledgeCatalog?.providers ?? [])
                                  .filter((p) => p.type !== 'project_document')
                                  .map((prov) => (
                                    <span
                                      key={prov.name}
                                      className={`rounded px-1 py-0.5 text-[9px] font-medium normal-case ${
                                        prov.enabled
                                          ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                                          : 'bg-[var(--bg-subtle)] text-[var(--text-muted)]'
                                      }`}
                                    >
                                      {prov.name}:{prov.enabled ? '已启用' : '未启用'}
                                    </span>
                                  ))}
                              </div>
                            </div>
                            {!knowledgeCatalog || knowledgeCatalog.datasets.length === 0 ? (
                              <div className="rounded-lg border border-dashed border-[var(--border-subtle)] px-2.5 py-2 text-[11px] text-[var(--text-muted)]">
                                暂无外部 RAGFlow / LightRAG 数据集，勾选上方个人项目文档库即可精准限定范围。
                              </div>
                            ) : (
                              <div className="space-y-1">
                                {knowledgeCatalog.datasets.map((ds) => {
                                  const checked = activeKnowledgeScope.datasetIds.includes(ds.id);
                                  return (
                                    <label
                                      key={`${ds.provider}:${ds.id}`}
                                      className={`flex cursor-pointer items-start gap-2 rounded-lg border px-2 py-1.5 transition ${
                                        checked
                                          ? 'border-[var(--brand)]/45 bg-[var(--brand-soft)]/50'
                                          : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] hover:bg-[var(--bg-subtle)]'
                                      }`}
                                    >
                                      <input
                                        type="checkbox"
                                        checked={checked}
                                        onChange={() =>
                                          updateActiveKnowledgeScope((prev) => ({
                                            ...prev,
                                            mode: 'selected',
                                            datasetIds: toggleScopeItemId(prev.datasetIds, ds.id),
                                          }))
                                        }
                                        className="mt-0.5 accent-[var(--brand)]"
                                      />
                                      <div className="min-w-0 flex-1">
                                        <div className="flex items-center justify-between gap-1">
                                          <span className="truncate font-medium text-[var(--text-primary)]">
                                            {ds.name}
                                          </span>
                                          <span className="rounded bg-[var(--bg-subtle)] px-1 py-0.5 text-[9px] text-[var(--text-muted)]">
                                            {ds.provider}
                                          </span>
                                        </div>
                                        {ds.description && (
                                          <div className="mt-0.5 truncate text-[10px] text-[var(--text-muted)]">
                                            {ds.description}
                                          </div>
                                        )}
                                      </div>
                                    </label>
                                  );
                                })}
                              </div>
                            )}
                          </div>
                        </div>
                      )}
                    </div>
                  )}
                </div>

                <span className="mx-0.5 hidden h-4 w-px bg-[var(--border-subtle)] sm:inline-block" />

                <button
                  type="button"
                  onClick={handleInsertAtTrigger}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
                  title="插入 @ 引用技能、当前项目文档或历史会话"
                >
                  <AtSign className="h-3.5 w-3.5" />
                  <span className="hidden sm:inline">引用</span>
                </button>

                <input
                  ref={fileInputRef}
                  type="file"
                  multiple
                  className="hidden"
                  onChange={(e) => {
                    void handleUploadFiles(e.target.files);
                    e.target.value = '';
                  }}
                />
                <button
                  type="button"
                  disabled={uploading}
                  onClick={() => fileInputRef.current?.click()}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                  title="选择多个文件上传到当前研究线程"
                >
                  {uploading ? (
                    <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <Paperclip className="h-3.5 w-3.5" />
                  )}
                  <span>上传</span>
                </button>

                {/* 语音输入按钮（Web Speech API） */}
                <button
                  type="button"
                  onClick={handleToggleSpeechInput}
                  className={`inline-flex items-center gap-1 rounded-lg border px-2 py-1 text-[11px] font-medium transition ${
                    speechListening
                      ? 'border-rose-500/50 bg-rose-500/12 text-rose-600 dark:text-rose-300'
                      : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                  }`}
                  title={speechListening ? '停止语音输入' : '语音输入（Web Speech API）'}
                >
                  {speechListening ? (
                    <MicOff className="h-3.5 w-3.5 animate-pulse" />
                  ) : (
                    <Mic className="h-3.5 w-3.5" />
                  )}
                  <span className="hidden sm:inline">{speechListening ? '听写中' : '语音'}</span>
                </button>

                {/* 润色语言选择 + 智能润色按钮 */}
                <div className="inline-flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)]">
                  <Languages className="ml-2 h-3 w-3 text-[var(--text-muted)]" />
                  <select
                    value={polishLang}
                    onChange={(e) => setPolishLang(e.target.value)}
                    className="bg-transparent px-1 py-1 text-[11px] text-[var(--text-secondary)] outline-none"
                    title="选择提示词润色目标语言"
                  >
                    {POLISH_LANGUAGES.map((lang) => (
                      <option key={lang.value} value={lang.value}>
                        {lang.label}
                      </option>
                    ))}
                  </select>
                  <button
                    type="button"
                    disabled={polishing || !polishAllowed}
                    onClick={() => void handlePolish()}
                    className="inline-flex items-center gap-1 border-l border-[var(--border-subtle)] px-2 py-1 text-[11px] font-medium text-[var(--brand)] hover:bg-[var(--brand-soft)] disabled:opacity-45"
                    title="润色当前输入并对比预览"
                  >
                    {polishing ? (
                      <Loader2 className="h-3 w-3 animate-spin" />
                    ) : (
                      <Sparkles className="h-3 w-3" />
                    )}
                    <span>润色</span>
                  </button>
                </div>
              </div>

              <div className="flex items-center gap-2">
                {/* /goal 超长实时计数器 */}
                {goalCounter && (
                  <span
                    className={`font-mono-num text-[10px] font-medium ${
                      goalCounter.overLimit ? 'text-rose-600 dark:text-rose-400' : 'text-amber-600'
                    }`}
                  >
                    目标 {goalCounter.length}/{goalCounter.max}
                  </span>
                )}
                {/* 上传配额展示 */}
                {uploadLimits && threadUploads.length > 0 && !goalCounter && (
                  <span
                    className="font-mono-num hidden text-[10px] text-[var(--text-muted)] xl:inline"
                    title={`最多 ${uploadLimits.max_files} 个文件，单文件上限 ${formatBytes(uploadLimits.max_file_size)}，总上限 ${formatBytes(uploadLimits.max_total_size)}`}
                  >
                    {threadUploads.length}/{uploadLimits.max_files} 文件 ·{' '}
                    {formatBytes(totalUploadedSize)}/{formatBytes(uploadLimits.max_total_size)}
                  </span>
                )}
                {streaming ? (
                  <div className="flex items-center gap-1.5">
                    <button
                      type="button"
                      onClick={() =>
                        setNextQueueMode((m) => (m === 'queue' ? 'steer' : 'queue'))
                      }
                      className={`inline-flex items-center gap-1 rounded-xl border px-2.5 py-1.5 text-[11px] font-medium transition ${
                        nextQueueMode === 'steer'
                          ? 'border-amber-500/45 bg-amber-500/15 text-amber-700 dark:text-amber-300'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                      }`}
                      title="切换新入队消息模式：排队执行 (Queue) 或优先插队提示 (Steer)"
                    >
                      {nextQueueMode === 'steer' ? (
                        <>
                          <Zap className="h-3 w-3" />
                          <span>插队 Steer</span>
                        </>
                      ) : (
                        <>
                          <ListOrdered className="h-3 w-3" />
                          <span>排队 Queue</span>
                        </>
                      )}
                    </button>
                    {canSendNow && (
                      <button
                        type="button"
                        onClick={handleSend}
                        className="inline-flex items-center gap-1 rounded-xl bg-[var(--brand)] px-3 py-1.5 text-xs font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)]"
                        title="将输入加入待发送队列，当前回合结束后自动按序发送"
                      >
                        <Send className="h-3 w-3" />
                        <span>{nextQueueMode === 'steer' ? '插队补发' : '加入队列'}</span>
                      </button>
                    )}
                    <button
                      type="button"
                      onClick={handleAbort}
                      className="inline-flex items-center gap-1.5 rounded-xl bg-rose-600 px-3 py-1.5 text-xs font-medium text-white shadow-xs transition hover:bg-rose-700"
                    >
                      <Square className="h-3 w-3 fill-current" />
                      <span>中断生成</span>
                    </button>
                  </div>
                ) : (
                  <button
                    type="button"
                    disabled={!canSendNow}
                    onClick={handleSend}
                    className="inline-flex items-center gap-1.5 rounded-xl bg-[var(--brand)] px-3.5 py-1.5 text-xs font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)] disabled:opacity-45"
                  >
                    {commandBusy ? (
                      <Loader2 className="h-3.5 w-3.5 animate-spin" />
                    ) : (
                      <Send className="h-3.5 w-3.5" />
                    )}
                    <span>{slashQuery !== null ? '执行命令' : '开始研究'}</span>
                  </button>
                )}
              </div>
            </div>
          </div>
        </div>
      </div>

      <ThreadShareModal
        open={shareModalOpen}
        threadId={activeThreadId}
        threadTitle={activeThread?.title}
        onClose={() => setShareModalOpen(false)}
      />
    </div>
  );
}

function ResearchReasoningFold({
  text,
  defaultOpen = false,
  streaming = false,
}: {
  text: string;
  defaultOpen?: boolean;
  streaming?: boolean;
}) {
  const [open, setOpen] = useState(defaultOpen);
  return (
    <div className="mb-3 rounded-xl border border-indigo-500/25 bg-indigo-500/5 px-3 py-2 text-xs">
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        className="flex w-full items-center justify-between gap-2 font-medium text-indigo-700 dark:text-indigo-300"
      >
        <span className="inline-flex items-center gap-1.5">
          {open ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
          <Brain className={`h-3.5 w-3.5 ${streaming ? 'animate-pulse' : ''}`} />
          <span>{streaming ? '深度思考中...' : '思考推理过程'}</span>
        </span>
        <span className="font-mono-num text-[10px] opacity-75">{text.length} 字</span>
      </button>
      {open && (
        <pre className="mt-2 max-h-60 overflow-y-auto whitespace-pre-wrap border-t border-indigo-500/15 pt-2 text-[11px] leading-relaxed text-[var(--text-secondary)]">
          {text}
        </pre>
      )}
    </div>
  );
}

function ResearchToolCallsFold({
  calls,
  defaultOpen = false,
}: {
  calls: ChatToolCall[];
  defaultOpen?: boolean;
}) {
  const [open, setOpen] = useState(defaultOpen);
  const completedCount = calls.filter((c) => c.finished).length;

  return (
    <div className="mb-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-xs">
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        className="flex w-full items-center justify-between text-[var(--text-secondary)]"
      >
        <span className="inline-flex items-center gap-1.5 font-medium">
          <Wrench className="h-3.5 w-3.5 text-[var(--brand)]" />
          <span>工具调用追踪</span>
          <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px]">
            {completedCount}/{calls.length}
          </span>
        </span>
        {open ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
      </button>
      {open && (
        <div className="mt-2 space-y-2 border-t border-[var(--border-subtle)] pt-2">
          {calls.map((tc) => (
            <ResearchToolCallCard key={tc.id} call={tc} />
          ))}
        </div>
      )}
    </div>
  );
}

function ResearchToolCallCard({ call }: { call: ChatToolCall }) {
  const [expanded, setExpanded] = useState(!call.finished);
  const formattedArgs = useMemo(() => formatStructuredPayload(call.args || ''), [call.args]);
  const formattedResult = useMemo(() => formatStructuredPayload(call.result || ''), [call.result]);

  return (
    <div className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5">
      <button
        type="button"
        onClick={() => setExpanded((v) => !v)}
        className="flex w-full items-center justify-between gap-2 text-left"
      >
        <span className="inline-flex min-w-0 items-center gap-1.5">
          {expanded ? (
            <ChevronDown className="h-3 w-3 shrink-0 text-[var(--text-muted)]" />
          ) : (
            <ChevronRight className="h-3 w-3 shrink-0 text-[var(--text-muted)]" />
          )}
          <span className="font-mono-num truncate font-semibold text-[var(--text-primary)]">
            {call.name}
          </span>
        </span>
        <StatusBadge status={call.finished ? 'completed' : 'running'} />
      </button>
      {expanded && (
        <div className="mt-2 space-y-2 border-t border-[var(--border-subtle)] pt-2">
          {formattedArgs && (
            <div>
              <div className="mb-1 text-[10px] font-semibold uppercase tracking-wide text-[var(--text-muted)]">
                入参 (Args)
              </div>
              <pre className="font-mono-num max-h-40 overflow-auto rounded-lg bg-[var(--bg-canvas)] p-2 text-[11px] text-[var(--text-secondary)]">
                {formattedArgs}
              </pre>
            </div>
          )}
          {formattedResult && (
            <div>
              <div className="mb-1 text-[10px] font-semibold uppercase tracking-wide text-emerald-600 dark:text-emerald-400">
                出参 (Result)
              </div>
              <pre className="font-mono-num max-h-48 overflow-auto rounded-lg bg-emerald-500/5 p-2 text-[11px] text-emerald-700 dark:text-emerald-300">
                {formattedResult}
              </pre>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

function ResearchCitationsFold({ citations }: { citations: CitationSourceItem[] }) {
  const [open, setOpen] = useState(false);
  const [copiedId, setCopiedId] = useState<string | null>(null);

  const handleCopyRef = (item: CitationSourceItem) => {
    const mdRef = item.url ? `[${item.title}](${item.url})` : `[来源: ${item.title}]`;
    void navigator.clipboard.writeText(mdRef).then(() => {
      setCopiedId(item.id);
      window.setTimeout(() => {
        setCopiedId((curr) => (curr === item.id ? null : curr));
      }, 1600);
    });
  };

  return (
    <div className="mt-3 rounded-xl border border-emerald-500/25 bg-emerald-500/5 text-xs">
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        className="flex w-full flex-wrap items-center justify-between gap-2 px-3 py-2 text-left text-emerald-800 transition hover:bg-emerald-500/10 dark:text-emerald-200"
      >
        <span className="inline-flex items-center gap-1.5 font-medium">
          {open ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
          <BookOpen className="h-3.5 w-3.5 text-emerald-600 dark:text-emerald-400" />
          <span>引用来源</span>
          <span className="font-mono-num rounded-full bg-emerald-500/15 px-1.5 py-0.5 text-[10px] font-semibold">
            {citations.length}
          </span>
        </span>
        <div className="flex flex-wrap items-center gap-1">
          {citations.slice(0, 3).map((c, idx) => (
            <span
              key={c.id}
              className="max-w-32 truncate rounded-full border border-emerald-500/25 bg-[var(--bg-surface)] px-2 py-0.5 text-[10px] text-[var(--text-secondary)]"
            >
              [{idx + 1}] {c.title}
            </span>
          ))}
          {citations.length > 3 && (
            <span className="font-mono-num text-[10px] text-[var(--text-muted)]">
              +{citations.length - 3}
            </span>
          )}
        </div>
      </button>

      {open && (
        <div className="space-y-1.5 border-t border-emerald-500/20 p-2.5">
          {citations.map((src, idx) => (
            <div
              key={src.id}
              className="flex items-start justify-between gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5"
            >
              <div className="min-w-0 flex-1">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="font-mono-num inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-emerald-500/15 px-1 text-[10px] font-semibold text-emerald-700 dark:text-emerald-300">
                    {idx + 1}
                  </span>
                  {src.url ? (
                    <a
                      href={src.url}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="inline-flex items-center gap-1 truncate font-medium text-[var(--brand)] hover:underline"
                    >
                      <span className="truncate">{src.title}</span>
                      <ExternalLink className="h-3 w-3 shrink-0" />
                    </a>
                  ) : (
                    <span className="truncate font-medium text-[var(--text-primary)]">
                      {src.title}
                    </span>
                  )}
                  {src.domain && (
                    <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                      {src.domain}
                    </span>
                  )}
                  {src.count > 1 && (
                    <span className="font-mono-num text-[10px] text-[var(--text-muted)]">
                      引用 {src.count} 次
                    </span>
                  )}
                </div>
                {src.snippet && (
                  <p className="mt-1 line-clamp-2 text-[11px] leading-relaxed text-[var(--text-muted)]">
                    {src.snippet}
                  </p>
                )}
              </div>
              <button
                type="button"
                onClick={() => handleCopyRef(src)}
                className="shrink-0 rounded-md p-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                title="复制引用标记"
              >
                {copiedId === src.id ? (
                  <Check className="h-3.5 w-3.5 text-emerald-500" />
                ) : (
                  <Copy className="h-3.5 w-3.5" />
                )}
              </button>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
