import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { VitePWA } from 'vite-plugin-pwa'

// https://vite.dev/config/
export default defineConfig({
  plugins: [
    react(),
    VitePWA({
      registerType: 'autoUpdate',
      includeAssets: ['logo.svg'],
      workbox: {
        // Never intercept OIDC/API navigation, Android App Links redirect, or .well-known manifests
        navigateFallbackDenylist: [/^\/api\//i, /^\/android\//i, /^\/\.well-known\//i],
      },
      manifest: {
        name: 'WebMusic Personal Cloud',
        short_name: 'WebMusic',
        description: 'Your personal music cloud streaming service',
        theme_color: '#000000',
        background_color: '#000000',
        display: 'standalone',
        orientation: 'portrait',
        icons: [
          {
            src: 'icon-192.svg',
            sizes: '192x192',
            type: 'image/svg+xml'
          },
          {
            src: 'icon-512.svg',
            sizes: '512x512',
            type: 'image/svg+xml'
          },
          {
            src: 'icon-512.svg',
            sizes: '512x512',
            type: 'image/svg+xml',
            purpose: 'any maskable'
          }
        ]
      }
    })
  ],
  server: {
    host: '0.0.0.0', // Listen on all network interfaces (for mobile access)
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:5098',
        changeOrigin: true,
        secure: false,
      }
    }
  }
})
