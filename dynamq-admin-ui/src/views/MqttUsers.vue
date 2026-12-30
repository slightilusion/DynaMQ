<script setup>
import { ref, onMounted, computed } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Plus, Delete } from '@element-plus/icons-vue'
import api, { getApiErrorMessage } from '../api'

const loading = ref(true)
const saving = ref(false)
const users = ref([])
const dialogVisible = ref(false)
const newUser = ref({
  username: '',
  password: ''
})

// Cursor-based pagination state
const pageSize = ref(50)
const currentCursor = ref('0')
const nextCursor = ref('0')
const hasMore = ref(false)
const cursorHistory = ref([])
const currentPage = computed(() => cursorHistory.value.length + 1)

const fetchUsers = async (cursor = currentCursor.value) => {
  try {
    loading.value = true
    const { data } = await api.getUsers({ cursor, limit: pageSize.value })
    users.value = data.users || []
    currentCursor.value = cursor
    nextCursor.value = data.nextCursor ?? data.cursor ?? '0'
    hasMore.value = Boolean(data.hasMore) && nextCursor.value !== '0'
  } catch (error) {
    ElMessage.error(getApiErrorMessage(error, '加载 MQTT 用户列表失败'))
  } finally {
    loading.value = false
  }
}

const openAddDialog = () => {
  newUser.value = { username: '', password: '' }
  dialogVisible.value = true
}

const submitAddUser = async () => {
  const username = newUser.value.username.trim()
  const password = newUser.value.password
  if (!username) {
    ElMessage.warning('请输入用户名')
    return
  }
  if (!password) {
    ElMessage.warning('请输入密码')
    return
  }
  try {
    saving.value = true
    await api.createUser({ username, password })
    ElMessage.success(`用户 "${username}" 已保存`)
    dialogVisible.value = false
    newUser.value = { username: '', password: '' }
    goToFirstPage()
  } catch (error) {
    ElMessage.error(getApiErrorMessage(error, '创建用户失败'))
  } finally {
    saving.value = false
  }
}

const deleteUser = async (username) => {
  try {
    await ElMessageBox.confirm(`确认删除 MQTT 用户 "${username}"？`, '确认删除', { type: 'warning' })
    await api.deleteUser(username)
    ElMessage.success('用户已删除')
    fetchUsers()
  } catch (error) {
    if (error !== 'cancel') {
      ElMessage.error(getApiErrorMessage(error, '删除用户失败'))
    }
  }
}

const goToFirstPage = () => {
  cursorHistory.value = []
  fetchUsers('0')
}

const goToPrevPage = () => {
  if (cursorHistory.value.length === 0) return
  const prevCursor = cursorHistory.value.pop()
  fetchUsers(prevCursor)
}

const goToNextPage = () => {
  if (!hasMore.value) return
  cursorHistory.value.push(currentCursor.value)
  fetchUsers(nextCursor.value)
}

const onPageSizeChange = () => {
  goToFirstPage()
}

onMounted(() => fetchUsers('0'))
</script>

<template>
  <div class="page">
    <header class="page-header">
      <div>
        <h1 class="page-title">MQTT 用户</h1>
        <p class="page-subtitle">管理 RedisAuthProvider 中的设备认证账户（密码均以 BCrypt 哈希存储）</p>
      </div>
      <div class="header-actions">
        <button @click="openAddDialog" class="pill-btn">
          <el-icon><Plus /></el-icon>
          添加用户
        </button>
        <button @click="fetchUsers()" class="icon-btn" :disabled="loading">
          <el-icon :class="{ spin: loading }" :size="18"><Refresh /></el-icon>
        </button>
      </div>
    </header>

    <!-- Table -->
    <div class="table-container">
      <table class="table">
        <thead>
          <tr>
            <th>用户名</th>
            <th width="160">凭证状态</th>
            <th width="80" class="center">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="user in users" :key="user.username">
            <td><code>{{ user.username }}</code></td>
            <td><span class="pill-badge small success">BCrypt 已保护</span></td>
            <td class="center">
              <button @click="deleteUser(user.username)" class="icon-btn small danger" title="删除用户">
                <el-icon :size="16"><Delete /></el-icon>
              </button>
            </td>
          </tr>
        </tbody>
      </table>

      <div v-if="loading" class="loading">
        <div class="spinner"></div>
      </div>
      <div v-else-if="users.length === 0" class="empty">
        暂无 MQTT 用户
      </div>
    </div>

    <!-- Cursor Pagination Controls -->
    <div class="pagination-bar">
      <div class="pagination-info">
        <span>第 {{ currentPage }} 页</span>
        <span class="muted">· 当前页 {{ users.length }} 条</span>
        <select v-model.number="pageSize" @change="onPageSizeChange" class="page-size-select" :disabled="loading">
          <option :value="20">20 / 页</option>
          <option :value="50">50 / 页</option>
          <option :value="100">100 / 页</option>
        </select>
      </div>
      <div class="pagination-actions">
        <button @click="goToFirstPage" class="pill-btn secondary small" :disabled="loading || currentPage === 1">
          首页
        </button>
        <button @click="goToPrevPage" class="pill-btn secondary small" :disabled="loading || cursorHistory.length === 0">
          上一页
        </button>
        <button @click="goToNextPage" class="pill-btn secondary small" :disabled="loading || !hasMore">
          下一页
        </button>
      </div>
    </div>

    <!-- Add User Dialog -->
    <el-dialog v-model="dialogVisible" title="添加 MQTT 用户" width="440px">
      <div class="form-stack">
        <div class="form-item">
          <label>用户名</label>
          <input
            v-model="newUser.username"
            placeholder="例如 device-001"
            class="form-input"
            autocomplete="off"
          />
        </div>
        <div class="form-item">
          <label>密码</label>
          <input
            v-model="newUser.password"
            type="password"
            placeholder="输入登录密码"
            class="form-input"
            autocomplete="new-password"
            @keyup.enter="submitAddUser"
          />
        </div>
      </div>
      <template #footer>
        <button @click="dialogVisible = false" class="pill-btn secondary" :disabled="saving">取消</button>
        <button @click="submitAddUser" class="pill-btn" :disabled="saving">
          {{ saving ? '保存中...' : '保存用户' }}
        </button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page {
  max-width: 960px;
}

.page-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 28px;
}

.page-title {
  font-size: 28px;
  font-weight: 700;
  letter-spacing: -0.5px;
  margin-bottom: 4px;
}

.page-subtitle {
  color: var(--text-secondary);
  font-size: 14px;
}

.header-actions {
  display: flex;
  gap: 12px;
}

.spin {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

.table-container {
  background: var(--bg-page);
  border-radius: var(--radius-xl);
  overflow: hidden;
  min-height: 200px;
}

.table {
  width: 100%;
  border-collapse: collapse;
}

.table th {
  padding: 16px 20px;
  text-align: left;
  font-size: 11px;
  font-weight: 600;
  color: var(--text-tertiary);
  text-transform: uppercase;
  letter-spacing: 0.5px;
}

.table td {
  padding: 14px 20px;
  font-size: 13px;
  border-top: 1px solid var(--border-default);
}

.table code {
  font-family: var(--font-mono);
  font-size: 13px;
  background: var(--bg-hover);
  padding: 2px 8px;
  border-radius: 4px;
}

.center { text-align: center; }
.muted { color: var(--text-secondary); }

.pill-badge.small {
  padding: 4px 10px;
  font-size: 11px;
}

.icon-btn.small {
  width: 32px;
  height: 32px;
}

.icon-btn.danger {
  color: var(--danger);
}

.icon-btn.danger:hover {
  background: rgba(234, 67, 53, 0.1);
}

.loading, .empty {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 60px;
  color: var(--text-tertiary);
}

.spinner {
  width: 24px;
  height: 24px;
  border: 2px solid var(--border-default);
  border-top-color: var(--text-primary);
  border-radius: 50%;
  animation: spin 0.8s linear infinite;
}

.pagination-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 16px;
  padding: 12px 16px;
  background: var(--bg-page);
  border-radius: var(--radius-xl);
}

.pagination-info {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
  color: var(--text-primary);
}

.page-size-select {
  padding: 6px 10px;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  border-radius: var(--radius-pill);
  font-size: 12px;
  color: var(--text-primary);
  outline: none;
  cursor: pointer;
}

.pagination-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.form-stack {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.form-item {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.form-item label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
  text-transform: uppercase;
  letter-spacing: 0.5px;
}

.form-input {
  padding: 12px 14px;
  background: var(--bg-page);
  border: 1px solid var(--border-default);
  border-radius: var(--radius-md);
  font-size: 14px;
  color: var(--text-primary);
  outline: none;
}

.form-input:focus {
  border-color: var(--accent);
}
</style>
