import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  // The phone serves the built assets from the same origin, so no CORS and no
  // absolute API host. In development, proxy to a local server instead.
  server: {
    proxy: {
      '/v1': { target: 'http://127.0.0.1:8443', changeOrigin: true },
    },
  },
  build: { outDir: 'dist', sourcemap: false },
})
