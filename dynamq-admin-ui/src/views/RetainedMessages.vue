<script setup>
import { ref, onMounted, computed } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Search, Delete } from '@element-plus/icons-vue'
import api, { getApiErrorMessage } from '../api'

const loading = ref(true)
const messages = ref([])
const prefixFilter = ref('')

// Cursor-based pagination state
const pageSize = ref(50)
const currentCursor = ref('0')
const nextCursor = ref('0')
const hasMore = ref(false)
const cursorHistory = ref([])
const currentPage = computed(() => cursorHistory.value.length + 1)

const formatTime = (ts) => {
  if (!ts) return '-'
  try {
    const date = new Date(ts)
    if (isNaN(date.getTime())) return String(ts)
    return date.toLocaleString('zh-CN')
  } catch {
    return String(ts)
  }
}

const formatBytes = (size) => {
  if (size === undefined || size === null) return '0 B'
  if (size < 1024) return `${size} B`
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`
  return `${(size / (1024 * 1024)).toFixed(2)} MB`
}

const truncatePayload = (payload) => {
  if (!payload) return ''
  return payload.length > 120 ? payload.slice(0, 120) + '…' : payload
}

const fetchRetained = async (cursor = currentCursor.value) => {
  try {
    loading.value = true
    const params = { cursor, limit: pageSize.value }
    if (prefixFilter.value.trim()) {
      params.prefix = prefixFilter.value.trim()
    }
    const { data } = await api.getRetainedMessages(params)
    messages.value = data.messages || []
    currentCursor.value = cursor
    nextCursor.value = data.nextCursor ?? data.cursor ?? '0'
    hasMore.value = Boolean(data.hasMore) && nextCursor.value !== '0'
  } catch (error) {
    ElMessage.error(getApiErrorMessage(error, '加载保留消息失败'))
  } finally {
    loading.value = false
  }
}

const applyFilter = () => {
  cursorHistory.value = []
  fetchRetained('0')
}

const goToFirstPage = () => {
  cursorHistory.value = []
  fetchRetained('0')
}

const goToPrevPage = () => {
  if (cursorHistory.value.length === 0) return
  const prevCursor = cursorHistory.value.pop()
  fetchRetained(prevCursor)
}

const goToNextPage = () => {
  if (!hasMore.value) return
  cursorHistory.value.push(currentCursor.value)
  fetchRetained(nextCursor.value)
}

const onPageSizeChange = () => {
  goToFirstPage()
}

const deleteRetained = async (topic) => {
  try {
    await ElMessageBox.confirm(`确认删除主题 "${topic}" 的保留消息？`, '确认删除', { type: 'warning' })
    await api.deleteRetainedMessage(topic)
    ElMessage.success('保留消息已删除')
    fetchRetained()
  } catch (error) {
    if (error !== 'cancel') {
      ElMessage.error(getApiErrorMessage(error, '删除保留消息失败'))
    }
  }
}

onMounted(() => fetchRetained('0'))
</script>

<template>
  <div class="page">
    <header class="page-header">
      <div>
        <h1 class="page-title">保留消息</h1>
        <p class="page-subtitle">查看并清理集群中的 MQTT Retained Messages</p>
      </div>
      <button @click="fetchRetained()" class="icon-btn" :disabled="loading">
        <el-icon :class="{ spin: loading }" :size="18"><Refresh /></el-icon>
      </button>
    </header>

    <!-- Prefix Filter Bar -->
    <div class="filter-bar">
      <div class="search-box">
        <el-icon class="search-icon"><Search /></el-icon>
        <input
          v-model="prefixFilter"
          placeholder="按 Topic 前缀过滤 (如 sensors/)"
          class="search-input"
          @keyup.enter="applyFilter"
        />
      </div>
      <button @click="applyFilter" class="pill-btn small" :disabled="loading">查询</button>
      <button
        v-if="prefixFilter"
        @click="prefixFilter = ''; applyFilter()"
        class="pill-btn secondary small"
        :disabled="loading"
      >
        重置
      </button>
    </div>

    <!-- Table -->
    <div class="table-container">
      <table class="table">
        <thead>
          <tr>
            <th>Topic</th>
            <th>Payload</th>
            <th width="80" class="center">QoS</th>
            <th width="90">大小</th>
            <th width="170">存储时间</th>
            <th width="70" class="center">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="msg in messages" :key="msg.topic">
            <td><code>{{ msg.topic }}</code></td>
            <td class="payload-cell">
              <code class="payload-preview" :title="msg.payload">{{ truncatePayload(msg.payload) || '(empty)' }}</code>
            </td>
            <td class="center">
              <span class="pill-badge small">QoS {{ msg.qos }}</span>
            </td>
            <td class="muted small">{{ formatBytes(msg.payloadSize) }}</td>
            <td class="muted small">{{ formatTime(msg.timestamp) }}</td>
            <td class="center">
              <button @click="deleteRetained(msg.topic)" class="icon-btn small danger" title="删除保留消息">
                <el-icon :size="16"><Delete /></el-icon>
              </button>
            </td>
          </tr>
        </tbody>
      </table>

      <div v-if="loading" class="loading">
        <div class="spinner"></div>
      </div>
      <div v-else-if="messages.length === 0" class="empty">
        暂无保留消息
      </div>
    </div>

    <!-- Cursor Pagination Controls -->
    <div class="pagination-bar">
      <div class="pagination-info">
        <span>第 {{ currentPage }} 页</span>
        <span class="muted">· 当前页 {{ messages.length }} 条</span>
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
  </div>
</template>

<style scoped>
.page {
  max-width: 1100px;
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

.spin {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

.filter-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 20px;
}

.search-box {
  position: relative;
  display: flex;
  align-items: center;
  flex: 1;
  max-width: 360px;
}

.search-icon {
  position: absolute;
  left: 14px;
  color: var(--text-tertiary);
}

.search-input {
  width: 100%;
  padding: 10px 14px 10px 40px;
  background: var(--bg-page);
  border: 1px solid var(--border-default);
  border-radius: var(--radius-pill);
  font-size: 13px;
  color: var(--text-primary);
  outline: none;
}

.search-input::placeholder {
  color: var(--text-tertiary);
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
  font-size: 12px;
  background: var(--bg-hover);
  padding: 2px 6px;
  border-radius: 4px;
}

.payload-cell {
  max-width: 320px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.payload-preview {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  vertical-align: middle;
}

.muted { color: var(--text-secondary); }
.small { font-size: 12px; }
.center { text-align: center; }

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
</style>
