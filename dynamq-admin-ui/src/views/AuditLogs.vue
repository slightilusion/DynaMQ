<script setup>
import { ref, onMounted, computed } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import api, { getApiErrorMessage } from '../api'

const loading = ref(true)
const entries = ref([])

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

const outcomeBadgeClass = (outcome) => {
  if (outcome === 'SUCCESS') return 'success'
  if (outcome === 'DENIED') return 'warning'
  return 'danger'
}

const methodBadgeClass = (method) => {
  if (method === 'DELETE') return 'danger'
  if (method === 'POST') return 'success'
  return ''
}

const fetchAuditLogs = async (cursor = currentCursor.value) => {
  try {
    loading.value = true
    const { data } = await api.getAuditLogs({ cursor, limit: pageSize.value })
    entries.value = data.entries || []
    currentCursor.value = cursor
    nextCursor.value = data.nextCursor ?? data.cursor ?? '0'
    hasMore.value = Boolean(data.hasMore) && nextCursor.value !== '0'
  } catch (error) {
    ElMessage.error(getApiErrorMessage(error, '加载审计日志失败'))
  } finally {
    loading.value = false
  }
}

const goToFirstPage = () => {
  cursorHistory.value = []
  fetchAuditLogs('0')
}

const goToPrevPage = () => {
  if (cursorHistory.value.length === 0) return
  const prevCursor = cursorHistory.value.pop()
  fetchAuditLogs(prevCursor)
}

const goToNextPage = () => {
  if (!hasMore.value) return
  cursorHistory.value.push(currentCursor.value)
  fetchAuditLogs(nextCursor.value)
}

const onPageSizeChange = () => {
  goToFirstPage()
}

onMounted(() => fetchAuditLogs('0'))
</script>

<template>
  <div class="page">
    <header class="page-header">
      <div>
        <h1 class="page-title">审计日志</h1>
        <p class="page-subtitle">记录所有管理平面变更操作 (POST / PUT / DELETE) 的操作轨迹（按时间倒序）</p>
      </div>
      <button @click="fetchAuditLogs()" class="icon-btn" :disabled="loading">
        <el-icon :class="{ spin: loading }" :size="18"><Refresh /></el-icon>
      </button>
    </header>

    <!-- Table -->
    <div class="table-container">
      <table class="table">
        <thead>
          <tr>
            <th width="170">时间</th>
            <th width="150">操作者 / 角色</th>
            <th width="90" class="center">方法</th>
            <th>路径 / 目标资源</th>
            <th width="80" class="center">状态码</th>
            <th width="100" class="center">结果</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="entry in entries" :key="entry.id || (entry.timestamp + entry.path)">
            <td class="muted small">{{ formatTime(entry.timestamp) }}</td>
            <td>
              <div class="actor-cell">
                <span class="actor-name">{{ entry.actor || 'unknown' }}</span>
                <span class="role-tag">{{ entry.role || 'NONE' }}</span>
              </div>
            </td>
            <td class="center">
              <span :class="['pill-badge', 'small', methodBadgeClass(entry.method)]">
                {{ entry.method }}
              </span>
            </td>
            <td>
              <code>{{ entry.path }}</code>
              <div v-if="entry.resource" class="resource-sub">{{ entry.resource }}</div>
            </td>
            <td class="center"><code>{{ entry.statusCode }}</code></td>
            <td class="center">
              <span :class="['pill-badge', 'small', outcomeBadgeClass(entry.outcome)]">
                {{ entry.outcome }}
              </span>
            </td>
          </tr>
        </tbody>
      </table>

      <div v-if="loading" class="loading">
        <div class="spinner"></div>
      </div>
      <div v-else-if="entries.length === 0" class="empty">
        暂无审计日志记录
      </div>
    </div>

    <!-- Cursor Pagination Controls -->
    <div class="pagination-bar">
      <div class="pagination-info">
        <span>第 {{ currentPage }} 页</span>
        <span class="muted">· 当前页 {{ entries.length }} 条</span>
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
  max-width: 1150px;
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

.actor-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.actor-name {
  font-weight: 600;
  font-size: 13px;
}

.role-tag {
  font-size: 11px;
  color: var(--text-secondary);
  font-family: var(--font-mono);
}

.resource-sub {
  margin-top: 4px;
  font-size: 11px;
  color: var(--text-tertiary);
  font-family: var(--font-mono);
}

.muted { color: var(--text-secondary); }
.small { font-size: 12px; }
.center { text-align: center; }

.pill-badge.small {
  padding: 4px 10px;
  font-size: 11px;
}

.pill-badge.warning {
  background: rgba(245, 158, 11, 0.15);
  color: var(--warning, #d97706);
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
