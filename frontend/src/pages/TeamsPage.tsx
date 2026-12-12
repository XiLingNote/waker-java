import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertTriangle,
  ArrowRight,
  GitMerge,
  Play,
  Plus,
  ShieldCheck,
  Trash2,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { StatusBadge, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';

const NO_REVIEW_VALUE = '__NO_REVIEW__';

interface DraftSubtask {
  subtask_id: string;
  title: string;
  description: string;
  assignee_employee_id: string;
  reviewer_employee_id: string;
  depends_on: string;
}

const TERMINAL_TEAM_TASK_STATUSES = new Set([
  'completed',
  'failed',
  'rejected',
  'cancelled',
  'interrupted',
  'expired',
]);

export function TeamsPage() {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [selectedTaskId, setSelectedTaskId] = useState('');
  const [submitting, setSubmitting] = useState(false);

  // DAG 编排表单
  const [title, setTitle] = useState('上线前多角色并行评估与独立交叉审校');
  const [objective, setObjective] = useState(
    '并行调研市场与系统稳定性风险，最后汇总输出发布评估报告并由独立审校员交叉验证。',
  );
  const [coordinatorId, setCoordinatorId] = useState('general-assistant');
  const [subtasks, setSubtasks] = useState<DraftSubtask[]>([
    {
      subtask_id: 'step-research',
      title: '技术与市场风险调研',
      description: '分析当前版本变更的关键业务与技术影响面，列举潜在盲点。',
      assignee_employee_id: 'research-analyst',
      reviewer_employee_id: 'ops-oncall',
      depends_on: '',
    },
    {
      subtask_id: 'step-ops',
      title: 'SRE 容灾与回滚评估',
      description: '检查发布前后链路健康、数据库迁移兼容性及紧急回滚策略。',
      assignee_employee_id: 'ops-oncall',
      reviewer_employee_id: 'general-assistant',
      depends_on: '',
    },
    {
      subtask_id: 'step-summary',
      title: '汇总上线评审结论',
      description: '整合上游调研与 SRE 评估结果，形成结构化上线决策简报。',
      assignee_employee_id: 'general-assistant',
      reviewer_employee_id: 'research-analyst',
      depends_on: 'step-research,step-ops',
    },
  ]);

  // 独立交叉复核演练台
  const [revAssignee, setRevAssignee] = useState('research-analyst');
  const [revReviewer, setRevReviewer] = useState('ops-oncall');
  const [revObjective, setRevObjective] = useState('校验发布检查清单是否包含回滚步骤');
  const [revArtifact, setRevArtifact] = useState(
    '发布清单：1. 执行数据库备份；2. 灰度发布 10% 流量；3. 若错误率 > 1% 立即回滚镜像。',
  );
  const [reviewOutcome, setReviewOutcome] = useState<string>('');

  const { data: employees = [] } = useQuery({
    queryKey: ['employees', 'enabled'],
    queryFn: () => wakerApi.listEmployees({ enabled: true }),
  });

  const { data: tasks = [] } = useQuery({
    queryKey: ['team-tasks'],
    queryFn: wakerApi.listTeamTasks,
    refetchInterval: 10_000,
  });

  const activeTaskId = selectedTaskId || tasks[0]?.task_id || '';
  const { data: taskDetail } = useQuery({
    queryKey: ['team-task', activeTaskId],
    queryFn: () => wakerApi.getTeamTask(activeTaskId),
    enabled: Boolean(activeTaskId),
    // Keep polling the selected task until it reaches a terminal state.
    refetchInterval: (query) => {
      const status = query.state.data?.status;
      return status && TERMINAL_TEAM_TASK_STATUSES.has(status) ? false : 5_000;
    },
  });

  // When the list poll observes a status change, refresh the detail pane immediately.
  const listedActiveStatus = tasks.find((t) => t.task_id === activeTaskId)?.status;
  const detailStatus = taskDetail?.status;
  useEffect(() => {
    if (activeTaskId && listedActiveStatus && detailStatus && listedActiveStatus !== detailStatus) {
      void queryClient.invalidateQueries({ queryKey: ['team-task', activeTaskId] });
    }
  }, [activeTaskId, listedActiveStatus, detailStatus, queryClient]);

  const hasSelfReviewViolation = subtasks.some(
    (s) =>
      s.reviewer_employee_id.trim() &&
      s.reviewer_employee_id !== NO_REVIEW_VALUE &&
      s.reviewer_employee_id.trim() === s.assignee_employee_id.trim(),
  );

  const handleAddSubtask = () => {
    const idx = subtasks.length + 1;
    setSubtasks((prev) => [
      ...prev,
      {
        subtask_id: `step-${idx}`,
        title: `子任务 ${idx}`,
        description: '',
        assignee_employee_id: employees[0]?.employee_id || 'general-assistant',
        reviewer_employee_id: employees[1]?.employee_id || 'ops-oncall',
        depends_on: '',
      },
    ]);
  };

  const handleExecuteDag = async () => {
    if (!title.trim() || !objective.trim() || subtasks.length === 0 || submitting) return;
    setSubmitting(true);
    try {
      const result = await wakerApi.createAndExecuteTeamTask({
        title: title.trim(),
        objective: objective.trim(),
        coordinator_employee_id: coordinatorId,
        subtasks: subtasks.map((s) => {
          const skipReview = s.reviewer_employee_id === NO_REVIEW_VALUE;
          const explicitReviewer = skipReview ? '' : s.reviewer_employee_id.trim();
          return {
            subtask_id: s.subtask_id.trim(),
            title: s.title.trim(),
            description: s.description.trim(),
            assignee_employee_id: s.assignee_employee_id.trim(),
            reviewer_employee_id: explicitReviewer || undefined,
            depends_on: s.depends_on
              .split(',')
              .map((x) => x.trim())
              .filter(Boolean),
            require_review: !skipReview,
          };
        }),
      });
      setSelectedTaskId(result.task_id);
      notify(`多员工协同任务执行完成：${result.status}`);
      void queryClient.invalidateQueries({ queryKey: ['team-tasks'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '执行协同任务失败', 'error');
    } finally {
      setSubmitting(false);
    }
  };

  const handleDirectReview = async () => {
    try {
      const res = await wakerApi.peerReviewArtifact({
        assignee_employee_id: revAssignee,
        reviewer_employee_id: revReviewer,
        objective: revObjective,
        artifact: revArtifact,
      });
      setReviewOutcome(
        `结论: ${res.verdict} (评分 ${res.score}/100)\n审校 Session: ${res.review_session_id}\n评语: ${res.comment}`,
      );
      notify(`交叉审校完成：${res.verdict}`);
    } catch (err) {
      notify(err instanceof Error ? err.message : '审校失败', 'error');
    }
  };

  return (
    <div className="mx-auto max-w-7xl space-y-6 p-6">
      <div>
        <h2 className="text-base font-semibold">多数字员工 DAG 协同与独立交叉复核</h2>
        <p className="text-xs text-[var(--text-muted)]">
          支持拓扑分层虚拟线程并行、显式上下游交接账本、硬性禁止自审（reviewer == assignee 拦截返回 409）与独立 reviewSessionId 交叉复核。
        </p>
      </div>

      {/* DAG 编排器 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-4 text-xs">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2 text-sm font-semibold">
            <GitMerge className="h-4 w-4 text-[var(--brand)]" />
            <span>编排并执行多员工协同计划</span>
          </div>
          <button
            type="button"
            onClick={handleAddSubtask}
            className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
          >
            <Plus className="h-3.5 w-3.5" />
            添加子任务节点
          </button>
        </div>

        <div className="grid grid-cols-1 gap-3 md:grid-cols-4">
          <input
            type="text"
            value={title}
            onChange={(e) => setTitle(e.target.value)}
            placeholder="协同总任务标题"
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          />
          <input
            type="text"
            value={objective}
            onChange={(e) => setObjective(e.target.value)}
            placeholder="整体业务目标"
            className="md:col-span-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
          />
          <select
            value={coordinatorId}
            onChange={(e) => setCoordinatorId(e.target.value)}
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
          >
            {employees.map((e) => (
              <option key={e.employee_id} value={e.employee_id}>
                协调人: {e.name}
              </option>
            ))}
          </select>
        </div>

        <div className="space-y-2.5">
          {subtasks.map((st, idx) => {
            const selfReview =
              st.reviewer_employee_id &&
              st.reviewer_employee_id !== NO_REVIEW_VALUE &&
              st.reviewer_employee_id === st.assignee_employee_id;
            return (
              <div
                key={idx}
                className={`rounded-xl border p-3 space-y-2 ${
                  selfReview
                    ? 'border-rose-500/50 bg-rose-500/5'
                    : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)]'
                }`}
              >
                <div className="grid grid-cols-1 gap-2 sm:grid-cols-6">
                  <input
                    type="text"
                    value={st.subtask_id}
                    onChange={(e) =>
                      setSubtasks((prev) =>
                        prev.map((x, i) =>
                          i === idx ? { ...x, subtask_id: e.target.value } : x,
                        ),
                      )
                    }
                    placeholder="节点 ID"
                    className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none"
                  />
                  <input
                    type="text"
                    value={st.title}
                    onChange={(e) =>
                      setSubtasks((prev) =>
                        prev.map((x, i) => (i === idx ? { ...x, title: e.target.value } : x)),
                      )
                    }
                    placeholder="子任务标题"
                    className="sm:col-span-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none"
                  />
                  <select
                    value={st.assignee_employee_id}
                    onChange={(e) =>
                      setSubtasks((prev) =>
                        prev.map((x, i) =>
                          i === idx ? { ...x, assignee_employee_id: e.target.value } : x,
                        ),
                      )
                    }
                    className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1.5 outline-none"
                  >
                    {employees.map((e) => (
                      <option key={e.employee_id} value={e.employee_id}>
                        执行: {e.name}
                      </option>
                    ))}
                  </select>
                  <select
                    value={st.reviewer_employee_id}
                    onChange={(e) =>
                      setSubtasks((prev) =>
                        prev.map((x, i) =>
                          i === idx ? { ...x, reviewer_employee_id: e.target.value } : x,
                        ),
                      )
                    }
                    className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1.5 outline-none"
                  >
                    <option value="">自动指派异人审校（默认）</option>
                    <option value={NO_REVIEW_VALUE}>跳过交叉复核</option>
                    {employees.map((e) => (
                      <option key={e.employee_id} value={e.employee_id}>
                        复核: {e.name}
                      </option>
                    ))}
                  </select>
                  <div className="flex gap-1.5">
                    <input
                      type="text"
                      value={st.depends_on}
                      onChange={(e) =>
                        setSubtasks((prev) =>
                          prev.map((x, i) =>
                            i === idx ? { ...x, depends_on: e.target.value } : x,
                          ),
                        )
                      }
                      placeholder="依赖 ID (逗号)"
                      className="font-mono-num min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1.5 outline-none"
                    />
                    <button
                      type="button"
                      onClick={() =>
                        setSubtasks((prev) => prev.filter((_, i) => i !== idx))
                      }
                      className="rounded p-1.5 text-[var(--text-muted)] hover:text-rose-600"
                    >
                      <Trash2 className="h-3.5 w-3.5" />
                    </button>
                  </div>
                </div>
                <input
                  type="text"
                  value={st.description}
                  onChange={(e) =>
                    setSubtasks((prev) =>
                      prev.map((x, i) =>
                        i === idx ? { ...x, description: e.target.value } : x,
                      ),
                    )
                  }
                  placeholder="子任务具体要求与交付物说明..."
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 outline-none"
                />
                {selfReview && (
                  <div className="flex items-center gap-1.5 text-[11px] font-medium text-rose-600">
                    <AlertTriangle className="h-3.5 w-3.5" />
                    禁止自审冲突：执行员工与复核员工不能为同一人（提交将被后端拒绝 409）
                  </div>
                )}
              </div>
            );
          })}
        </div>

        <div className="flex items-center justify-between">
          <span className="text-[11px] text-[var(--text-muted)]">
            {hasSelfReviewViolation
              ? '检测到自审配置，建议先修改复核人或留空由系统自动选择异人复核。'
              : 'DAG 无自审冲突，层内子任务将通过 JDK 21 虚拟线程并行调度。'}
          </span>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleExecuteDag()}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
          >
            <Play className="h-3.5 w-3.5" />
            {submitting ? '并行协同执行中...' : '发起 DAG 协同'}
          </button>
        </div>
      </section>

      {/* 任务列表与 DAG 详情 */}
      <div className="grid grid-cols-1 gap-6 lg:grid-cols-3">
        <section className="space-y-2.5">
          <h3 className="text-sm font-semibold">协同任务记录 ({tasks.length})</h3>
          {tasks.length === 0 ? (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 text-xs text-[var(--text-muted)]">
              暂无协同任务记录
            </div>
          ) : (
            tasks.map((t) => (
              <button
                key={t.task_id}
                type="button"
                onClick={() => setSelectedTaskId(t.task_id)}
                className={`w-full rounded-xl border p-3.5 text-left text-xs transition ${
                  activeTaskId === t.task_id
                    ? 'border-[var(--brand)] bg-[var(--brand-soft)]'
                    : 'border-[var(--border-subtle)] bg-[var(--bg-surface)]'
                }`}
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="truncate font-semibold">{t.title}</span>
                  <StatusBadge status={t.status} />
                </div>
                <div className="mt-1 text-[11px] text-[var(--text-muted)]">
                  子任务 {t.subtasks.length} 项 · 交接 {t.handoffs.length} 次 ·{' '}
                  {formatTime(t.created_at)}
                </div>
              </button>
            ))
          )}
        </section>

        <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 lg:col-span-2 text-xs space-y-4">
          {!taskDetail ? (
            <div className="py-10 text-center text-[var(--text-muted)]">
              选择左侧协同任务查看 DAG 子任务结果、交接账本与交叉审校历史
            </div>
          ) : (
            <>
              <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] pb-3">
                <div>
                  <div className="flex items-center gap-2">
                    <h3 className="text-base font-semibold">{taskDetail.title}</h3>
                    <StatusBadge status={taskDetail.status} />
                  </div>
                  <p className="mt-1 text-[var(--text-secondary)]">{taskDetail.objective}</p>
                </div>
              </div>

              {/* 子任务详情 */}
              <div className="space-y-3">
                <div className="font-semibold">子任务执行与独立交叉复核明细</div>
                {taskDetail.subtasks.map((s) => (
                  <div
                    key={s.subtask_id}
                    className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex items-center gap-2">
                        <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px]">
                          #{s.order_index} {s.subtask_id}
                        </span>
                        <span className="font-semibold">{s.title}</span>
                      </div>
                      <StatusBadge status={s.status} />
                    </div>
                    <div className="flex flex-wrap items-center gap-2 text-[11px] text-[var(--text-muted)]">
                      <span>执行人: {s.assignee_employee_id}</span>
                      <ArrowRight className="h-3 w-3" />
                      <span>独立审校人: {s.reviewer_employee_id || '-'}</span>
                      <span>· 审校轮次: {s.review_rounds}</span>
                      {s.depends_on.length > 0 && (
                        <span>· 依赖: [{s.depends_on.join(', ')}]</span>
                      )}
                    </div>
                    {s.output_summary && (
                      <div className="rounded-lg bg-[var(--bg-surface)] p-2.5">
                        <MarkdownView content={s.output_summary} />
                      </div>
                    )}
                    {s.latest_review && (
                      <div className="rounded-lg border border-emerald-500/25 bg-emerald-500/5 p-2.5 text-[11px]">
                        <div className="flex items-center justify-between font-semibold">
                          <span>
                            最新复核（Session: {s.latest_review.review_session_id}）
                          </span>
                          <StatusBadge status={s.latest_review.verdict} />
                        </div>
                        <div className="mt-1 text-[var(--text-secondary)]">
                          评分：{s.latest_review.score}/100 · {s.latest_review.comment}
                        </div>
                      </div>
                    )}
                  </div>
                ))}
              </div>

              {/* 交接与时间线 */}
              {taskDetail.timeline.length > 0 && (
                <div className="space-y-2">
                  <div className="font-semibold">协同事件时间线 ({taskDetail.timeline.length})</div>
                  <div className="max-h-52 space-y-1.5 overflow-y-auto">
                    {taskDetail.timeline.map((ev, i) => (
                      <div
                        key={i}
                        className="flex items-start justify-between gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2"
                      >
                        <div>
                          <span className="font-mono-num font-semibold text-[var(--brand)]">
                            [{ev.kind}]
                          </span>{' '}
                          <span className="font-medium">{ev.actor}</span>: {ev.summary}
                        </div>
                        <span className="font-mono-num shrink-0 text-[10px] text-[var(--text-muted)]">
                          {formatTime(ev.timestamp)}
                        </span>
                      </div>
                    ))}
                  </div>
                </div>
              )}

              {taskDetail.summary && (
                <div className="rounded-xl border border-[var(--brand)]/30 bg-[var(--brand-soft)] p-4">
                  <div className="mb-1.5 font-semibold text-[var(--brand)]">协同总总结</div>
                  <MarkdownView content={taskDetail.summary} />
                </div>
              )}
            </>
          )}
        </section>
      </div>

      {/* 独立交叉复核单次校验台 */}
      <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
        <div className="flex items-center gap-2 text-sm font-semibold">
          <ShieldCheck className="h-4 w-4 text-[var(--brand)]" />
          <span>独立交叉复核接口验证台 (/api/teams/review)</span>
        </div>
        <div className="grid grid-cols-1 gap-2.5 md:grid-cols-3">
          <select
            value={revAssignee}
            onChange={(e) => setRevAssignee(e.target.value)}
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
          >
            {employees.map((e) => (
              <option key={e.employee_id} value={e.employee_id}>
                产物作者: {e.name}
              </option>
            ))}
          </select>
          <select
            value={revReviewer}
            onChange={(e) => setRevReviewer(e.target.value)}
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
          >
            {employees.map((e) => (
              <option key={e.employee_id} value={e.employee_id}>
                审校员: {e.name}
              </option>
            ))}
          </select>
          <input
            type="text"
            value={revObjective}
            onChange={(e) => setRevObjective(e.target.value)}
            placeholder="审校目标"
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
          />
        </div>
        <textarea
          rows={2}
          value={revArtifact}
          onChange={(e) => setRevArtifact(e.target.value)}
          className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-2.5 outline-none"
        />
        <div className="flex items-center justify-between">
          <span className="text-[11px] text-[var(--text-muted)]">
            若产物作者与审校员相同，后端将硬性拒绝并返回 409 CONFLICT。
          </span>
          <button
            type="button"
            onClick={() => void handleDirectReview()}
            className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
          >
            执行交叉复核
          </button>
        </div>
        {reviewOutcome && (
          <pre className="whitespace-pre-wrap rounded-xl bg-[var(--bg-subtle)] p-3 font-mono-num">
            {reviewOutcome}
          </pre>
        )}
      </section>
    </div>
  );
}
