import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  AlertTriangle,
  Bell,
  Bot,
  Brain,
  CheckCircle2,
  Copy,
  Cpu,
  Download,
  ExternalLink,
  Eye,
  FlaskConical,
  Globe,
  Info,
  KeyRound,
  LayoutGrid,
  Monitor,
  Moon,
  MessageSquareReply,
  Palette,
  Plus,
  QrCode,
  Radio,
  RefreshCw,
  Search,
  Settings,
  Shield,
  Sparkles,
  Sun,
  Trash2,
  Upload,
  UserCheck,
  UserCog,
  UserX,
  Users,
  Wrench,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import type {
  AdminUserItem,
  DigitalEmployee,
  MemoryImportPayload,
  ResolvedModelInfo,
  ThemePreference,
  WechatQrSession,
  WorkspaceMode,
} from '../types/waker';
import {
  LOCALE_STORAGE_KEY,
  NOTIFICATION_STORAGE_KEY,
  buildMemoryExportFilename,
  computeMemorySummary,
  getDesktopNotificationPermission,
  isDesktopNotificationSupported,
  parseLocalePreference,
  parseMemoryBackupJson,
  parseThemePreference,
  readStoredLocalePreference,
  readStoredThemePreference,
  type LocalePreference,
} from '../utils/settingsHelpers';
import { DwsPersonalAssistantPanel } from './DwsPersonalAssistantPanel';
import { StatusBadge, formatTime } from './StatusBadge';
import { useToast } from './ToastProvider';

export const WORKSPACE_MODE_STORAGE_KEY = 'waker-workspace-mode';

export function parseWorkspaceMode(value: unknown): WorkspaceMode | null {
  return value === 'console' || value === 'research' ? value : null;
}

export type SettingsTabKey =
  | 'models'
  | 'users'
  | 'account'
  | 'appearance'
  | 'notification'
  | 'channels'
  | 'dws'
  | 'memory'
  | 'subagents'
  | 'about'
  | 'security';

function normalizeTabKey(tab: SettingsTabKey): Exclude<SettingsTabKey, 'security'> {
  return tab === 'security' ? 'account' : tab;
}

interface SettingsModalProps {
  open: boolean;
  initialTab?: SettingsTabKey;
  workspaceMode?: WorkspaceMode;
  onWorkspaceModeChange?: (mode: WorkspaceMode) => void;
  themePreference?: ThemePreference;
  onThemePreferenceChange?: (theme: ThemePreference) => void;
  localePreference?: LocalePreference;
  onLocalePreferenceChange?: (locale: LocalePreference) => void;
  onNavigateToEmployees?: (employeeId?: string) => void;
  onClose: () => void;
}

interface SettingsNavDef {
  key: Exclude<SettingsTabKey, 'security'>;
  label: string;
  desc: string;
  icon: React.ComponentType<{ className?: string }>;
  adminOnly?: boolean;
}

const ALL_TABS: SettingsNavDef[] = [
  { key: 'models', label: '模型', desc: '模型目录、默认偏好与能力解析', icon: Cpu },
  {
    key: 'users',
    label: '用户管理',
    desc: '管理员账号治理与启停控制',
    icon: UserCog,
    adminOnly: true,
  },
  { key: 'account', label: '账号与安全', desc: '个人资料、密码与 PAT 令牌', icon: KeyRound },
  { key: 'appearance', label: '外观', desc: '主题模式、语言与默认启动台', icon: Palette },
  { key: 'notification', label: '通知', desc: '浏览器桌面完成通知与测试', icon: Bell },
  { key: 'channels', label: 'IM 渠道', desc: '钉钉 / 微信 Stream 与 /connect 绑定', icon: Radio },
  {
    key: 'dws',
    label: '个人钉钉 (DWS)',
    desc: '个人 DWS 授权、消息接管与自动回复',
    icon: MessageSquareReply,
  },
  { key: 'memory', label: '记忆管理', desc: '统计摘要、JSON 备份导入导出与清空', icon: Brain },
  { key: 'subagents', label: '子智能体', desc: '数字员工目录、工具策略与快捷编辑', icon: Users },
  { key: 'about', label: '关于', desc: 'Waker Java 版本、AgentScope 与健康状态', icon: Info },
];

export function SettingsModal({
  open,
  initialTab = 'models',
  workspaceMode,
  onWorkspaceModeChange,
  themePreference,
  onThemePreferenceChange,
  localePreference,
  onLocalePreferenceChange,
  onNavigateToEmployees,
  onClose,
}: SettingsModalProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [tab, setTab] = useState<Exclude<SettingsTabKey, 'security'>>(() =>
    normalizeTabKey(initialTab),
  );

  // 模型解析测试状态
  const [resolveModelName, setResolveModelName] = useState('');
  const [resolveThinking, setResolveThinking] = useState(true);
  const [resolvingModel, setResolvingModel] = useState(false);
  const [resolvedResult, setResolvedResult] = useState<ResolvedModelInfo | null>(null);
  const [savingModelPref, setSavingModelPref] = useState(false);

  // 管理员用户管理状态
  const [togglingUserId, setTogglingUserId] = useState<string | null>(null);
  const [adminUserError, setAdminUserError] = useState<string | null>(null);

  // 外观偏好状态
  const [savingAppearance, setSavingAppearance] = useState(false);
  const [localTheme, setLocalTheme] = useState<ThemePreference>(
    () => themePreference ?? readStoredThemePreference(),
  );
  const [localLocale, setLocalLocale] = useState<LocalePreference>(
    () => localePreference ?? readStoredLocalePreference(),
  );
  const [defaultLaunchMode, setDefaultLaunchMode] = useState<WorkspaceMode>(() => {
    try {
      return parseWorkspaceMode(localStorage.getItem(WORKSPACE_MODE_STORAGE_KEY)) ?? 'console';
    } catch {
      return 'console';
    }
  });

  // 桌面通知状态
  const [notifPermission, setNotifPermission] = useState<NotificationPermission | 'unsupported'>(() =>
    getDesktopNotificationPermission(),
  );
  const [notifEnabled, setNotifEnabled] = useState<boolean>(() => {
    try {
      return localStorage.getItem(NOTIFICATION_STORAGE_KEY) === '1';
    } catch {
      return false;
    }
  });
  const [savingNotif, setSavingNotif] = useState(false);

  // 渠道配置表单（完整保留已修复的钉钉脱敏保存与微信 iLink 扫码/二次验证/取消状态）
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

  // 记忆管理状态
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const [exportingMemory, setExportingMemory] = useState(false);
  const [importMode, setImportMode] = useState<'replace' | 'merge'>('replace');
  const [pendingImportFile, setPendingImportFile] = useState<{
    filename: string;
    items: MemoryImportPayload['items'];
    agentCount: number;
  } | null>(null);
  const [importConfirmChecked, setImportConfirmChecked] = useState(false);
  const [importingMemory, setImportingMemory] = useState(false);
  const [clearStepConfirm, setClearStepConfirm] = useState(false);
  const [clearingMemory, setClearingMemory] = useState(false);

  // 子智能体搜索状态
  const [subagentQuery, setSubagentQuery] = useState('');

  useEffect(() => {
    if (open) {
      setTab(normalizeTabKey(initialTab));
      setNotifPermission(getDesktopNotificationPermission());
      setAdminUserError(null);
      setClearStepConfirm(false);
    }
  }, [open, initialTab]);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [open, onClose]);

  const { data: features } = useQuery({
    queryKey: ['features'],
    queryFn: wakerApi.getFeatures,
    enabled: open,
  });

  const { data: me } = useQuery({
    queryKey: ['auth-me'],
    queryFn: wakerApi.getMe,
    retry: false,
    enabled: open && (features?.auth_enabled ?? true),
  });

  const isAdmin = useMemo(() => {
    if (features && !features.auth_enabled) return true;
    const role = (me?.role || me?.system_role || '').toLowerCase();
    return role === 'admin';
  }, [features, me]);

  const visibleTabs = useMemo(
    () => ALL_TABS.filter((item) => !item.adminOnly || isAdmin),
    [isAdmin],
  );

  const activeTab = useMemo(() => {
    if (visibleTabs.some((t) => t.key === tab)) return tab;
    return visibleTabs[0]?.key ?? 'models';
  }, [visibleTabs, tab]);

  const { data: health, isFetching: fetchingHealth, refetch: refetchHealth } = useQuery({
    queryKey: ['health'],
    queryFn: wakerApi.getHealth,
    enabled: open && (activeTab === 'models' || activeTab === 'about'),
  });

  const { data: modelCatalog } = useQuery({
    queryKey: ['models'],
    queryFn: wakerApi.listModels,
    enabled: open && (activeTab === 'models' || activeTab === 'about'),
  });

  const { data: preferences } = useQuery({
    queryKey: ['auth-preferences'],
    queryFn: () => wakerApi.getPreferences(),
    enabled: open,
  });

  const {
    data: adminUsers = [],
    isLoading: loadingAdminUsers,
    isFetching: fetchingAdminUsers,
    error: adminUsersQueryError,
    refetch: refetchAdminUsers,
  } = useQuery({
    queryKey: ['admin-users'],
    queryFn: wakerApi.listAdminUsers,
    enabled: open && activeTab === 'users' && isAdmin,
    retry: false,
  });

  const { data: pats = [] } = useQuery({
    queryKey: ['auth-pats'],
    queryFn: wakerApi.listPats,
    enabled: open && activeTab === 'account',
  });

  const { data: providersData } = useQuery({
    queryKey: ['channel-providers'],
    queryFn: wakerApi.listChannelProviders,
    enabled: open && activeTab === 'channels',
  });

  const { data: connections = [] } = useQuery({
    queryKey: ['channel-connections'],
    queryFn: wakerApi.listChannelConnections,
    enabled: open && activeTab === 'channels',
  });

  const { data: channelStatus } = useQuery({
    queryKey: ['channels-status'],
    queryFn: wakerApi.getChannelsStatus,
    enabled: open && activeTab === 'channels',
  });

  const {
    data: memoryBackup,
    isFetching: fetchingMemory,
    refetch: refetchMemory,
  } = useQuery({
    queryKey: ['memory-export-summary'],
    queryFn: () => wakerApi.exportGlobalMemories(),
    enabled: open && activeTab === 'memory',
  });

  const {
    data: employees = [],
    isFetching: fetchingEmployees,
    refetch: refetchEmployees,
  } = useQuery({
    queryKey: ['employees'],
    queryFn: () => wakerApi.listEmployees(),
    enabled: open && (activeTab === 'subagents' || activeTab === 'dws'),
  });

  // 同步钉钉凭据回显
  useEffect(() => {
    if (!open || activeTab !== 'channels') return;
    const dingtalk = providersData?.providers?.find((p) => p.provider === 'dingtalk');
    const creds = dingtalk?.credential_values;
    if (!creds) return;
    setDtMaskedSecret(creds.client_secret ?? '');
    if (!dtDirty) {
      setDtClientId(creds.client_id ?? '');
      setDtAllowedUsers(creds.allowed_users ?? '');
      setDtClientSecret('');
    }
  }, [open, activeTab, providersData, dtDirty]);

  // 同步用户偏好（启动模式、主题、语言、桌面通知、默认模型）
  useEffect(() => {
    if (!open) return;
    const remoteMode = parseWorkspaceMode(preferences?.workspace_mode);
    if (remoteMode) {
      setDefaultLaunchMode(remoteMode);
    } else if (workspaceMode) {
      setDefaultLaunchMode(workspaceMode);
    }

    const remoteTheme = parseThemePreference(preferences?.theme);
    if (remoteTheme) {
      setLocalTheme(remoteTheme);
    } else if (themePreference) {
      setLocalTheme(themePreference);
    }

    const remoteLocale = parseLocalePreference(preferences?.locale);
    if (remoteLocale) {
      setLocalLocale(remoteLocale);
    } else if (localePreference) {
      setLocalLocale(localePreference);
    }

    if (typeof preferences?.notification_enabled === 'boolean') {
      setNotifEnabled(preferences.notification_enabled);
    }
  }, [open, preferences, workspaceMode, themePreference, localePreference]);

  useEffect(() => {
    if (!open) {
      setDtDirty(false);
      setPendingImportFile(null);
      setImportConfirmChecked(false);
      setClearStepConfirm(false);
    }
  }, [open]);

  useEffect(() => {
    if (!resolveModelName && modelCatalog?.default_model) {
      setResolveModelName(modelCatalog.default_model);
    }
  }, [modelCatalog, resolveModelName]);

  const memoryStats = useMemo(
    () => computeMemorySummary(memoryBackup?.items ?? []),
    [memoryBackup],
  );

  const filteredEmployees = useMemo(() => {
    const q = subagentQuery.trim().toLowerCase();
    if (!q) return employees;
    return employees.filter((emp: DigitalEmployee) =>
      [
        emp.name,
        emp.employee_id,
        emp.role,
        emp.department ?? '',
        emp.model ?? '',
        ...(emp.skills ?? []),
        ...(emp.allowed_tools ?? []),
      ]
        .join(' ')
        .toLowerCase()
        .includes(q),
    );
  }, [employees, subagentQuery]);

  if (!open) return null;

  const preferredModelName = preferences?.model_name || modelCatalog?.default_model || '';

  // ----- 模型操作 -----
  const handleSelectPreferredModel = async (modelName: string) => {
    setSavingModelPref(true);
    try {
      const ok = await wakerApi.patchPreferences({ model_name: modelName }, me?.id);
      void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
      if (ok) {
        notify(`已将默认偏好模型设为 ${modelName}`);
      } else {
        notify('保存模型偏好失败', 'error');
      }
    } finally {
      setSavingModelPref(false);
    }
  };

  const handleTestModelResolve = async () => {
    const target = resolveModelName.trim() || modelCatalog?.default_model;
    setResolvingModel(true);
    try {
      const res = await wakerApi.resolveModel({
        model_name: target,
        thinking_enabled: resolveThinking,
      });
      setResolvedResult(res);
      notify(`模型解析成功：${res.display_name}`);
    } catch (err) {
      setResolvedResult(null);
      notify(err instanceof Error ? err.message : '模型解析测试失败', 'error');
    } finally {
      setResolvingModel(false);
    }
  };

  // ----- 管理员用户管理操作 -----
  const handleToggleAdminUser = async (target: AdminUserItem) => {
    setTogglingUserId(target.id);
    setAdminUserError(null);
    try {
      if (target.is_active) {
        await wakerApi.disableAdminUser(target.id);
        notify(`已停用账号「${target.username}」，其旧登录令牌已立即失效`);
      } else {
        await wakerApi.enableAdminUser(target.id);
        notify(`已重新启用账号「${target.username}」`);
      }
      void queryClient.invalidateQueries({ queryKey: ['admin-users'] });
    } catch (err) {
      const msg = err instanceof Error ? err.message : '更新用户状态失败';
      setAdminUserError(msg);
      notify(msg, 'error');
    } finally {
      setTogglingUserId(null);
    }
  };

  // ----- 外观偏好操作 -----
  const handleSaveTheme = async (nextTheme: ThemePreference) => {
    setLocalTheme(nextTheme);
    onThemePreferenceChange?.(nextTheme);
    setSavingAppearance(true);
    try {
      const synced = await wakerApi.patchPreferences({ theme: nextTheme }, me?.id);
      void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
      const label = nextTheme === 'system' ? '跟随系统' : nextTheme === 'dark' ? '深色' : '浅色';
      notify(synced ? `主题已切换为「${label}」并同步偏好` : `主题已切换为「${label}」（本地生效）`);
    } finally {
      setSavingAppearance(false);
    }
  };

  const handleSaveLocale = async (nextLocale: LocalePreference) => {
    setLocalLocale(nextLocale);
    try {
      localStorage.setItem(LOCALE_STORAGE_KEY, nextLocale);
      document.documentElement.lang = nextLocale;
    } catch {
      // Ignore storage error
    }
    onLocalePreferenceChange?.(nextLocale);
    setSavingAppearance(true);
    try {
      const synced = await wakerApi.patchPreferences({ locale: nextLocale }, me?.id);
      void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
      notify(
        synced
          ? `界面语言偏好已保存为 ${nextLocale === 'zh-CN' ? '简体中文 (zh-CN)' : 'English (en-US)'}`
          : '语言偏好已保存到本地浏览器',
      );
    } finally {
      setSavingAppearance(false);
    }
  };

  const handleSaveDefaultLaunchMode = async (nextMode: WorkspaceMode) => {
    setDefaultLaunchMode(nextMode);
    try {
      localStorage.setItem(WORKSPACE_MODE_STORAGE_KEY, nextMode);
    } catch {
      // Ignore storage unavailability
    }
    onWorkspaceModeChange?.(nextMode);
    setSavingAppearance(true);
    try {
      const synced = await wakerApi.patchPreferences({ workspace_mode: nextMode }, me?.id);
      void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
      if (synced) {
        notify(
          `默认启动模式已保存为「${nextMode === 'research' ? '研究工作台' : '数字员工控制台'}」`,
        );
      } else {
        notify('默认启动模式已保存到本地浏览器（后端偏好同步暂不可用）', 'info');
      }
    } finally {
      setSavingAppearance(false);
    }
  };

  // ----- 桌面通知操作 -----
  const handleToggleNotification = async (nextEnabled: boolean) => {
    setNotifEnabled(nextEnabled);
    try {
      localStorage.setItem(NOTIFICATION_STORAGE_KEY, nextEnabled ? '1' : '0');
    } catch {
      // Ignore storage error
    }
    setSavingNotif(true);
    try {
      const synced = await wakerApi.patchPreferences(
        { notification_enabled: nextEnabled },
        me?.id,
      );
      void queryClient.invalidateQueries({ queryKey: ['auth-preferences'] });
      notify(
        synced
          ? nextEnabled
            ? '已开启任务完成桌面通知并同步偏好'
            : '已关闭任务完成桌面通知并同步偏好'
          : '通知开关已保存到本地浏览器',
      );
    } finally {
      setSavingNotif(false);
    }
  };

  const handleRequestNotifPermission = async () => {
    if (!isDesktopNotificationSupported()) {
      notify('当前浏览器不支持桌面 Notification API', 'error');
      return;
    }
    try {
      const result = await Notification.requestPermission();
      setNotifPermission(result);
      if (result === 'granted') {
        notify('桌面通知权限已授予');
        await handleToggleNotification(true);
      } else if (result === 'denied') {
        notify('桌面通知权限被拒绝，请在浏览器地址栏站点权限中手动允许', 'error');
      } else {
        notify('尚未决定桌面通知权限', 'info');
      }
    } catch (err) {
      notify(err instanceof Error ? err.message : '申请通知权限失败', 'error');
    }
  };

  const handleSendTestNotification = () => {
    if (!isDesktopNotificationSupported()) {
      notify('当前浏览器不支持桌面通知', 'error');
      return;
    }
    if (Notification.permission !== 'granted') {
      notify('请先授予浏览器桌面通知权限', 'error');
      return;
    }
    try {
      new Notification('Waker Java 桌面通知测试', {
        body: '当长耗时研究、主动巡检或定时任务完成时，您将第一时间收到类似提醒。',
      });
      notify('已发送测试桌面通知，请查看系统通知栏');
    } catch (err) {
      notify(err instanceof Error ? err.message : '触发测试通知失败', 'error');
    }
  };

  // ----- IM 渠道操作（严格保持全部已修好逻辑） -----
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

  // ----- 账号安全与 PAT 操作 -----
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

  // ----- 记忆管理：导出 / 导入 / 清空 -----
  const handleExportMemoryJson = async () => {
    setExportingMemory(true);
    try {
      const backup = await wakerApi.exportGlobalMemories();
      const jsonText = JSON.stringify(backup, null, 2);
      const blob = new Blob([jsonText], { type: 'application/json;charset=utf-8' });
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = buildMemoryExportFilename();
      document.body.appendChild(anchor);
      anchor.click();
      anchor.remove();
      window.setTimeout(() => URL.revokeObjectURL(url), 10_000);
      notify(`已导出 ${backup.count} 条全局记忆为 JSON 备份`);
    } catch (err) {
      notify(err instanceof Error ? err.message : '导出记忆备份失败', 'error');
    } finally {
      setExportingMemory(false);
    }
  };

  const handleSelectMemoryFile = async (file: File | null) => {
    if (!file) return;
    if (file.size > 5 * 1024 * 1024) {
      notify('备份文件不能超过 5 MB', 'error');
      return;
    }
    try {
      const text = await file.text();
      const parsed = parseMemoryBackupJson(text);
      if (!parsed.ok) {
        setPendingImportFile(null);
        notify(parsed.error, 'error');
        return;
      }
      setPendingImportFile({
        filename: file.name,
        items: parsed.items,
        agentCount: parsed.agentCount,
      });
      setImportConfirmChecked(false);
      notify(`已解析备份文件「${file.name}」，共 ${parsed.items.length} 条有效记忆`, 'info');
    } catch {
      notify('读取 JSON 备份文件失败', 'error');
    } finally {
      if (fileInputRef.current) {
        fileInputRef.current.value = '';
      }
    }
  };

  const handleExecuteMemoryImport = async () => {
    if (!pendingImportFile) return;
    if (importMode === 'replace' && !importConfirmChecked) {
      notify('请先勾选覆盖替换确认框后再执行导入', 'error');
      return;
    }
    setImportingMemory(true);
    try {
      const res = await wakerApi.importGlobalMemories({
        mode: importMode,
        items: pendingImportFile.items,
      });
      setPendingImportFile(null);
      setImportConfirmChecked(false);
      notify(
        importMode === 'replace'
          ? `覆盖导入完成：已替换 ${res.deleted_count} 条旧记忆，写入 ${res.imported_count} 条记忆`
          : `合并导入完成：写入 ${res.imported_count} 条记忆，当前共 ${res.total_count} 条`,
      );
      void queryClient.invalidateQueries({ queryKey: ['memory-export-summary'] });
      void queryClient.invalidateQueries({ queryKey: ['global-memories'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '导入记忆失败', 'error');
    } finally {
      setImportingMemory(false);
    }
  };

  const handleClearAllMemories = async () => {
    setClearingMemory(true);
    try {
      const res = await wakerApi.clearGlobalMemories();
      setClearStepConfirm(false);
      notify(`已清空全部全局记忆（共删除 ${res.deleted_count} 条）`);
      void queryClient.invalidateQueries({ queryKey: ['memory-export-summary'] });
      void queryClient.invalidateQueries({ queryKey: ['global-memories'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '清空记忆失败', 'error');
    } finally {
      setClearingMemory(false);
    }
  };

  const activeTabMeta = visibleTabs.find((t) => t.key === activeTab) ?? visibleTabs[0];

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-3 backdrop-blur-xs sm:p-6"
      onClick={onClose}
    >
      <div
        className="flex h-[86vh] w-full max-w-6xl overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        {/* 左侧 9 大分区导航 */}
        <aside className="flex w-60 shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--bg-surface)]">
          <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-4 py-3.5">
            <div className="flex items-center gap-2">
              <Settings className="h-4 w-4 text-[var(--brand)]" />
              <span className="text-sm font-semibold">系统设置</span>
            </div>
            <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
              {visibleTabs.length} 分区
            </span>
          </div>
          <nav className="flex-1 space-y-1 overflow-y-auto p-2.5">
            {visibleTabs.map((t) => {
              const Icon = t.icon;
              const active = activeTab === t.key;
              return (
                <button
                  key={t.key}
                  type="button"
                  onClick={() => setTab(t.key)}
                  className={`flex w-full items-start gap-2.5 rounded-xl px-3 py-2 text-left transition ${
                    active
                      ? 'bg-[var(--brand-soft)] text-[var(--brand)]'
                      : 'text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                  }`}
                >
                  <Icon className="mt-0.5 h-4 w-4 shrink-0" />
                  <div className="min-w-0">
                    <div className="flex items-center gap-1.5 text-xs font-medium">
                      <span>{t.label}</span>
                      {t.adminOnly && (
                        <span className="rounded bg-amber-500/15 px-1 py-0.2 text-[9px] text-amber-700 dark:text-amber-300">
                          Admin
                        </span>
                      )}
                    </div>
                    <div className="mt-0.5 truncate text-[10px] text-[var(--text-muted)]">
                      {t.desc}
                    </div>
                  </div>
                </button>
              );
            })}
          </nav>
          <div className="border-t border-[var(--border-subtle)] px-4 py-3 text-[11px] text-[var(--text-muted)]">
            按 <kbd className="font-mono-num rounded bg-[var(--bg-subtle)] px-1">Esc</kbd> 关闭设置
          </div>
        </aside>

        {/* 右侧主内容区 */}
        <div className="flex min-w-0 flex-1 flex-col">
          <header className="flex h-13 shrink-0 items-center justify-between border-b border-[var(--border-subtle)] bg-[var(--bg-surface)] px-5">
            <div>
              <div className="text-sm font-semibold">{activeTabMeta?.label}</div>
              <div className="text-[11px] text-[var(--text-muted)]">{activeTabMeta?.desc}</div>
            </div>
            <button
              type="button"
              onClick={onClose}
              aria-label="关闭设置"
              className="rounded-lg p-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
            >
              <X className="h-4 w-4" />
            </button>
          </header>

          <div className="min-h-0 flex-1 overflow-y-auto p-6">
            {/* 1. 模型 */}
            {activeTab === 'models' && (
              <div className="space-y-5 text-xs">
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2">
                      <Activity className="h-4 w-4 text-[var(--brand)]" />
                      <h3 className="text-sm font-semibold">默认模型与网关状态</h3>
                    </div>
                    <button
                      type="button"
                      onClick={() => void refetchHealth()}
                      className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-xs hover:bg-[var(--bg-subtle)]"
                    >
                      <RefreshCw className={`h-3 w-3 ${fetchingHealth ? 'animate-spin' : ''}`} />
                      刷新
                    </button>
                  </div>
                  <div className="mt-4 grid grid-cols-2 gap-3 sm:grid-cols-4">
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[11px] text-[var(--text-muted)]">系统默认模型</div>
                      <div className="font-mono-num mt-1 truncate text-xs font-semibold">
                        {modelCatalog?.default_model || health?.defaultModel || '-'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[11px] text-[var(--text-muted)]">个人偏好模型</div>
                      <div className="font-mono-num mt-1 truncate text-xs font-semibold text-[var(--brand)]">
                        {preferredModelName || '-'}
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
                  <div className="mt-3 text-[11px] text-[var(--text-muted)]">
                    LLM 网关地址：
                    <code className="font-mono-num">
                      {modelCatalog?.llm_base_url || features?.llm_base_url || '-'}
                    </code>
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
                    <div>
                      <h3 className="text-sm font-semibold">
                        可用模型目录 ({modelCatalog?.models?.length ?? 0})
                      </h3>
                      <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                        查看每个模型的思考与视觉能力、上下文窗口，并可设为当前账号默认偏好模型。
                      </p>
                    </div>
                  </div>
                  <div className="space-y-2">
                    {(modelCatalog?.models ?? []).map((m) => {
                      const isPreferred = preferredModelName === m.name;
                      return (
                        <div
                          key={m.name}
                          className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3.5 py-2.5"
                        >
                          <div className="min-w-0">
                            <div className="flex flex-wrap items-center gap-2">
                              <span className="font-mono-num font-semibold">{m.name}</span>
                              {m.is_default && <StatusBadge status="active" label="系统默认" />}
                              {isPreferred && (
                                <span className="rounded-full bg-[var(--brand-soft)] px-2 py-0.5 text-[10px] font-medium text-[var(--brand)]">
                                  当前偏好
                                </span>
                              )}
                            </div>
                            <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                              {m.display_name} · Provider: {m.provider} · 上下文窗口:{' '}
                              <span className="font-mono-num">
                                {m.context_window.toLocaleString()}
                              </span>{' '}
                              tokens
                            </div>
                          </div>
                          <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                            {m.supports_thinking && (
                              <span className="inline-flex items-center gap-1 rounded bg-violet-500/12 px-2 py-0.5 text-violet-700 dark:text-violet-300">
                                <Sparkles className="h-3 w-3" />
                                Thinking
                              </span>
                            )}
                            {m.supports_vision && (
                              <span className="inline-flex items-center gap-1 rounded bg-sky-500/12 px-2 py-0.5 text-sky-700 dark:text-sky-300">
                                <Eye className="h-3 w-3" />
                                Vision
                              </span>
                            )}
                            <button
                              type="button"
                              disabled={savingModelPref || isPreferred}
                              onClick={() => void handleSelectPreferredModel(m.name)}
                              className="rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[11px] hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                            >
                              {isPreferred ? '已设为偏好' : '设为偏好'}
                            </button>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                  <div className="flex items-center gap-2">
                    <FlaskConical className="h-4 w-4 text-[var(--brand)]" />
                    <h3 className="text-sm font-semibold">测试模型解析 (/api/models/resolve)</h3>
                  </div>
                  <p className="text-[11px] text-[var(--text-muted)]">
                    校验目标模型标识、Thinking 能力开关及网关路由是否可正确解析（底层请求仍遵循
                    LiteLLM 兼容协议不透传 reasoning_effort）。
                  </p>
                  <div className="flex flex-wrap items-center gap-2.5">
                    <select
                      value={resolveModelName}
                      onChange={(e) => setResolveModelName(e.target.value)}
                      aria-label="选择测试解析模型"
                      className="font-mono-num min-w-52 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                    >
                      {(modelCatalog?.models ?? []).map((m) => (
                        <option key={m.name} value={m.name}>
                          {m.name} ({m.display_name})
                        </option>
                      ))}
                    </select>
                    <label className="inline-flex cursor-pointer items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2">
                      <input
                        type="checkbox"
                        checked={resolveThinking}
                        onChange={(e) => setResolveThinking(e.target.checked)}
                      />
                      <span>请求启用 Thinking</span>
                    </label>
                    <button
                      type="button"
                      disabled={resolvingModel}
                      onClick={() => void handleTestModelResolve()}
                      className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                    >
                      {resolvingModel ? '解析中...' : '测试解析'}
                    </button>
                  </div>
                  {resolvedResult && (
                    <div className="rounded-xl border border-emerald-500/30 bg-emerald-500/8 p-3.5 space-y-1.5">
                      <div className="flex flex-wrap items-center gap-2 font-semibold text-emerald-700 dark:text-emerald-300">
                        <CheckCircle2 className="h-4 w-4" />
                        <span>
                          解析通过：{resolvedResult.display_name} ({resolvedResult.model_name})
                        </span>
                      </div>
                      <div className="font-mono-num flex flex-wrap gap-3 text-[11px] text-[var(--text-secondary)]">
                        <span>Provider: {resolvedResult.provider}</span>
                        <span>Thinking 支持: {resolvedResult.supports_thinking ? '是' : '否'}</span>
                        <span>Thinking 生效: {resolvedResult.thinking_enabled ? '已启用' : '关闭'}</span>
                        <span>Vision 支持: {resolvedResult.supports_vision ? '是' : '否'}</span>
                      </div>
                    </div>
                  )}
                </section>
              </div>
            )}

            {/* 2. 用户管理（仅 Admin） */}
            {activeTab === 'users' && (
              <div className="space-y-5 text-xs">
                {!isAdmin ? (
                  <div className="rounded-2xl border border-amber-500/30 bg-amber-500/10 p-5 text-amber-700 dark:text-amber-300">
                    仅系统管理员（admin）可访问用户管理面板。
                  </div>
                ) : (
                  <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div>
                        <h3 className="text-sm font-semibold">平台账号治理 ({adminUsers.length})</h3>
                        <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                          查看全部已注册用户并控制账号启停。停用后将立即递增
                          token_version，使该账号旧 JWT 立刻失效；禁止停用自己或最后一位活跃管理员。
                        </p>
                      </div>
                      <button
                        type="button"
                        disabled={fetchingAdminUsers}
                        onClick={() => void refetchAdminUsers()}
                        className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)] disabled:opacity-50"
                      >
                        <RefreshCw
                          className={`h-3.5 w-3.5 ${fetchingAdminUsers ? 'animate-spin' : ''}`}
                        />
                        刷新列表
                      </button>
                    </div>

                    {(adminUsersQueryError || adminUserError) && (
                      <div
                        role="alert"
                        className="flex items-center gap-2 rounded-xl border border-rose-500/35 bg-rose-500/10 px-3.5 py-2.5 text-rose-700 dark:text-rose-300"
                      >
                        <AlertTriangle className="h-4 w-4 shrink-0" />
                        <span>
                          {adminUserError ||
                            (adminUsersQueryError instanceof Error
                              ? adminUsersQueryError.message
                              : '加载用户列表失败')}
                        </span>
                      </div>
                    )}

                    {loadingAdminUsers ? (
                      <div className="py-8 text-center text-[var(--text-muted)]">
                        正在加载用户列表...
                      </div>
                    ) : adminUsers.length === 0 ? (
                      <div className="rounded-xl border border-dashed border-[var(--border-subtle)] p-6 text-center text-[var(--text-muted)]">
                        暂无持久化用户账号（如当前处于免鉴权本地开发模式，可通过初始化管理员创建账号）。
                      </div>
                    ) : (
                      <div className="space-y-2.5">
                        {adminUsers.map((row) => {
                          const isSelf = Boolean(me?.id && row.id === me.id);
                          const isBusy = togglingUserId === row.id;
                          return (
                            <div
                              key={row.id}
                              className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-4 py-3"
                            >
                              <div className="min-w-0 space-y-0.5">
                                <div className="flex flex-wrap items-center gap-2">
                                  <span className="font-semibold">{row.username}</span>
                                  {isSelf && (
                                    <span className="rounded bg-[var(--brand-soft)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--brand)]">
                                      当前登录
                                    </span>
                                  )}
                                  <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] uppercase text-[var(--text-secondary)]">
                                    {row.role}
                                  </span>
                                  <StatusBadge
                                    status={row.is_active ? 'active' : 'disabled'}
                                    label={row.is_active ? '已启用' : '已停用'}
                                  />
                                </div>
                                <div className="font-mono-num text-[11px] text-[var(--text-muted)]">
                                  {row.email} · ID: {row.id} · 创建于 {formatTime(row.created_at)}
                                </div>
                              </div>
                              <button
                                type="button"
                                disabled={isBusy || (row.is_active && isSelf)}
                                onClick={() => void handleToggleAdminUser(row)}
                                title={
                                  row.is_active && isSelf ? '禁止停用当前登录的管理员账号' : undefined
                                }
                                className={`inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 font-medium transition disabled:cursor-not-allowed disabled:opacity-45 ${
                                  row.is_active
                                    ? 'border-rose-500/35 text-rose-600 hover:bg-rose-500/10'
                                    : 'border-emerald-500/35 text-emerald-700 hover:bg-emerald-500/10 dark:text-emerald-300'
                                }`}
                              >
                                {row.is_active ? (
                                  <>
                                    <UserX className="h-3.5 w-3.5" />
                                    {isBusy ? '停用中...' : '停用账号'}
                                  </>
                                ) : (
                                  <>
                                    <UserCheck className="h-3.5 w-3.5" />
                                    {isBusy ? '启用中...' : '重新启用'}
                                  </>
                                )}
                              </button>
                            </div>
                          );
                        })}
                      </div>
                    )}
                  </section>
                )}
              </div>
            )}

            {/* 3. 账号与安全 */}
            {activeTab === 'account' && (
              <div className="space-y-5 text-xs">
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="flex items-center justify-between gap-2">
                    <h3 className="text-sm font-semibold">个人资料</h3>
                    <StatusBadge
                      status={me?.is_active !== false ? 'active' : 'disabled'}
                      label={me?.is_active !== false ? '账号正常' : '已停用'}
                    />
                  </div>
                  <div className="mt-3 grid grid-cols-2 gap-3 sm:grid-cols-4">
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">用户名</div>
                      <div className="mt-1 font-semibold">{me?.username ?? 'local-dev'}</div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">角色权限</div>
                      <div className="mt-1 font-semibold uppercase">{me?.role ?? 'admin'}</div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">电子邮箱</div>
                      <div className="mt-1 truncate">{me?.email ?? '-'}</div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">创建时间</div>
                      <div className="font-mono-num mt-1">{formatTime(me?.created_at)}</div>
                    </div>
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                  <div>
                    <h3 className="text-sm font-semibold">修改登录密码</h3>
                    <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                      更新密码后将自动递增 token_version，其他设备上的旧登录会话将立即失效。
                    </p>
                  </div>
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

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                  <div>
                    <h3 className="text-sm font-semibold">个人访问令牌 (PAT)</h3>
                    <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                      用于 CLI、Webhook 与外部脚本调用 Waker Java REST / AG-UI API，可随时吊销。
                    </p>
                  </div>
                  <div className="flex flex-wrap gap-2">
                    <input
                      type="text"
                      value={patName}
                      onChange={(e) => setPatName(e.target.value)}
                      placeholder="令牌用途（如：CI Webhook / CLI）"
                      className="min-w-52 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                    />
                    <div className="flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5">
                      <input
                        type="number"
                        min={1}
                        max={365}
                        value={patDays}
                        onChange={(e) => setPatDays(Number(e.target.value) || 30)}
                        aria-label="有效天数"
                        className="font-mono-num w-14 bg-transparent py-2 outline-none"
                      />
                      <span className="text-[11px] text-[var(--text-muted)]">天有效</span>
                    </div>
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
                          className="inline-flex shrink-0 items-center gap-1 text-[var(--brand)]"
                        >
                          <Copy className="h-3.5 w-3.5" />
                          复制
                        </button>
                      </div>
                    </div>
                  )}

                  {pats.length === 0 ? (
                    <div className="rounded-xl border border-dashed border-[var(--border-subtle)] p-4 text-center text-[var(--text-muted)]">
                      暂未签发任何 PAT 令牌
                    </div>
                  ) : (
                    <div className="space-y-2">
                      {pats.map((p) => (
                        <div
                          key={p.id}
                          className="flex items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2.5"
                        >
                          <div>
                            <span className="font-semibold">{p.name}</span>{' '}
                            <span className="font-mono-num text-[var(--text-muted)]">
                              ({p.token_prefix}***)
                            </span>
                            <div className="font-mono-num mt-0.5 text-[11px] text-[var(--text-muted)]">
                              创建于 {formatTime(p.created_at)} · 过期于 {formatTime(p.expires_at)}
                              {p.last_used_at ? ` · 最近使用 ${formatTime(p.last_used_at)}` : ''}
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
                  )}
                </section>
              </div>
            )}

            {/* 4. 外观 */}
            {activeTab === 'appearance' && (
              <div className="space-y-5 text-xs">
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="flex items-center justify-between gap-2">
                    <div>
                      <h3 className="text-sm font-semibold">界面主题</h3>
                      <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                        支持跟随操作系统外观自动切换，或固定为浅色/深色主题，并自动同步账号偏好。
                      </p>
                    </div>
                    {savingAppearance && (
                      <span className="text-[11px] text-[var(--text-muted)]">同步中...</span>
                    )}
                  </div>
                  <div className="mt-3.5 grid grid-cols-1 gap-3 sm:grid-cols-3">
                    {(
                      [
                        {
                          key: 'system' as const,
                          label: '跟随系统',
                          desc: '自动匹配操作系统深浅色外观',
                          icon: Monitor,
                        },
                        {
                          key: 'light' as const,
                          label: '浅色模式',
                          desc: '明亮清晰，适合日间阅读与审阅',
                          icon: Sun,
                        },
                        {
                          key: 'dark' as const,
                          label: '深色模式',
                          desc: '低眩光暗色画布，适合夜间专注',
                          icon: Moon,
                        },
                      ] as const
                    ).map((opt) => {
                      const Icon = opt.icon;
                      const selected = localTheme === opt.key;
                      return (
                        <button
                          key={opt.key}
                          type="button"
                          disabled={savingAppearance}
                          onClick={() => void handleSaveTheme(opt.key)}
                          className={`flex items-start gap-3 rounded-xl border p-3.5 text-left transition ${
                            selected
                              ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                              : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                          }`}
                        >
                          <Icon className="mt-0.5 h-4 w-4 shrink-0" />
                          <div className="min-w-0">
                            <div className="font-semibold">{opt.label}</div>
                            <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                              {opt.desc}
                            </div>
                          </div>
                        </button>
                      );
                    })}
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="flex items-center gap-2">
                    <Globe className="h-4 w-4 text-[var(--brand)]" />
                    <h3 className="text-sm font-semibold">界面语言偏好</h3>
                  </div>
                  <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                    同步到账号偏好（locale），供工作台显示与数字员工回复语言上下文参考。
                  </p>
                  <div className="mt-3.5 grid grid-cols-1 gap-3 sm:grid-cols-2">
                    {(
                      [
                        {
                          key: 'zh-CN' as const,
                          label: '简体中文 (zh-CN)',
                          desc: '默认中文工作台与中文输出偏好',
                        },
                        {
                          key: 'en-US' as const,
                          label: 'English (en-US)',
                          desc: 'English locale preference synced with your account',
                        },
                      ] as const
                    ).map((opt) => {
                      const selected = localLocale === opt.key;
                      return (
                        <button
                          key={opt.key}
                          type="button"
                          disabled={savingAppearance}
                          onClick={() => void handleSaveLocale(opt.key)}
                          className={`rounded-xl border p-3.5 text-left transition ${
                            selected
                              ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                              : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                          }`}
                        >
                          <div className="font-semibold">{opt.label}</div>
                          <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                            {opt.desc}
                          </div>
                        </button>
                      );
                    })}
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <h3 className="text-sm font-semibold">默认启动模式</h3>
                  <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                    选择登录后默认进入的工作台界面，修改后自动持久化到用户偏好（workspace_mode）与本地存储。
                  </p>
                  <div className="mt-3.5 grid grid-cols-1 gap-3 sm:grid-cols-2">
                    <button
                      type="button"
                      disabled={savingAppearance}
                      onClick={() => void handleSaveDefaultLaunchMode('console')}
                      className={`flex items-start gap-3 rounded-xl border p-3.5 text-left transition ${
                        defaultLaunchMode === 'console'
                          ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                      }`}
                    >
                      <LayoutGrid className="mt-0.5 h-4 w-4 shrink-0" />
                      <div className="min-w-0">
                        <div className="font-semibold">数字员工控制台</div>
                        <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                          完整治理视图：审批中心、主动感知、多员工协同与数字员工管理
                        </div>
                      </div>
                    </button>
                    <button
                      type="button"
                      disabled={savingAppearance}
                      onClick={() => void handleSaveDefaultLaunchMode('research')}
                      className={`flex items-start gap-3 rounded-xl border p-3.5 text-left transition ${
                        defaultLaunchMode === 'research'
                          ? 'border-[var(--brand)] bg-[var(--brand-soft)] text-[var(--brand)]'
                          : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:bg-[var(--bg-subtle)]'
                      }`}
                    >
                      <Sparkles className="mt-0.5 h-4 w-4 shrink-0" />
                      <div className="min-w-0">
                        <div className="font-semibold">研究工作台</div>
                        <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                          DeerFlow 风格三栏布局：聚焦研究对话、项目资料库与 Artifact 预览
                        </div>
                      </div>
                    </button>
                  </div>
                </section>
              </div>
            )}

            {/* 5. 通知 */}
            {activeTab === 'notification' && (
              <div className="space-y-5 text-xs">
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4">
                  <div className="flex flex-wrap items-center justify-between gap-3">
                    <div>
                      <h3 className="text-sm font-semibold">浏览器完成桌面通知</h3>
                      <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                        当长耗时研究回合、后台审批或定时任务完成时，发送系统级桌面通知提醒，并同步
                        notification_enabled 偏好。
                      </p>
                    </div>
                    <button
                      type="button"
                      role="switch"
                      aria-checked={notifEnabled && notifPermission === 'granted'}
                      disabled={savingNotif || notifPermission !== 'granted'}
                      onClick={() => void handleToggleNotification(!notifEnabled)}
                      className={`relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full transition disabled:cursor-not-allowed disabled:opacity-45 ${
                        notifEnabled && notifPermission === 'granted'
                          ? 'bg-[var(--brand)]'
                          : 'bg-[var(--border-subtle)]'
                      }`}
                    >
                      <span
                        className={`inline-block h-4 w-4 transform rounded-full bg-white shadow-xs transition ${
                          notifEnabled && notifPermission === 'granted'
                            ? 'translate-x-6'
                            : 'translate-x-1'
                        }`}
                      />
                    </button>
                  </div>

                  <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-4 space-y-3">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="text-[var(--text-secondary)]">当前浏览器通知权限状态</span>
                      <StatusBadge
                        status={
                          notifPermission === 'granted'
                            ? 'active'
                            : notifPermission === 'denied'
                              ? 'failed'
                              : 'paused'
                        }
                        label={
                          notifPermission === 'granted'
                            ? '已授权 (granted)'
                            : notifPermission === 'denied'
                              ? '已拒绝 (denied)'
                              : notifPermission === 'unsupported'
                                ? '浏览器不支持'
                                : '待申请 (default)'
                        }
                      />
                    </div>

                    {notifPermission === 'unsupported' && (
                      <p className="text-[11px] text-[var(--text-muted)]">
                        当前浏览器或运行上下文不支持 Web Notifications API，请在现代桌面浏览器（HTTPS
                        或 localhost）中打开工作台。
                      </p>
                    )}

                    {notifPermission === 'default' && (
                      <button
                        type="button"
                        onClick={() => void handleRequestNotifPermission()}
                        className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                      >
                        <Bell className="h-3.5 w-3.5" />
                        申请桌面通知权限
                      </button>
                    )}

                    {notifPermission === 'denied' && (
                      <div className="rounded-lg border border-amber-500/35 bg-amber-500/10 p-3 text-[11px] text-amber-700 dark:text-amber-300">
                        浏览器当前拦截了本站点的桌面通知权限。请点击地址栏左侧的站点图标，将「通知」设为允许后重新打开此页面。
                      </div>
                    )}

                    {notifPermission === 'granted' && (
                      <div className="flex flex-wrap items-center gap-2.5 pt-1">
                        <button
                          type="button"
                          onClick={handleSendTestNotification}
                          className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3.5 py-2 font-medium hover:bg-[var(--bg-subtle)]"
                        >
                          <Bell className="h-3.5 w-3.5 text-[var(--brand)]" />
                          发送测试通知
                        </button>
                        <span className="text-[11px] text-[var(--text-muted)]">
                          偏好开关：{notifEnabled ? '已开启' : '已关闭'}
                        </span>
                      </div>
                    )}
                  </div>
                </section>
              </div>
            )}

            {/* 6. IM 渠道（完整保留已修好的钉钉脱敏保存 + 微信 iLink 扫码/二次验证/取消） */}
            {activeTab === 'channels' && (
              <div className="space-y-5">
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
                          <span className="font-semibold uppercase">
                            {p.display_name || p.provider}
                          </span>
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
                                    void queryClient.invalidateQueries({
                                      queryKey: ['channel-providers'],
                                    });
                                    void queryClient.invalidateQueries({
                                      queryKey: ['channels-status'],
                                    });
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
                        <code className="font-mono-num font-semibold">
                          /connect {connectCodeInfo.code}
                        </code>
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

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4">
                  <h4 className="mb-2.5 text-xs font-semibold">
                    已绑定的 IM 会话连接 ({connections.length})
                  </h4>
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
                                  void queryClient.invalidateQueries({
                                    queryKey: ['channel-connections'],
                                  });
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

            {/* 7. 记忆管理 */}
            {activeTab === 'dws' && <DwsPersonalAssistantPanel employees={employees} />}

            {activeTab === 'memory' && (
              <div className="space-y-5 text-xs">
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div>
                      <h3 className="text-sm font-semibold">DeerMem 全局长期记忆摘要</h3>
                      <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                        覆盖当前账号在全部数字员工下的全局记忆事实，支持 JSON 备份导出、导入恢复与一键清空。
                      </p>
                    </div>
                    <button
                      type="button"
                      disabled={fetchingMemory}
                      onClick={() => void refetchMemory()}
                      className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
                    >
                      <RefreshCw className={`h-3 w-3 ${fetchingMemory ? 'animate-spin' : ''}`} />
                      刷新
                    </button>
                  </div>

                  <div className="mt-4 grid grid-cols-2 gap-3 sm:grid-cols-4">
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">全局记忆总数</div>
                      <div className="font-mono-num mt-1 text-base font-semibold">
                        {memoryStats.total}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">关联智能体数</div>
                      <div className="font-mono-num mt-1 text-base font-semibold">
                        {memoryStats.agents.length}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">平均置信度</div>
                      <div className="font-mono-num mt-1 text-base font-semibold">
                        {memoryStats.total > 0 ? memoryStats.avgConfidence.toFixed(2) : '-'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">最近更新时间</div>
                      <div className="font-mono-num mt-1 text-[11px] font-semibold">
                        {formatTime(memoryStats.latestUpdatedAt)}
                      </div>
                    </div>
                  </div>

                  {(memoryBackup?.items ?? []).length > 0 && (
                    <div className="mt-4 space-y-1.5">
                      <div className="text-[11px] font-medium text-[var(--text-muted)]">
                        近期活跃记忆预览（展示前 5 条）
                      </div>
                      {(memoryBackup?.items ?? []).slice(0, 5).map((item, idx) => (
                        <div
                          key={item.id ?? `${idx}`}
                          className="flex items-start justify-between gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2"
                        >
                          <div className="min-w-0 flex-1 text-[var(--text-secondary)]">
                            {item.fact_text}
                          </div>
                          <span className="font-mono-num shrink-0 rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                            {item.agent_name || 'default'}
                          </span>
                        </div>
                      ))}
                    </div>
                  )}
                </section>

                {/* JSON 导出与导入 */}
                <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
                  <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                    <h4 className="text-sm font-semibold">JSON 备份导出</h4>
                    <p className="text-[11px] text-[var(--text-muted)]">
                      将当前账号的全部全局记忆打包为标准 JSON 文件下载到本地，用于迁移或版本备份。
                    </p>
                    <button
                      type="button"
                      disabled={exportingMemory}
                      onClick={() => void handleExportMemoryJson()}
                      className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                    >
                      <Download className="h-3.5 w-3.5" />
                      {exportingMemory ? '正在导出...' : `导出 JSON 备份 (${memoryStats.total} 条)`}
                    </button>
                  </section>

                  <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                    <h4 className="text-sm font-semibold">JSON 文件导入</h4>
                    <p className="text-[11px] text-[var(--text-muted)]">
                      支持选择导出的 JSON 备份文件，严格校验格式、长度与密钥安全后再执行合并或覆盖。
                    </p>
                    <div className="flex flex-wrap items-center gap-2">
                      <select
                        value={importMode}
                        onChange={(e) => {
                          setImportMode(e.target.value as 'replace' | 'merge');
                          setImportConfirmChecked(false);
                        }}
                        aria-label="记忆导入模式"
                        className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 outline-none"
                      >
                        <option value="replace">覆盖替换现有全局记忆 (replace)</option>
                        <option value="merge">合并追加到现有记忆 (merge)</option>
                      </select>
                      <input
                        ref={fileInputRef}
                        type="file"
                        accept=".json,application/json"
                        className="hidden"
                        onChange={(e) => void handleSelectMemoryFile(e.target.files?.[0] ?? null)}
                      />
                      <button
                        type="button"
                        onClick={() => fileInputRef.current?.click()}
                        className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 font-medium hover:bg-[var(--bg-subtle)]"
                      >
                        <Upload className="h-3.5 w-3.5" />
                        选择 JSON 文件
                      </button>
                    </div>

                    {pendingImportFile && (
                      <div className="rounded-xl border border-[var(--brand)]/35 bg-[var(--brand-soft)]/50 p-3 space-y-2.5">
                        <div className="font-medium">
                          待导入文件：<code className="font-mono-num">{pendingImportFile.filename}</code>
                          （共 {pendingImportFile.items.length} 条，覆盖 {pendingImportFile.agentCount} 个智能体）
                        </div>
                        {importMode === 'replace' && (
                          <label className="flex cursor-pointer items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 p-2.5 text-[11px] text-amber-800 dark:text-amber-200">
                            <input
                              type="checkbox"
                              checked={importConfirmChecked}
                              onChange={(e) => setImportConfirmChecked(e.target.checked)}
                              className="mt-0.5"
                            />
                            <span>
                              我已知晓覆盖导入将清空当前已有的 {memoryStats.total} 条全局记忆，并替换为备份文件中的{' '}
                              {pendingImportFile.items.length} 条记忆。
                            </span>
                          </label>
                        )}
                        <div className="flex items-center gap-2">
                          <button
                            type="button"
                            disabled={
                              importingMemory || (importMode === 'replace' && !importConfirmChecked)
                            }
                            onClick={() => void handleExecuteMemoryImport()}
                            className="rounded-lg bg-[var(--brand)] px-3.5 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                          >
                            {importingMemory
                              ? '导入中...'
                              : importMode === 'replace'
                                ? '确认覆盖导入'
                                : '确认合并导入'}
                          </button>
                          <button
                            type="button"
                            onClick={() => {
                              setPendingImportFile(null);
                              setImportConfirmChecked(false);
                            }}
                            className="rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                          >
                            取消
                          </button>
                        </div>
                      </div>
                    )}
                  </section>
                </div>

                {/* 危险区域：一键清空全部记忆二次确认 */}
                <section className="rounded-2xl border border-rose-500/35 bg-rose-500/5 p-5 space-y-3">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div>
                      <h4 className="flex items-center gap-1.5 text-sm font-semibold text-rose-600 dark:text-rose-400">
                        <AlertTriangle className="h-4 w-4" />
                        危险操作：清空全部全局记忆
                      </h4>
                      <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                        永久删除当前账号下全部全局记忆事实（不影响其他用户与项目级独立记忆），建议先导出 JSON 备份。
                      </p>
                    </div>
                    {!clearStepConfirm ? (
                      <button
                        type="button"
                        disabled={memoryStats.total === 0}
                        onClick={() => setClearStepConfirm(true)}
                        className="inline-flex items-center gap-1.5 rounded-lg border border-rose-500/40 px-3.5 py-2 font-medium text-rose-600 hover:bg-rose-500/10 disabled:opacity-45"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                        清空全部记忆
                      </button>
                    ) : (
                      <div className="flex items-center gap-2">
                        <span className="text-[11px] font-semibold text-rose-600 dark:text-rose-400">
                          确认删除全部 {memoryStats.total} 条记忆？
                        </span>
                        <button
                          type="button"
                          disabled={clearingMemory}
                          onClick={() => void handleClearAllMemories()}
                          className="rounded-lg bg-rose-600 px-3.5 py-1.5 font-medium text-white hover:bg-rose-700 disabled:opacity-50"
                        >
                          {clearingMemory ? '清空中...' : '确认永久清空'}
                        </button>
                        <button
                          type="button"
                          onClick={() => setClearStepConfirm(false)}
                          className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                        >
                          取消
                        </button>
                      </div>
                    )}
                  </div>
                </section>
              </div>
            )}

            {/* 8. 子智能体 */}
            {activeTab === 'subagents' && (
              <div className="space-y-4 text-xs">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="relative min-w-56 flex-1">
                    <Search className="pointer-events-none absolute top-2.5 left-3 h-3.5 w-3.5 text-[var(--text-muted)]" />
                    <input
                      type="text"
                      value={subagentQuery}
                      onChange={(e) => setSubagentQuery(e.target.value)}
                      placeholder="按名称、角色、模型、工具或技能筛选子智能体..."
                      className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] py-2 pr-3 pl-8 outline-none focus:border-[var(--brand)]"
                    />
                  </div>
                  <div className="flex items-center gap-2">
                    <button
                      type="button"
                      disabled={fetchingEmployees}
                      onClick={() => void refetchEmployees()}
                      className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-2 hover:bg-[var(--bg-subtle)]"
                    >
                      <RefreshCw
                        className={`h-3.5 w-3.5 ${fetchingEmployees ? 'animate-spin' : ''}`}
                      />
                      刷新
                    </button>
                    {onNavigateToEmployees && (
                      <button
                        type="button"
                        onClick={() => {
                          onClose();
                          onNavigateToEmployees();
                        }}
                        className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3.5 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                      >
                        <ExternalLink className="h-3.5 w-3.5" />
                        打开数字员工管理页
                      </button>
                    )}
                  </div>
                </div>

                {filteredEmployees.length === 0 ? (
                  <div className="rounded-2xl border border-dashed border-[var(--border-subtle)] p-8 text-center text-[var(--text-muted)]">
                    未找到匹配的数字员工或子智能体配置
                  </div>
                ) : (
                  <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
                    {filteredEmployees.map((emp) => (
                      <div
                        key={emp.employee_id}
                        className="flex flex-col justify-between rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-3"
                      >
                        <div className="space-y-2">
                          <div className="flex items-start justify-between gap-2">
                            <div className="min-w-0">
                              <div className="flex items-center gap-1.5">
                                <Bot className="h-4 w-4 shrink-0 text-[var(--brand)]" />
                                <span className="truncate text-sm font-semibold">{emp.name}</span>
                                {emp.is_default && <StatusBadge status="active" label="默认" />}
                              </div>
                              <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">
                                {emp.role}
                                {emp.department ? ` · ${emp.department}` : ''} ·{' '}
                                <code className="font-mono-num">{emp.employee_id}</code>
                              </div>
                            </div>
                            <StatusBadge
                              status={emp.enabled ? 'active' : 'disabled'}
                              label={emp.enabled ? '已启用' : '已禁用'}
                            />
                          </div>

                          <div className="font-mono-num flex flex-wrap gap-2 text-[11px] text-[var(--text-secondary)]">
                            <span className="rounded bg-[var(--bg-subtle)] px-2 py-0.5">
                              模型：{emp.model || '继承默认模型'}
                            </span>
                            <span className="rounded bg-[var(--bg-subtle)] px-2 py-0.5">
                              最大步数：{emp.max_steps}
                            </span>
                          </div>

                          <div className="space-y-1.5">
                            <div className="flex flex-wrap items-center gap-1">
                              <Wrench className="h-3 w-3 text-[var(--text-muted)]" />
                              <span className="text-[10px] text-[var(--text-muted)]">工具：</span>
                              {(emp.allowed_tools ?? []).length === 0 ? (
                                <span className="text-[10px] text-[var(--text-muted)]">默认全部</span>
                              ) : (
                                emp.allowed_tools.slice(0, 6).map((tool) => (
                                  <span
                                    key={tool}
                                    className="font-mono-num rounded bg-[var(--bg-canvas)] px-1.5 py-0.5 text-[10px] border border-[var(--border-subtle)]"
                                  >
                                    {tool}
                                  </span>
                                ))
                              )}
                              {(emp.allowed_tools ?? []).length > 6 && (
                                <span className="text-[10px] text-[var(--text-muted)]">
                                  +{emp.allowed_tools.length - 6}
                                </span>
                              )}
                            </div>

                            {(emp.skills ?? []).length > 0 && (
                              <div className="flex flex-wrap items-center gap-1">
                                <Sparkles className="h-3 w-3 text-[var(--text-muted)]" />
                                <span className="text-[10px] text-[var(--text-muted)]">技能：</span>
                                {emp.skills.slice(0, 5).map((sk) => (
                                  <span
                                    key={sk}
                                    className="rounded bg-[var(--brand-soft)] px-1.5 py-0.5 text-[10px] text-[var(--brand)]"
                                  >
                                    {sk}
                                  </span>
                                ))}
                              </div>
                            )}

                            {(emp.interrupt_on ?? []).length > 0 && (
                              <div className="flex flex-wrap items-center gap-1">
                                <Shield className="h-3 w-3 text-amber-500" />
                                <span className="text-[10px] text-amber-600 dark:text-amber-300">
                                  HITL 审批拦截：{emp.interrupt_on.join(', ')}
                                </span>
                              </div>
                            )}
                          </div>
                        </div>

                        {onNavigateToEmployees && (
                          <div className="flex justify-end border-t border-[var(--border-subtle)] pt-2.5">
                            <button
                              type="button"
                              onClick={() => {
                                onClose();
                                onNavigateToEmployees(emp.employee_id);
                              }}
                              className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[11px] font-medium hover:bg-[var(--bg-subtle)]"
                            >
                              <ExternalLink className="h-3 w-3 text-[var(--brand)]" />
                              快捷跳转编辑
                            </button>
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}

            {/* 9. 关于 */}
            {activeTab === 'about' && (
              <div className="space-y-5 text-xs">
                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                  <div className="flex flex-wrap items-center justify-between gap-3">
                    <div className="flex items-center gap-3">
                      <div className="flex h-11 w-11 items-center justify-center rounded-2xl bg-[var(--brand)] text-base font-bold text-white shadow-xs">
                        W
                      </div>
                      <div>
                        <h3 className="text-base font-semibold">Waker Java</h3>
                        <p className="text-[11px] text-[var(--text-muted)]">
                          基于 AgentScope Java 底座构建的企业级数字员工与深度研究平台
                        </p>
                      </div>
                    </div>
                    <span className="font-mono-num rounded-full border border-[var(--brand)]/30 bg-[var(--brand-soft)] px-3 py-1 text-[11px] font-semibold text-[var(--brand)]">
                      v0.1.0-SNAPSHOT · Java 21
                    </span>
                  </div>
                  <div className="grid grid-cols-1 gap-2.5 pt-2 sm:grid-cols-3">
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">智能体底座</div>
                      <div className="mt-1 font-semibold">AgentScope Java Harness</div>
                      <div className="mt-0.5 text-[10px] text-[var(--text-muted)]">
                        AG-UI SSE 流式协议 · HITL 高危审批 · 虚拟线程并发
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">记忆与知识引擎</div>
                      <div className="mt-1 font-semibold">DeerMem & 项目资料库</div>
                      <div className="mt-0.5 text-[10px] text-[var(--text-muted)]">
                        半衰期衰减淘汰 · JSON 备份恢复 · 回收站保护
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">多端协同与调度</div>
                      <div className="mt-1 font-semibold">IM 渠道 & 定时巡检</div>
                      <div className="mt-0.5 text-[10px] text-[var(--text-muted)]">
                        钉钉 Stream · 微信 iLink · Cron / Interval / Once 调度
                      </div>
                    </div>
                  </div>
                </section>

                <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
                  <div className="flex items-center justify-between">
                    <div className="flex items-center gap-2">
                      <Activity className="h-4 w-4 text-[var(--brand)]" />
                      <h3 className="text-sm font-semibold">平台健康状态摘要</h3>
                    </div>
                    <button
                      type="button"
                      onClick={() => void refetchHealth()}
                      className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
                    >
                      <RefreshCw className={`h-3 w-3 ${fetchingHealth ? 'animate-spin' : ''}`} />
                      重新检查
                    </button>
                  </div>

                  <div className="grid grid-cols-2 gap-3 sm:grid-cols-4">
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">健康状态</div>
                      <div className="mt-1 flex items-center gap-1.5 text-sm font-semibold">
                        <CheckCircle2 className="h-4 w-4 text-emerald-500" />
                        {health?.status ?? 'UP'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">默认模型</div>
                      <div className="font-mono-num mt-1 truncate font-semibold">
                        {health?.defaultModel || features?.default_model || '-'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">可用 LLM 许可</div>
                      <div className="font-mono-num mt-1 text-sm font-semibold">
                        {health?.availableLlmPermits ?? '-'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-[var(--bg-subtle)] p-3">
                      <div className="text-[10px] text-[var(--text-muted)]">活跃 LLM 调用</div>
                      <div className="font-mono-num mt-1 text-sm font-semibold">
                        {health?.activeLlmCalls ?? 0}
                      </div>
                    </div>
                  </div>

                  {features && (
                    <div className="flex flex-wrap gap-2 pt-1">
                      {[
                        ['鉴权保护', features.auth_enabled],
                        ['AG-UI 流式', features.agui],
                        ['数字员工', features.digital_employees],
                        ['主动感知', features.proactive_signals],
                        ['IM 渠道', features.im_channels],
                        ['HITL 审批', features.hitl_approvals],
                        ['多员工协同', features.team_collaboration],
                      ].map(([label, enabled]) => (
                        <span
                          key={String(label)}
                          className={`rounded-full px-2.5 py-1 text-[11px] font-medium ${
                            enabled
                              ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                              : 'bg-[var(--bg-subtle)] text-[var(--text-muted)]'
                          }`}
                        >
                          {String(label)}: {enabled ? '已启用' : '关闭'}
                        </span>
                      ))}
                    </div>
                  )}

                  {health?.traceId && (
                    <div className="font-mono-num text-[11px] text-[var(--text-muted)]">
                      Trace ID: {health.traceId}
                    </div>
                  )}
                </section>
              </div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
