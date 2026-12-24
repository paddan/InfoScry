import adapter from '@sveltejs/adapter-static';
import { sveltekit } from '@sveltejs/kit/vite';
import { defineConfig } from 'vite';

export default defineConfig({
  plugins: [
    sveltekit({
      adapter: adapter({ fallback: 'index.html' }),
      // Nothing in the app reads `updated`, so an open tab does not poll the server for new builds.
      version: { pollInterval: 0 },
    }),
  ],
});
