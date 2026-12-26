import { useMemo, useState } from 'react';
import {
  BookOpen,
  Brain,
  Check,
  ChevronDown,
  ChevronRight,
  Copy,
  ExternalLink,
  Wrench,
} from 'lucide-react';
import { StatusBadge } from './StatusBadge';
import type { ChatToolCall } from '../types/waker';
import type { CitationSourceItem } from '../utils/tokenUsage';

export function formatStructuredPayload(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) return '';
  try {
    const parsed = JSON.parse(trimmed) as unknown;
    return JSON.stringify(parsed, null, 2);
  } catch {
    return trimmed;
  }
}

export function ResearchReasoningFold({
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

export function ResearchToolCallsFold({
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

export function ResearchCitationsFold({ citations }: { citations: CitationSourceItem[] }) {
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
