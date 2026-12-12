import { describe, expect, it } from 'vitest';
import { isShareExpired } from '../components/ThreadShareModal';
import {
  buildPublicShareUrl,
  buildSharedArtifactUrl,
  extractPublicShareToken,
} from './PublicSharePage';
import { computeUtf8ByteLength, evaluateInstructionsQuota } from './WorkspacePage';

describe('PublicSharePage routing & URL helpers', () => {
  it('extracts share token from /share/<token>, /shares/<token>, and ?share=<token>', () => {
    expect(extractPublicShareToken('/share/abc_123-XYZ', '')).toBe('abc_123-XYZ');
    expect(extractPublicShareToken('/shares/tok%20encoded/', '')).toBe('tok encoded');
    expect(extractPublicShareToken('/', '?share=query_tok_99')).toBe('query_tok_99');
    expect(extractPublicShareToken('/share/path_wins', '?share=query_second')).toBe('path_wins');
    expect(extractPublicShareToken('/', '')).toBeNull();
    expect(extractPublicShareToken('/dashboard', '?tab=overview')).toBeNull();
  });

  it('builds accessible public share URLs and encoded shared artifact URLs', () => {
    expect(buildPublicShareUrl('https://waker.example.com/', 'tok_123')).toBe(
      'https://waker.example.com/?share=tok_123',
    );
    expect(buildSharedArtifactUrl('tok_123', 'outputs/分析 报告.md', false)).toBe(
      '/api/shares/tok_123/artifacts/outputs/%E5%88%86%E6%9E%90%20%E6%8A%A5%E5%91%8A.md',
    );
    expect(buildSharedArtifactUrl('tok_123', '/outputs/data.json', true)).toBe(
      '/api/shares/tok_123/artifacts/outputs/data.json?download=true',
    );
  });

  it('checks share expiration timestamps safely', () => {
    const now = Date.parse('2026-12-12T12:00:00Z');
    expect(isShareExpired('2026-12-12T11:59:59Z', now)).toBe(true);
    expect(isShareExpired('2026-12-13T00:00:00Z', now)).toBe(false);
    expect(isShareExpired('', now)).toBe(false);
    expect(isShareExpired('invalid-date', now)).toBe(false);
  });
});

describe('WorkspacePage instructions UTF-8 quota evaluation', () => {
  it('computes UTF-8 bytes accurately for ASCII and CJK characters', () => {
    expect(computeUtf8ByteLength('hello')).toBe(5);
    expect(computeUtf8ByteLength('中文')).toBe(6);
  });

  it('classifies ok, warning (>=85%), and exceeded (>100%) states', () => {
    expect(evaluateInstructionsQuota('a'.repeat(50), 100)).toMatchObject({
      usedBytes: 50,
      maxBytes: 100,
      level: 'ok',
    });
    expect(evaluateInstructionsQuota('a'.repeat(85), 100)).toMatchObject({
      usedBytes: 85,
      maxBytes: 100,
      level: 'warning',
    });
    expect(evaluateInstructionsQuota('a'.repeat(101), 100)).toMatchObject({
      usedBytes: 101,
      maxBytes: 100,
      level: 'exceeded',
    });
  });
});
