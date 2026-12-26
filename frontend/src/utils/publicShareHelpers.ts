export function extractPublicShareToken(pathname: string, search: string): string | null {
  const pathMatch = /^\/shares?\/([^/?#]+)\/?$/i.exec((pathname || '').trim());
  if (pathMatch?.[1]) {
    try {
      const decoded = decodeURIComponent(pathMatch[1]).trim();
      if (decoded) return decoded;
    } catch {
      const raw = pathMatch[1].trim();
      if (raw) return raw;
    }
  }
  if (search) {
    try {
      const params = new URLSearchParams(search);
      const queryToken = params.get('share')?.trim();
      if (queryToken) return queryToken;
    } catch {
      // 忽略畸形查询串
    }
  }
  return null;
}

export function buildPublicShareUrl(origin: string, shareToken: string): string {
  const cleanOrigin = (origin || '').replace(/\/+$/, '');
  return `${cleanOrigin}/?share=${encodeURIComponent(shareToken.trim())}`;
}

export function buildSharedArtifactUrl(
  shareToken: string,
  artifactPath: string,
  download = false,
): string {
  const normalized = artifactPath.replace(/^\/+/, '');
  const encodedPath = normalized
    .split('/')
    .filter(Boolean)
    .map((seg) => encodeURIComponent(seg))
    .join('/');
  const base = `/api/shares/${encodeURIComponent(shareToken)}/artifacts/${encodedPath}`;
  return download ? `${base}?download=true` : base;
}
