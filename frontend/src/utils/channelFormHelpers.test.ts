import { describe, expect, it } from 'vitest';
import type { ChannelCredentialField, ChannelProviderItem } from '../types/waker';
import {
  MASKED_SECRET_VALUE,
  buildInitialChannelFormValues,
  extractChannelDiagnostics,
  getChannelPlatformMeta,
  getProviderConnectionBadge,
  getProviderRunBadge,
  hasChannelFormChanges,
  isMaskedSecretValue,
  prepareChannelFormSubmission,
} from './channelFormHelpers';

const FEISHU_FIELDS: ChannelCredentialField[] = [
  {
    name: 'app_id',
    label: 'App ID',
    type: 'text',
    required: true,
    placeholder: 'cli_xxxxxxxxxxxx',
  },
  {
    name: 'app_secret',
    label: 'App Secret',
    type: 'password',
    required: true,
    placeholder: '飞书应用密钥',
  },
  {
    name: 'allowed_users',
    label: '允许用户',
    type: 'text',
    required: false,
    placeholder: 'ou_alice,ou_bob',
  },
];

describe('channelFormHelpers', () => {
  it('builds initial form values from provider metadata and preserves masked secrets', () => {
    const provider: ChannelProviderItem = {
      provider: 'feishu',
      display_name: 'Feishu / Lark',
      credential_fields: FEISHU_FIELDS,
      credential_values: {
        app_id: 'cli_abc123',
        app_secret: MASKED_SECRET_VALUE,
      },
    };

    const initial = buildInitialChannelFormValues(provider);
    expect(initial).toEqual({
      app_id: 'cli_abc123',
      app_secret: MASKED_SECRET_VALUE,
      allowed_users: '',
    });
    expect(isMaskedSecretValue(initial.app_secret)).toBe(true);
    expect(isMaskedSecretValue('real-secret')).toBe(false);
    expect(buildInitialChannelFormValues(null)).toEqual({});
  });

  it('trims values, keeps masked secrets, and detects missing required fields', () => {
    const valid = prepareChannelFormSubmission(FEISHU_FIELDS, {
      app_id: '  cli_abc123  ',
      app_secret: ' ******** ',
      allowed_users: '  ou_alice,ou_bob  ',
    });

    expect(valid.missingRequired).toEqual([]);
    expect(valid.payload).toEqual({
      app_id: 'cli_abc123',
      app_secret: MASKED_SECRET_VALUE,
      allowed_users: 'ou_alice,ou_bob',
    });

    const invalid = prepareChannelFormSubmission(FEISHU_FIELDS, {
      app_id: '   ',
      app_secret: '',
      allowed_users: '',
    });

    expect(invalid.missingRequired.map((f) => f.name)).toEqual(['app_id', 'app_secret']);
    expect(invalid.payload).toEqual({
      app_id: '',
      app_secret: '',
      allowed_users: '',
    });
  });

  it('detects form changes after trimming', () => {
    const initial = { app_id: 'cli_1', app_secret: MASKED_SECRET_VALUE, allowed_users: '' };
    expect(
      hasChannelFormChanges(
        FEISHU_FIELDS,
        { app_id: ' cli_1 ', app_secret: MASKED_SECRET_VALUE, allowed_users: '  ' },
        initial,
      ),
    ).toBe(false);
    expect(
      hasChannelFormChanges(
        FEISHU_FIELDS,
        { app_id: 'cli_2', app_secret: MASKED_SECRET_VALUE, allowed_users: '' },
        initial,
      ),
    ).toBe(true);
  });

  it('returns localized platform metadata and status badges', () => {
    expect(getChannelPlatformMeta('dingtalk').title).toBe('钉钉 (DingTalk)');
    expect(getChannelPlatformMeta('feishu').title).toBe('飞书 (Feishu / Lark)');
    expect(getChannelPlatformMeta('wechat').title).toBe('微信 (WeChat)');
    expect(getChannelPlatformMeta('slack', 'Slack').title).toBe('Slack');

    expect(getProviderRunBadge({ provider: 'feishu', running: true, configured: true })).toEqual({
      status: 'active',
      label: '运行中',
    });
    expect(getProviderRunBadge({ provider: 'feishu', running: false, configured: true })).toEqual({
      status: 'paused',
      label: '已配置未运行',
    });
    expect(getProviderRunBadge({ provider: 'feishu', running: false, configured: false })).toEqual({
      status: 'disabled',
      label: '未配置',
    });

    expect(getProviderConnectionBadge('connected')).toEqual({
      status: 'connected',
      label: '已绑定',
    });
    expect(getProviderConnectionBadge('disconnected')).toEqual({
      status: 'paused',
      label: '连接已断开',
    });
    expect(getProviderConnectionBadge('not_connected')).toEqual({
      status: 'archived',
      label: '未绑定',
    });
  });

  it('extracts structured channel diagnostics from map, array, and flat payloads', () => {
    const fromMap = extractChannelDiagnostics({
      enabled: true,
      channels: {
        dingtalk: { running: true, connected: true, mode: 'stream' },
        feishu: { running: false, connected: false, last_error: 'invalid app_secret' },
      },
    });
    expect(fromMap).toHaveLength(2);
    expect(fromMap[0]).toMatchObject({
      name: 'dingtalk',
      running: true,
      connected: true,
      lastError: null,
      extraSummary: [{ key: 'mode', value: 'stream' }],
    });
    expect(fromMap[1]).toMatchObject({
      name: 'feishu',
      running: false,
      connected: false,
      lastError: 'invalid app_secret',
    });

    const fromArray = extractChannelDiagnostics({
      channels: [{ provider: 'wechat', running: true, status: 'polling' }],
    });
    expect(fromArray).toEqual([
      {
        name: 'wechat',
        running: true,
        connected: undefined,
        status: 'polling',
        lastError: null,
        extraSummary: [],
      },
    ]);

    expect(extractChannelDiagnostics(null)).toEqual([]);
  });
});
