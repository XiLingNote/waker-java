import { useEffect, useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  Bell,
  Check,
  ChevronDown,
  ChevronRight,
  Copy,
  Eye,
  EyeOff,
  Link2,
  QrCode,
  Radio,
  RefreshCw,
  RotateCw,
  ShieldAlert,
  SlidersHorizontal,
  Trash2,
  Users,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import type { ChannelProviderItem, WechatQrSession } from '../types/waker';
import {
  buildInitialChannelFormValues,
  extractChannelDiagnostics,
  getChannelPlatformMeta,
  getProviderConnectionBadge,
  getProviderRunBadge,
  isMaskedSecretValue,
  prepareChannelFormSubmission,
} from '../utils/channelFormHelpers';
import { PlatformIcon } from './PlatformIcon';
import { StatusBadge } from './StatusBadge';
import { useToast } from './ToastProvider';

interface ImChannelsPanelProps {
  isAdmin: boolean;
}

interface ConnectCodeDisplay {
  provider: string;
  code: string;
  instruction: string;
  expiresIn?: number;
}

export function ImChannelsPanel({ isAdmin }: ImChannelsPanelProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const {
    data: providersData,
    isFetching: fetchingProviders,
    refetch: refetchProviders,
  } = useQuery({
    queryKey: ['channel-providers'],
    queryFn: wakerApi.listChannelProviders,
  });

  const {
    data: connections = [],
    isFetching: fetchingConnections,
    refetch: refetchConnections,
  } = useQuery({
    queryKey: ['channel-connections'],
    queryFn: wakerApi.listChannelConnections,
  });

  const {
    data: channelStatus,
    isFetching: fetchingStatus,
    refetch: refetchStatus,
  } = useQuery({
    queryKey: ['channels-status'],
    queryFn: wakerApi.getChannelsStatus,
  });

  const providers = providersData?.providers ?? [];

  const [selectedProviderKey, setSelectedProviderKey] = useState<string>('');
  const [formValues, setFormValues] = useState<Record<string, string>>({});
  const [formDirty, setFormDirty] = useState(false);
  const [revealedFields, setRevealedFields] = useState<Record<string, boolean>>({});
  const [savingProvider, setSavingProvider] = useState<string | null>(null);
  const [restartingProvider, setRestartingProvider] = useState<string | null>(null);
  const [clearingProvider, setClearingProvider] = useState<string | null>(null);
  const [confirmClearProvider, setConfirmClearProvider] = useState<string | null>(null);

  // /connect 绑定码状态
  const [connectTargetProvider, setConnectTargetProvider] = useState<string>('');
  const [connectGroup, setConnectGroup] = useState('');
  const [generatingConnect, setGeneratingConnect] = useState(false);
  const [connectCodeInfo, setConnectCodeInfo] = useState<ConnectCodeDisplay | null>(null);
  const [copiedCode, setCopiedCode] = useState(false);

  // 微信 iLink 扫码快捷登录状态
  const [wxQrSession, setWxQrSession] = useState<WechatQrSession | null>(null);
  const [wxVerifyCode, setWxVerifyCode] = useState('');
  const [wxPolling, setWxPolling] = useState(false);

  // 诊断 JSON 折叠状态
  const [showRawDiagnostics, setShowRawDiagnostics] = useState(false);

  const selectedProvider: ChannelProviderItem | undefined = useMemo(() => {
    if (providers.length === 0) return undefined;
    return providers.find((p) => p.provider === selectedProviderKey) ?? providers[0];
  }, [providers, selectedProviderKey]);

  // 默认选中第一个通道
  useEffect(() => {
    if (providers.length === 0) return;
    if (!selectedProviderKey || !providers.some((p) => p.provider === selectedProviderKey)) {
      setSelectedProviderKey(providers[0].provider);
    }
  }, [providers, selectedProviderKey]);

  // 默认选择第一个可连接的通道用于 /connect
  const connectableProviders = useMemo(
    () => providers.filter((p) => Boolean(p.connectable)),
    [providers],
  );

  useEffect(() => {
    if (providers.length === 0) return;
    if (
      connectTargetProvider &&
      connectableProviders.some((p) => p.provider === connectTargetProvider)
    ) {
      return;
    }
    const next = connectableProviders[0]?.provider ?? providers[0]?.provider ?? '';
    setConnectTargetProvider(next);
  }, [providers, connectableProviders, connectTargetProvider]);

  // 同步选中通道的动态表单初值（用户未修改时自动跟随最新后端回显）
  useEffect(() => {
    if (!selectedProvider) return;
    if (!formDirty) {
      setFormValues(buildInitialChannelFormValues(selectedProvider));
    }
  }, [selectedProvider, formDirty]);

  const diagnosticRows = useMemo(
    () => extractChannelDiagnostics(channelStatus),
    [channelStatus],
  );

  const isRefreshing = fetchingProviders || fetchingConnections || fetchingStatus;

  const invalidateChannelQueries = () => {
    void queryClient.invalidateQueries({ queryKey: ['channel-providers'] });
    void queryClient.invalidateQueries({ queryKey: ['channels-status'] });
    void queryClient.invalidateQueries({ queryKey: ['channel-connections'] });
  };

  const handleRefreshAll = () => {
    void refetchProviders();
    void refetchConnections();
    void refetchStatus();
  };

  const handleSelectProvider = (provider: ChannelProviderItem) => {
    if (provider.provider === selectedProvider?.provider) return;
    setSelectedProviderKey(provider.provider);
    setFormValues(buildInitialChannelFormValues(provider));
    setFormDirty(false);
    setRevealedFields({});
    setConfirmClearProvider(null);
  };

  const handleSaveRuntimeConfig = async () => {
    if (!selectedProvider) return;
    const fields = selectedProvider.credential_fields ?? [];
    const { payload, missingRequired } = prepareChannelFormSubmission(fields, formValues);

    if (missingRequired.length > 0) {
      notify(
        `请填写必填项：${missingRequired.map((f) => f.label).join('、')}`,
        'error',
      );
      return;
    }

    const meta = getChannelPlatformMeta(selectedProvider.provider, selectedProvider.display_name);
    setSavingProvider(selectedProvider.provider);
    try {
      await wakerApi.configureChannelRuntime(selectedProvider.provider, payload);
      setFormDirty(false);
      notify(`${meta.shortLabel} 运行时凭据已加密保存并触发启动`);
      invalidateChannelQueries();
    } catch (err) {
      notify(
        err instanceof Error ? err.message : `保存 ${meta.shortLabel} 配置失败`,
        'error',
      );
    } finally {
      setSavingProvider(null);
    }
  };

  const handleClearRuntimeConfig = async (provider: ChannelProviderItem) => {
    const meta = getChannelPlatformMeta(provider.provider, provider.display_name);
    setClearingProvider(provider.provider);
    try {
      await wakerApi.clearChannelRuntime(provider.provider);
      setConfirmClearProvider(null);
      if (provider.provider === selectedProvider?.provider) {
        setFormDirty(false);
      }
      notify(`已清除 ${meta.shortLabel} 的运行时凭据`);
      invalidateChannelQueries();
    } catch (err) {
      notify(
        err instanceof Error ? err.message : `清除 ${meta.shortLabel} 凭据失败`,
        'error',
      );
    } finally {
      setClearingProvider(null);
    }
  };

  const handleRestartChannel = async (provider: ChannelProviderItem) => {
    const meta = getChannelPlatformMeta(provider.provider, provider.display_name);
    setRestartingProvider(provider.provider);
    try {
      const res = await wakerApi.restartChannel(provider.provider);
      notify(res.message || `${meta.shortLabel} 通道已触发重启`);
      invalidateChannelQueries();
    } catch (err) {
      notify(
        err instanceof Error ? err.message : `重启 ${meta.shortLabel} 通道失败`,
        'error',
      );
    } finally {
      setRestartingProvider(null);
    }
  };

  const handleCreateConnectCode = async (providerKey: string) => {
    if (!providerKey) return;
    setGeneratingConnect(true);
    try {
      const res = await wakerApi.createConnectCode(providerKey, connectGroup.trim() || undefined);
      setConnectCodeInfo({
        provider: res.provider || providerKey,
        code: res.code,
        instruction: res.instruction,
        expiresIn: res.expires_in,
      });
      setCopiedCode(false);
      const meta = getChannelPlatformMeta(res.provider || providerKey);
      notify(`已生成 ${meta.shortLabel} 绑定码：${res.code}`);
    } catch (err) {
      notify(err instanceof Error ? err.message : '生成绑定码失败', 'error');
    } finally {
      setGeneratingConnect(false);
    }
  };

  const handleDisconnect = async (connectionId: string) => {
    try {
      await wakerApi.disconnectChannelConnection(connectionId);
      notify('已解绑该 IM 会话连接');
      invalidateChannelQueries();
    } catch (err) {
      notify(err instanceof Error ? err.message : '解绑失败', 'error');
    }
  };

  // 微信 iLink 扫码登录逻辑（保留原有完整闭环）
  const handleStartWechatQr = async () => {
    try {
      const res = await wakerApi.startWechatQrLogin();
      setWxQrSession(res);
      setWxVerifyCode('');
      notify('微信 iLink 扫码会话已创建，请扫码后点击轮询状态', 'info');
    } catch (err) {
      notify(err instanceof Error ? err.message : '启动微信扫码失败', 'error');
    }
  };

  const handlePollWechatQr = async (submitVerifyCode = false) => {
    const sid = wxQrSession?.id;
    if (!sid || wxPolling) return;
    const codeToSend = submitVerifyCode ? wxVerifyCode.trim() : undefined;
    if (submitVerifyCode && !/^[0-9]{1,16}$/.test(codeToSend ?? '')) {
      notify('请输入有效的数字二次验证码（1-16 位）', 'error');
      return;
    }
    setWxPolling(true);
    try {
      const res = await wakerApi.pollWechatQrLogin(sid, codeToSend);
      setWxQrSession(res);
      if (res.status === 'confirmed' || res.status === 'connected') {
        setWxVerifyCode('');
        setFormDirty(false);
        notify('微信 iLink 登录并启动成功');
        invalidateChannelQueries();
      } else if (res.status === 'verification_required') {
        notify('需要输入微信二次安全验证码后继续完成登录', 'info');
      } else if (res.status === 'expired' || res.status === 'failed') {
        notify(res.error || `扫码会话已结束（${res.status}），请重新生成二维码`, 'error');
      } else {
        notify(`当前扫码状态：${String(res.status ?? 'pending')}`, 'info');
      }
    } catch (err) {
      notify(err instanceof Error ? err.message : '轮询失败', 'error');
    } finally {
      setWxPolling(false);
    }
  };

  const handleCancelWechatQr = async () => {
    const sid = wxQrSession?.id;
    if (!sid) return;
    try {
      await wakerApi.cancelWechatQrLogin(sid);
      setWxQrSession(null);
      setWxVerifyCode('');
      notify('已取消当前微信扫码会话', 'info');
    } catch (err) {
      notify(err instanceof Error ? err.message : '取消扫码会话失败', 'error');
    }
  };

  const selectedMeta = selectedProvider
    ? getChannelPlatformMeta(selectedProvider.provider, selectedProvider.display_name)
    : null;
  const selectedFields = selectedProvider?.credential_fields ?? [];
  const connectTargetInfo = providers.find((p) => p.provider === connectTargetProvider);

  return (
    <div className="space-y-5">
      {/* 1. 通道总览卡片网格 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <div className="flex items-center gap-2">
              <Radio className="h-4 w-4 text-[var(--brand)]" />
              <h3 className="text-sm font-semibold">统一多平台 IM 通道</h3>
              <StatusBadge
                status={providersData?.enabled ? 'active' : 'disabled'}
                label={providersData?.enabled ? '渠道网关已启用' : '渠道网关未启用'}
              />
            </div>
            <p className="mt-1 text-xs text-[var(--text-muted)]">
              统一管理钉钉、飞书与微信机器人长连接，选择任意平台卡片展开配置凭据或执行启停维护。
            </p>
          </div>
          <button
            type="button"
            disabled={isRefreshing}
            onClick={handleRefreshAll}
            className="inline-flex items-center gap-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 text-xs font-medium text-[var(--text-secondary)] transition hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
          >
            <RefreshCw className={`h-3.5 w-3.5 ${isRefreshing ? 'animate-spin' : ''}`} />
            刷新状态
          </button>
        </div>

        {providers.length === 0 ? (
          <div className="rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-6 text-center text-xs text-[var(--text-muted)]">
            正在加载 IM 通道列表，或后端尚未注册可用通道...
          </div>
        ) : (
          <div className="grid grid-cols-1 gap-3 md:grid-cols-3">
            {providers.map((p) => {
              const meta = getChannelPlatformMeta(p.provider, p.display_name);
              const runBadge = getProviderRunBadge(p);
              const connBadge = getProviderConnectionBadge(p.connection_status);
              const isSelected = selectedProvider?.provider === p.provider;
              const isRestarting = restartingProvider === p.provider;
              const isClearing = clearingProvider === p.provider;
              const confirmingClear = confirmClearProvider === p.provider;

              return (
                <div
                  key={p.provider}
                  role="button"
                  tabIndex={0}
                  onClick={() => handleSelectProvider(p)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      handleSelectProvider(p);
                    }
                  }}
                  className={`flex flex-col justify-between rounded-xl border p-4 text-left text-xs transition cursor-pointer ${
                    isSelected
                      ? 'border-[var(--brand)] bg-[var(--brand-soft)]/40 ring-1 ring-[var(--brand)]/25'
                      : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] hover:border-[var(--brand)]/50'
                  }`}
                >
                  <div className="space-y-2.5">
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0">
                        <div className="flex items-center gap-2">
                          <PlatformIcon platform={p.provider} size={22} />
                          <span className="truncate font-semibold text-[var(--text-primary)]">
                            {meta.title}
                          </span>
                        </div>
                      </div>
                    </div>

                    <div className="flex flex-wrap items-center gap-1.5">
                      <StatusBadge status={runBadge.status} label={runBadge.label} />
                      <StatusBadge status={connBadge.status} label={connBadge.label} />
                    </div>

                    {p.description && (
                      <p className="text-[11px] leading-relaxed text-[var(--text-secondary)]">
                        {p.description}
                      </p>
                    )}

                    {(p.proactive_notifications || p.proactive_group_notifications) && (
                      <div className="flex flex-wrap gap-1.5 pt-0.5">
                        {p.proactive_notifications && (
                          <span className="inline-flex items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] text-[var(--text-secondary)]">
                            <Bell className="h-2.5 w-2.5 text-[var(--brand)]" />
                            支持主动私信
                          </span>
                        )}
                        {p.proactive_group_notifications && (
                          <span className="inline-flex items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] text-[var(--text-secondary)]">
                            <Users className="h-2.5 w-2.5 text-[var(--brand)]" />
                            支持群聊推送
                          </span>
                        )}
                      </div>
                    )}

                    {p.unavailable_reason && (
                      <div className="rounded-lg bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-700 dark:text-amber-300">
                        {p.unavailable_reason}
                      </div>
                    )}
                  </div>

                  <div
                    className="mt-3.5 flex flex-wrap items-center justify-between gap-1.5 border-t border-[var(--border-subtle)] pt-3"
                    onClick={(e) => e.stopPropagation()}
                  >
                    <button
                      type="button"
                      onClick={() => handleSelectProvider(p)}
                      className={`inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11px] font-medium transition ${
                        isSelected
                          ? 'bg-[var(--brand)] text-white'
                          : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]'
                      }`}
                    >
                      <SlidersHorizontal className="h-3 w-3" />
                      {isSelected ? '当前配置中' : '配置'}
                    </button>

                    {isAdmin && (
                      <div className="flex items-center gap-1.5">
                        <button
                          type="button"
                          disabled={isRestarting}
                          onClick={() => void handleRestartChannel(p)}
                          title="重启该通道"
                          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
                        >
                          <RotateCw
                            className={`h-3 w-3 ${isRestarting ? 'animate-spin' : ''}`}
                          />
                          重启
                        </button>
                        {p.configured &&
                          (confirmingClear ? (
                            <div className="inline-flex items-center gap-1">
                              <button
                                type="button"
                                disabled={isClearing}
                                onClick={() => void handleClearRuntimeConfig(p)}
                                className="rounded-lg bg-rose-600 px-2 py-1 text-[11px] font-medium text-white hover:bg-rose-700 disabled:opacity-50"
                              >
                                {isClearing ? '清除中...' : '确认清除'}
                              </button>
                              <button
                                type="button"
                                onClick={() => setConfirmClearProvider(null)}
                                className="rounded-lg border border-[var(--border-subtle)] px-1.5 py-1 text-[11px] text-[var(--text-muted)] hover:bg-[var(--bg-surface)]"
                              >
                                取消
                              </button>
                            </div>
                          ) : (
                            <button
                              type="button"
                              onClick={() => setConfirmClearProvider(p.provider)}
                              title="清除该通道已保存的运行时凭据"
                              className="inline-flex items-center gap-1 rounded-lg border border-rose-500/30 px-2 py-1 text-[11px] text-rose-600 hover:bg-rose-500/10 dark:text-rose-400"
                            >
                              <Trash2 className="h-3 w-3" />
                              清除
                            </button>
                          ))}
                      </div>
                    )}
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </section>

      {/* 2. 选中通道的动态配置区 */}
      {selectedProvider && selectedMeta && (
        <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4">
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div>
              <div className="flex items-center gap-2">
                <PlatformIcon platform={selectedProvider.provider} size={20} />
                <h4 className="text-sm font-semibold">{selectedMeta.title} 运行时凭据配置</h4>
                <StatusBadge
                  status={getProviderRunBadge(selectedProvider).status}
                  label={getProviderRunBadge(selectedProvider).label}
                />
              </div>
              <p className="mt-1 text-xs text-[var(--text-muted)]">
                {selectedProvider.description ||
                  '凭据将加密存储在服务端，保存后自动触发该通道热启动。'}
              </p>
            </div>

            {isAdmin && (
              <div className="flex items-center gap-2">
                <button
                  type="button"
                  disabled={restartingProvider === selectedProvider.provider}
                  onClick={() => void handleRestartChannel(selectedProvider)}
                  className="inline-flex items-center gap-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 text-xs font-medium text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
                >
                  <RotateCw
                    className={`h-3.5 w-3.5 ${
                      restartingProvider === selectedProvider.provider ? 'animate-spin' : ''
                    }`}
                  />
                  重启通道
                </button>
              </div>
            )}
          </div>

          {!isAdmin && (
            <div className="flex items-center gap-2 rounded-xl border border-amber-500/30 bg-amber-500/8 px-3.5 py-2.5 text-xs text-amber-700 dark:text-amber-300">
              <ShieldAlert className="h-4 w-4 shrink-0" />
              <span>仅管理员可修改或清除通道运行时凭据；您可以在下方使用 /connect 绑定个人会话。</span>
            </div>
          )}

          {/* 微信专属扫码快捷登录区块 */}
          {selectedProvider.provider === 'wechat' && isAdmin && (
            <div className="rounded-xl border border-emerald-500/25 bg-emerald-500/5 p-4 space-y-3 text-xs">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div>
                  <div className="flex items-center gap-1.5 font-semibold text-emerald-700 dark:text-emerald-300">
                    <QrCode className="h-4 w-4" />
                    <span>微信 iLink 扫码快捷登录</span>
                  </div>
                  <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                    推荐使用扫码登录自动获取 Bot Token 并启用长轮询；也可在下方表单手动填写 Bot Token 与白名单。
                  </p>
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  <button
                    type="button"
                    onClick={() => void handleStartWechatQr()}
                    className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3 py-1.5 text-xs font-medium text-white hover:bg-[var(--brand-hover)]"
                  >
                    <QrCode className="h-3.5 w-3.5" />
                    {wxQrSession ? '重新生成二维码' : '启动扫码登录'}
                  </button>
                  {wxQrSession && (
                    <>
                      <button
                        type="button"
                        disabled={wxPolling}
                        onClick={() => void handlePollWechatQr(false)}
                        className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 font-medium hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                      >
                        {wxPolling ? '轮询中...' : '轮询状态'}
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleCancelWechatQr()}
                        className="rounded-lg border border-rose-500/30 px-2.5 py-1.5 text-rose-600 hover:bg-rose-500/10 dark:text-rose-400"
                      >
                        取消
                      </button>
                    </>
                  )}
                </div>
              </div>

              {wxQrSession && (
                <div className="space-y-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-3 font-mono-num text-[11px] break-all">
                  <div className="flex items-center justify-between gap-2">
                    <span>
                      会话: {wxQrSession.id} · 状态: <strong>{wxQrSession.status}</strong>
                    </span>
                    {typeof wxQrSession.expires_in === 'number' && (
                      <span className="text-[10px] text-[var(--text-muted)]">
                        剩余 {wxQrSession.expires_in}s
                      </span>
                    )}
                  </div>
                  {wxQrSession.qrcode_content && (
                    <div className="rounded-lg bg-[var(--bg-canvas)] p-2.5">
                      <div className="mb-1 flex items-center justify-between font-sans text-[10px] text-[var(--text-muted)]">
                        <span>二维码内容 (qrcode_content)</span>
                        <button
                          type="button"
                          onClick={() => {
                            void navigator.clipboard.writeText(wxQrSession.qrcode_content ?? '');
                            notify('已复制二维码内容');
                          }}
                          className="inline-flex items-center gap-1 text-[var(--brand)] hover:underline"
                        >
                          <Copy className="h-3 w-3" />
                          复制
                        </button>
                      </div>
                      <div className="break-all">{wxQrSession.qrcode_content}</div>
                    </div>
                  )}
                  {wxQrSession.status === 'verification_required' && (
                    <div className="flex gap-2 pt-1 font-sans">
                      <input
                        type="text"
                        value={wxVerifyCode}
                        onChange={(e) => setWxVerifyCode(e.target.value)}
                        placeholder="输入微信二次安全验证码（纯数字）"
                        className="flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-xs outline-none focus:border-[var(--brand)]"
                      />
                      <button
                        type="button"
                        disabled={wxPolling}
                        onClick={() => void handlePollWechatQr(true)}
                        className="rounded-lg bg-[var(--brand)] px-3 py-1.5 text-xs font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                      >
                        提交验证码
                      </button>
                    </div>
                  )}
                  {wxQrSession.error && (
                    <div className="font-sans text-rose-600 dark:text-rose-400">
                      {wxQrSession.error}
                    </div>
                  )}
                </div>
              )}
            </div>
          )}

          {/* 元数据驱动的动态凭据表单 */}
          {selectedFields.length === 0 ? (
            <div className="rounded-xl bg-[var(--bg-subtle)] p-4 text-xs text-[var(--text-muted)]">
              该通道未声明可编辑的凭据字段。
            </div>
          ) : (
            <div className="space-y-4">
              <div className="grid grid-cols-1 gap-3.5 md:grid-cols-2">
                {selectedFields.map((field) => {
                  const isPassword = field.type === 'password';
                  const revealed = Boolean(revealedFields[field.name]);
                  const value = formValues[field.name] ?? '';
                  const isMasked = isPassword && isMaskedSecretValue(value);

                  return (
                    <label
                      key={field.name}
                      className={`block space-y-1.5 text-xs ${
                        selectedFields.length % 2 === 1 &&
                        field.name === selectedFields[selectedFields.length - 1]?.name
                          ? 'md:col-span-2'
                          : ''
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="font-medium text-[var(--text-secondary)]">
                          {field.label}
                          {field.required && (
                            <span className="ml-0.5 text-rose-500" aria-hidden="true">
                              *
                            </span>
                          )}
                        </span>
                        {isMasked && (
                          <span className="text-[10px] text-emerald-600 dark:text-emerald-400">
                            已加密保存，未修改将保留原密钥
                          </span>
                        )}
                      </div>
                      <div className="relative">
                        <input
                          type={isPassword && !revealed ? 'password' : 'text'}
                          disabled={!isAdmin}
                          value={value}
                          onChange={(e) => {
                            setFormDirty(true);
                            setFormValues((prev) => ({
                              ...prev,
                              [field.name]: e.target.value,
                            }));
                          }}
                          placeholder={field.placeholder || `请输入 ${field.label}`}
                          className={`w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-xs outline-none transition focus:border-[var(--brand)] disabled:cursor-not-allowed disabled:opacity-60 ${
                            isPassword ? 'pr-9' : ''
                          }`}
                        />
                        {isPassword && (
                          <button
                            type="button"
                            tabIndex={-1}
                            onClick={() =>
                              setRevealedFields((prev) => ({
                                ...prev,
                                [field.name]: !prev[field.name],
                              }))
                            }
                            title={revealed ? '隐藏内容' : '显示内容'}
                            className="absolute right-2.5 top-1/2 -translate-y-1/2 text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                          >
                            {revealed ? (
                              <EyeOff className="h-3.5 w-3.5" />
                            ) : (
                              <Eye className="h-3.5 w-3.5" />
                            )}
                          </button>
                        )}
                      </div>
                    </label>
                  );
                })}
              </div>

              {isAdmin && (
                <div className="flex flex-wrap items-center justify-between gap-2 border-t border-[var(--border-subtle)] pt-3">
                  <span className="text-[11px] text-[var(--text-muted)]">
                    保存后后端将自动加密持久化并尝试热重启 {selectedMeta.shortLabel} 通道。
                  </span>
                  <div className="flex items-center gap-2">
                    {formDirty && (
                      <button
                        type="button"
                        onClick={() => {
                          setFormValues(buildInitialChannelFormValues(selectedProvider));
                          setFormDirty(false);
                        }}
                        className="rounded-xl border border-[var(--border-subtle)] px-3 py-2 text-xs font-medium text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]"
                      >
                        重置修改
                      </button>
                    )}
                    <button
                      type="button"
                      disabled={savingProvider === selectedProvider.provider}
                      onClick={() => void handleSaveRuntimeConfig()}
                      className="rounded-xl bg-[var(--brand)] px-4 py-2 text-xs font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)] disabled:opacity-50"
                    >
                      {savingProvider === selectedProvider.provider
                        ? '保存并启动中...'
                        : `保存并启动 ${selectedMeta.shortLabel}`}
                    </button>
                  </div>
                </div>
              )}
            </div>
          )}
        </section>
      )}

      {/* 3. 统一 /connect 绑定码生成 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3.5">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <div className="flex items-center gap-2">
              <Link2 className="h-4 w-4 text-[var(--brand)]" />
              <h4 className="text-sm font-semibold">生成 /connect 会话绑定码</h4>
            </div>
            <p className="mt-1 text-xs text-[var(--text-muted)]">
              选择已就绪的 IM 平台生成一次性绑定码，在私聊或群聊中发送给机器人即可将 IM 会话关联到当前账号。
            </p>
          </div>
        </div>

        <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-[180px_1fr_auto]">
          <select
            value={connectTargetProvider}
            onChange={(e) => setConnectTargetProvider(e.target.value)}
            className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-xs outline-none focus:border-[var(--brand)]"
          >
            {providers.map((p) => {
              const meta = getChannelPlatformMeta(p.provider, p.display_name);
              return (
                <option key={p.provider} value={p.provider} disabled={!p.connectable}>
                  {meta.title}
                  {p.connectable ? '' : '（未就绪）'}
                </option>
              );
            })}
          </select>

          <input
            type="text"
            value={connectGroup}
            onChange={(e) => setConnectGroup(e.target.value)}
            placeholder="通知群 / 会话备注名称（可选，如：研发值班群）"
            className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-xs outline-none focus:border-[var(--brand)]"
          />

          <button
            type="button"
            disabled={
              generatingConnect || !connectTargetInfo || !connectTargetInfo.connectable
            }
            onClick={() => void handleCreateConnectCode(connectTargetProvider)}
            className="rounded-xl bg-[var(--brand)] px-4 py-2 text-xs font-medium text-white transition hover:bg-[var(--brand-hover)] disabled:cursor-not-allowed disabled:opacity-50"
          >
            {generatingConnect ? '生成中...' : '生成绑定码'}
          </button>
        </div>

        {connectTargetInfo && !connectTargetInfo.connectable && (
          <div className="text-[11px] text-amber-600 dark:text-amber-300">
            {connectTargetInfo.unavailable_reason ||
              `${getChannelPlatformMeta(connectTargetInfo.provider, connectTargetInfo.display_name).shortLabel} 通道尚未配置或未运行，请先完成上方凭据配置并启动通道。`}
          </div>
        )}

        {connectCodeInfo && (
          <div className="rounded-xl border border-[var(--brand)]/35 bg-[var(--brand-soft)] p-3.5 text-xs space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="font-semibold text-[var(--brand)]">
                {getChannelPlatformMeta(connectCodeInfo.provider).title} 绑定指令
              </span>
              {typeof connectCodeInfo.expiresIn === 'number' && connectCodeInfo.expiresIn > 0 && (
                <span className="text-[11px] text-[var(--text-muted)]">
                  有效期约 {Math.max(1, Math.round(connectCodeInfo.expiresIn / 60))} 分钟
                </span>
              )}
            </div>
            <div className="flex items-center justify-between gap-2 rounded-lg bg-[var(--bg-surface)] px-3 py-2">
              <code className="font-mono-num text-xs font-semibold">
                /connect {connectCodeInfo.code}
              </code>
              <button
                type="button"
                onClick={() => {
                  void navigator.clipboard.writeText(`/connect ${connectCodeInfo.code}`);
                  setCopiedCode(true);
                  notify('已复制 /connect 绑定指令');
                }}
                className="inline-flex items-center gap-1 rounded-md px-2 py-1 text-xs font-medium text-[var(--brand)] hover:bg-[var(--brand-soft)]"
              >
                {copiedCode ? <Check className="h-3.5 w-3.5" /> : <Copy className="h-3.5 w-3.5" />}
                {copiedCode ? '已复制' : '一键复制'}
              </button>
            </div>
            <p className="text-[11px] text-[var(--text-secondary)]">
              {connectCodeInfo.instruction ||
                getChannelPlatformMeta(connectCodeInfo.provider).connectHint}
            </p>
          </div>
        )}
      </section>

      {/* 4. 已绑定会话列表 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
        <div className="flex items-center justify-between gap-2">
          <h4 className="text-sm font-semibold">
            已绑定的 IM 会话连接 ({connections.length})
          </h4>
        </div>

        {connections.length === 0 ? (
          <div className="rounded-xl bg-[var(--bg-subtle)] p-4 text-xs text-[var(--text-muted)]">
            暂无已连接的 IM 账号。完成通道配置后，可使用上方 /connect 绑定码将钉钉、飞书或微信会话关联到当前用户。
          </div>
        ) : (
          <div className="space-y-2">
            {connections.map((c) => {
              const meta = getChannelPlatformMeta(c.provider);
              return (
                <div
                  key={c.id}
                  className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3.5 py-2.5 text-xs"
                >
                  <div className="flex min-w-0 items-center gap-2.5">
                    <PlatformIcon platform={c.provider} size={20} />
                    <span
                      className={`shrink-0 rounded-md border px-2 py-0.5 text-[10px] font-semibold ${meta.accentClass}`}
                    >
                      {meta.shortLabel}
                    </span>
                    <div className="min-w-0">
                      <div className="truncate font-medium text-[var(--text-primary)]">
                        {c.external_account_name || c.external_account_id}
                      </div>
                      <div className="font-mono-num truncate text-[11px] text-[var(--text-muted)]">
                        {c.external_account_id}
                        {c.workspace_name ? ` · ${c.workspace_name}` : ''}
                      </div>
                    </div>
                  </div>
                  <div className="flex items-center gap-2">
                    <StatusBadge status={c.status} />
                    <button
                      type="button"
                      onClick={() => void handleDisconnect(c.id)}
                      title="解绑该会话"
                      className="inline-flex items-center gap-1 rounded-lg border border-transparent px-2 py-1 text-[11px] text-[var(--text-muted)] transition hover:border-rose-500/30 hover:bg-rose-500/10 hover:text-rose-600 dark:hover:text-rose-400"
                    >
                      <Trash2 className="h-3.5 w-3.5" />
                      解绑
                    </button>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </section>

      {/* 5. 实时通道诊断状态 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <Activity className="h-4 w-4 text-[var(--brand)]" />
            <h4 className="text-sm font-semibold">实时通道诊断状态</h4>
          </div>
          {channelStatus && (
            <button
              type="button"
              onClick={() => setShowRawDiagnostics((v) => !v)}
              className="inline-flex items-center gap-1 text-xs text-[var(--text-secondary)] hover:text-[var(--brand)]"
            >
              {showRawDiagnostics ? (
                <ChevronDown className="h-3.5 w-3.5" />
              ) : (
                <ChevronRight className="h-3.5 w-3.5" />
              )}
              {showRawDiagnostics ? '收起原始 JSON' : '查看原始 JSON'}
            </button>
          )}
        </div>

        {diagnosticRows.length > 0 ? (
          <div className="grid grid-cols-1 gap-2.5 md:grid-cols-3">
            {diagnosticRows.map((row) => {
              const meta = getChannelPlatformMeta(row.name);
              return (
                <div
                  key={row.name}
                  className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 text-xs space-y-1.5"
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className="flex items-center gap-1.5 font-semibold">
                      <PlatformIcon platform={row.name} size={16} />
                      <span>{meta.title}</span>
                    </span>
                    {row.status ? (
                      <StatusBadge status={row.status} />
                    ) : (
                      <StatusBadge
                        status={row.running ? 'active' : 'disabled'}
                        label={row.running ? '运行中' : '未运行'}
                      />
                    )}
                  </div>
                  <div className="flex flex-wrap gap-x-3 gap-y-1 text-[11px] text-[var(--text-secondary)]">
                    {typeof row.running === 'boolean' && (
                      <span>
                        running:{' '}
                        <strong className="font-mono-num">
                          {row.running ? 'true' : 'false'}
                        </strong>
                      </span>
                    )}
                    {typeof row.connected === 'boolean' && (
                      <span>
                        connected:{' '}
                        <strong className="font-mono-num">
                          {row.connected ? 'true' : 'false'}
                        </strong>
                      </span>
                    )}
                    {row.extraSummary.slice(0, 3).map((item) => (
                      <span key={item.key} className="truncate">
                        {item.key}: <strong className="font-mono-num">{item.value}</strong>
                      </span>
                    ))}
                  </div>
                  {row.lastError && (
                    <div className="rounded-lg bg-rose-500/10 px-2 py-1 text-[11px] text-rose-600 dark:text-rose-400 break-all">
                      {row.lastError}
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        ) : (
          <div className="rounded-xl bg-[var(--bg-subtle)] p-3 text-xs text-[var(--text-muted)]">
            {channelStatus
              ? '暂无结构化通道诊断条目，可展开原始 JSON 查看详情。'
              : '正在获取实时诊断信息...'}
          </div>
        )}

        {showRawDiagnostics && channelStatus && (
          <pre className="font-mono-num max-h-56 overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-subtle)] p-3 text-[11px] text-[var(--text-secondary)]">
            {JSON.stringify(channelStatus, null, 2)}
          </pre>
        )}
      </section>
    </div>
  );
}
