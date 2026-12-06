<script setup lang="ts">
import { ref, computed, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getDcaPlan, updateDcaPlan, deleteDcaPlan, executeDcaPlan, type DcaPlanVO } from '@/api/dca'
import { listExchangeRates } from '@/api/exchangeRate'
import { listTransactions, type TransactionItem } from '@/api/transaction'
import PageStateComp from '@/components/shared/PageState.vue'
import ToastNotification from '@/components/shared/ToastNotification.vue'
import DcaExecuteSheet from '@/components/dca/DcaExecuteSheet.vue'
import DcaPlanSheet from '@/components/dca/DcaPlanSheet.vue'

const route = useRoute()
const router = useRouter()

// Toast 通知（写操作失败必须可见，禁止静默失败）
const toastMsg = ref<string | null>(null)
const toastType = ref<'success' | 'error' | 'info'>('error')
function showToast(msg: string, type: 'success' | 'error' | 'info' = 'error') {
  toastMsg.value = msg
  toastType.value = type
}

const pageState = ref<'loading' | 'ready' | 'empty' | 'error'>('loading')
const plan = ref<DcaPlanVO | null>(null)

// 加密币定投：金额口径是 USDT，展示层换算人民币
const isCrypto = computed(() => plan.value?.tradingMarket === 'crypto')
const usdCny = ref<number | null>(null)
onMounted(async () => {
  try {
    const rates = await listExchangeRates()
    usdCny.value = rates.find((r) => r.pair === 'USD/CNY')?.rate ?? null
  } catch {
    usdCny.value = null
  }
})
const dcaTransactions = ref<TransactionItem[]>([])

// Sheet state
const showExecuteSheet = ref(false)
const showEditSheet = ref(false)
const showDeleteConfirm = ref(false)
const updating = ref(false)

const planId = computed(() => route.params.id as string)

async function loadData() {
  pageState.value = 'loading'
  try {
    const p = await getDcaPlan(planId.value)
    plan.value = p

    // Fetch transactions for this holding and filter by source === 'dca'
    const allTxs = await listTransactions(p.holdingId)
    // Filter by dca plan
    dcaTransactions.value = allTxs.filter(tx => tx.source === 'dca' && tx.dcaPlanId === p.id)
  } catch (e) {
    console.error('加载定投计划详情失败:', e)
    pageState.value = 'error'
    return
  }
  pageState.value = 'ready'
}

watch(() => route.params.id, (newId) => {
  if (newId && route.name === 'dca-plan-detail') loadData()
})

onMounted(loadData)

function goBack() {
  router.back()
}

function goHome() {
  router.push({ name: 'home' })
}

// === Status helpers ===
const statusInfo = computed(() => {
  if (!plan.value) return { label: '', icon: '' }
  switch (plan.value.status) {
    case 'active':
      return { label: '进行中', icon: 'play_arrow' }
    case 'paused':
      return { label: '已暂停', icon: 'pause' }
    case 'ended':
      return { label: '已终止', icon: 'stop' }
    default:
      return { label: plan.value.status, icon: 'circle' }
  }
})

const frequencyLabel = computed(() => {
  if (!plan.value) return ''
  switch (plan.value.frequency) {
    case 'daily': return '每日'
    case 'weekly': return '每周'
    case 'biweekly': return '双周'
    case 'monthly': return '每月'
    default: return plan.value.frequency
  }
})

const dayLabel = computed(() => {
  if (!plan.value || plan.value.day == null) return '--'
  if (plan.value.frequency === 'weekly' || plan.value.frequency === 'biweekly') {
    const labels = ['', '周一', '周二', '周三', '周四', '周五', '周六', '周日']
    return labels[plan.value.day] || `周${plan.value.day}`
  }
  return `每月${plan.value.day}日`
})

// === Actions ===
// 2026-12-05 用户口径：加密币按 USDT 展示，数值直接取交易记录里的原始报价（quote*），
// 不拿人民币 ÷ 今天汇率倒推——那样汇率一变历史成本就漂移。
const investedUsdt = computed(() => {
  if (!isCrypto.value) return null
  const sum = dcaTransactions.value.reduce((s, t) => s + (t.quoteTotal ?? 0), 0)
  return sum > 0 ? sum : null
})

const avgCost = computed(() => {
  const invested = investedUsdt.value
  if (!plan.value || plan.value.totalShares === 0) return '0.0000'
  // 加密币：USDT 口径成本 ÷ 币数；基金：人民币
  const base = isCrypto.value && invested !== null ? invested : plan.value.totalInvested
  return (base / plan.value.totalShares)
    .toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
})

/** 交易里的 USDT 原值；没有 quote 字段时回退人民币 */
function txUsdt(tx: any, field: 'price' | 'total'): number | null {
  if (!isCrypto.value) return null
  const q = field === 'price' ? tx.quotePrice : tx.quoteTotal
  return q != null ? q : null
}

function handleExecute() {
  showExecuteSheet.value = true
}

function handleExecuted() {
  showExecuteSheet.value = false
  loadData()
}

/** 编辑保存成功 → 关闭弹层并刷新（下次执行日可能已重算） */
function handleEdited() {
  showEditSheet.value = false
  loadData()
}

async function handlePauseResume() {
  if (!plan.value) return
  updating.value = true
  try {
    const newStatus = plan.value.status === 'active' ? 'paused' : 'active'
    await updateDcaPlan(plan.value.id, { status: newStatus })
    await loadData()
  } catch (e: any) {
    console.error('操作失败:', e)
    showToast(e?.message || '暂停/恢复操作失败，请重试', 'error')
  } finally {
    updating.value = false
  }
}

async function handleEnd() {
  if (!plan.value) return
  updating.value = true
  try {
    await updateDcaPlan(plan.value.id, { status: 'ended' })
    await loadData()
  } catch (e: any) {
    console.error('终止失败:', e)
    // 终止失败必须让用户知道定投仍在运行（否则会继续真金扣款）
    showToast(e?.message || '终止定投失败，定投仍在运行，请重试', 'error')
  } finally {
    updating.value = false
  }
}

async function handleDelete() {
  if (!plan.value) return
  updating.value = true
  try {
    await deleteDcaPlan(plan.value.id)
    router.back()
  } catch (e: any) {
    console.error('删除失败:', e)
    showToast(e?.message || '删除计划失败，请重试', 'error')
  } finally {
    updating.value = false
    showDeleteConfirm.value = false
  }
}

function formatAmount(n: number): string {
  return n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

function formatQuantity(n: number): string {
  return n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 8 })
}
</script>

<template>
  <div class="min-h-screen bg-page-bg">
    <ToastNotification :message="toastMsg" :type="toastType" @close="toastMsg = null" />
    <!-- Header — 统一 -->
    <header class="flex items-center justify-between px-gutter h-14 sticky top-0 z-50 bg-card-bg border-b border-border-light/40">
      <button @click="goBack" class="w-10 h-10 flex items-center justify-center -ml-2 active:opacity-80">
        <span class="material-symbols-outlined text-text-secondary">arrow_back</span>
      </button>
      <div class="flex-1 text-center">
        <h1 class="font-body text-md font-medium text-text-primary">定投计划</h1>
      </div>
      <button @click="goHome" class="w-10 h-10 flex items-center justify-center active:opacity-80 transition-opacity">
        <span class="material-symbols-outlined text-text-secondary">home</span>
      </button>
    </header>

    <!-- Page State -->
    <PageStateComp v-if="pageState !== 'ready'" :state="pageState" @retry="loadData" />

    <!-- Main Content -->
    <main
      v-if="pageState === 'ready' && plan"
      class="pt-4 pb-32 px-gutter space-y-md"
    >
      <!-- Holding Name + Status -->
      <div class="flex items-start gap-sm px-gutter">
        <div class="flex-1 min-w-0">
          <h2 class="font-display text-xl text-text-primary truncate">{{ plan.holdingName }}</h2>
          <p class="font-body text-xs text-text-tertiary">{{ plan.holdingCode }}</p>
        </div>
        <span
          class="shrink-0 flex items-center gap-[2px] px-sm py-0.5 rounded-full font-body text-xs font-medium whitespace-nowrap"
          :class="plan?.status === 'active' ? 'bg-brand-light text-brand' : plan?.status === 'paused' ? 'bg-yellow-500/10 text-yellow-500' : 'bg-card-alt text-text-secondary'"
        >
          <span class="material-symbols-outlined text-[12px]">{{ statusInfo.icon }}</span>
          {{ statusInfo.label }}
        </span>
      </div>

      <!-- 节假日数据缺失提示：缺数据时定投会被暂停（2026-12-06） -->
      <div v-if="plan.calendarReady === false"
           class="mx-gutter flex items-start gap-2 px-md py-3 rounded-xl bg-error/10 text-error">
        <span class="material-symbols-outlined text-base">event_busy</span>
        <div class="flex-1">
          <p class="font-body text-xs font-medium">该市场缺少本年度节假日数据，定投已暂停</p>
          <p class="font-body text-[11px] opacity-80 mt-0.5">请联系管理员同步节假日日历（每年 12 月更新下一年）</p>
        </div>
      </div>

      <!-- Summary Cards: 2x2 Grid -->
      <section class="grid grid-cols-2 gap-md px-gutter">
        <div class="bg-card-bg rounded-xl p-lg card-shadow border border-border-light/40">
          <p class="font-body text-xs text-text-tertiary mb-1">累计投入</p>
          <p class="font-display text-lg font-semibold text-brand">
            <template v-if="investedUsdt !== null">{{ formatAmount(investedUsdt) }} <span class="text-xs">USDT</span></template>
            <template v-else>¥{{ formatAmount(plan.totalInvested) }}</template>
          </p>
          <p v-if="investedUsdt !== null" class="font-body text-[10px] text-text-tertiary mt-0.5">≈ ¥{{ formatAmount(plan.totalInvested) }}</p>
        </div>
        <div class="bg-card-bg rounded-xl p-lg card-shadow border border-border-light/40">
          <p class="font-body text-xs text-text-tertiary mb-1">累计期数</p>
          <p class="font-display text-lg font-semibold text-text-primary">
            {{ plan.totalExecutions }}<span class="text-xs ml-1">期</span>
          </p>
        </div>
        <div class="bg-card-bg rounded-xl p-lg card-shadow border border-border-light/40">
          <p class="font-body text-xs text-text-tertiary mb-1">平均成本<span class="ml-1">/ {{ isCrypto ? '枚' : '份' }}</span></p>
          <p class="font-display text-lg font-semibold text-text-primary tabular-nums">
            <template v-if="isCrypto && investedUsdt !== null">{{ avgCost }} <span class="text-xs">USDT</span></template>
            <template v-else>¥{{ avgCost }}</template>
          </p>
        </div>
        <div class="bg-card-bg rounded-xl p-lg card-shadow border border-border-light/40">
          <p class="font-body text-xs text-text-tertiary mb-1">累计买入份额<span class="ml-1">/ {{ isCrypto ? '枚' : '份' }}</span></p>
          <p class="font-display text-lg font-semibold text-text-primary tabular-nums">
            {{ formatQuantity(plan.totalShares) }}
          </p>
        </div>
      </section>

      <!-- Plan Info -->
      <section class="mx-gutter bg-card-bg rounded-xl p-lg card-shadow border border-border-light/40 space-y-sm">
        <div class="flex items-center justify-between mb-sm">
          <h3 class="font-body text-sm font-medium text-text-primary">计划信息</h3>
          <button
            v-if="plan.status !== 'ended'"
            class="flex items-center gap-1 h-8 pl-2 pr-3 rounded-lg bg-card-alt text-text-secondary active:scale-95 transition-all"
            @click="showEditSheet = true"
          >
            <span class="material-symbols-outlined text-[16px]">edit</span>
            <span class="font-body text-xs font-medium">编辑</span>
          </button>
        </div>
        <div class="flex justify-between items-center border-b border-border-light pb-2">
          <span class="font-body text-xs text-text-tertiary">每期金额</span>
          <span class="font-body text-sm text-text-primary">
            <template v-if="isCrypto">{{ formatAmount(plan.amount) }} USDT<template v-if="usdCny">（≈¥{{ formatAmount(plan.amount * usdCny) }}）</template></template>
            <template v-else>¥{{ formatAmount(plan.amount) }}</template>
          </span>
        </div>
        <div class="flex justify-between items-center border-b border-border-light pb-2">
          <span class="font-body text-xs text-text-tertiary">频率</span>
          <span class="font-body text-sm text-text-primary">{{ frequencyLabel }}</span>
        </div>
        <div class="flex justify-between items-center border-b border-border-light pb-2">
          <span class="font-body text-xs text-text-tertiary">扣款日</span>
          <span class="font-body text-sm text-text-primary">{{ dayLabel }}</span>
        </div>
        <div class="flex justify-between items-center border-b border-border-light pb-2">
          <span class="font-body text-xs text-text-tertiary">下次执行</span>
          <span class="font-body text-sm text-text-primary">{{ plan.nextExecutionDate || '--' }}</span>
        </div>
        <div class="flex justify-between items-center">
          <span class="font-body text-xs text-text-tertiary">开始日期</span>
          <span class="font-body text-sm text-text-primary">{{ plan.startedAt }}</span>
        </div>
      </section>

      <!-- Execution History Table -->
      <section class="mx-gutter bg-card-bg rounded-xl p-lg card-shadow border border-border-light/40">
        <h3 class="font-body text-sm font-medium text-text-primary mb-md">执行记录</h3>
        <div v-if="dcaTransactions.length === 0" class="text-center py-lg">
          <span class="text-3xl block mb-sm text-text-tertiary/40">📋</span>
          <p class="font-body text-sm text-text-tertiary">暂无执行记录</p>
        </div>
        <div v-else class="space-y-xs">
          <div
            v-for="tx in dcaTransactions"
            :key="tx.id"
            class="flex items-center justify-between py-sm border-b border-border-light last:border-b-0"
          >
            <div>
              <p class="font-body text-sm text-text-primary">{{ tx.date }}</p>
              <p class="font-body text-xs text-text-tertiary">
                <template v-if="txUsdt(tx, 'price') !== null">@ {{ formatQuantity(txUsdt(tx, 'price')!) }} USDT</template>
                <template v-else>@ ¥{{ formatAmount(tx.price) }}</template>
              </p>
            </div>
            <div class="text-right">
              <p class="font-body text-sm text-text-primary">
                <template v-if="txUsdt(tx, 'total') !== null">{{ formatQuantity(txUsdt(tx, 'total')!) }} USDT</template>
                <template v-else>¥{{ formatAmount(tx.total) }}</template>
              </p>
              <p class="font-body text-xs text-text-tertiary">{{ formatQuantity(tx.quantity) }} {{ isCrypto ? '枚' : '份' }}</p>
            </div>
          </div>
        </div>
      </section>

      <!-- Action Buttons -->
      <section class="px-gutter space-y-sm">
        <button
          v-if="plan.status === 'active'"
          class="w-full h-[52px] rounded-xl bg-brand text-white shadow-card font-body font-medium text-md transition-all active:scale-[0.98] flex items-center justify-center gap-sm"
          @click="handleExecute"
        >
          <span class="material-symbols-outlined">play_arrow</span>
          <span>执行一期</span>
        </button>

        <div class="grid grid-cols-2 gap-sm">
          <button
            class="h-[52px] rounded-xl bg-card-alt text-text-secondary font-body font-medium text-md transition-all active:scale-[0.98] flex items-center justify-center gap-sm disabled:opacity-50"
            :disabled="updating"
            @click="handlePauseResume"
          >
            <span class="material-symbols-outlined">
              {{ plan.status === 'active' ? 'pause' : 'play_arrow' }}
            </span>
            <span>{{ plan.status === 'active' ? '暂停' : '恢复' }}</span>
          </button>

          <button
            v-if="plan.status !== 'ended'"
            class="h-[52px] rounded-xl bg-card-alt text-text-secondary font-body font-medium text-md transition-all active:scale-[0.98] flex items-center justify-center gap-sm disabled:opacity-50"
            :disabled="updating"
            @click="handleEnd"
          >
            <span class="material-symbols-outlined">stop</span>
            <span>终止</span>
          </button>
        </div>

        <button
          class="w-full h-[52px] rounded-xl bg-error/10 text-error font-body font-medium text-md transition-all active:scale-[0.98] flex items-center justify-center gap-sm disabled:opacity-50"
          :disabled="updating"
          @click="showDeleteConfirm = true"
        >
          <span class="material-symbols-outlined">delete</span>
          <span>删除计划</span>
        </button>
      </section>

      <!-- Bottom decoration -->
      <div class="relative w-full rounded-2xl overflow-hidden py-md px-gutter">
        <p class="text-text-tertiary font-body text-xs text-center italic">
          &ldquo;时间是最好的朋友&rdquo;
        </p>
      </div>
    </main>

    <!-- === Edit Sheet === -->
    <Teleport to="body">
      <Transition name="fade">
        <div v-if="showEditSheet" class="fixed inset-0 z-modal-backdrop bg-black/40" @click="showEditSheet = false"></div>
      </Transition>
      <Transition name="scale-up">
        <div v-if="showEditSheet" class="fixed inset-0 z-modal flex items-center justify-center px-gutter" @click.self="showEditSheet = false">
          <DcaPlanSheet
            v-if="plan"
            :holding-id="plan.holdingId"
            :holding-name="plan.holdingName"
            :holding-code="plan.holdingCode"
            :trading-market="plan.tradingMarket"
            :plan="plan"
            @close="showEditSheet = false"
            @saved="handleEdited"
          />
        </div>
      </Transition>
    </Teleport>

    <!-- === Execute Sheet === -->
    <Teleport to="body">
      <Transition name="fade">
        <div v-if="showExecuteSheet" class="fixed inset-0 z-modal-backdrop bg-black/40" @click="showExecuteSheet = false"></div>
      </Transition>
      <Transition name="scale-up">
        <div v-if="showExecuteSheet" class="fixed inset-0 z-modal flex items-center justify-center px-gutter" @click.self="showExecuteSheet = false">
          <DcaExecuteSheet
            :plan-id="planId"
            :holding-name="plan?.holdingName || ''"
            :amount="plan?.amount || 0"
            :trading-market="plan?.tradingMarket || 'fund'"
            @close="showExecuteSheet = false"
            @executed="handleExecuted"
          />
        </div>
      </Transition>
    </Teleport>

    <!-- === Delete Confirm Dialog === -->
    <Teleport to="body">
      <Transition name="fade">
        <div v-if="showDeleteConfirm" class="fixed inset-0 z-modal-backdrop bg-black/40" @click="showDeleteConfirm = false"></div>
      </Transition>
      <Transition name="scale-up">
        <div v-if="showDeleteConfirm"
             class="fixed inset-0 z-modal flex items-center justify-center"
             @click.self="showDeleteConfirm = false">
          <div class="bg-card-bg rounded-2xl px-xl py-lg mx-gutter max-w-sm w-full shadow-overlay">
            <div class="flex flex-col items-center text-center">
              <div class="w-12 h-12 rounded-full bg-error/10 flex items-center justify-center mb-md">
                <span class="material-symbols-outlined text-2xl text-error">delete_forever</span>
              </div>
              <h3 class="font-body text-md font-medium text-text-primary mb-sm">确认删除</h3>
              <p class="font-body text-sm text-text-secondary mb-xl">删除后定投计划数据将不可恢复，确定要继续吗？</p>
              <div class="flex gap-md w-full">
                <button
                  class="flex-1 h-12 rounded-xl bg-card-alt text-text-secondary font-body font-medium text-md transition-colors active:scale-[0.98]"
                  @click="showDeleteConfirm = false"
                >
                  取消
                </button>
                <button
                  class="flex-1 h-12 rounded-xl bg-error text-white font-body font-medium text-md transition-colors active:scale-[0.98] flex items-center justify-center gap-sm disabled:opacity-50"
                  :disabled="updating"
                  @click="handleDelete"
                >
                  <span class="material-symbols-outlined">delete</span>
                  <span>{{ updating ? '删除中...' : '删除' }}</span>
                </button>
              </div>
            </div>
          </div>
        </div>
      </Transition>
    </Teleport>
  </div>
</template>

<style scoped>
.fade-enter-active { transition: opacity 0.2s ease; }
.fade-leave-active { transition: opacity 0.15s ease; }
.fade-enter-from,
.fade-leave-to { opacity: 0; }

.slide-up-enter-active { transition: transform 0.3s cubic-bezier(0.32, 0.72, 0, 1); }
.slide-up-leave-active { transition: transform 0.2s ease; }
.slide-up-enter-from { transform: translateY(100%); }
.slide-up-leave-to { transform: translateY(100%); }

.scale-up-enter-active { transition: transform 0.2s ease, opacity 0.2s ease; }
.scale-up-leave-active { transition: transform 0.15s ease, opacity 0.15s ease; }
.scale-up-enter-from { transform: scale(0.9); opacity: 0; }
.scale-up-leave-to { transform: scale(0.9); opacity: 0; }
</style>
