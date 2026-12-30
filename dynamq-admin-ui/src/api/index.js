import axios from 'axios'
import { API_BASE, API_KEY } from '../config'

export const ADMIN_API_KEY_STORAGE_KEY = 'dynamq_admin_api_key'
export const AUTH_REQUIRED_EVENT = 'dynamq:auth-required'

export function notifyAuthRequired(status) {
    if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
        window.dispatchEvent(new CustomEvent(AUTH_REQUIRED_EVENT, { detail: { status } }))
    }
}

export function getAdminApiKey() {
    try {
        return sessionStorage.getItem(ADMIN_API_KEY_STORAGE_KEY) || API_KEY || ''
    } catch {
        return API_KEY || ''
    }
}

export function setAdminApiKey(key) {
    try {
        const trimmed = (key || '').trim()
        if (trimmed) {
            sessionStorage.setItem(ADMIN_API_KEY_STORAGE_KEY, trimmed)
        } else {
            sessionStorage.removeItem(ADMIN_API_KEY_STORAGE_KEY)
        }
    } catch {
        // Ignore storage errors in restricted environments
    }
}

export function clearAdminApiKey() {
    setAdminApiKey('')
}

const api = axios.create({
    baseURL: API_BASE,
    timeout: 10000
})

api.interceptors.request.use(config => {
    const apiKey = getAdminApiKey()
    if (apiKey) {
        config.headers = config.headers || {}
        config.headers['X-API-Key'] = apiKey
    }
    return config
})

api.interceptors.response.use(
    response => response,
    error => {
        if (error.response?.status === 401 || error.response?.status === 403) {
            console.error('API Authentication failed. Check API key.')
            notifyAuthRequired(error.response.status)
        }
        return Promise.reject(error)
    }
)

export default {
    // Dashboard
    getDashboard() {
        return api.get('/api/admin/dashboard')
    },

    // Clients
    getClients(params = {}) {
        return api.get('/api/admin/clients', { params })
    },

    getClientDetail(clientId) {
        return api.get(`/api/admin/clients/${clientId}`)
    },

    kickClient(clientId) {
        return api.delete(`/api/admin/clients/${clientId}`)
    },

    // Subscriptions
    getSubscriptions(params = {}) {
        return api.get('/api/admin/subscriptions', { params })
    },

    // Cluster
    getClusterNodes() {
        return api.get('/api/admin/cluster/nodes')
    },

    // ACL Rules
    getAclRules() {
        return api.get('/api/admin/acl/rules')
    },

    addAclRule(rule) {
        return api.post('/api/admin/acl/rules', rule)
    },

    deleteAclRule(ruleId) {
        return api.delete(`/api/admin/acl/rules/${ruleId}`)
    },

    // Data Routes
    getRoutes() {
        return api.get('/api/admin/routes')
    },

    addRoute(route) {
        return api.post('/api/admin/routes', route)
    },

    updateRoute(routeId, route) {
        return api.put(`/api/admin/routes/${routeId}`, route)
    },

    deleteRoute(routeId) {
        return api.delete(`/api/admin/routes/${routeId}`)
    },

    toggleRoute(routeId) {
        return api.put(`/api/admin/routes/${routeId}/toggle`)
    },

    // Kafka
    getKafkaConfig() {
        return api.get('/api/admin/kafka/config')
    },

    getKafkaStatus() {
        return api.get('/api/admin/kafka/status')
    },

    // Monitoring & Health
    getRealtimeMetrics() {
        return api.get('/api/admin/metrics/realtime')
    },

    getHealthStatus() {
        return api.get('/api/admin/health')
    }
}
