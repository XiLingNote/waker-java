import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  BellRing,
  Check,
  Clock,
  MessageSquare,
  Pause,
  Play,
  Plus,
  Radio,
  RefreshCw,
  Send,
  Trash2,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { StatusBadge, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';

interface ProactiveSignalsPageProps {
  onWakeDigestSession: (opts: {
    sessionId: string;
    employeeId: string;
    title: string;
    summaryMarkdown: string;
  }) => void;
}

export function ProactiveSignalsPage({ onWakeDigestSession }: ProactiveSignalsPageProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [tab, setTab] = useState<'digests' | 'sources' | 'scheduler'>('digests');
  const [filterProjectId, setFilterProjectId] = useState('');

  // 新建信号源表单
  const [srcName, setSrcName] = useState('');
  const [srcType, setSrcType] = useState<'rss' | 'git' | 'web_diff' | 'webhook'>('rss');
  const [srcUrl, setSrcUrl] = useState('');
  const [srcProjectId, setSrcProjectId] = useState('');
  const [srcEmpId, setSrcEmpId] = useState('research-analyst');
  const [srcCron, setSrcCron] = useState('0 */30 * * * *');
  const [srcSecret, setSrcSecret] = useState('');
  const [pollingId, setPollingId] = useState('');

  // 新建定时任务表单
  const [taskName, setTaskName] = useState('');
  const [taskType, setTaskType] = useState<'cron' | 'once'>('cron');
  const [taskCron, setTaskCron] = useState('0 0 9 * * *');
  const [taskPrompt, setTaskPrompt] = useState('');
  const [taskStopCond, setTaskStopCond] = useState('');
  const [cronPreview, setCronPreview] = useState<string[]>([]);
  const [selectedTaskId, setSelectedTaskId] = useState('');

  const { data: projects = [] } = useQuery({
    queryKey: ['projects', 'active'],
    queryFn: () => wakerApi.listProjects('active'),
  });

  const { data: employees = [] } = useQuery({
    queryKey: ['employees', 'enabled'],
    queryFn: () => wakerApi.listEmployees({ enabled: true }),
  });

  const { data: digests = [] } = useQuery({
    queryKey: ['digests', filterProjectId],
    queryFn: () =>
      wakerApi.listDigests({ project_id: filterProjectId || undefined, limit: 40 }),
    refetchInterval: 15_000,
  });

  const { data: sources = [] } = useQuery({
    queryKey: ['signal-sources', filterProjectId],
    queryFn: () => wakerApi.listSignalSources(filterProjectId || undefined),
    enabled: tab === 'sources',
  });

  const { data: events = [] } = useQuery({
    queryKey: ['signal-events'],
    queryFn: () => wakerApi.listSignalEvents({ limit: 50 }),
    enabled: tab === 'sources',
  });

  const { data: tasks = [] } = useQuery({
    queryKey: ['scheduled-tasks'],
    queryFn: wakerApi.listScheduledTasks,
    enabled: tab === 'scheduler',
  });

  const activeTaskId = selectedTaskId || tasks[0]?.id || '';
  const { data: taskRuns = [] } = useQuery({
    queryKey: ['scheduled-task-runs', activeTaskId],
    queryFn: () => wakerApi.listScheduledTaskRuns(activeTaskId),
    enabled: tab === 'scheduler' && Boolean(activeTaskId),
  });

  const handleCreateSource = async () => {
    const pid = srcProjectId || projects[0]?.id;
    if (!pid) {
      notify('请先在「项目工作区」创建一个项目后再挂载信号源', 'error');
      return;
    }
    if (!srcName.trim()) {
      notify('请填写信号源名称', 'error');
      return;
    }
    try {
      await wakerApi.createSignalSource({
        project_id: pid,
        employee_id: srcEmpId,
        name: srcName.trim(),
        source_type: srcType,
        endpoint_url: srcUrl.trim(),
        cron_expr: srcCron.trim() || undefined,
        config: srcType === 'webhook' && srcSecret.trim() ? { secret: srcSecret.trim() } : {},
      });
      setSrcName('');
      setSrcUrl('');
      setSrcSecret('');
      notify('信号源已创建');
      void queryClient.invalidateQueries({ queryKey: ['signal-sources'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建信号源失败', 'error');
    }
  };

  const handlePollSource = async (sourceId: string) => {
    setPollingId(sourceId);
    try {
      const res = await wakerApi.pollSignalSource(sourceId);
      notify(
        `轮询完成：抓取 ${res.fetched_count} 条，新增 ${res.new_count}，去重 ${res.deduplicated_count}，触发简报 ${res.triggered_count}`,
      );
      void queryClient.invalidateQueries({ queryKey: ['signal-events'] });
      void queryClient.invalidateQueries({ queryKey: ['digests'] });
      void queryClient.invalidateQueries({ queryKey: ['signal-sources'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '轮询失败', 'error');
    } finally {
      setPollingId('');
    }
  };

  const handlePreviewCron = async () => {
    try {
      const res = await wakerApi.previewCron(taskCron.trim());
      setCronPreview(res.next_runs ?? []);
    } catch (err) {
      notify(err instanceof Error ? err.message : 'Cron 解析失败', 'error');
    }
  };

  const handleCreateTask = async () => {
    if (!taskName.trim() || !taskPrompt.trim()) {
      notify('请填写任务名称与执行提示词', 'error');
      return;
    }
    try {
      const created = await wakerApi.createScheduledTask({
        name: taskName.trim(),
        schedule_type: taskType,
        cron_expression: taskCron.trim(),
        prompt: taskPrompt.trim(),
        stop_condition: taskStopCond.trim() || undefined,
      });
      setTaskName('');
      setTaskPrompt('');
      setTaskStopCond('');
      setSelectedTaskId(created.id);
      notify(`定时任务已创建：${created.name}`);
      void queryClient.invalidateQueries({ queryKey: ['scheduled-tasks'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建定时任务失败', 'error');
    }
  };

  return (
    <div className="mx-auto max-w-7xl space-y-5 p-6">
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-[var(--border-subtle)] pb-3">
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={() => setTab('digests')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'digests'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
            }`}
          >
            <BellRing className="h-3.5 w-3.5" />
            主动简报 ({digests.length})
          </button>
          <button
            type="button"
            onClick={() => setTab('sources')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'sources'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
            }`}
          >
            <Radio className="h-3.5 w-3.5" />
            信号源与 RelevanceGate
          </button>
          <button
            type="button"
            onClick={() => setTab('scheduler')}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
              tab === 'scheduler'
                ? 'bg-[var(--brand)] text-white'
                : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
            }`}
          >
            <Clock className="h-3.5 w-3.5" />
            定时调度器
          </button>
        </div>

        {tab !== 'scheduler' && (
          <select
            value={filterProjectId}
            onChange={(e) => setFilterProjectId(e.target.value)}
            className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-1.5 text-xs outline-none"
          >
            <option value="">全部项目</option>
            {projects.map((p) => (
              <option key={p.id} value={p.id}>
                {p.name}
              </option>
            ))}
          </select>
        )}
      </div>

      {tab === 'digests' && (
        <div className="space-y-4">
          {digests.length === 0 ? (
            <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-10 text-center text-xs text-[var(--text-muted)]">
              暂无主动简报。可在「信号源与 RelevanceGate」标签页接入 RSS/Git/Webhook 信号源并触发轮询。
            </div>
          ) : (
            digests.map((d) => (
              <article
                key={d.id}
                className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3"
              >
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div>
                    <div className="flex flex-wrap items-center gap-2">
                      <h3 className="text-sm font-semibold">{d.title}</h3>
                      <StatusBadge status={d.delivery_status} />
                      <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-2 py-0.5 text-[11px] text-[var(--text-muted)]">
                        {d.employee_id} · urgency={d.urgency}
                      </span>
                    </div>
                    <div className="font-mono-num mt-1 text-[11px] text-[var(--text-muted)]">
                      session: {d.session_id} · {formatTime(d.created_at)}
                    </div>
                  </div>

                  <div className="flex flex-wrap gap-2 text-xs">
                    <button
                      type="button"
                      onClick={() =>
                        onWakeDigestSession({
                          sessionId: d.session_id,
                          employeeId: d.employee_id,
                          title: d.title,
                          summaryMarkdown: d.summary_markdown,
                        })
                      }
                      className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)]"
                    >
                      <MessageSquare className="h-3.5 w-3.5" />
                      在同 Session 唤醒对话
                    </button>
                    <button
                      type="button"
                      onClick={() =>
                        void wakerApi
                          .dispatchDigestsToIm(d.id)
                          .then(() => {
                            notify('已触发 IM 推送');
                            void queryClient.invalidateQueries({ queryKey: ['digests'] });
                          })
                          .catch((e: Error) => notify(e.message, 'error'))
                      }
                      className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                    >
                      <Send className="h-3.5 w-3.5" />
                      推送 IM
                    </button>
                    {d.delivery_status !== 'acknowledged' && (
                      <button
                        type="button"
                        onClick={() =>
                          void wakerApi.ackDigest(d.id).then(() => {
                            notify('已标记已读确认');
                            void queryClient.invalidateQueries({ queryKey: ['digests'] });
                          })
                        }
                        className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                      >
                        <Check className="h-3.5 w-3.5" />
                        已读确认
                      </button>
                    )}
                  </div>
                </div>
                <div className="rounded-xl bg-[var(--bg-canvas)] p-4">
                  <MarkdownView content={d.summary_markdown} />
                </div>
              </article>
            ))
          )}
        </div>
      )}

      {tab === 'sources' && (
        <div className="space-y-6">
          {/* 创建信号源 */}
          <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
            <h3 className="text-sm font-semibold">
              新增信号感知源（支持 0-Token Content-Hash 去重 + SSRF 防护 + RelevanceGate 价值打分）
            </h3>
            <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3 lg:grid-cols-6">
              <input
                type="text"
                value={srcName}
                onChange={(e) => setSrcName(e.target.value)}
                placeholder="信号源名称"
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <select
                value={srcType}
                onChange={(e) =>
                  setSrcType(e.target.value as 'rss' | 'git' | 'web_diff' | 'webhook')
                }
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              >
                <option value="rss">RSS / Atom</option>
                <option value="git">Git Releases/Commits</option>
                <option value="web_diff">Web 页面 Diff</option>
                <option value="webhook">签名 Webhook</option>
              </select>
              <select
                value={srcProjectId || projects[0]?.id || ''}
                onChange={(e) => setSrcProjectId(e.target.value)}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              >
                {projects.length === 0 ? (
                  <option value="">请先创建项目</option>
                ) : (
                  projects.map((p) => (
                    <option key={p.id} value={p.id}>
                      项目: {p.name}
                    </option>
                  ))
                )}
              </select>
              <select
                value={srcEmpId}
                onChange={(e) => setSrcEmpId(e.target.value)}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              >
                {employees.map((e) => (
                  <option key={e.employee_id} value={e.employee_id}>
                    值守: {e.name}
                  </option>
                ))}
              </select>
              <input
                type="text"
                value={srcUrl}
                onChange={(e) => setSrcUrl(e.target.value)}
                placeholder={srcType === 'webhook' ? 'webhook://auto (可留空)' : 'https://... 公网地址'}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <input
                type="text"
                value={srcCron}
                onChange={(e) => setSrcCron(e.target.value)}
                placeholder="Cron 表达式 (6段)"
                className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
            </div>
            {srcType === 'webhook' && (
              <input
                type="password"
                value={srcSecret}
                onChange={(e) => setSrcSecret(e.target.value)}
                placeholder="Webhook HMAC-SHA256 签名密钥（匿名调用必填）"
                className="w-full max-w-md rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              />
            )}
            <button
              type="button"
              onClick={() => void handleCreateSource()}
              className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
            >
              <Plus className="h-3.5 w-3.5" />
              添加信号源
            </button>
          </section>

          <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
            {/* 信号源列表 */}
            <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
              <h3 className="text-sm font-semibold">已注册信号源 ({sources.length})</h3>
              {sources.length === 0 ? (
                <div className="text-[var(--text-muted)]">暂无信号源</div>
              ) : (
                sources.map((s) => (
                  <div
                    key={s.id}
                    className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2"
                  >
                    <div className="flex items-center justify-between gap-2">
                      <div className="flex items-center gap-2">
                        <span className="font-semibold">{s.name}</span>
                        <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px]">
                          {s.source_type}
                        </span>
                        <StatusBadge status={s.enabled ? 'active' : 'disabled'} />
                      </div>
                      <div className="flex items-center gap-1.5">
                        <button
                          type="button"
                          disabled={pollingId === s.id}
                          onClick={() => void handlePollSource(s.id)}
                          className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-2.5 py-1 text-white hover:bg-[var(--brand-hover)] disabled:opacity-50"
                        >
                          <RefreshCw
                            className={`h-3 w-3 ${pollingId === s.id ? 'animate-spin' : ''}`}
                          />
                          立即轮询
                        </button>
                        <button
                          type="button"
                          onClick={() =>
                            void wakerApi.deleteSignalSource(s.id).then(() => {
                              notify('信号源已删除');
                              void queryClient.invalidateQueries({ queryKey: ['signal-sources'] });
                            })
                          }
                          className="rounded p-1 text-[var(--text-muted)] hover:text-rose-600"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                        </button>
                      </div>
                    </div>
                    <div className="font-mono-num truncate text-[11px] text-[var(--text-muted)]">
                      {s.endpoint_url} · 员工: {s.employee_id} · 上次轮询: {formatTime(s.last_polled_at)}
                    </div>
                    {s.source_type === 'webhook' && (
                      <div className="font-mono-num text-[10px] text-[var(--brand)]">
                        Webhook Ingress: POST /api/signals/webhook/{s.id}
                      </div>
                    )}
                  </div>
                ))
              )}
            </section>

            {/* 信号事件与 RelevanceGate 决策 */}
            <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
              <h3 className="text-sm font-semibold">信号事件流水 ({events.length})</h3>
              {events.length === 0 ? (
                <div className="text-[var(--text-muted)]">暂无采集到的信号事件</div>
              ) : (
                <div className="max-h-96 space-y-2 overflow-y-auto">
                  {events.map((ev) => (
                    <div
                      key={ev.id}
                      className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="line-clamp-1 font-semibold">{ev.title || ev.id}</span>
                        <StatusBadge status={ev.gate_decision} />
                      </div>
                      <div className="mt-1 text-[11px] text-[var(--text-secondary)]">
                        相关性评分：
                        <span className="font-mono-num font-semibold">
                          {ev.relevance_score ?? '-'}
                        </span>{' '}
                        · {ev.gate_reason || '-'}
                      </div>
                      <div className="font-mono-num mt-0.5 text-[10px] text-[var(--text-muted)]">
                        hash: {ev.content_hash.slice(0, 14)} · {formatTime(ev.created_at)}
                      </div>
                    </div>
                  ))}
                </div>
              )}
            </section>
          </div>
        </div>
      )}

      {tab === 'scheduler' && (
        <div className="space-y-6">
          <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3 text-xs">
            <h3 className="text-sm font-semibold">创建定时巡检任务（支持 [STOP_SCHEDULE] 自动终止与 Outbox 防重投）</h3>
            <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-4">
              <input
                type="text"
                value={taskName}
                onChange={(e) => setTaskName(e.target.value)}
                placeholder="任务名称（如：每日晨会健康巡检）"
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <select
                value={taskType}
                onChange={(e) => setTaskType(e.target.value as 'cron' | 'once')}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              >
                <option value="cron">Cron 周期调度</option>
                <option value="once">Once 单次延迟</option>
              </select>
              <div className="flex gap-1.5">
                <input
                  type="text"
                  value={taskCron}
                  onChange={(e) => setTaskCron(e.target.value)}
                  placeholder="0 0 9 * * *"
                  className="font-mono-num flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
                />
                <button
                  type="button"
                  onClick={() => void handlePreviewCron()}
                  className="rounded-lg border border-[var(--border-subtle)] px-2.5 hover:bg-[var(--bg-subtle)]"
                >
                  预览
                </button>
              </div>
              <input
                type="text"
                value={taskStopCond}
                onChange={(e) => setTaskStopCond(e.target.value)}
                placeholder="自动终止条件（可选）"
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              />
            </div>
            <textarea
              rows={2}
              value={taskPrompt}
              onChange={(e) => setTaskPrompt(e.target.value)}
              placeholder="调度触发时下发给数字员工的执行提示词..."
              className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 outline-none focus:border-[var(--brand)]"
            />
            {cronPreview.length > 0 && (
              <div className="rounded-lg bg-[var(--bg-subtle)] p-2.5 font-mono-num text-[11px]">
                未来 5 次执行窗口：{cronPreview.map((t) => formatTime(t)).join('  |  ')}
              </div>
            )}
            <button
              type="button"
              onClick={() => void handleCreateTask()}
              className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
            >
              <Plus className="h-3.5 w-3.5" />
              创建定时任务
            </button>
          </section>

          <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
            <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-2.5 text-xs">
              <h3 className="text-sm font-semibold">任务列表 ({tasks.length})</h3>
              {tasks.map((t) => (
                <div
                  key={t.id}
                  onClick={() => setSelectedTaskId(t.id)}
                  className={`cursor-pointer rounded-xl border p-3.5 transition ${
                    activeTaskId === t.id
                      ? 'border-[var(--brand)] bg-[var(--brand-soft)]'
                      : 'border-[var(--border-subtle)] bg-[var(--bg-canvas)]'
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className="font-semibold">{t.name}</span>
                    <StatusBadge status={t.status} />
                  </div>
                  <div className="font-mono-num mt-1 text-[11px] text-[var(--text-muted)]">
                    {t.schedule_type} · {t.cron_expression} · 下次: {formatTime(t.next_run_at)}
                  </div>
                  <div className="mt-2 flex gap-2">
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        void wakerApi.triggerScheduledTask(t.id).then(() => {
                          notify('已手动触发一次运行');
                          void queryClient.invalidateQueries({
                            queryKey: ['scheduled-task-runs', t.id],
                          });
                        });
                      }}
                      className="inline-flex items-center gap-1 rounded bg-[var(--brand)] px-2.5 py-1 text-white"
                    >
                      <Play className="h-3 w-3" />
                      立即运行
                    </button>
                    {t.status === 'active' ? (
                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          void wakerApi.pauseScheduledTask(t.id).then(() => {
                            notify('任务已暂停');
                            void queryClient.invalidateQueries({ queryKey: ['scheduled-tasks'] });
                          });
                        }}
                        className="inline-flex items-center gap-1 rounded border border-[var(--border-subtle)] px-2.5 py-1"
                      >
                        <Pause className="h-3 w-3" />
                        暂停
                      </button>
                    ) : (
                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          void wakerApi.resumeScheduledTask(t.id).then(() => {
                            notify('任务已恢复');
                            void queryClient.invalidateQueries({ queryKey: ['scheduled-tasks'] });
                          });
                        }}
                        className="rounded border border-[var(--border-subtle)] px-2.5 py-1"
                      >
                        恢复
                      </button>
                    )}
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        void wakerApi.deleteScheduledTask(t.id).then(() => {
                          notify('任务已删除');
                          void queryClient.invalidateQueries({ queryKey: ['scheduled-tasks'] });
                        });
                      }}
                      className="rounded border border-rose-500/30 px-2 py-1 text-rose-600"
                    >
                      删除
                    </button>
                  </div>
                </div>
              ))}
            </section>

            <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-2.5 text-xs">
              <h3 className="text-sm font-semibold">最近执行流水 ({taskRuns.length})</h3>
              {taskRuns.length === 0 ? (
                <div className="text-[var(--text-muted)]">选择任务查看执行历史</div>
              ) : (
                taskRuns.map((r) => (
                  <div
                    key={r.id}
                    className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3"
                  >
                    <div className="flex items-center justify-between">
                      <span className="font-mono-num font-semibold">{r.trigger_type}</span>
                      <div className="flex items-center gap-1.5">
                        {r.stop_triggered && <StatusBadge status="stopped" label="触发 STOP_SCHEDULE" />}
                        <StatusBadge status={r.status} />
                      </div>
                    </div>
                    <p className="mt-1.5 text-[var(--text-secondary)]">
                      {r.output_summary || r.error_message || '-'}
                    </p>
                    <div className="mt-1 text-[10px] text-[var(--text-muted)]">
                      {formatTime(r.started_at)}
                    </div>
                  </div>
                ))
              )}
            </section>
          </div>
        </div>
      )}
    </div>
  );
}
