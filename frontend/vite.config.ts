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
          manualChunks: {
            react: ['react', 'react-dom'],
            query: ['@tanstack/react-query'],
            markdown: ['react-markdown', 'remark-gfm'],
          },
        },
      },
    },
  };
});
