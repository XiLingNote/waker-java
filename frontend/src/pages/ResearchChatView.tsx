import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  ArrowRight,
  Brain,
  Check,
  ChevronDown,
  ChevronRight,
  Copy,
  Cpu,
  Eye,
  FileCode2,
  FileText,
  FolderKanban,
  Languages,
  Loader2,
  MessageSquarePlus,
  Paperclip,
  RotateCcw,
  Send,
  Share2,
  Sparkles,
  Square,
  ThumbsDown,
  ThumbsUp,
  Trash2,
  Undo2,
  UploadCloud,
  Wrench,
  X,
} from 'lucide-react';
import { streamAguiRun } from '../api/agui';
import { wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { StatusBadge, formatBytes, formatTime } from '../components/StatusBadge';
import { ThreadShareModal } from '../components/ThreadShareModal';
import { useToast } from '../components/ToastProvider';
import type {
  ChatTimelineMessage,
  ChatToolCall,
  InputPolishResult,
  LocalThreadItem,
  ProjectRecord,
  RunFeedbackRecord,
} from '../types/waker';

export interface ResearchChatViewProps {
  activeThreadId: string;
  activeThread?: LocalThreadItem;
  projects: ProjectRecord[];
  initialPrompt?: string;
  onConsumeInitialPrompt?: () => void;
  onUpdateThread: (
    threadId: string,
    updater: (prev: LocalThreadItem | undefined) => LocalThreadItem,
  ) => void;
  onSelectProjectForThread: (threadId: string, projectId: string) => void;
  onOpenArtifactPanel: () => void;
  onArtifactsUpdated: () => void;
  artifactCount: number;
}

const POLISH_LANGUAGES = [
  { value: 'zh-CN', label: '中文' },
  { value: 'en-US', label: 'English' },
  { value: 'auto', label: '自动保持' },
];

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

export function ResearchChatView({
  activeThreadId,
  activeThread,
  projects,
  initialPrompt,
  onConsumeInitialPrompt,
  onUpdateThread,
  onSelectProjectForThread,
  onOpenArtifactPanel,
  onArtifactsUpdated,
  artifactCount,
}: ResearchChatViewProps) {
  const { notify } = useToast();

  const [selectedEmpId, setSelectedEmpId] = useState('general-assistant');
  const [selectedModelName, setSelectedModelName] = useState<string>('');
  const [thinkingEnabled, setThinkingEnabled] = useState<boolean>(true);
  const [input, setInput] = useState('');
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
  } | null>(null);

  // 后端反馈状态映射：runId -> RunFeedbackRecord | null
  const [feedbackMap, setFeedbackMap] = useState<Record<string, RunFeedbackRecord | null>>({});
  const [editingFeedbackRunId, setEditingFeedbackRunId] = useState<string | null>(null);
  const [feedbackCommentDraft, setFeedbackCommentDraft] = useState('');
  const [feedbackSubmittingRunId, setFeedbackSubmittingRunId] = useState<string | null>(null);

  const abortRef = useRef<AbortController | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const bottomRef = useRef<HTMLDivElement | null>(null);
  const fetchedFeedbackRunsRef = useRef<Set<string>>(new Set());

  const { data: employees = [] } = useQuery({
    queryKey: ['employees', 'enabled'],
    queryFn: () => wakerApi.listEmployees({ enabled: true }),
  });

  const { data: modelsData } = useQuery({
    queryKey: ['models'],
    queryFn: () => wakerApi.listModels(),
  });

  const effectiveEmpId =
    activeThread?.employeeId || selectedEmpId || employees[0]?.employee_id || 'general-assistant';
  const effectiveProjectId = activeThread?.projectId || '';

  const { data: resolvedModel, isFetching: resolvingModel } = useQuery({
    queryKey: ['models', 'resolve', selectedModelName || 'default', thinkingEnabled],
    queryFn: () =>
      wakerApi.resolveModel({
        model_name: selectedModelName || undefined,
        thinking_enabled: thinkingEnabled,
      }),
    staleTime: 30_000,
  });

  const { data: uploadLimits } = useQuery({
    queryKey: ['thread-upload-limits', activeThreadId],
    queryFn: () => wakerApi.getUploadLimits(activeThreadId),
    enabled: Boolean(activeThreadId),
    staleTime: 60_000,
  });

  const { data: threadUploads = [], refetch: refetchUploads } = useQuery({
    queryKey: ['thread-uploads', activeThreadId],
    queryFn: () => wakerApi.listThreadUploads(activeThreadId),
    enabled: Boolean(activeThreadId),
  });

  const totalUploadedSize = useMemo(
    () => threadUploads.reduce((acc, f) => acc + (f.size || 0), 0),
    [threadUploads],
  );

  // 当从外部注入初始 prompt（例如主动简报唤醒）时填充到输入框
  useEffect(() => {
    if (initialPrompt) {
      setInput(initialPrompt);
      onConsumeInitialPrompt?.();
    }
  }, [initialPrompt, onConsumeInitialPrompt]);

  // 切换线程时清空分享弹窗与润色预览
  useEffect(() => {
    setShareModalOpen(false);
    setPolishPreview(null);
    setEditingFeedbackRunId(null);
    setFeedbackCommentDraft('');
  }, [activeThreadId]);

  const messages = useMemo(() => activeThread?.messages ?? [], [activeThread?.messages]);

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
    (msg: ChatTimelineMessage, titleHint?: string) => {
      const now = new Date().toISOString();
      const preview = (msg.content || '').replace(/\s+/g, ' ').trim().slice(0, 160);
      onUpdateThread(activeThreadId, (existing) => {
        if (!existing) {
          return {
            threadId: activeThreadId,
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

  const runResearchPrompt = useCallback(
    async (promptText: string, appendUserBubble: boolean) => {
      const content = promptText.trim();
      if (!content || streaming) return;

      const runId = `run-${Date.now().toString(36)}`;
      if (appendUserBubble) {
        appendMessage(
          {
            id: `usr-${Date.now()}`,
            role: 'user',
            content,
            ts: new Date().toISOString(),
          },
          content,
        );
      }

      setStreaming(true);
      const controller = new AbortController();
      abortRef.current = controller;
      setLiveAssistant({ text: '', reasoning: '', toolCalls: [], runId });

      const forwardedProps: Record<string, unknown> = {};
      if (effectiveProjectId) {
        forwardedProps.projectId = effectiveProjectId;
      }
      if (resolvedModel?.model_name) {
        forwardedProps.modelName = resolvedModel.model_name;
      }
      if (resolvedModel) {
        forwardedProps.thinkingEnabled = resolvedModel.thinking_enabled;
      }

      let latestSnapshot = {
        text: '',
        reasoning: '',
        toolCalls: [] as ChatToolCall[],
        runId,
      };

      try {
        const finalState = await streamAguiRun({
          employeeId: effectiveEmpId,
          threadId: activeThreadId,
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
            };
            setLiveAssistant(latestSnapshot);
          },
        });

        if (finalState.error) {
          appendMessage({
            id: `err-${Date.now()}`,
            role: 'system',
            content: `执行异常：${finalState.error}`,
            runId: finalState.runId,
            ts: new Date().toISOString(),
          });
        } else {
          appendMessage({
            id: `ast-${Date.now()}`,
            role: 'assistant',
            content: finalState.text || '（研究任务执行完成，无文本返回）',
            reasoning: finalState.reasoning || undefined,
            toolCalls: finalState.toolCalls.length > 0 ? finalState.toolCalls : undefined,
            runId: finalState.runId,
            ts: new Date().toISOString(),
          });
        }
      } catch (err) {
        if ((err as Error).name === 'AbortError') {
          if (latestSnapshot.text || latestSnapshot.reasoning || latestSnapshot.toolCalls.length > 0) {
            appendMessage({
              id: `ast-abort-${Date.now()}`,
              role: 'assistant',
              content: latestSnapshot.text || '（已在生成过程中手动中断）',
              reasoning: latestSnapshot.reasoning || undefined,
              toolCalls: latestSnapshot.toolCalls.length > 0 ? latestSnapshot.toolCalls : undefined,
              runId: latestSnapshot.runId,
              ts: new Date().toISOString(),
            });
          }
          appendMessage({
            id: `abort-${Date.now()}`,
            role: 'system',
            content: '已手动中断本次流式生成，可点击下方按钮一键重试。',
            ts: new Date().toISOString(),
          });
        } else {
          notify(err instanceof Error ? err.message : '研究对话请求失败', 'error');
          appendMessage({
            id: `err-${Date.now()}`,
            role: 'system',
            content: `请求失败：${err instanceof Error ? err.message : String(err)}`,
            ts: new Date().toISOString(),
          });
        }
      } finally {
        setLiveAssistant(null);
        abortRef.current = null;
        setStreaming(false);
        onArtifactsUpdated();
      }
    },
    [
      activeThreadId,
      appendMessage,
      effectiveEmpId,
      effectiveProjectId,
      notify,
      onArtifactsUpdated,
      resolvedModel,
      streaming,
    ],
  );

  const handleSend = () => {
    const content = input.trim();
    if (!content || streaming) return;
    setInput('');
    setPolishPreview(null);
    void runResearchPrompt(content, true);
  };

  const handleAbort = () => {
    abortRef.current?.abort();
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
    if (!draft || polishing) return;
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

          {/* 模型与思考开关 */}
          <div className="flex items-center gap-1.5">
            <Cpu className="h-3.5 w-3.5 text-[var(--text-muted)]" />
            <select
              value={selectedModelName}
              onChange={(e) => setSelectedModelName(e.target.value)}
              className="max-w-44 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 text-xs outline-none focus:border-[var(--brand)]"
              title="选择研究推理模型"
            >
              <option value="">
                默认模型{modelsData?.default_model ? ` (${modelsData.default_model})` : ''}
              </option>
              {(modelsData?.models ?? []).map((m) => (
                <option key={m.name} value={m.name}>
                  {m.display_name || m.name}
                </option>
              ))}
            </select>
            <button
              type="button"
              onClick={() => setThinkingEnabled((v) => !v)}
              className={`inline-flex items-center gap-1 rounded-lg border px-2 py-1 text-[11px] font-medium transition ${
                thinkingEnabled
                  ? 'border-[var(--brand)]/40 bg-[var(--brand-soft)] text-[var(--brand)]'
                  : 'border-[var(--border-subtle)] text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]'
              }`}
              title="切换深度思考模式"
            >
              <Brain className="h-3 w-3" />
              <span>思考</span>
            </button>
          </div>
        </div>

        <div className="flex items-center gap-1.5">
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

      {/* 解析后的模型能力状态条 */}
      {resolvedModel && (
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-subtle)]/55 px-4 py-1 text-[11px] text-[var(--text-muted)]">
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-medium text-[var(--text-secondary)]">
              当前解析模型：{resolvedModel.display_name || resolvedModel.model_name}
            </span>
            <span className="font-mono-num rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px]">
              {resolvedModel.provider}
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
                {resolvedModel.thinking_enabled ? '深度思考已开启' : '支持思考（已关闭）'}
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

      {/* 消息流主体（居中 DeerFlow 沉浸阅读宽度） */}
      <div className="min-h-0 flex-1 overflow-y-auto px-4 py-6">
        <div className="mx-auto max-w-3xl space-y-5">
          {messages.length === 0 && !liveAssistant && (
            <div className="mt-10 rounded-2xl border border-dashed border-[var(--border-strong)] bg-[var(--bg-surface)] p-8 text-center">
              <div className="mx-auto mb-3 flex h-11 w-11 items-center justify-center rounded-2xl bg-[var(--brand-soft)] text-[var(--brand)]">
                <Sparkles className="h-5 w-5" />
              </div>
              <div className="text-base font-semibold tracking-tight">开启一段深度研究</div>
              <p className="mx-auto mt-1.5 max-w-md text-xs leading-relaxed text-[var(--text-muted)]">
                支持多轮深度推理、结构化工具调用追踪、拖拽/粘贴多文件作为研究素材、提示词双语对比润色以及运行级反馈沉淀。
              </p>
              <div className="mt-4 flex flex-wrap justify-center gap-2 text-xs">
                {[
                  '帮我调研当前项目的架构演进与潜在瓶颈，并整理成结构化报告',
                  '分析已上传的资料文件，提炼核心结论与待办行动清单',
                  '对比不同技术方案的优缺点，给出可落地的分阶段路线图',
                ].map((sample) => (
                  <button
                    key={sample}
                    type="button"
                    onClick={() => setInput(sample)}
                    className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 text-left text-[11px] text-[var(--text-secondary)] transition hover:border-[var(--brand)] hover:text-[var(--brand)]"
                  >
                    {sample}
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

            return (
              <div
                key={m.id}
                className={`flex ${m.role === 'user' ? 'justify-end' : 'justify-start'}`}
              >
                <div
                  className={`w-full rounded-2xl px-4 py-3.5 text-sm ${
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
                    <div className="whitespace-pre-wrap leading-relaxed">{m.content}</div>
                  ) : (
                    <MarkdownView content={m.content} />
                  )}

                  {/* 消息底部操作条 */}
                  <div
                    className={`mt-2.5 flex flex-wrap items-center justify-between gap-2 border-t pt-2 text-[11px] ${
                      m.role === 'user'
                        ? 'border-white/15 text-white/80'
                        : 'border-[var(--border-subtle)] text-[var(--text-muted)]'
                    }`}
                  >
                    <span className="font-mono-num">{formatTime(m.ts)}</span>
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

                      {!streaming && (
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
              </div>
            </div>
          )}

          <div ref={bottomRef} />
        </div>
      </div>

      {/* 底部输入区 */}
      <div className="border-t border-[var(--border-subtle)] bg-[var(--bg-surface)] px-4 py-3">
        <div className="mx-auto max-w-3xl space-y-2.5">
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

          {/* 主输入卡片 */}
          <div className="rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-canvas)] p-2.5 shadow-2xs focus-within:border-[var(--brand)]">
            <textarea
              rows={3}
              value={input}
              onChange={(e) => setInput(e.target.value)}
              onPaste={handlePaste}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.shiftKey) {
                  e.preventDefault();
                  handleSend();
                }
              }}
              placeholder="输入深度研究主题，支持拖拽或 Ctrl+V 粘贴多文件（Enter 发送，Shift+Enter 换行）..."
              className="w-full resize-none bg-transparent px-1 text-sm leading-relaxed outline-none"
            />

            <div className="mt-2 flex flex-wrap items-center justify-between gap-2 border-t border-[var(--border-subtle)] pt-2">
              <div className="flex flex-wrap items-center gap-1.5 text-xs">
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
                  <span>上传文件</span>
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
                    disabled={polishing || !input.trim()}
                    onClick={() => void handlePolish()}
                    className="inline-flex items-center gap-1 border-l border-[var(--border-subtle)] px-2 py-1 text-[11px] font-medium text-[var(--brand)] hover:bg-[var(--brand-soft)] disabled:opacity-45"
                    title="润色当前输入并对比预览"
                  >
                    {polishing ? (
                      <Loader2 className="h-3 w-3 animate-spin" />
                    ) : (
                      <Sparkles className="h-3 w-3" />
                    )}
                    <span>润色对比</span>
                  </button>
                </div>

                {/* 上传配额展示 */}
                {uploadLimits && (
                  <span
                    className="font-mono-num hidden text-[10px] text-[var(--text-muted)] sm:inline"
                    title={`最多 ${uploadLimits.max_files} 个文件，单文件上限 ${formatBytes(uploadLimits.max_file_size)}，总上限 ${formatBytes(uploadLimits.max_total_size)}`}
                  >
                    配额：{threadUploads.length}/{uploadLimits.max_files} 文件 ·{' '}
                    {formatBytes(totalUploadedSize)}/{formatBytes(uploadLimits.max_total_size)}（单文件 ≤{' '}
                    {formatBytes(uploadLimits.max_file_size)}）
                  </span>
                )}
              </div>

              <div className="flex items-center gap-1.5">
                {streaming ? (
                  <button
                    type="button"
                    onClick={handleAbort}
                    className="inline-flex items-center gap-1.5 rounded-xl bg-rose-600 px-3.5 py-1.5 text-xs font-medium text-white shadow-xs transition hover:bg-rose-700"
                  >
                    <Square className="h-3 w-3 fill-current" />
                    <span>中断生成</span>
                  </button>
                ) : (
                  <button
                    type="button"
                    disabled={!input.trim()}
                    onClick={handleSend}
                    className="inline-flex items-center gap-1.5 rounded-xl bg-[var(--brand)] px-3.5 py-1.5 text-xs font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)] disabled:opacity-45"
                  >
                    <Send className="h-3.5 w-3.5" />
                    <span>开始研究</span>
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
