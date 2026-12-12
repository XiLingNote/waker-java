import { describe, expect, it } from 'vitest';
import {
  buildTablePageSlice,
  detectDelimiterFromPath,
  parseDelimitedTable,
} from './delimitedTable';

describe('delimitedTable CSV/TSV parser and pagination helpers', () => {
  it('parses RFC 4180 CSV with quotes, escaped quotes, embedded newlines, and UTF-8 BOM', () => {
    const csv =
      '\uFEFFname,notes,score\r\n"Alice, Jr.","Line 1\n""Quoted"" line 2",98.5\r\nBob,Simple text,85\r\n';
    const parsed = parseDelimitedTable(csv, ',');

    expect(parsed.totalRowCount).toBe(3);
    expect(parsed.columnCount).toBe(3);
    expect(parsed.columnsTruncated).toBe(false);
    expect(parsed.rowsTruncated).toBe(false);
    expect(parsed.unevenRows).toBe(false);
    expect(parsed.rows).toEqual([
      ['name', 'notes', 'score'],
      ['Alice, Jr.', 'Line 1\n"Quoted" line 2', '98.5'],
      ['Bob', 'Simple text', '85'],
    ]);
  });

  it('parses TSV and detects delimiter from path or mime type', () => {
    expect(detectDelimiterFromPath('outputs/metrics.tsv')).toBe('\t');
    expect(detectDelimiterFromPath('outputs/metrics', 'text/tab-separated-values')).toBe('\t');
    expect(detectDelimiterFromPath('outputs/metrics.csv')).toBe(',');

    const tsv = 'metric\tvalue\tunit\nlatency\t42\tms\nqps\t1200\treq/s\n';
    const parsed = parseDelimitedTable(tsv, '\t');
    expect(parsed.rows).toEqual([
      ['metric', 'value', 'unit'],
      ['latency', '42', 'ms'],
      ['qps', '1200', 'req/s'],
    ]);
  });

  it('clamps wide columns, detects uneven rows, and tracks row truncation', () => {
    const wideHeader = Array.from({ length: 60 }, (_, i) => `c${i + 1}`).join(',');
    const unevenRow = 'v1,v2';
    const content = `${wideHeader}\n${unevenRow}\n${wideHeader}\n${wideHeader}\n`;
    const parsed = parseDelimitedTable(content, ',', { maxColumns: 50, maxRows: 3 });

    expect(parsed.columnCount).toBe(60);
    expect(parsed.displayedColumnCount).toBe(50);
    expect(parsed.columnsTruncated).toBe(true);
    expect(parsed.unevenRows).toBe(true);
    expect(parsed.totalRowCount).toBe(4);
    expect(parsed.rows).toHaveLength(3);
    expect(parsed.rowsTruncated).toBe(true);
  });

  it('supports header toggle and page slicing accurately', () => {
    const lines = ['colA,colB', ...Array.from({ length: 12 }, (_, i) => `a${i + 1},b${i + 1}`)];
    const parsed = parseDelimitedTable(lines.join('\n'), ',');

    const withHeaderP0 = buildTablePageSlice(parsed, true, 0, 5);
    expect(withHeaderP0.headers).toEqual(['colA', 'colB']);
    expect(withHeaderP0.totalDataRows).toBe(12);
    expect(withHeaderP0.totalPages).toBe(3);
    expect(withHeaderP0.pageRows).toHaveLength(5);
    expect(withHeaderP0.pageRows[0]).toEqual(['a1', 'b1']);

    const withHeaderP2 = buildTablePageSlice(parsed, true, 2, 5);
    expect(withHeaderP2.startIndex).toBe(10);
    expect(withHeaderP2.endIndex).toBe(12);
    expect(withHeaderP2.pageRows).toEqual([
      ['a11', 'b11'],
      ['a12', 'b12'],
    ]);

    const withoutHeader = buildTablePageSlice(parsed, false, 0, 5);
    expect(withoutHeader.headers).toEqual(['列 1', '列 2']);
    expect(withoutHeader.totalDataRows).toBe(13);
    expect(withoutHeader.pageRows[0]).toEqual(['colA', 'colB']);
  });
});
