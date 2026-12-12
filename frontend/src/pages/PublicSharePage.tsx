import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  AlertTriangle,
  ArrowLeft,
  Bot,
  CalendarClock,
  Check,
  Copy,
  Download,
  ExternalLink,
  Eye,
  FileCode2,
  Loader2,
  Lock,
  MessageSquare,
  Moon,
  RefreshCw,
  Share2,
  Sun,
  User,
  Wrench,
  X,
} from 'lucide-react';
import { ApiError, wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { formatBytes, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';
import {
  openHtmlInSandboxedTab,
  prepareHtmlPreview,
} from '../utils/htmlPreview';

export function extractPublicShareToken(pathname: string, search: string): string | null {
  const pathMatch = /^\/shares?\/([^/?#]+)\/?$/i.exec((pathname || '').trim());
  if (pathMatch?.[1]) {
    try {
      const decoded = decodeURIComponent(pathMatch[1]).trim();
      if (decoded) return decoded;
    } catch {
      const raw = pathMatch[1].trim();
      if (raw) return raw;
    }
  }
  if (search) {
    try {
      const params = new URLSearchParams(search);
      const queryToken = params.get('share')?.trim();
      if (queryToken) return queryToken;
    } catch {
      // 忽略畸形查询串
    }
  }
  return null;
}

export function buildPublicShareUrl(origin: string, shareToken: string): string {
  const cleanOrigin = (origin || '').replace(/\/+$/, '');
  return `${cleanOrigin}/?share=${encodeURIComponent(shareToken.trim())}`;
}

export function buildSharedArtifactUrl(
  shareToken: string,
  artifactPath: string,
  download = false,
): string {
  const normalized = artifactPath.replace(/^\/+/, '');
  const encodedPath = normalized
    .split('/')
    .filter(Boolean)
    .map((seg) => encodeURIComponent(seg))
    .join('/');
  const base = `/api/shares/${encodeURIComponent(shareToken)}/artifacts/${encodedPath}`;
  return download ? `${base}?download=true` : base;
}

interface PublicSharePageProps {
  shareToken: string;
  dark: boolean;
  onToggleDark: () => void;
  onBackHome: () => void;
}

export function PublicSharePage({
  shareToken,
  dark,
  onToggleDark,
  onBackHome,
}: PublicSharePageProps) {
  const { notify } = useToast();
  const [copiedLink, setCopiedLink] = useState(false);
  const [copiedMsgId, setCopiedMsgId] = useState<string | null>(null);
  const [previewingHtml, setPreviewingHtml] = useState<{
    path: string;
    name: string;
    html: string;
    inlinedCount: number;
    failedResources: number;
  } | null>(null);
  const [loadingHtmlPath, setLoadingHtmlPath] = useState<string | null>(null);

  const isHtmlArtifact = (path: string, mimeType?: string): boolean => {
    const clean = path.toLowerCase();
    const mime = (mimeType || '').toLowerCase();
    return clean.endsWith('.html') || clean.endsWith('.htm') || mime.includes('text/html');
  };

  const handleToggleShareHtmlPreview = async (
    artifactPath: string,
    displayName: string,
    viewUrl: string,
  ) => {
    if (previewingHtml?.path === artifactPath) {
      setPreviewingHtml(null);
      return;
    }
    setLoadingHtmlPath(artifactPath);
    try {
      const resp = await fetch(viewUrl, {
        credentials: 'omit',
        cache: 'no-store',
        referrerPolicy: 'no-referrer',
      });
      if (!resp.ok) {
        throw new Error(`HTTP ${resp.status}`);
      }
      const rawHtml = await resp.text();
      const prepared = await prepareHtmlPreview(rawHtml, viewUrl, (assetUrl, signal) =>
        fetch(assetUrl, {
          credentials: 'omit',
          cache: 'no-store',
          referrerPolicy: 'no-referrer',
          signal,
        }),
      );
      setPreviewingHtml({
        path: artifactPath,
        name: displayName,
        html: prepared.content,
        inlinedCount: prepared.inlinedCount,
        failedResources: prepared.failedResources,
      });
    } catch (err) {
      notify(err instanceof Error ? `HTML 预览加载失败：${err.message}` : 'HTML 预览加载失败', 'error');
    } finally {
      setLoadingHtmlPath(null);
    }
  };

  const {
    data: snapshot,
    isLoading,
    isError,
    error,
    refetch,
  } = useQuery({
    queryKey: ['public-share', shareToken],
    queryFn: () => wakerApi.getPublicShare(shareToken),
    retry: false,
  });

  const handleCopyCurrentLink = async () => {
    const shareUrl = buildPublicShareUrl(window.location.origin, shareToken);
    try {
      await navigator.clipboard.writeText(shareUrl);
      setCopiedLink(true);
      notify('公开分享链接已复制');
      window.setTimeout(() => setCopiedLink(false), 1800);
    } catch {
      notify('复制失败，请手动复制浏览器地址栏链接', 'error');
    }
  };

  const handleCopyMessage = async (id: string, content: string) => {
    try {
      await navigator.clipboard.writeText(content);
      setCopiedMsgId(id);
      window.setTimeout(() => setCopiedMsgId((prev) => (prev === id ? null : prev)), 1500);
    } catch {
      notify('复制消息失败', 'error');
    }
  };

  const isUnavailable =
    isError && error instanceof ApiError && (error.status === 404 || error.status === 410);

  return (
    <div className="flex min-h-screen flex-col bg-[var(--bg-canvas)] text-[var(--text-primary)]">
      {/* 顶部栏 */}
      <header className="sticky top-0 z-20 flex h-14 items-center justify-between border-b border-[var(--border-subtle)] bg-[var(--bg-surface)]/92 px-4 backdrop-blur-sm sm:px-6">
        <div className="flex min-w-0 items-center gap-2.5">
          <button
            type="button"
            onClick={onBackHome}
            className="flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-[var(--brand)] text-xs font-bold text-white shadow-xs transition hover:bg-[var(--brand-hover)]"
            title="返回 Waker Java 主站"
          >
            W
          </button>
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <span className="truncate text-sm font-semibold tracking-tight">Waker Java</span>
              <span className="inline-flex shrink-0 items-center gap-1 rounded-full border border-[var(--brand)]/30 bg-[var(--brand-soft)] px-2 py-0.5 text-[10px] font-medium text-[var(--brand)]">
                <Lock className="h-2.5 w-2.5" />
                公开只读快照
              </span>
            </div>
          </div>
        </div>

        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => void handleCopyCurrentLink()}
            className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-xs font-medium text-[var(--text-secondary)] transition hover:border-[var(--brand)] hover:text-[var(--brand)]"
          >
            {copiedLink ? (
              <Check className="h-3.5 w-3.5 text-emerald-500" />
            ) : (
              <Share2 className="h-3.5 w-3.5" />
            )}
            <span className="hidden sm:inline">{copiedLink ? '已复制链接' : '复制链接'}</span>
          </button>
          <button
            type="button"
            onClick={onToggleDark}
            className="inline-flex items-center justify-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-1.5 text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
            title={dark ? '切换到浅色主题' : '切换到深色主题'}
          >
            {dark ? <Sun className="h-3.5 w-3.5" /> : <Moon className="h-3.5 w-3.5" />}
          </button>
          <button
            type="button"
            onClick={onBackHome}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3 py-1.5 text-xs font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)]"
          >
            <ArrowLeft className="h-3.5 w-3.5" />
            <span>返回主站</span>
          </button>
        </div>
      </header>

      {/* 主体内容 */}
      <main className="mx-auto w-full max-w-4xl flex-1 px-4 py-6 sm:px-6 sm:py-8">
        {isLoading ? (
          <div className="flex flex-col items-center justify-center rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] py-20 text-center">
            <Loader2 className="mb-3 h-7 w-7 animate-spin text-[var(--brand)]" />
            <div className="text-sm font-medium">正在加载研究快照...</div>
            <p className="mt-1 text-xs text-[var(--text-muted)]">无需登录即可查看只读快照内容</p>
          </div>
        ) : isError ? (
          <div className="mx-auto max-w-lg rounded-2xl border border-rose-500/25 bg-[var(--bg-surface)] p-8 text-center shadow-xs">
            <div className="mx-auto mb-3 flex h-12 w-12 items-center justify-center rounded-2xl bg-rose-500/12 text-rose-500">
              <AlertTriangle className="h-6 w-6" />
            </div>
            <h1 className="text-base font-semibold">
              {isUnavailable ? '分享链接已失效或已撤销' : '无法加载分享快照'}
            </h1>
            <p className="mt-2 text-xs leading-relaxed text-[var(--text-muted)]">
              {isUnavailable
                ? '该研究对话快照可能已过期、被作者主动撤销，或链接地址不完整。请联系分享者重新生成链接。'
                : error instanceof Error
                  ? error.message
                  : '服务暂时不可用，请稍后重试。'}
            </p>
            <div className="mt-5 flex flex-wrap items-center justify-center gap-2.5">
              <button
                type="button"
                onClick={() => void refetch()}
                className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3.5 py-2 text-xs font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
              >
                <RefreshCw className="h-3.5 w-3.5" />
                重新尝试
              </button>
              <button
                type="button"
                onClick={onBackHome}
                className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 text-xs font-medium text-white hover:bg-[var(--brand-hover)]"
              >
                <ArrowLeft className="h-3.5 w-3.5" />
                返回主站工作台
              </button>
            </div>
          </div>
        ) : snapshot ? (
          <div className="space-y-6">
            {/* 快照元信息卡片 */}
            <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 shadow-xs">
              <div className="flex flex-wrap items-start justify-between gap-3">
                <div className="min-w-0">
                  <h1 className="text-lg font-semibold tracking-tight">
                    {snapshot.title?.trim() || '未命名研究快照'}
                  </h1>
                  <div className="mt-2 flex flex-wrap items-center gap-x-4 gap-y-1.5 text-xs text-[var(--text-muted)]">
                    <span className="inline-flex items-center gap-1">
                      <MessageSquare className="h-3.5 w-3.5" />
                      共 {snapshot.messages?.length ?? 0} 条消息
                    </span>
                    <span className="inline-flex items-center gap-1">
                      <CalendarClock className="h-3.5 w-3.5" />
                      创建于 {formatTime(snapshot.created_at)}
                    </span>
                    {snapshot.expires_at && (
                      <span className="inline-flex items-center gap-1">
                        有效期至 {formatTime(snapshot.expires_at)}
                      </span>
                    )}
                    <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[11px]">
                      seq #{snapshot.seq}
                    </span>
                    {snapshot.checkpoint_id && (
                      <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[11px]">
                        checkpoint: {snapshot.checkpoint_id}
                      </span>
                    )}
                  </div>
                </div>
              </div>
            </section>

            {/* 关联快照产物 */}
            {snapshot.artifacts && snapshot.artifacts.length > 0 && (
              <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                <div className="flex items-center gap-2 text-sm font-semibold">
                  <FileCode2 className="h-4 w-4 text-[var(--brand)]" />
                  <span>关联研究产物 ({snapshot.artifacts.length})</span>
                </div>
                <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                  {snapshot.artifacts.map((art) => {
                    const displayName = art.filename || art.name || art.path;
                    const viewUrl = buildSharedArtifactUrl(shareToken, art.path, false);
                    const downloadUrl = buildSharedArtifactUrl(shareToken, art.path, true);
                    const htmlDoc = isHtmlArtifact(art.path, art.mime_type);
                    const activeHtml = previewingHtml?.path === art.path;
                    return (
                      <div
                        key={art.path}
                        className="flex items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3.5 py-2.5 text-xs"
                      >
                        <div className="min-w-0 flex-1">
                          <div className="truncate font-medium" title={art.path}>
                            {displayName}
                          </div>
                          <div className="font-mono-num truncate text-[10px] text-[var(--text-muted)]">
                            {formatBytes(art.size)}
                            {art.mime_type ? ` · ${art.mime_type}` : ''}
                          </div>
                        </div>
                        <div className="flex shrink-0 items-center gap-1">
                          {htmlDoc ? (
                            <button
                              type="button"
                              disabled={loadingHtmlPath === art.path}
                              onClick={() =>
                                void handleToggleShareHtmlPreview(art.path, displayName, viewUrl)
                              }
                              className={`inline-flex items-center gap-1 rounded-lg border px-2 py-1 text-[11px] transition ${
                                activeHtml
                                  ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                                  : 'border-[var(--border-subtle)] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]'
                              }`}
                              title="在页面隔离沙箱中预览 HTML"
                            >
                              {loadingHtmlPath === art.path ? (
                                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                              ) : (
                                <Eye className="h-3.5 w-3.5" />
                              )}
                              <span>{activeHtml ? '收起预览' : '预览'}</span>
                            </button>
                          ) : (
                            <a
                              href={viewUrl}
                              target="_blank"
                              rel="noopener noreferrer"
                              className="rounded-lg border border-[var(--border-subtle)] p-1.5 text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                              title="新窗口预览产物"
                            >
                              <ExternalLink className="h-3.5 w-3.5" />
                            </a>
                          )}
                          <a
                            href={downloadUrl}
                            download={displayName}
                            className="rounded-lg border border-[var(--border-subtle)] p-1.5 text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                            title="下载产物"
                          >
                            <Download className="h-3.5 w-3.5" />
                          </a>
                        </div>
                      </div>
                    );
                  })}
                </div>
                {previewingHtml && (
                  <div className="overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-white">
                    <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-subtle)] px-3 py-2 text-xs">
                      <div className="min-w-0 truncate text-[var(--text-secondary)]">
                        <span className="font-medium text-[var(--text-primary)]">
                          {previewingHtml.name}
                        </span>
                        <span className="ml-2 text-[11px] text-[var(--text-muted)]">
                          隔离沙箱预览（sandbox=&quot;allow-scripts allow-forms&quot;）
                          {previewingHtml.inlinedCount > 0
                            ? ` · 已内联 ${previewingHtml.inlinedCount} 个资源`
                            : ''}
                        </span>
                      </div>
                      <div className="flex shrink-0 items-center gap-1.5">
                        <button
                          type="button"
                          onClick={() =>
                            openHtmlInSandboxedTab(previewingHtml.html, previewingHtml.name)
                          }
                          className="inline-flex items-center gap-1 rounded-md border border-[var(--border-subtle)] px-2 py-1 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                        >
                          <ExternalLink className="h-3 w-3" />
                          新窗口
                        </button>
                        <button
                          type="button"
                          onClick={() => setPreviewingHtml(null)}
                          className="rounded-md p-1 text-[var(--text-muted)] hover:bg-[var(--bg-canvas)] hover:text-[var(--text-primary)]"
                          title="关闭预览"
                        >
                          <X className="h-3.5 w-3.5" />
                        </button>
                      </div>
                    </div>
                    <iframe
                      title={`公开快照 HTML 预览 - ${previewingHtml.name}`}
                      srcDoc={previewingHtml.html}
                      sandbox="allow-scripts allow-forms"
                      className="h-[62vh] min-h-[380px] w-full border-0 bg-white"
                    />
                  </div>
                )}
              </section>
            )}

            {/* 只读对话消息流 */}
            <section className="space-y-4">
              {!snapshot.messages || snapshot.messages.length === 0 ? (
                <div className="rounded-2xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-surface)] p-10 text-center text-xs text-[var(--text-muted)]">
                  该分享快照暂无对话消息记录。
                </div>
              ) : (
                snapshot.messages.map((msg, idx) => {
                  const role = (msg.role || 'user').toLowerCase();
                  const isUser = role === 'user';
                  const isTool = role === 'tool';
                  const isSystem = role === 'system';
                  const roleLabel = isUser
                    ? msg.name || '用户'
                    : isTool
                      ? msg.name || '工具输出'
                      : isSystem
                        ? '系统提示'
                        : msg.name || '研究助手';
                  const msgKey = msg.id || `msg-${idx}`;

                  return (
                    <article
                      key={msgKey}
                      className={`rounded-2xl border p-4 sm:p-5 ${
                        isUser
                          ? 'border-[var(--brand)]/25 bg-[var(--brand-soft)]/50'
                          : isTool
                            ? 'border-[var(--border-subtle)] bg-[var(--bg-subtle)]/70'
                            : 'border-[var(--border-subtle)] bg-[var(--bg-surface)]'
                      }`}
                    >
                      <div className="mb-2.5 flex items-center justify-between gap-2 text-xs">
                        <div className="flex items-center gap-2 font-semibold">
                          <span
                            className={`flex h-6 w-6 items-center justify-center rounded-lg ${
                              isUser
                                ? 'bg-[var(--brand)] text-white'
                                : isTool
                                  ? 'bg-amber-500/15 text-amber-600 dark:text-amber-300'
                                  : 'bg-indigo-500/15 text-indigo-600 dark:text-indigo-300'
                            }`}
                          >
                            {isUser ? (
                              <User className="h-3.5 w-3.5" />
                            ) : isTool ? (
                              <Wrench className="h-3.5 w-3.5" />
                            ) : (
                              <Bot className="h-3.5 w-3.5" />
                            )}
                          </span>
                          <span>{roleLabel}</span>
                          <span className="font-mono-num text-[10px] font-normal text-[var(--text-muted)]">
                            #{idx + 1}
                          </span>
                        </div>

                        <button
                          type="button"
                          onClick={() => void handleCopyMessage(msgKey, msg.content)}
                          className="inline-flex items-center gap-1 rounded-md px-2 py-1 text-[11px] text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                          title="复制本条内容"
                        >
                          {copiedMsgId === msgKey ? (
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
                      </div>

                      {isUser || isSystem ? (
                        <div className="whitespace-pre-wrap text-sm leading-relaxed">
                          {msg.content}
                        </div>
                      ) : (
                        <div className="text-sm">
                          <MarkdownView content={msg.content || ''} />
                        </div>
                      )}
                    </article>
                  );
                })
              )}
            </section>
          </div>
        ) : null}
      </main>
    </div>
  );
}
