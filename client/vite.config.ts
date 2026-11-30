// Copyright (c) 2026. All rights reserved.

/// <reference types="vitest" />
import { defineConfig, Plugin } from 'vite';
import react from '@vitejs/plugin-react';
import { configDefaults } from 'vitest/config';

function excludeOversizedWasm(): Plugin {
  return {
    name: 'exclude-oversized-wasm',
    generateBundle(_options, bundle) {
      for (const fileName of Object.keys(bundle)) {
        if (fileName.includes('asyncify') && fileName.endsWith('.wasm')) {
          delete bundle[fileName];
        }
      }
    },
  };
}

export default defineConfig({
  base: process.env.VITE_BASE ?? '/opentalk/',
  plugins: [react(), excludeOversizedWasm()],
  test: {
    exclude: [...configDefaults.exclude, 'e2e/**', '**/e2e/**'],
  },
  server: { port: 5173 },
});
