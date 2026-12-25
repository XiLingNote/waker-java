import { useState } from 'react';
import { KeyRound, ShieldCheck, UserPlus } from 'lucide-react';
import { wakerApi } from '../api/client';
import type { SetupStatus } from '../types/waker';
import { useToast } from './ToastProvider';

interface AuthModalProps {
  open: boolean;
  setupStatus?: SetupStatus;
  onAuthenticated: () => void;
}

export function AuthModal({ open, setupStatus, onAuthenticated }: AuthModalProps) {
  const { notify } = useToast();
  const needsSetup = Boolean(setupStatus?.needs_setup);
  const allowRegistration = Boolean(setupStatus?.allow_registration);
  const bootstrapTokenRequired = Boolean(setupStatus?.bootstrap_token_required);

  const [mode, setMode] = useState<'login' | 'register' | 'pat'>('login');
  const [username, setUsername] = useState('');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [bootstrapToken, setBootstrapToken] = useState('');
  const [patToken, setPatToken] = useState('');
  const [submitting, setSubmitting] = useState(false);

  if (!open) return null;

  const effectiveMode = needsSetup ? 'initialize' : mode;

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (submitting) return;
    setSubmitting(true);
    try {
      if (effectiveMode === 'initialize') {
        await wakerApi.initializeAdmin({
          username: username.trim(),
          email: email.trim() || undefined,
          password,
          bootstrap_token: bootstrapToken.trim() || undefined,
        });
        notify('管理员账号初始化成功并已登录');
      } else if (effectiveMode === 'register') {
        await wakerApi.registerUser({
          username: username.trim(),
          email: email.trim() || undefined,
          password,
        });
        notify('注册成功并已自动登录');
      } else if (effectiveMode === 'pat') {
        await wakerApi.loginWithPat(patToken.trim());
        notify('PAT 令牌校验成功');
      } else {
        await wakerApi.loginLocal({
          username: username.trim(),
          password,
        });
        notify('登录成功');
      }
      setPassword('');
      setPatToken('');
      onAuthenticated();
    } catch (err) {
      notify(err instanceof Error ? err.message : '认证失败', 'error');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/50 p-4 backdrop-blur-xs">
      <div className="w-full max-w-md rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-6 shadow-2xl">
        <div className="flex items-center gap-2.5">
          <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-[var(--brand)] text-sm font-bold text-white">
            W
          </div>
          <div>
            <h2 className="text-base font-semibold">
              {needsSetup ? '初始化 Waker 管理员账号' : 'Waker Java 控制台登录'}
            </h2>
            <p className="text-xs text-[var(--text-muted)]">
              {needsSetup
                ? '首次启动需设置系统首个管理员账号（密码至少 8 位）'
                : '使用本地账号或个人访问令牌（PAT）访问企业控制台'}
            </p>
          </div>
        </div>

        {!needsSetup && (
          <div className="mt-4 flex gap-1.5 rounded-xl bg-[var(--bg-subtle)] p-1 text-xs">
            <button
              type="button"
              onClick={() => setMode('login')}
              className={`flex-1 rounded-lg py-1.5 font-medium transition ${
                mode === 'login'
                  ? 'bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-xs'
                  : 'text-[var(--text-muted)]'
              }`}
            >
              账号密码
            </button>
            <button
              type="button"
              onClick={() => setMode('pat')}
              className={`flex-1 rounded-lg py-1.5 font-medium transition ${
                mode === 'pat'
                  ? 'bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-xs'
                  : 'text-[var(--text-muted)]'
              }`}
            >
              PAT 令牌
            </button>
            {allowRegistration && (
              <button
                type="button"
                onClick={() => setMode('register')}
                className={`flex-1 rounded-lg py-1.5 font-medium transition ${
                  mode === 'register'
                    ? 'bg-[var(--bg-surface)] text-[var(--text-primary)] shadow-xs'
                    : 'text-[var(--text-muted)]'
                }`}
              >
                注册账号
              </button>
            )}
          </div>
        )}

        <form onSubmit={(e) => void handleSubmit(e)} className="mt-4 space-y-3">
          {effectiveMode === 'pat' ? (
            <div>
              <label className="mb-1 block text-xs font-medium text-[var(--text-secondary)]">
                Personal Access Token (wkp_...)
              </label>
              <input
                type="password"
                required
                value={patToken}
                onChange={(e) => setPatToken(e.target.value)}
                placeholder="输入 wkp_ 开头的个人访问令牌"
                className="font-mono-num w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-sm outline-none focus:border-[var(--brand)]"
              />
            </div>
          ) : (
            <>
              <div>
                <label className="mb-1 block text-xs font-medium text-[var(--text-secondary)]">
                  用户名
                </label>
                <input
                  type="text"
                  required
                  value={username}
                  onChange={(e) => setUsername(e.target.value)}
                  placeholder="例如：admin"
                  className="w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-sm outline-none focus:border-[var(--brand)]"
                />
              </div>
              {(effectiveMode === 'initialize' || effectiveMode === 'register') && (
                <div>
                  <label className="mb-1 block text-xs font-medium text-[var(--text-secondary)]">
                    邮箱（可选）
                  </label>
                  <input
                    type="email"
                    value={email}
                    onChange={(e) => setEmail(e.target.value)}
                    placeholder="admin@example.com"
                    className="w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-sm outline-none focus:border-[var(--brand)]"
                  />
                </div>
              )}
              <div>
                <label className="mb-1 block text-xs font-medium text-[var(--text-secondary)]">
                  密码 {effectiveMode !== 'login' ? '（至少 8 位）' : ''}
                </label>
                <input
                  type="password"
                  required
                  minLength={effectiveMode === 'login' ? 1 : 8}
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  placeholder="••••••••"
                  className="w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-sm outline-none focus:border-[var(--brand)]"
                />
              </div>
              {effectiveMode === 'initialize' && bootstrapTokenRequired && (
                <div>
                  <label className="mb-1 block text-xs font-medium text-[var(--text-secondary)]">
                    初始化引导令牌（AUTH_BOOTSTRAP_TOKEN）
                  </label>
                  <input
                    type="password"
                    required
                    value={bootstrapToken}
                    onChange={(e) => setBootstrapToken(e.target.value)}
                    placeholder="输入服务端 .env 中配置的引导令牌"
                    className="font-mono-num w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-sm outline-none focus:border-[var(--brand)]"
                  />
                </div>
              )}
            </>
          )}

          <button
            type="submit"
            disabled={submitting}
            className="mt-2 flex w-full items-center justify-center gap-2 rounded-xl bg-[var(--brand)] py-2.5 text-xs font-medium text-white transition hover:bg-[var(--brand-hover)] disabled:opacity-50"
          >
            {effectiveMode === 'initialize' ? (
              <ShieldCheck className="h-4 w-4" />
            ) : effectiveMode === 'register' ? (
              <UserPlus className="h-4 w-4" />
            ) : (
              <KeyRound className="h-4 w-4" />
            )}
            <span>
              {submitting
                ? '正在提交...'
                : effectiveMode === 'initialize'
                  ? '完成初始化并进入工作台'
                  : effectiveMode === 'register'
                    ? '注册并登录'
                    : '登录控制台'}
            </span>
          </button>
        </form>
      </div>
    </div>
  );
}
