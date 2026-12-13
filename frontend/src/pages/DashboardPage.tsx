import { useQuery } from '@tanstack/react-query';
import {
  Activity,
  ArrowRight,
  BarChart3,
  BellRing,
  Cpu,
  FolderKanban,
  GitMerge,
  MessageSquare,
  ShieldAlert,
  Sparkles,
  Users,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import type { SettingsTabKey } from '../components/SettingsModal';
import { StatusBadge, relativeTime } from '../components/StatusBadge';
import type { NavViewKey } from '../types/waker';

interface DashboardPageProps {
  onNavigate: (view: NavViewKey) => void;
  onOpenSettings: (tab?: SettingsTabKey) => void;
  onLaunchChat: (draft?: { employeeId?: string; prompt?: string; sessionId?: string }) => void;
}

const STARTER_PROMPTS = [
  {
    title: '岗位职责与能力自检',
    desc: '验证 AG-UI SSE 流式对话与数字员工工具挂载',
    prompt: '请自我介绍你的岗位职责、工作边界，并列出你当前挂载的可用工具与技能。',
  },
  {
    title: '生产发布前巡检清单',
    desc: '体验结构化排查分析与建议输出',
    prompt: '请帮我制定一份微服务上线前检查清单，按优先级列出关键风控项并给出回滚预案。',
  },
  {
    title: '高危工具 HITL 审批演练',
    desc: '前往审批中心触发并审批敏感命令执行闭环',
    prompt: '请检查当前工作区目录状态并输出摘要。',
  },
];

export function DashboardPage({
  onNavigate,
  onOpenSettings,
  onLaunchChat,
}: DashboardPageProps) {
  const { data: health } = useQuery({
    queryKey: ['health'],
    queryFn: wakerApi.getHealth,
    refetchInterval: 15_000,
  });

  const { data: features } = useQuery({
    queryKey: ['features'],
    queryFn: wakerApi.getFeatures,
  });

  const { data: employees = [] } = useQuery({
    queryKey: ['employees'],
    queryFn: () => wakerApi.listEmployees(),
  });

  const { data: projects = [] } = useQuery({
    queryKey: ['projects', 'active'],
    queryFn: () => wakerApi.listProjects('active'),
  });

  const { data: digests = [] } = useQuery({
    queryKey: ['digests'],
    queryFn: () => wakerApi.listDigests({ limit: 10 }),
    refetchInterval: 20_000,
  });

  const { data: approvals = [] } = useQuery({
    queryKey: ['approvals'],
    queryFn: () => wakerApi.listPendingApprovals(),
    refetchInterval: 12_000,
  });

  const { data: teamTasks = [] } = useQuery({
    queryKey: ['team-tasks'],
    queryFn: wakerApi.listTeamTasks,
  });

  const activeEmployees = employees.filter((e) => e.enabled);
  const defaultEmployee = activeEmployees[0] ?? employees[0];

  return (
    <div className="mx-auto max-w-7xl space-y-6 p-6">
      {/* 顶部概览横幅 */}
      <section className="flex flex-wrap items-center justify-between gap-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-6 py-5">
        <div>
          <div className="flex flex-wrap items-center gap-2.5">
            <h2 className="text-base font-semibold tracking-tight">
              Waker Java 主动式数字员工工作台
            </h2>
            <span className="inline-flex items-center gap-1.5 rounded-full bg-emerald-500/12 px-2.5 py-0.5 text-[11px] font-medium text-emerald-700 dark:text-emerald-300">
              <span className="h-1.5 w-1.5 rounded-full bg-emerald-500" />
              {health?.status === 'UP' ? '运行时在线' : '检测中'} ·{' '}
              {health?.defaultModel || features?.default_model || '-'}
            </span>
          </div>
          <p className="mt-1 text-xs text-[var(--text-secondary)]">
            基于 AgentScope Java 2.0.5 + AG-UI SSE + 主动信号雷达 + HITL 高危审批 + 多员工防自审协同。
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={() => onNavigate('usage')}
            className="inline-flex items-center gap-1.5 rounded-xl border border-[var(--border-subtle)] px-3.5 py-2 text-xs font-medium text-[var(--text-secondary)] transition hover:border-[var(--brand)] hover:text-[var(--brand)]"
          >
            <BarChart3 className="h-3.5 w-3.5" />
            Token 用量
          </button>
          <button
            type="button"
            onClick={() => onOpenSettings('channels')}
            className="rounded-xl border border-[var(--border-subtle)] px-3.5 py-2 text-xs font-medium text-[var(--text-secondary)] transition hover:border-[var(--brand)] hover:text-[var(--brand)]"
          >
            IM 渠道与绑定
          </button>
          <button
            type="button"
            onClick={() => onLaunchChat({ employeeId: defaultEmployee?.employee_id })}
            className="inline-flex items-center gap-1.5 rounded-xl bg-[var(--brand)] px-4 py-2 text-xs font-medium text-white shadow-xs transition hover:bg-[var(--brand-hover)]"
          >
            <MessageSquare className="h-3.5 w-3.5" />
            立即发起 AG-UI 对话
          </button>
        </div>
      </section>

      {/* 核心指标卡 */}
      <section className="grid grid-cols-2 gap-3.5 lg:grid-cols-5">
        <MetricCard
          title="在职数字员工"
          value={activeEmployees.length}
          sub={`共 ${employees.length} 名`}
          icon={Users}
          onClick={() => onNavigate('employees')}
        />
        <MetricCard
          title="活跃项目工作区"
          value={projects.length}
          sub="文档 / 记忆 / 回收站"
          icon={FolderKanban}
          onClick={() => onNavigate('workspace')}
        />
        <MetricCard
          title="主动感知简报"
          value={digests.length}
          sub="支持一键唤醒对话"
          icon={BellRing}
          onClick={() => onNavigate('signals')}
        />
        <MetricCard
          title="待审 HITL 操作"
          value={approvals.length}
          sub="高危工具拦截保护"
          icon={ShieldAlert}
          highlight={approvals.length > 0}
          onClick={() => onNavigate('approvals')}
        />
        <MetricCard
          title="协同 DAG 任务"
          value={teamTasks.length}
          sub={`LLM 许可 ${health?.availableLlmPermits ?? '-'}`}
          icon={GitMerge}
          onClick={() => onNavigate('teams')}
        />
      </section>

      {/* 快速派活与数字员工列表 */}
      <div className="grid grid-cols-1 gap-6 lg:grid-cols-3">
        <section className="space-y-3 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 lg:col-span-2">
          <div className="flex items-center justify-between">
            <div className="flex items-center gap-2 text-sm font-semibold">
              <Sparkles className="h-4 w-4 text-[var(--brand)]" />
              <span>快速启动场景</span>
            </div>
            <button
              type="button"
              onClick={() => onNavigate('chat')}
              className="inline-flex items-center gap-1 text-xs text-[var(--brand)] hover:underline"
            >
              进入对话工作台
              <ArrowRight className="h-3 w-3" />
            </button>
          </div>
          <div className="grid grid-cols-1 gap-3 md:grid-cols-3">
            {STARTER_PROMPTS.map((item) => (
              <button
                key={item.title}
                type="button"
                onClick={() =>
                  onLaunchChat({
                    employeeId: defaultEmployee?.employee_id,
                    prompt: item.prompt,
                  })
                }
                className="flex flex-col justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 text-left transition hover:border-[var(--brand)]"
              >
                <div>
                  <div className="text-xs font-semibold">{item.title}</div>
                  <p className="mt-1 text-[11px] leading-relaxed text-[var(--text-muted)]">
                    {item.desc}
                  </p>
                </div>
                <div className="mt-3 inline-flex items-center gap-1 text-[11px] font-medium text-[var(--brand)]">
                  派活试试 <ArrowRight className="h-3 w-3" />
                </div>
              </button>
            ))}
          </div>

          <div className="pt-2">
            <div className="mb-2 flex items-center justify-between text-xs font-semibold text-[var(--text-secondary)]">
              <span>在岗数字员工名录</span>
              <button
                type="button"
                onClick={() => onNavigate('employees')}
                className="text-[var(--brand)] hover:underline"
              >
                管理员工
              </button>
            </div>
            <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3">
              {employees.slice(0, 6).map((emp) => (
                <div
                  key={emp.employee_id}
                  className="flex items-center justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2.5"
                >
                  <div className="min-w-0">
                    <div className="truncate text-xs font-semibold">{emp.name}</div>
                    <div className="font-mono-num truncate text-[10px] text-[var(--text-muted)]">
                      {emp.employee_id}
                    </div>
                  </div>
                  <button
                    type="button"
                    disabled={!emp.enabled}
                    onClick={() => onLaunchChat({ employeeId: emp.employee_id })}
                    className="shrink-0 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] font-medium hover:border-[var(--brand)] hover:text-[var(--brand)] disabled:opacity-40"
                  >
                    对话
                  </button>
                </div>
              ))}
            </div>
          </div>
        </section>

        {/* 最新简报 & 待办 */}
        <section className="space-y-4 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
          <div className="flex items-center justify-between">
            <div className="flex items-center gap-2 text-sm font-semibold">
              <Activity className="h-4 w-4 text-[var(--brand)]" />
              <span>最新主动简报</span>
            </div>
            <button
              type="button"
              onClick={() => onNavigate('signals')}
              className="text-xs text-[var(--brand)] hover:underline"
            >
              全部
            </button>
          </div>
          {digests.length === 0 ? (
            <div className="rounded-xl bg-[var(--bg-subtle)] p-4 text-xs text-[var(--text-muted)]">
              暂无主动简报。可在「主动感知」配置 RSS / Git / Webhook 信号源并触发轮询。
            </div>
          ) : (
            <div className="space-y-2.5">
              {digests.slice(0, 4).map((d) => (
                <div
                  key={d.id}
                  className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 text-xs"
                >
                  <div className="flex items-start justify-between gap-2">
                    <span className="line-clamp-1 font-semibold">{d.title}</span>
                    <StatusBadge status={d.delivery_status} />
                  </div>
                  <div className="mt-1 flex items-center justify-between text-[11px] text-[var(--text-muted)]">
                    <span>{d.employee_id} · {relativeTime(d.created_at)}</span>
                    <button
                      type="button"
                      onClick={() =>
                        onLaunchChat({
                          employeeId: d.employee_id,
                          sessionId: d.session_id,
                          prompt: '请基于刚才的简报继续展开分析关键影响并给出下一步建议。',
                        })
                      }
                      className="font-medium text-[var(--brand)] hover:underline"
                    >
                      唤醒续聊
                    </button>
                  </div>
                </div>
              ))}
            </div>
          )}

          <div className="border-t border-[var(--border-subtle)] pt-3">
            <div className="mb-2 flex items-center gap-1.5 text-xs font-semibold text-[var(--text-secondary)]">
              <Cpu className="h-3.5 w-3.5" />
              <span>已启用企业能力</span>
            </div>
            <div className="flex flex-wrap gap-1.5 text-[11px]">
              {features?.agui && <Tag label="AG-UI SSE" />}
              {features?.digital_employees && <Tag label="数字员工" />}
              {features?.proactive_signals && <Tag label="主动信号" />}
              {features?.im_channels && <Tag label="钉钉/飞书/微信" />}
              {features?.hitl_approvals && <Tag label="HITL 审批" />}
              {features?.team_collaboration && <Tag label="DAG 协同" />}
            </div>
          </div>
        </section>
      </div>
    </div>
  );
}

function MetricCard({
  title,
  value,
  sub,
  icon: Icon,
  highlight = false,
  onClick,
}: {
  title: string;
  value: number;
  sub: string;
  icon: React.ComponentType<{ className?: string }>;
  highlight?: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      className={`rounded-2xl border p-4 text-left transition hover:border-[var(--brand)] ${
        highlight
          ? 'border-amber-500/40 bg-amber-500/5'
          : 'border-[var(--border-subtle)] bg-[var(--bg-surface)]'
      }`}
    >
      <div className="flex items-center justify-between text-xs text-[var(--text-muted)]">
        <span>{title}</span>
        <Icon className="h-4 w-4 text-[var(--brand)]" />
      </div>
      <div className="font-mono-num mt-2 text-2xl font-bold">{value}</div>
      <div className="mt-0.5 text-[11px] text-[var(--text-muted)]">{sub}</div>
    </button>
  );
}

function Tag({ label }: { label: string }) {
  return (
    <span className="rounded-md border border-[var(--border-subtle)] bg-[var(--bg-subtle)] px-2 py-0.5 text-[var(--text-secondary)]">
      {label}
    </span>
  );
}
