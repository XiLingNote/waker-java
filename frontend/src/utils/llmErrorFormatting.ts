const HIGH_DEMAND_PATTERNS = [
  'serviceunavailableerror',
  'service_unavailable',
  'service unavailable',
  'currently experiencing high demand',
  'high demand',
  'temporarily unavailable',
  'server is overloaded',
  'model is overloaded',
  'overloaded_error',
  '502 bad gateway',
  '503 service unavailable',
  '504 gateway',
  'gateway timeout',
  'badgatewayerror',
  '- unavailable -',
];

const RATE_LIMIT_PATTERNS = [
  'resource_exhausted',
  'resource exhausted',
  'rate_limit_exceeded',
  'rate limit exceeded',
  'ratelimiterror',
  'too many requests',
  'status 429',
  'http 429',
];

function isTransientHighDemandError(lower: string): boolean {
  if (HIGH_DEMAND_PATTERNS.some((marker) => lower.includes(marker))) {
    return true;
  }
  return (
    lower.includes('unavailable') &&
    (lower.includes('vertex_ai') ||
      lower.includes('litellm.') ||
      lower.includes('try again later') ||
      lower.includes('503'))
  );
}

function isRateLimitError(lower: string): boolean {
  return RATE_LIMIT_PATTERNS.some((marker) => lower.includes(marker));
}

/**
 * Formats AG-UI execution errors with actionable Chinese hints for transient upstream overload / rate limits
 * while preserving the original diagnostic message.
 */
export function formatAguiExecutionError(
  rawError: string,
  prefix = '执行异常',
): string {
  const trimmed = rawError.trim();
  const lower = trimmed.toLowerCase();

  if (isTransientHighDemandError(lower)) {
    return (
      '当前模型服务高峰拥堵（系统已自动重试但上游仍暂时不可用），请稍后重试或切换其他模型。\n' +
      `原始错误：${trimmed}`
    );
  }

  if (isRateLimitError(lower)) {
    return (
      '当前模型触发上游速率或配额限制，请稍后重试或切换其他模型。\n' +
      `原始错误：${trimmed}`
    );
  }

  if (lower.includes('thread not found')) {
    return (
      '当前会话不存在或无访问权限（可能属于其他登录账号或已被删除），请新建对话后重试。\n' +
      `原始错误：${trimmed}`
    );
  }

  return `${prefix}：${trimmed}`;
}
