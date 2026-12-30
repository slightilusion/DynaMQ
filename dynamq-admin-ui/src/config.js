const runtimeConfig = (typeof window !== 'undefined' && window.__DYNAMQ_CONFIG__) || {}

export const API_BASE =
  runtimeConfig.VITE_API_BASE !== undefined
    ? runtimeConfig.VITE_API_BASE
    : (import.meta.env.VITE_API_BASE || '')

export const API_KEY =
  runtimeConfig.VITE_API_KEY !== undefined && runtimeConfig.VITE_API_KEY !== ''
    ? runtimeConfig.VITE_API_KEY
    : (import.meta.env.VITE_API_KEY || 'dynamq-admin-secret-key')
