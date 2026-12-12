import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertTriangle,
  CheckCircle2,
  Clock,
  MessageSquare,
  Play,
  RefreshCw,
  ShieldAlert,
  ShieldCheck,
  XCircle,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { StatusBadge, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';
import type { HitlExecutionOutcome } from '../types/waker';

interface ApprovalsPageProps {
  onOpenSession: (opts: { sessionId: string; employeeId: string }) => void;
}

export function ApprovalsPage({ onOpenSession }: ApprovalsPageProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [notes, setNotes] = useState<Record<string, string>>({});
  const [sessionFilter, setSessionFilter] = useState('');
  const [lastOutcome, setLastOutcome] = useState<HitlExecutionOutcome | null>(null);

  // 受保护沙盒试运行表单
  const [execEmpId, setExecEmpId] = useState('ops-oncall');
  const [execPrompt, setExecPrompt] = useState(
    '请使用 bash 工具列出当前目录文件，不要执行破坏性命令。',
  );
  const [execInterruptOn, setExecInterruptOn] = useState('bash,shell,write_file');
  const [executing, setExecuting] = useState(false);

  const { data: employees = [] } = useQuery({
    queryKey: ['employees', 'enabled'],
    queryFn: () => wakerApi.listEmployees({ enabled: true }),
  });

  const selectedEmployee = employees.find((e) => e.employee_id === execEmpId) ?? null;
  const selectedAllowedTools = selectedEmployee?.allowed_tools ?? [];
  const hasAnyTools = selectedAllowedTools.length > 0;
  const hasShellOrFsTools = selectedAllowedTools.some((t) => {
    const lower = t.toLowerCase();
    return lower === 'shell' || lower === 'bash' || lower === 'filesystem';
  });

  const { data: pendingApprovals = [], refetch } = useQuery({
    queryKey: ['approvals'],
    queryFn: () => wakerApi.listPendingApprovals(),
    refetchInterval: 8_000,
  });

  const { data: sessionApprovals = [] } = useQuery({
    queryKey: ['approvals-by-session', sessionFilter.trim()],
    queryFn: () => wakerApi.listSessionApprovals(sessionFilter.trim()),
    enabled: Boolean(sessionFilter.trim()),
  });

  const handleDecision = async (approvalId: string, approve: boolean) => {
    try {
      const note = notes[approvalId] ?? '';
      const res = approve
        ? await wakerApi.approveToolCall(approvalId, note)
        : await wakerApi.rejectToolCall(approvalId, note);
      setLastOutcome(res);
      notify(
        approve
          ? `已批准并恢复 Agent 执行（状态：${res.status}）`
          : `已拒绝高危调用并安全收尾（状态：${res.status}）`,
      );
      void queryClient.invalidateQueries({ queryKey: ['approvals'] });
      if (sessionFilter.trim()) {
        void queryClient.invalidateQueries({
          queryKey: ['approvals-by-session', sessionFilter.trim()],
        });
      }
    } catch (err) {
      notify(err instanceof Error ? err.message : '审批操作失败', 'error');
    }
  };

  const handleExpire = async () => {
    try {
      const res = await wakerApi.expirePendingApprovals();
      notify(`过期扫描完成：共清理 ${res.expired_count} 条超时审批请求`);
      void queryClient.invalidateQueries({ queryKey: ['approvals'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '过期清理失败', 'error');
    }
  };

  const handleExecuteHitl = async () => {
    if (!execPrompt.trim() || executing) return;
    setExecuting(true);
    try {
      const interruptTools = execInterruptOn
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean);
      const outcome = await wakerApi.executeWithHitl({
        employee_id: execEmpId,
        prompt: execPrompt.trim(),
        interrupt_on: interruptTools,
      });
      setLastOutcome(outcome);
      if (outcome.status === 'approval_required') {
        notify(`已拦截高危工具调用（202 TOOL_APPROVAL_REQUIRED），请在下方审批`, 'info');
      } else {
        notify(`HITL 执行完成（status=${outcome.status}）`);
      }
      void queryClient.invalidateQueries({ queryKey: ['approvals'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '执行失败', 'error');
    } finally {
      setExecuting(false);
    }
  };

  const displayedList = sessionFilter.trim() ? sessionApprovals : pendingApprovals;

  return (
    <div className="mx-auto max-w-7xl space-y-6 p-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-base font-semibold">高危工具 HITL 审批中心</h2>
          <p className="text-xs text-[var(--text-muted)]">
            基于 AgentScope PostReasoningEvent.stopAgent() 拦截挂起、CAS 防重放审批、Toolkit.callTool 真实执行并恢复原 sessionId 推理。
          </p>
        </div>
        <div className="flex items-center gap-2 text-xs">
          <button
            type="button"
            onClick={() => void handleExpire()}
            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
          >
            <Clock className="h-3.5 w-3.5" />
            扫描过期审批
          </button>
          <button
            type="button"
            onClick={() => void refetch()}
            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
          >
            <RefreshCw className="h-3.5 w-3.5" />
            刷新队列
          </button>
        </div>
      </div>

      {/* HITL 守护执行演练面板 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
        <div className="flex items-center gap-2 text-sm font-semibold">
          <ShieldCheck className="h-4 w-4 text-[var(--brand)]" />
          <span>HITL 受保护执行发起台 (/api/approvals/execute)</span>
        </div>
        <div className="grid grid-cols-1 gap-2.5 md:grid-cols-4">
          <select
            value={execEmpId}
            onChange={(e) => setExecEmpId(e.target.value)}
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
          >
            {employees.map((emp) => (
              <option key={emp.employee_id} value={emp.employee_id}>
                {emp.name} ({emp.employee_id} · {emp.allowed_tools.length} 工具)
              </option>
            ))}
          </select>
          <input
            type="text"
            value={execInterruptOn}
            onChange={(e) => setExecInterruptOn(e.target.value)}
            placeholder="拦截工具白名单 (逗号分隔)"
            className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
          />
          <input
            type="text"
            value={execPrompt}
            onChange={(e) => setExecPrompt(e.target.value)}
            placeholder="输入触发工具调用的任务指令..."
            className="md:col-span-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          />
        </div>
        {selectedEmployee && (!hasAnyTools || !hasShellOrFsTools) && (
          <div className="flex items-start gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-[11px] text-amber-800 dark:text-amber-200">
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-amber-500" />
            <div>
              {!hasAnyTools ? (
                <span>
                  当前所选员工 <strong>{selectedEmployee.name}</strong> 未授权任何工具（
                  <code className="font-mono-num">allowed_tools = []</code>
                  ），运行时不会触发工具调用或 HITL 审批拦截。请先前往「数字员工」页面为其勾选{' '}
                  <code className="font-mono-num">shell</code> /{' '}
                  <code className="font-mono-num">filesystem</code> 工具权限后再试，或切换至已授权工具的员工。
                </span>
              ) : (
                <span>
                  当前所选员工 <strong>{selectedEmployee.name}</strong> 仅授权{' '}
                  <code className="font-mono-num">[{selectedAllowedTools.join(', ')}]</code>，未包含{' '}
                  <code className="font-mono-num">shell</code> /{' '}
                  <code className="font-mono-num">filesystem</code>，若演练命令涉及终端或文件写入，请先在「数字员工」页补充相应授权。
                </span>
              )}
            </div>
          </div>
        )}
        <div className="flex items-center justify-between gap-2">
          <span className="text-[11px] text-[var(--text-muted)]">
            当模型意图调用高危命令（如 bash/shell/write_file）时将挂起并返回 202 TOOL_APPROVAL_REQUIRED。
          </span>
          <button
            type="button"
            disabled={executing}
            onClick={() => void handleExecuteHitl()}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
          >
            <Play className="h-3.5 w-3.5" />
            {executing ? '执行中...' : '受保护运行'}
          </button>
        </div>
      </section>

      {lastOutcome && (
        <section className="rounded-2xl border border-[var(--brand)]/35 bg-[var(--brand-soft)] p-4 text-xs space-y-2">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-2 font-semibold">
              <span>最新审批/恢复结果</span>
              <StatusBadge status={lastOutcome.status} />
              <span className="font-mono-num text-[11px] text-[var(--text-muted)]">
                session: {lastOutcome.session_id} · tool_executed={String(lastOutcome.tool_executed)}
              </span>
            </div>
            <button
              type="button"
              onClick={() =>
                onOpenSession({
                  sessionId: lastOutcome.session_id,
                  employeeId: lastOutcome.employee_id,
                })
              }
              className="inline-flex items-center gap-1 font-medium text-[var(--brand)] hover:underline"
            >
              <MessageSquare className="h-3.5 w-3.5" />
              在对话台续跑此 Session
            </button>
          </div>
          {lastOutcome.reply_text && (
            <div className="rounded-xl bg-[var(--bg-surface)] p-3">
              <MarkdownView content={lastOutcome.reply_text} />
            </div>
          )}
        </section>
      )}

      {/* 审批队列 */}
      <section className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2 text-sm font-semibold">
            <ShieldAlert className="h-4 w-4 text-amber-500" />
            <span>
              {sessionFilter.trim()
                ? `会话 ${sessionFilter.trim()} 审批记录 (${displayedList.length})`
                : `待审批队列 (${pendingApprovals.length})`}
            </span>
          </div>
          <input
            type="text"
            value={sessionFilter}
            onChange={(e) => setSessionFilter(e.target.value)}
            placeholder="按 session_id 过滤历史审批（留空显示全部待审）"
            className="font-mono-num w-72 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 text-xs outline-none focus:border-[var(--brand)]"
          />
        </div>

        {displayedList.length === 0 ? (
          <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-10 text-center text-xs text-[var(--text-muted)]">
            当前没有待人工审批的高危工具请求。
          </div>
        ) : (
          <div className="space-y-3">
            {displayedList.map((ap) => (
              <div
                key={ap.id}
                className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs space-y-3"
              >
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div>
                    <div className="flex flex-wrap items-center gap-2">
                      <code className="font-mono-num rounded bg-[var(--bg-subtle)] px-2 py-0.5 text-sm font-bold">
                        {ap.tool_name}
                      </code>
                      <StatusBadge status={ap.risk_level} />
                      <StatusBadge status={ap.status} />
                    </div>
                    <div className="font-mono-num mt-1 text-[11px] text-[var(--text-muted)]">
                      approvalId: {ap.id} · employee: {ap.employee_id} · session: {ap.session_id} · 创建于{' '}
                      {formatTime(ap.created_at)} · 过期: {formatTime(ap.expires_at)}
                    </div>
                  </div>
                  <button
                    type="button"
                    onClick={() =>
                      onOpenSession({
                        sessionId: ap.session_id,
                        employeeId: ap.employee_id,
                      })
                    }
                    className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
                  >
                    <MessageSquare className="h-3.5 w-3.5" />
                    查看会话
                  </button>
                </div>

                <div>
                  <div className="mb-1 text-[11px] font-semibold text-[var(--text-secondary)]">
                    工具调用参数 (tool_args):
                  </div>
                  <pre className="font-mono-num max-h-48 overflow-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 text-[11px]">
                    {JSON.stringify(ap.tool_args, null, 2)}
                  </pre>
                </div>

                {ap.status === 'pending' ? (
                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    <input
                      type="text"
                      value={notes[ap.id] ?? ''}
                      onChange={(e) =>
                        setNotes((prev) => ({ ...prev, [ap.id]: e.target.value }))
                      }
                      placeholder="填写审批意见或拒绝理由（可选）..."
                      className="min-w-64 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                    />
                    <button
                      type="button"
                      onClick={() => void handleDecision(ap.id, true)}
                      className="inline-flex items-center gap-1 rounded-lg bg-emerald-600 px-3.5 py-1.5 font-medium text-white hover:bg-emerald-700"
                    >
                      <CheckCircle2 className="h-3.5 w-3.5" />
                      批准并恢复推理
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleDecision(ap.id, false)}
                      className="inline-flex items-center gap-1 rounded-lg border border-rose-500/35 px-3.5 py-1.5 font-medium text-rose-600 hover:bg-rose-500/10"
                    >
                      <XCircle className="h-3.5 w-3.5" />
                      拒绝执行
                    </button>
                  </div>
                ) : (
                  <div className="text-[11px] text-[var(--text-muted)]">
                    审批人：{ap.decided_by || '-'} · 意见：{ap.decision_note || '无'} · 决定时间：
                    {formatTime(ap.decided_at)}
                  </div>
                )}
              </div>
            ))}
          </div>
        )}
      </section>
    </div>
  );
}
