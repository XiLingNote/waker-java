import { describe, expect, it } from 'vitest';
import {
  detectArtifactKind,
  getArtifactDisplayName,
  isEditableArtifactKind,
  resolvePromotePayload,
} from './ArtifactInspectorPane';

describe('ArtifactInspectorPane helpers', () => {
  it('detects artifact render kind from extension and mime type', () => {
    expect(detectArtifactKind('outputs/report.md')).toBe('markdown');
    expect(detectArtifactKind('outputs/page.html')).toBe('html');
    expect(detectArtifactKind('outputs/chart.png')).toBe('image');
    expect(detectArtifactKind('outputs/diagram', 'image/svg+xml')).toBe('image');
    expect(detectArtifactKind('outputs/metrics.json')).toBe('json');
    expect(detectArtifactKind('outputs/data.csv')).toBe('table');
    expect(detectArtifactKind('outputs/data.tsv')).toBe('table');
    expect(detectArtifactKind('outputs/export', 'text/csv')).toBe('table');
    expect(detectArtifactKind('outputs/script.py')).toBe('code');
    expect(detectArtifactKind('uploads/notes.txt')).toBe('text');
    expect(detectArtifactKind('outputs/report.pdf', 'application/pdf')).toBe('binary');

    expect(isEditableArtifactKind('markdown')).toBe(true);
    expect(isEditableArtifactKind('html')).toBe(true);
    expect(isEditableArtifactKind('table')).toBe(true);
    expect(isEditableArtifactKind('code')).toBe(true);
    expect(isEditableArtifactKind('json')).toBe(true);
    expect(isEditableArtifactKind('image')).toBe(false);
    expect(isEditableArtifactKind('binary')).toBe(false);
  });

  it('normalizes outputs and uploads paths for /from-thread promotion', () => {
    expect(resolvePromotePayload('thr-1', 'outputs/sub/report.md')).toEqual({
      thread_id: 'thr-1',
      kind: 'artifact',
      path: 'sub/report.md',
    });
    expect(resolvePromotePayload('thr-1', 'uploads/raw/data.csv')).toEqual({
      thread_id: 'thr-1',
      kind: 'upload',
      path: 'raw/data.csv',
    });
    expect(resolvePromotePayload('thr-1', '/mnt/user-data/outputs/summary.md')).toEqual({
      thread_id: 'thr-1',
      kind: 'artifact',
      path: 'summary.md',
    });
    expect(resolvePromotePayload('thr-1', 'plain.md')).toEqual({
      thread_id: 'thr-1',
      kind: 'artifact',
      path: 'plain.md',
    });
  });

  it('resolves display name with filename -> name -> path fallback', () => {
    expect(
      getArtifactDisplayName({
        path: 'outputs/a.md',
        filename: 'a.md',
        size: 12,
        url: '/api/threads/t/artifacts/outputs/a.md',
      }),
    ).toBe('a.md');
    expect(
      getArtifactDisplayName({
        path: 'outputs/b.md',
        name: 'b.md',
        size: 12,
        url: '/api/threads/t/artifacts/outputs/b.md',
      }),
    ).toBe('b.md');
    expect(
      getArtifactDisplayName({
        path: 'outputs/nested/c.py',
        size: 12,
        url: '/api/threads/t/artifacts/outputs/nested/c.py',
      }),
    ).toBe('c.py');
  });
});
