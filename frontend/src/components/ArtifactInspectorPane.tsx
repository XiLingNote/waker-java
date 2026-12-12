import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertTriangle,
  Archive,
  BookmarkPlus,
  Check,
  ChevronDown,
  ChevronRight,
  Code2,
  Copy,
  Download,
  ExternalLink,
  Eye,
  FileCode2,
  FileDiff,
  FileImage,
  FileJson,
  FileSpreadsheet,
  FileText,
  Folder,
  FolderOpen,
  Globe,
  List,
  Maximize2,
  Minimize2,
  PanelRightClose,
  RefreshCw,
  RotateCcw,
  Save,
  ShieldAlert,
  X,
} from 'lucide-react';
import {
  ApiError,
  downloadAuthorizedFile,
  fetchAuthorizedBlob,
  fetchAuthorizedResponse,
  fetchAuthorizedTextWithMeta,
  openAuthorizedInNewTab,
  wakerApi,
} from '../api/client';
import type {
  ArtifactItem,
  ProjectRecord,
  PromoteFromThreadPayload,
  WorkspaceChangeItem,
} from '../types/waker';
import { detectDelimiterFromPath } from '../utils/delimitedTable';
import {
  prepareHtmlPreview,
  type PreparedHtmlPreview,
} from '../utils/htmlPreview';
import { CsvTablePreview } from './CsvTablePreview';
import { MarkdownView } from './MarkdownView';
import { formatBytes } from './StatusBadge';
import { useToast } from './ToastProvider';

export type ArtifactRenderKind =
  | 'markdown'
  | 'html'
  | 'image'
  | 'json'
  | 'table'
  | 'code'
  | 'text'
  | 'binary';

export interface ArtifactInspectorPaneProps {
  threadId: string;
  artifacts: ArtifactItem[];
  isFetching?: boolean;
  projects: ProjectRecord[];
  currentProjectId?: string;
  widthMode: 'normal' | 'wide';
  onToggleWidthMode: () => void;
  onClose: () => void;
  onRefresh: () => void;
}

const IMAGE_EXTENSIONS = new Set([
  'png',
  'jpg',
  'jpeg',
  'gif',
  'webp',
  'svg',
  'bmp',
  'ico',
  'avif',
]);

const CODE_EXTENSIONS = new Set([
  'ts',
  'tsx',
  'js',
  'jsx',
  'mjs',
  'cjs',
  'py',
  'java',
  'kt',
  'go',
  'rs',
  'c',
  'cpp',
  'h',
  'hpp',
  'cs',
  'rb',
  'php',
  'sql',
  'sh',
  'bash',
  'zsh',
  'yaml',
  'yml',
  'toml',
  'xml',
  'css',
  'scss',
  'less',
  'dockerfile',
  'properties',
  'gradle',
]);

const TEXT_EXTENSIONS = new Set(['txt', 'log', 'ini', 'cfg', 'conf', 'env', 'gitignore']);

export function getArtifactDisplayName(artifact: ArtifactItem): string {
  if (artifact.filename && artifact.filename.trim()) {
    return artifact.filename.trim();
  }
  if (artifact.name && artifact.name.trim()) {
    return artifact.name.trim();
  }
  const parts = artifact.path.replace(/\\/g, '/').split('/').filter(Boolean);
  return parts[parts.length - 1] || artifact.path;
}

export function getFileExtension(path: string): string {
  const normalized = path.replace(/\\/g, '/');
  const base = normalized.split('/').pop() || '';
  const idx = base.lastIndexOf('.');
  if (idx <= 0 || idx === base.length - 1) {
    return '';
  }
  return base.slice(idx + 1).toLowerCase();
}

export function detectArtifactKind(path: string, mimeType?: string): ArtifactRenderKind {
  const ext = getFileExtension(path);
  const mime = (mimeType || '').toLowerCase();

  if (ext === 'md' || ext === 'markdown' || mime.includes('text/markdown')) {
    return 'markdown';
  }
  if (ext === 'html' || ext === 'htm' || mime.includes('text/html')) {
    return 'html';
  }
  if (IMAGE_EXTENSIONS.has(ext) || mime.startsWith('image/')) {
    return 'image';
  }
  if (ext === 'json' || mime.includes('application/json')) {
    return 'json';
  }
  if (
    ext === 'csv' ||
    ext === 'tsv' ||
    mime.includes('text/csv') ||
    mime.includes('tab-separated-values')
  ) {
    return 'table';
  }
  if (CODE_EXTENSIONS.has(ext)) {
    return 'code';
  }
  if (
    TEXT_EXTENSIONS.has(ext) ||
    mime.startsWith('text/') ||
    mime.includes('xml') ||
    mime.includes('javascript')
  ) {
    return 'text';
  }
  return 'binary';
}

export function isEditableArtifactKind(kind: ArtifactRenderKind): boolean {
  return (
    kind === 'markdown' ||
    kind === 'html' ||
    kind === 'json' ||
    kind === 'table' ||
    kind === 'code' ||
    kind === 'text'
  );
}

/**
 * 将 ArtifactService 返回的相对路径（outputs/... 或 uploads/...）转换为
 * ProjectDocumentController POST /from-thread 所需的 { thread_id, kind, path }。
 */
export function resolvePromotePayload(
  threadId: string,
  artifactPath: string,
): PromoteFromThreadPayload {
  let cleaned = artifactPath.replace(/\\/g, '/').replace(/^\/+/, '');
  if (cleaned.startsWith('mnt/user-data/')) {
    cleaned = cleaned.slice('mnt/user-data/'.length);
  }
  if (cleaned.startsWith('outputs/')) {
    return {
      thread_id: threadId,
      kind: 'artifact',
      path: cleaned.slice('outputs/'.length),
    };
  }
  if (cleaned.startsWith('uploads/')) {
    return {
      thread_id: threadId,
      kind: 'upload',
      path: cleaned.slice('uploads/'.length),
    };
  }
  return {
    thread_id: threadId,
    kind: 'artifact',
    path: cleaned,
  };
}

interface TreeNode {
  name: string;
  fullPath: string;
  isDir: boolean;
  children: TreeNode[];
  artifact?: ArtifactItem;
}

function buildArtifactTree(artifacts: ArtifactItem[]): TreeNode[] {
  const root: TreeNode[] = [];
  for (const artifact of artifacts) {
    const segments = artifact.path.replace(/\\/g, '/').split('/').filter(Boolean);
    if (segments.length === 0) continue;
    let level = root;
    let accPath = '';
    for (let i = 0; i < segments.length; i += 1) {
      const seg = segments[i];
      accPath = accPath ? `${accPath}/${seg}` : seg;
      const isLast = i === segments.length - 1;
      let existing = level.find((n) => n.name === seg && n.isDir === !isLast);
      if (!existing) {
        existing = {
          name: seg,
          fullPath: accPath,
          isDir: !isLast,
          children: [],
          artifact: isLast ? artifact : undefined,
        };
        level.push(existing);
      }
      if (!isLast) {
        level = existing.children;
      }
    }
  }
  const sortNodes = (nodes: TreeNode[]): TreeNode[] => {
    nodes.sort((a, b) => {
      if (a.isDir !== b.isDir) return a.isDir ? -1 : 1;
      return a.name.localeCompare(b.name, 'zh-CN');
    });
    for (const node of nodes) {
      if (node.children.length > 0) {
        sortNodes(node.children);
      }
    }
    return nodes;
  };
  return sortNodes(root);
}

function formatJsonContent(raw: string): { formatted: string; valid: boolean } {
  try {
    return { formatted: JSON.stringify(JSON.parse(raw), null, 2), valid: true };
  } catch {
    return { formatted: raw, valid: false };
  }
}

function renderArtifactIcon(kind: ArtifactRenderKind, className = 'h-3.5 w-3.5 shrink-0') {
  switch (kind) {
    case 'markdown':
      return <FileText className={`${className} text-[var(--brand)]`} />;
    case 'html':
      return <Globe className={`${className} text-amber-500`} />;
    case 'image':
      return <FileImage className={`${className} text-emerald-500`} />;
    case 'json':
      return <FileJson className={`${className} text-sky-500`} />;
    case 'table':
      return <FileSpreadsheet className={`${className} text-teal-500`} />;
    case 'code':
      return <FileCode2 className={`${className} text-violet-500`} />;
    default:
      return <FileText className={`${className} text-[var(--text-muted)]`} />;
  }
}

function CodeViewer({ content, lang }: { content: string; lang: string }) {
  const [copied, setCopied] = useState(false);
  const lines = useMemo(() => content.split('\n'), [content]);

  const handleCopy = () => {
    void navigator.clipboard.writeText(content).then(() => {
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1600);
    });
  };

  return (
    <div className="flex h-full flex-col overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-[#0f1715] text-[#e2ece7]">
      <div className="flex shrink-0 items-center justify-between border-b border-white/10 px-3 py-1.5 text-[11px] text-slate-400">
        <span className="font-mono-num uppercase">{lang || 'text'}</span>
        <div className="flex items-center gap-2">
          <span className="font-mono-num text-[10px] text-slate-500">{lines.length} 行</span>
          <button
            type="button"
            onClick={handleCopy}
            className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-slate-300 transition hover:bg-white/10 hover:text-white"
          >
            {copied ? (
              <Check className="h-3 w-3 text-emerald-400" />
            ) : (
              <Copy className="h-3 w-3" />
            )}
            <span>{copied ? '已复制' : '复制'}</span>
          </button>
        </div>
      </div>
      <div className="min-h-0 flex-1 overflow-auto p-3 font-mono-num text-xs leading-relaxed">
        <table className="w-full border-collapse">
          <tbody>
            {lines.map((line, idx) => (
              <tr key={idx} className="hover:bg-white/5">
                <td className="w-9 select-none pr-3 text-right align-top text-[10px] text-slate-500">
                  {idx + 1}
                </td>
                <td className="whitespace-pre text-slate-100">{line || ' '}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}

export function ArtifactInspectorPane({
  threadId,
  artifacts,
  isFetching = false,
  projects,
  currentProjectId,
  widthMode,
  onToggleWidthMode,
  onClose,
  onRefresh,
}: ArtifactInspectorPaneProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [activeTab, setActiveTab] = useState<'files' | 'changes'>('files');
  const [selectedDiffPath, setSelectedDiffPath] = useState<string | null>(null);
  const [listMode, setListMode] = useState<'tree' | 'list'>('tree');
  const [collapsedDirs, setCollapsedDirs] = useState<Record<string, boolean>>({});
  const [selectedPath, setSelectedPath] = useState<string | null>(null);
  const [viewMode, setViewMode] = useState<'preview' | 'edit'>('preview');
  const [prettyJson, setPrettyJson] = useState(true);

  const {
    data: changesData,
    isLoading: loadingChanges,
    isFetching: fetchingChanges,
    isError: changesError,
    error: changesErrorObj,
    refetch: refetchChanges,
  } = useQuery({
    queryKey: ['thread-changes', threadId],
    queryFn: () => wakerApi.getThreadWorkspaceChanges(threadId),
    enabled: Boolean(threadId),
    staleTime: 10_000,
  });

  const changeItems = useMemo(() => changesData?.changes ?? [], [changesData?.changes]);

  useEffect(() => {
    if (changeItems.length === 0) {
      setSelectedDiffPath(null);
      return;
    }
    setSelectedDiffPath((prev) =>
      prev && changeItems.some((c) => c.path === prev) ? prev : changeItems[0].path,
    );
  }, [changeItems, threadId]);

  const selectedDiffItem = useMemo<WorkspaceChangeItem | null>(
    () => changeItems.find((c) => c.path === selectedDiffPath) ?? null,
    [changeItems, selectedDiffPath],
  );

  // 当前加载的内容状态
  const [loadingContent, setLoadingContent] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [loadedText, setLoadedText] = useState('');
  const [draftText, setDraftText] = useState('');
  const [loadedSha256, setLoadedSha256] = useState<string | undefined>(undefined);
  const [imageObjectUrl, setImageObjectUrl] = useState<string | null>(null);
  const [htmlPreviewState, setHtmlPreviewState] = useState<PreparedHtmlPreview | null>(null);
  const [preparingHtml, setPreparingHtml] = useState(false);

  // 保存与 409 冲突状态
  const [saving, setSaving] = useState(false);
  const [conflictMessage, setConflictMessage] = useState<string | null>(null);

  // 下载与归档状态
  const [downloadingZip, setDownloadingZip] = useState(false);
  const [archiving, setArchiving] = useState(false);
  const [showProjectPicker, setShowProjectPicker] = useState(false);
  const [pickedProjectId, setPickedProjectId] = useState<string>('');

  const loadSeqRef = useRef(0);

  // 默认选中第一个产物；当线程切换或产物被移除时保持有效选中
  useEffect(() => {
    if (artifacts.length === 0) {
      setSelectedPath(null);
      return;
    }
    setSelectedPath((prev) => {
      if (prev && artifacts.some((a) => a.path === prev)) {
        return prev;
      }
      const preferred = artifacts.find((a) => a.path.startsWith('outputs/')) ?? artifacts[0];
      return preferred.path;
    });
  }, [artifacts, threadId]);

  // 同步当前项目选择器默认值
  useEffect(() => {
    if (currentProjectId) {
      setPickedProjectId(currentProjectId);
    } else if (projects.length > 0) {
      setPickedProjectId((prev) => (prev && projects.some((p) => p.id === prev) ? prev : projects[0].id));
    } else {
      setPickedProjectId('');
    }
  }, [currentProjectId, projects]);

  const selectedArtifact = useMemo(
    () => artifacts.find((a) => a.path === selectedPath) ?? null,
    [artifacts, selectedPath],
  );

  const selectedKind = useMemo<ArtifactRenderKind>(
    () =>
      selectedArtifact
        ? detectArtifactKind(selectedArtifact.path, selectedArtifact.mime_type)
        : 'text',
    [selectedArtifact],
  );

  const canEditSelected = selectedArtifact ? isEditableArtifactKind(selectedKind) : false;
  const isDirty = canEditSelected && draftText !== loadedText;

  const treeNodes = useMemo(() => buildArtifactTree(artifacts), [artifacts]);

  const currentProject = useMemo(
    () => (currentProjectId ? projects.find((p) => p.id === currentProjectId) : undefined),
    [currentProjectId, projects],
  );

  // 加载选中产物内容（文本或图片 Blob），并严格管理 ObjectURL 生命周期
  const loadSelectedArtifact = useCallback(async (artifact: ArtifactItem) => {
    const seq = ++loadSeqRef.current;
    const kind = detectArtifactKind(artifact.path, artifact.mime_type);
    setLoadingContent(true);
    setLoadError(null);
    setConflictMessage(null);

    if (kind === 'binary') {
      setLoadedText('');
      setDraftText('');
      setLoadedSha256(artifact.sha256);
      setImageObjectUrl((prev) => {
        if (prev) URL.revokeObjectURL(prev);
        return null;
      });
      setViewMode('preview');
      setLoadingContent(false);
      return;
    }

    if (kind === 'image') {
      setViewMode('preview');
      try {
        const { blob } = await fetchAuthorizedBlob(artifact.url);
        const nextUrl = URL.createObjectURL(blob);
        if (loadSeqRef.current !== seq) {
          URL.revokeObjectURL(nextUrl);
          return;
        }
        setImageObjectUrl((prev) => {
          if (prev) URL.revokeObjectURL(prev);
          return nextUrl;
        });
        setLoadedText('');
        setDraftText('');
        setLoadedSha256(artifact.sha256);
      } catch (err) {
        if (loadSeqRef.current !== seq) return;
        setLoadError(err instanceof Error ? err.message : '加载图片产物失败');
      } finally {
        if (loadSeqRef.current === seq) {
          setLoadingContent(false);
        }
      }
      return;
    }

    // 文本类产物（Markdown / HTML / JSON / 代码 / 纯文本）
    setImageObjectUrl((prev) => {
      if (prev) URL.revokeObjectURL(prev);
      return null;
    });
    try {
      const { text, etag } = await fetchAuthorizedTextWithMeta(artifact.url);
      if (loadSeqRef.current !== seq) return;
      setLoadedText(text);
      setDraftText(text);
      setLoadedSha256(etag || artifact.sha256);
    } catch (err) {
      if (loadSeqRef.current !== seq) return;
      setLoadError(err instanceof Error ? err.message : '加载产物内容失败');
    } finally {
      if (loadSeqRef.current === seq) {
        setLoadingContent(false);
      }
    }
  }, []);

  useEffect(() => {
    if (!selectedArtifact) {
      setLoadedText('');
      setDraftText('');
      setLoadedSha256(undefined);
      setLoadError(null);
      setConflictMessage(null);
      setImageObjectUrl((prev) => {
        if (prev) URL.revokeObjectURL(prev);
        return null;
      });
      return;
    }
    void loadSelectedArtifact(selectedArtifact);
  }, [selectedArtifact?.path, selectedArtifact?.url, loadSelectedArtifact]);

  // 组件卸载时释放图片 ObjectURL
  useEffect(() => {
    return () => {
      setImageObjectUrl((prev) => {
        if (prev) URL.revokeObjectURL(prev);
        return null;
      });
    };
  }, []);

  // 为 HTML 产物解析并安全内联同线程内的相对路径 CSS/JS/图片资源，确保在隔离沙箱中完整渲染
  useEffect(() => {
    if (selectedKind !== 'html' || !selectedArtifact || !loadedText) {
      setHtmlPreviewState(null);
      setPreparingHtml(false);
      return;
    }
    const controller = new AbortController();
    setPreparingHtml(true);
    void prepareHtmlPreview(
      loadedText,
      selectedArtifact.url,
      (assetUrl, signal) => fetchAuthorizedResponse(assetUrl, { signal }),
      controller.signal,
    )
      .then((prepared) => {
        if (!controller.signal.aborted) {
          setHtmlPreviewState(prepared);
        }
      })
      .catch(() => {
        if (!controller.signal.aborted) {
          setHtmlPreviewState({ content: loadedText, failedResources: 0, inlinedCount: 0 });
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) {
          setPreparingHtml(false);
        }
      });
    return () => {
      controller.abort();
    };
  }, [selectedKind, selectedArtifact?.url, loadedText]);

  const handleSelectArtifact = (artifact: ArtifactItem) => {
    if (artifact.path === selectedPath) return;
    if (isDirty) {
      const confirmed = window.confirm('当前产物有未保存的编辑内容，切换文件将丢弃修改，确定继续吗？');
      if (!confirmed) return;
    }
    setShowProjectPicker(false);
    setSelectedPath(artifact.path);
  };

  const handleDownloadZip = async () => {
    setDownloadingZip(true);
    try {
      const url = `/api/threads/${encodeURIComponent(threadId)}/artifacts/archive`;
      await downloadAuthorizedFile(url, `artifacts-${threadId}.zip`);
      notify('已开始下载 ZIP 产物包');
    } catch (err) {
      notify(err instanceof Error ? err.message : '打包下载失败', 'error');
    } finally {
      setDownloadingZip(false);
    }
  };

  const handleDownloadSingle = async (artifact: ArtifactItem) => {
    try {
      const sep = artifact.url.includes('?') ? '&' : '?';
      await downloadAuthorizedFile(
        `${artifact.url}${sep}download=true`,
        getArtifactDisplayName(artifact),
      );
    } catch (err) {
      notify(err instanceof Error ? err.message : '下载文件失败', 'error');
    }
  };

  const handleOpenInNewTab = async (artifact: ArtifactItem) => {
    try {
      await openAuthorizedInNewTab(artifact.url);
    } catch (err) {
      notify(err instanceof Error ? err.message : '新标签页打开失败', 'error');
    }
  };

  const handleSaveEdit = async (forceOverwrite = false) => {
    if (!selectedArtifact || !canEditSelected) return;
    setSaving(true);
    setConflictMessage(null);
    try {
      const res = await wakerApi.updateThreadArtifact(
        threadId,
        selectedArtifact.path,
        draftText,
        forceOverwrite ? undefined : loadedSha256,
      );
      setLoadedText(draftText);
      setLoadedSha256(res.sha256);
      notify(`已保存：${getArtifactDisplayName(selectedArtifact)}`);
      onRefresh();
      void refetchChanges();
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        setConflictMessage(
          err.message || '文件已被其他操作更新（409 乐观锁冲突），请先重新加载最新内容。',
        );
        notify('保存冲突（409）：远端产物已变更', 'error');
      } else {
        notify(err instanceof Error ? err.message : '保存产物失败', 'error');
      }
    } finally {
      setSaving(false);
    }
  };

  const handleReloadLatest = () => {
    if (!selectedArtifact) return;
    void loadSelectedArtifact(selectedArtifact);
    onRefresh();
  };

  const executeArchiveToProject = async (targetProjectId: string) => {
    if (!selectedArtifact || !targetProjectId) return;
    setArchiving(true);
    try {
      const payload = resolvePromotePayload(threadId, selectedArtifact.path);
      const res = await wakerApi.saveThreadArtifactToProject(targetProjectId, payload);
      const projName = projects.find((p) => p.id === targetProjectId)?.name || '目标项目';
      if (res.deduplicated) {
        notify(`「${projName}」书架已存在相同内容文档（已自动去重）`);
      } else {
        notify(`已归档至「${projName}」项目书架：${res.document.name}`);
      }
      setShowProjectPicker(false);
      void queryClient.invalidateQueries({ queryKey: ['project-documents', targetProjectId] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '归档到项目书架失败', 'error');
    } finally {
      setArchiving(false);
    }
  };

  const handleArchiveClick = () => {
    if (!selectedArtifact) return;
    if (currentProject) {
      void executeArchiveToProject(currentProject.id);
    } else {
      setShowProjectPicker((v) => !v);
    }
  };

  const toggleDir = (dirPath: string) => {
    setCollapsedDirs((prev) => ({ ...prev, [dirPath]: !prev[dirPath] }));
  };

  const renderTreeNodes = (nodes: TreeNode[], depth = 0) =>
    nodes.map((node) => {
      if (node.isDir) {
        const collapsed = Boolean(collapsedDirs[node.fullPath]);
        return (
          <div key={`dir:${node.fullPath}`}>
            <button
              type="button"
              onClick={() => toggleDir(node.fullPath)}
              style={{ paddingLeft: `${depth * 12 + 6}px` }}
              className="flex w-full items-center gap-1.5 rounded-lg py-1 pr-2 text-left text-[11px] font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
            >
              {collapsed ? (
                <ChevronRight className="h-3 w-3 shrink-0 text-[var(--text-muted)]" />
              ) : (
                <ChevronDown className="h-3 w-3 shrink-0 text-[var(--text-muted)]" />
              )}
              {collapsed ? (
                <Folder className="h-3.5 w-3.5 shrink-0 text-amber-500/80" />
              ) : (
                <FolderOpen className="h-3.5 w-3.5 shrink-0 text-amber-500" />
              )}
              <span className="truncate">{node.name}</span>
            </button>
            {!collapsed && <div>{renderTreeNodes(node.children, depth + 1)}</div>}
          </div>
        );
      }

      const artifact = node.artifact!;
      const isSelected = artifact.path === selectedPath;
      const kind = detectArtifactKind(artifact.path, artifact.mime_type);
      return (
        <button
          key={artifact.path}
          type="button"
          onClick={() => handleSelectArtifact(artifact)}
          style={{ paddingLeft: `${depth * 12 + 10}px` }}
          className={`flex w-full items-center justify-between gap-1.5 rounded-lg py-1 pr-2 text-left text-[11px] transition ${
            isSelected
              ? 'bg-[var(--brand-soft)] font-medium text-[var(--brand)]'
              : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]'
          }`}
          title={artifact.path}
        >
          <span className="flex min-w-0 items-center gap-1.5">
            {renderArtifactIcon(kind)}
            <span className="truncate">{node.name}</span>
          </span>
          <span className="font-mono-num shrink-0 text-[10px] text-[var(--text-muted)]">
            {formatBytes(artifact.size)}
          </span>
        </button>
      );
    });

  const jsonPreview = useMemo(() => {
    if (selectedKind !== 'json') return null;
    return formatJsonContent(loadedText);
  }, [selectedKind, loadedText]);

  const widthClass = widthMode === 'wide' ? 'w-[600px] 2xl:w-[700px]' : 'w-96 xl:w-[420px]';

  return (
    <aside
      className={`hidden ${widthClass} shrink-0 flex-col border-l border-[var(--border-subtle)] bg-[var(--bg-surface)] transition-[width] duration-200 lg:flex`}
    >
      {/* 面板顶栏 */}
      <div className="flex h-13 shrink-0 items-center justify-between border-b border-[var(--border-subtle)] px-3.5">
        <div className="flex min-w-0 items-center gap-2 text-xs font-semibold">
          <FileCode2 className="h-4 w-4 shrink-0 text-[var(--brand)]" />
          <span className="truncate">Artifact 工作台</span>
          <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-secondary)]">
            {artifacts.length}
          </span>
        </div>
        <div className="flex items-center gap-1">
          <button
            type="button"
            onClick={() => {
              onRefresh();
              void refetchChanges();
            }}
            className="rounded-lg p-1.5 text-[var(--text-muted)] transition hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
            title="刷新产物与工作区变更"
          >
            <RefreshCw
              className={`h-3.5 w-3.5 ${isFetching || fetchingChanges ? 'animate-spin' : ''}`}
            />
          </button>
          <button
            type="button"
            onClick={() => void handleDownloadZip()}
            disabled={artifacts.length === 0 || downloadingZip}
            className="inline-flex items-center gap-1 rounded-lg px-2 py-1 text-[11px] font-medium text-[var(--text-secondary)] transition hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)] disabled:opacity-40"
            title="打包下载全部产物 (ZIP)"
          >
            <Archive className="h-3.5 w-3.5" />
            <span className="hidden xl:inline">{downloadingZip ? '打包中...' : 'ZIP'}</span>
          </button>
          <button
            type="button"
            onClick={onToggleWidthMode}
            className="rounded-lg p-1.5 text-[var(--text-muted)] transition hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
            title={widthMode === 'wide' ? '恢复标准宽度' : '加宽 Artifact 预览区'}
          >
            {widthMode === 'wide' ? (
              <Minimize2 className="h-3.5 w-3.5" />
            ) : (
              <Maximize2 className="h-3.5 w-3.5" />
            )}
          </button>
          <button
            type="button"
            onClick={onClose}
            className="rounded-lg p-1.5 text-[var(--text-muted)] transition hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
            title="收起 Artifact 面板"
          >
            <PanelRightClose className="h-4 w-4" />
          </button>
        </div>
      </div>

      {/* 顶层标签栏：产物文件 / 工作区变更 (Diff) */}
      <div className="grid shrink-0 grid-cols-2 gap-1 border-b border-[var(--border-subtle)] bg-[var(--bg-canvas)]/70 p-1.5 text-xs">
        <button
          type="button"
          onClick={() => setActiveTab('files')}
          className={`inline-flex items-center justify-center gap-1.5 rounded-lg px-2.5 py-1.5 font-medium transition ${
            activeTab === 'files'
              ? 'bg-[var(--bg-surface)] text-[var(--brand)] shadow-2xs'
              : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
          }`}
        >
          <FileCode2 className="h-3.5 w-3.5" />
          <span>产物文件</span>
          <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1 text-[10px]">
            {artifacts.length}
          </span>
        </button>
        <button
          type="button"
          onClick={() => {
            setActiveTab('changes');
            void refetchChanges();
          }}
          className={`inline-flex items-center justify-center gap-1.5 rounded-lg px-2.5 py-1.5 font-medium transition ${
            activeTab === 'changes'
              ? 'bg-[var(--bg-surface)] text-[var(--brand)] shadow-2xs'
              : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
          }`}
        >
          <FileDiff className="h-3.5 w-3.5" />
          <span>工作区变更 (Diff)</span>
          {changeItems.length > 0 && (
            <span className="font-mono-num rounded bg-[var(--brand-soft)] px-1 text-[10px] text-[var(--brand)]">
              {changeItems.length}
            </span>
          )}
        </button>
      </div>

      {activeTab === 'changes' ? (
        <WorkspaceChangesDiffPanel
          loading={loadingChanges}
          error={changesError ? (changesErrorObj instanceof Error ? changesErrorObj.message : '加载失败') : null}
          summary={changesData?.summary}
          changes={changeItems}
          selectedItem={selectedDiffItem}
          onSelectPath={setSelectedDiffPath}
          onRetry={() => void refetchChanges()}
          onOpenInFiles={(path) => {
            if (artifacts.some((a) => a.path === path)) {
              setSelectedPath(path);
              setActiveTab('files');
            }
          }}
          hasArtifact={(path) => artifacts.some((a) => a.path === path)}
        />
      ) : artifacts.length === 0 ? (
        <div className="flex flex-1 flex-col items-center justify-center p-6 text-center">
          <div className="mb-3 flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--bg-subtle)] text-[var(--brand)]">
            <FileCode2 className="h-6 w-6" />
          </div>
          <div className="text-xs font-semibold text-[var(--text-primary)]">
            当前研究线程暂无产物
          </div>
          <p className="mt-1.5 max-w-xs text-[11px] leading-relaxed text-[var(--text-muted)]">
            上传的研究资料与生成的 Markdown 报告、HTML 页面、代码和图片将自动汇总于此，支持实时预览、源码编辑与一键归档到项目书架。
          </p>
        </div>
      ) : (
        <div className="flex min-h-0 flex-1 flex-col">
          {/* 文件树 / 列表区 */}
          <div className="max-h-44 shrink-0 border-b border-[var(--border-subtle)] bg-[var(--bg-canvas)]/50">
            <div className="flex items-center justify-between px-3 py-1.5">
              <span className="text-[10px] font-medium uppercase tracking-wider text-[var(--text-muted)]">
                产物目录
              </span>
              <div className="inline-flex rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-0.5 text-[10px]">
                <button
                  type="button"
                  onClick={() => setListMode('tree')}
                  className={`inline-flex items-center gap-1 rounded px-1.5 py-0.5 transition ${
                    listMode === 'tree'
                      ? 'bg-[var(--brand-soft)] font-medium text-[var(--brand)]'
                      : 'text-[var(--text-muted)] hover:text-[var(--text-primary)]'
                  }`}
                >
                  <Folder className="h-3 w-3" />
                  <span>树形</span>
                </button>
                <button
                  type="button"
                  onClick={() => setListMode('list')}
                  className={`inline-flex items-center gap-1 rounded px-1.5 py-0.5 transition ${
                    listMode === 'list'
                      ? 'bg-[var(--brand-soft)] font-medium text-[var(--brand)]'
                      : 'text-[var(--text-muted)] hover:text-[var(--text-primary)]'
                  }`}
                >
                  <List className="h-3 w-3" />
                  <span>列表</span>
                </button>
              </div>
            </div>

            <div className="max-h-32 space-y-0.5 overflow-y-auto px-2 pb-2">
              {listMode === 'tree'
                ? renderTreeNodes(treeNodes)
                : artifacts.map((artifact) => {
                    const isSelected = artifact.path === selectedPath;
                    const kind = detectArtifactKind(artifact.path, artifact.mime_type);
                    return (
                      <button
                        key={artifact.path}
                        type="button"
                        onClick={() => handleSelectArtifact(artifact)}
                        className={`flex w-full items-center justify-between gap-2 rounded-lg px-2 py-1 text-left text-[11px] transition ${
                          isSelected
                            ? 'bg-[var(--brand-soft)] font-medium text-[var(--brand)]'
                            : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]'
                        }`}
                        title={artifact.path}
                      >
                        <span className="flex min-w-0 items-center gap-1.5">
                          {renderArtifactIcon(kind)}
                          <span className="truncate">{artifact.path}</span>
                        </span>
                        <span className="font-mono-num shrink-0 text-[10px] text-[var(--text-muted)]">
                          {formatBytes(artifact.size)}
                        </span>
                      </button>
                    );
                  })}
            </div>
          </div>

          {/* 选中产物操作工具栏 */}
          {selectedArtifact && (
            <div className="shrink-0 space-y-2 border-b border-[var(--border-subtle)] px-3 py-2">
              <div className="flex items-center justify-between gap-2">
                <div className="min-w-0">
                  <div className="flex items-center gap-1.5">
                    {renderArtifactIcon(selectedKind)}
                    <span
                      className="truncate text-xs font-semibold text-[var(--text-primary)]"
                      title={selectedArtifact.path}
                    >
                      {getArtifactDisplayName(selectedArtifact)}
                    </span>
                    {isDirty && (
                      <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-600 dark:text-amber-400">
                        未保存
                      </span>
                    )}
                  </div>
                  <div className="font-mono-num mt-0.5 truncate text-[10px] text-[var(--text-muted)]">
                    {selectedArtifact.path} · {formatBytes(selectedArtifact.size)}
                    {loadedSha256 ? ` · sha:${loadedSha256.slice(0, 8)}` : ''}
                  </div>
                </div>

                <div className="flex shrink-0 items-center gap-1">
                  <button
                    type="button"
                    onClick={() => void handleDownloadSingle(selectedArtifact)}
                    className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                    title="下载当前文件"
                  >
                    <Download className="h-3.5 w-3.5" />
                  </button>
                  <button
                    type="button"
                    onClick={() => void handleOpenInNewTab(selectedArtifact)}
                    className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-[var(--text-primary)]"
                    title="在新标签页打开"
                  >
                    <ExternalLink className="h-3.5 w-3.5" />
                  </button>
                </div>
              </div>

              <div className="flex flex-wrap items-center justify-between gap-2">
                {/* 预览 / 编辑模式切换 */}
                {canEditSelected ? (
                  <div className="inline-flex rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-0.5 text-[11px]">
                    <button
                      type="button"
                      onClick={() => setViewMode('preview')}
                      className={`inline-flex items-center gap-1 rounded-md px-2 py-1 transition ${
                        viewMode === 'preview'
                          ? 'bg-[var(--brand)] font-medium text-white'
                          : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                      }`}
                    >
                      <Eye className="h-3 w-3" />
                      <span>预览</span>
                    </button>
                    <button
                      type="button"
                      onClick={() => setViewMode('edit')}
                      className={`inline-flex items-center gap-1 rounded-md px-2 py-1 transition ${
                        viewMode === 'edit'
                          ? 'bg-[var(--brand)] font-medium text-white'
                          : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                      }`}
                    >
                      <Code2 className="h-3 w-3" />
                      <span>编辑源码</span>
                    </button>
                  </div>
                ) : (
                  <span className="rounded-md bg-[var(--bg-subtle)] px-2 py-1 text-[10px] text-[var(--text-muted)]">
                    {selectedKind === 'image' ? '图片预览' : '只读二进制产物'}
                  </span>
                )}

                <div className="flex items-center gap-1.5">
                  {viewMode === 'edit' && canEditSelected && (
                    <button
                      type="button"
                      onClick={() => void handleSaveEdit(false)}
                      disabled={saving || !isDirty}
                      className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-2.5 py-1 text-[11px] font-medium text-white transition hover:bg-[var(--brand-hover)] disabled:opacity-45"
                    >
                      <Save className="h-3 w-3" />
                      <span>{saving ? '保存中...' : '保存'}</span>
                    </button>
                  )}

                  <button
                    type="button"
                    onClick={handleArchiveClick}
                    disabled={archiving}
                    className="inline-flex items-center gap-1 rounded-lg border border-[var(--brand)]/35 bg-[var(--brand-soft)] px-2.5 py-1 text-[11px] font-medium text-[var(--brand)] transition hover:bg-[var(--brand)] hover:text-white disabled:opacity-45"
                    title={
                      currentProject
                        ? `一键归档到当前项目「${currentProject.name}」书架`
                        : '选择目标项目并归档到项目书架'
                    }
                  >
                    <BookmarkPlus className="h-3.5 w-3.5" />
                    <span>
                      {archiving
                        ? '归档中...'
                        : currentProject
                          ? '归档到当前项目书架'
                          : '归档到项目书架'}
                    </span>
                  </button>
                </div>
              </div>

              {/* 未绑定项目时的目标项目选择弹窗/下拉 */}
              {showProjectPicker && (
                <div className="rounded-xl border border-[var(--brand)]/30 bg-[var(--bg-canvas)] p-2.5 text-xs">
                  <div className="mb-1.5 flex items-center justify-between">
                    <span className="font-medium text-[var(--text-primary)]">
                      选择归档目标项目书架
                    </span>
                    <button
                      type="button"
                      onClick={() => setShowProjectPicker(false)}
                      className="rounded p-0.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                    >
                      <X className="h-3.5 w-3.5" />
                    </button>
                  </div>
                  {projects.length === 0 ? (
                    <p className="text-[11px] text-[var(--text-muted)]">
                      当前暂无活跃项目，请先在左侧「项目与回收站」中创建一个项目。
                    </p>
                  ) : (
                    <div className="flex items-center gap-2">
                      <select
                        value={pickedProjectId}
                        onChange={(e) => setPickedProjectId(e.target.value)}
                        className="min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-xs outline-none focus:border-[var(--brand)]"
                      >
                        {projects.map((p) => (
                          <option key={p.id} value={p.id}>
                            {p.name}
                          </option>
                        ))}
                      </select>
                      <button
                        type="button"
                        onClick={() => void executeArchiveToProject(pickedProjectId)}
                        disabled={!pickedProjectId || archiving}
                        className="shrink-0 rounded-lg bg-[var(--brand)] px-2.5 py-1 text-[11px] font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-45"
                      >
                        确认归档
                      </button>
                    </div>
                  )}
                </div>
              )}

              {/* 409 乐观锁冲突横幅 */}
              {conflictMessage && (
                <div className="rounded-xl border border-rose-500/40 bg-rose-500/10 p-2.5 text-[11px] text-rose-700 dark:text-rose-300">
                  <div className="flex items-start gap-2">
                    <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-rose-500" />
                    <div className="min-w-0 flex-1">
                      <div className="font-semibold">保存冲突（409 乐观锁校验失败）</div>
                      <p className="mt-0.5 leading-relaxed opacity-90">{conflictMessage}</p>
                      <div className="mt-2 flex flex-wrap items-center gap-2">
                        <button
                          type="button"
                          onClick={handleReloadLatest}
                          className="inline-flex items-center gap-1 rounded-lg bg-rose-600 px-2.5 py-1 text-[11px] font-medium text-white hover:bg-rose-700"
                        >
                          <RotateCcw className="h-3 w-3" />
                          <span>重新加载最新内容</span>
                        </button>
                        <button
                          type="button"
                          onClick={() => void handleSaveEdit(true)}
                          disabled={saving}
                          className="inline-flex items-center gap-1 rounded-lg border border-rose-500/40 px-2.5 py-1 text-[11px] font-medium hover:bg-rose-500/15"
                        >
                          <span>强制覆盖保存</span>
                        </button>
                      </div>
                    </div>
                  </div>
                </div>
              )}
            </div>
          )}

          {/* 主内容渲染 / 编辑画布 */}
          <div className="min-h-0 flex-1 overflow-y-auto p-3">
            {loadingContent ? (
              <div className="flex h-full items-center justify-center text-xs text-[var(--text-muted)]">
                <RefreshCw className="mr-2 h-4 w-4 animate-spin text-[var(--brand)]" />
                正在加载产物内容...
              </div>
            ) : loadError ? (
              <div className="flex h-full flex-col items-center justify-center gap-2 p-4 text-center">
                <AlertTriangle className="h-6 w-6 text-rose-500" />
                <div className="text-xs font-medium text-rose-600 dark:text-rose-400">
                  {loadError}
                </div>
                {selectedArtifact && (
                  <button
                    type="button"
                    onClick={() => void loadSelectedArtifact(selectedArtifact)}
                    className="rounded-lg border border-[var(--border-subtle)] px-3 py-1 text-xs hover:bg-[var(--bg-subtle)]"
                  >
                    重试加载
                  </button>
                )}
              </div>
            ) : !selectedArtifact ? null : viewMode === 'edit' && canEditSelected ? (
              <div className="flex h-full flex-col gap-2">
                <textarea
                  value={draftText}
                  onChange={(e) => setDraftText(e.target.value)}
                  onKeyDown={(e) => {
                    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
                      e.preventDefault();
                      if (isDirty && !saving) {
                        void handleSaveEdit(false);
                      }
                    }
                  }}
                  spellCheck={false}
                  className="font-mono-num min-h-0 flex-1 w-full resize-none rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 text-xs leading-relaxed text-[var(--text-primary)] outline-none focus:border-[var(--brand)]"
                  placeholder="在此编辑产物源码..."
                />
                <div className="flex items-center justify-between text-[10px] text-[var(--text-muted)]">
                  <span className="font-mono-num">
                    {draftText.split('\n').length} 行 · {draftText.length} 字符
                  </span>
                  <span>Ctrl/Cmd + S 快速保存（携带 expected_sha256 校验）</span>
                </div>
              </div>
            ) : selectedKind === 'markdown' ? (
              <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-4">
                <MarkdownView content={loadedText} />
              </div>
            ) : selectedKind === 'html' ? (
              <div className="flex h-full flex-col overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-white">
                <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-subtle)] px-3 py-1.5 text-[10px] text-[var(--text-muted)]">
                  <span>
                    HTML 沙箱预览（隔离源 · 支持脚本与表单）
                    {preparingHtml
                      ? ' · 正在解析本地资源...'
                      : htmlPreviewState && htmlPreviewState.inlinedCount > 0
                        ? ` · 已内联 ${htmlPreviewState.inlinedCount} 个本地资源`
                        : ''}
                    {htmlPreviewState && htmlPreviewState.failedResources > 0
                      ? ` · ${htmlPreviewState.failedResources} 个相对资源未能加载`
                      : ''}
                  </span>
                  <button
                    type="button"
                    onClick={() => setViewMode('edit')}
                    className="text-[var(--brand)] hover:underline"
                  >
                    查看源码
                  </button>
                </div>
                <iframe
                  title={`HTML 预览 - ${getArtifactDisplayName(selectedArtifact)}`}
                  srcDoc={htmlPreviewState?.content ?? loadedText}
                  sandbox="allow-scripts allow-forms"
                  className="min-h-[360px] w-full flex-1 border-0 bg-white"
                />
              </div>
            ) : selectedKind === 'image' ? (
              <div className="flex h-full flex-col items-center justify-center rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-4">
                {imageObjectUrl ? (
                  <img
                    src={imageObjectUrl}
                    alt={getArtifactDisplayName(selectedArtifact)}
                    className="max-h-full max-w-full rounded-lg object-contain shadow-xs"
                  />
                ) : (
                  <span className="text-xs text-[var(--text-muted)]">无法预览该图片</span>
                )}
              </div>
            ) : selectedKind === 'json' ? (
              <div className="flex h-full flex-col gap-2">
                <div className="flex items-center justify-between text-[10px] text-[var(--text-muted)]">
                  <span>
                    {jsonPreview?.valid ? '合法 JSON 文档' : '非标准 JSON（按原始文本显示）'}
                  </span>
                  {jsonPreview?.valid && (
                    <button
                      type="button"
                      onClick={() => setPrettyJson((v) => !v)}
                      className="rounded px-1.5 py-0.5 text-[var(--brand)] hover:bg-[var(--brand-soft)]"
                    >
                      {prettyJson ? '切换紧凑原文' : '切换格式化视图'}
                    </button>
                  )}
                </div>
                <div className="min-h-0 flex-1">
                  <CodeViewer
                    content={prettyJson && jsonPreview ? jsonPreview.formatted : loadedText}
                    lang="json"
                  />
                </div>
              </div>
            ) : selectedKind === 'table' ? (
              <CsvTablePreview
                key={`${threadId}:${selectedArtifact.path}`}
                content={loadedText}
                delimiter={detectDelimiterFromPath(selectedArtifact.path, selectedArtifact.mime_type)}
                filename={getArtifactDisplayName(selectedArtifact)}
              />
            ) : selectedKind === 'code' || selectedKind === 'text' ? (
              <CodeViewer
                content={loadedText}
                lang={getFileExtension(selectedArtifact.path) || 'text'}
              />
            ) : (
              <div className="flex h-full flex-col items-center justify-center rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-6 text-center">
                <FileText className="mb-2 h-8 w-8 text-[var(--text-muted)]" />
                <div className="text-xs font-semibold text-[var(--text-primary)]">
                  {getArtifactDisplayName(selectedArtifact)}
                </div>
                <div className="font-mono-num mt-1 text-[11px] text-[var(--text-muted)]">
                  {selectedArtifact.mime_type || 'application/octet-stream'} ·{' '}
                  {formatBytes(selectedArtifact.size)}
                </div>
                <p className="mt-2 text-[11px] text-[var(--text-muted)]">
                  该文件类型为二进制格式，建议在新标签页预览或下载到本地查看。
                </p>
                <div className="mt-3 flex items-center gap-2">
                  <button
                    type="button"
                    onClick={() => void handleOpenInNewTab(selectedArtifact)}
                    className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 text-xs font-medium text-white hover:bg-[var(--brand-hover)]"
                  >
                    <ExternalLink className="h-3.5 w-3.5" />
                    <span>新标签页打开</span>
                  </button>
                  <button
                    type="button"
                    onClick={() => void handleDownloadSingle(selectedArtifact)}
                    className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 text-xs font-medium hover:bg-[var(--bg-subtle)]"
                  >
                    <Download className="h-3.5 w-3.5" />
                    <span>下载文件</span>
                  </button>
                </div>
              </div>
            )}
          </div>
        </div>
      )}
    </aside>
  );
}

function WorkspaceChangesDiffPanel({
  loading,
  error,
  summary,
  changes,
  selectedItem,
  onSelectPath,
  onRetry,
  onOpenInFiles,
  hasArtifact,
}: {
  loading: boolean;
  error: string | null;
  summary?: {
    total_files: number;
    added: number;
    modified: number;
    uploaded?: number;
    additions: number;
    deletions: number;
    ignored_sensitive: number;
    ignored_large: number;
  };
  changes: WorkspaceChangeItem[];
  selectedItem: WorkspaceChangeItem | null;
  onSelectPath: (path: string) => void;
  onRetry: () => void;
  onOpenInFiles: (path: string) => void;
  hasArtifact: (path: string) => boolean;
}) {
  if (loading) {
    return (
      <div className="flex flex-1 items-center justify-center p-6 text-xs text-[var(--text-muted)]">
        <RefreshCw className="mr-2 h-4 w-4 animate-spin text-[var(--brand)]" />
        正在扫描工作区文件变更...
      </div>
    );
  }

  if (error) {
    return (
      <div className="flex flex-1 flex-col items-center justify-center gap-2 p-6 text-center text-xs">
        <AlertTriangle className="h-6 w-6 text-rose-500" />
        <div className="font-medium text-rose-600 dark:text-rose-400">{error}</div>
        <button
          type="button"
          onClick={onRetry}
          className="rounded-lg border border-[var(--border-subtle)] px-3 py-1 hover:bg-[var(--bg-subtle)]"
        >
          重试扫描
        </button>
      </div>
    );
  }

  if (changes.length === 0) {
    return (
      <div className="flex flex-1 flex-col items-center justify-center p-6 text-center">
        <div className="mb-3 flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--bg-subtle)] text-[var(--brand)]">
          <FileDiff className="h-6 w-6" />
        </div>
        <div className="text-xs font-semibold text-[var(--text-primary)]">
          当前工作区暂无文件变更
        </div>
        <p className="mt-1.5 max-w-xs text-[11px] leading-relaxed text-[var(--text-muted)]">
          当研究助手生成产物、修改上传文件或你在面板中编辑保存文件后，将在此自动展示新增/修改列表与行级 Diff。
        </p>
      </div>
    );
  }

  const diffLines = selectedItem?.diff ? selectedItem.diff.split('\n') : [];

  return (
    <div className="flex min-h-0 flex-1 flex-col">
      {/* 变更汇总条 */}
      {summary && (
        <div className="shrink-0 space-y-1.5 border-b border-[var(--border-subtle)] bg-[var(--bg-canvas)]/60 px-3 py-2 text-[11px]">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="font-medium text-[var(--text-primary)]">
              共 {summary.total_files} 个文件（新增 {summary.added} · 修改 {summary.modified}
              {summary.uploaded ? ` · 上传 ${summary.uploaded}` : ''}）
            </span>
            <span className="font-mono-num flex items-center gap-1.5 text-[11px] font-semibold">
              <span className="text-emerald-600 dark:text-emerald-400">+{summary.additions}</span>
              <span className="text-rose-600 dark:text-rose-400">-{summary.deletions}</span>
            </span>
          </div>
          {(summary.ignored_sensitive > 0 || summary.ignored_large > 0) && (
            <div className="flex items-center gap-1.5 text-[10px] text-amber-700 dark:text-amber-300">
              <ShieldAlert className="h-3 w-3 shrink-0" />
              <span>
                安全策略已自动过滤：
                {summary.ignored_sensitive > 0 ? `${summary.ignored_sensitive} 个敏感文件 ` : ''}
                {summary.ignored_large > 0 ? `${summary.ignored_large} 个超大文件(>256KB)` : ''}
              </span>
            </div>
          )}
        </div>
      )}

      {/* 变更文件列表 */}
      <div className="max-h-44 shrink-0 space-y-0.5 overflow-y-auto border-b border-[var(--border-subtle)] bg-[var(--bg-canvas)]/40 p-2">
        {changes.map((item) => {
          const isSelected = selectedItem?.path === item.path;
          const statusMeta =
            item.status === 'modified'
              ? { label: '修改', cls: 'bg-amber-500/15 text-amber-700 dark:text-amber-300' }
              : item.status === 'uploaded'
                ? { label: '上传', cls: 'bg-sky-500/15 text-sky-700 dark:text-sky-300' }
                : { label: '新增', cls: 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300' };

          return (
            <button
              key={item.path}
              type="button"
              onClick={() => onSelectPath(item.path)}
              className={`flex w-full items-center justify-between gap-2 rounded-lg px-2 py-1.5 text-left text-[11px] transition ${
                isSelected
                  ? 'bg-[var(--brand-soft)] font-medium text-[var(--brand)]'
                  : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
              }`}
              title={item.path}
            >
              <span className="flex min-w-0 items-center gap-1.5">
                <span className={`shrink-0 rounded px-1 py-0.5 text-[9px] font-semibold ${statusMeta.cls}`}>
                  {statusMeta.label}
                </span>
                <span className="truncate">{item.path}</span>
              </span>
              <span className="font-mono-num shrink-0 text-[10px]">
                {item.additions > 0 && (
                  <span className="mr-1 text-emerald-600 dark:text-emerald-400">
                    +{item.additions}
                  </span>
                )}
                {item.deletions > 0 && (
                  <span className="text-rose-600 dark:text-rose-400">-{item.deletions}</span>
                )}
                {item.additions === 0 && item.deletions === 0 && (
                  <span className="text-[var(--text-muted)]">{formatBytes(item.size)}</span>
                )}
              </span>
            </button>
          );
        })}
      </div>

      {/* 选中文件的行级 Diff 视图 */}
      {selectedItem && (
        <div className="flex min-h-0 flex-1 flex-col p-3">
          <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
            <div className="min-w-0">
              <div className="truncate text-xs font-semibold text-[var(--text-primary)]">
                {selectedItem.path}
              </div>
              <div className="mt-0.5 text-[10px] text-[var(--text-muted)]">
                {selectedItem.summary} · {formatBytes(selectedItem.size)}
              </div>
            </div>
            {hasArtifact(selectedItem.path) && (
              <button
                type="button"
                onClick={() => onOpenInFiles(selectedItem.path)}
                className="shrink-0 rounded-lg border border-[var(--border-subtle)] px-2 py-1 text-[11px] font-medium text-[var(--brand)] hover:bg-[var(--brand-soft)]"
              >
                预览/编辑文件
              </button>
            )}
          </div>

          {selectedItem.binary ? (
            <div className="flex flex-1 items-center justify-center rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-6 text-center text-xs text-[var(--text-muted)]">
              二进制文件（{selectedItem.mime_type || 'application/octet-stream'}），不展示文本 Diff。
            </div>
          ) : selectedItem.skipped_reason === 'file_too_large' ? (
            <div className="flex flex-1 items-center justify-center rounded-xl border border-dashed border-amber-500/35 bg-amber-500/8 p-6 text-center text-xs text-amber-800 dark:text-amber-200">
              文件体积超过 256 KB，已跳过正文 Diff 生成以保证流畅体验。
            </div>
          ) : !selectedItem.diff ? (
            <div className="flex flex-1 items-center justify-center rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-6 text-center text-xs text-[var(--text-muted)]">
              无文本行级差异
            </div>
          ) : (
            <div className="min-h-0 flex-1 overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[#0f1715] font-mono-num text-[11px] leading-relaxed text-slate-200">
              {diffLines.map((line, idx) => {
                let rowCls = 'px-3 py-0.5 whitespace-pre';
                if (line.startsWith('+++') || line.startsWith('---')) {
                  rowCls += ' bg-slate-800/80 font-semibold text-slate-300';
                } else if (line.startsWith('@@')) {
                  rowCls += ' bg-sky-500/15 text-sky-300';
                } else if (line.startsWith('+')) {
                  rowCls += ' bg-emerald-500/18 text-emerald-200';
                } else if (line.startsWith('-')) {
                  rowCls += ' bg-rose-500/18 text-rose-200';
                } else {
                  rowCls += ' text-slate-300/85';
                }
                return (
                  <div key={idx} className={rowCls}>
                    {line || ' '}
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}
    </div>
  );
}
