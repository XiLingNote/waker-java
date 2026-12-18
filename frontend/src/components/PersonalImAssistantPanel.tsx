import { useEffect, useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Copy,
  ExternalLink,
  FolderPlus,
  LogOut,
  MessageSquareReply,
  Play,
  Plus,
  RefreshCw,
  Search,
  Send,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Square,
  Trash2,
  X,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import type {
  DigitalEmployee,
  DwsAutoReplyMode,
  DwsAutoReplyScope,
  DwsDeviceLoginSnapshot,
  LarkAuthSessionInfo,
  LarkAutoReplyMode,
  PersonalImPlatform,
} from '../types/waker';
import {
  addWatchChatId,
  countPendingDrafts,
  filterUnifiedPersonalImLogs,
  getPersonalImPlatformMeta,
  hasWatchChatId,
  mergeUnifiedPersonalImLogs,
  parseCsvIdList,
  removeWatchChatId,
  type PersonalImLogStatusFilter,
  type PersonalImPlatformFilter,
  type UnifiedPersonalImLogItem,
} from '../utils/personalImHelpers';
import { PlatformIcon } from './PlatformIcon';
import { StatusBadge, formatTime } from './StatusBadge';
import { useToast } from './ToastProvider';

interface PersonalImAssistantPanelProps {
  employees: DigitalEmployee[];
  onOpenChannels?: () => void;
}

const LOG_STATUS_LABELS: Record<string, { label: string; cls: string }> = {
  draft: { label: '待审批草稿', cls: 'bg-amber-500/15 text-amber-600 dark:text-amber-400' },
  sending: { label: '发送中', cls: 'bg-sky-500/15 text-sky-600 dark:text-sky-400' },
  sent: { label: '已发送', cls: 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400' },
  skipped: { label: '已跳过', cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]' },
  failed: { label: '发送失败', cls: 'bg-rose-500/15 text-rose-600 dark:text-rose-400' },
  discarded: { label: '已丢弃', cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]' },
};

function getListenerStatusBadge(running: boolean | undefined, state: string | undefined): {
  status: string;
  label: string;
} {
  const normalized = (state ?? '').toLowerCase();
  if (running || normalized === 'listening' || normalized === 'running' || normalized === 'polling') {
    return { status: 'active', label: normalized === 'polling' ? '轮询接管中' : '接管运行中' };
  }
  if (normalized === 'starting') {
    return { status: 'pending', label: '正在启动' };
  }
  if (normalized === 'error') {
    return { status: 'failed', label: '运行异常' };
  }
  return { status: 'disabled', label: '未启动' };
}

async function copyTextWithFallback(text: string): Promise<boolean> {
  if (!text) return false;
  if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // Fallback for non-HTTPS origins or restricted clipboard permissions
    }
  }
  if (typeof document !== 'undefined') {
    const textarea = document.createElement('textarea');
    textarea.value = text;
    textarea.setAttribute('readonly', '');
    textarea.style.position = 'fixed';
    textarea.style.opacity = '0';
    document.body.appendChild(textarea);
    textarea.select();
    try {
      return document.execCommand('copy');
    } finally {
      document.body.removeChild(textarea);
    }
  }
  return false;
}

export function PersonalImAssistantPanel({
  employees,
  onOpenChannels,
}: PersonalImAssistantPanelProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [activePlatform, setActivePlatform] = useState<PersonalImPlatform>('dingtalk');

  // ---------- 个人钉钉 DWS 状态 ----------
  const [dwsLoginSession, setDwsLoginSession] = useState<DwsDeviceLoginSnapshot | null>(null);
  const [intlLogin, setIntlLogin] = useState(false);
  const [confirmLogoutDws, setConfirmLogoutDws] = useState(false);

  const [dwsEnabled, setDwsEnabled] = useState(false);
  const [dwsMode, setDwsMode] = useState<DwsAutoReplyMode>('draft');
  const [dwsScope, setDwsScope] = useState<DwsAutoReplyScope>('direct');
  const [dwsEmployeeId, setDwsEmployeeId] = useState('');
  const [dwsCustomInstructions, setDwsCustomInstructions] = useState('');
  const [dwsExcludedText, setDwsExcludedText] = useState('');
  const [dwsMaxPerHour, setDwsMaxPerHour] = useState(20);
  const [dwsCooldownSec, setDwsCooldownSec] = useState(60);
  const [dwsWatchChatIds, setDwsWatchChatIds] = useState('');
  const [dwsForwardToUser, setDwsForwardToUser] = useState('');
  const [dwsChatPickerOpen, setDwsChatPickerOpen] = useState(false);
  const [dwsChatSearchInput, setDwsChatSearchInput] = useState('');
  const [dwsChatSearchSubmitted, setDwsChatSearchSubmitted] = useState('');
  const [dwsChatNameMap, setDwsChatNameMap] = useState<Record<string, string>>(() => {
    try {
      const raw = localStorage.getItem('waker.dws.chatNames.v1');
      if (raw) {
        const parsed = JSON.parse(raw) as unknown;
        if (parsed && typeof parsed === 'object') {
          return parsed as Record<string, string>;
        }
      }
    } catch {
      // ignore storage errors
    }
    return {};
  });

  // ---------- 个人飞书 Lark 状态 ----------
  const [larkLoginSession, setLarkLoginSession] = useState<LarkAuthSessionInfo | null>(null);
  const [confirmClearLark, setConfirmClearLark] = useState(false);

  const [larkEnabled, setLarkEnabled] = useState(false);
  const [larkMode, setLarkMode] = useState<LarkAutoReplyMode>('draft_approval');
  const [larkEmployeeId, setLarkEmployeeId] = useState('');
  const [larkWatchChatIds, setLarkWatchChatIds] = useState('');
  const [larkPollInterval, setLarkPollInterval] = useState(30);
  const [larkAllowedChatIds, setLarkAllowedChatIds] = useState('');
  const [larkAllowedSenderIds, setLarkAllowedSenderIds] = useState('');
  const [larkExcludedText, setLarkExcludedText] = useState('');
  const [larkCustomPrompt, setLarkCustomPrompt] = useState('');
  const [larkReplySuffix, setLarkReplySuffix] = useState('');
  const [larkMaxDailyReplies, setLarkMaxDailyReplies] = useState(50);
  const [larkCooldownSec, setLarkCooldownSec] = useState(60);

  // 飞书会话查询选择器
  const [chatPickerOpen, setChatPickerOpen] = useState(false);
  const [chatSearchInput, setChatSearchInput] = useState('');
  const [chatSearchSubmitted, setChatSearchSubmitted] = useState('');

  // ---------- 跨平台统一日志筛选 & 草稿编辑 ----------
  const [logPlatformFilter, setLogPlatformFilter] = useState<PersonalImPlatformFilter>('all');
  const [logStatusFilter, setLogStatusFilter] = useState<PersonalImLogStatusFilter>('all');
  const [logSearchQuery, setLogSearchQuery] = useState('');
  const [draftEdits, setDraftEdits] = useState<Record<string, string>>({});

  // ---------- Queries ----------
  const dwsStatusQuery = useQuery({
    queryKey: ['dws-status'],
    queryFn: () => wakerApi.getDwsStatus(),
    refetchInterval: 15_000,
  });

  const dwsSettingsQuery = useQuery({
    queryKey: ['dws-auto-reply-settings'],
    queryFn: () => wakerApi.getDwsAutoReplySettings(),
  });

  const dwsLogsQuery = useQuery({
    queryKey: ['dws-auto-reply-logs', logStatusFilter, logSearchQuery],
    queryFn: () =>
      wakerApi.listDwsAutoReplyLogsResponse({
        status: logStatusFilter,
        q: logSearchQuery,
        limit: 100,
      }),
    refetchInterval: 10_000,
  });

  const larkStatusQuery = useQuery({
    queryKey: ['lark-status'],
    queryFn: () => wakerApi.getLarkStatus(),
    refetchInterval: 15_000,
  });

  const larkSettingsQuery = useQuery({
    queryKey: ['lark-assistant-settings'],
    queryFn: () => wakerApi.getLarkAssistantSettings(),
  });

  const larkLogsQuery = useQuery({
    queryKey: ['lark-assistant-logs', logStatusFilter, logSearchQuery],
    queryFn: () =>
      wakerApi.listLarkAssistantLogs({
        status: logStatusFilter,
        q: logSearchQuery,
        limit: 100,
      }),
    refetchInterval: 10_000,
  });

  const larkChatsQuery = useQuery({
    queryKey: ['lark-chats', chatSearchSubmitted],
    queryFn: () => wakerApi.listLarkChats(chatSearchSubmitted),
    enabled: activePlatform === 'feishu' && chatPickerOpen,
  });

  const dwsChatsQuery = useQuery({
    queryKey: ['dws-chats', dwsChatSearchSubmitted],
    queryFn: () => wakerApi.listDwsChats(dwsChatSearchSubmitted),
    enabled: activePlatform === 'dingtalk' && dwsChatPickerOpen,
    staleTime: 60_000,
  });

  const dwsWatchChatIdList = useMemo(() => parseCsvIdList(dwsWatchChatIds), [dwsWatchChatIds]);

  const dwsChatNameLookupQuery = useQuery({
    queryKey: ['dws-chats', ''],
    queryFn: () => wakerApi.listDwsChats(),
    enabled:
      activePlatform === 'dingtalk' &&
      dwsScope === 'group' &&
      dwsWatchChatIdList.length > 0 &&
      Boolean(dwsStatusQuery.data?.authenticated),
    staleTime: 60_000,
  });

  useEffect(() => {
    const allChats = [
      ...(dwsChatNameLookupQuery.data?.chats ?? []),
      ...(dwsChatsQuery.data?.chats ?? []),
    ];
    if (allChats.length === 0) return;
    setDwsChatNameMap((prev) => {
      let changed = false;
      const next = { ...prev };
      for (const chat of allChats) {
        if (chat.chat_id && chat.name && next[chat.chat_id] !== chat.name) {
          next[chat.chat_id] = chat.name;
          changed = true;
        }
      }
      if (changed) {
        try {
          localStorage.setItem('waker.dws.chatNames.v1', JSON.stringify(next));
        } catch {
          // ignore storage quota errors
        }
      }
      return changed ? next : prev;
    });
  }, [dwsChatNameLookupQuery.data, dwsChatsQuery.data]);

  // 同步个人钉钉配置表单
  useEffect(() => {
    const s = dwsSettingsQuery.data;
    if (!s) return;
    setDwsEnabled(s.enabled);
    setDwsMode(s.mode);
    setDwsScope(s.scope);
    setDwsEmployeeId(s.employee_id ?? '');
    setDwsCustomInstructions(s.custom_instructions ?? '');
    setDwsExcludedText((s.excluded_senders ?? []).join(', '));
    setDwsMaxPerHour(s.max_replies_per_hour ?? 20);
    setDwsCooldownSec(s.conversation_cooldown_seconds ?? 60);
    setDwsWatchChatIds(s.watch_chat_ids ?? '');
    setDwsForwardToUser(s.forward_to_user ?? '');
  }, [dwsSettingsQuery.data]);

  // 同步个人飞书配置表单
  useEffect(() => {
    const s = larkSettingsQuery.data;
    if (!s) return;
    setLarkEnabled(s.enabled);
    setLarkMode(s.mode ?? 'draft_approval');
    setLarkEmployeeId(s.employee_id ?? '');
    setLarkWatchChatIds(s.watch_chat_ids ?? '');
    setLarkPollInterval(s.poll_interval_seconds ?? 30);
    setLarkAllowedChatIds(s.allowed_chat_ids ?? '');
    setLarkAllowedSenderIds(s.allowed_sender_ids ?? '');
    setLarkExcludedText((s.excluded_senders ?? []).join(', '));
    setLarkCustomPrompt(s.custom_prompt ?? '');
    setLarkReplySuffix(s.reply_suffix ?? '');
    setLarkMaxDailyReplies(s.max_daily_replies ?? 50);
    setLarkCooldownSec(s.conversation_cooldown_seconds ?? 60);
  }, [larkSettingsQuery.data]);

  // 轮询个人钉钉设备码登录
  useEffect(() => {
    if (!dwsLoginSession) return;
    if (['completed', 'failed', 'cancelled', 'expired'].includes(dwsLoginSession.status)) {
      return;
    }
    const timer = window.setInterval(async () => {
      try {
        const next = await wakerApi.pollDwsDeviceLogin(dwsLoginSession.session_id);
        setDwsLoginSession(next);
        if (next.status === 'completed') {
          notify('个人钉钉 DWS 授权成功');
          void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
        } else if (next.status === 'failed' || next.status === 'expired') {
          notify(next.message || '个人钉钉授权未完成', 'error');
        }
      } catch {
        // Ignore transient poll errors
      }
    }, 2000);
    return () => window.clearInterval(timer);
  }, [dwsLoginSession, notify, queryClient]);

  // 轮询个人飞书 OAuth 登录
  useEffect(() => {
    if (!larkLoginSession) return;
    if (['completed', 'failed', 'cancelled', 'expired'].includes(larkLoginSession.status)) {
      return;
    }
    const loginId = larkLoginSession.login_id || larkLoginSession.session_id;
    const timer = window.setInterval(async () => {
      try {
        const next = await wakerApi.getLarkAuthSession(loginId);
        setLarkLoginSession(next);
        if (next.status === 'completed') {
          notify(
            next.kind === 'config_init_new'
              ? '个人飞书应用初始化成功，请点击「发起飞书 OAuth 授权登录」完成账号授权'
              : '个人飞书授权成功',
          );
          void queryClient.invalidateQueries({ queryKey: ['lark-status'] });
        } else if (next.status === 'failed' || next.status === 'expired') {
          notify(next.message || '个人飞书操作未完成', 'error');
        }
      } catch {
        // Ignore transient poll errors
      }
    }, 2000);
    return () => window.clearInterval(timer);
  }, [larkLoginSession, notify, queryClient]);

  // ---------- 个人钉钉 Mutations ----------
  const initDwsProfileMut = useMutation({
    mutationFn: () => wakerApi.initDwsProfile(),
    onSuccess: () => {
      notify('已初始化个人钉钉隔离目录');
      void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
    },
    onError: (err: Error) => notify(err.message || '初始化个人钉钉隔离目录失败', 'error'),
  });

  const startDwsLoginMut = useMutation({
    mutationFn: () => wakerApi.startDwsDeviceLogin(intlLogin),
    onSuccess: (snap) => {
      setDwsLoginSession(snap);
      notify('已生成钉钉设备授权链接，请前往浏览器或钉钉完成授权');
    },
    onError: (err: Error) => notify(err.message || '发起个人钉钉授权失败', 'error'),
  });

  const cancelDwsLoginMut = useMutation({
    mutationFn: (sessionId: string) => wakerApi.cancelDwsDeviceLogin(sessionId),
    onSuccess: () => {
      setDwsLoginSession(null);
      notify('已取消本次钉钉授权登录');
    },
  });

  const logoutDwsMut = useMutation({
    mutationFn: () => wakerApi.logoutDws(),
    onSuccess: () => {
      setDwsLoginSession(null);
      setConfirmLogoutDws(false);
      notify('已退出个人钉钉授权并停止消息接管');
      void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
      void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-settings'] });
    },
    onError: (err: Error) => notify(err.message || '退出个人钉钉授权失败', 'error'),
  });

  const saveDwsSettingsMut = useMutation({
    mutationFn: () =>
      wakerApi.updateDwsAutoReplySettings({
        enabled: dwsEnabled,
        mode: dwsMode,
        scope: dwsScope,
        employee_id: dwsEmployeeId || null,
        custom_instructions: dwsCustomInstructions,
        excluded_senders: parseCsvIdList(dwsExcludedText),
        max_replies_per_hour: dwsMaxPerHour,
        conversation_cooldown_seconds: dwsCooldownSec,
        watch_chat_ids: dwsWatchChatIds,
        forward_to_user: dwsForwardToUser,
      }),
    onSuccess: (saved) => {
      notify(saved.enabled ? '已保存并启动个人钉钉消息接管' : '已保存个人钉钉配置并停用接管');
      void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
      void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-settings'] });
    },
    onError: (err: Error) => notify(err.message || '保存个人钉钉策略失败', 'error'),
  });

  const quickToggleDwsMut = useMutation({
    mutationFn: (start: boolean) =>
      start ? wakerApi.startDwsAssistant() : wakerApi.stopDwsAssistant(),
    onSuccess: (rt) => {
      notify(rt.running ? '已启动个人钉钉消息接管' : '已停止个人钉钉消息接管');
      void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
      void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-settings'] });
    },
    onError: (err: Error) => notify(err.message || '切换个人钉钉接管状态失败', 'error'),
  });

  // ---------- 个人飞书 Mutations ----------
  const initLarkProfileMut = useMutation({
    mutationFn: () => wakerApi.initLarkProfile(),
    onSuccess: () => {
      notify('已初始化个人飞书隔离目录');
      void queryClient.invalidateQueries({ queryKey: ['lark-status'] });
    },
    onError: (err: Error) => notify(err.message || '初始化个人飞书隔离目录失败', 'error'),
  });

  const startLarkConfigInitNewMut = useMutation({
    mutationFn: () => wakerApi.startLarkConfigInitNew(),
    onSuccess: (snap) => {
      setLarkLoginSession(snap);
      notify('已发起飞书应用创建引导，请打开链接在浏览器中确认创建');
    },
    onError: (err: Error) => notify(err.message || '发起飞书应用创建失败', 'error'),
  });

  const startLarkAuthMut = useMutation({
    mutationFn: () => wakerApi.startLarkAuth(),
    onSuccess: (snap) => {
      setLarkLoginSession(snap);
      notify('已发起个人飞书 OAuth 授权，请前往浏览器完成登录');
    },
    onError: (err: Error) => notify(err.message || '发起个人飞书授权失败', 'error'),
  });

  const cancelLarkAuthMut = useMutation({
    mutationFn: (loginId: string) => wakerApi.cancelLarkAuthSession(loginId),
    onSuccess: () => {
      setLarkLoginSession(null);
      notify('已取消本次飞书授权登录');
    },
  });

  const clearLarkProfileMut = useMutation({
    mutationFn: () => wakerApi.clearLarkProfile(),
    onSuccess: () => {
      setLarkLoginSession(null);
      setConfirmClearLark(false);
      notify('已断开个人飞书授权并清理隔离凭据');
      void queryClient.invalidateQueries({ queryKey: ['lark-status'] });
      void queryClient.invalidateQueries({ queryKey: ['lark-assistant-settings'] });
    },
    onError: (err: Error) => notify(err.message || '断开个人飞书授权失败', 'error'),
  });

  const saveLarkSettingsMut = useMutation({
    mutationFn: () =>
      wakerApi.updateLarkAssistantSettings({
        enabled: larkEnabled,
        mode: larkMode,
        employee_id: larkEmployeeId || null,
        watch_chat_ids: larkWatchChatIds.trim(),
        poll_interval_seconds: larkPollInterval,
        allowed_chat_ids: larkAllowedChatIds.trim(),
        allowed_sender_ids: larkAllowedSenderIds.trim(),
        excluded_senders: parseCsvIdList(larkExcludedText),
        custom_prompt: larkCustomPrompt,
        reply_suffix: larkReplySuffix,
        max_daily_replies: larkMaxDailyReplies,
        conversation_cooldown_seconds: larkCooldownSec,
      }),
    onSuccess: (saved) => {
      notify(saved.enabled ? '已保存并启动个人飞书消息接管' : '已保存个人飞书配置并停用接管');
      void queryClient.invalidateQueries({ queryKey: ['lark-status'] });
      void queryClient.invalidateQueries({ queryKey: ['lark-assistant-settings'] });
    },
    onError: (err: Error) => notify(err.message || '保存个人飞书策略失败', 'error'),
  });

  const quickToggleLarkMut = useMutation({
    mutationFn: (start: boolean) =>
      start ? wakerApi.startLarkAssistant() : wakerApi.stopLarkAssistant(),
    onSuccess: (rt) => {
      notify(rt.running ? '已启动个人飞书轮询接管' : '已停止个人飞书轮询接管');
      void queryClient.invalidateQueries({ queryKey: ['lark-status'] });
      void queryClient.invalidateQueries({ queryKey: ['lark-assistant-settings'] });
    },
    onError: (err: Error) => notify(err.message || '切换个人飞书接管状态失败', 'error'),
  });

  // ---------- 统一草稿审批 Mutations ----------
  const sendDraftMut = useMutation({
    mutationFn: async ({
      item,
      text,
    }: {
      item: UnifiedPersonalImLogItem;
      text: string;
    }): Promise<{ status: string; detail?: string }> =>
      item.platform === 'feishu'
        ? wakerApi.sendLarkDraft(item.id, text)
        : wakerApi.sendDwsDraft(item.id, text),
    onSuccess: (updated, vars) => {
      const label = vars.item.platform === 'feishu' ? '个人飞书' : '个人钉钉';
      if (updated.status === 'sent') {
        notify(`已通过${label}发送回复`);
      } else {
        notify(updated.detail || `${label}发送失败`, 'error');
      }
      if (vars.item.platform === 'feishu') {
        void queryClient.invalidateQueries({ queryKey: ['lark-assistant-logs'] });
        void queryClient.invalidateQueries({ queryKey: ['lark-status'] });
      } else {
        void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-logs'] });
        void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
      }
    },
    onError: (err: Error) => notify(err.message || '发送草稿失败', 'error'),
  });

  const discardDraftMut = useMutation({
    mutationFn: async (
      item: UnifiedPersonalImLogItem,
    ): Promise<{ status: string; detail?: string }> =>
      item.platform === 'feishu'
        ? wakerApi.discardLarkDraft(item.id)
        : wakerApi.discardDwsDraft(item.id),
    onSuccess: (_res, item) => {
      notify('已丢弃回复草稿');
      if (item.platform === 'feishu') {
        void queryClient.invalidateQueries({ queryKey: ['lark-assistant-logs'] });
        void queryClient.invalidateQueries({ queryKey: ['lark-status'] });
      } else {
        void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-logs'] });
        void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
      }
    },
    onError: (err: Error) => notify(err.message || '丢弃草稿失败', 'error'),
  });

  // ---------- Derived Data ----------
  const dwsStatus = dwsStatusQuery.data;
  const larkStatus = larkStatusQuery.data;
  const larkAppReady = Boolean(
    larkStatus?.profile_app_configured || larkStatus?.feishu_app_configured,
  );
  const dwsLogs = dwsLogsQuery.data?.logs ?? [];
  const larkLogs = larkLogsQuery.data?.logs ?? [];

  const dwsPendingDrafts =
    dwsStatus?.pending_drafts ?? dwsLogsQuery.data?.pending_drafts ?? countPendingDrafts(dwsLogs);
  const larkPendingDrafts =
    larkStatus?.pending_drafts ?? larkLogsQuery.data?.pending_drafts ?? countPendingDrafts(larkLogs);
  const totalPendingDrafts = dwsPendingDrafts + larkPendingDrafts;

  const unifiedLogs = useMemo(
    () => mergeUnifiedPersonalImLogs(dwsLogs, larkLogs),
    [dwsLogs, larkLogs],
  );

  const filteredLogs = useMemo(
    () =>
      filterUnifiedPersonalImLogs(unifiedLogs, {
        platform: logPlatformFilter,
        status: logStatusFilter,
        query: logSearchQuery,
      }),
    [unifiedLogs, logPlatformFilter, logStatusFilter, logSearchQuery],
  );

  const isRefreshingAll =
    dwsStatusQuery.isFetching ||
    larkStatusQuery.isFetching ||
    dwsLogsQuery.isFetching ||
    larkLogsQuery.isFetching;

  const handleRefreshAll = () => {
    void dwsStatusQuery.refetch();
    void dwsSettingsQuery.refetch();
    void dwsLogsQuery.refetch();
    void larkStatusQuery.refetch();
    void larkSettingsQuery.refetch();
    void larkLogsQuery.refetch();
  };

  const dwsMeta = getPersonalImPlatformMeta('dingtalk');
  const feishuMeta = getPersonalImPlatformMeta('feishu');
  const dwsRunBadge = getListenerStatusBadge(dwsStatus?.listener_running, dwsStatus?.listener_state);
  const larkRunBadge = getListenerStatusBadge(
    larkStatus?.listener_running ?? larkStatus?.runtime?.running,
    larkStatus?.listener_state ?? larkStatus?.runtime?.state,
  );

  const enabledEmployees = useMemo(() => employees.filter((e) => e.enabled), [employees]);

  const larkWatchedList = useMemo(() => parseCsvIdList(larkWatchChatIds), [larkWatchChatIds]);

  return (
    <div className="space-y-5">
      {/* 区域 1：顶部多平台账号卡片网格（个人钉钉 DWS + 个人飞书 Lark） */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <div className="flex flex-wrap items-center gap-2">
              <ShieldCheck className="h-4 w-4 text-[var(--brand)]" />
              <h3 className="text-sm font-semibold">统一个人 IM 助手</h3>
              {totalPendingDrafts > 0 && (
                <button
                  type="button"
                  onClick={() => {
                    setLogPlatformFilter('all');
                    setLogStatusFilter('draft');
                  }}
                  className="inline-flex items-center gap-1 rounded-full bg-amber-500/15 px-2 py-0.5 text-[11px] font-semibold text-amber-700 hover:bg-amber-500/25 dark:text-amber-300"
                >
                  待审批草稿 {totalPendingDrafts}
                </button>
              )}
            </div>
            <p className="mt-1 text-xs text-[var(--text-muted)]">
              按员工独立隔离授权目录，统一管理个人钉钉（DWS）与个人飞书（Lark CLI）账号登录、消息接管策略与回复草稿审批。
            </p>
          </div>
          <button
            type="button"
            disabled={isRefreshingAll}
            onClick={handleRefreshAll}
            className="inline-flex items-center gap-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 text-xs font-medium text-[var(--text-secondary)] transition hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
          >
            <RefreshCw className={`h-3.5 w-3.5 ${isRefreshingAll ? 'animate-spin' : ''}`} />
            刷新状态
          </button>
        </div>

        <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
          {/* 卡片 1：个人钉钉 (DWS) */}
          <div
            role="button"
            tabIndex={0}
            onClick={() => setActivePlatform('dingtalk')}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                setActivePlatform('dingtalk');
              }
            }}
            className={`flex flex-col justify-between rounded-xl border p-4 text-left text-xs transition cursor-pointer ${
              activePlatform === 'dingtalk'
                ? 'border-[var(--brand)] bg-[var(--brand-soft)]/40 ring-1 ring-[var(--brand)]/25'
                : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] hover:border-[var(--brand)]/50'
            }`}
          >
            <div className="space-y-2.5">
              <div className="flex items-start justify-between gap-2">
                <div className="flex items-center gap-2 min-w-0">
                  <PlatformIcon platform="dingtalk" size={22} />
                  <span className="truncate font-semibold text-[var(--text-primary)]">
                    {dwsMeta.title}
                  </span>
                </div>
                {dwsPendingDrafts > 0 && (
                  <span className="shrink-0 rounded-full bg-amber-500/15 px-2 py-0.5 text-[10px] font-semibold text-amber-700 dark:text-amber-300">
                    {dwsPendingDrafts} 待审批
                  </span>
                )}
              </div>

              <div className="flex flex-wrap items-center gap-1.5">
                <StatusBadge
                  status={dwsStatus?.dws_installed ? 'active' : 'disabled'}
                  label={dwsStatus?.dws_installed ? 'CLI 已就绪' : '未安装 dws'}
                />
                <StatusBadge status={dwsRunBadge.status} label={dwsRunBadge.label} />
              </div>

              <div className="text-[11px] text-[var(--text-secondary)] flex items-center gap-1.5">
                {dwsStatus?.authenticated ? (
                  <>
                    <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-emerald-500" />
                    <span className="truncate">
                      {dwsStatus.account_name || '已授权登录'}
                      {dwsStatus.org_name ? ` · ${dwsStatus.org_name}` : ''}
                    </span>
                  </>
                ) : (
                  <span className="text-amber-600 dark:text-amber-400">
                    {dwsStatus?.auth_message || '尚未授权登录'}
                  </span>
                )}
              </div>

              {dwsStatus?.listener_error && (
                <div className="rounded-lg bg-rose-500/10 px-2.5 py-1 text-[11px] text-rose-600 dark:text-rose-400 line-clamp-2">
                  {dwsStatus.listener_error}
                </div>
              )}
            </div>

            <div
              className="mt-3.5 flex flex-wrap items-center justify-between gap-1.5 border-t border-[var(--border-subtle)] pt-3"
              onClick={(e) => e.stopPropagation()}
            >
              <button
                type="button"
                onClick={() => setActivePlatform('dingtalk')}
                className={`inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11px] font-medium transition ${
                  activePlatform === 'dingtalk'
                    ? 'bg-[var(--brand)] text-white'
                    : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]'
                }`}
              >
                <SlidersHorizontal className="h-3 w-3" />
                {activePlatform === 'dingtalk' ? '当前配置中' : '配置'}
              </button>

              <div className="flex items-center gap-1.5">
                <button
                  type="button"
                  disabled={!dwsStatus?.dws_installed || startDwsLoginMut.isPending}
                  onClick={() => {
                    setActivePlatform('dingtalk');
                    startDwsLoginMut.mutate();
                  }}
                  title={dwsStatus?.dws_installed ? '发起个人钉钉授权登录' : '未检测到 dws 二进制'}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
                >
                  <Sparkles className="h-3 w-3 text-[var(--brand)]" />
                  {dwsStatus?.authenticated ? '重授权' : '快捷登录'}
                </button>
                <button
                  type="button"
                  disabled={!dwsStatus?.authenticated || quickToggleDwsMut.isPending}
                  onClick={() => quickToggleDwsMut.mutate(!dwsStatus?.listener_running)}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
                >
                  {dwsStatus?.listener_running ? (
                    <>
                      <Square className="h-3 w-3 text-rose-500" />
                      停止接管
                    </>
                  ) : (
                    <>
                      <Play className="h-3 w-3 text-emerald-500" />
                      启动接管
                    </>
                  )}
                </button>
                <button
                  type="button"
                  onClick={() => {
                    void dwsStatusQuery.refetch();
                    void dwsLogsQuery.refetch();
                  }}
                  title="刷新个人钉钉状态"
                  className="inline-flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1 text-[var(--text-muted)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                >
                  <RefreshCw className={`h-3 w-3 ${dwsStatusQuery.isFetching ? 'animate-spin' : ''}`} />
                </button>
              </div>
            </div>
          </div>

          {/* 卡片 2：个人飞书 (Lark CLI) */}
          <div
            role="button"
            tabIndex={0}
            onClick={() => setActivePlatform('feishu')}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                setActivePlatform('feishu');
              }
            }}
            className={`flex flex-col justify-between rounded-xl border p-4 text-left text-xs transition cursor-pointer ${
              activePlatform === 'feishu'
                ? 'border-[var(--brand)] bg-[var(--brand-soft)]/40 ring-1 ring-[var(--brand)]/25'
                : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)] hover:border-[var(--brand)]/50'
            }`}
          >
            <div className="space-y-2.5">
              <div className="flex items-start justify-between gap-2">
                <div className="flex items-center gap-2 min-w-0">
                  <PlatformIcon platform="feishu" size={22} />
                  <span className="truncate font-semibold text-[var(--text-primary)]">
                    {feishuMeta.title}
                  </span>
                </div>
                {larkPendingDrafts > 0 && (
                  <span className="shrink-0 rounded-full bg-amber-500/15 px-2 py-0.5 text-[10px] font-semibold text-amber-700 dark:text-amber-300">
                    {larkPendingDrafts} 待审批
                  </span>
                )}
              </div>

              <div className="flex flex-wrap items-center gap-1.5">
                <StatusBadge
                  status={larkStatus?.lark_installed ? 'active' : 'disabled'}
                  label={larkStatus?.lark_installed ? 'CLI 已就绪' : '未安装 lark-cli'}
                />
                <StatusBadge status={larkRunBadge.status} label={larkRunBadge.label} />
                {larkStatus?.runtime?.watched_chats && larkStatus.runtime.watched_chats.length > 0 && (
                  <span className="rounded-md bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                    关注 {larkStatus.runtime.watched_chats.length} 个会话
                  </span>
                )}
              </div>

              <div className="text-[11px] text-[var(--text-secondary)] flex items-center gap-1.5">
                {larkStatus?.authenticated ? (
                  <>
                    <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-emerald-500" />
                    <span className="truncate">
                      {larkStatus.account_name || '已授权登录'}
                      {larkStatus.org_name ? ` · ${larkStatus.org_name}` : ''}
                    </span>
                  </>
                ) : (
                  <span className="text-amber-600 dark:text-amber-400">
                    {larkStatus?.auth_message || '尚未授权登录'}
                  </span>
                )}
              </div>

              {(larkStatus?.listener_error || larkStatus?.runtime?.last_error) && (
                <div className="rounded-lg bg-rose-500/10 px-2.5 py-1 text-[11px] text-rose-600 dark:text-rose-400 line-clamp-2">
                  {larkStatus?.listener_error || larkStatus?.runtime?.last_error}
                </div>
              )}
            </div>

            <div
              className="mt-3.5 flex flex-wrap items-center justify-between gap-1.5 border-t border-[var(--border-subtle)] pt-3"
              onClick={(e) => e.stopPropagation()}
            >
              <button
                type="button"
                onClick={() => setActivePlatform('feishu')}
                className={`inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11px] font-medium transition ${
                  activePlatform === 'feishu'
                    ? 'bg-[var(--brand)] text-white'
                    : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]'
                }`}
              >
                <SlidersHorizontal className="h-3 w-3" />
                {activePlatform === 'feishu' ? '当前配置中' : '配置'}
              </button>

              <div className="flex items-center gap-1.5">
                <button
                  type="button"
                  disabled={
                    !larkStatus?.lark_installed ||
                    startLarkAuthMut.isPending ||
                    startLarkConfigInitNewMut.isPending
                  }
                  onClick={() => {
                    setActivePlatform('feishu');
                    if (larkAppReady) {
                      startLarkAuthMut.mutate();
                    } else {
                      startLarkConfigInitNewMut.mutate();
                    }
                  }}
                  title={
                    !larkStatus?.lark_installed
                      ? '未检测到 lark-cli 二进制'
                      : larkAppReady
                        ? '发起个人飞书 OAuth 授权登录'
                        : '当前尚未配置飞书应用，点击通过浏览器一键新建个人飞书应用'
                  }
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
                >
                  <Sparkles className="h-3 w-3 text-[var(--brand)]" />
                  {larkStatus?.authenticated
                    ? '重授权'
                    : larkAppReady
                      ? '快捷登录'
                      : '一键建应用'}
                </button>
                <button
                  type="button"
                  disabled={!larkStatus?.authenticated || quickToggleLarkMut.isPending}
                  onClick={() =>
                    quickToggleLarkMut.mutate(!(larkStatus?.listener_running ?? larkStatus?.runtime?.running))
                  }
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
                >
                  {larkStatus?.listener_running || larkStatus?.runtime?.running ? (
                    <>
                      <Square className="h-3 w-3 text-rose-500" />
                      停止接管
                    </>
                  ) : (
                    <>
                      <Play className="h-3 w-3 text-emerald-500" />
                      启动接管
                    </>
                  )}
                </button>
                <button
                  type="button"
                  onClick={() => {
                    void larkStatusQuery.refetch();
                    void larkLogsQuery.refetch();
                  }}
                  title="刷新个人飞书状态"
                  className="inline-flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1 text-[var(--text-muted)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
                >
                  <RefreshCw className={`h-3 w-3 ${larkStatusQuery.isFetching ? 'animate-spin' : ''}`} />
                </button>
              </div>
            </div>
          </div>
        </div>
      </section>

      {/* 区域 2：选中平台的账号授权 + 接管规则配置 */}
      {activePlatform === 'dingtalk' ? (
        <div className="space-y-4">
          {/* 个人钉钉授权卡片 */}
          <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div>
                <div className="flex items-center gap-2">
                  <span
                    className={`inline-flex rounded-md border px-1.5 py-0.5 text-[10px] font-semibold ${dwsMeta.badgeClass}`}
                  >
                    {dwsMeta.shortLabel}
                  </span>
                  <h4 className="text-sm font-semibold">个人钉钉账号授权（DWS 独立隔离）</h4>
                </div>
                <p className="mt-1 text-[var(--text-muted)]">
                  {dwsStatus?.login_instruction ||
                    '每位员工拥有独立的隔离凭证目录（DWS_CONFIG_DIR），绝不跨账号串用。授权后可让数字员工代管个人钉钉消息。'}
                </p>
              </div>
              <StatusBadge
                status={dwsStatus?.profile_initialized ? 'active' : 'disabled'}
                label={dwsStatus?.profile_initialized ? '隔离目录已就绪' : '隔离目录未初始化'}
              />
            </div>

            <div className="flex flex-wrap items-center gap-2.5 pt-1">
              {!dwsStatus?.profile_initialized && (
                <button
                  type="button"
                  disabled={initDwsProfileMut.isPending}
                  onClick={() => initDwsProfileMut.mutate()}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 font-medium text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
                >
                  <FolderPlus className="h-3.5 w-3.5" />
                  {initDwsProfileMut.isPending ? '初始化中...' : '初始化隔离目录'}
                </button>
              )}

              <button
                type="button"
                disabled={!dwsStatus?.dws_installed || startDwsLoginMut.isPending}
                onClick={() => startDwsLoginMut.mutate()}
                className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-2 font-medium text-white hover:opacity-90 disabled:opacity-50"
              >
                <Sparkles className="h-3.5 w-3.5" />
                {startDwsLoginMut.isPending
                  ? '正在生成授权码...'
                  : dwsStatus?.authenticated
                    ? '重新授权登录'
                    : '扫码 / 设备码授权登录'}
              </button>

              <label className="inline-flex items-center gap-1.5 text-[var(--text-secondary)]">
                <input
                  type="checkbox"
                  checked={intlLogin}
                  onChange={(e) => setIntlLogin(e.target.checked)}
                  className="rounded border-[var(--border-subtle)]"
                />
                国际版 (.io)
              </label>

              {dwsStatus?.authenticated && (
                <div className="ml-auto flex items-center gap-1.5">
                  {confirmLogoutDws ? (
                    <>
                      <button
                        type="button"
                        disabled={logoutDwsMut.isPending}
                        onClick={() => logoutDwsMut.mutate()}
                        className="rounded-lg bg-rose-600 px-3 py-1.5 font-medium text-white hover:bg-rose-700 disabled:opacity-50"
                      >
                        {logoutDwsMut.isPending ? '退出中...' : '确认退出授权'}
                      </button>
                      <button
                        type="button"
                        onClick={() => setConfirmLogoutDws(false)}
                        className="rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                      >
                        取消
                      </button>
                    </>
                  ) : (
                    <button
                      type="button"
                      onClick={() => setConfirmLogoutDws(true)}
                      className="inline-flex items-center gap-1 rounded-lg border border-rose-500/30 px-3 py-1.5 text-rose-600 hover:bg-rose-500/10 dark:text-rose-400"
                    >
                      <LogOut className="h-3.5 w-3.5" />
                      断开授权
                    </button>
                  )}
                </div>
              )}
            </div>

            {dwsLoginSession && (
              <div className="rounded-xl border border-[var(--brand)]/40 bg-[var(--brand)]/5 p-3.5 space-y-2">
                <div className="flex items-center justify-between gap-2">
                  <span className="font-semibold">设备码授权进度：{dwsLoginSession.message}</span>
                  {!['completed', 'failed', 'cancelled', 'expired'].includes(
                    dwsLoginSession.status,
                  ) && (
                    <button
                      type="button"
                      onClick={() => cancelDwsLoginMut.mutate(dwsLoginSession.session_id)}
                      className="text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                    >
                      取消
                    </button>
                  )}
                </div>
                {dwsLoginSession.user_code && (() => {
                  const compactCode = dwsLoginSession.user_code.replace(/[\s-]+/g, '');
                  const canSplitHalf = compactCode.length === 8;
                  const firstHalf = canSplitHalf ? compactCode.slice(0, 4) : '';
                  const secondHalf = canSplitHalf ? compactCode.slice(4) : '';
                  return (
                    <div className="space-y-1.5">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="text-[var(--text-muted)]">授权码：</span>
                        <code className="rounded bg-[var(--bg-surface)] px-2 py-0.5 font-mono text-sm font-semibold tracking-wider select-all">
                          {canSplitHalf ? `${firstHalf} - ${secondHalf}` : dwsLoginSession.user_code}
                        </code>
                        <button
                          type="button"
                          onClick={async () => {
                            const ok = await copyTextWithFallback(compactCode);
                            notify(ok ? `已复制完整授权码（${compactCode}）` : '复制失败，请手动选中复制', ok ? 'info' : 'error');
                          }}
                          className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] font-medium text-[var(--brand)] hover:border-[var(--brand)]"
                        >
                          <Copy className="h-3 w-3" />
                          复制完整码
                        </button>
                        {canSplitHalf && (
                          <>
                            <button
                              type="button"
                              onClick={async () => {
                                const ok = await copyTextWithFallback(firstHalf);
                                notify(ok ? `已复制前4位（${firstHalf}）` : '复制失败，请手动选中复制', ok ? 'info' : 'error');
                              }}
                              className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] text-[var(--text-primary)] hover:border-[var(--brand)]"
                            >
                              前4位: {firstHalf}
                            </button>
                            <button
                              type="button"
                              onClick={async () => {
                                const ok = await copyTextWithFallback(secondHalf);
                                notify(ok ? `已复制后4位（${secondHalf}）` : '复制失败，请手动选中复制', ok ? 'info' : 'error');
                              }}
                              className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] text-[var(--text-primary)] hover:border-[var(--brand)]"
                            >
                              后4位: {secondHalf}
                            </button>
                          </>
                        )}
                      </div>
                      {canSplitHalf && (
                        <div className="text-[11px] text-[var(--text-muted)]">
                          若钉钉授权页分段限制每次只能粘贴 4 位，可分别点击「前4位」「后4位」粘贴。
                        </div>
                      )}
                    </div>
                  );
                })()}
                {dwsLoginSession.verification_url && (
                  <a
                    href={dwsLoginSession.verification_url}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="inline-flex items-center gap-1 text-[var(--brand)] underline break-all"
                  >
                    <ExternalLink className="h-3.5 w-3.5 shrink-0" />
                    打开钉钉授权页面
                  </a>
                )}
              </div>
            )}
          </section>

          {/* 个人钉钉接管规则表单 */}
          <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4 text-xs">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div>
                <h4 className="flex items-center gap-2 text-sm font-semibold">
                  <MessageSquareReply className="h-4 w-4 text-[var(--brand)]" />
                  个人钉钉消息接管与自动回复规则
                </h4>
                <p className="mt-1 text-[var(--text-muted)]">
                  建议先使用「草稿审核模式」试运行，确认回复风格满意后再切换为「全自动直接回复」。
                </p>
              </div>
              <label className="inline-flex items-center gap-2 font-medium cursor-pointer">
                <input
                  type="checkbox"
                  checked={dwsEnabled}
                  onChange={(e) => setDwsEnabled(e.target.checked)}
                  className="h-4 w-4 rounded accent-[var(--brand)]"
                />
                启用个人钉钉接管
              </label>
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">安全策略模式</label>
                <select
                  value={dwsMode}
                  onChange={(e) => setDwsMode(e.target.value as DwsAutoReplyMode)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                >
                  <option value="draft">草稿审核模式（推荐，人工点发）</option>
                  <option value="auto">全自动模式（以本人身份直接回复）</option>
                  <option value="forward">分析并私聊转发给我（不回原群）</option>
                  <option value="ok_forward">回复 OK 表情并私聊转发给我</option>
                </select>
              </div>

              <div>
                <label className="block mb-1 text-[var(--text-muted)]">监听范围</label>
                <select
                  value={dwsScope}
                  onChange={(e) => setDwsScope(e.target.value as DwsAutoReplyScope)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                >
                  <option value="direct">仅单聊私信</option>
                  <option value="at_me">仅群聊 @我</option>
                  <option value="both">单聊 + 群聊 @我</option>
                  <option value="group">指定钉钉群监控</option>
                </select>
              </div>

              <div>
                <label className="block mb-1 text-[var(--text-muted)]">绑定数字员工</label>
                <select
                  value={dwsEmployeeId}
                  onChange={(e) => setDwsEmployeeId(e.target.value)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                >
                  <option value="">默认通用助手</option>
                  {enabledEmployees.map((e) => (
                    <option key={e.employee_id} value={e.employee_id}>
                      {e.name} ({e.employee_id})
                    </option>
                  ))}
                </select>
              </div>
            </div>

            {dwsScope === 'group' && (
              <div className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)]/60 p-3 space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <label className="text-[var(--text-muted)]">
                    监控的钉钉群（仅监控以下群的消息）
                  </label>
                  <button
                    type="button"
                    onClick={() => setDwsChatPickerOpen((v) => !v)}
                    className="inline-flex items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] font-medium hover:border-[var(--brand)]"
                  >
                    <FolderPlus className="h-3.5 w-3.5" />
                    {dwsChatPickerOpen ? '收起钉钉群列表' : '从钉钉选群'}
                  </button>
                </div>

                {dwsWatchChatIdList.length > 0 ? (
                  <div className="flex flex-wrap gap-1.5">
                    {dwsWatchChatIdList.map((chatId) => {
                      const chatName = dwsChatNameMap[chatId];
                      return (
                        <span
                          key={chatId}
                          title={chatName ? `${chatName} (${chatId})` : chatId}
                          className="inline-flex items-center gap-1.5 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px]"
                        >
                          <span className="font-medium text-[var(--text-primary)]">
                            {chatName || chatId}
                          </span>
                          {chatName && (
                            <span className="font-mono text-[10px] text-[var(--text-muted)]">
                              ({chatId.length > 12 ? `${chatId.slice(0, 8)}…` : chatId})
                            </span>
                          )}
                          <button
                            type="button"
                            onClick={() =>
                              setDwsWatchChatIds((prev) => removeWatchChatId(prev, chatId))
                            }
                            aria-label={`移除 ${chatName || chatId}`}
                            className="rounded p-0.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-rose-500"
                          >
                            <X className="h-3 w-3" />
                          </button>
                        </span>
                      );
                    })}
                  </div>
                ) : (
                  <div className="text-[11px] text-[var(--text-muted)]">
                    尚未选择监控群，请点击右上角「从钉钉选群」或下方手动输入群会话 ID。
                  </div>
                )}

                <input
                  type="text"
                  value={dwsWatchChatIds}
                  onChange={(e) => setDwsWatchChatIds(e.target.value)}
                  placeholder="手动输入或粘贴群会话 ID（逗号分隔），例如：cidxxxx1, cidxxxx2"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 font-mono text-[11px] text-[var(--text-muted)] outline-none focus:border-[var(--brand)] focus:text-[var(--text-primary)]"
                />
                {dwsChatPickerOpen && (
                  <div className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 space-y-2">
                    <div className="flex items-center gap-2">
                      <input
                        type="text"
                        value={dwsChatSearchInput}
                        onChange={(e) => setDwsChatSearchInput(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === 'Enter') {
                            e.preventDefault();
                            setDwsChatSearchSubmitted(dwsChatSearchInput);
                          }
                        }}
                        placeholder="搜索群名称或会话 ID..."
                        className="flex-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-[11px] outline-none focus:border-[var(--brand)]"
                      />
                      <button
                        type="button"
                        onClick={() => setDwsChatSearchSubmitted(dwsChatSearchInput)}
                        className="inline-flex items-center gap-1 rounded-md bg-[var(--brand)] px-2.5 py-1.5 text-[11px] font-medium text-white"
                      >
                        <Search className="h-3 w-3" />
                        查询
                      </button>
                    </div>
                    {dwsChatsQuery.isFetching ? (
                      <div className="py-2 text-[11px] text-[var(--text-muted)]">正在加载钉钉群列表...</div>
                    ) : (dwsChatsQuery.data?.chats ?? []).length === 0 ? (
                      <div className="py-2 text-[11px] text-[var(--text-muted)]">
                        {dwsChatsQuery.data?.notice || '未查到可用钉钉群，请先完成个人钉钉授权登录'}
                      </div>
                    ) : (
                      <div className="max-h-44 overflow-y-auto divide-y divide-[var(--border-subtle)]">
                        {(dwsChatsQuery.data?.chats ?? []).map((chat) => {
                          const selected = hasWatchChatId(dwsWatchChatIds, chat.chat_id);
                          return (
                            <div
                              key={chat.chat_id}
                              className="flex items-center justify-between gap-2 py-1.5 text-[11px]"
                            >
                              <div className="min-w-0">
                                <div className="truncate font-medium text-[var(--text-primary)]">{chat.name}</div>
                                <div className="truncate font-mono text-[10px] text-[var(--text-muted)]">
                                  {chat.chat_id}
                                  {chat.description ? ` · ${chat.description}` : ''}
                                </div>
                              </div>
                              <button
                                type="button"
                                onClick={() => {
                                  if (!selected && chat.name) {
                                    setDwsChatNameMap((prev) => {
                                      const next = { ...prev, [chat.chat_id]: chat.name };
                                      try {
                                        localStorage.setItem('waker.dws.chatNames.v1', JSON.stringify(next));
                                      } catch {
                                        // ignore storage quota errors
                                      }
                                      return next;
                                    });
                                  }
                                  setDwsWatchChatIds((prev) =>
                                    selected
                                      ? removeWatchChatId(prev, chat.chat_id)
                                      : addWatchChatId(prev, chat.chat_id),
                                  );
                                }}
                                className={`shrink-0 rounded-md px-2 py-1 text-[10px] font-medium ${
                                  selected
                                    ? 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400'
                                    : 'border border-[var(--border-subtle)] hover:border-[var(--brand)]'
                                }`}
                              >
                                {selected ? '已加入' : '加入监控'}
                              </button>
                            </div>
                          );
                        })}
                      </div>
                    )}
                  </div>
                )}
              </div>
            )}

            {(dwsMode === 'forward' || dwsMode === 'ok_forward') && (
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">
                  私聊转发接收人（钉钉姓名，留空则自动发给当前授权登录的本人）
                </label>
                <input
                  type="text"
                  value={dwsForwardToUser}
                  onChange={(e) => setDwsForwardToUser(e.target.value)}
                  placeholder="留空默认发给自己；或填写指定接收人姓名（如：张三）"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
            )}

            <div>
              <label className="block mb-1 text-[var(--text-muted)]">
                {dwsMode === 'forward' || dwsMode === 'ok_forward'
                  ? '分析关注重点与过滤规则（AI 仅转发高价值信息）'
                  : '自定义回复提示词 / 口吻规则'}
              </label>
              <textarea
                rows={2}
                value={dwsCustomInstructions}
                onChange={(e) => setDwsCustomInstructions(e.target.value)}
                placeholder="例如：我现在在开会/休假，普通咨询简短回复；涉及报价、审批或线上故障请礼貌告知稍后由我亲自处理。"
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">每小时回复上限</label>
                <input
                  type="number"
                  min={1}
                  max={120}
                  value={dwsMaxPerHour}
                  onChange={(e) => setDwsMaxPerHour(Number(e.target.value) || 20)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">同会话冷却（秒）</label>
                <input
                  type="number"
                  min={0}
                  max={3600}
                  value={dwsCooldownSec}
                  onChange={(e) => setDwsCooldownSec(Number(e.target.value) || 0)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">排除发送人（逗号分隔）</label>
                <input
                  type="text"
                  value={dwsExcludedText}
                  onChange={(e) => setDwsExcludedText(e.target.value)}
                  placeholder="如：老板姓名, HR通知"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
            </div>

            <div className="flex justify-end">
              <button
                type="button"
                disabled={saveDwsSettingsMut.isPending}
                onClick={() => saveDwsSettingsMut.mutate()}
                className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:opacity-90 disabled:opacity-50"
              >
                {saveDwsSettingsMut.isPending ? '保存中...' : '保存并应用钉钉策略'}
              </button>
            </div>
          </section>
        </div>
      ) : (
        <div className="space-y-4">
          {/* 个人飞书授权卡片 */}
          <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div>
                <div className="flex items-center gap-2">
                  <span
                    className={`inline-flex rounded-md border px-1.5 py-0.5 text-[10px] font-semibold ${feishuMeta.badgeClass}`}
                  >
                    {feishuMeta.shortLabel}
                  </span>
                  <h4 className="text-sm font-semibold">个人飞书账号授权（Lark CLI 独立隔离）</h4>
                </div>
                <p className="mt-1 text-[var(--text-muted)]">
                  {larkStatus?.login_instruction ||
                    '点击「发起飞书授权登录」即可在独立隔离目录完成个人飞书 OAuth 授权，支持草稿审批、白名单自动回复与全自动回复三档策略。'}
                </p>
              </div>
              <StatusBadge
                status={larkStatus?.profile_initialized ? 'active' : 'disabled'}
                label={larkStatus?.profile_initialized ? '隔离目录已就绪' : '隔离目录未初始化'}
              />
            </div>

            {/* 飞书应用凭据复用 / 自助初始化双轨引导 */}
            <div
              className={`rounded-xl border px-3.5 py-2.5 text-[11px] space-y-2 ${
                larkAppReady
                  ? 'border-emerald-500/30 bg-emerald-500/8 text-emerald-700 dark:text-emerald-300'
                  : 'border-amber-500/30 bg-amber-500/8 text-amber-700 dark:text-amber-300'
              }`}
            >
              <div className="flex items-start gap-2">
                {larkAppReady ? (
                  <CheckCircle2 className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                ) : (
                  <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                )}
                <span>
                  {larkStatus?.feishu_app_configured
                    ? `飞书应用凭据已就绪：已复用「IM 渠道 → 飞书」的企业 App 凭据${larkStatus.profile_app_id ? `（${larkStatus.profile_app_id}）` : ''}，直接点击下方按钮即可发起个人 OAuth 授权。`
                    : larkStatus?.profile_app_configured
                      ? `个人飞书应用已就绪${larkStatus.profile_app_id ? `（${larkStatus.profile_app_id}）` : ''}：已完成独立应用初始化，直接点击下方按钮即可发起个人 OAuth 授权。`
                      : '尚未配置飞书应用凭据，请选择以下任一方式完成初始化（无需修改 .env 或重启服务）：'}
                </span>
              </div>

              {!larkAppReady && (
                <div className="flex flex-wrap items-center gap-2 pl-5">
                  {onOpenChannels && (
                    <button
                      type="button"
                      onClick={onOpenChannels}
                      className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 text-[11px] font-medium text-white hover:opacity-90"
                    >
                      <ExternalLink className="h-3 w-3" />
                      前往「IM 渠道」配置企业飞书应用（推荐）
                    </button>
                  )}
                  <button
                    type="button"
                    disabled={!larkStatus?.lark_installed || startLarkConfigInitNewMut.isPending}
                    onClick={() => startLarkConfigInitNewMut.mutate()}
                    className="inline-flex items-center gap-1 rounded-lg border border-amber-600/35 bg-[var(--bg-surface)] px-3 py-1.5 text-[11px] font-medium text-amber-800 hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50 dark:text-amber-200"
                  >
                    <Sparkles className="h-3 w-3" />
                    {startLarkConfigInitNewMut.isPending
                      ? '正在生成建应用链接...'
                      : '浏览器一键新建个人飞书应用'}
                  </button>
                </div>
              )}
            </div>

            <div className="flex flex-wrap items-center gap-2.5 pt-1">
              {!larkStatus?.profile_initialized && (
                <button
                  type="button"
                  disabled={initLarkProfileMut.isPending}
                  onClick={() => initLarkProfileMut.mutate()}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 font-medium text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-50"
                >
                  <FolderPlus className="h-3.5 w-3.5" />
                  {initLarkProfileMut.isPending ? '初始化中...' : '初始化隔离目录'}
                </button>
              )}

              <button
                type="button"
                disabled={
                  !larkStatus?.lark_installed || !larkAppReady || startLarkAuthMut.isPending
                }
                title={
                  !larkStatus?.lark_installed
                    ? '未检测到 lark-cli 二进制'
                    : !larkAppReady
                      ? '请先在「IM 渠道」配置飞书应用或点击上方「浏览器一键新建个人飞书应用」'
                      : '发起个人飞书 OAuth 授权登录'
                }
                onClick={() => startLarkAuthMut.mutate()}
                className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-2 font-medium text-white hover:opacity-90 disabled:opacity-50"
              >
                <Sparkles className="h-3.5 w-3.5" />
                {startLarkAuthMut.isPending
                  ? '正在生成授权链接...'
                  : larkStatus?.authenticated
                    ? '重新授权登录'
                    : '发起飞书 OAuth 授权登录'}
              </button>

              {(larkStatus?.authenticated || larkStatus?.profile_initialized) && (
                <div className="ml-auto flex items-center gap-1.5">
                  {confirmClearLark ? (
                    <>
                      <button
                        type="button"
                        disabled={clearLarkProfileMut.isPending}
                        onClick={() => clearLarkProfileMut.mutate()}
                        className="rounded-lg bg-rose-600 px-3 py-1.5 font-medium text-white hover:bg-rose-700 disabled:opacity-50"
                      >
                        {clearLarkProfileMut.isPending ? '清理中...' : '确认断开并清理'}
                      </button>
                      <button
                        type="button"
                        onClick={() => setConfirmClearLark(false)}
                        className="rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                      >
                        取消
                      </button>
                    </>
                  ) : (
                    <button
                      type="button"
                      onClick={() => setConfirmClearLark(true)}
                      className="inline-flex items-center gap-1 rounded-lg border border-rose-500/30 px-3 py-1.5 text-rose-600 hover:bg-rose-500/10 dark:text-rose-400"
                    >
                      <LogOut className="h-3.5 w-3.5" />
                      断开清理
                    </button>
                  )}
                </div>
              )}
            </div>

            {larkLoginSession && (
              <div className="rounded-xl border border-[var(--brand)]/40 bg-[var(--brand)]/5 p-3.5 space-y-2">
                <div className="flex items-center justify-between gap-2">
                  <span className="font-semibold">
                    {larkLoginSession.kind === 'config_init_new'
                      ? '飞书应用创建进度：'
                      : '飞书 OAuth 授权进度：'}
                    {larkLoginSession.message}
                  </span>
                  {!['completed', 'failed', 'cancelled', 'expired'].includes(
                    larkLoginSession.status,
                  ) && (
                    <button
                      type="button"
                      onClick={() =>
                        cancelLarkAuthMut.mutate(
                          larkLoginSession.login_id || larkLoginSession.session_id,
                        )
                      }
                      className="text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                    >
                      取消
                    </button>
                  )}
                </div>
                {larkLoginSession.user_code && (
                  <div className="flex items-center gap-2">
                    <span className="text-[var(--text-muted)]">授权码：</span>
                    <code className="rounded bg-[var(--bg-surface)] px-2 py-0.5 font-mono text-sm font-semibold tracking-wider">
                      {larkLoginSession.user_code}
                    </code>
                    <button
                      type="button"
                      onClick={() => {
                        void navigator.clipboard.writeText(larkLoginSession.user_code);
                        notify('已复制飞书授权码');
                      }}
                      className="inline-flex items-center gap-1 text-[var(--brand)]"
                    >
                      <Copy className="h-3.5 w-3.5" />
                      复制
                    </button>
                  </div>
                )}
                {larkLoginSession.verification_url && (
                  <a
                    href={larkLoginSession.verification_url}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="inline-flex items-center gap-1 text-[var(--brand)] underline break-all"
                  >
                    <ExternalLink className="h-3.5 w-3.5 shrink-0" />
                    {larkLoginSession.kind === 'config_init_new'
                      ? '打开飞书创建应用页面'
                      : '打开飞书授权页面'}
                  </a>
                )}
              </div>
            )}
          </section>

          {/* 个人飞书接管规则表单 */}
          <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4 text-xs">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div>
                <h4 className="flex items-center gap-2 text-sm font-semibold">
                  <MessageSquareReply className="h-4 w-4 text-[var(--brand)]" />
                  个人飞书消息接管与三档安全策略
                </h4>
                <p className="mt-1 text-[var(--text-muted)]">
                  按指定关注会话轮询拉取新消息，支持「草稿审批」「白名单自动回复」「全自动回复」三档安全策略。
                </p>
              </div>
              <label className="inline-flex items-center gap-2 font-medium cursor-pointer">
                <input
                  type="checkbox"
                  checked={larkEnabled}
                  onChange={(e) => setLarkEnabled(e.target.checked)}
                  className="h-4 w-4 rounded accent-[var(--brand)]"
                />
                启用个人飞书接管
              </label>
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">安全策略模式</label>
                <select
                  value={larkMode}
                  onChange={(e) => setLarkMode(e.target.value as LarkAutoReplyMode)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                >
                  <option value="draft_approval">草稿审批模式（推荐，人工点发）</option>
                  <option value="whitelist_auto">白名单自动回复（仅命中白名单直发）</option>
                  <option value="full_auto">全自动模式（以本人身份直接回复）</option>
                </select>
              </div>

              <div>
                <label className="block mb-1 text-[var(--text-muted)]">绑定数字员工</label>
                <select
                  value={larkEmployeeId}
                  onChange={(e) => setLarkEmployeeId(e.target.value)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                >
                  <option value="">默认通用助手</option>
                  {enabledEmployees.map((e) => (
                    <option key={e.employee_id} value={e.employee_id}>
                      {e.name} ({e.employee_id})
                    </option>
                  ))}
                </select>
              </div>

              <div>
                <label className="block mb-1 text-[var(--text-muted)]">轮询间隔（秒）</label>
                <input
                  type="number"
                  min={5}
                  max={3600}
                  value={larkPollInterval}
                  onChange={(e) => setLarkPollInterval(Number(e.target.value) || 20)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
            </div>

            {/* 关注会话 ID 列表 + 查询我的飞书会话折叠选择器 */}
            <div className="space-y-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <label className="text-[var(--text-muted)]">
                  关注会话 ID 列表（watch_chat_ids，逗号分隔，当前 {larkWatchedList.length} 个）
                </label>
                <button
                  type="button"
                  onClick={() => setChatPickerOpen((prev) => !prev)}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-[11px] font-medium text-[var(--brand)] hover:border-[var(--brand)]"
                >
                  <Search className="h-3 w-3" />
                  查询我的飞书会话
                  {chatPickerOpen ? (
                    <ChevronUp className="h-3 w-3" />
                  ) : (
                    <ChevronDown className="h-3 w-3" />
                  )}
                </button>
              </div>

              <input
                type="text"
                value={larkWatchChatIds}
                onChange={(e) => setLarkWatchChatIds(e.target.value)}
                placeholder="例如：oc_xxxxxxxxxxxx, oc_yyyyyyyyyyyy"
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 font-mono text-[11px] outline-none focus:border-[var(--brand)]"
              />

              {chatPickerOpen && (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2.5">
                  <div className="flex flex-wrap items-center gap-2">
                    <div className="relative flex-1 min-w-[180px]">
                      <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--text-muted)]" />
                      <input
                        type="text"
                        value={chatSearchInput}
                        onChange={(e) => setChatSearchInput(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === 'Enter') {
                            e.preventDefault();
                            setChatSearchSubmitted(chatSearchInput.trim());
                          }
                        }}
                        placeholder="按会话名称或 chat_id 搜索..."
                        className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] py-1.5 pl-8 pr-2.5 text-xs outline-none focus:border-[var(--brand)]"
                      />
                    </div>
                    <button
                      type="button"
                      disabled={larkChatsQuery.isFetching}
                      onClick={() => {
                        setChatSearchSubmitted(chatSearchInput.trim());
                        void larkChatsQuery.refetch();
                      }}
                      className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:opacity-90 disabled:opacity-50"
                    >
                      <RefreshCw
                        className={`h-3 w-3 ${larkChatsQuery.isFetching ? 'animate-spin' : ''}`}
                      />
                      查询会话
                    </button>
                  </div>

                  {larkChatsQuery.data?.notice && (
                    <div className="rounded-lg bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-700 dark:text-amber-300">
                      {larkChatsQuery.data.notice}
                    </div>
                  )}

                  {larkChatsQuery.isError && (
                    <div className="rounded-lg bg-rose-500/10 px-2.5 py-1.5 text-[11px] text-rose-600 dark:text-rose-400">
                      查询会话失败：
                      {larkChatsQuery.error instanceof Error
                        ? larkChatsQuery.error.message
                        : '请确认已完成个人飞书授权'}
                    </div>
                  )}

                  {larkChatsQuery.isFetching && !larkChatsQuery.data ? (
                    <div className="py-4 text-center text-[11px] text-[var(--text-muted)]">
                      正在查询飞书会话列表...
                    </div>
                  ) : (larkChatsQuery.data?.chats ?? []).length === 0 ? (
                    <div className="py-4 text-center text-[11px] text-[var(--text-muted)]">
                      未找到匹配的飞书会话。您也可以直接在上方输入框手动粘贴 chat_id。
                    </div>
                  ) : (
                    <div className="max-h-52 space-y-1.5 overflow-y-auto pr-1">
                      {(larkChatsQuery.data?.chats ?? []).map((chat) => {
                        const added = hasWatchChatId(larkWatchChatIds, chat.chat_id);
                        return (
                          <div
                            key={chat.chat_id}
                            className="flex items-center justify-between gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-2"
                          >
                            <div className="min-w-0 flex-1">
                              <div className="flex items-center gap-1.5">
                                <span className="truncate font-medium text-[var(--text-primary)]">
                                  {chat.name || chat.chat_id}
                                </span>
                                {chat.chat_mode && (
                                  <span className="shrink-0 rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                                    {chat.chat_mode}
                                  </span>
                                )}
                              </div>
                              <div className="mt-0.5 truncate font-mono text-[10px] text-[var(--text-muted)]">
                                {chat.chat_id}
                                {chat.description ? ` · ${chat.description}` : ''}
                              </div>
                            </div>
                            <button
                              type="button"
                              onClick={() => {
                                if (added) {
                                  setLarkWatchChatIds((prev) => removeWatchChatId(prev, chat.chat_id));
                                } else {
                                  setLarkWatchChatIds((prev) => addWatchChatId(prev, chat.chat_id));
                                }
                              }}
                              className={`inline-flex shrink-0 items-center gap-1 rounded-lg px-2.5 py-1 text-[11px] font-medium transition ${
                                added
                                  ? 'border border-emerald-500/35 bg-emerald-500/10 text-emerald-700 hover:bg-rose-500/10 hover:text-rose-600 dark:text-emerald-300'
                                  : 'border border-[var(--border-subtle)] bg-[var(--bg-canvas)] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]'
                              }`}
                            >
                              {added ? (
                                <>
                                  <Check className="h-3 w-3" />
                                  已关注（移除）
                                </>
                              ) : (
                                <>
                                  <Plus className="h-3 w-3" />
                                  加入关注
                                </>
                              )}
                            </button>
                          </div>
                        );
                      })}
                    </div>
                  )}
                </div>
              )}
            </div>

            {/* 白名单与排除规则 */}
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">白名单会话 ID（逗号分隔）</label>
                <input
                  type="text"
                  value={larkAllowedChatIds}
                  onChange={(e) => setLarkAllowedChatIds(e.target.value)}
                  placeholder="白名单自动回复时生效"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">白名单发送人 ID（逗号分隔）</label>
                <input
                  type="text"
                  value={larkAllowedSenderIds}
                  onChange={(e) => setLarkAllowedSenderIds(e.target.value)}
                  placeholder="如：ou_xxx, ou_yyy"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">排除发送人（逗号分隔）</label>
                <input
                  type="text"
                  value={larkExcludedText}
                  onChange={(e) => setLarkExcludedText(e.target.value)}
                  placeholder="如：老板姓名, HR通知"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
            </div>

            {dwsScope === 'group' && (
              <div className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)]/60 p-3 space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <label className="text-[var(--text-muted)]">
                    监控的钉钉群（仅监控以下群的消息）
                  </label>
                  <button
                    type="button"
                    onClick={() => setDwsChatPickerOpen((v) => !v)}
                    className="inline-flex items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] font-medium hover:border-[var(--brand)]"
                  >
                    <FolderPlus className="h-3.5 w-3.5" />
                    {dwsChatPickerOpen ? '收起钉钉群列表' : '从钉钉选群'}
                  </button>
                </div>

                {dwsWatchChatIdList.length > 0 ? (
                  <div className="flex flex-wrap gap-1.5">
                    {dwsWatchChatIdList.map((chatId) => {
                      const chatName = dwsChatNameMap[chatId];
                      return (
                        <span
                          key={chatId}
                          title={chatName ? `${chatName} (${chatId})` : chatId}
                          className="inline-flex items-center gap-1.5 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px]"
                        >
                          <span className="font-medium text-[var(--text-primary)]">
                            {chatName || chatId}
                          </span>
                          {chatName && (
                            <span className="font-mono text-[10px] text-[var(--text-muted)]">
                              ({chatId.length > 12 ? `${chatId.slice(0, 8)}…` : chatId})
                            </span>
                          )}
                          <button
                            type="button"
                            onClick={() =>
                              setDwsWatchChatIds((prev) => removeWatchChatId(prev, chatId))
                            }
                            aria-label={`移除 ${chatName || chatId}`}
                            className="rounded p-0.5 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)] hover:text-rose-500"
                          >
                            <X className="h-3 w-3" />
                          </button>
                        </span>
                      );
                    })}
                  </div>
                ) : (
                  <div className="text-[11px] text-[var(--text-muted)]">
                    尚未选择监控群，请点击右上角「从钉钉选群」或下方手动输入群会话 ID。
                  </div>
                )}

                <input
                  type="text"
                  value={dwsWatchChatIds}
                  onChange={(e) => setDwsWatchChatIds(e.target.value)}
                  placeholder="手动输入或粘贴群会话 ID（逗号分隔），例如：cidxxxx1, cidxxxx2"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 font-mono text-[11px] text-[var(--text-muted)] outline-none focus:border-[var(--brand)] focus:text-[var(--text-primary)]"
                />
                {dwsChatPickerOpen && (
                  <div className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 space-y-2">
                    <div className="flex items-center gap-2">
                      <input
                        type="text"
                        value={dwsChatSearchInput}
                        onChange={(e) => setDwsChatSearchInput(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === 'Enter') {
                            e.preventDefault();
                            setDwsChatSearchSubmitted(dwsChatSearchInput);
                          }
                        }}
                        placeholder="搜索群名称或会话 ID..."
                        className="flex-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-[11px] outline-none focus:border-[var(--brand)]"
                      />
                      <button
                        type="button"
                        onClick={() => setDwsChatSearchSubmitted(dwsChatSearchInput)}
                        className="inline-flex items-center gap-1 rounded-md bg-[var(--brand)] px-2.5 py-1.5 text-[11px] font-medium text-white"
                      >
                        <Search className="h-3 w-3" />
                        查询
                      </button>
                    </div>
                    {dwsChatsQuery.isFetching ? (
                      <div className="py-2 text-[11px] text-[var(--text-muted)]">正在加载钉钉群列表...</div>
                    ) : (dwsChatsQuery.data?.chats ?? []).length === 0 ? (
                      <div className="py-2 text-[11px] text-[var(--text-muted)]">
                        {dwsChatsQuery.data?.notice || '未查到可用钉钉群，请先完成个人钉钉授权登录'}
                      </div>
                    ) : (
                      <div className="max-h-44 overflow-y-auto divide-y divide-[var(--border-subtle)]">
                        {(dwsChatsQuery.data?.chats ?? []).map((chat) => {
                          const selected = hasWatchChatId(dwsWatchChatIds, chat.chat_id);
                          return (
                            <div
                              key={chat.chat_id}
                              className="flex items-center justify-between gap-2 py-1.5 text-[11px]"
                            >
                              <div className="min-w-0">
                                <div className="truncate font-medium text-[var(--text-primary)]">{chat.name}</div>
                                <div className="truncate font-mono text-[10px] text-[var(--text-muted)]">
                                  {chat.chat_id}
                                  {chat.description ? ` · ${chat.description}` : ''}
                                </div>
                              </div>
                              <button
                                type="button"
                                onClick={() => {
                                  if (!selected && chat.name) {
                                    setDwsChatNameMap((prev) => {
                                      const next = { ...prev, [chat.chat_id]: chat.name };
                                      try {
                                        localStorage.setItem('waker.dws.chatNames.v1', JSON.stringify(next));
                                      } catch {
                                        // ignore storage quota errors
                                      }
                                      return next;
                                    });
                                  }
                                  setDwsWatchChatIds((prev) =>
                                    selected
                                      ? removeWatchChatId(prev, chat.chat_id)
                                      : addWatchChatId(prev, chat.chat_id),
                                  );
                                }}
                                className={`shrink-0 rounded-md px-2 py-1 text-[10px] font-medium ${
                                  selected
                                    ? 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400'
                                    : 'border border-[var(--border-subtle)] hover:border-[var(--brand)]'
                                }`}
                              >
                                {selected ? '已加入' : '加入监控'}
                              </button>
                            </div>
                          );
                        })}
                      </div>
                    )}
                  </div>
                )}
              </div>
            )}

            {(dwsMode === 'forward' || dwsMode === 'ok_forward') && (
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">
                  私聊转发接收人（钉钉姓名，留空则自动发给当前授权登录的本人）
                </label>
                <input
                  type="text"
                  value={dwsForwardToUser}
                  onChange={(e) => setDwsForwardToUser(e.target.value)}
                  placeholder="留空默认发给自己；或填写指定接收人姓名（如：张三）"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
            )}

            <div>
              <label className="block mb-1 text-[var(--text-muted)]">
                {dwsMode === 'forward' || dwsMode === 'ok_forward'
                  ? '分析关注重点与过滤规则（AI 仅转发高价值信息）'
                  : '自定义回复提示词 / 口吻规则'}
              </label>
              <textarea
                rows={2}
                value={larkCustomPrompt}
                onChange={(e) => setLarkCustomPrompt(e.target.value)}
                placeholder="例如：我现在外出开会，常规问答简洁回复；涉及审批或紧急生产故障请提示稍后由本人确认。"
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">回复署名后缀</label>
                <input
                  type="text"
                  value={larkReplySuffix}
                  onChange={(e) => setLarkReplySuffix(e.target.value)}
                  placeholder="如：—— 由我的 AI 助手代复"
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">每日回复上限</label>
                <input
                  type="number"
                  min={1}
                  max={1000}
                  value={larkMaxDailyReplies}
                  onChange={(e) => setLarkMaxDailyReplies(Number(e.target.value) || 50)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
              <div>
                <label className="block mb-1 text-[var(--text-muted)]">同会话冷却（秒）</label>
                <input
                  type="number"
                  min={0}
                  max={3600}
                  value={larkCooldownSec}
                  onChange={(e) => setLarkCooldownSec(Number(e.target.value) || 0)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
                />
              </div>
            </div>

            <div className="flex justify-end">
              <button
                type="button"
                disabled={saveLarkSettingsMut.isPending}
                onClick={() => saveLarkSettingsMut.mutate()}
                className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:opacity-90 disabled:opacity-50"
              >
                {saveLarkSettingsMut.isPending ? '保存中...' : '保存并应用飞书策略'}
              </button>
            </div>
          </section>
        </div>
      )}

      {/* 区域 3：跨平台统一草稿审批与消息日志列表 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3.5 text-xs">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <h4 className="text-sm font-semibold">
              跨平台草稿审批与接管日志（{filteredLogs.length}/{unifiedLogs.length}）
            </h4>
            {totalPendingDrafts > 0 && (
              <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-[10px] font-semibold text-amber-700 dark:text-amber-300">
                {totalPendingDrafts} 条待审批
              </span>
            )}
          </div>
          <button
            type="button"
            onClick={() => {
              void dwsLogsQuery.refetch();
              void larkLogsQuery.refetch();
            }}
            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1 text-[11px] text-[var(--text-secondary)] hover:border-[var(--brand)] hover:text-[var(--brand)]"
          >
            <RefreshCw
              className={`h-3 w-3 ${dwsLogsQuery.isFetching || larkLogsQuery.isFetching ? 'animate-spin' : ''}`}
            />
            刷新日志
          </button>
        </div>

        {/* 筛选条：平台切换 + 状态筛选 + 关键词搜索 */}
        <div className="flex flex-wrap items-center gap-2">
          <div className="inline-flex rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-0.5">
            {(
              [
                { key: 'all', label: '全部平台' },
                { key: 'dingtalk', label: '个人钉钉' },
                { key: 'feishu', label: '个人飞书' },
              ] as const
            ).map((opt) => (
              <button
                key={opt.key}
                type="button"
                onClick={() => setLogPlatformFilter(opt.key)}
                className={`inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11px] font-medium transition ${
                  logPlatformFilter === opt.key
                    ? 'bg-[var(--brand)] text-white'
                    : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'
                }`}
              >
                {opt.key !== 'all' && <PlatformIcon platform={opt.key} size={13} />}
                {opt.label}
              </button>
            ))}
          </div>

          <select
            value={logStatusFilter}
            onChange={(e) => setLogStatusFilter(e.target.value as PersonalImLogStatusFilter)}
            aria-label="日志状态筛选"
            className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-1.5 text-[11px] outline-none focus:border-[var(--brand)]"
          >
            <option value="all">全部状态</option>
            <option value="draft">待审批草稿</option>
            <option value="sent">已发送</option>
            <option value="discarded">已丢弃</option>
            <option value="skipped">已跳过</option>
            <option value="failed">发送失败</option>
          </select>

          <div className="relative flex-1 min-w-[180px]">
            <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--text-muted)]" />
            <input
              type="text"
              value={logSearchQuery}
              onChange={(e) => setLogSearchQuery(e.target.value)}
              placeholder="搜索发件人、会话 ID、来信或回复内容..."
              className="w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] py-1.5 pl-8 pr-2.5 text-[11px] outline-none focus:border-[var(--brand)]"
            />
          </div>
        </div>

        {filteredLogs.length === 0 ? (
          <div className="rounded-xl border border-dashed border-[var(--border-subtle)] py-6 text-center text-[var(--text-muted)]">
            {unifiedLogs.length === 0
              ? '暂无个人助手接管记录（DWS / Lark CLI）。授权个人钉钉或个人飞书并启用接管后，代答消息与草稿会汇总在此；企业机器人渠道（如钉钉机器人）的对话记录请前往左侧「对话」列表查看。'
              : '没有符合当前筛选条件的日志记录。'}
          </div>
        ) : (
          <div className="space-y-2.5 max-h-96 overflow-y-auto pr-1">
            {filteredLogs.map((item) => {
              const platformMeta = getPersonalImPlatformMeta(item.platform);
              const badge = LOG_STATUS_LABELS[item.status] ?? {
                label: item.status || '未知',
                cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]',
              };
              const isDraft = item.status === 'draft';
              const editedValue = draftEdits[item.key] ?? item.replyText;

              return (
                <div
                  key={item.key}
                  className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-1.5">
                      <PlatformIcon platform={item.platform} size={16} />
                      <span
                        className={`inline-flex rounded-md border px-1.5 py-0.5 text-[10px] font-semibold ${platformMeta.badgeClass}`}
                      >
                        {platformMeta.shortLabel}
                      </span>
                      <span className="font-semibold text-[var(--text-primary)]">
                        {item.senderName || item.senderOpenId || '未知发件人'}
                      </span>
                      {item.platform === 'dingtalk' && item.listenKind && (
                        <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                          {item.listenKind === 'at_me' ? '群聊 @我' : '单聊'}
                        </span>
                      )}
                      {item.conversationId && (
                        <span
                          className="max-w-[180px] truncate rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 font-mono text-[10px] text-[var(--text-muted)]"
                          title={item.conversationId}
                        >
                          {item.conversationId}
                        </span>
                      )}
                      <span className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${badge.cls}`}>
                        {badge.label}
                      </span>
                    </div>
                    <span className="text-[11px] text-[var(--text-muted)]">
                      {formatTime(item.createdAt)}
                    </span>
                  </div>

                  <div className="rounded-lg bg-[var(--bg-subtle)] px-2.5 py-1.5 text-[var(--text-secondary)]">
                    来信：{item.incomingText}
                  </div>

                  {isDraft ? (
                    <div className="space-y-2">
                      <textarea
                        rows={2}
                        value={editedValue}
                        onChange={(e) =>
                          setDraftEdits((prev) => ({ ...prev, [item.key]: e.target.value }))
                        }
                        className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none focus:border-[var(--brand)]"
                      />
                      <div className="flex items-center justify-end gap-2">
                        <button
                          type="button"
                          disabled={discardDraftMut.isPending}
                          onClick={() => discardDraftMut.mutate(item)}
                          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                        >
                          <Trash2 className="h-3 w-3" />
                          丢弃
                        </button>
                        <button
                          type="button"
                          disabled={sendDraftMut.isPending || !editedValue.trim()}
                          onClick={() => sendDraftMut.mutate({ item, text: editedValue })}
                          className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 font-medium text-white hover:opacity-90 disabled:opacity-50"
                        >
                          <Send className="h-3 w-3" />
                          确认发送
                        </button>
                      </div>
                    </div>
                  ) : (
                    <>
                      {item.replyText && (
                        <div className="rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5">
                          回复：{item.replyText}
                        </div>
                      )}
                      {item.detail && (
                        <div className="text-[11px] text-[var(--text-muted)]">{item.detail}</div>
                      )}
                    </>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </section>
    </div>
  );
}
