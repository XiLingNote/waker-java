const MAX_INLINED_RESOURCES = 32;
const MAX_SINGLE_RESOURCE_BYTES = 4 * 1024 * 1024;
const MAX_TOTAL_RESOURCE_BYTES = 16 * 1024 * 1024;
const MAX_CSS_IMPORT_DEPTH = 4;

const ALLOWED_ARTIFACT_ROUTE_PATTERNS = [
  /^(.*\/api\/threads\/[^/]+\/artifacts\/)/,
  /^(.*\/api\/shares\/[^/]+\/artifacts\/)/,
];

export type HtmlAssetFetcher = (url: string, signal?: AbortSignal) => Promise<Response>;

export interface PreparedHtmlPreview {
  content: string;
  failedResources: number;
  inlinedCount: number;
}

export function isPreviewableHtmlSnippet(lang: string, code: string): boolean {
  const normalized = lang.trim().toLowerCase();
  if (normalized !== 'html' && normalized !== 'htm') {
    return false;
  }
  return /<[a-z!][^>]*>/i.test(code);
}

export function escapeHtmlAttr(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

/**
 * Wraps arbitrary HTML inside a fullscreen opaque-origin sandboxed iframe so opening it in a new tab
 * via a blob URL can never access the parent origin's localStorage tokens or cookies.
 */
export function buildSandboxedNewTabDocument(
  htmlContent: string,
  title = 'HTML 沙箱预览',
): string {
  const safeTitle = escapeHtmlAttr(title);
  const safeSrcDoc = escapeHtmlAttr(htmlContent);
  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>${safeTitle}</title>
  <style>
    html, body { margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden; background: #ffffff; }
    iframe { display: block; width: 100%; height: 100%; border: 0; background: #ffffff; }
  </style>
</head>
<body>
  <iframe title="${safeTitle}" sandbox="allow-scripts allow-forms" srcdoc="${safeSrcDoc}"></iframe>
</body>
</html>`;
}

/**
 * Opens a blank tab synchronously. Must be called inside the click handler *before* any await,
 * otherwise browsers treat the later window.open as an unsolicited popup and block it.
 */
export function openPlaceholderTab(): Window | null {
  let win: Window | null = null;
  try {
    win = window.open('about:blank', '_blank');
  } catch {
    win = null;
  }
  if (win) {
    try {
      win.opener = null;
      win.document.title = '正在加载预览…';
    } catch {
      // Ignore cross-context access errors
    }
  }
  return win;
}

/** Navigates a pre-opened tab to the URL, or opens a new tab (no duplicate-tab fallback). */
export function navigateOrOpenTab(url: string, target?: Window | null): void {
  if (target && !target.closed) {
    target.location.href = url;
    return;
  }
  // Note: window.open(..., 'noopener') always returns null, so never use it to detect blocking.
  const popup = window.open(url, '_blank');
  if (popup) {
    try {
      popup.opener = null;
    } catch {
      // Ignore
    }
    return;
  }
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.target = '_blank';
  anchor.rel = 'noopener noreferrer';
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
}

export function openHtmlInSandboxedTab(
  htmlContent: string,
  title = 'HTML 沙箱预览',
  target?: Window | null,
): void {
  const wrapped = buildSandboxedNewTabDocument(htmlContent, title);
  const blob = new Blob([wrapped], { type: 'text/html;charset=utf-8' });
  const blobUrl = URL.createObjectURL(blob);
  navigateOrOpenTab(blobUrl, target);
  window.setTimeout(() => URL.revokeObjectURL(blobUrl), 120_000);
}

export function buildUtf8TextPreviewDocument(
  textContent: string,
  title = '文档预览',
): string {
  const safeTitle = escapeHtmlAttr(title);
  const safeBody = textContent
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>${safeTitle}</title>
  <style>
    html, body {
      margin: 0;
      padding: 0;
      background: #fafafa;
      color: #18181b;
      font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, "PingFang SC", "Microsoft YaHei", monospace;
    }
    header {
      position: sticky;
      top: 0;
      padding: 10px 20px;
      background: #ffffff;
      border-bottom: 1px solid #e4e4e7;
      font-size: 13px;
      font-weight: 600;
      color: #3f3f46;
    }
    pre {
      margin: 0;
      padding: 20px 24px 48px;
      white-space: pre-wrap;
      word-break: break-word;
      font-size: 13px;
      line-height: 1.65;
    }
  </style>
</head>
<body>
  <header>${safeTitle}</header>
  <pre>${safeBody}</pre>
</body>
</html>`;
}

export function openTextInUtf8Tab(
  textContent: string,
  title = '文档预览',
  target?: Window | null,
): void {
  const doc = buildUtf8TextPreviewDocument(textContent, title);
  const blob = new Blob([doc], { type: 'text/html;charset=utf-8' });
  const blobUrl = URL.createObjectURL(blob);
  navigateOrOpenTab(blobUrl, target);
  window.setTimeout(() => URL.revokeObjectURL(blobUrl), 120_000);
}

function resolveAllowedArtifactPrefix(pathname: string): string | null {
  for (const pattern of ALLOWED_ARTIFACT_ROUTE_PATTERNS) {
    const matched = pattern.exec(pathname);
    if (matched?.[1]) {
      return matched[1];
    }
  }
  return null;
}

function bytesToBase64(bytes: Uint8Array): string {
  let binary = '';
  const chunkSize = 0x8000;
  for (let i = 0; i < bytes.length; i += chunkSize) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunkSize));
  }
  return btoa(binary);
}

function escapeClosingScriptTag(js: string): string {
  return js.replace(/<\/script/gi, '<\\/script');
}

function escapeClosingStyleTag(css: string): string {
  return css.replace(/<\/style/gi, '<\\/style');
}

async function rewriteCssUrls(
  css: string,
  baseUrl: string,
  depth: number,
  resolveLocalUrl: (ref: string, base: string) => string | null,
  fetchAsDataUrl: (url: string) => Promise<string | null>,
  fetchAsText: (url: string) => Promise<string | null>,
): Promise<string> {
  if (!css) return css;
  let output = css;

  // Handle @import "..." or @import url("...") up to bounded depth
  if (depth < MAX_CSS_IMPORT_DEPTH) {
    const importRegex = /@import\s+(?:url\(\s*)?(['"]?)([^'")\s;]+)\1\s*\)?\s*;/gi;
    const importMatches = [...output.matchAll(importRegex)];
    for (const match of importMatches) {
      const fullMatch = match[0];
      const ref = match[2];
      const localUrl = resolveLocalUrl(ref, baseUrl);
      if (!localUrl) continue;
      const importedCss = await fetchAsText(localUrl);
      if (importedCss === null) continue;
      const nested = await rewriteCssUrls(
        importedCss,
        localUrl,
        depth + 1,
        resolveLocalUrl,
        fetchAsDataUrl,
        fetchAsText,
      );
      output = output.replace(fullMatch, nested);
    }
  }

  const urlRegex = /url\(\s*(['"]?)([^'")]+)\1\s*\)/gi;
  const matches = [...output.matchAll(urlRegex)];
  for (const match of matches) {
    const fullMatch = match[0];
    const ref = match[2]?.trim() ?? '';
    const localUrl = resolveLocalUrl(ref, baseUrl);
    if (!localUrl) continue;
    const dataUrl = await fetchAsDataUrl(localUrl);
    if (!dataUrl) continue;
    output = output.replace(fullMatch, `url("${dataUrl}")`);
  }
  return output;
}

/**
 * Inlines sibling relative assets (CSS, JS, images, fonts) belonging strictly to the same thread/share artifact route
 * so multi-file HTML deliverables render cleanly inside an opaque sandboxed iframe without exposing auth tokens.
 */
export async function prepareHtmlPreview(
  content: string,
  artifactUrl?: string,
  fetchAsset?: HtmlAssetFetcher,
  signal?: AbortSignal,
): Promise<PreparedHtmlPreview> {
  const unchanged: PreparedHtmlPreview = {
    content,
    failedResources: 0,
    inlinedCount: 0,
  };
  if (!content || !artifactUrl || !fetchAsset || typeof DOMParser === 'undefined') {
    return unchanged;
  }

  const originBase =
    typeof window !== 'undefined' && window.location?.href
      ? window.location.href
      : 'http://localhost/';
  let sourceUrl: URL;
  try {
    sourceUrl = new URL(artifactUrl, originBase);
  } catch {
    return unchanged;
  }
  if (sourceUrl.protocol !== 'http:' && sourceUrl.protocol !== 'https:') {
    return unchanged;
  }
  const allowedPrefix = resolveAllowedArtifactPrefix(sourceUrl.pathname);
  if (!allowedPrefix) {
    return unchanged;
  }

  const resolveLocalUrl = (rawRef: string, base: string): string | null => {
    const trimmed = rawRef.trim();
    if (
      !trimmed ||
      trimmed.startsWith('#') ||
      trimmed.startsWith('data:') ||
      trimmed.startsWith('blob:') ||
      trimmed.startsWith('javascript:') ||
      trimmed.startsWith('mailto:') ||
      trimmed.startsWith('tel:')
    ) {
      return null;
    }
    try {
      const target = new URL(trimmed, base);
      if (
        target.origin !== sourceUrl.origin ||
        !target.pathname.startsWith(allowedPrefix)
      ) {
        return null;
      }
      // Strip hash fragment when fetching the asset
      target.hash = '';
      return target.toString();
    } catch {
      return null;
    }
  };

  let fetchedCount = 0;
  let totalBytes = 0;
  let failedResources = 0;
  let inlinedCount = 0;
  const textCache = new Map<string, string | null>();
  const dataUrlCache = new Map<string, string | null>();

  const fetchRaw = async (
    url: string,
  ): Promise<{ bytes: Uint8Array; contentType: string } | null> => {
    if (signal?.aborted) {
      return null;
    }
    if (fetchedCount >= MAX_INLINED_RESOURCES) {
      failedResources++;
      return null;
    }
    fetchedCount++;
    try {
      const resp = await fetchAsset(url, signal);
      if (!resp.ok) {
        failedResources++;
        return null;
      }
      const buffer = await resp.arrayBuffer();
      if (
        buffer.byteLength > MAX_SINGLE_RESOURCE_BYTES ||
        totalBytes + buffer.byteLength > MAX_TOTAL_RESOURCE_BYTES
      ) {
        failedResources++;
        return null;
      }
      totalBytes += buffer.byteLength;
      const contentType = (resp.headers.get('Content-Type') || 'application/octet-stream')
        .split(';')[0]
        .trim();
      return { bytes: new Uint8Array(buffer), contentType };
    } catch {
      failedResources++;
      return null;
    }
  };

  const fetchAsText = async (url: string): Promise<string | null> => {
    if (textCache.has(url)) {
      return textCache.get(url) ?? null;
    }
    const raw = await fetchRaw(url);
    if (!raw) {
      textCache.set(url, null);
      return null;
    }
    const decoded = new TextDecoder('utf-8').decode(raw.bytes);
    textCache.set(url, decoded);
    inlinedCount++;
    return decoded;
  };

  const fetchAsDataUrl = async (url: string): Promise<string | null> => {
    if (dataUrlCache.has(url)) {
      return dataUrlCache.get(url) ?? null;
    }
    const raw = await fetchRaw(url);
    if (!raw) {
      dataUrlCache.set(url, null);
      return null;
    }
    const dataUrl = `data:${raw.contentType || 'application/octet-stream'};base64,${bytesToBase64(raw.bytes)}`;
    dataUrlCache.set(url, dataUrl);
    inlinedCount++;
    return dataUrl;
  };

  const parser = new DOMParser();
  const doc = parser.parseFromString(content, 'text/html');
  const baseHref = sourceUrl.toString();

  // 1. Inline local <link rel="stylesheet" href="...">
  const stylesheetLinks = Array.from(doc.querySelectorAll('link[href]')).filter((el) => {
    const rel = (el.getAttribute('rel') || '').toLowerCase();
    return rel.split(/\s+/).includes('stylesheet');
  });
  for (const link of stylesheetLinks) {
    const href = link.getAttribute('href') || '';
    const localUrl = resolveLocalUrl(href, baseHref);
    if (!localUrl) continue;
    const cssText = await fetchAsText(localUrl);
    if (cssText === null) continue;
    const rewritten = await rewriteCssUrls(
      cssText,
      localUrl,
      0,
      resolveLocalUrl,
      fetchAsDataUrl,
      fetchAsText,
    );
    const styleEl = doc.createElement('style');
    styleEl.setAttribute('data-inlined-from', href);
    styleEl.textContent = escapeClosingStyleTag(rewritten);
    link.replaceWith(styleEl);
  }

  // 2. Rewrite local url(...) inside existing <style> tags
  for (const styleEl of Array.from(doc.querySelectorAll('style'))) {
    if (styleEl.hasAttribute('data-inlined-from')) continue;
    const originalCss = styleEl.textContent || '';
    if (!originalCss.includes('url(') && !originalCss.includes('@import')) continue;
    styleEl.textContent = escapeClosingStyleTag(
      await rewriteCssUrls(
        originalCss,
        baseHref,
        0,
        resolveLocalUrl,
        fetchAsDataUrl,
        fetchAsText,
      ),
    );
  }

  // 3. Inline local <script src="...">
  for (const scriptEl of Array.from(doc.querySelectorAll('script[src]'))) {
    const src = scriptEl.getAttribute('src') || '';
    const localUrl = resolveLocalUrl(src, baseHref);
    if (!localUrl) continue;
    const jsText = await fetchAsText(localUrl);
    if (jsText === null) continue;
    scriptEl.removeAttribute('src');
    scriptEl.setAttribute('data-inlined-from', src);
    scriptEl.textContent = escapeClosingScriptTag(jsText);
  }

  // 4. Inline local media/image attributes (src, poster)
  const attrTargets: Array<[string, string]> = [
    ['img[src]', 'src'],
    ['source[src]', 'src'],
    ['audio[src]', 'src'],
    ['video[src]', 'src'],
    ['video[poster]', 'poster'],
    ['link[rel*="icon"][href]', 'href'],
  ];
  for (const [selector, attr] of attrTargets) {
    for (const el of Array.from(doc.querySelectorAll(selector))) {
      const ref = el.getAttribute(attr) || '';
      const localUrl = resolveLocalUrl(ref, baseHref);
      if (!localUrl) continue;
      const dataUrl = await fetchAsDataUrl(localUrl);
      if (dataUrl) {
        el.setAttribute(attr, dataUrl);
      }
    }
  }

  // 5. Rewrite local url(...) in inline style="..." attributes
  for (const el of Array.from(doc.querySelectorAll('[style]'))) {
    const inlineStyle = el.getAttribute('style') || '';
    if (!inlineStyle.includes('url(')) continue;
    const rewritten = await rewriteCssUrls(
      inlineStyle,
      baseHref,
      0,
      resolveLocalUrl,
      fetchAsDataUrl,
      fetchAsText,
    );
    el.setAttribute('style', rewritten);
  }

  if (inlinedCount === 0 && failedResources === 0) {
    return unchanged;
  }

  const hasDoctype = /^\s*<!doctype\b/i.test(content);
  const serialized = `${hasDoctype ? '<!DOCTYPE html>\n' : ''}${doc.documentElement.outerHTML}`;
  return {
    content: serialized,
    failedResources,
    inlinedCount,
  };
}
