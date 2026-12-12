import { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  CheckCircle2,
  Copy,
  ExternalLink,
  LogOut,
  MessageSquareReply,
  RefreshCw,
  Send,
  ShieldCheck,
  Sparkles,
  Trash2,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import type {
  DigitalEmployee,
  DwsAutoReplyLogItem,
  DwsAutoReplyMode,
  DwsAutoReplyScope,
  DwsDeviceLoginSnapshot,
} from '../types/waker';
import { formatTime } from './StatusBadge';
import { useToast } from './ToastProvider';

interface DwsPersonalAssistantPanelProps {
  employees: DigitalEmployee[];
}

const LOG_STATUS_LABELS: Record<string, { label: string; cls: string }> = {
  draft: { label: '待确认草稿', cls: 'bg-amber-500/15 text-amber-600 dark:text-amber-400' },
  sending: { label: '发送中', cls: 'bg-sky-500/15 text-sky-600 dark:text-sky-400' },
  sent: { label: '已发送', cls: 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400' },
  skipped: { label: '已跳过', cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]' },
  failed: { label: '发送失败', cls: 'bg-rose-500/15 text-rose-600 dark:text-rose-400' },
  discarded: { label: '已丢弃', cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]' },
};

export function DwsPersonalAssistantPanel({ employees }: DwsPersonalAssistantPanelProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [loginSession, setLoginSession] = useState<DwsDeviceLoginSnapshot | null>(null);
  const [intlLogin, setIntlLogin] = useState(false);

  const [enabled, setEnabled] = useState(false);
  const [mode, setMode] = useState<DwsAutoReplyMode>('draft');
  const [scope, setScope] = useState<DwsAutoReplyScope>('direct');
  const [employeeId, setEmployeeId] = useState('');
  const [customInstructions, setCustomInstructions] = useState('');
  const [excludedText, setExcludedText] = useState('');
  const [maxPerHour, setMaxPerHour] = useState(20);
  const [cooldownSec, setCooldownSec] = useState(60);
  const [draftEdits, setDraftEdits] = useState<Record<string, string>>({});

  const statusQuery = useQuery({
    queryKey: ['dws-status'],
    queryFn: () => wakerApi.getDwsStatus(),
    refetchInterval: 15_000,
  });

  const settingsQuery = useQuery({
    queryKey: ['dws-auto-reply-settings'],
    queryFn: () => wakerApi.getDwsAutoReplySettings(),
  });

  const logsQuery = useQuery({
    queryKey: ['dws-auto-reply-logs'],
    queryFn: () => wakerApi.listDwsAutoReplyLogs(30),
    refetchInterval: 10_000,
  });

  useEffect(() => {
    const s = settingsQuery.data;
    if (!s) return;
    setEnabled(s.enabled);
    setMode(s.mode);
    setScope(s.scope);
    setEmployeeId(s.employee_id ?? '');
    setCustomInstructions(s.custom_instructions ?? '');
    setExcludedText((s.excluded_senders ?? []).join(', '));
    setMaxPerHour(s.max_replies_per_hour ?? 20);
    setCooldownSec(s.conversation_cooldown_seconds ?? 60);
  }, [settingsQuery.data]);

  useEffect(() => {
    if (!loginSession) return;
    if (['completed', 'failed', 'cancelled', 'expired'].includes(loginSession.status)) {
      return;
    }
    const timer = window.setInterval(async () => {
      try {
        const next = await wakerApi.pollDwsDeviceLogin(loginSession.session_id);
        setLoginSession(next);
        if (next.status === 'completed') {
          notify('个人钉钉 DWS 授权成功');
          void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
        } else if (next.status === 'failed' || next.status === 'expired') {
          notify(next.message || '授权未完成', 'error');
        }
      } catch {
        // Ignore transient poll errors
      }
    }, 2000);
    return () => window.clearInterval(timer);
  }, [loginSession, notify, queryClient]);

  const startLoginMut = useMutation({
    mutationFn: () => wakerApi.startDwsDeviceLogin(intlLogin),
    onSuccess: (snap) => {
      setLoginSession(snap);
      notify('已生成钉钉设备授权链接，请前往浏览器或钉钉完成授权');
    },
    onError: (err: Error) => notify(err.message || '发起设备码登录失败', 'error'),
  });

  const cancelLoginMut = useMutation({
    mutationFn: (sessionId: string) => wakerApi.cancelDwsDeviceLogin(sessionId),
    onSuccess: () => {
      setLoginSession(null);
      notify('已取消本次登录');
    },
  });

  const logoutMut = useMutation({
    mutationFn: () => wakerApi.logoutDws(),
    onSuccess: () => {
      setLoginSession(null);
      notify('已退出个人钉钉 DWS 登录并停止消息接管');
      void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
      void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-settings'] });
    },
    onError: (err: Error) => notify(err.message || '退出失败', 'error'),
  });

  const saveSettingsMut = useMutation({
    mutationFn: () => {
      const excluded = excludedText
        .split(/[,，\n]/)
        .map((v) => v.trim())
        .filter(Boolean);
      return wakerApi.updateDwsAutoReplySettings({
        enabled,
        mode,
        scope,
        employee_id: employeeId || null,
        custom_instructions: customInstructions,
        excluded_senders: excluded,
        max_replies_per_hour: maxPerHour,
        conversation_cooldown_seconds: cooldownSec,
      });
    },
    onSuccess: (saved) => {
      notify(saved.enabled ? '已保存并启动个人钉钉消息接管' : '已保存配置并停用消息接管');
      void queryClient.invalidateQueries({ queryKey: ['dws-status'] });
      void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-settings'] });
    },
    onError: (err: Error) => notify(err.message || '保存失败', 'error'),
  });

  const sendDraftMut = useMutation({
    mutationFn: ({ id, text }: { id: string; text: string }) => wakerApi.sendDwsDraft(id, text),
    onSuccess: (updated) => {
      if (updated.status === 'sent') {
        notify('已通过个人钉钉发送回复');
      } else {
        notify(updated.detail || '发送失败', 'error');
      }
      void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-logs'] });
    },
    onError: (err: Error) => notify(err.message || '发送草稿失败', 'error'),
  });

  const discardDraftMut = useMutation({
    mutationFn: (id: string) => wakerApi.discardDwsDraft(id),
    onSuccess: () => {
      notify('已丢弃回复草稿');
      void queryClient.invalidateQueries({ queryKey: ['dws-auto-reply-logs'] });
    },
    onError: (err: Error) => notify(err.message || '操作失败', 'error'),
  });

  const status = statusQuery.data;
  const logs: DwsAutoReplyLogItem[] = logsQuery.data ?? [];

  return (
    <div className="space-y-4">
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h4 className="flex items-center gap-2 text-sm font-semibold">
              <ShieldCheck className="h-4 w-4 text-[var(--brand)]" />
              个人钉钉 DWS 账号对接（按员工独立隔离）
            </h4>
            <p className="mt-1 text-xs text-[var(--text-muted)]">
              每位员工拥有独立的隔离凭证目录（DWS_CONFIG_DIR），绝不跨账号串用。授权后可让数字员工代管个人钉钉消息。
            </p>
          </div>
          <button
            type="button"
            onClick={() => {
              void statusQuery.refetch();
              void logsQuery.refetch();
            }}
            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5 text-xs hover:bg-[var(--bg-subtle)]"
          >
            <RefreshCw className="h-3.5 w-3.5" />
            刷新状态
          </button>
        </div>

        <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3 text-xs">
          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3">
            <div className="text-[var(--text-muted)]">DWS CLI 运行时</div>
            <div className="mt-1 font-medium">
              {status?.dws_installed ? '已就绪' : '未检测到 dws 二进制'}
            </div>
          </div>
          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3">
            <div className="text-[var(--text-muted)]">个人钉钉授权</div>
            <div className="mt-1 font-medium flex items-center gap-1.5">
              {status?.authenticated ? (
                <>
                  <CheckCircle2 className="h-3.5 w-3.5 text-emerald-500" />
                  <span>{status.account_name || '已登录'}{status.org_name ? ` · ${status.org_name}` : ''}</span>
                </>
              ) : (
                <span className="text-amber-600 dark:text-amber-400">{status?.auth_message || '尚未登录'}</span>
              )}
            </div>
          </div>
          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3">
            <div className="text-[var(--text-muted)]">消息接管监听</div>
            <div className="mt-1 font-medium">
              {status?.listener_state === 'listening'
                ? `监听中 (${(status.active_kinds || []).join(' + ')})`
                : status?.listener_state === 'starting'
                  ? '正在建立订阅...'
                  : status?.listener_state === 'error'
                    ? '异常'
                    : '未启动'}
            </div>
          </div>
        </div>

        {status?.listener_error && (
          <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-xs text-rose-600 dark:text-rose-400">
            监听提示：{status.listener_error}
          </div>
        )}

        <div className="flex flex-wrap items-center gap-2.5 pt-1 text-xs">
          <button
            type="button"
            disabled={!status?.dws_installed || startLoginMut.isPending}
            onClick={() => startLoginMut.mutate()}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-2 font-medium text-white hover:opacity-90 disabled:opacity-50"
          >
            <Sparkles className="h-3.5 w-3.5" />
            {startLoginMut.isPending ? '正在生成授权码...' : status?.authenticated ? '重新授权登录' : '扫码 / 设备码授权登录'}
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

          {status?.authenticated && (
            <button
              type="button"
              disabled={logoutMut.isPending}
              onClick={() => logoutMut.mutate()}
              className="ml-auto inline-flex items-center gap-1 rounded-lg border border-rose-500/30 px-3 py-1.5 text-rose-600 hover:bg-rose-500/10 dark:text-rose-400"
            >
              <LogOut className="h-3.5 w-3.5" />
              退出授权
            </button>
          )}
        </div>

        {loginSession && (
          <div className="rounded-xl border border-[var(--brand)]/40 bg-[var(--brand)]/5 p-3.5 space-y-2 text-xs">
            <div className="flex items-center justify-between gap-2">
              <span className="font-semibold">设备码授权进度：{loginSession.message}</span>
              {!['completed', 'failed', 'cancelled', 'expired'].includes(loginSession.status) && (
                <button
                  type="button"
                  onClick={() => cancelLoginMut.mutate(loginSession.session_id)}
                  className="text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                >
                  取消
                </button>
              )}
            </div>
            {loginSession.user_code && (
              <div className="flex items-center gap-2">
                <span className="text-[var(--text-muted)]">授权码：</span>
                <code className="rounded bg-[var(--bg-surface)] px-2 py-0.5 font-mono text-sm font-semibold tracking-wider">
                  {loginSession.user_code}
                </code>
                <button
                  type="button"
                  onClick={() => {
                    void navigator.clipboard.writeText(loginSession.user_code);
                    notify('已复制授权码');
                  }}
                  className="inline-flex items-center gap-1 text-[var(--brand)]"
                >
                  <Copy className="h-3.5 w-3.5" />
                  复制
                </button>
              </div>
            )}
            {loginSession.verification_url && (
              <a
                href={loginSession.verification_url}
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

      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4 text-xs">
        <div className="flex items-center justify-between gap-3">
          <div>
            <h4 className="flex items-center gap-2 text-sm font-semibold">
              <MessageSquareReply className="h-4 w-4 text-[var(--brand)]" />
              钉钉消息接管与自动回复策略
            </h4>
            <p className="mt-1 text-[var(--text-muted)]">
              建议先使用「草稿审核模式」试运行，确认回复风格满意后再切换为「全自动直接回复」。
            </p>
          </div>
          <label className="inline-flex items-center gap-2 font-medium cursor-pointer">
            <input
              type="checkbox"
              checked={enabled}
              onChange={(e) => setEnabled(e.target.checked)}
              className="h-4 w-4 rounded accent-[var(--brand)]"
            />
            启用接管
          </label>
        </div>

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
          <div>
            <label className="block mb-1 text-[var(--text-muted)]">回复模式</label>
            <select
              value={mode}
              onChange={(e) => setMode(e.target.value as DwsAutoReplyMode)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
            >
              <option value="draft">草稿审核模式（推荐，人工点发）</option>
              <option value="auto">全自动模式（以本人身份直接回复）</option>
            </select>
          </div>

          <div>
            <label className="block mb-1 text-[var(--text-muted)]">监听范围</label>
            <select
              value={scope}
              onChange={(e) => setScope(e.target.value as DwsAutoReplyScope)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
            >
              <option value="direct">仅单聊私信</option>
              <option value="at_me">仅群聊 @我</option>
              <option value="both">单聊 + 群聊 @我</option>
            </select>
          </div>

          <div>
            <label className="block mb-1 text-[var(--text-muted)]">代答数字员工人设</label>
            <select
              value={employeeId}
              onChange={(e) => setEmployeeId(e.target.value)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
            >
              <option value="">默认通用助手</option>
              {employees
                .filter((e) => e.enabled)
                .map((e) => (
                  <option key={e.employee_id} value={e.employee_id}>
                    {e.name} ({e.employee_id})
                  </option>
                ))}
            </select>
          </div>
        </div>

        <div>
          <label className="block mb-1 text-[var(--text-muted)]">自定义回复规则 / 口吻提示</label>
          <textarea
            rows={2}
            value={customInstructions}
            onChange={(e) => setCustomInstructions(e.target.value)}
            placeholder="例如：我现在在开会/休假，普通咨询简短回复；涉及报价、审批或线上故障请礼貌告知稍后由我亲自处理。"
            className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          />
        </div>

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
          <div className="sm:col-span-1">
            <label className="block mb-1 text-[var(--text-muted)]">每小时回复上限</label>
            <input
              type="number"
              min={1}
              max={120}
              value={maxPerHour}
              onChange={(e) => setMaxPerHour(Number(e.target.value) || 20)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>
          <div className="sm:col-span-1">
            <label className="block mb-1 text-[var(--text-muted)]">同会话冷却（秒）</label>
            <input
              type="number"
              min={0}
              max={3600}
              value={cooldownSec}
              onChange={(e) => setCooldownSec(Number(e.target.value) || 0)}
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>
          <div className="sm:col-span-1">
            <label className="block mb-1 text-[var(--text-muted)]">免打扰发件人（逗号分隔）</label>
            <input
              type="text"
              value={excludedText}
              onChange={(e) => setExcludedText(e.target.value)}
              placeholder="如：老板姓名, HR通知"
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-2.5 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>
        </div>

        <div className="flex justify-end">
          <button
            type="button"
            disabled={saveSettingsMut.isPending}
            onClick={() => saveSettingsMut.mutate()}
            className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:opacity-90 disabled:opacity-50"
          >
            {saveSettingsMut.isPending ? '保存中...' : '保存并应用策略'}
          </button>
        </div>
      </section>

      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
        <div className="flex items-center justify-between">
          <h4 className="text-sm font-semibold">最近接管消息与待发草稿（{logs.length}）</h4>
          <button
            type="button"
            onClick={() => void logsQuery.refetch()}
            className="text-[var(--text-muted)] hover:text-[var(--text-primary)]"
          >
            刷新
          </button>
        </div>

        {logs.length === 0 ? (
          <div className="rounded-xl border border-dashed border-[var(--border-subtle)] py-6 text-center text-[var(--text-muted)]">
            暂无接管记录。授权个人钉钉并启用接管后，收到的消息与 AI 回复草稿会实时显示在这里。
          </div>
        ) : (
          <div className="space-y-2.5 max-h-80 overflow-y-auto pr-1">
            {logs.map((item) => {
              const badge = LOG_STATUS_LABELS[item.status] ?? {
                label: item.status,
                cls: 'bg-[var(--bg-subtle)] text-[var(--text-muted)]',
              };
              const isDraft = item.status === 'draft';
              const editedValue = draftEdits[item.id] ?? item.reply_text;
              return (
                <div
                  key={item.id}
                  className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 space-y-2"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2">
                      <span className="font-semibold">{item.sender_name || item.sender_open_id || '未知发件人'}</span>
                      <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                        {item.listen_kind === 'at_me' ? '群聊 @我' : '单聊'}
                      </span>
                      <span className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${badge.cls}`}>
                        {badge.label}
                      </span>
                    </div>
                    <span className="text-[11px] text-[var(--text-muted)]">{formatTime(item.created_at)}</span>
                  </div>

                  <div className="rounded-lg bg-[var(--bg-subtle)] px-2.5 py-1.5 text-[var(--text-secondary)]">
                    来信：{item.incoming_text}
                  </div>

                  {isDraft ? (
                    <div className="space-y-2">
                      <textarea
                        rows={2}
                        value={editedValue}
                        onChange={(e) => setDraftEdits((prev) => ({ ...prev, [item.id]: e.target.value }))}
                        className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none focus:border-[var(--brand)]"
                      />
                      <div className="flex items-center justify-end gap-2">
                        <button
                          type="button"
                          disabled={discardDraftMut.isPending}
                          onClick={() => discardDraftMut.mutate(item.id)}
                          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                        >
                          <Trash2 className="h-3 w-3" />
                          丢弃
                        </button>
                        <button
                          type="button"
                          disabled={sendDraftMut.isPending || !editedValue.trim()}
                          onClick={() => sendDraftMut.mutate({ id: item.id, text: editedValue })}
                          className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1 font-medium text-white hover:opacity-90 disabled:opacity-50"
                        >
                          <Send className="h-3 w-3" />
                          确认发送
                        </button>
                      </div>
                    </div>
                  ) : (
                    <>
                      {item.reply_text && (
                        <div className="rounded-lg border border-[var(--border-subtle)] px-2.5 py-1.5">
                          回复：{item.reply_text}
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
