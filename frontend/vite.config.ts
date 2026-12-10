import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

/** Where `task gradle:run` serves Saphire's backend. */
const backendUrl = 'http://localhost:8080';

export default defineConfig({
  plugins: [react()],

  server: {
    proxy: {
      '/api/': { target: backendUrl },
    },
  },
});
