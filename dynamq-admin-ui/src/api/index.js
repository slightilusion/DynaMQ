import axios from 'axios'
import { API_BASE, API_KEY } from '../config'

export const ADMIN_API_KEY_STORAGE_KEY = 'dynamq_admin_api_key'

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

export default {
    // Dashboard
    getDashboard() {
        return api.get('/api/admin/dashboard')
    },

    // Clients
    getClients() {
        return api.get('/api/admin/clients')
    },

    getClientDetail(clientId) {
        return api.get(`/api/admin/clients/${clientId}`)
    },

    kickClient(clientId) {
        return api.delete(`/api/admin/clients/${clientId}`)
    },

    // Subscriptions
    getSubscriptions() {
        return api.get('/api/admin/subscriptions')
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
    }
}
