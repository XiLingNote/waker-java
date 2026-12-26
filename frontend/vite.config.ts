import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';

export default defineConfig(({ mode }) => {
  const rootEnv = loadEnv(mode, '..', '');
  const localEnv = loadEnv(mode, '.', '');
  const env = { ...rootEnv, ...localEnv };

  const backendPort = (env.SERVER_PORT || '8010').trim();
  const backendTarget = (env.VITE_BACKEND_URL || `http://127.0.0.1:${backendPort}`).trim();
  const devPort = Number.parseInt(env.VITE_DEV_PORT || '5173', 10) || 5173;

  return {
    plugins: [react(), tailwindcss()],
    base: '/',
    server: {
      port: devPort,
      proxy: {
        '/api': backendTarget,
        '/agui': backendTarget,
        '/actuator': backendTarget,
      },
    },
    build: {
      outDir: 'dist',
      emptyOutDir: true,
      assetsDir: 'assets',
      sourcemap: false,
      rollupOptions: {
        output: {
          manualChunks(id) {
            if (!id.includes('node_modules')) {
              return undefined;
            }
            if (
              id.includes('/react/') ||
              id.includes('/react-dom/') ||
              id.includes('/scheduler/')
            ) {
              return 'vendor-react';
            }
            if (id.includes('/@tanstack/')) {
              return 'vendor-query';
            }
            if (id.includes('/lucide-react/')) {
              return 'vendor-icons';
            }
            if (
              id.includes('/react-markdown/') ||
              id.includes('/remark-') ||
              id.includes('/rehype-') ||
              id.includes('/micromark') ||
              id.includes('/mdast-') ||
              id.includes('/unist-') ||
              id.includes('/unified/') ||
              id.includes('/vfile')
            ) {
              return 'vendor-markdown';
            }
            return undefined;
          },
        },
      },
    },
  };
});
