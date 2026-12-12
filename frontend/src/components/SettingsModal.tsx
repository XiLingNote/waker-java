import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  CheckCircle2,
  Copy,
  Cpu,
  KeyRound,
  LayoutGrid,
  Plus,
  QrCode,
  Radio,
  RefreshCw,
  Settings,
  Sparkles,
  Trash2,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import type { WechatQrSession, WorkspaceMode } from '../types/waker';
import { StatusBadge, formatTime } from './StatusBadge';
import { useToast } from './ToastProvider';

export const WORKSPACE_MODE_STORAGE_KEY = 'waker-workspace-mode';

export function parseWorkspaceMode(value: unknown): WorkspaceMode | null {
  return value === 'console' || value === 'research' ? value : null;
}

export type SettingsTabKey = 'models' | 'channels' | 'security';

interface SettingsModalProps {
  open: boolean;
  initialTab?: SettingsTabKey;
  workspaceMode?: WorkspaceMode;
  onWorkspaceModeChange?: (mode: WorkspaceMode) => void;
  onClose: () => void;
}

const TABS: Array<{
  key: SettingsTabKey;
  label: string;
  desc: string;
  icon: React.ComponentType<{ className?: string }>;
}> = [
  { key: 'models', label: '模型与并发', desc: 'LiteLLM 网关与并发许可状态', icon: Cpu },
  { key: 'channels', label: 'IM 渠道协同', desc: '钉钉 / 微信 Stream 与 /connect 绑定', icon: Radio },
  { key: 'security', label: '账号与 PAT', desc: '密码修改与个人访问令牌管理', icon: KeyRound },
];

export function SettingsModal({
  open,
  initialTab = 'models',
  workspaceMode,
  onWorkspaceModeChange,
  onClose,
}: SettingsModalProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();
  const [tab, setTab] = useState<SettingsTabKey>(initialTab);
  const [savingMode, setSavingMode] = useState(false);
  const [defaultLaunchMode, setDefaultLaunchMode] = useState<WorkspaceMode>(() => {
    try {
      return parseWorkspaceMode(localStorage.getItem(WORKSPACE_MODE_STORAGE_KEY)) ?? 'console';
    } catch {
      return 'console';
    }
  });

  // 渠道配置表单
  const [dtClientId, setDtClientId] = useState('');
  const [dtClientSecret, setDtClientSecret] = useState('');
  const [dtMaskedSecret, setDtMaskedSecret] = useState('');
  const [dtAllowedUsers, setDtAllowedUsers] = useState('');
  const [dtDirty, setDtDirty] = useState(false);
  const [connectGroup, setConnectGroup] = useState('');
  const [connectCodeInfo, setConnectCodeInfo] = useState<{
    provider: string;
    code: string;
    instruction: string;
  } | null>(null);
  const [wxQrSession, setWxQrSession] = useState<WechatQrSession | null>(null);
  const [wxVerifyCode, setWxVerifyCode] = useState('');
  const [wxPolling, setWxPolling] = useState(false);

  // 安全/PAT 表单
  const [curPwd, setCurPwd] = useState('');
  const [newPwd, setNewPwd] = useState('');
  const [patName, setPatName] = useState('');
  const [patDays, setPatDays] = useState(30);
  const [createdToken, setCreatedToken] = useState('');

  useEffect(() => {
    if (open) setTab(initialTab);
  }, [open, initialTab]);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [open, onClose]);

  const { data: health, refetch: refetchHealth } = useQuery({
    queryKey: ['health'],
    queryFn: wakerApi.getHealth,
    enabled: open && tab === 'models',
  });

  const { data: modelCatalog } = useQuery({
    queryKey: ['models'],
    queryFn: wakerApi.listModels,
    enabled: open && tab === 'models',
  });

  const { data: features } = useQuery({
    queryKey: ['features'],
    queryFn: wakerApi.getFeatures,
    enabled: open,
  });

  const { data: preferences } = useQuery({
    queryKey: ['auth-preferences'],
    queryFn: () => wakerApi.getPreferences(),
    enabled: open,
  });

  const { data: providersData } = useQuery({
    queryKey: ['channel-providers'],
    queryFn: wakerApi.listChannelProviders,
    enabled: open && tab === 'channels',
  });

  const { data: connections = [] } = useQuery({
    queryKey: ['channel-connections'],
    queryFn: wakerApi.listChannelConnections,
    enabled: open && tab === 'channels',
  });

  const { data: channelStatus } = useQuery({
    queryKey: ['channels-status'],
    queryFn: wakerApi.getChannelsStatus,
    enabled: open && tab === 'channels',
  });

  const { data: me } = useQuery({
    queryKey: ['auth-me'],
    queryFn: wakerApi.getMe,
    enabled: open && tab === 'security',
  });

  const { data: pats = [] } = useQuery({
    queryKey: ['auth-pats'],
    queryFn: wakerApi.listPats,
    enabled: open && tab === 'security',
  });

  useEffect(() => {
    if (!open || tab !== 'channels') return;
    const dingtalk = providersData?.providers?.find((p) => p.provider === 'dingtalk');
    const creds = dingtalk?.credential_values;
    if (!creds) return;
    setDtMaskedSecret(creds.client_secret ?? '');
    if (!dtDirty) {
      setDtClientId(creds.client_id ?? '');
      setDtAllowedUsers(creds.allowed_users ?? '');
      setDtClientSecret('');
    }
  }, [open, tab, providersData, dtDirty]);

  useEffect(() => {
    if (!open) return;
    const remoteMode = parseWorkspaceMode(preferences?.mode);
    if (remoteMode) {
      setDefaultLaunchMode(remoteMode);
      return;
    }
    try {
      const localMode = parseWorkspaceMode(localStorage.getItem(WORKSPACE_MODE_STORAGE_KEY));
      if (localMode) {
        setDefaultLaunchMode(localMode);
      } else if (workspaceMode) {
        setDefaultLaunchMode(workspaceMode);
      }
    } catch {
      if (workspaceMode) setDefaultLaunchMode(workspaceMode);
    }
  }, [open, preferences, workspaceMode]);

  useEffect(() => {
    if (!open) {
      setDtDirty(false);
    }
  }, [open]);

  if (!open) return null;

  const handleSaveDefaultLaunchMode = async (nextMode: WorkspaceMode) => {
    setDefaultLaunchMode(nextMode);
    try {
      localStorage.setItem(WORKSPACE_MODE_STORAGE_KEY, nextMode);
    } catch {
      // Ignore storage unavailability
    }
    onWorkspaceModeChange?.(nextMode);
    setSavingMode(true);
    try {
      const synced = await wakerApi.patchPreferences({ mode: nextMode });
      void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
      if (synced) {
        notify(
          `默认启动模式已保存为「${nextMode === 'research' ? '研究工作台' : '数字员工控制台'}」`,
        );
      } else {
        notify('默认启动模式已保存到本地浏览器（后端偏好同步暂不可用）', 'info');
      }
    } finally {
      setSavingMode(false);
    }
  };

  const handleSaveDingTalk = async () => {
    const effectiveSecret = dtClientSecret.trim() || dtMaskedSecret;
    if (!dtClientId.trim() || !effectiveSecret) {
      notify('请填写钉钉 Client ID 与 Client Secret', 'error');
      return;
    }
    try {
      await wakerApi.configureChannelRuntime('dingtalk', {
        client_id: dtClientId.trim(),
        client_secret: effectiveSecret,
        allowed_users: dtAllowedUsers.trim(),
      });
      setDtClientSecret('');
      setDtDirty(false);
      notify('钉钉 Stream 凭据已加密保存并触发启动');
      void queryClient.invalidateQueries({ queryKey: ['channel-providers'] });
      void queryClient.invalidateQueries({ queryKey: ['channels-status'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '保存钉钉配置失败', 'error');
    }
  };

  const handleCreateConnectCode = async (provider: string) => {
    try {
      const res = await wakerApi.createConnectCode(provider, connectGroup.trim() || undefined);
      setConnectCodeInfo({
        provider: res.provider,
        code: res.code,
        instruction: res.instruction,
      });
      notify(`已生成 ${provider} 绑定码：${res.code}`);
    } catch (err) {
      notify(err instanceof Error ? err.message : '生成绑定码失败', 'error');
    }
  };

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
        notify('微信 iLink 登录并启动成功');
        void queryClient.invalidateQueries({ queryKey: ['channel-providers'] });
        void queryClient.invalidateQueries({ queryKey: ['channels-status'] });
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

  const handleChangePassword = async () => {
    if (!curPwd || newPwd.length < 8) {
      notify('请填写当前密码且新密码至少 8 位', 'error');
      return;
    }
    try {
      await wakerApi.changePassword({ current_password: curPwd, new_password: newPwd });
      setCurPwd('');
      setNewPwd('');
      notify('密码已更新，登录令牌已刷新');
    } catch (err) {
      notify(err instanceof Error ? err.message : '修改密码失败', 'error');
    }
  };

  const handleCreatePat = async () => {
    if (!patName.trim()) {
      notify('请填写 PAT 名称', 'error');
      return;
    }
    try {
      const res = await wakerApi.createPat({
        name: patName.trim(),
        scopes: ['*'],
        expires_in_days: patDays,
      });
      setPatName('');
      setCreatedToken(res.token);
      notify('PAT 个人访问令牌创建成功（仅显示一次，请妥善保存）');
      void queryClient.invalidateQueries({ queryKey: ['auth-pats'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建 PAT 失败', 'error');
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-3 backdrop-blur-xs sm:p-6"
      onClick={onClose}
    >
      <div
        className="flex h-[85vh] w-full max-w-5xl overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <aside className="flex w-56 shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--bg-surface)]">
          <div className="flex items-center gap-2 border-b border-[var(--border-subtle)] px-4 py-3.5">
            <Settings className="h-4 w-4 text-[var(--brand)]" />
            <span className="text-sm font-semibold">系统设置</span>
          </div>
          <nav className="flex-1 space-y-1 p-2.5">
            {TABS.map((t) => {
              const Icon = t.icon;
              const active = tab === t.key;
              return (
                <button
                  key={t.key}
                  type="button"
                  onClick={() => setTab(t.key)}
                  className={`flex w-full items-start gap-2.5 rounded-xl px-3 py-2.5 text-left transition ${
                    active
                      ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                      : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                  }`}
                >
                  <Icon className="mt-0.5 h-4 w-4 shrink-0" />
                  <div className="min-w-0">
                    <div className="text-xs font-medium">{t.label}</div>
                    <div className="mt-0.5 truncate text-[10px] text-[var(--text-muted)]">
                      {t.desc}
                    </div>
                  </div>
                </button>
              );
            })}
          </nav>
          <div className="border-t border-[var(--border-subtle)] px-4 py-3 text-[11px] text-[var(--text-muted)]">
            按 <kbd className="font-mono-num rounded bg-[var(--bg-subtle)] px-1">Esc</kbd> 关闭
          </div>
        </aside>

        <div className="flex min-w-0 flex-1 flex-col">
          <header className="flex h-13 shrink-0 items-center justify-between border-b border-[var(--border-subtle)] bg-[var(--bg-surface)] px-5">
            <div className="text-sm font-semibold">
              {TABS.find((t) => t.key === tab)?.label}
            </div>
            <button
              type="button"
              onClick={onClose}
              className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
            >
              <X className="h-4 w-4" />
            </button>
          </header>

          <div className="min-h-0 flex-1 overflow-y-auto p-6">
            {tab === 'models' && (
              <div className="space-y-5">
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div>
                      <h3 className="text-sm font-semibold">默认启动模式</h3>
                      <p className="mt-0.5 text-xs text-[var(--text-muted)]">
                        选择登录后默认进入的工作台界面，修改后自动持久化到用户偏好与本地存储。
                      </p>
                    </div>
                    {savingMode && (
                      <span className="text-[11px] text-[var(--text-muted)]">同步中...</span>
                    )}
                  </div>
                  <div className="mt-3.5 grid grid-cols-1 gap-3 sm:grid-cols-2">
                    <button
                      type="button"
                      disabled={savingMode}
                      onClick={() => void handleSaveDefaultLaunchMode('console')}
                      className={`flex items-start gap-3 rounded-xl border p-3.5 text-left transition ${
                        defaultLaunchMode === 'console'
                          ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                      }`}
                    >
                      <LayoutGrid className="mt-0.5 h-4 w-4 shrink-0" />
                      <div className="min-w-0">
                        <div className="text-xs font-semibold">数字员工控制台</div>
                        <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                          完整治理视图：审批中心、主动感知、多员工协同与数字员工管理
                        </div>
                      </div>
                    </button>
                    <button
                      type="button"
                      disabled={savingMode}
                      onClick={() => void handleSaveDefaultLaunchMode('research')}
                      className={`flex items-start gap-3 rounded-xl border p-3.5 text-left transition ${
                        defaultLaunchMode === 'research'
                          ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                      }`}
                    >
                      <Sparkles className="mt-0.5 h-4 w-4 shrink-0" />
                      <div className="min-w-0">
                        <div className="text-xs font-semibold">研究工作台</div>
                        <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                          DeerFlow 风格三栏布局：聚焦研究对话、项目资料库与 Artifact 预览
                        </div>
                      </div>
                    </button>
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="flex items-center justify-between">
                    <div className="flex items-center gap-2">
                      <Activity className="h-4 w-4 text-[var(--brand)]" />
                      <h3 className="text-sm font-semibold">运行时健康与 PriorityLlmLimiter</h3>
                    </div>
                    <button
                      type="button"
                      onClick={() => void refetchHealth()}
                      className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-xs hover:bg-[var(--bg-subtle)]"
                    >
                      <RefreshCw className="h-3 w-3" />
                      刷新
                    </button>
                  </div>
                  <div className="mt-4 grid grid-cols-2 gap-3 sm:grid-cols-4">
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[11px] text-[var(--text-muted)]">服务状态</div>
                      <div className="mt-1 flex items-center gap-1.5 text-sm font-semibold">
                        <CheckCircle2 className="h-4 w-4 text-emerald-500" />
                        {health?.status ?? 'UP'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[11px] text-[var(--text-muted)]">默认模型</div>
                      <div className="font-mono-num mt-1 truncate text-sm font-semibold">
                        {health?.defaultModel || features?.default_model || '-'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[11px] text-[var(--text-muted)]">可用并发槽位</div>
                      <div className="font-mono-num mt-1 text-sm font-semibold">
                        {health?.availableLlmPermits ?? '-'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[11px] text-[var(--text-muted)]">活跃 LLM 调用</div>
                      <div className="font-mono-num mt-1 text-sm font-semibold">
                        {health?.activeLlmCalls ?? 0}
                      </div>
                    </div>
                  </div>
                  <div className="mt-3 text-xs text-[var(--text-muted)]">
                    LLM 网关地址：<code className="font-mono-num">{modelCatalog?.llm_base_url || features?.llm_base_url || '-'}</code>
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <h3 className="mb-3 text-sm font-semibold">可用模型目录</h3>
                  <div className="space-y-2">
                    {(modelCatalog?.models ?? []).map((m) => (
                      <div
                        key={m.name}
                        className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3.5 py-2.5 text-xs"
                      >
                        <div>
                          <div className="flex items-center gap-2">
                            <span className="font-mono-num font-semibold">{m.name}</span>
                            {m.is_default && <StatusBadge status="active" label="默认" />}
                          </div>
                          <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                            {m.display_name} · Provider: {m.provider} · Context: {m.context_window}
                          </div>
                        </div>
                        <div className="flex items-center gap-1.5 text-[11px]">
                          {m.supports_thinking && (
                            <span className="rounded bg-[var(--bg-subtle)] px-2 py-0.5">Thinking</span>
                          )}
                          {m.supports_vision && (
                            <span className="rounded bg-[var(--bg-subtle)] px-2 py-0.5">Vision</span>
                          )}
                        </div>
                      </div>
                    ))}
                  </div>
                </section>
              </div>
            )}

            {tab === 'channels' && (
              <div className="space-y-5">
                {/* 渠道状态与绑定码 */}
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <h3 className="text-sm font-semibold">IM 渠道接入与 /connect 绑定</h3>
                    <StatusBadge
                      status={providersData?.enabled ? 'active' : 'disabled'}
                      label={providersData?.enabled ? '渠道网关已启用' : '渠道网关未启用'}
                    />
                  </div>
                  <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
                    {(providersData?.providers ?? []).map((p) => (
                      <div
                        key={p.provider}
                        className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 text-xs space-y-2"
                      >
                        <div className="flex items-center justify-between">
                          <span className="font-semibold uppercase">{p.display_name || p.provider}</span>
                          <div className="flex items-center gap-1.5">
                            <StatusBadge
                              status={p.running ? 'active' : p.configured ? 'paused' : 'disabled'}
                              label={p.running ? '运行中' : p.configured ? '已配置未运行' : '待配置'}
                            />
                            <button
                              type="button"
                              onClick={() =>
                                void wakerApi
                                  .restartChannel(p.provider)
                                  .then((r) => {
                                    notify(r.message);
                                    void queryClient.invalidateQueries({ queryKey: ['channel-providers'] });
                                    void queryClient.invalidateQueries({ queryKey: ['channels-status'] });
                                  })
                                  .catch((e: Error) => notify(e.message, 'error'))
                              }
                              className="rounded border border-[var(--border-subtle)] px-2 py-0.5 text-[11px] hover:bg-[var(--bg-surface)]"
                            >
                              重启
                            </button>
                          </div>
                        </div>
                        {p.unavailable_reason && (
                          <div className="text-[11px] text-amber-600 dark:text-amber-300">
                            {p.unavailable_reason}
                          </div>
                        )}
                        <div className="flex gap-2 pt-1">
                          <input
                            type="text"
                            value={connectGroup}
                            onChange={(e) => setConnectGroup(e.target.value)}
                            placeholder="通知群名称（可选）"
                            className="flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-xs outline-none"
                          />
                          <button
                            type="button"
                            onClick={() => void handleCreateConnectCode(p.provider)}
                            className="rounded-lg bg-[var(--brand)] px-3 py-1 text-xs font-medium text-white hover:bg-[var(--brand-hover)]"
                          >
                            生成绑定码
                          </button>
                        </div>
                      </div>
                    ))}
                  </div>

                  {connectCodeInfo && (
                    <div className="rounded-xl border border-[var(--brand)]/35 bg-[var(--brand-soft)] p-3.5 text-xs">
                      <div className="font-semibold text-[var(--brand)]">
                        请在 {connectCodeInfo.provider} 中向机器人发送以下指令完成绑定：
                      </div>
                      <div className="mt-1.5 flex items-center justify-between gap-2 rounded-lg bg-[var(--bg-surface)] px-3 py-2">
                        <code className="font-mono-num font-semibold">/connect {connectCodeInfo.code}</code>
                        <button
                          type="button"
                          onClick={() => {
                            void navigator.clipboard.writeText(`/connect ${connectCodeInfo.code}`);
                            notify('已复制绑定指令');
                          }}
                          className="inline-flex items-center gap-1 text-[var(--brand)]"
                        >
                          <Copy className="h-3.5 w-3.5" />
                          复制
                        </button>
                      </div>
                    </div>
                  )}

                  {channelStatus && (
                    <pre className="font-mono-num max-h-28 overflow-auto rounded-xl bg-[var(--bg-subtle)] p-2.5 text-[11px] text-[var(--text-secondary)]">
                      {JSON.stringify(channelStatus, null, 2)}
                    </pre>
                  )}
                </section>

                {/* 钉钉与微信运行时配置 */}
                <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
                  <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-2.5 text-xs">
                    <h4 className="font-semibold">配置钉钉 Stream 运行时凭据</h4>
                    <input
                      type="text"
                      value={dtClientId}
                      onChange={(e) => {
                        setDtDirty(true);
                        setDtClientId(e.target.value);
                      }}
                      placeholder="Client ID (AppKey)"
                      className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                    />
                    <input
                      type="password"
                      value={dtClientSecret}
                      onChange={(e) => {
                        setDtDirty(true);
                        setDtClientSecret(e.target.value);
                      }}
                      placeholder={
                        dtMaskedSecret
                          ? `Client Secret 已配置 (${dtMaskedSecret})，留空将保留原密钥`
                          : 'Client Secret (AppSecret)'
                      }
                      className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                    />
                    <input
                      type="text"
                      value={dtAllowedUsers}
                      onChange={(e) => {
                        setDtDirty(true);
                        setDtAllowedUsers(e.target.value);
                      }}
                      placeholder="允许的用户 ID 列表（逗号分隔，留空不限）"
                      className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                    />
                    <button
                      type="button"
                      onClick={() => void handleSaveDingTalk()}
                      className="w-full rounded-lg bg-[var(--brand)] py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                    >
                      保存并启动钉钉 Stream
                    </button>
                  </section>

                  <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-2.5 text-xs">
                    <h4 className="font-semibold">微信 iLink 扫码登录</h4>
                    <p className="text-[var(--text-muted)]">
                      通过微信 iLink 协议获取 Bot Token 并启用虚拟线程长轮询。
                    </p>
                    <div className="flex flex-wrap gap-2">
                      <button
                        type="button"
                        onClick={() => void handleStartWechatQr()}
                        className="inline-flex flex-1 items-center justify-center gap-1.5 rounded-lg bg-[var(--brand)] py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                      >
                        <QrCode className="h-3.5 w-3.5" />
                        生成登录二维码
                      </button>
                      {wxQrSession && (
                        <>
                          <button
                            type="button"
                            disabled={wxPolling}
                            onClick={() => void handlePollWechatQr(false)}
                            className="rounded-lg border border-[var(--border-subtle)] px-3 py-2 font-medium hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                          >
                            {wxPolling ? '轮询中...' : '轮询状态'}
                          </button>
                          <button
                            type="button"
                            onClick={() => void handleCancelWechatQr()}
                            className="rounded-lg border border-rose-500/30 px-2.5 py-2 text-rose-600 hover:bg-rose-500/10"
                          >
                            取消
                          </button>
                        </>
                      )}
                    </div>
                    {wxQrSession && (
                      <div className="space-y-2 rounded-lg bg-[var(--bg-subtle)] p-2.5 font-mono-num text-[11px] break-all">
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
                        {wxQrSession.qrcode_content ? (
                          <div className="rounded bg-[var(--bg-surface)] p-2">
                            <div className="mb-1 flex items-center justify-between text-[10px] text-[var(--text-muted)]">
                              <span>二维码内容 (qrcode_content)</span>
                              <button
                                type="button"
                                onClick={() => {
                                  void navigator.clipboard.writeText(
                                    wxQrSession.qrcode_content ?? '',
                                  );
                                  notify('已复制二维码内容');
                                }}
                                className="inline-flex items-center gap-1 text-[var(--brand)]"
                              >
                                <Copy className="h-3 w-3" />
                                复制
                              </button>
                            </div>
                            <div className="break-all">{wxQrSession.qrcode_content}</div>
                          </div>
                        ) : null}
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
                          <div className="font-sans text-rose-600">{wxQrSession.error}</div>
                        )}
                      </div>
                    )}
                  </section>
                </div>

                {/* 已连接通道列表 */}
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4">
                  <h4 className="mb-2.5 text-xs font-semibold">已绑定的 IM 会话连接 ({connections.length})</h4>
                  {connections.length === 0 ? (
                    <div className="text-xs text-[var(--text-muted)]">暂无已连接的 IM 账号</div>
                  ) : (
                    <div className="space-y-2">
                      {connections.map((c) => (
                        <div
                          key={c.id}
                          className="flex items-center justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-xs"
                        >
                          <div>
                            <span className="font-semibold uppercase">{c.provider}</span> ·{' '}
                            <span>{c.external_account_name || c.external_account_id}</span>
                            {c.workspace_name && (
                              <span className="ml-2 text-[var(--text-muted)]">
                                ({c.workspace_name})
                              </span>
                            )}
                          </div>
                          <div className="flex items-center gap-2">
                            <StatusBadge status={c.status} />
                            <button
                              type="button"
                              onClick={() =>
                                void wakerApi.disconnectChannelConnection(c.id).then(() => {
                                  notify('已断开绑定');
                                  void queryClient.invalidateQueries({ queryKey: ['channel-connections'] });
                                })
                              }
                              className="rounded p-1 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-600"
                            >
                              <Trash2 className="h-3.5 w-3.5" />
                            </button>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </section>
              </div>
            )}

            {tab === 'security' && (
              <div className="space-y-5">
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs">
                  <h3 className="text-sm font-semibold">当前登录账号</h3>
                  <div className="mt-3 grid grid-cols-2 gap-3 sm:grid-cols-4">
                    <div>
                      <span className="text-[var(--text-muted)]">用户名：</span>
                      <span className="font-semibold">{me?.username ?? '-'}</span>
                    </div>
                    <div>
                      <span className="text-[var(--text-muted)]">角色：</span>
                      <span className="font-semibold">{me?.role ?? '-'}</span>
                    </div>
                    <div>
                      <span className="text-[var(--text-muted)]">邮箱：</span>
                      <span>{me?.email ?? '-'}</span>
                    </div>
                    <div>
                      <span className="text-[var(--text-muted)]">创建时间：</span>
                      <span>{formatTime(me?.created_at)}</span>
                    </div>
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
                  <h3 className="text-sm font-semibold">修改登录密码</h3>
                  <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3">
                    <input
                      type="password"
                      value={curPwd}
                      onChange={(e) => setCurPwd(e.target.value)}
                      placeholder="当前密码"
                      className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                    />
                    <input
                      type="password"
                      value={newPwd}
                      onChange={(e) => setNewPwd(e.target.value)}
                      placeholder="新密码（至少 8 位）"
                      className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                    />
                    <button
                      type="button"
                      onClick={() => void handleChangePassword()}
                      className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                    >
                      更新密码
                    </button>
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
                  <h3 className="text-sm font-semibold">个人访问令牌 (PAT)</h3>
                  <div className="flex flex-wrap gap-2">
                    <input
                      type="text"
                      value={patName}
                      onChange={(e) => setPatName(e.target.value)}
                      placeholder="令牌用途（如：CI Webhook / CLI）"
                      className="min-w-52 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                    />
                    <input
                      type="number"
                      min={1}
                      max={365}
                      value={patDays}
                      onChange={(e) => setPatDays(Number(e.target.value) || 30)}
                      className="w-24 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
                    />
                    <button
                      type="button"
                      onClick={() => void handleCreatePat()}
                      className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                    >
                      <Plus className="h-3.5 w-3.5" />
                      签发 PAT
                    </button>
                  </div>

                  {createdToken && (
                    <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 p-3">
                      <div className="font-semibold text-amber-700 dark:text-amber-300">
                        请立即复制保存新令牌，关闭后将不再完整展示：
                      </div>
                      <div className="mt-1.5 flex items-center justify-between gap-2 rounded bg-[var(--bg-surface)] px-3 py-1.5">
                        <code className="font-mono-num break-all">{createdToken}</code>
                        <button
                          type="button"
                          onClick={() => {
                            void navigator.clipboard.writeText(createdToken);
                            notify('PAT 已复制');
                          }}
                          className="shrink-0 text-[var(--brand)]"
                        >
                          复制
                        </button>
                      </div>
                    </div>
                  )}

                  <div className="space-y-2">
                    {pats.map((p) => (
                      <div
                        key={p.id}
                        className="flex items-center justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2"
                      >
                        <div>
                          <span className="font-semibold">{p.name}</span>{' '}
                          <span className="font-mono-num text-[var(--text-muted)]">
                            ({p.token_prefix}***)
                          </span>
                          <div className="text-[11px] text-[var(--text-muted)]">
                            创建于 {formatTime(p.created_at)} · 过期于 {formatTime(p.expires_at)}
                          </div>
                        </div>
                        <button
                          type="button"
                          onClick={() =>
                            void wakerApi.revokePat(p.id).then(() => {
                              notify('令牌已吊销');
                              void queryClient.invalidateQueries({ queryKey: ['auth-pats'] });
                            })
                          }
                          className="rounded-lg border border-rose-500/30 px-2.5 py-1 text-rose-600 hover:bg-rose-500/10"
                        >
                          吊销
                        </button>
                      </div>
                    ))}
                  </div>
                </section>
              </div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
