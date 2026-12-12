import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  MessageSquare,
  Plus,
  Power,
  Save,
  ShieldAlert,
  Trash2,
  UserCheck,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { StatusBadge } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';
import type { DigitalEmployee } from '../types/waker';

const TOOL_OPTIONS = ['filesystem', 'shell', 'web', 'knowledge', 'memory'];
const INTERRUPT_PRESETS = ['shell', 'bash', 'write_file', 'edit_file', 'delete_file', 'memory_save'];

interface EmployeesPageProps {
  onChatWithEmployee: (employeeId: string) => void;
}

export function EmployeesPage({ onChatWithEmployee }: EmployeesPageProps) {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [selectedId, setSelectedId] = useState('');
  const [creating, setCreating] = useState(false);

  // 新建员工表单
  const [newId, setNewId] = useState('');
  const [newName, setNewName] = useState('');
  const [newRole, setNewRole] = useState('');
  const [newDept, setNewDept] = useState('');
  const [newPrompt, setNewPrompt] = useState('');
  const [newTools, setNewTools] = useState<string[]>(['knowledge', 'memory']);
  const [newInterrupt, setNewInterrupt] = useState<string[]>(['shell']);

  // 编辑当前员工缓冲
  const [editDraft, setEditDraft] = useState<Partial<DigitalEmployee> | null>(null);

  const { data: employees = [] } = useQuery({
    queryKey: ['employees'],
    queryFn: () => wakerApi.listEmployees(),
  });

  const { data: skills = [] } = useQuery({
    queryKey: ['skills'],
    queryFn: wakerApi.listSkills,
  });

  const { data: modelsData } = useQuery({
    queryKey: ['models'],
    queryFn: wakerApi.listModels,
  });

  const activeEmp =
    employees.find((e) => e.employee_id === selectedId) ?? employees[0] ?? null;

  const currentView = activeEmp
    ? {
        ...activeEmp,
        ...(editDraft && editDraft.employee_id === activeEmp.employee_id ? editDraft : {}),
      }
    : null;

  const toggleItem = (list: string[], item: string) =>
    list.includes(item) ? list.filter((x) => x !== item) : [...list, item];

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!newId.trim() || !newName.trim()) {
      notify('请填写员工 ID 与显示名称', 'error');
      return;
    }
    try {
      const created = await wakerApi.createEmployee({
        employee_id: newId.trim(),
        name: newName.trim(),
        role: newRole.trim() || 'Enterprise Digital Employee',
        department: newDept.trim(),
        system_prompt: newPrompt.trim(),
        allowed_tools: newTools,
        interrupt_on: newInterrupt,
      });
      setCreating(false);
      setNewId('');
      setNewName('');
      setNewRole('');
      setNewDept('');
      setNewPrompt('');
      setSelectedId(created.employee_id);
      notify(`数字员工已创建并同步至 AG-UI 路由：${created.agui_endpoint}`);
      void queryClient.invalidateQueries({ queryKey: ['employees'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建员工失败', 'error');
    }
  };

  const handleSaveEdit = async () => {
    if (!currentView || !editDraft) return;
    try {
      await wakerApi.updateEmployee(currentView.employee_id, {
        name: currentView.name,
        role: currentView.role,
        department: currentView.department,
        model: currentView.model ? currentView.model.trim() : '',
        max_steps: currentView.max_steps,
        system_prompt: currentView.system_prompt,
        allowed_tools: currentView.allowed_tools,
        skills: currentView.skills,
        interrupt_on: currentView.interrupt_on,
      });
      setEditDraft(null);
      notify('员工配置已更新并自动刷新 Agent 实例缓存');
      void queryClient.invalidateQueries({ queryKey: ['employees'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '更新失败', 'error');
    }
  };

  const handleToggleEnabled = async (emp: DigitalEmployee) => {
    try {
      if (emp.enabled) {
        await wakerApi.disableEmployee(emp.employee_id);
        notify(`已停用数字员工 ${emp.name}`);
      } else {
        await wakerApi.enableEmployee(emp.employee_id);
        notify(`已启用数字员工 ${emp.name}`);
      }
      void queryClient.invalidateQueries({ queryKey: ['employees'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '状态切换失败', 'error');
    }
  };

  const handleDelete = async (emp: DigitalEmployee) => {
    try {
      await wakerApi.deleteEmployee(emp.employee_id);
      setSelectedId('');
      setEditDraft(null);
      notify(`已删除数字员工：${emp.name}`);
      void queryClient.invalidateQueries({ queryKey: ['employees'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '删除失败', 'error');
    }
  };

  return (
    <div className="mx-auto max-w-7xl space-y-5 p-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-base font-semibold">数字员工名录与全生命周期管理</h2>
          <p className="text-xs text-[var(--text-muted)]">
            每次创建、修改策略或启停均实时联动 AgentScope HarnessAgent 缓存驱逐与 AG-UI 端点同步。
          </p>
        </div>
        <button
          type="button"
          onClick={() => setCreating((v) => !v)}
          className="inline-flex items-center gap-1.5 rounded-xl bg-[var(--brand)] px-4 py-2 text-xs font-medium text-white hover:bg-[var(--brand-hover)]"
        >
          <Plus className="h-3.5 w-3.5" />
          {creating ? '收起新建表单' : '入职新数字员工'}
        </button>
      </div>

      {creating && (
        <form
          onSubmit={(e) => void handleCreate(e)}
          className="rounded-2xl border border-[var(--brand)]/35 bg-[var(--bg-surface)] p-5 space-y-3 text-xs"
        >
          <h3 className="text-sm font-semibold">配置新数字员工岗位</h3>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-4">
            <input
              type="text"
              required
              value={newId}
              onChange={(e) => setNewId(e.target.value)}
              placeholder="员工 ID (如 finops-auditor)"
              className="font-mono-num rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
            <input
              type="text"
              required
              value={newName}
              onChange={(e) => setNewName(e.target.value)}
              placeholder="显示名称 (如 财务对账专员)"
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
            <input
              type="text"
              value={newRole}
              onChange={(e) => setNewRole(e.target.value)}
              placeholder="岗位角色描述"
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
            <input
              type="text"
              value={newDept}
              onChange={(e) => setNewDept(e.target.value)}
              placeholder="所属部门（可选）"
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
            />
          </div>
          <textarea
            rows={3}
            value={newPrompt}
            onChange={(e) => setNewPrompt(e.target.value)}
            placeholder="System Prompt 人设与执行边界..."
            className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 outline-none focus:border-[var(--brand)]"
          />
          <div className="flex flex-wrap items-center gap-4">
            <div className="flex flex-wrap items-center gap-2">
              <span className="font-semibold text-[var(--text-secondary)]">授权工具域:</span>
              {TOOL_OPTIONS.map((t) => (
                <label key={t} className="inline-flex items-center gap-1">
                  <input
                    type="checkbox"
                    checked={newTools.includes(t)}
                    onChange={() => setNewTools(toggleItem(newTools, t))}
                  />
                  <span className="font-mono-num">{t}</span>
                </label>
              ))}
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <span className="font-semibold text-[var(--text-secondary)]">HITL 审批拦截:</span>
              {INTERRUPT_PRESETS.map((t) => (
                <label key={t} className="inline-flex items-center gap-1">
                  <input
                    type="checkbox"
                    checked={newInterrupt.includes(t)}
                    onChange={() => setNewInterrupt(toggleItem(newInterrupt, t))}
                  />
                  <span className="font-mono-num">{t}</span>
                </label>
              ))}
            </div>
          </div>
          <div className="flex justify-end">
            <button
              type="submit"
              className="rounded-lg bg-[var(--brand)] px-5 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
            >
              确认创建并同步 AG-UI
            </button>
          </div>
        </form>
      )}

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-3">
        {/* 左侧员工花名册 */}
        <section className="space-y-2.5">
          {employees.map((emp) => {
            const selected = currentView?.employee_id === emp.employee_id;
            return (
              <button
                key={emp.employee_id}
                type="button"
                onClick={() => {
                  setSelectedId(emp.employee_id);
                  setEditDraft(null);
                }}
                className={`w-full rounded-2xl border p-4 text-left transition ${
                  selected
                    ? 'border-[var(--brand)] bg-[var(--brand-soft)]'
                    : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] hover:border-[var(--border-strong)]'
                }`}
              >
                <div className="flex items-start justify-between gap-2">
                  <div className="flex items-center gap-2.5">
                    <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl bg-[var(--brand)] text-sm font-bold text-white">
                      {emp.name.slice(0, 1).toUpperCase()}
                    </div>
                    <div className="min-w-0">
                      <div className="flex items-center gap-1.5">
                        <span className="truncate text-sm font-semibold">{emp.name}</span>
                        {emp.is_default && (
                          <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
                            默认
                          </span>
                        )}
                      </div>
                      <div className="font-mono-num truncate text-[11px] text-[var(--text-muted)]">
                        {emp.employee_id} · {emp.employee_no || '-'}
                      </div>
                    </div>
                  </div>
                  <StatusBadge status={emp.status} />
                </div>
                <p className="mt-2 line-clamp-2 text-xs text-[var(--text-secondary)]">
                  {emp.role}
                </p>
              </button>
            );
          })}
        </section>

        {/* 右侧工牌档案与策略编辑 */}
        <section className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 lg:col-span-2">
          {!currentView ? (
            <div className="py-12 text-center text-xs text-[var(--text-muted)]">
              请选择左侧数字员工查看或调整配置
            </div>
          ) : (
            <div className="space-y-5 text-xs">
              <div className="flex flex-wrap items-start justify-between gap-3 border-b border-[var(--border-subtle)] pb-4">
                <div>
                  <div className="flex flex-wrap items-center gap-2">
                    <UserCheck className="h-4 w-4 text-[var(--brand)]" />
                    <h3 className="text-base font-semibold">{currentView.name}</h3>
                    <code className="font-mono-num rounded bg-[var(--bg-subtle)] px-2 py-0.5 text-[11px]">
                      {currentView.agui_endpoint}
                    </code>
                    <StatusBadge status={currentView.status} />
                  </div>
                  <p className="mt-1 text-[var(--text-secondary)]">{currentView.role}</p>
                </div>

                <div className="flex flex-wrap items-center gap-2">
                  <button
                    type="button"
                    disabled={!currentView.enabled}
                    onClick={() => onChatWithEmployee(currentView.employee_id)}
                    className="inline-flex items-center gap-1 rounded-lg bg-[var(--brand)] px-3 py-1.5 font-medium text-white hover:bg-[var(--brand-hover)] disabled:opacity-40"
                  >
                    <MessageSquare className="h-3.5 w-3.5" />
                    直接对话
                  </button>
                  <button
                    type="button"
                    onClick={() => void handleToggleEnabled(currentView)}
                    className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 hover:bg-[var(--bg-subtle)]"
                  >
                    <Power className="h-3.5 w-3.5" />
                    {currentView.enabled ? '停用' : '启用'}
                  </button>
                  {!currentView.is_default && (
                    <button
                      type="button"
                      onClick={() => void handleDelete(currentView)}
                      className="inline-flex items-center gap-1 rounded-lg border border-rose-500/35 px-3 py-1.5 text-rose-600 hover:bg-rose-500/10"
                    >
                      <Trash2 className="h-3.5 w-3.5" />
                      删除
                    </button>
                  )}
                </div>
              </div>

              {/* 基本参数 */}
              <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
                <div>
                  <label className="mb-1 block text-[var(--text-muted)]">员工名称</label>
                  <input
                    type="text"
                    value={currentView.name}
                    onChange={(e) =>
                      setEditDraft({ ...currentView, name: e.target.value })
                    }
                    className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                  />
                </div>
                <div>
                  <label className="mb-1 block text-[var(--text-muted)]">指定模型（留空使用系统默认）</label>
                  <select
                    value={currentView.model || ''}
                    onChange={(e) =>
                      setEditDraft({ ...currentView, model: e.target.value || null })
                    }
                    className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                  >
                    <option value="">跟随默认 ({modelsData?.default_model || 'default'})</option>
                    {(modelsData?.models ?? []).map((m) => (
                      <option key={m.name} value={m.name}>
                        {m.name}
                      </option>
                    ))}
                  </select>
                </div>
                <div>
                  <label className="mb-1 block text-[var(--text-muted)]">Max Steps (1-100)</label>
                  <input
                    type="number"
                    min={1}
                    max={100}
                    value={currentView.max_steps}
                    onChange={(e) =>
                      setEditDraft({
                        ...currentView,
                        max_steps: Number(e.target.value) || 12,
                      })
                    }
                    className="font-mono-num w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                  />
                </div>
              </div>

              <div>
                <label className="mb-1 block text-[var(--text-muted)]">岗位角色与部门</label>
                <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                  <input
                    type="text"
                    value={currentView.role}
                    onChange={(e) =>
                      setEditDraft({ ...currentView, role: e.target.value })
                    }
                    className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                  />
                  <input
                    type="text"
                    value={currentView.department || ''}
                    onChange={(e) =>
                      setEditDraft({ ...currentView, department: e.target.value })
                    }
                    placeholder="所属部门"
                    className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 outline-none focus:border-[var(--brand)]"
                  />
                </div>
              </div>

              <div>
                <label className="mb-1 block text-[var(--text-muted)]">System Prompt / 人设规范</label>
                <textarea
                  rows={4}
                  value={currentView.system_prompt}
                  onChange={(e) =>
                    setEditDraft({ ...currentView, system_prompt: e.target.value })
                  }
                  className="w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 outline-none focus:border-[var(--brand)]"
                />
              </div>

              {/* 工具权限 & Skills & HITL */}
              <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2">
                  <div className="font-semibold">授权工具域 (allowed_tools)</div>
                  <div className="flex flex-wrap gap-2">
                    {TOOL_OPTIONS.map((t) => (
                      <label key={t} className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1">
                        <input
                          type="checkbox"
                          checked={currentView.allowed_tools.includes(t)}
                          onChange={() =>
                            setEditDraft({
                              ...currentView,
                              allowed_tools: toggleItem(currentView.allowed_tools, t),
                            })
                          }
                        />
                        <span className="font-mono-num">{t}</span>
                      </label>
                    ))}
                  </div>
                </div>

                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2">
                  <div className="flex items-center gap-1.5 font-semibold">
                    <ShieldAlert className="h-3.5 w-3.5 text-amber-500" />
                    <span>HITL 拦截清单 (interrupt_on)</span>
                  </div>
                  <div className="flex flex-wrap gap-2">
                    {INTERRUPT_PRESETS.map((t) => (
                      <label key={t} className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1">
                        <input
                          type="checkbox"
                          checked={currentView.interrupt_on.includes(t)}
                          onChange={() =>
                            setEditDraft({
                              ...currentView,
                              interrupt_on: toggleItem(currentView.interrupt_on, t),
                            })
                          }
                        />
                        <span className="font-mono-num">{t}</span>
                      </label>
                    ))}
                  </div>
                </div>
              </div>

              {skills.length > 0 && (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3.5 space-y-2">
                  <div className="font-semibold">挂载岗位技能 (skills)</div>
                  <div className="flex flex-wrap gap-2">
                    {skills.map((sk) => (
                      <label key={sk.name} className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1">
                        <input
                          type="checkbox"
                          checked={currentView.skills.includes(sk.name)}
                          onChange={() =>
                            setEditDraft({
                              ...currentView,
                              skills: toggleItem(currentView.skills, sk.name),
                            })
                          }
                        />
                        <span className="font-mono-num">{sk.name}</span>
                      </label>
                    ))}
                  </div>
                </div>
              )}

              {editDraft && (
                <div className="flex justify-end gap-2 pt-2">
                  <button
                    type="button"
                    onClick={() => setEditDraft(null)}
                    className="rounded-lg border border-[var(--border-subtle)] px-4 py-2 hover:bg-[var(--bg-subtle)]"
                  >
                    取消修改
                  </button>
                  <button
                    type="button"
                    onClick={() => void handleSaveEdit()}
                    className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
                  >
                    <Save className="h-3.5 w-3.5" />
                    保存配置并刷新运行时
                  </button>
                </div>
              )}
            </div>
          )}
        </section>
      </div>
    </div>
  );
}
