import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ChevronDown,
  ChevronRight,
  Download,
  FileText,
  FolderOpen,
  PanelRightClose,
  PanelRightOpen,
  Paperclip,
  Plus,
  Send,
  Share2,
  ShieldAlert,
  Sparkles,
  Square,
  ThumbsDown,
  ThumbsUp,
  Trash2,
  Wrench,
} from 'lucide-react';
import { streamAguiRun } from '../api/agui';
import {
  downloadAuthorizedFile,
  fetchAuthorizedText,
  openAuthorizedInNewTab,
  wakerApi,
} from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { PlatformIcon } from '../components/PlatformIcon';
import { StatusBadge, formatBytes, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';
import { formatAguiExecutionError } from '../utils/llmErrorFormatting';
import {
  deleteThreadOnServer,
  isThreadNotFoundError,
  loadLegacySharedThreads,
  loadLocalThreads,
  mergeRemoteThreads,
  saveLocalThreads,
  syncThreadToServer,
} from '../utils/threadSync';
import type {
  ChatTimelineMessage,
  ChatToolCall,
  LocalThreadItem,
} from '../types/waker';

export interface ChatLaunchDraft {
  employeeId?: string;
  sessionId?: string;
  projectId?: string;
  prompt?: string;
  initialBriefing?: string;
  nonce: number;
}

interface ChatWorkspacePageProps {
  launchDraft: ChatLaunchDraft | null;
  userScope?: string | null;
  isAuthenticated?: boolean;
}

function newThreadId(): string {
  return `thr-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
}

export function ChatWorkspacePage({
  launchDraft,
  userScope,
  isAuthenticated = true,
}: ChatWorkspacePageProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();
  const sessionReady = isAuthenticated && userScope !== null;

  const [threads, setThreads] = useState<LocalThreadItem[]>(() => loadLocalThreads(userScope));
  const threadsRef = useRef<LocalThreadItem[]>(threads);
  threadsRef.current = threads;

  const [activeThreadId, setActiveThreadId] = useState<string>(() => {
    const existing = loadLocalThreads(userScope);
    return existing[0]?.threadId || newThreadId();
  });
  const [selectedEmpId, setSelectedEmpId] = useState('general-assistant');
  const [selectedProjectId, setSelectedProjectId] = useState<string>(() => {
    const existing = loadLocalThreads(userScope);
    return existing[0]?.projectId || '';
  });
  const [execMode, setExecMode] = useState<'agui' | 'hitl'>('agui');
  const [input, setInput] = useState('');
  const [polishing, setPolishing] = useState(false);
  const [streaming, setStreaming] = useState(false);
  const [liveAssistant, setLiveAssistant] = useState<{
    text: string;
    reasoning: string;
    toolCalls: ChatToolCall[];
    runId: string;
  } | null>(null);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [shareUrl, setShareUrl] = useState('');
  const [editingArtifact, setEditingArtifact] = useState<{
    path: string;
    content: string;
  } | null>(null);

  const abortRef = useRef<AbortController | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const bottomRef = useRef<HTMLDivElement | null>(null);

  const { data: employees = [] } = useQuery({
    queryKey: ['employees', 'enabled'],
    queryFn: () => wakerApi.listEmployees({ enabled: true }),
    enabled: sessionReady,
  });

  const { data: projects = [], isSuccess: projectsLoaded } = useQuery({
    queryKey: ['projects', 'active'],
    queryFn: () => wakerApi.listProjects('active'),
    enabled: sessionReady,
  });

  const activeThread = useMemo(
    () => threads.find((t) => t.threadId === activeThreadId),
    [threads, activeThreadId],
  );

  const effectiveEmpId = activeThread?.employeeId || selectedEmpId || employees[0]?.employee_id || 'general-assistant';
  const rawProjectId = activeThread ? activeThread.projectId || '' : selectedProjectId;
  const effectiveProjectId = useMemo(() => {
    if (!rawProjectId) return '';
    if (projectsLoaded && !projects.some((p) => p.id === rawProjectId)) {
      return '';
    }
    return rawProjectId;
  }, [projects, projectsLoaded, rawProjectId]);

  const { data: threadUploads = [], refetch: refetchUploads } = useQuery({
    queryKey: ['thread-uploads', activeThreadId],
    queryFn: () => wakerApi.listThreadUploads(activeThreadId),
    enabled: sessionReady && drawerOpen && Boolean(activeThreadId),
    retry: false,
  });

  const { data: threadArtifacts = [], refetch: refetchArtifacts } = useQuery({
    queryKey: ['thread-artifacts', activeThreadId],
    queryFn: () => wakerApi.listThreadArtifacts(activeThreadId),
    enabled: sessionReady && drawerOpen && Boolean(activeThreadId),
    retry: false,
  });

  const { data: sessionApprovals = [], refetch: refetchSessionApprovals } = useQuery({
    queryKey: ['session-approvals', activeThreadId],
    queryFn: () => wakerApi.listSessionApprovals(activeThreadId),
    enabled: sessionReady && Boolean(activeThreadId) && (drawerOpen || execMode === 'hitl'),
    retry: false,
  });

  useEffect(() => {
    saveLocalThreads(threads, 60, userScope);
  }, [threads, userScope]);

  // 挂载时自动拉取后端持久化线程列表并与当前用户作用域本地缓存合并去重（失败优雅降级）
  useEffect(() => {
    if (!sessionReady) return;
    let cancelled = false;
    void wakerApi
      .listThreads({ limit: 100 })
      .then((remote) => {
        if (cancelled || remote.length === 0) return;
        const legacyFallbackThreads = loadLegacySharedThreads();
        setThreads((prev) =>
          mergeRemoteThreads(prev, remote, { legacyFallbackThreads }),
        );
      })
      .catch(() => {
        // 离线或未登录时保留本地线程
      });
    return () => {
      cancelled = true;
    };
  }, [sessionReady]);

  // 打开或切换线程时，从后端 AgentStateStore 同步完整历史消息：
  // 解决钉钉/飞书/微信机器人同步的会话在本地只缓存了部分消息（或为空）导致聊天记录缺失的问题。
  useEffect(() => {
    if (!sessionReady || !activeThreadId || streaming) return;
    let cancelled = false;
    void wakerApi
      .getThreadMessages(activeThreadId)
      .then((res) => {
        if (cancelled) return;
        const remoteMsgs = res.messages ?? [];
        if (remoteMsgs.length === 0) return;
        setThreads((prev) => {
          const idx = prev.findIndex((t) => t.threadId === activeThreadId);
          if (idx < 0) return prev;
          const existing = prev[idx];
          const isChannelThread =
            Boolean(existing.channelType) || existing.source === 'channel';
          if (
            !isChannelThread &&
            existing.messages.length >= remoteMsgs.length
          ) {
            return prev;
          }
          if (
            isChannelThread &&
            existing.messages.length === remoteMsgs.length &&
            existing.messages[existing.messages.length - 1]?.content ===
              remoteMsgs[remoteMsgs.length - 1]?.content
          ) {
            return prev;
          }
          const mapped: ChatTimelineMessage[] = remoteMsgs.map((m) => ({
            id: m.id,
            role: m.role,
            content: m.content,
            ts: existing.updatedAt || new Date().toISOString(),
          }));
          const next = [...prev];
          next[idx] = {
            ...existing,
            messages: mapped,
          };
          return next;
        });
      })
      .catch((err) => {
        if (!cancelled && isThreadNotFoundError(err)) {
          setThreads((prev) => {
            const next = prev.filter((t) => t.threadId !== activeThreadId);
            setActiveThreadId((curr) =>
              curr === activeThreadId ? next[0]?.threadId || newThreadId() : curr,
            );
            return next;
          });
        }
      });
    return () => {
      cancelled = true;
    };
  }, [sessionReady, activeThreadId, activeThread?.channelType, activeThread?.source, streaming]);

  useEffect(() => {
    if (!launchDraft) return;
    const tid = launchDraft.sessionId || newThreadId();
    const empId = launchDraft.employeeId || selectedEmpId || 'general-assistant';
    setSelectedEmpId(empId);
    setSelectedProjectId(launchDraft.projectId || '');
    setActiveThreadId(tid);
    if (launchDraft.prompt) {
      setInput(launchDraft.prompt);
    }
    const existing = threadsRef.current.find((t) => t.threadId === tid);
    if (existing) {
      if (launchDraft.projectId && existing.projectId !== launchDraft.projectId) {
        const nextItem: LocalThreadItem = {
          ...existing,
          projectId: launchDraft.projectId,
          updatedAt: new Date().toISOString(),
        };
        setThreads((prev) => prev.map((t) => (t.threadId === tid ? nextItem : t)));
        void syncThreadToServer(nextItem, { includeProjectId: true });
      }
      return;
    }
    const initialMsgs: ChatTimelineMessage[] = launchDraft.initialBriefing
      ? [
          {
            id: `brief-${Date.now()}`,
            role: 'assistant',
            content: launchDraft.initialBriefing,
            ts: new Date().toISOString(),
          },
        ]
      : [];
    const created: LocalThreadItem = {
      threadId: tid,
      title: launchDraft.sessionId ? `唤醒会话 ${tid.slice(0, 10)}` : '新协作会话',
      employeeId: empId,
      projectId: launchDraft.projectId,
      lastMessagePreview: launchDraft.initialBriefing?.slice(0, 160),
      updatedAt: new Date().toISOString(),
      messages: initialMsgs,
    };
    setThreads((prev) => (prev.some((t) => t.threadId === tid) ? prev : [created, ...prev]));
    void syncThreadToServer(created, { includeProjectId: true });
  }, [launchDraft]);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [activeThread?.messages.length, liveAssistant?.text]);

  const upsertThreadMessage = (
    tid: string,
    empId: string,
    msg: ChatTimelineMessage,
    titleHint?: string,
  ) => {
    const now = new Date().toISOString();
    const preview = (msg.content || '').replace(/\s+/g, ' ').trim().slice(0, 160);
    const existing = threadsRef.current.find((t) => t.threadId === tid);
    const nextItem: LocalThreadItem = existing
      ? {
          ...existing,
          employeeId: empId,
          title:
            (existing.title === '新协作会话' || existing.title === '新研究对话') && titleHint
              ? titleHint.slice(0, 28)
              : existing.title,
          lastMessagePreview: preview || existing.lastMessagePreview,
          updatedAt: now,
          messages: [...existing.messages, msg],
        }
      : {
          threadId: tid,
          title: titleHint ? titleHint.slice(0, 28) : '新协作会话',
          employeeId: empId,
          projectId: effectiveProjectId || undefined,
          lastMessagePreview: preview || undefined,
          updatedAt: now,
          messages: [msg],
        };

    setThreads((prev) => {
      const idx = prev.findIndex((t) => t.threadId === tid);
      if (idx === -1) {
        return [nextItem, ...prev];
      }
      const updated = [...prev];
      updated[idx] = {
        ...updated[idx],
        employeeId: nextItem.employeeId,
        title: nextItem.title,
        lastMessagePreview: nextItem.lastMessagePreview,
        updatedAt: now,
        messages: [...updated[idx].messages, msg],
      };
      return updated;
    });
    void syncThreadToServer(nextItem, { includeProjectId: true });
  };

  const handleNewThread = () => {
    const tid = newThreadId();
    const empId = selectedEmpId || employees[0]?.employee_id || 'general-assistant';
    const item: LocalThreadItem = {
      threadId: tid,
      title: '新协作会话',
      employeeId: empId,
      projectId: selectedProjectId || undefined,
      updatedAt: new Date().toISOString(),
      messages: [],
    };
    setThreads((prev) => [item, ...prev]);
    setActiveThreadId(tid);
    setShareUrl('');
    void syncThreadToServer(item, { includeProjectId: true });
  };

  const handleDeleteThread = (tid: string) => {
    setThreads((prev) => {
      const next = prev.filter((t) => t.threadId !== tid);
      if (activeThreadId === tid) {
        setActiveThreadId(next[0]?.threadId || newThreadId());
      }
      return next;
    });
    void deleteThreadOnServer(tid);
  };

  const handlePolish = async () => {
    if (!input.trim() || polishing) return;
    setPolishing(true);
    try {
      const res = await wakerApi.polishInput({
        text: input.trim(),
        language: 'zh-CN',
      });
      setInput(res.polished || input);
      notify(res.changed ? '已完成提示词润色' : '提示词已很清晰');
    } catch (err) {
      notify(err instanceof Error ? err.message : '润色失败', 'error');
    } finally {
      setPolishing(false);
    }
  };

  const handleSend = async () => {
    const content = input.trim();
    if (!content || streaming) return;

    let tid = activeThreadId || newThreadId();
    const empId = effectiveEmpId;
    const runId = `run-${Date.now().toString(36)}`;
    const userMsg: ChatTimelineMessage = {
      id: `usr-${Date.now()}`,
      role: 'user',
      content,
      ts: new Date().toISOString(),
    };

    setInput('');
    upsertThreadMessage(tid, empId, userMsg, content);

    const replaceInvalidThread = (invalidTid: string): string => {
      const freshTid = newThreadId();
      const nowIso = new Date().toISOString();
      const freshItem: LocalThreadItem = {
        threadId: freshTid,
        title: content.slice(0, 28) || '新协作会话',
        employeeId: empId,
        projectId: effectiveProjectId || undefined,
        lastMessagePreview: content.slice(0, 160),
        updatedAt: nowIso,
        messages: [userMsg],
      };
      setThreads((prev) => [
        freshItem,
        ...prev.filter((t) => t.threadId !== invalidTid && t.threadId !== freshTid),
      ]);
      setActiveThreadId(freshTid);
      void syncThreadToServer(freshItem, { includeProjectId: true });
      return freshTid;
    };

    setStreaming(true);
    if (execMode === 'agui') {
      const controller = new AbortController();
      abortRef.current = controller;
      setLiveAssistant({ text: '', reasoning: '', toolCalls: [], runId });
      try {
        let finalState = await streamAguiRun({
          employeeId: empId,
          threadId: tid,
          runId,
          messageText: content,
          forwardedProps: effectiveProjectId ? { projectId: effectiveProjectId } : undefined,
          signal: controller.signal,
          onEvent: (_ev, state) => {
            setLiveAssistant({
              text: state.text,
              reasoning: state.reasoning,
              toolCalls: state.toolCalls,
              runId: state.runId,
            });
          },
        });
        if (finalState.error && isThreadNotFoundError(finalState.error)) {
          tid = replaceInvalidThread(tid);
          const retryRunId = `run-${Date.now().toString(36)}`;
          finalState = await streamAguiRun({
            employeeId: empId,
            threadId: tid,
            runId: retryRunId,
            messageText: content,
            forwardedProps: effectiveProjectId ? { projectId: effectiveProjectId } : undefined,
            signal: controller.signal,
            onEvent: (_ev, state) => {
              setLiveAssistant({
                text: state.text,
                reasoning: state.reasoning,
                toolCalls: state.toolCalls,
                runId: state.runId,
              });
            },
          });
        }
        if (finalState.error) {
          upsertThreadMessage(tid, empId, {
            id: `err-${Date.now()}`,
            role: 'system',
            content: formatAguiExecutionError(finalState.error),
            runId: finalState.runId,
            ts: new Date().toISOString(),
          });
        } else {
          upsertThreadMessage(tid, empId, {
            id: `ast-${Date.now()}`,
            role: 'assistant',
            content: finalState.text || '（执行完成，无文本返回）',
            reasoning: finalState.reasoning || undefined,
            toolCalls: finalState.toolCalls.length > 0 ? finalState.toolCalls : undefined,
            runId: finalState.runId,
            ts: new Date().toISOString(),
          });
        }
      } catch (err) {
        if ((err as Error).name === 'AbortError') {
          upsertThreadMessage(tid, empId, {
            id: `abort-${Date.now()}`,
            role: 'system',
            content: '已手动中断本次流式输出。',
            ts: new Date().toISOString(),
          });
        } else {
          notify(err instanceof Error ? err.message : 'AG-UI 对话失败', 'error');
          upsertThreadMessage(tid, empId, {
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
        void refetchArtifacts();
        void refetchSessionApprovals();
      }
    } else {
      // HITL 守护模式：调用 /api/approvals/execute
      try {
        const outcome = await wakerApi.executeWithHitl({
          employee_id: empId,
          session_id: tid,
          prompt: content,
        });
        if (outcome.status === 'approval_required') {
          upsertThreadMessage(tid, empId, {
            id: `hitl-${Date.now()}`,
            role: 'assistant',
            content:
              outcome.reply_text ||
              `检测到高危工具调用，已挂起等待人类审批（共 ${outcome.pending_approvals.length} 项）。`,
            runId: outcome.run_id,
            pendingApprovals: outcome.pending_approvals,
            ts: new Date().toISOString(),
          });
          notify('高危操作已拦截，请审批后继续', 'info');
          void queryClient.invalidateQueries({ queryKey: ['approvals'] });
        } else {
          upsertThreadMessage(tid, empId, {
            id: `ast-${Date.now()}`,
            role: 'assistant',
            content: outcome.reply_text || '（执行完成）',
            runId: outcome.run_id,
            ts: new Date().toISOString(),
          });
        }
      } catch (err) {
        notify(err instanceof Error ? err.message : 'HITL 执行失败', 'error');
      } finally {
        setStreaming(false);
        void refetchSessionApprovals();
      }
    }
  };

  const handleInlineDecision = async (approvalId: string, approve: boolean) => {
    try {
      const outcome = approve
        ? await wakerApi.approveToolCall(approvalId, '在对话台就地批准')
        : await wakerApi.rejectToolCall(approvalId, '在对话台拒绝');
      notify(approve ? '已批准并恢复推理' : '已拒绝该高危调用');
      upsertThreadMessage(activeThreadId, effectiveEmpId, {
        id: `resumed-${Date.now()}`,
        role: 'assistant',
        content:
          outcome.reply_text ||
          (approve ? '工具已批准执行并完成推理。' : '已安全拒绝该工具调用。'),
        pendingApprovals: outcome.pending_approvals,
        runId: outcome.run_id,
        ts: new Date().toISOString(),
      });
      void queryClient.invalidateQueries({ queryKey: ['approvals'] });
      void refetchSessionApprovals();
    } catch (err) {
      notify(err instanceof Error ? err.message : '审批失败', 'error');
    }
  };

  const handleUploadFile = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file || !activeThreadId) return;
    try {
      await wakerApi.uploadThreadFile(activeThreadId, file);
      notify(`已上传文件到线程工作区：${file.name}`);
      setDrawerOpen(true);
      void refetchUploads();
    } catch (err) {
      notify(err instanceof Error ? err.message : '上传失败', 'error');
    } finally {
      e.target.value = '';
    }
  };

  const handleShareThread = async () => {
    try {
      const share = await wakerApi.createThreadShare(activeThreadId);
      const url = `${window.location.origin}/api/shares/${share.share_token}`;
      setShareUrl(url);
      void navigator.clipboard.writeText(url);
      notify('只读快照分享链接已创建并复制');
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建分享失败', 'error');
    }
  };

  const handleFeedback = async (msgId: string, runId: string | undefined, rating: number) => {
    if (!runId) return;
    try {
      await wakerApi.upsertRunFeedback(activeThreadId, runId, rating);
      setThreads((prev) =>
        prev.map((t) =>
          t.threadId !== activeThreadId
            ? t
            : {
                ...t,
                messages: t.messages.map((m) =>
                  m.id === msgId ? { ...m, feedbackRating: rating } : m,
                ),
              },
        ),
      );
      notify(rating > 0 ? '感谢认可！' : '已记录负面反馈');
    } catch (err) {
      notify(err instanceof Error ? err.message : '提交反馈失败', 'error');
    }
  };

  const handleSaveArtifact = async () => {
    if (!editingArtifact) return;
    try {
      await wakerApi.updateThreadArtifact(
        activeThreadId,
        editingArtifact.path,
        editingArtifact.content,
      );
      notify(`产物已保存：${editingArtifact.path}`);
      setEditingArtifact(null);
      void refetchArtifacts();
    } catch (err) {
      notify(err instanceof Error ? err.message : '保存产物失败', 'error');
    }
  };

  const handleDownloadArchive = async () => {
    const url = `/api/threads/${encodeURIComponent(activeThreadId)}/artifacts/archive`;
    try {
      await downloadAuthorizedFile(url, `${activeThreadId}-artifacts.zip`);
    } catch (err) {
      notify(err instanceof Error ? err.message : '打包下载产物失败', 'error');
    }
  };

  const handleOpenArtifact = async (url: string) => {
    try {
      await openAuthorizedInNewTab(url);
    } catch (err) {
      notify(err instanceof Error ? err.message : '打开产物失败', 'error');
    }
  };

  const handleEditArtifact = async (path: string, url: string) => {
    try {
      const txt = await fetchAuthorizedText(url);
      setEditingArtifact({ path, content: txt });
    } catch (err) {
      notify(err instanceof Error ? err.message : '读取产物内容失败', 'error');
    }
  };

  const messages = activeThread?.messages ?? [];

  return (
    <div className="flex h-full min-h-0">
      {/* 左侧线程列表 */}
      <aside className="hidden w-64 shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--bg-surface)] md:flex">
        <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-3.5 py-3">
          <span className="text-xs font-semibold">会话线程 ({threads.length})</span>
          <button
            type="button"
            onClick={handleNewThread}
            className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand-soft)] px-2 py-1 text-[11px] font-medium text-[var(--brand)] hover:opacity-90"
          >
            <Plus className="h-3.5 w-3.5" />
            新会话
          </button>
        </div>
        <div className="flex-1 space-y-1 overflow-y-auto p-2">
          {threads.length === 0 ? (
            <div className="p-3 text-xs text-[var(--text-muted)]">
              发送首条消息即可自动建立线程与断点续跑记忆。
            </div>
          ) : (
            threads.map((t) => {
              const active = t.threadId === activeThreadId;
              return (
                <div
                  key={t.threadId}
                  className={`group flex items-center justify-between rounded-xl px-2.5 py-2 text-xs transition ${
                    active
                      ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                      : 'hover:bg-[var(--bg-subtle)]'
                  }`}
                >
                  <button
                    type="button"
                    onClick={() => {
                      setActiveThreadId(t.threadId);
                      setSelectedEmpId(t.employeeId);
                      setSelectedProjectId(t.projectId || '');
                      setShareUrl('');
                    }}
                    className="min-w-0 flex-1 text-left"
                  >
                    <div className="flex items-center gap-1.5">
                      {t.channelType && (
                        <PlatformIcon platform={t.channelType} size={14} />
                      )}
                      <div className="truncate font-medium">{t.title}</div>
                    </div>
                    <div className="font-mono-num truncate text-[10px] text-[var(--text-muted)]">
                      {t.employeeId} · {t.messages.length} 条
                    </div>
                  </button>
                  <button
                    type="button"
                    onClick={() => handleDeleteThread(t.threadId)}
                    className="rounded p-1 opacity-0 transition group-hover:opacity-100 hover:bg-rose-500/10 hover:text-rose-600"
                    title="移除本地记录"
                  >
                    <Trash2 className="h-3 w-3" />
                  </button>
                </div>
              );
            })
          )}
        </div>
      </aside>

      {/* 中间对话区 */}
      <div className="flex min-w-0 flex-1 flex-col bg-[var(--bg-canvas)]">
        {/* 顶栏控制条 */}
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface)] px-4 py-2.5 text-xs">
          <div className="flex flex-wrap items-center gap-2">
            <label className="text-[var(--text-muted)]">数字员工:</label>
            <select
              value={effectiveEmpId}
              onChange={(e) => {
                const nextEmp = e.target.value;
                setSelectedEmpId(nextEmp);
                const now = new Date().toISOString();
                const current = threadsRef.current.find((t) => t.threadId === activeThreadId);
                setThreads((prev) =>
                  prev.map((t) =>
                    t.threadId === activeThreadId
                      ? { ...t, employeeId: nextEmp, updatedAt: now }
                      : t,
                  ),
                );
                if (current) {
                  void syncThreadToServer(
                    { ...current, employeeId: nextEmp, updatedAt: now },
                    { includeProjectId: true },
                  );
                }
              }}
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-xs font-medium outline-none focus:border-[var(--brand)]"
            >
              {employees.map((emp) => (
                <option key={emp.employee_id} value={emp.employee_id}>
                  {emp.name} ({emp.employee_id})
                </option>
              ))}
            </select>

            <label className="text-[var(--text-muted)]">关联项目:</label>
            <select
              value={effectiveProjectId}
              onChange={(e) => {
                const nextProj = e.target.value;
                setSelectedProjectId(nextProj);
                const now = new Date().toISOString();
                const current = threadsRef.current.find((t) => t.threadId === activeThreadId);
                setThreads((prev) =>
                  prev.map((t) =>
                    t.threadId === activeThreadId
                      ? { ...t, projectId: nextProj || undefined, updatedAt: now }
                      : t,
                  ),
                );
                if (current) {
                  void syncThreadToServer(
                    { ...current, projectId: nextProj || undefined, updatedAt: now },
                    { includeProjectId: true },
                  );
                }
              }}
              className="max-w-44 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-xs outline-none focus:border-[var(--brand)]"
              title="选择关联项目以自动注入项目指令、书架文档摘要与项目记忆"
            >
              <option value="">不关联项目</option>
              {projects.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name}
                </option>
              ))}
            </select>

            <div className="flex rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-0.5 text-[11px]">
              <button
                type="button"
                onClick={() => setExecMode('agui')}
                className={`rounded-md px-2 py-0.5 font-medium ${
                  execMode === 'agui'
                    ? 'bg-[var(--brand)] text-white'
                    : 'text-[var(--text-muted)]'
                }`}
              >
                AG-UI SSE 流式
              </button>
              <button
                type="button"
                onClick={() => setExecMode('hitl')}
                className={`rounded-md px-2 py-0.5 font-medium ${
                  execMode === 'hitl'
                    ? 'bg-amber-500 text-white'
                    : 'text-[var(--text-muted)]'
                }`}
              >
                HITL 守护模式
              </button>
            </div>
            <span className="font-mono-num hidden text-[10px] text-[var(--text-muted)] lg:inline">
              session: {activeThreadId}
            </span>
          </div>

          <div className="flex items-center gap-1.5">
            <button
              type="button"
              onClick={() => void handleShareThread()}
              className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
              title="生成只读线程快照分享链接"
            >
              <Share2 className="h-3.5 w-3.5" />
              <span className="hidden sm:inline">分享快照</span>
            </button>
            <button
              type="button"
              onClick={() => setDrawerOpen((v) => !v)}
              className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
            >
              {drawerOpen ? (
                <PanelRightClose className="h-3.5 w-3.5" />
              ) : (
                <PanelRightOpen className="h-3.5 w-3.5" />
              )}
              <span className="hidden sm:inline">工作区产物</span>
            </button>
          </div>
        </div>

        {shareUrl && (
          <div className="flex items-center justify-between border-b border-[var(--brand)]/25 bg-[var(--brand-soft)] px-4 py-1.5 text-xs">
            <span className="truncate">
              分享链接已生成：<code className="font-mono-num">{shareUrl}</code>
            </span>
            <button
              type="button"
              onClick={() => setShareUrl('')}
              className="text-[var(--text-muted)] hover:underline"
            >
              收起
            </button>
          </div>
        )}

        {/* 消息流 */}
        <div className="min-h-0 flex-1 space-y-4 overflow-y-auto p-5">
          {messages.length === 0 && !liveAssistant && (
            <div className="mx-auto mt-12 max-w-lg rounded-2xl border border-dashed border-[var(--border-strong)] bg-[var(--bg-surface)] p-6 text-center">
              <div className="text-sm font-semibold">与 {effectiveEmpId} 开始协同</div>
              <p className="mt-1.5 text-xs text-[var(--text-muted)]">
                支持 AgentScope AG-UI 实时 SSE 流式推理、工具调用追踪、文件上传挂载、高危工具 HITL 挂起审批及多轮 Redis/Memory 状态断点续跑。
              </p>
            </div>
          )}

          {messages.map((m) => (
            <div
              key={m.id}
              className={`flex ${m.role === 'user' ? 'justify-end' : 'justify-start'}`}
            >
              <div
                className={`max-w-3xl rounded-2xl px-4 py-3 text-sm ${
                  m.role === 'user'
                    ? 'bg-[var(--brand)] text-white'
                    : m.role === 'system'
                      ? 'border border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
                      : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)]'
                }`}
              >
                {m.reasoning && <ReasoningFold text={m.reasoning} />}
                {m.toolCalls && m.toolCalls.length > 0 && (
                  <ToolCallsFold calls={m.toolCalls} />
                )}
                {m.role === 'user' ? (
                  <div className="whitespace-pre-wrap">{m.content}</div>
                ) : (
                  <MarkdownView content={m.content} />
                )}

                {m.pendingApprovals && m.pendingApprovals.length > 0 && (
                  <div className="mt-3 space-y-2 border-t border-[var(--border-subtle)] pt-3">
                    {m.pendingApprovals.map((ap) => (
                      <div
                        key={ap.id}
                        className="rounded-xl border border-amber-500/40 bg-amber-500/8 p-3 text-xs"
                      >
                        <div className="flex items-center justify-between gap-2">
                          <span className="inline-flex items-center gap-1.5 font-semibold">
                            <ShieldAlert className="h-3.5 w-3.5 text-amber-500" />
                            高危工具审批：{ap.tool_name}
                          </span>
                          <StatusBadge status={ap.risk_level} />
                        </div>
                        <pre className="font-mono-num mt-1.5 overflow-x-auto rounded bg-[var(--bg-canvas)] p-2 text-[11px]">
                          {JSON.stringify(ap.tool_args, null, 2)}
                        </pre>
                        {ap.status === 'pending' && (
                          <div className="mt-2 flex gap-2">
                            <button
                              type="button"
                              onClick={() => void handleInlineDecision(ap.id, true)}
                              className="rounded-lg bg-emerald-600 px-3 py-1 font-medium text-white hover:bg-emerald-700"
                            >
                              批准并恢复执行
                            </button>
                            <button
                              type="button"
                              onClick={() => void handleInlineDecision(ap.id, false)}
                              className="rounded-lg border border-rose-500/35 px-3 py-1 font-medium text-rose-600 hover:bg-rose-500/10"
                            >
                              拒绝
                            </button>
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                )}

                {m.role === 'assistant' && m.runId && (
                  <div className="mt-2 flex items-center justify-between border-t border-[var(--border-subtle)] pt-1.5 text-[11px] text-[var(--text-muted)]">
                    <span>{formatTime(m.ts)}</span>
                    <div className="flex items-center gap-1">
                      <button
                        type="button"
                        onClick={() => void handleFeedback(m.id, m.runId, 1)}
                        className={`rounded p-1 hover:bg-[var(--bg-subtle)] ${
                          m.feedbackRating === 1 ? 'text-emerald-600' : ''
                        }`}
                        title="赞"
                      >
                        <ThumbsUp className="h-3 w-3" />
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleFeedback(m.id, m.runId, -1)}
                        className={`rounded p-1 hover:bg-[var(--bg-subtle)] ${
                          m.feedbackRating === -1 ? 'text-rose-600' : ''
                        }`}
                        title="踩"
                      >
                        <ThumbsDown className="h-3 w-3" />
                      </button>
                    </div>
                  </div>
                )}
              </div>
            </div>
          ))}

          {liveAssistant && (
            <div className="flex justify-start">
              <div className="max-w-3xl rounded-2xl border border-[var(--brand)]/40 bg-[var(--bg-surface)] px-4 py-3 text-sm">
                {liveAssistant.reasoning && <ReasoningFold text={liveAssistant.reasoning} defaultOpen />}
                {liveAssistant.toolCalls.length > 0 && (
                  <ToolCallsFold calls={liveAssistant.toolCalls} />
                )}
                <MarkdownView
                  content={liveAssistant.text || '正在思考与调用工具中...'}
                />
              </div>
            </div>
          )}

          <div ref={bottomRef} />
        </div>

        {/* 底部输入框 */}
        <div className="border-t border-[var(--border-subtle)] bg-[var(--bg-surface)] p-3.5">
          <input
            ref={fileInputRef}
            type="file"
            className="hidden"
            onChange={(e) => void handleUploadFile(e)}
          />
          <div className="mx-auto flex max-w-4xl items-end gap-2">
            <button
              type="button"
              onClick={() => fileInputRef.current?.click()}
              className="rounded-xl border border-[var(--border-subtle)] p-2.5 text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
              title="上传附件到当前线程"
            >
              <Paperclip className="h-4 w-4" />
            </button>
            <button
              type="button"
              disabled={polishing || !input.trim()}
              onClick={() => void handlePolish()}
              className="rounded-xl border border-[var(--border-subtle)] p-2.5 text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-40"
              title="AI 润色提示词"
            >
              <Sparkles className="h-4 w-4" />
            </button>
            <textarea
              rows={2}
              value={input}
              onChange={(e) => setInput(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.shiftKey) {
                  e.preventDefault();
                  void handleSend();
                }
              }}
              placeholder={`向 ${effectiveEmpId} 下达任务（Enter 发送，Shift+Enter 换行）...`}
              className="min-h-10 flex-1 resize-none rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3.5 py-2 text-sm outline-none focus:border-[var(--brand)]"
            />
            {streaming ? (
              <button
                type="button"
                onClick={() => abortRef.current?.abort()}
                className="inline-flex h-10 items-center gap-1 rounded-xl bg-rose-600 px-4 text-xs font-medium text-white hover:bg-rose-700"
              >
                <Square className="h-3.5 w-3.5" />
                停止
              </button>
            ) : (
              <button
                type="button"
                disabled={!input.trim()}
                onClick={() => void handleSend()}
                className="inline-flex h-10 items-center gap-1.5 rounded-xl bg-[var(--brand)] px-4 text-xs font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-45"
              >
                <Send className="h-3.5 w-3.5" />
                发送
              </button>
            )}
          </div>
        </div>
      </div>

      {/* 右侧工作区与产物抽屉 */}
      {drawerOpen && (
        <aside className="w-80 shrink-0 space-y-4 overflow-y-auto border-l border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 text-xs">
          <div className="flex items-center justify-between">
            <span className="font-semibold">线程工作区与产物</span>
            <button
              type="button"
              onClick={() => void handleDownloadArchive()}
              className="inline-flex items-center gap-1 text-[var(--brand)] hover:underline"
            >
              <Download className="h-3 w-3" />
              打包下载
            </button>
          </div>

          {/* 绑定项目提示 */}
          <div className="rounded-xl bg-[var(--bg-subtle)] p-2.5">
            <div className="mb-1 flex items-center gap-1 font-medium text-[var(--text-secondary)]">
              <FolderOpen className="h-3.5 w-3.5" />
              <span>
                {effectiveProjectId
                  ? `已关联项目：${projects.find((p) => p.id === effectiveProjectId)?.name || effectiveProjectId}`
                  : `未关联项目（可用项目 ${projects.length} 个）`}
              </span>
            </div>
            <div className="text-[11px] text-[var(--text-muted)]">
              可在顶部选择关联项目自动注入上下文，或在「项目工作区」挂载项目文档。
            </div>
          </div>

          {/* 线程审批状态 */}
          {sessionApprovals.length > 0 && (
            <div className="space-y-1.5">
              <div className="font-semibold text-[var(--text-secondary)]">
                本会话审批记录 ({sessionApprovals.length})
              </div>
              {sessionApprovals.map((ap) => (
                <div
                  key={ap.id}
                  className="flex items-center justify-between rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5"
                >
                  <span className="font-mono-num truncate">{ap.tool_name}</span>
                  <StatusBadge status={ap.status} />
                </div>
              ))}
            </div>
          )}

          {/* 上传文件 */}
          <div className="space-y-1.5">
            <div className="font-semibold text-[var(--text-secondary)]">
              已上传文件 ({threadUploads.length})
            </div>
            {threadUploads.length === 0 ? (
              <div className="text-[var(--text-muted)]">暂无上传文件</div>
            ) : (
              threadUploads.map((f) => (
                <div
                  key={f.filename}
                  className="flex items-center justify-between rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5"
                >
                  <div className="min-w-0">
                    <div className="truncate font-medium">{f.filename}</div>
                    <div className="text-[10px] text-[var(--text-muted)]">
                      {formatBytes(f.size)}
                    </div>
                  </div>
                  <button
                    type="button"
                    onClick={() =>
                      void wakerApi.deleteThreadUpload(activeThreadId, f.filename).then(() => {
                        notify('文件已删除');
                        void refetchUploads();
                      })
                    }
                    className="rounded p-1 text-[var(--text-muted)] hover:text-rose-600"
                  >
                    <Trash2 className="h-3 w-3" />
                  </button>
                </div>
              ))
            )}
          </div>

          {/* 产物列表 */}
          <div className="space-y-1.5">
            <div className="font-semibold text-[var(--text-secondary)]">
              生成产物 ({threadArtifacts.length})
            </div>
            {threadArtifacts.length === 0 ? (
              <div className="text-[var(--text-muted)]">暂无生成产物</div>
            ) : (
              threadArtifacts.map((a) => (
                <div
                  key={a.path}
                  className="flex items-center justify-between rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5"
                >
                  <button
                    type="button"
                    onClick={() => void handleOpenArtifact(a.url)}
                    className="flex min-w-0 flex-1 items-center gap-1.5 text-left hover:text-[var(--brand)]"
                  >
                    <FileText className="h-3.5 w-3.5 shrink-0" />
                    <span className="truncate">{a.path}</span>
                  </button>
                  <button
                    type="button"
                    onClick={() => void handleEditArtifact(a.path, a.url)}
                    className="ml-2 text-[11px] text-[var(--brand)] hover:underline"
                  >
                    编辑
                  </button>
                </div>
              ))
            )}
          </div>

          {editingArtifact && (
            <div className="space-y-2 rounded-xl border border-[var(--brand)]/35 bg-[var(--bg-canvas)] p-3">
              <div className="font-mono-num truncate font-semibold">
                编辑：{editingArtifact.path}
              </div>
              <textarea
                rows={8}
                value={editingArtifact.content}
                onChange={(e) =>
                  setEditingArtifact({ ...editingArtifact, content: e.target.value })
                }
                className="font-mono-num w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2 text-[11px] outline-none"
              />
              <div className="flex justify-end gap-2">
                <button
                  type="button"
                  onClick={() => setEditingArtifact(null)}
                  className="rounded border border-[var(--border-subtle)] px-2.5 py-1"
                >
                  取消
                </button>
                <button
                  type="button"
                  onClick={() => void handleSaveArtifact()}
                  className="rounded bg-[var(--brand)] px-2.5 py-1 font-medium text-white"
                >
                  保存
                </button>
              </div>
            </div>
          )}
        </aside>
      )}
    </div>
  );
}

function ReasoningFold({ text, defaultOpen = false }: { text: string; defaultOpen?: boolean }) {
  const [open, setOpen] = useState(defaultOpen);
  return (
    <div className="mb-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-subtle)] px-3 py-1.5 text-xs">
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        className="flex w-full items-center gap-1.5 font-medium text-[var(--text-secondary)]"
      >
        {open ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
        <span>思考推理过程</span>
      </button>
      {open && (
        <pre className="mt-1.5 whitespace-pre-wrap text-[11px] leading-relaxed text-[var(--text-muted)]">
          {text}
        </pre>
      )}
    </div>
  );
}

function ToolCallsFold({ calls }: { calls: ChatToolCall[] }) {
  const [open, setOpen] = useState(false);
  return (
    <div className="mb-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 text-xs">
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        className="flex w-full items-center justify-between text-[var(--text-secondary)]"
      >
        <span className="inline-flex items-center gap-1.5 font-medium">
          <Wrench className="h-3.5 w-3.5 text-[var(--brand)]" />
          工具调用 ({calls.length})
        </span>
        {open ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
      </button>
      {open && (
        <div className="mt-2 space-y-2">
          {calls.map((tc) => (
            <div
              key={tc.id}
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2"
            >
              <div className="flex items-center justify-between">
                <span className="font-mono-num font-semibold">{tc.name}</span>
                <StatusBadge status={tc.finished ? 'completed' : 'running'} />
              </div>
              {tc.args && (
                <pre className="font-mono-num mt-1 overflow-x-auto text-[10px] text-[var(--text-muted)]">
                  参数：{tc.args}
                </pre>
              )}
              {tc.result && (
                <pre className="font-mono-num mt-1 max-h-32 overflow-auto text-[10px] text-emerald-700 dark:text-emerald-300">
                  结果：{tc.result}
                </pre>
              )}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
