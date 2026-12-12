import { useState } from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Check, Code2, Copy, ExternalLink, Eye } from 'lucide-react';
import {
  isPreviewableHtmlSnippet,
  openHtmlInSandboxedTab,
} from '../utils/htmlPreview';

interface MarkdownViewProps {
  content: string;
  className?: string;
}

function CodeBlock({ className, children }: { className?: string; children?: React.ReactNode }) {
  const [copied, setCopied] = useState(false);
  const [showPreview, setShowPreview] = useState(false);
  const raw = String(children ?? '').replace(/\n$/, '');
  const langMatch = /language-([\w-]+)/.exec(className ?? '');
  const lang = langMatch?.[1] ?? '';
  const canPreviewHtml = isPreviewableHtmlSnippet(lang, raw);

  const handleCopy = () => {
    void navigator.clipboard.writeText(raw).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 1800);
    });
  };

  return (
    <div className="my-2 overflow-hidden rounded-lg border border-[var(--border-subtle)] bg-[#0f1715] text-[#e2ece7]">
      <div className="flex items-center justify-between gap-2 border-b border-white/10 px-3 py-1.5 text-xs text-slate-400">
        <span className="font-mono-num">{lang || 'code'}</span>
        <div className="flex items-center gap-1.5">
          {canPreviewHtml && (
            <>
              <button
                type="button"
                onClick={() => setShowPreview((prev) => !prev)}
                className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-emerald-300 transition hover:bg-white/10 hover:text-emerald-200"
                title={showPreview ? '切回 HTML 源码' : '在安全沙箱中实时预览 HTML'}
              >
                {showPreview ? (
                  <>
                    <Code2 className="h-3.5 w-3.5" />
                    <span>源码</span>
                  </>
                ) : (
                  <>
                    <Eye className="h-3.5 w-3.5" />
                    <span>预览</span>
                  </>
                )}
              </button>
              <button
                type="button"
                onClick={() => openHtmlInSandboxedTab(raw, 'HTML 代码预览')}
                className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-slate-300 transition hover:bg-white/10 hover:text-white"
                title="在新标签页中安全全屏预览"
              >
                <ExternalLink className="h-3.5 w-3.5" />
                <span>新窗口</span>
              </button>
            </>
          )}
          <button
            type="button"
            onClick={handleCopy}
            className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-slate-300 transition hover:bg-white/10 hover:text-white"
          >
            {copied ? <Check className="h-3.5 w-3.5 text-emerald-400" /> : <Copy className="h-3.5 w-3.5" />}
            <span>{copied ? '已复制' : '复制'}</span>
          </button>
        </div>
      </div>
      {canPreviewHtml && showPreview ? (
        <div className="bg-white">
          <div className="border-b border-slate-200 bg-slate-50 px-3 py-1 text-[10px] text-slate-500">
            HTML 隔离沙箱预览（sandbox=&quot;allow-scripts allow-forms&quot;，不暴露鉴权 Token）
          </div>
          <iframe
            title="HTML 代码块沙箱预览"
            srcDoc={raw}
            sandbox="allow-scripts allow-forms"
            className="h-[420px] w-full border-0 bg-white"
          />
        </div>
      ) : (
        <pre className="font-mono-num overflow-x-auto p-3 text-xs leading-relaxed">
          <code>{raw}</code>
        </pre>
      )}
    </div>
  );
}

export function MarkdownView({ content, className = '' }: MarkdownViewProps) {
  return (
    <div className={`waker-markdown ${className}`}>
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        components={{
          pre({ children }) {
            return <>{children}</>;
          },
          code({ className: codeClass, children, ...props }) {
            const isBlock = Boolean(codeClass) || String(children ?? '').includes('\n');
            if (isBlock) {
              return <CodeBlock className={codeClass}>{children}</CodeBlock>;
            }
            return (
              <code className={codeClass} {...props}>
                {children}
              </code>
            );
          },
          a({ href, children }) {
            return (
              <a
                href={href}
                target="_blank"
                rel="noopener noreferrer"
                className="text-[var(--brand)] underline decoration-[var(--brand)]/40 underline-offset-2 hover:decoration-[var(--brand)]"
              >
                {children}
              </a>
            );
          },
        }}
      >
        {content}
      </ReactMarkdown>
    </div>
  );
}
