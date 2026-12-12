import { useEffect, useRef, useState } from 'react';
import {
  ArrowDownToLine,
  Brain,
  Check,
  ChevronDown,
  ChevronRight,
  Copy,
  Loader2,
  MessageSquareText,
  Quote,
  Send,
  Square,
  Trash2,
  Wrench,
  X,
} from 'lucide-react';
import { streamAguiRun } from '../api/agui';
import { MarkdownView } from './MarkdownView';
import { useToast } from './ToastProvider';
import { formatAguiExecutionError } from '../utils/llmErrorFormatting';
import {
  buildSidecarPromptWithQuote,
  buildSidecarSessionId,
} from '../utils/researchAdvancedHelpers';
import { buildAguiForwardedProps } from '../utils/researchPreferences';
import type {
  AgentSessionMode,
  ChatTimelineMessage,
  ChatToolCall,
  KnowledgeScopeSelection,
  ReasoningEffort,
  SidecarQuoteContext,
  ToolApprovalMode,
} from '../types/waker';

export interface SidecarChatDrawerProps {
  open: boolean;
  threadId: string;
  employeeId: string;
  projectId?: string;
  mode: AgentSessionMode;
  modelName?: string;
  reasoningEffort: ReasoningEffort;
  approvalMode: ToolApprovalMode;
  thinkingEnabled: boolean;
  knowledgeScope: KnowledgeScopeSelection;
  quote: SidecarQuoteContext | null;
  onClearQuote: () => void;
  onInsertConclusion: (conclusion: string) => void;
  onClose: () => void;
}

interface ThreadSidecarStore {
  sessionId: string;
  messages: ChatTimelineMessage[];
}

export function SidecarChatDrawer({
  open,
  threadId,
  employeeId,
  projectId,
  mode,
  modelName,
  reasoningEffort,
  approvalMode,
  thinkingEnabled,
  knowledgeScope,
  quote,
  onClearQuote,
  onInsertConclusion,
  onClose,
}: SidecarChatDrawerProps) {
  const { notify } = useToast();

  // 按主 threadId 隔离保存每个会话的侧边对话记录与独立 sidecar sessionId
  const [storeByThread, setStoreByThread] = useState<Record<string, ThreadSidecarStore>>({});
  const [input, setInput] = useState('');
  const [streaming, setStreaming] = useState(false);
  const [copiedId, setCopiedId] = useState<string | null>(null);
  const [liveReply, setLiveReply] = useState<{
    text: string;
    reasoning: string;
    toolCalls: ChatToolCall[];
  } | null>(null);

  const abortRef = useRef<AbortController | null>(null);
  const bottomRef = useRef<HTMLDivElement | null>(null);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);

  const currentStore: ThreadSidecarStore = storeByThread[threadId] ?? {
    sessionId: buildSidecarSessionId(threadId, 's1'),
    messages: [],
  };

  useEffect(() => {
    if (!threadId) return;
    setStoreByThread((prev) => {
      if (prev[threadId]) return prev;
      return {
        ...prev,
        [threadId]: {
          sessionId: buildSidecarSessionId(threadId),
          messages: [],
        },
      };
    });
  }, [threadId]);

  useEffect(() => {
    if (open) {
      window.setTimeout(() => textareaRef.current?.focus(), 60);
    }
  }, [open, quote?.id]);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [currentStore.messages.length, liveReply?.text, liveReply?.reasoning]);

  useEffect(() => {
    return () => {
      abortRef.current?.abort();
    };
  }, []);

  if (!open) {
    return null;
  }

  const latestAssistantConclusion = (() => {
    for (let i = currentStore.messages.length - 1; i >= 0; i -= 1) {
      const m = currentStore.messages[i];
      if (m && m.role === 'assistant' && m.content.trim()) {
        return m.content.trim();
      }
    }
    return '';
  })();

  const appendSidecarMsg = (msg: ChatTimelineMessage) => {
    setStoreByThread((prev) => {
      const existing = prev[threadId] ?? {
        sessionId: buildSidecarSessionId(threadId),
        messages: [],
      };
      return {
        ...prev,
        [threadId]: {
          ...existing,
          messages: [...existing.messages, msg],
        },
      };
    });
  };

  const handleClearConversation = () => {
    if (streaming) {
      abortRef.current?.abort();
    }
    setStoreByThread((prev) => ({
      ...prev,
      [threadId]: {
        sessionId: buildSidecarSessionId(threadId),
        messages: [],
      },
    }));
    setLiveReply(null);
    onClearQuote();
    notify('已清空侧边对话并创建新的独立子会话');
  };

  const handleSend = async () => {
    const question = input.trim();
    if (!question || streaming) return;

    const quoteSnapshot = quote?.text?.trim() || null;
    const promptToSend = buildSidecarPromptWithQuote(question, quoteSnapshot);
    const displayContent = quoteSnapshot
      ? `> 引用片段：${quoteSnapshot.length > 140 ? `${quoteSnapshot.slice(0, 140)}…` : quoteSnapshot}\n\n${question}`
      : question;

    appendSidecarMsg({
      id: `sc-usr-${Date.now()}`,
      role: 'user',
      content: displayContent,
      ts: new Date().toISOString(),
    });
    setInput('');
    setStreaming(true);

    const controller = new AbortController();
    abortRef.current = controller;
    setLiveReply({ text: '', reasoning: '', toolCalls: [] });

    const runId = `sc-run-${Date.now().toString(36)}`;
    const forwardedProps = buildAguiForwardedProps({
      projectId,
      mode,
      modelName,
      reasoningEffort,
      approvalMode,
      thinkingEnabled,
      knowledgeScope,
    });

    let latest = { text: '', reasoning: '', toolCalls: [] as ChatToolCall[] };

    try {
      const finalState = await streamAguiRun({
        employeeId,
        threadId: currentStore.sessionId,
        runId,
        messageText: promptToSend,
        forwardedProps,
        signal: controller.signal,
        onEvent: (_ev, state) => {
          latest = {
            text: state.text,
            reasoning: state.reasoning,
            toolCalls: state.toolCalls,
          };
          setLiveReply(latest);
        },
      });

      if (finalState.error) {
        appendSidecarMsg({
          id: `sc-err-${Date.now()}`,
          role: 'system',
          content: formatAguiExecutionError(finalState.error, '侧边追问执行异常'),
          ts: new Date().toISOString(),
        });
      } else {
        appendSidecarMsg({
          id: `sc-ast-${Date.now()}`,
          role: 'assistant',
          content: finalState.text || '（侧边追问已完成，无文本返回）',
          reasoning: finalState.reasoning || undefined,
          toolCalls: finalState.toolCalls.length > 0 ? finalState.toolCalls : undefined,
          runId: finalState.runId,
          ts: new Date().toISOString(),
        });
      }
    } catch (err) {
      if ((err as Error).name === 'AbortError') {
        if (latest.text || latest.reasoning) {
          appendSidecarMsg({
            id: `sc-abort-${Date.now()}`,
            role: 'assistant',
            content: latest.text || '（已中断侧边生成）',
            reasoning: latest.reasoning || undefined,
            toolCalls: latest.toolCalls.length > 0 ? latest.toolCalls : undefined,
            ts: new Date().toISOString(),
          });
        }
      } else {
        const msg = err instanceof Error ? err.message : String(err);
        notify(`侧边追问失败：${msg}`, 'error');
        appendSidecarMsg({
          id: `sc-err-${Date.now()}`,
          role: 'system',
          content: `请求失败：${msg}`,
          ts: new Date().toISOString(),
        });
      }
    } finally {
      setLiveReply(null);
      abortRef.current = null;
      setStreaming(false);
    }
  };

  const handleCopy = async (id: string, text: string) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopiedId(id);
      notify('已复制侧边结论');
      window.setTimeout(() => setCopiedId((curr) => (curr === id ? null : curr)), 1600);
    } catch {
      notify('复制失败，请检查剪贴板权限', 'error');
    }
  };

  return (
    <aside
      aria-label="Sidecar 侧边追问对话"
      className="flex w-96 max-w-[92vw] shrink-0 flex-col border-l border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-xl"
    >
      {/* 顶栏 */}
      <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] px-3.5 py-2.5">
        <div className="min-w-0">
          <div className="flex items-center gap-1.5 text-xs font-semibold text-[var(--text-primary)]">
            <MessageSquareText className="h-4 w-4 shrink-0 text-[var(--brand)]" />
            <span>Sidecar 侧边追问</span>
            <span className="rounded bg-[var(--brand-soft)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--brand)]">
              独立上下文
            </span>
          </div>
          <div
            className="font-mono-num mt-0.5 truncate text-[10px] text-[var(--text-muted)]"
            title={currentStore.sessionId}
          >
            {currentStore.sessionId}
          </div>
        </div>
        <div className="flex shrink-0 items-center gap-1">
          {latestAssistantConclusion && (
            <button
              type="button"
              onClick={() => onInsertConclusion(latestAssistantConclusion)}
              className="inline-flex items-center gap-1 rounded-lg border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-2 py-1 text-[11px] font-medium text-[var(--brand)] transition hover:opacity-90"
              title="将最新侧边结论一键插入主对话输入框"
            >
              <ArrowDownToLine className="h-3 w-3" />
              <span>插入主框</span>
            </button>
          )}
          <button
            type="button"
            onClick={handleClearConversation}
            className="rounded-lg p-1.5 text-[var(--text-muted)] transition hover:bg-[var(--bg-subtle)] hover:text-rose-500"
            title="清空侧边对话"
          >
            <Trash2 className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            onClick={onClose}
            className="rounded-lg p-1.5 text-[var(--text-muted)] transition hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
            title="关闭侧边对话"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      </div>

      {/* 消息流 */}
      <div className="min-h-0 flex-1 overflow-y-auto px-3 py-3">
        {currentStore.messages.length === 0 && !liveReply ? (
          <div className="mt-6 rounded-xl border border-dashed border-[var(--border-strong)] bg-[var(--bg-canvas)] p-4 text-center text-xs text-[var(--text-muted)]">
            <MessageSquareText className="mx-auto mb-2 h-6 w-6 text-[var(--brand)] opacity-80" />
            <div className="font-medium text-[var(--text-secondary)]">不污染主研究脉络的独立追问</div>
            <p className="mt-1 text-[11px] leading-relaxed">
              在此针对主回复中的概念、公式、源码或划选片段展开支线探索，得出结论后可一键回填至主输入框。
            </p>
          </div>
        ) : (
          <div className="space-y-3">
            {currentStore.messages.map((m) => (
              <div
                key={m.id}
                className={`rounded-xl px-3 py-2.5 text-xs ${
                  m.role === 'user'
                    ? 'ml-5 bg-[var(--brand)] text-white'
                    : m.role === 'system'
                      ? 'border border-amber-500/30 bg-amber-500/10 text-amber-800 dark:text-amber-200'
                      : 'border border-[var(--border-subtle)] bg-[var(--bg-canvas)]'
                }`}
              >
                {m.reasoning && <SidecarFold icon="brain" title="思考过程" body={m.reasoning} />}
                {m.toolCalls && m.toolCalls.length > 0 && (
                  <div className="mb-2 flex flex-wrap gap-1">
                    {m.toolCalls.map((tc) => (
                      <span
                        key={tc.id}
                        className="font-mono-num inline-flex items-center gap-1 rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-secondary)]"
                      >
                        <Wrench className="h-2.5 w-2.5 text-[var(--brand)]" />
                        {tc.name}
                      </span>
                    ))}
                  </div>
                )}
                {m.role === 'user' ? (
                  <div className="whitespace-pre-wrap leading-relaxed">{m.content}</div>
                ) : (
                  <MarkdownView content={m.content} />
                )}

                {m.role === 'assistant' && (
                  <div className="mt-2 flex flex-wrap items-center justify-end gap-1 border-t border-[var(--border-subtle)] pt-1.5 text-[10px] text-[var(--text-muted)]">
                    <button
                      type="button"
                      onClick={() => void handleCopy(m.id, m.content)}
                      className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                    >
                      {copiedId === m.id ? (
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
                    <button
                      type="button"
                      onClick={() => onInsertConclusion(m.content)}
                      className="inline-flex items-center gap-1 rounded bg-[var(--brand-soft)] px-2 py-0.5 font-medium text-[var(--brand)] hover:opacity-90"
                    >
                      <ArrowDownToLine className="h-3 w-3" />
                      <span>一键插入主输入框</span>
                    </button>
                  </div>
                )}
              </div>
            ))}

            {liveReply && (
              <div className="rounded-xl border border-[var(--brand)]/40 bg-[var(--bg-canvas)] px-3 py-2.5 text-xs">
                {liveReply.reasoning && (
                  <SidecarFold icon="brain" title="思考中..." body={liveReply.reasoning} defaultOpen />
                )}
                {liveReply.text ? (
                  <MarkdownView content={liveReply.text} />
                ) : (
                  <div className="flex items-center gap-2 text-[var(--text-muted)]">
                    <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--brand)]" />
                    <span>侧边助手正在分析...</span>
                  </div>
                )}
              </div>
            )}
            <div ref={bottomRef} />
          </div>
        )}
      </div>

      {/* 底部输入区 + 引用片段芯片 */}
      <div className="border-t border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3">
        {quote && quote.text.trim() && (
          <div className="mb-2 rounded-xl border border-[var(--brand)]/35 bg-[var(--brand-soft)]/50 px-2.5 py-2 text-[11px]">
            <div className="flex items-center justify-between gap-2">
              <span className="inline-flex items-center gap-1 font-semibold text-[var(--brand)]">
                <Quote className="h-3 w-3" />
                <span>已引用片段</span>
              </span>
              <button
                type="button"
                onClick={onClearQuote}
                className="inline-flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] text-[var(--text-secondary)] hover:bg-[var(--bg-surface)] hover:text-rose-500"
              >
                <X className="h-3 w-3" />
                <span>清除引用</span>
              </button>
            </div>
            <div className="mt-1 line-clamp-3 whitespace-pre-wrap text-[var(--text-secondary)]">
              {quote.text}
            </div>
          </div>
        )}

        <div className="rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] p-2 focus-within:border-[var(--brand)]">
          <textarea
            ref={textareaRef}
            rows={2}
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                void handleSend();
              }
            }}
            placeholder="针对主回答或引用片段发起侧边追问（Enter 发送）..."
            className="w-full resize-none bg-transparent text-xs leading-relaxed outline-none"
          />
          <div className="mt-1.5 flex items-center justify-between gap-2">
            <span className="text-[10px] text-[var(--text-muted)]">
              独立 session · 不干扰主对话
            </span>
            {streaming ? (
              <button
                type="button"
                onClick={() => abortRef.current?.abort()}
                className="inline-flex items-center gap-1 rounded-lg bg-rose-600 px-2.5 py-1 text-[11px] font-medium text-white hover:bg-rose-700"
              >
                <Square className="h-3 w-3 fill-current" />
                <span>停止</span>
              </button>
            ) : (
              <button
                type="button"
                disabled={!input.trim()}
                onClick={() => void handleSend()}
                className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-2.5 py-1 text-[11px] font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-45"
              >
                <Send className="h-3 w-3" />
                <span>追问</span>
              </button>
            )}
          </div>
        </div>
      </div>
    </aside>
  );
}

function SidecarFold({
  title,
  body,
  defaultOpen = false,
}: {
  icon: 'brain';
  title: string;
  body: string;
  defaultOpen?: boolean;
}) {
  const [open, setOpen] = useState(defaultOpen);
  return (
    <div className="mb-2 rounded-lg border border-indigo-500/25 bg-indigo-500/5 px-2.5 py-1.5 text-[11px]">
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        className="flex w-full items-center justify-between text-indigo-700 dark:text-indigo-300"
      >
        <span className="inline-flex items-center gap-1 font-medium">
          {open ? <ChevronDown className="h-3 w-3" /> : <ChevronRight className="h-3 w-3" />}
          <Brain className="h-3 w-3" />
          <span>{title}</span>
        </span>
        <span className="font-mono-num text-[10px] opacity-70">{body.length} 字</span>
      </button>
      {open && (
        <pre className="mt-1.5 max-h-40 overflow-y-auto whitespace-pre-wrap border-t border-indigo-500/15 pt-1.5 text-[10px] text-[var(--text-secondary)]">
          {body}
        </pre>
      )}
    </div>
  );
}
