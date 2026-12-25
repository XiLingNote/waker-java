import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  buildSandboxedNewTabDocument,
  buildUtf8TextPreviewDocument,
  isPreviewableHtmlSnippet,
  prepareHtmlPreview,
  type HtmlAssetFetcher,
} from './htmlPreview';

describe('htmlPreview helpers', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('detects previewable HTML code fences accurately', () => {
    expect(isPreviewableHtmlSnippet('html', '<h1>Hello World</h1>')).toBe(true);
    expect(isPreviewableHtmlSnippet('HTM', '<!doctype html><html><body>Hi</body></html>')).toBe(
      true,
    );
    expect(isPreviewableHtmlSnippet('html', 'plain text without tags')).toBe(false);
    expect(isPreviewableHtmlSnippet('typescript', '<div>tsx</div>')).toBe(false);
  });

  it('wraps HTML in an opaque-origin sandboxed iframe for new-tab preview without allow-same-origin', () => {
    const raw = '<!doctype html><html><body><h1 title="a&b">Hello</h1><script>alert(1)</script></body></html>';
    const doc = buildSandboxedNewTabDocument(raw, 'Demo "Page"');

    expect(doc).toContain('sandbox="allow-scripts allow-forms"');
    expect(doc).not.toContain('allow-same-origin');
    expect(doc).toContain('<title>Demo &quot;Page&quot;</title>');
    expect(doc).toContain('srcdoc="&lt;!doctype html&gt;');
  });

  it('wraps plain text and Markdown in an explicit UTF-8 HTML document to prevent Chinese garbled text', () => {
    const doc = buildUtf8TextPreviewDocument('# 知识库设计规范\n中文内容与 <script> 标签转义', '知识库设计规范.md');
    expect(doc).toContain('<meta charset="utf-8" />');
    expect(doc).toContain('<title>知识库设计规范.md</title>');
    expect(doc).toContain('# 知识库设计规范');
    expect(doc).toContain('&lt;script&gt;');
  });

  it('inlines sibling CSS/JS/image assets within the same thread route and blocks cross-thread URLs', async () => {
    type StubElement = {
      tag: string;
      attrs: Record<string, string>;
      textContent: string;
      replacedWith?: StubElement;
      getAttribute: (k: string) => string | null;
      setAttribute: (k: string, v: string) => void;
      removeAttribute: (k: string) => void;
      hasAttribute: (k: string) => boolean;
      replaceWith: (next: StubElement) => void;
    };

    const makeEl = (tag: string, attrs: Record<string, string> = {}, textContent = ''): StubElement => {
      const el: StubElement = {
        tag,
        attrs: { ...attrs },
        textContent,
        getAttribute: (k) => (k in el.attrs ? el.attrs[k] : null),
        setAttribute: (k, v) => {
          el.attrs[k] = v;
        },
        removeAttribute: (k) => {
          delete el.attrs[k];
        },
        hasAttribute: (k) => k in el.attrs,
        replaceWith: (next) => {
          el.replacedWith = next;
        },
      };
      return el;
    };

    const localCssLink = makeEl('link', { rel: 'stylesheet', href: './style.css' });
    const crossThreadCssLink = makeEl('link', {
      rel: 'stylesheet',
      href: '/api/threads/other-thread/artifacts/outputs/secret.css',
    });
    const localScript = makeEl('script', { src: './app.js' });
    const localImg = makeEl('img', { src: './logo.png' });
    const missingImg = makeEl('img', { src: './missing.png' });

    class StubDOMParser {
      parseFromString() {
        const all = [localCssLink, crossThreadCssLink, localScript, localImg, missingImg];
        return {
          createElement: (tag: string) => makeEl(tag),
          querySelectorAll: (selector: string) => {
            if (selector === 'link[href]') return [localCssLink, crossThreadCssLink];
            if (selector === 'script[src]') return [localScript];
            if (selector === 'img[src]') return [localImg, missingImg];
            return [];
          },
          documentElement: {
            get outerHTML() {
              const cssOut = localCssLink.replacedWith
                ? `<style>${localCssLink.replacedWith.textContent}</style>`
                : '';
              const jsOut = `<script>${localScript.textContent}</script>`;
              const imgOut = `<img src="${localImg.getAttribute('src') ?? ''}" />`;
              return `<html><head>${cssOut}</head><body>${imgOut}${jsOut}</body></html>`;
            },
          },
          _all: all,
        };
      }
    }

    vi.stubGlobal('DOMParser', StubDOMParser);

    const requestedUrls: string[] = [];
    const fetcher: HtmlAssetFetcher = async (url) => {
      requestedUrls.push(url);
      if (url.endsWith('/outputs/style.css')) {
        return new Response('body { color: #222; }', {
          status: 200,
          headers: { 'Content-Type': 'text/css; charset=utf-8' },
        });
      }
      if (url.endsWith('/outputs/app.js')) {
        return new Response('console.log("</script>ok");', {
          status: 200,
          headers: { 'Content-Type': 'application/javascript' },
        });
      }
      if (url.endsWith('/outputs/logo.png')) {
        return new Response(new Uint8Array([137, 80, 78, 71]), {
          status: 200,
          headers: { 'Content-Type': 'image/png' },
        });
      }
      return new Response('Not Found', { status: 404 });
    };

    const result = await prepareHtmlPreview(
      '<!DOCTYPE html><html></html>',
      'http://localhost:8083/api/threads/thr-1/artifacts/outputs/index.html',
      fetcher,
    );

    expect(result.inlinedCount).toBe(3);
    expect(result.failedResources).toBe(1);
    expect(result.content).toContain('<style>body { color: #222; }</style>');
    expect(result.content).toContain('console.log("<\\/script>ok");');
    expect(result.content).toContain('data:image/png;base64,iVBORw==');
    expect(requestedUrls.some((u) => u.includes('other-thread'))).toBe(false);
  });
});
