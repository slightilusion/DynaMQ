import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import './style.css'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'
import axios from 'axios'
import App from './App.vue'
import router from './router'
import { getAdminApiKey, notifyAuthRequired } from './api'

// Attach runtime operator API key from sessionStorage or runtime config if configured
// (otherwise rely on a reverse proxy to inject X-API-Key server-side)
axios.interceptors.request.use(config => {
    const apiKey = getAdminApiKey()
    if (apiKey) {
        config.headers = config.headers || {}
        config.headers['X-API-Key'] = apiKey
    }
    return config
})

// Add response interceptor for auth errors
axios.interceptors.response.use(
    response => response,
    error => {
        if (error.response?.status === 401 || error.response?.status === 403) {
            console.error('API Authentication failed. Check API key.')
            notifyAuthRequired(error.response.status)
        }
        return Promise.reject(error)
    }
)

const app = createApp(App)

// Register all Element Plus icons
for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
    app.component(key, component)
}

app.use(ElementPlus)
app.use(router)
app.mount('#app')
