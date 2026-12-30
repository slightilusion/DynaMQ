<script setup>
import { RouterView } from 'vue-router'
import { ref, onMounted, onUnmounted } from 'vue'
import { useTheme } from './composables/useTheme'
import { getAdminApiKey, setAdminApiKey, clearAdminApiKey, AUTH_REQUIRED_EVENT } from './api'
import { ElMessage } from 'element-plus'
import {
  HomeFilled,
  Monitor,
  Grid,
  Key,
  Share,
  Cpu,
  DataLine,
  Document,
  User,
  List,
  Sunny,
  Moon,
  Fold,
  Expand,
  Lock
} from '@element-plus/icons-vue'

const { isDark, toggleTheme } = useTheme()

// 侧边栏收缩状态
const sidebarCollapsed = ref(false)

// 运行时 API Key 配置对话框 (存储在 sessionStorage，不打包进前端资源)
const apiKeyDialogVisible = ref(false)
const apiKeyInput = ref('')
const hasApiKey = ref(false)
const authVersion = ref(0)
const authPromptDismissed = ref(false)

const openApiKeyDialog = () => {
  apiKeyInput.value = getAdminApiKey()
  authPromptDismissed.value = false
  apiKeyDialogVisible.value = true
}

const handleDialogBeforeClose = (done) => {
  authPromptDismissed.value = true
  done()
}

const dismissApiKeyDialog = () => {
  authPromptDismissed.value = true
  apiKeyDialogVisible.value = false
}

const saveApiKey = () => {
  setAdminApiKey(apiKeyInput.value)
  hasApiKey.value = Boolean(getAdminApiKey())
  authPromptDismissed.value = false
  apiKeyDialogVisible.value = false
  authVersion.value += 1
  ElMessage.success(hasApiKey.value ? 'API Key 已保存到当前会话' : 'API Key 已清除')
}

const handleClearApiKey = () => {
  clearAdminApiKey()
  apiKeyInput.value = ''
  hasApiKey.value = false
  authPromptDismissed.value = true
  apiKeyDialogVisible.value = false
  ElMessage.info('API Key 已清除')
}

const handleAuthRequired = () => {
  hasApiKey.value = Boolean(getAdminApiKey())
  if (!apiKeyDialogVisible.value && !authPromptDismissed.value) {
    apiKeyInput.value = getAdminApiKey()
    apiKeyDialogVisible.value = true
  }
}

// 从localStorage读取状态并在首次加载无 API Key 时提示输入
onMounted(() => {
  const saved = localStorage.getItem('sidebar-collapsed')
  if (saved !== null) {
    sidebarCollapsed.value = saved === 'true'
  }
  hasApiKey.value = Boolean(getAdminApiKey())
  if (!hasApiKey.value) {
    apiKeyDialogVisible.value = true
  }
  window.addEventListener(AUTH_REQUIRED_EVENT, handleAuthRequired)
})

onUnmounted(() => {
  window.removeEventListener(AUTH_REQUIRED_EVENT, handleAuthRequired)
})

// 切换收缩状态
const toggleSidebar = () => {
  sidebarCollapsed.value = !sidebarCollapsed.value
  localStorage.setItem('sidebar-collapsed', sidebarCollapsed.value)
}

// 导航菜单配置
const navItems = [
  { path: '/', icon: HomeFilled, label: '仪表盘' },
  { path: '/clients', icon: Monitor, label: '客户端' },
  { path: '/cluster', icon: Grid, label: '集群' },
  { path: '/acl', icon: Key, label: '访问控制' },
  { path: '/routes', icon: Share, label: '数据路由' },
  { path: '/kafka', icon: Cpu, label: 'Kafka' },
  { path: '/monitoring', icon: DataLine, label: '监控' },
  { path: '/retained', icon: Document, label: '保留消息' },
  { path: '/users', icon: User, label: 'MQTT 用户' },
  { path: '/audit', icon: List, label: '审计日志' }
]
</script>

<template>
  <div class="app">
    <!-- Floating Sidebar -->
    <aside class="sidebar" :class="{ collapsed: sidebarCollapsed }">
      <div class="sidebar-inner">
        <div class="logo">
          <div class="logo-icon">
            <span>D</span>
          </div>
          <span v-if="!sidebarCollapsed" class="logo-text">DynaMQ</span>
        </div>
        
        <nav class="nav">
          <router-link 
            v-for="item in navItems" 
            :key="item.path"
            :to="item.path" 
            class="nav-item" 
            active-class="active" 
            :title="sidebarCollapsed ? item.label : ''"
          >
            <el-icon :size="20"><component :is="item.icon" /></el-icon>
            <span v-if="!sidebarCollapsed" class="nav-label">{{ item.label }}</span>
          </router-link>
        </nav>
        
        <div class="sidebar-bottom">
          <button @click="openApiKeyDialog" class="nav-item" :title="hasApiKey ? '已配置 API Key' : '配置 API Key'">
            <el-icon :size="20">
              <Lock />
            </el-icon>
            <span v-if="!sidebarCollapsed" class="nav-label">{{ hasApiKey ? 'API Key (已设)' : 'API Key' }}</span>
          </button>
          <button @click="toggleTheme" class="nav-item" :title="isDark ? '亮色模式' : '暗色模式'">
            <el-icon :size="20">
              <Sunny v-if="isDark" />
              <Moon v-else />
            </el-icon>
            <span v-if="!sidebarCollapsed" class="nav-label">{{ isDark ? '亮色模式' : '暗色模式' }}</span>
          </button>
          <button @click="toggleSidebar" class="nav-item collapse-btn" :title="sidebarCollapsed ? '展开' : '收起'">
            <el-icon :size="20">
              <Expand v-if="sidebarCollapsed" />
              <Fold v-else />
            </el-icon>
            <span v-if="!sidebarCollapsed" class="nav-label">收起</span>
          </button>
        </div>
      </div>
    </aside>
    
    <!-- Main Content -->
    <main class="main">
      <RouterView :key="authVersion" />
    </main>

    <!-- Runtime API Key Dialog (stored in sessionStorage only) -->
    <el-dialog v-model="apiKeyDialogVisible" title="Admin API Key" width="420px" :before-close="handleDialogBeforeClose">
      <p style="margin: 0 0 12px; font-size: 13px; color: var(--text-secondary);">
        请输入管理员 API Key（仅保存在当前浏览器会话的 sessionStorage 中，请求通过 X-API-Key 头发送；若由反向代理注入，可留空）。
      </p>
      <el-input
        v-model="apiKeyInput"
        type="password"
        show-password
        placeholder="输入 X-API-Key"
        @keyup.enter="saveApiKey"
      />
      <template #footer>
        <el-button v-if="hasApiKey" @click="handleClearApiKey">清除</el-button>
        <el-button @click="dismissApiKeyDialog">取消</el-button>
        <el-button type="primary" @click="saveApiKey">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.app {
  display: flex;
  height: 100vh;
  padding: 16px;
  gap: 16px;
  background: var(--bg-page);
}

/* Floating Sidebar */
.sidebar {
  width: 220px;
  flex-shrink: 0;
  transition: width 0.3s ease;
}

.sidebar.collapsed {
  width: 72px;
}

.sidebar-inner {
  height: 100%;
  background: var(--bg-surface);
  border-radius: var(--radius-xl);
  display: flex;
  flex-direction: column;
  padding: 16px 12px;
  overflow: hidden;
}

.logo {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 24px;
  padding: 0 6px;
}

.logo-icon {
  width: 40px;
  height: 40px;
  min-width: 40px;
  background: var(--text-primary);
  color: var(--bg-page);
  border-radius: var(--radius-md);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 18px;
  font-weight: 700;
}

.logo-text {
  font-size: 18px;
  font-weight: 700;
  white-space: nowrap;
  opacity: 1;
  transition: opacity 0.2s ease;
}

/* Navigation */
.nav {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  background: transparent;
  border: none;
  border-radius: var(--radius-md);
  color: var(--text-secondary);
  text-decoration: none;
  cursor: pointer;
  transition: all var(--transition);
  white-space: nowrap;
  overflow: hidden;
}

.collapsed .nav-item {
  justify-content: center;
  padding: 12px;
}

.nav-item:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.nav-item.active {
  background: var(--text-primary);
  color: var(--bg-page);
}

.nav-label {
  font-size: 14px;
  font-weight: 500;
  opacity: 1;
  transition: opacity 0.2s ease;
}

.sidebar-bottom {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding-top: 12px;
  border-top: 1px solid var(--border-default);
  margin-top: auto;
}

.collapse-btn {
  margin-top: 4px;
}

/* Main Content */
.main {
  flex: 1;
  background: var(--bg-surface);
  border-radius: var(--radius-xl);
  padding: 32px;
  overflow-y: auto;
  min-width: 0;
}
</style>
