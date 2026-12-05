<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import BottomNav from '@/components/shared/BottomNav.vue'

const route = useRoute()

const showBottomNav = computed(() => {
  return route.meta.level === 1
})

// 登录页隐藏导航
const showAppNav = computed(() => {
  return String(route.name) !== 'login'
})

// 二级详情页排除 KeepAlive 缓存，使用组件名（PascalCase）而非路由名
// TradeAddPage 必须排除：提交成功后 formState 停在 submitting，
// 若被缓存，再次进入「添加交易」按钮仍是禁用灰态，无法连续记第二笔（2026-12-05 修复）
const excludePages = ['HoldingDetailPage', 'DividendHistoryPage', 'TransactionListPage', 'TradeAddPage']
</script>

<template>
  <div class="min-h-screen bg-page-bg">
    <!-- 背景氛围层：晨光渐变（fixed 置于内容之下） -->
    <div class="bg-ambient fixed inset-0 -z-10 pointer-events-none" aria-hidden="true"></div>
    <template v-if="showAppNav">
      <router-view v-slot="{ Component }">
        <KeepAlive :exclude="excludePages">
          <component :is="Component" />
        </KeepAlive>
      </router-view>
      <BottomNav v-if="showBottomNav" />
    </template>
    <template v-else>
      <router-view />
    </template>
  </div>
</template>
