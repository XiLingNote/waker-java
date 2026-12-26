const STATUS_MAP: Record<string, { label: string; tone: string }> = {
  active: {
    label: '运行中',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  completed: {
    label: '已完成',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  approved: {
    label: '已批准',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  acknowledged: {
    label: '已读确认',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  delivered: {
    label: '已投递',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  sent: {
    label: '已发送',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  summarized: {
    label: '已合并汇总',
    tone: 'bg-indigo-500/12 text-indigo-700 dark:text-indigo-300 border-indigo-500/25',
  },
  connected: {
    label: '已连接',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  trigger: {
    label: '已触发',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  up: {
    label: '健康',
    tone: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 border-emerald-500/25',
  },
  running: {
    label: '执行中',
    tone: 'bg-sky-500/12 text-sky-700 dark:text-sky-300 border-sky-500/25',
  },
  pending: {
    label: '待处理',
    tone: 'bg-amber-500/12 text-amber-700 dark:text-amber-300 border-amber-500/25',
  },
  approval_required: {
    label: '等待审批',
    tone: 'bg-amber-500/12 text-amber-700 dark:text-amber-300 border-amber-500/25',
  },
  changes_requested: {
    label: '打回修改',
    tone: 'bg-amber-500/12 text-amber-700 dark:text-amber-300 border-amber-500/25',
  },
  paused: {
    label: '已暂停',
    tone: 'bg-amber-500/12 text-amber-700 dark:text-amber-300 border-amber-500/25',
  },
  deferred: {
    label: '已延后',
    tone: 'bg-amber-500/12 text-amber-700 dark:text-amber-300 border-amber-500/25',
  },
  budget_exceeded: {
    label: '预算已满',
    tone: 'bg-orange-500/12 text-orange-700 dark:text-orange-300 border-orange-500/25',
  },
  archived: {
    label: '已归档',
    tone: 'bg-slate-500/12 text-slate-600 dark:text-slate-300 border-slate-500/25',
  },
  skip: {
    label: '已跳过',
    tone: 'bg-slate-500/12 text-slate-600 dark:text-slate-300 border-slate-500/25',
  },
  disabled: {
    label: '已停用',
    tone: 'bg-rose-500/12 text-rose-700 dark:text-rose-300 border-rose-500/25',
  },
  rejected: {
    label: '已拒绝',
    tone: 'bg-rose-500/12 text-rose-700 dark:text-rose-300 border-rose-500/25',
  },
  failed: {
    label: '失败',
    tone: 'bg-rose-500/12 text-rose-700 dark:text-rose-300 border-rose-500/25',
  },
  dead_letter: {
    label: '死信',
    tone: 'bg-rose-600/15 text-rose-800 dark:text-rose-200 border-rose-600/35',
  },
  error: {
    label: '评估异常',
    tone: 'bg-rose-500/12 text-rose-700 dark:text-rose-300 border-rose-500/25',
  },
  expired: {
    label: '已过期',
    tone: 'bg-rose-500/12 text-rose-700 dark:text-rose-300 border-rose-500/25',
  },
  critical: {
    label: '高危 Critical',
    tone: 'bg-rose-500/12 text-rose-700 dark:text-rose-300 border-rose-500/25',
  },
  high: {
    label: '高风险 High',
    tone: 'bg-amber-500/12 text-amber-700 dark:text-amber-300 border-amber-500/25',
  },
  medium: {
    label: '中风险 Medium',
    tone: 'bg-sky-500/12 text-sky-700 dark:text-sky-300 border-sky-500/25',
  },
  low: {
    label: '低风险 Low',
    tone: 'bg-slate-500/10 text-slate-600 dark:text-slate-300 border-slate-500/20',
  },
};

export function StatusBadge({ status, label }: { status?: string | null; label?: string }) {
  const key = String(status ?? '').toLowerCase();
  const cfg = STATUS_MAP[key] ?? {
    label: status || '-',
    tone: 'bg-slate-500/10 text-slate-600 dark:text-slate-300 border-slate-500/20',
  };
  return (
    <span
      className={`inline-flex items-center rounded-full border px-2 py-0.5 text-[11px] font-medium whitespace-nowrap ${cfg.tone}`}
    >
      {label ?? cfg.label}
    </span>
  );
}

export function formatTime(iso?: string | null): string {
  if (!iso) return '-';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return d.toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });
}

export function relativeTime(iso?: string | null): string {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '';
  const diffSec = Math.floor((Date.now() - d.getTime()) / 1000);
  if (diffSec < 60) return '刚刚';
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)} 分钟前`;
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)} 小时前`;
  return `${Math.floor(diffSec / 86400)} 天前`;
}

export function formatBytes(bytes?: number | null): string {
  const n = Number(bytes ?? 0);
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / (1024 * 1024)).toFixed(2)} MB`;
}
