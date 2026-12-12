export interface ParsedDelimitedTable {
  rows: string[][];
  totalRowCount: number;
  columnCount: number;
  displayedColumnCount: number;
  columnsTruncated: boolean;
  rowsTruncated: boolean;
  unevenRows: boolean;
}

export interface DelimitedParseOptions {
  maxColumns?: number;
  maxRows?: number;
}

export const DEFAULT_MAX_PREVIEW_COLUMNS = 50;
export const DEFAULT_MAX_PREVIEW_ROWS = 500;

/**
 * RFC 4180-compatible CSV / TSV parser supporting quoted fields, escaped quotes (`""`),
 * embedded newlines inside quotes, UTF-8 BOM stripping, wide-column clamping, and uneven row detection.
 */
export function parseDelimitedTable(
  rawContent: string,
  delimiter: ',' | '\t' = ',',
  options: DelimitedParseOptions = {},
): ParsedDelimitedTable {
  const maxColumns = Math.max(1, options.maxColumns ?? DEFAULT_MAX_PREVIEW_COLUMNS);
  const maxRows = Math.max(1, options.maxRows ?? DEFAULT_MAX_PREVIEW_ROWS);

  if (!rawContent) {
    return {
      rows: [],
      totalRowCount: 0,
      columnCount: 0,
      displayedColumnCount: 0,
      columnsTruncated: false,
      rowsTruncated: false,
      unevenRows: false,
    };
  }

  const content = rawContent.charCodeAt(0) === 0xfeff ? rawContent.slice(1) : rawContent;
  const rows: string[][] = [];
  let totalRowCount = 0;
  let maxObservedCols = 0;
  let minObservedCols = Number.POSITIVE_INFINITY;
  let rowsTruncated = false;

  let currentRow: string[] = [];
  let field = '';
  let inQuotes = false;
  let fieldHasChars = false;
  let rowHasDelimiter = false;

  const finalizeRow = () => {
    // Skip trailing empty EOF row when file ends with a newline
    if (currentRow.length === 1 && currentRow[0] === '' && !fieldHasChars && !rowHasDelimiter) {
      currentRow = [];
      return;
    }
    const cols = currentRow.length;
    totalRowCount += 1;
    if (cols > maxObservedCols) maxObservedCols = cols;
    if (cols < minObservedCols) minObservedCols = cols;
    if (rows.length < maxRows) {
      rows.push(cols > maxColumns ? currentRow.slice(0, maxColumns) : currentRow);
    } else {
      rowsTruncated = true;
    }
    currentRow = [];
    fieldHasChars = false;
    rowHasDelimiter = false;
  };

  for (let i = 0; i < content.length; i += 1) {
    const ch = content[i];

    if (inQuotes) {
      if (ch === '"') {
        if (i + 1 < content.length && content[i + 1] === '"') {
          field += '"';
          i += 1;
        } else {
          inQuotes = false;
        }
      } else {
        field += ch;
      }
      continue;
    }

    if (ch === '"' && !fieldHasChars && field.length === 0) {
      inQuotes = true;
      fieldHasChars = true;
      continue;
    }

    if (ch === delimiter) {
      currentRow.push(field);
      field = '';
      fieldHasChars = false;
      rowHasDelimiter = true;
      continue;
    }

    if (ch === '\r' || ch === '\n') {
      currentRow.push(field);
      field = '';
      if (ch === '\r' && i + 1 < content.length && content[i + 1] === '\n') {
        i += 1;
      }
      finalizeRow();
      continue;
    }

    field += ch;
    fieldHasChars = true;
  }

  if (fieldHasChars || rowHasDelimiter || field.length > 0 || currentRow.length > 0) {
    currentRow.push(field);
    finalizeRow();
  }

  const displayedColumnCount = Math.min(maxObservedCols, maxColumns);
  return {
    rows,
    totalRowCount,
    columnCount: maxObservedCols,
    displayedColumnCount,
    columnsTruncated: maxObservedCols > maxColumns,
    rowsTruncated,
    unevenRows:
      totalRowCount > 1 &&
      minObservedCols !== Number.POSITIVE_INFINITY &&
      minObservedCols !== maxObservedCols,
  };
}

export interface PaginatedTableSlice {
  headers: string[];
  dataRows: string[][];
  pageRows: string[][];
  page: number;
  pageSize: number;
  totalDataRows: number;
  totalPages: number;
  startIndex: number;
  endIndex: number;
}

export function buildTablePageSlice(
  parsed: ParsedDelimitedTable,
  hasHeader: boolean,
  page: number,
  pageSize = 50,
): PaginatedTableSlice {
  const safeSize = Math.max(1, pageSize);
  const colCount = parsed.displayedColumnCount;
  const headerRow = hasHeader && parsed.rows.length > 0 ? parsed.rows[0] : null;
  const headers = Array.from({ length: colCount }, (_, idx) => {
    const raw = headerRow?.[idx]?.trim();
    return raw ? raw : `列 ${idx + 1}`;
  });
  const dataRows = hasHeader ? parsed.rows.slice(1) : parsed.rows;
  const totalDataRows = dataRows.length;
  const totalPages = Math.max(1, Math.ceil(totalDataRows / safeSize));
  const safePage = Math.max(0, Math.min(page, totalPages - 1));
  const startIndex = safePage * safeSize;
  const endIndex = Math.min(startIndex + safeSize, totalDataRows);
  return {
    headers,
    dataRows,
    pageRows: dataRows.slice(startIndex, endIndex),
    page: safePage,
    pageSize: safeSize,
    totalDataRows,
    totalPages,
    startIndex,
    endIndex,
  };
}

export function detectDelimiterFromPath(path: string, mimeType?: string): ',' | '\t' {
  const lower = path.toLowerCase();
  const mime = (mimeType || '').toLowerCase();
  if (lower.endsWith('.tsv') || mime.includes('tab-separated-values')) {
    return '\t';
  }
  return ',';
}
