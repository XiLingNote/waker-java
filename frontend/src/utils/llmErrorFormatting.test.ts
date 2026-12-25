import { describe, expect, it } from 'vitest';
import { formatAguiExecutionError } from './llmErrorFormatting';

describe('formatAguiExecutionError', () => {
  it('formats LiteLLM Vertex AI high-demand unavailable errors with actionable Chinese guidance', () => {
    const raw =
      'OpenAI API error in streaming response: litellm.ServiceUnavailableError: Vertex_ai_betaException - UNAVAILABLE - This model is currently experiencing high demand. Spikes in demand are usually temporary. Please try again later.';
    const formatted = formatAguiExecutionError(raw);

    expect(formatted).toContain('当前模型服务高峰拥堵');
    expect(formatted).toContain('切换其他模型');
    expect(formatted).toContain(`原始错误：${raw}`);
  });

  it('formats upstream rate limit errors clearly', () => {
    const raw = 'OpenAI API error: RESOURCE_EXHAUSTED / Too Many Requests (HTTP 429)';
    const formatted = formatAguiExecutionError(raw);

    expect(formatted).toContain('速率或配额限制');
    expect(formatted).toContain(`原始错误：${raw}`);
  });

  it('formats Thread not found cross-account or deleted session errors with guidance', () => {
    const raw = 'Thread not found: thr-mxjxpt40-crl2ig';
    const formatted = formatAguiExecutionError(raw);

    expect(formatted).toContain('当前会话不存在或无访问权限');
    expect(formatted).toContain(`原始错误：${raw}`);
  });

  it('preserves default prefix formatting for generic errors', () => {
    expect(formatAguiExecutionError('tool execution failed')).toBe(
      '执行异常：tool execution failed',
    );
    expect(formatAguiExecutionError('network timeout', '侧边追问执行异常')).toBe(
      '侧边追问执行异常：network timeout',
    );
  });
});
