import { useMemo, useState } from 'react';
import {
  AlertTriangle,
  Check,
  ChevronLeft,
  ChevronRight,
  Copy,
  Maximize2,
  Table2,
  X,
} from 'lucide-react';
import {
  DEFAULT_MAX_PREVIEW_COLUMNS,
  DEFAULT_MAX_PREVIEW_ROWS,
  buildTablePageSlice,
  parseDelimitedTable,
} from '../utils/delimitedTable';

export interface CsvTablePreviewProps {
  content: string;
  delimiter: ',' | '\t';
  filename?: string;
}

const PAGE_SIZE = 50;
const CELL_INLINE_MAX_CHARS = 80;

export function CsvTablePreview({ content, delimiter, filename }: CsvTablePreviewProps) {
  const [hasHeader, setHasHeader] = useState(true);
  const [page, setPage] = useState(0);
  const [inspectedCell, setInspectedCell] = useState<{
    rowNumber: number;
    colName: string;
    value: string;
  } | null>(null);
  const [copiedCell, setCopiedCell] = useState(false);

  const parsed = useMemo(
    () =>
      parseDelimitedTable(content, delimiter, {
        maxColumns: DEFAULT_MAX_PREVIEW_COLUMNS,
        maxRows: DEFAULT_MAX_PREVIEW_ROWS,
      }),
    [content, delimiter],
  );

  const slice = useMemo(
    () => buildTablePageSlice(parsed, hasHeader, page, PAGE_SIZE),
    [parsed, hasHeader, page],
  );

  const handleCopyCell = () => {
    if (!inspectedCell) return;
    void navigator.clipboard.writeText(inspectedCell.value).then(() => {
      setCopiedCell(true);
      window.setTimeout(() => setCopiedCell(false), 1600);
    });
  };

  if (parsed.rows.length === 0) {
    return (
      <div className="flex h-full flex-col items-center justify-center rounded-xl border border-dashed border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-6 text-center text-xs text-[var(--text-muted)]">
        <Table2 className="mb-2 h-6 w-6 opacity-50" />
        <div>表格内容为空</div>
      </div>
    );
  }

  const formatLabel = delimiter === '\t' ? 'TSV' : 'CSV';

  return (
    <div className="flex h-full min-h-0 flex-col overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)]">
      {/* 工具栏 */}
      <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-2 text-[11px]">
        <div className="flex items-center gap-2">
          <Table2 className="h-3.5 w-3.5 text-[var(--brand)]" />
          <span className="font-semibold text-[var(--text-primary)]">{formatLabel} 表格预览</span>
          <span className="font-mono-num rounded bg-[var(--bg-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--text-muted)]">
            {slice.totalDataRows} 行 × {parsed.displayedColumnCount} 列
          </span>
        </div>

        <label className="inline-flex cursor-pointer select-none items-center gap-1.5 text-[11px] text-[var(--text-secondary)]">
          <input
            type="checkbox"
            checked={hasHeader}
            onChange={(e) => {
              setHasHeader(e.target.checked);
              setPage(0);
            }}
            className="h-3.5 w-3.5 rounded accent-[var(--brand)]"
          />
          <span>首行作为表头</span>
        </label>
      </div>

      {/* 超宽列 / 行数截断 / 不规则列提示 */}
      {(parsed.columnsTruncated || parsed.rowsTruncated || parsed.unevenRows) && (
        <div
          role="status"
          className="flex shrink-0 flex-wrap items-center gap-2 border-b border-amber-500/25 bg-amber-500/10 px-3 py-1.5 text-[11px] text-amber-800 dark:text-amber-200"
        >
          <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-amber-500" />
          <span>
            {parsed.columnsTruncated &&
              `列数超宽（共 ${parsed.columnCount} 列），预览已截断为前 ${parsed.displayedColumnCount} 列。`}
            {parsed.rowsTruncated &&
              ` 数据行较多（共 ${parsed.totalRowCount} 行），当前预览前 ${DEFAULT_MAX_PREVIEW_ROWS} 行，可下载查看完整文件。`}
            {parsed.unevenRows && ' 检测到部分行列数不一致，缺失单元格已自动补空。'}
          </span>
        </div>
      )}

      {/* 表格滚动容器 */}
      <div className="min-h-0 flex-1 overflow-auto">
        <table
          aria-label={filename ? `${filename} 表格预览` : `${formatLabel} 表格预览`}
          className="w-full border-collapse text-left text-xs"
          style={{ minWidth: Math.max(320, slice.headers.length * 140 + 44) }}
        >
          <thead className="sticky top-0 z-10 bg-[var(--bg-subtle)] text-[11px] text-[var(--text-secondary)]">
            <tr>
              <th className="w-11 border-b border-[var(--border-subtle)] px-2.5 py-2 text-right font-mono-num font-normal text-[var(--text-muted)]">
                #
              </th>
              {slice.headers.map((header, colIdx) => (
                <th
                  key={colIdx}
                  title={header}
                  className="max-w-48 truncate border-b border-l border-[var(--border-subtle)] px-2.5 py-2 font-semibold"
                >
                  {header}
                </th>
              ))}
            </tr>
          </thead>
          <tbody className="divide-y divide-[var(--border-subtle)] bg-[var(--bg-canvas)]">
            {slice.pageRows.length === 0 ? (
              <tr>
                <td
                  colSpan={slice.headers.length + 1}
                  className="px-4 py-6 text-center text-xs text-[var(--text-muted)]"
                >
                  当前仅包含表头行，取消勾选「首行作为表头」可查看全部内容。
                </td>
              </tr>
            ) : (
              slice.pageRows.map((row, rIdx) => {
                const absoluteRowNumber = slice.startIndex + rIdx + 1;
                return (
                  <tr
                    key={absoluteRowNumber}
                    className="even:bg-[var(--bg-surface)]/50 hover:bg-[var(--brand-soft)]/30"
                  >
                    <td className="font-mono-num border-r border-[var(--border-subtle)] px-2.5 py-1.5 text-right text-[10px] text-[var(--text-muted)]">
                      {absoluteRowNumber}
                    </td>
                    {slice.headers.map((colName, colIdx) => {
                      const rawValue = row[colIdx];
                      const missing = rawValue === undefined;
                      const value = rawValue ?? '';
                      const isLongOrMultiline =
                        value.length > CELL_INLINE_MAX_CHARS || /[\r\n]/.test(value);
                      const displayVal = isLongOrMultiline
                        ? `${value.replace(/\s+/g, ' ').slice(0, CELL_INLINE_MAX_CHARS)}…`
                        : value;

                      return (
                        <td
                          key={colIdx}
                          className="max-w-48 border-l border-[var(--border-subtle)] px-2.5 py-1.5 align-top"
                        >
                          {missing ? (
                            <span className="text-[10px] italic text-[var(--text-muted)]">空</span>
                          ) : (
                            <button
                              type="button"
                              onClick={() => {
                                setInspectedCell({
                                  rowNumber: absoluteRowNumber,
                                  colName,
                                  value,
                                });
                                setCopiedCell(false);
                              }}
                              title="点击查看完整单元格内容"
                              className={`group flex w-full items-center justify-between gap-1 text-left ${
                                isLongOrMultiline
                                  ? 'text-[var(--brand)] underline decoration-dotted underline-offset-2'
                                  : 'text-[var(--text-primary)] hover:text-[var(--brand)]'
                              }`}
                            >
                              <span className="truncate">{displayVal || ' '}</span>
                              {isLongOrMultiline && (
                                <Maximize2 className="h-2.5 w-2.5 shrink-0 opacity-60 group-hover:opacity-100" />
                              )}
                            </button>
                          )}
                        </td>
                      );
                    })}
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>

      {/* 分页底栏 */}
      <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-[var(--border-subtle)] bg-[var(--bg-canvas)] px-3 py-1.5 text-[11px] text-[var(--text-muted)]">
        <span className="font-mono-num">
          {slice.totalDataRows === 0
            ? '0 行'
            : `第 ${slice.startIndex + 1}-${slice.endIndex} 行 / 共 ${slice.totalDataRows} 行 · 页 ${slice.page + 1}/${slice.totalPages}`}
        </span>
        <div className="flex items-center gap-1">
          <button
            type="button"
            disabled={slice.page <= 0}
            onClick={() => setPage((p) => Math.max(0, p - 1))}
            className="inline-flex items-center gap-0.5 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] hover:bg-[var(--bg-subtle)] disabled:opacity-40"
            aria-label="上一页"
          >
            <ChevronLeft className="h-3.5 w-3.5" />
            <span>上一页</span>
          </button>
          <button
            type="button"
            disabled={slice.page + 1 >= slice.totalPages}
            onClick={() => setPage((p) => Math.min(slice.totalPages - 1, p + 1))}
            className="inline-flex items-center gap-0.5 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] hover:bg-[var(--bg-subtle)] disabled:opacity-40"
            aria-label="下一页"
          >
            <span>下一页</span>
            <ChevronRight className="h-3.5 w-3.5" />
          </button>
        </div>
      </div>

      {/* 单元格完整内容弹窗 */}
      {inspectedCell && (
        <div
          className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 px-4 backdrop-blur-xs"
          onClick={() => setInspectedCell(null)}
          role="dialog"
          aria-modal="true"
          aria-label="单元格完整内容"
        >
          <div
            className="w-full max-w-lg rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-surface)] p-4 shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="mb-2 flex items-center justify-between gap-2">
              <div className="min-w-0">
                <h3 className="truncate text-sm font-semibold">单元格完整内容</h3>
                <div className="font-mono-num text-[11px] text-[var(--text-muted)]">
                  第 {inspectedCell.rowNumber} 行 · 列「{inspectedCell.colName}」 ·{' '}
                  {inspectedCell.value.length} 字符
                </div>
              </div>
              <button
                type="button"
                onClick={() => setInspectedCell(null)}
                className="rounded-lg p-1 text-[var(--text-muted)] hover:bg-[var(--bg-subtle)]"
                aria-label="关闭"
              >
                <X className="h-4 w-4" />
              </button>
            </div>
            <textarea
              readOnly
              value={inspectedCell.value}
              rows={8}
              className="font-mono-num w-full resize-none rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-canvas)] p-3 text-xs leading-relaxed text-[var(--text-primary)] outline-none"
            />
            <div className="mt-3 flex items-center justify-end gap-2">
              <button
                type="button"
                onClick={handleCopyCell}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] px-3 py-1.5 text-xs font-medium hover:bg-[var(--bg-subtle)]"
              >
                {copiedCell ? (
                  <>
                    <Check className="h-3.5 w-3.5 text-emerald-500" />
                    <span>已复制</span>
                  </>
                ) : (
                  <>
                    <Copy className="h-3.5 w-3.5" />
                    <span>复制内容</span>
                  </>
                )}
              </button>
              <button
                type="button"
                onClick={() => setInspectedCell(null)}
                className="rounded-lg bg-[var(--brand)] px-3 py-1.5 text-xs font-medium text-white hover:bg-[var(--brand-hover)]"
              >
                关闭
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
