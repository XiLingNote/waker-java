import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Brain,
  Check,
  ChevronDown,
  Clock,
  Cpu,
  Eye,
  Gauge,
  Lightbulb,
  Loader2,
  Rocket,
  RotateCcw,
  Search,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Star,
  X,
  Zap,
} from 'lucide-react';
import type {
  AgentSessionMode,
  ModelInfo,
  ReasoningEffort,
  ToolApprovalMode,
} from '../types/waker';
import {
  AGENT_MODE_OPTIONS,
  APPROVAL_MODE_OPTIONS,
  REASONING_EFFORT_OPTIONS,
  filterModels,
  getAgentModeMeta,
  getApprovalModeMeta,
  getReasoningEffortMeta,
  groupModelsForPicker,
  isModeAvailableForModel,
  supportsThinkingModel,
} from '../utils/researchPreferences';

type OpenMenuKind = 'mode' | 'effort' | 'model' | 'approval' | null;

export interface ResearchComposerControlsProps {
  mode: AgentSessionMode;
  onModeChange: (next: AgentSessionMode) => void;
  reasoningEffort: ReasoningEffort;
  onReasoningEffortChange: (next: ReasoningEffort) => void;
  models: readonly ModelInfo[];
  defaultModelName?: string;
  selectedModelName: string;
  activeModel?: ModelInfo | null;
  resolvingModel?: boolean;
  favoriteModels: readonly string[];
  recentModels: readonly string[];
  onModelSelect: (modelName: string) => void;
  onToggleFavoriteModel: (modelName: string) => void;
  approvalMode: ToolApprovalMode;
  onApprovalModeChange: (next: ToolApprovalMode) => void;
  sessionId?: string;
  revokingGrants?: boolean;
  onRevokeSessionGrants: () => void;
  disabled?: boolean;
}

function ModeIcon({ mode, className }: { mode: AgentSessionMode; className?: string }) {
  switch (mode) {
    case 'flash':
      return <Zap className={className} />;
    case 'thinking':
      return <Lightbulb className={className} />;
    case 'pro':
      return <Sparkles className={className} />;
    case 'ultra':
      return <Rocket className={className} />;
  }
}

export function ResearchComposerControls({
  mode,
  onModeChange,
  reasoningEffort,
  onReasoningEffortChange,
  models,
  defaultModelName,
  selectedModelName,
  activeModel,
  resolvingModel = false,
  favoriteModels,
  recentModels,
  onModelSelect,
  onToggleFavoriteModel,
  approvalMode,
  onApprovalModeChange,
  sessionId,
  revokingGrants = false,
  onRevokeSessionGrants,
  disabled = false,
}: ResearchComposerControlsProps) {
  const [openMenu, setOpenMenu] = useState<OpenMenuKind>(null);
  const [hoveredMode, setHoveredMode] = useState<AgentSessionMode | null>(null);
  const [modeTriggerHovered, setModeTriggerHovered] = useState(false);
  const [modelQuery, setModelQuery] = useState('');
  const [providerFilter, setProviderFilter] = useState('');

  const containerRef = useRef<HTMLDivElement | null>(null);
  const searchInputRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    if (!openMenu) return;
    const handlePointerDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpenMenu(null);
      }
    };
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setOpenMenu(null);
      }
    };
    document.addEventListener('mousedown', handlePointerDown);
    window.addEventListener('keydown', handleKeyDown);
    return () => {
      document.removeEventListener('mousedown', handlePointerDown);
      window.removeEventListener('keydown', handleKeyDown);
    };
  }, [openMenu]);

  useEffect(() => {
    if (openMenu === 'model') {
      window.setTimeout(() => searchInputRef.current?.focus(), 0);
    } else {
      setHoveredMode(null);
    }
  }, [openMenu]);

  const providerNames = useMemo(
    () =>
      Array.from(
        new Set(models.map((m) => m.provider).filter((p): p is string => Boolean(p && p.trim()))),
      ),
    [models],
  );

  useEffect(() => {
    if (providerFilter && !providerNames.includes(providerFilter)) {
      setProviderFilter('');
    }
  }, [providerFilter, providerNames]);

  const filteredModels = useMemo(
    () => filterModels(models, modelQuery, providerFilter),
    [models, modelQuery, providerFilter],
  );

  const groupedModels = useMemo(
    () => groupModelsForPicker(filteredModels, favoriteModels, recentModels),
    [filteredModels, favoriteModels, recentModels],
  );

  const modeMeta = getAgentModeMeta(mode);
  const effortMeta = getReasoningEffortMeta(reasoningEffort);
  const approvalMeta = getApprovalModeMeta(approvalMode);
  const thinkingSupported = supportsThinkingModel(activeModel);
  const activeGuideMode = hoveredMode ?? mode;
  const activeGuideMeta = getAgentModeMeta(activeGuideMode);

  const effectiveSelectedModelName = selectedModelName || defaultModelName || models[0]?.name || '';
  const selectedModelDisplay =
    activeModel?.display_name ||
    models.find((m) => m.name === effectiveSelectedModelName)?.display_name ||
    effectiveSelectedModelName ||
    '默认模型';

  const toggleMenu = (kind: Exclude<OpenMenuKind, null>) => {
    if (disabled) return;
    setOpenMenu((prev) => (prev === kind ? null : kind));
  };

  const renderModelSection = (
    heading: string,
    sectionModels: readonly ModelInfo[],
    icon?: React.ReactNode,
  ) => {
    if (sectionModels.length === 0) return null;
    return (
      <div key={heading} className="py-1">
        <div className="flex items-center gap-1 px-2.5 py-1 text-[10px] font-semibold uppercase tracking-wide text-[var(--text-muted)]">
          {icon}
          <span>{heading}</span>
        </div>
        <div className="space-y-0.5 px-1">
          {sectionModels.map((model) => {
            const isSelected = model.name === effectiveSelectedModelName;
            const isFav = favoriteModels.includes(model.name);
            return (
              <div
                key={model.name}
                className={`flex items-center gap-1 rounded-lg px-1.5 py-1 transition ${
                  isSelected
                    ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                    : 'hover:bg-[var(--bg-subtle)]'
                }`}
              >
                <button
                  type="button"
                  onClick={() => {
                    onModelSelect(model.name);
                    setOpenMenu(null);
                  }}
                  className="flex min-w-0 flex-1 items-center justify-between gap-2 text-left"
                >
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-1.5">
                      <span className="truncate text-xs font-medium">
                        {model.display_name || model.name}
                      </span>
                      {model.is_default && (
                        <span className="rounded bg-[var(--bg-subtle)] px-1 py-0.2 text-[9px] text-[var(--text-muted)]">
                          默认
                        </span>
                      )}
                    </div>
                    <div className="font-mono-num flex items-center gap-1.5 truncate text-[10px] text-[var(--text-muted)]">
                      <span className="truncate">{model.name}</span>
                      <span>·</span>
                      <span>{model.provider}</span>
                    </div>
                  </div>
                  <div className="flex shrink-0 items-center gap-1">
                    {model.supports_thinking && (
                      <span
                        className="rounded bg-indigo-500/10 p-0.5 text-indigo-600 dark:text-indigo-300"
                        title="支持深度思考"
                      >
                        <Brain className="h-2.5 w-2.5" />
                      </span>
                    )}
                    {model.supports_vision && (
                      <span
                        className="rounded bg-emerald-500/10 p-0.5 text-emerald-600 dark:text-emerald-300"
                        title="支持视觉输入"
                      >
                        <Eye className="h-2.5 w-2.5" />
                      </span>
                    )}
                    {isSelected && <Check className="h-3.5 w-3.5 shrink-0" />}
                  </div>
                </button>
                <button
                  type="button"
                  aria-label={`收藏 ${model.display_name || model.name}`}
                  aria-pressed={isFav}
                  onClick={(e) => {
                    e.stopPropagation();
                    onToggleFavoriteModel(model.name);
                  }}
                  className={`rounded-md p-1 transition hover:bg-[var(--bg-surface)] ${
                    isFav ? 'text-amber-500' : 'text-[var(--text-muted)]'
                  }`}
                  title={isFav ? '取消收藏' : '收藏模型'}
                >
                  <Star className={`h-3 w-3 ${isFav ? 'fill-current' : ''}`} />
                </button>
              </div>
            );
          })}
        </div>
      </div>
    );
  };

  return (
    <div ref={containerRef} className="relative flex flex-wrap items-center gap-1.5">
      {/* 1. 会话 4 档分级下拉菜单 (flash / thinking / pro / ultra) */}
      <div
        className="relative"
        onMouseEnter={() => setModeTriggerHovered(true)}
        onMouseLeave={() => setModeTriggerHovered(false)}
      >
        <button
          type="button"
          disabled={disabled}
          aria-haspopup="menu"
          aria-expanded={openMenu === 'mode'}
          aria-label={`会话模式：${modeMeta.label}`}
          onClick={() => toggleMenu('mode')}
          className={`inline-flex items-center gap-1 rounded-lg border px-2 py-1 text-[11px] font-medium transition disabled:opacity-50 ${
            mode === 'ultra'
              ? 'border-violet-500/40 bg-violet-500/10 text-violet-700 dark:text-violet-300'
              : mode === 'pro'
                ? 'border-[var(--brand)]/40 bg-[var(--brand-soft)] text-[var(--brand)]'
                : mode === 'thinking'
                  ? 'border-indigo-500/35 bg-indigo-500/10 text-indigo-700 dark:text-indigo-300'
                  : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
          }`}
          title={`${modeMeta.label}：${modeMeta.description}`}
        >
          <ModeIcon mode={mode} className="h-3 w-3 shrink-0" />
          <span>{modeMeta.shortLabel}</span>
          <ChevronDown className="h-3 w-3 opacity-70" />
        </button>

        {/* 悬停 ModeHoverGuide 浮层（菜单关闭时展示） */}
        {modeTriggerHovered && openMenu !== 'mode' && (
          <div
            role="tooltip"
            className="pointer-events-none absolute bottom-full left-0 z-40 mb-1.5 w-64 rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] p-2.5 text-[11px] shadow-lg"
          >
            <div className="flex items-center gap-1.5 font-semibold text-[var(--text-primary)]">
              <ModeIcon mode={mode} className="h-3.5 w-3.5 text-[var(--brand)]" />
              <span>{modeMeta.label}模式</span>
            </div>
            <p className="mt-1 leading-relaxed text-[var(--text-secondary)]">
              {modeMeta.description}
            </p>
            <p className="mt-1 text-[10px] leading-relaxed text-[var(--text-muted)]">
              {modeMeta.guidance}
            </p>
          </div>
        )}

        {openMenu === 'mode' && (
          <div
            role="menu"
            aria-label="选择会话分级模式"
            className="absolute bottom-full left-0 z-50 mb-1.5 w-80 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-xl"
          >
            <div className="border-b border-[var(--border-subtle)] px-3 py-2">
              <div className="text-[11px] font-semibold text-[var(--text-primary)]">
                会话执行分级
              </div>
              {!thinkingSupported && (
                <div className="mt-0.5 text-[10px] text-amber-600 dark:text-amber-300">
                  当前模型不支持深度思考，已自动约束为闪速模式
                </div>
              )}
            </div>
            <div className="space-y-0.5 p-1.5">
              {AGENT_MODE_OPTIONS.map((opt) => {
                const available = isModeAvailableForModel(opt.value, activeModel);
                const selected = mode === opt.value;
                return (
                  <button
                    key={opt.value}
                    type="button"
                    role="menuitemradio"
                    aria-checked={selected}
                    disabled={!available}
                    onMouseEnter={() => setHoveredMode(opt.value)}
                    onFocus={() => setHoveredMode(opt.value)}
                    onClick={() => {
                      if (!available) return;
                      onModeChange(opt.value);
                      setOpenMenu(null);
                    }}
                    className={`flex w-full items-start gap-2.5 rounded-lg px-2.5 py-2 text-left transition ${
                      selected
                        ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                        : available
                          ? 'hover:bg-[var(--bg-subtle)]'
                          : 'cursor-not-allowed opacity-45'
                    }`}
                  >
                    <ModeIcon mode={opt.value} className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center justify-between gap-1">
                        <span className="text-xs font-semibold">{opt.label}</span>
                        {selected && <Check className="h-3.5 w-3.5 shrink-0" />}
                      </div>
                      <div className="mt-0.5 text-[11px] leading-snug text-[var(--text-muted)]">
                        {opt.description}
                      </div>
                    </div>
                  </button>
                );
              })}
            </div>
            <div className="border-t border-[var(--border-subtle)] bg-[var(--bg-canvas)]/70 px-3 py-2 text-[10px] leading-relaxed text-[var(--text-muted)]">
              <span className="font-semibold text-[var(--text-secondary)]">
                {activeGuideMeta.label}说明：
              </span>
              {activeGuideMeta.guidance}
            </div>
          </div>
        )}
      </div>

      {/* 2. 推理深度下拉选择 (minimal / low / medium / high) */}
      <div className="relative">
        <button
          type="button"
          disabled={disabled}
          aria-haspopup="menu"
          aria-expanded={openMenu === 'effort'}
          aria-label={`推理深度：${effortMeta.label}`}
          onClick={() => toggleMenu('effort')}
          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--text-secondary)] transition hover:bg-[var(--bg-subtle)] disabled:opacity-50"
          title={`推理深度：${effortMeta.label}（${effortMeta.description}）`}
        >
          <Gauge className="h-3 w-3 shrink-0 text-[var(--text-muted)]" />
          <span>深度·{effortMeta.label}</span>
          <ChevronDown className="h-3 w-3 opacity-70" />
        </button>

        {openMenu === 'effort' && (
          <div
            role="menu"
            aria-label="选择推理深度"
            className="absolute bottom-full left-0 z-50 mb-1.5 w-72 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-xl"
          >
            <div className="border-b border-[var(--border-subtle)] px-3 py-2">
              <div className="text-[11px] font-semibold text-[var(--text-primary)]">推理深度</div>
              <div className="mt-0.5 text-[10px] text-[var(--text-muted)]">
                用于偏好记录与本机上下文推演提示（不向网关透传不兼容参数）
              </div>
            </div>
            <div className="space-y-0.5 p-1.5">
              {REASONING_EFFORT_OPTIONS.map((opt) => {
                const selected = reasoningEffort === opt.value;
                return (
                  <button
                    key={opt.value}
                    type="button"
                    role="menuitemradio"
                    aria-checked={selected}
                    onClick={() => {
                      onReasoningEffortChange(opt.value);
                      setOpenMenu(null);
                    }}
                    className={`flex w-full items-start justify-between gap-2 rounded-lg px-2.5 py-1.5 text-left transition ${
                      selected
                        ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                        : 'hover:bg-[var(--bg-subtle)]'
                    }`}
                  >
                    <div className="min-w-0">
                      <div className="text-xs font-medium">{opt.label}</div>
                      <div className="text-[10px] text-[var(--text-muted)]">{opt.description}</div>
                    </div>
                    {selected && <Check className="mt-0.5 h-3.5 w-3.5 shrink-0" />}
                  </button>
                );
              })}
            </div>
          </div>
        )}
      </div>

      {/* 3. 对话级模型选择器弹窗/下拉 */}
      <div className="relative">
        <button
          type="button"
          disabled={disabled}
          aria-haspopup="dialog"
          aria-expanded={openMenu === 'model'}
          aria-label={`选择对话模型：${selectedModelDisplay}`}
          onClick={() => toggleMenu('model')}
          className="inline-flex max-w-48 items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--text-secondary)] transition hover:bg-[var(--bg-subtle)] disabled:opacity-50"
          title={`当前模型：${selectedModelDisplay} (${effectiveSelectedModelName})`}
        >
          {resolvingModel ? (
            <Loader2 className="h-3 w-3 shrink-0 animate-spin text-[var(--brand)]" />
          ) : (
            <Cpu className="h-3 w-3 shrink-0 text-[var(--brand)]" />
          )}
          <span className="truncate">{selectedModelDisplay}</span>
          <ChevronDown className="h-3 w-3 shrink-0 opacity-70" />
        </button>

        {openMenu === 'model' && (
          <div
            role="dialog"
            aria-label="选择对话模型"
            className="absolute bottom-full left-0 z-50 mb-1.5 flex max-h-88 w-80 max-w-[calc(100vw-2rem)] flex-col overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-xl"
          >
            <div className="shrink-0 space-y-1.5 border-b border-[var(--border-subtle)] p-2">
              <div className="flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2 py-1 focus-within:border-[var(--brand)]">
                <Search className="h-3.5 w-3.5 shrink-0 text-[var(--text-muted)]" />
                <input
                  ref={searchInputRef}
                  type="text"
                  value={modelQuery}
                  onChange={(e) => setModelQuery(e.target.value)}
                  placeholder="搜索模型名称或 ID..."
                  className="min-w-0 flex-1 bg-transparent text-xs outline-none"
                />
                {modelQuery && (
                  <button
                    type="button"
                    onClick={() => setModelQuery('')}
                    className="text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                    aria-label="清空模型搜索"
                  >
                    <X className="h-3 w-3" />
                  </button>
                )}
              </div>

              {providerNames.length > 0 && (
                <div className="flex flex-wrap items-center gap-1">
                  <button
                    type="button"
                    onClick={() => setProviderFilter('')}
                    className={`rounded-md px-2 py-0.5 text-[10px] font-medium transition ${
                      providerFilter === ''
                        ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                        : 'bg-[var(--bg-subtle)] text-[var(--text-muted)] hover:text-[var(--text-primary)]'
                    }`}
                  >
                    全部渠道 ({models.length})
                  </button>
                  {providerNames.map((prov) => (
                    <button
                      key={prov}
                      type="button"
                      onClick={() => setProviderFilter(prov)}
                      className={`rounded-md px-2 py-0.5 text-[10px] font-medium transition ${
                        providerFilter === prov
                          ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'bg-[var(--bg-subtle)] text-[var(--text-muted)] hover:text-[var(--text-primary)]'
                      }`}
                    >
                      {prov}
                    </button>
                  ))}
                </div>
              )}
            </div>

            <div className="min-h-0 flex-1 overflow-y-auto py-1">
              {filteredModels.length === 0 ? (
                <div className="px-3 py-6 text-center text-xs text-[var(--text-muted)]">
                  {modelQuery || providerFilter ? '没有匹配的模型' : '暂无可用模型'}
                </div>
              ) : (
                <>
                  {renderModelSection(
                    '收藏',
                    groupedModels.favorites,
                    <Star className="h-3 w-3 text-amber-500" />,
                  )}
                  {renderModelSection(
                    '最近使用',
                    groupedModels.recent,
                    <Clock className="h-3 w-3 text-[var(--text-muted)]" />,
                  )}
                  {renderModelSection(
                    groupedModels.favorites.length > 0 || groupedModels.recent.length > 0
                      ? '其他模型'
                      : '全部模型',
                    groupedModels.others,
                  )}
                </>
              )}
            </div>
          </div>
        )}
      </div>

      {/* 4. 工具权限模式下拉 (ask / auto / full + 撤销本会话授权) */}
      <div className="relative">
        <button
          type="button"
          disabled={disabled}
          aria-haspopup="menu"
          aria-expanded={openMenu === 'approval'}
          aria-label={`工具权限：${approvalMeta.label}`}
          onClick={() => toggleMenu('approval')}
          className={`inline-flex items-center gap-1 rounded-lg border px-2 py-1 text-[11px] font-medium transition disabled:opacity-50 ${
            approvalMode === 'full'
              ? 'border-rose-500/40 bg-rose-500/10 text-rose-600 dark:text-rose-300'
              : approvalMode === 'ask'
                ? 'border-amber-500/40 bg-amber-500/10 text-amber-700 dark:text-amber-300'
                : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
          }`}
          title={`工具权限：${approvalMeta.label} — ${approvalMeta.description}`}
        >
          {approvalMode === 'full' ? (
            <ShieldAlert className="h-3 w-3 shrink-0" />
          ) : (
            <ShieldCheck className="h-3 w-3 shrink-0" />
          )}
          <span>{approvalMeta.label}</span>
          <ChevronDown className="h-3 w-3 opacity-70" />
        </button>

        {openMenu === 'approval' && (
          <div
            role="menu"
            aria-label="选择工具权限模式"
            className="absolute bottom-full right-0 z-50 mb-1.5 w-80 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-xl sm:left-0 sm:right-auto"
          >
            <div className="border-b border-[var(--border-subtle)] px-3 py-2 text-[11px] font-semibold text-[var(--text-primary)]">
              工具权限模式
            </div>
            <div className="space-y-0.5 p-1.5">
              {APPROVAL_MODE_OPTIONS.map((opt) => {
                const selected = approvalMode === opt.value;
                return (
                  <button
                    key={opt.value}
                    type="button"
                    role="menuitemradio"
                    aria-checked={selected}
                    onClick={() => {
                      onApprovalModeChange(opt.value);
                      setOpenMenu(null);
                    }}
                    className={`flex w-full items-start justify-between gap-2 rounded-lg px-2.5 py-2 text-left transition ${
                      selected
                        ? opt.dangerous
                          ? 'bg-rose-500/12 text-rose-600 dark:text-rose-300'
                          : 'bg-[var(--brand-soft)] text-[var(--brand)]'
                        : 'hover:bg-[var(--bg-subtle)]'
                    }`}
                  >
                    <div className="min-w-0">
                      <div
                        className={`text-xs font-semibold ${
                          opt.dangerous ? 'text-rose-600 dark:text-rose-400' : ''
                        }`}
                      >
                        {opt.label}
                      </div>
                      <div className="mt-0.5 text-[10px] leading-relaxed text-[var(--text-muted)]">
                        {opt.description}
                      </div>
                    </div>
                    {selected && <Check className="mt-0.5 h-3.5 w-3.5 shrink-0" />}
                  </button>
                );
              })}
            </div>

            {sessionId && (
              <div className="border-t border-[var(--border-subtle)] p-1.5">
                <button
                  type="button"
                  role="menuitem"
                  disabled={revokingGrants}
                  onClick={() => {
                    onRevokeSessionGrants();
                    setOpenMenu(null);
                  }}
                  className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-xs font-medium text-rose-600 transition hover:bg-rose-500/10 disabled:opacity-50 dark:text-rose-400"
                >
                  {revokingGrants ? (
                    <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <RotateCcw className="h-3.5 w-3.5" />
                  )}
                  <span>撤销本会话授权</span>
                </button>
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
}
