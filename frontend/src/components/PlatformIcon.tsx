import { MessageCircle } from 'lucide-react';

export type ImPlatformKind = 'dingtalk' | 'feishu' | 'lark' | 'wechat' | string;

interface PlatformIconProps {
  platform: ImPlatformKind;
  size?: number;
  className?: string;
}

/**
 * 统一的 IM 平台清晰品牌图标（钉钉 / 飞书 / 微信）。
 * 使用辨识度高的官方配色几何 SVG，在小尺寸徽章与列表项中依然一目了然。
 */
export function PlatformIcon({ platform, size = 18, className = '' }: PlatformIconProps) {
  const key = (platform ?? '').trim().toLowerCase();

  if (key === 'dingtalk' || key === 'dws') {
    return (
      <svg
        width={size}
        height={size}
        viewBox="0 0 24 24"
        fill="none"
        xmlns="http://www.w3.org/2000/svg"
        className={`shrink-0 ${className}`}
        aria-label="钉钉"
      >
        <rect width="24" height="24" rx="6" fill="#007FFF" />
        <path
          d="M17.9 8.78c-.18-.12-.45-.1-.7-.01-1.36.47-4.08 1.38-6.48 1.94a.22.22 0 0 1-.27-.24c.16-1.15.49-2.83.62-3.43.08-.37-.1-.56-.37-.58-.3-.02-.67.11-1.08.35-.73.44-2.1 1.4-3.13 2.15a.93.93 0 0 0-.31.99c.18.67.55 1.72 1.07 2.57.11.18.33.24.53.15l2.15-.97a.15.15 0 0 1 .2.19l-.77 2.02c-.12.31.11.63.44.62l1.62-.05a.15.15 0 0 1 .14.21l-.84 1.95a.15.15 0 0 0 .23.18l4.79-3.48c.26-.19.24-.58-.04-.74l-1.32-.75a.15.15 0 0 1 .02-.27l2.9-1.19c.29-.12.37-.48.16-.7l-.56-.56Z"
          fill="#FFFFFF"
        />
      </svg>
    );
  }

  if (key === 'feishu' || key === 'lark' || key === 'lark-cli') {
    return (
      <svg
        width={size}
        height={size}
        viewBox="0 0 24 24"
        fill="none"
        xmlns="http://www.w3.org/2000/svg"
        className={`shrink-0 ${className}`}
        aria-label="飞书"
      >
        <rect width="24" height="24" rx="6" fill="#F0F7FF" />
        <path
          d="M5.2 6.8L10.35 12.15L6.1 14.3L5.2 6.8Z"
          fill="#3370FF"
        />
        <path
          d="M10.35 12.15L18.8 7.5C16.9 12.3 13.75 15.85 9.1 17.5L10.35 12.15Z"
          fill="#00D6B9"
        />
        <path
          d="M5.2 6.8L13.6 10.4L10.35 12.15L5.2 6.8Z"
          fill="#1456F0"
        />
        <path
          d="M6.1 14.3L10.35 12.15L9.1 17.5C7.85 16.55 6.85 15.5 6.1 14.3Z"
          fill="#00B89E"
        />
      </svg>
    );
  }

  if (key === 'wechat' || key === 'wx' || key === 'weixin') {
    return (
      <svg
        width={size}
        height={size}
        viewBox="0 0 24 24"
        fill="none"
        xmlns="http://www.w3.org/2000/svg"
        className={`shrink-0 ${className}`}
        aria-label="微信"
      >
        <rect width="24" height="24" rx="6" fill="#07C160" />
        <path
          d="M10.2 6.5C7.11 6.5 4.6 8.63 4.6 11.26c0 1.46.78 2.77 2 3.65l-.49 1.72 1.88-.96c.69.19 1.43.3 2.21.3.22 0 .44-.01.65-.03a4.35 4.35 0 0 1-.21-1.32c0-2.43 2.33-4.4 5.2-4.4.18 0 .35.01.52.02-.5-2.16-2.83-3.74-6.16-3.74Z"
          fill="#FFFFFF"
        />
        <circle cx="8.35" cy="10.4" r="0.85" fill="#07C160" />
        <circle cx="11.85" cy="10.4" r="0.85" fill="#07C160" />
        <path
          d="M15.84 10.98c-2.46 0-4.46 1.69-4.46 3.77 0 2.08 2 3.77 4.46 3.77.6 0 1.18-.1 1.71-.28l1.5.77-.39-1.38c1-.73 1.64-1.76 1.64-2.88 0-2.08-2-3.77-4.46-3.77Z"
          fill="#E8FBF0"
        />
        <circle cx="14.35" cy="14.2" r="0.7" fill="#07C160" />
        <circle cx="17.3" cy="14.2" r="0.7" fill="#07C160" />
      </svg>
    );
  }

  return <MessageCircle size={size} className={`shrink-0 text-[var(--brand)] ${className}`} />;
}
