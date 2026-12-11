import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  BookOpen,
  Brain,
  Plug,
  Power,
  RefreshCw,
  Search,
  Trash2,
  Upload,
} from 'lucide-react';
import { wakerApi } from '../api/client';
import { MarkdownView } from '../components/MarkdownView';
import { StatusBadge, formatTime } from '../components/StatusBadge';
import { useToast } from '../components/ToastProvider';

export function CapabilitiesMemoryPage() {
  const { notify } = useToast();
  const queryClient = useQueryClient();

  const [tab, setTab] = useState<'skills' | 'mcp' | 'memory'>('skills');
  const [skillQuery, setSkillQuery] = useState('');
  const [selectedSkillDoc, setSelectedSkillDoc] = useState<{
    name: string;
    body_markdown: string;
  } | null>(null);

  const [memAgentName, setMemAgentName] = useState('default');
  const [memText, setMemText] = useState('');

  const { data: skills = [] } = useQuery({
    queryKey: ['skills'],
    queryFn: wakerApi.listSkills,
  });

  const { data: searchResults = [] } = useQuery({
    queryKey: ['skills-search', skillQuery.trim()],
    queryFn: () => wakerApi.searchSkills(skillQuery.trim()),
    enabled: tab === 'skills' && Boolean(skillQuery.trim()),
  });

  const { data: mcpServers = [] } = useQuery({
    queryKey: ['mcp-servers'],
    queryFn: wakerApi.listMcpServers,
    enabled: tab === 'mcp',
  });

  const { data: memories = [] } = useQuery({
    queryKey: ['global-memories', memAgentName],
    queryFn: () => wakerApi.listGlobalMemories(memAgentName),
    enabled: tab === 'memory',
  });

  const handleInstallZip = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    try {
      const res = await wakerApi.installSkillArchive(file);
      notify(`技能已安全校验并安装：${res.name}`);
      void queryClient.invalidateQueries({ queryKey: ['skills'] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '安装 Skill ZIP 失败', 'error');
    } finally {
      e.target.value = '';
    }
  };

  const handleAddMemory = async () => {
    if (!memText.trim()) return;
    try {
      await wakerApi.createGlobalMemory({
        agent_name: memAgentName.trim() || 'default',
        fact_text: memText.trim(),
      });
      setMemText('');
      notify('已录入长期记忆');
      void queryClient.invalidateQueries({ queryKey: ['global-memories', memAgentName] });
    } catch (err) {
      notify(err instanceof Error ? err.message : '新增记忆失败', 'error');
    }
  };

  const displayedSkills = skillQuery.trim()
    ? searchResults.map((r) => r.metadata)
    : skills;

  return (
    <div className="mx-auto max-w-7xl space-y-5 p-6">
      <div className="flex flex-wrap items-center gap-2 border-b border-[var(--border-subtle)] pb-3">
        <button
          type="button"
          onClick={() => setTab('skills')}
          className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
            tab === 'skills'
              ? 'bg-[var(--brand)] text-white'
              : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
          }`}
        >
          <BookOpen className="h-3.5 w-3.5" />
          Skills 渐进技能库 ({skills.length})
        </button>
        <button
          type="button"
          onClick={() => setTab('mcp')}
          className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
            tab === 'mcp'
              ? 'bg-[var(--brand)] text-white'
              : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
          }`}
        >
          <Plug className="h-3.5 w-3.5" />
          MCP 工具服务
        </button>
        <button
          type="button"
          onClick={() => setTab('memory')}
          className={`inline-flex items-center gap-1.5 rounded-lg px-3.5 py-2 text-xs font-medium ${
            tab === 'memory'
              ? 'bg-[var(--brand)] text-white'
              : 'border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--text-secondary)]'
          }`}
        >
          <Brain className="h-3.5 w-3.5" />
          DeerMem 长期记忆
        </button>
      </div>

      {tab === 'skills' && (
        <div className="space-y-4 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-2">
              <div className="relative">
                <Search className="absolute top-2.5 left-3 h-3.5 w-3.5 text-[var(--text-muted)]" />
                <input
                  type="text"
                  value={skillQuery}
                  onChange={(e) => setSkillQuery(e.target.value)}
                  placeholder="按意图搜索 Skill..."
                  className="w-64 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] py-2 pr-3 pl-8 outline-none focus:border-[var(--brand)]"
                />
              </div>
              <button
                type="button"
                onClick={() =>
                  void wakerApi.reloadSkills().then((r) => {
                    notify(`已重新扫描技能目录（共 ${r.total} 个）`);
                    void queryClient.invalidateQueries({ queryKey: ['skills'] });
                  })
                }
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-2 hover:bg-[var(--bg-subtle)]"
              >
                <RefreshCw className="h-3.5 w-3.5" />
                重载目录
              </button>
            </div>

            <label className="inline-flex cursor-pointer items-center gap-1.5 rounded-lg bg-[var(--brand)] px-3.5 py-2 font-medium text-white hover:bg-[var(--brand-hover)]">
              <Upload className="h-3.5 w-3.5" />
              安全安装 Skill ZIP (防 ZipSlip)
              <input
                type="file"
                accept=".zip"
                className="hidden"
                onChange={(e) => void handleInstallZip(e)}
              />
            </label>
          </div>

          <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
            <div className="space-y-2.5">
              {displayedSkills.length === 0 ? (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-6 text-center text-[var(--text-muted)]">
                  暂无匹配的 Skill
                </div>
              ) : (
                displayedSkills.map((sk) => (
                  <div
                    key={sk.name}
                    className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-2"
                  >
                    <div className="flex items-center justify-between gap-2">
                      <button
                        type="button"
                        onClick={() =>
                          void wakerApi
                            .describeSkill(sk.name)
                            .then((d) =>
                              setSelectedSkillDoc({
                                name: d.metadata.name,
                                body_markdown: d.body_markdown,
                              }),
                            )
                        }
                        className="font-mono-num text-sm font-semibold hover:text-[var(--brand)]"
                      >
                        {sk.name}
                      </button>
                      <div className="flex items-center gap-1.5">
                        <StatusBadge status={sk.enabled ? 'active' : 'disabled'} />
                        <button
                          type="button"
                          onClick={() =>
                            void wakerApi.toggleSkill(sk.name, !sk.enabled).then(() => {
                              notify(`技能 ${sk.name} 已${sk.enabled ? '停用' : '启用'}`);
                              void queryClient.invalidateQueries({ queryKey: ['skills'] });
                            })
                          }
                          className="rounded border border-[var(--border-subtle)] p-1 hover:bg-[var(--bg-subtle)]"
                          title={sk.enabled ? '停用' : '启用'}
                        >
                          <Power className="h-3.5 w-3.5" />
                        </button>
                        <button
                          type="button"
                          onClick={() =>
                            void wakerApi.uninstallSkill(sk.name).then(() => {
                              notify(`已卸载技能 ${sk.name}`);
                              void queryClient.invalidateQueries({ queryKey: ['skills'] });
                            })
                          }
                          className="rounded border border-[var(--border-subtle)] p-1 text-rose-600 hover:bg-rose-500/10"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                        </button>
                      </div>
                    </div>
                    <p className="text-[var(--text-secondary)]">{sk.description || '无描述'}</p>
                  </div>
                ))
              )}
            </div>

            <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5">
              {selectedSkillDoc ? (
                <div className="space-y-3">
                  <h3 className="font-mono-num text-sm font-semibold">
                    SKILL.md 正文：{selectedSkillDoc.name}
                  </h3>
                  <div className="max-h-96 overflow-y-auto rounded-xl bg-[var(--bg-canvas)] p-4">
                    <MarkdownView content={selectedSkillDoc.body_markdown} />
                  </div>
                </div>
              ) : (
                <div className="py-12 text-center text-[var(--text-muted)]">
                  点击左侧 Skill 名称按需加载完整 SKILL.md 说明书
                </div>
              )}
            </div>
          </div>
        </div>
      )}

      {tab === 'mcp' && (
        <div className="space-y-3 text-xs">
          {mcpServers.length === 0 ? (
            <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
              当前未配置外部 MCP Server（可在环境变量或 YAML 中配置 waker.runtime.mcp.servers）。
            </div>
          ) : (
            <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
              {mcpServers.map((s) => (
                <div
                  key={s.name}
                  className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-4 space-y-2"
                >
                  <div className="flex items-center justify-between">
                    <div className="flex items-center gap-2">
                      <span className="font-mono-num text-sm font-semibold">{s.name}</span>
                      <span className="rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px]">
                        {s.transport} · {s.scope}
                      </span>
                    </div>
                    <button
                      type="button"
                      onClick={() =>
                        void wakerApi
                          .checkMcpHealth(s.name)
                          .then((h) =>
                            notify(
                              `MCP ${h.server_name}: ${h.status} (发现工具 ${h.tool_count} 个)`,
                            ),
                          )
                          .catch((e: Error) => notify(e.message, 'error'))
                      }
                      className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-2.5 py-1 hover:bg-[var(--bg-subtle)]"
                    >
                      <Activity className="h-3.5 w-3.5" />
                      健康探测
                    </button>
                  </div>
                  {s.url && (
                    <div className="font-mono-num truncate text-[11px] text-[var(--text-muted)]">
                      {s.url}
                    </div>
                  )}
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {tab === 'memory' && (
        <div className="space-y-4 text-xs">
          <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-5 space-y-3">
            <h3 className="text-sm font-semibold">DeerMem 全局 / 员工长期记忆管理</h3>
            <div className="flex flex-wrap gap-2">
              <input
                type="text"
                value={memAgentName}
                onChange={(e) => setMemAgentName(e.target.value)}
                placeholder="作用域 (default 或 employeeId)"
                className="font-mono-num w-48 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none"
              />
              <input
                type="text"
                value={memText}
                onChange={(e) => setMemText(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') void handleAddMemory();
                }}
                placeholder="写入新的高价值长期记忆事实..."
                className="min-w-64 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 outline-none focus:border-[var(--brand)]"
              />
              <button
                type="button"
                onClick={() => void handleAddMemory()}
                className="rounded-lg bg-[var(--brand)] px-4 py-2 font-medium text-white hover:bg-[var(--brand-hover)]"
              >
                保存记忆
              </button>
            </div>
          </div>

          <div className="space-y-2">
            {memories.length === 0 ? (
              <div className="rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-8 text-center text-[var(--text-muted)]">
                作用域 &ldquo;{memAgentName}&rdquo; 暂无长期记忆条目
              </div>
            ) : (
              memories.map((m) => (
                <div
                  key={m.id}
                  className="flex items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-4 py-3"
                >
                  <div className="min-w-0 flex-1">
                    <div className="text-sm">{m.fact_text}</div>
                    <div className="font-mono-num mt-1 text-[10px] text-[var(--text-muted)]">
                      confidence={m.confidence?.toFixed(2) ?? '-'} · half_life=
                      {m.half_life_days ?? 30}d · {formatTime(m.created_at)}
                    </div>
                  </div>
                  <button
                    type="button"
                    onClick={() =>
                      void wakerApi.deleteGlobalMemory(m.id).then(() => {
                        notify('记忆条目已删除');
                        void queryClient.invalidateQueries({
                          queryKey: ['global-memories', memAgentName],
                        });
                      })
                    }
                    className="rounded p-1.5 text-[var(--text-muted)] hover:bg-rose-500/10 hover:text-rose-600"
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                  </button>
                </div>
              ))
            )}
          </div>
        </div>
      )}
    </div>
  );
}
