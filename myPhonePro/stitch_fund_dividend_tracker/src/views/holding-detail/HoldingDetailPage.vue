<script setup lang="ts">
import { ref, computed, onMounted, onActivated, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getHolding, getForecast, deleteHolding, updateHolding, updateDividendReinvest } from '@/api/holding'
import { refreshCryptoPrices } from '@/api/crypto'
import { listTransactions } from '@/api/transaction'
import { listDcaPlans } from '@/api/dca'
import { getAccounts, type AccountItem } from '@/api/account'
import type { HoldingItem, ForecastData, UpdateHoldingReq } from '@/api/holding'
import type { TransactionItem } from '@/api/transaction'
import type { DcaPlanVO } from '@/api/dca'
import PageStateComp from '@/components/shared/PageState.vue'
import ToastNotification from '@/components/shared/ToastNotification.vue'
import DcaPlanSheet from '@/components/dca/DcaPlanSheet.vue'
import DcaExecuteSheet from '@/components/dca/DcaExecuteSheet.vue'

const route = useRoute()
const router = useRouter()

// 页面状态
const pageState = ref<'loading' | 'ready' | 'empty' | 'error'>('loading')

// 标签切换
const forecastTab = ref<'12m' | '5y'>('12m')

// 进度条动画
const progressWidth = ref(0)

// API 数据
const holding = ref<HoldingItem | null>(null)

// 加密币价格刷新
const refreshing = ref(false)
const toastMsg = ref<string | null>(null)
const toastType = ref<'success' | 'error' | 'info'>('success')
function showToast(msg: string, type: 'success' | 'error' | 'info' = 'success') {
  toastMsg.value = msg
  toastType.value = type
}

async function refreshPrice() {
  if (refreshing.value) return
  refreshing.value = true
  // 兜底提示：数据源超时上限 4s/源，超过 10s 说明外网异常，先告知用户别干等
  const slowHint = setTimeout(() => showToast('数据源响应较慢，正在重试…', 'info'), 10000)
  try {
    const resp = await refreshCryptoPrices()
    if (resp.stale) {
      showToast(resp.message, 'error')
    } else if (resp.updatedHoldings === 0) {
      // 接口成功但没有可刷新的持仓（例如该币种暂无价格源），必须明确告知
      showToast('该币种暂不支持自动定价', 'info')
    } else {
      showToast(`已更新 ${resp.updatedHoldings} 个持仓`, 'success')
    }
    await loadData()
  } catch (e: any) {
    showToast(e?.message || '刷新失败', 'error')
  } finally {
    clearTimeout(slowHint)
    refreshing.value = false
  }
}
const forecast = ref<ForecastData | null>(null)
const transactions = ref<TransactionItem[]>([])

// DCA 定投
const dcaPlans = ref<DcaPlanVO[]>([])
const showCreateSheet = ref(false)
const showExecuteSheet = ref(false)
const selectedPlanId = ref('')

async function loadDcaPlans() {
  const id = route.params.id as string
  try {
    dcaPlans.value = await listDcaPlans(id)
  } catch (e) {
    console.error('加载定投计划失败:', e)
  }
}

function handleDcaSaved() {
  showCreateSheet.value = false
  loadDcaPlans()
}

function openExecuteSheet(planId: string) {
  selectedPlanId.value = planId
  showExecuteSheet.value = true
}

function handleDcaExecuted() {
  showExecuteSheet.value = false
  loadData()
}

function goToDcaPlanDetail(planId: string) {
  router.push({ name: 'dca-plan-detail', params: { id: planId } })
}

// === 异步加载数据 ===
async function loadData() {
  pageState.value = 'loading'
  const id = route.params.id as string
  try {
    const [h, f, t] = await Promise.all([
      getHolding(id),
      getForecast(id, '12m'),
      listTransactions(id),
    ])
    // 加载定投计划（单独，避免失败影响主数据）
    loadDcaPlans()
    // 账户列表（编辑弹层的归属账户用；失败不阻断）
    getAccounts().then((list: AccountItem[]) => { accounts.value = list }).catch(() => {})
    holding.value = h
    forecast.value = f
    transactions.value = t
    pageState.value = 'ready'
    // 延迟触发进度条动画
    setTimeout(() => {
      progressWidth.value = h.dividendRecoveryRate
    }, 100)
  } catch (e) {
    console.error('加载持仓详情失败:', e)
    pageState.value = 'error'
  }
}

// 监听路由参数变化，重新加载数据（解决 KeepAlive 缓存导致不同持仓间切换不刷新的问题）
watch(() => route.params.id, (newId) => {
  if (newId && route.name === 'holding-detail') loadData()
})

async function switchForecastTab(tab: '12m' | '5y') {
  forecastTab.value = tab
  const id = route.params.id as string
  try {
    forecast.value = await getForecast(id, tab)
  } catch (e) {
    console.error('加载预测数据失败:', e)
  }
}

// === 格式化展示值 ===
const annualDividend = computed(() => holding.value?.predictedDividend?.toLocaleString() ?? '0')
const marketValueFormatted = computed(() => {
  if (!holding.value) return '--'
  // 加密币没拿到价格时不显示市值，避免把「按成本」的数字当成实时市值
  if (isCrypto.value && holding.value.quotePrice == null) return '--'
  return holding.value.marketValue?.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) ?? '--'
})

/** 是否有可用价格（加密币看 USDT 原价，基金看净值） */
const hasPrice = computed(() => {
  if (!holding.value) return false
  return isCrypto.value ? holding.value.quotePrice != null : holding.value.latestPrice != null
})

/** 隐含汇率 = 人民币价 ÷ USDT 价，用于让「数量 × 汇率 ≈ 市值」这行算术成立 */
const impliedRate = computed(() => {
  const lp = holding.value?.latestPrice
  const qp = holding.value?.quotePrice
  if (!lp || !qp) return null
  return Number((lp / qp).toFixed(4))
})

/** 浮动盈亏 */
const profit = computed(() => {
  const h = holding.value
  if (!h || h.marketValue == null || h.cost == null || h.cost <= 0) return null
  if (isCrypto.value && !hasPrice.value) return null
  const amount = h.marketValue - h.cost
  return { amount, rate: (amount / h.cost) * 100 }
})

/** 成本折算成 USDT：优先用后端按成交汇率累加的 USDT 成本，不拿人民币 ÷ 今天汇率倒推 */
const costInUsdt = computed(() => {
  const h = holding.value
  if (!h) return null
  const shares = h.shares
  if (h.costUsdt != null && shares && shares > 0) {
    return (h.costUsdt / shares).toLocaleString('zh-CN', { maximumFractionDigits: 2 })
  }
  const cps = h.costPerShare
  const rate = impliedRate.value
  if (!cps || cps <= 0 || !rate) return null
  return (cps / rate).toLocaleString('zh-CN', { maximumFractionDigits: 2 })
})
const totalDividendFormatted = computed(() => holding.value?.totalDividendReceived?.toLocaleString() ?? '0')
const netInvestmentFormatted = computed(() => holding.value?.netInvestment?.toLocaleString() ?? '0')
const remainingRecovery = computed(() => {
  if (!holding.value) return '0'
  return (holding.value.netInvestment - holding.value.totalDividendReceived).toLocaleString()
})

// 是否有分红（用于控制分红相关 UI 的显隐）
const hasDividends = computed(() => {
  return holding.value != null && (holding.value.predictedDividend > 0 || holding.value.totalDividendReceived > 0)
})

// 成本已收回判断（costPerShare <= 0 时）
const isCostRecovered = computed(() => {
  return holding.value?.costPerShare != null && holding.value.costPerShare <= 0
})

// 息率展示：后端返回 -1 时显示"已收回"
const dividendRateDisplay = computed(() => {
  const rate = holding.value?.dividendRate
  if (rate == null) return '--'
  if (rate === -1) return '已收回'
  return rate.toFixed(2) + '%'
})
const priceDividendRateDisplay = computed(() => {
  const rate = holding.value?.priceDividendRate
  if (rate == null) return '--'
  if (rate === -1) return '已收回'
  return rate.toFixed(2) + '%'
})

// 成本展示：负值时显示"成本已收回"
const costPerShareDisplay = computed(() => {
  if (!holding.value) return '0.00'
  const v = holding.value.costPerShare
  if (v == null || v <= 0) return '成本已收回'
  // 大额成本用 2 位小数即可，精确到万分之一元没有意义
  const digits = v >= 1000 ? 2 : 4
  return '¥' + v.toLocaleString('zh-CN', { minimumFractionDigits: digits, maximumFractionDigits: digits })
})

// === 最新价格格式化 ===
// 加密币用 USDT 原价展示（quotePrice），基金/ETF 用人民币净值
const isCrypto = computed(() => holding.value?.quoteCurrency === 'USDT')

const latestPriceFormatted = computed(() => {
  if (!holding.value) return '--'
  if (isCrypto.value && holding.value.quotePrice != null) {
    return holding.value.quotePrice.toLocaleString('zh-CN', { maximumFractionDigits: 2 })
  }
  if (!holding.value.latestPrice) return '--'
  return holding.value.latestPrice.toLocaleString('zh-CN', { minimumFractionDigits: 4, maximumFractionDigits: 4 })
})

// 价格新鲜度：加密币实时刷新，基金按日
const priceAge = computed(() => {
  const s = holding.value?.priceUpdatedAt
  if (!s) return ''
  const diff = Date.now() - new Date(s).getTime()
  if (diff < 0) return ''
  const min = Math.floor(diff / 60000)
  if (min < 1) return '刚刚'
  if (min < 60) return `${min} 分钟前`
  const hours = Math.floor(min / 60)
  if (hours < 24) return `${hours} 小时前`
  return `${Math.floor(hours / 24)} 天前`
})

// === 净值日期格式化（MM-DD）===
const priceDateFormatted = computed(() => {
  if (!holding.value?.priceDate) return '--'
  const date = new Date(holding.value.priceDate)
  return `${date.getMonth() + 1}月${date.getDate()}日`
})

const sharesFormatted = computed(() => {
  if (!holding.value) return '0'
  // 加密币数量可能只有 0.00x，必须保留 8 位小数
  if (isCrypto.value) {
    return holding.value.shares.toLocaleString('zh-CN', { maximumFractionDigits: 8 })
  }
  return holding.value.shares.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
})

// === 类型映射（币种 + 资产类别）===
const typeMap: Record<string, { currency: string; currencyColor: string; typeLabel: string; typeColor: string }> = {
  fund:       { currency: '人民币', currencyColor: 'bg-[#ff7a45]', typeLabel: '基金', typeColor: 'bg-[#2f95dc]' },
  ETF:        { currency: '人民币', currencyColor: 'bg-[#ff7a45]', typeLabel: '基金', typeColor: 'bg-[#2f95dc]' },
  cny_asset:  { currency: '人民币', currencyColor: 'bg-[#ff7a45]', typeLabel: '资产', typeColor: 'bg-[#52c41a]' },
  A股:        { currency: '人民币', currencyColor: 'bg-[#ff7a45]', typeLabel: '股票', typeColor: 'bg-[#722ed1]' },
  港股:       { currency: '港币',   currencyColor: 'bg-[#eb2f96]', typeLabel: '股票', typeColor: 'bg-[#722ed1]' },
  美股:       { currency: '美元',   currencyColor: 'bg-[#13c2c2]', typeLabel: '股票', typeColor: 'bg-[#722ed1]' },
  自定义:     { currency: '人民币', currencyColor: 'bg-[#ff7a45]', typeLabel: '自定义', typeColor: 'bg-[#86909c]' },
  crypto:     { currency: 'USDT',   currencyColor: 'bg-[#f7931a]', typeLabel: '加密币', typeColor: 'bg-[#f7931a]' },
}

const typeInfo = computed(() => typeMap[String(holding.value?.type)] ?? typeMap['自定义'])
const currencyLabel = computed(() => typeInfo.value.currency)
const currencyColorClass = computed(() => typeInfo.value.currencyColor)
const typeLabel = computed(() => typeInfo.value.typeLabel)
const typeColorClass = computed(() => typeInfo.value.typeColor)

// === 分红预测图表数据 ===
const forecastSeries = computed<{ label: string; value: number }[]>(() => {
  return forecast.value?.series ?? []
})

const trendPercentage = computed(() => forecast.value?.trendPercentage ?? 0)

// 决定哪些数据点显示金额
// - 未来5年：全部显示（数据点少）
// - 近12月：>4 个点时只显示首尾 + 等距中间 2 个
function shouldShowValue(idx: number, total: number): boolean {
  if (forecastTab.value === '5y') return true
  if (total <= 4) return true
  if (idx === 0 || idx === total - 1) return true
  const gap = (total - 1) / 3
  return idx === Math.round(gap) || idx === Math.round(gap * 2)
}

// SVG 图表坐标计算
const chartPoints = computed(() => {
  const data = forecastSeries.value
  const n = data.length
  const w = 300
  const h = 80
  const padding = 10
  const maxVal = Math.max(...data.map(d => d.value))

  return data.map((d, i) => ({
    x: padding + (w - 2 * padding) * (i / Math.max(n - 1, 1)),
    y: h - ((d.value / maxVal) * (h - 20)) - 10,
    value: d.value,
    label: d.label,
  }))
})

const areaPath = computed(() => {
  const points = chartPoints.value
  if (points.length < 2) return ''
  const top = points.map((p, i) => `${i === 0 ? 'M' : 'L'}${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' ')
  return `${top} L${points[points.length - 1].x.toFixed(1)},80 L${points[0].x.toFixed(1)},80 Z`
})

const linePath = computed(() => {
  const points = chartPoints.value
  if (points.length < 2) return ''
  return points.map((p, i) => `${i === 0 ? 'M' : 'L'}${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' ')
})

// === 操作 ===
function goBack() {
  router.back()
}

function goToTradeDetail() {
  router.push({ name: 'transaction-list', params: { id: route.params.id } })
}

/** 与后端 inferTradingMarket 同一规则：QDII 基金按「中国 ∩ 美国」交易日 */
function marketOf(h: { type?: string; assetCategory?: string | null }): string {
  if (h.type === 'crypto') return 'crypto'
  if (h.type === '美股') return 'us'
  if ((h.type === 'fund' || h.type === 'ETF') && h.assetCategory === 'us_stock') return 'qdii'
  return 'china'
}

function goAddTrade() {
  router.push({ name: 'trade-add', query: { holdingId: route.params.id as string } })
}

function showDividendHistory() {
  router.push({ name: 'dividend-history', params: { id: route.params.id } })
}

const reinvestSaving = ref(false)

async function toggleDividendReinvest() {
  if (!holding.value || reinvestSaving.value) return
  reinvestSaving.value = true
  try {
    const newVal = !holding.value.dividendReinvest
    const updated = await updateDividendReinvest(route.params.id as string, newVal)
    if (holding.value) holding.value.dividendReinvest = updated.dividendReinvest
  } catch (e: any) {
    console.error('更新复投设置失败', e)
    showToast(e?.message || '更新复投设置失败', 'error')
  } finally {
    reinvestSaving.value = false
  }
}

function showEditHolding() {
  if (!holding.value) return
  editName.value = holding.value.name
  editShares.value = holding.value.shares
  editCostPerShare.value = holding.value.costPerShare
  editAlgorithm.value = (holding.value.costAlgorithm as 'diluted' | 'diluted_only' | 'weighted_avg') || 'diluted'
  editCategory.value = holding.value.assetCategory || ''
  editBuyFeeRate.value = holding.value.buyFeeRate ?? 0.15
  editSellFeeRate.value = holding.value.sellFeeRate ?? 0
  editAccountId.value = holding.value.accountId || ''
  showEditSheet.value = true
}

const showEditSheet = ref(false)
const editName = ref('')
const editShares = ref(0)
const editCostPerShare = ref(0)
const editAlgorithm = ref<'diluted' | 'diluted_only' | 'weighted_avg'>('diluted')
const editCategory = ref('')
const editBuyFeeRate = ref(0.15)
const editSellFeeRate = ref(0)
const editAccountId = ref('')
const accounts = ref<AccountItem[]>([])

/** 持仓归属账户名（编辑弹层与详情展示共用 accounts 数据） */
const holdingAccountName = computed(() => {
  const id = holding.value?.accountId
  if (!id) return ''
  return accounts.value.find((a: any) => a.id === id)?.name || ''
})

const editSaving = ref(false)

/** 编辑弹层的账户下拉按本位币过滤（与后端校验同一条规则） */
const editAvailableAccounts = computed(() =>
  accounts.value.filter((a: any) =>
    isCrypto.value ? a.baseCurrency === 'USDT' : a.baseCurrency !== 'USDT'
  )
)

// 打开编辑时若未归属，默认选中第一个匹配账户（资产必须归属账户）
watch([editAvailableAccounts, showEditSheet], ([list, show]) => {
  if (show && !editAccountId.value && list.length) editAccountId.value = list[0].id
}, { immediate: true })

async function saveEditHolding() {
  if (!holding.value) return
  editSaving.value = true
  try {
    const req: UpdateHoldingReq = {
      name: editName.value || undefined,
      shares: editShares.value,
      costPerShare: editCostPerShare.value,
      costAlgorithm: editAlgorithm.value,
      assetCategory: editCategory.value || undefined,
      buyFeeRate: editBuyFeeRate.value,
      sellFeeRate: editSellFeeRate.value,
      accountId: editAccountId.value,
    }
    await updateHolding(route.params.id as string, req)
    showEditSheet.value = false
    await loadData()
  } catch (e: any) {
    console.error('保存失败:', e)
    showToast(e?.message || '保存失败，请重试', 'error')
  } finally {
    editSaving.value = false
  }
}

const showDeleteConfirm = ref(false)

async function confirmDelete() {
  showDeleteConfirm.value = true
}

async function doDelete() {
  try {
    await deleteHolding(route.params.id as string)
    router.push('/')
  } catch (e: any) {
    console.error('删除失败:', e)
    showToast(e?.message || '删除持仓失败，请重试', 'error')
  } finally {
    showDeleteConfirm.value = false
  }
}

function handleRetry() {
  loadData()
}

onMounted(loadData)

// KeepAlive 缓存重新激活时刷新数据
onActivated(() => {
  loadData()
})
</script>

<template>
  <div class="min-h-screen bg-page-bg">
    <!-- 自定义固定顶栏 -->
    <header class="fixed top-0 w-full z-50 bg-card-bg border-b border-border-light/40">
      <div class="flex items-center justify-between px-gutter h-14 w-full max-w-[600px] mx-auto">
        <button
          class="w-10 h-10 flex items-center justify-center -ml-2 active:opacity-80 transition-opacity"
          @click="goBack"
        >
          <span class="material-symbols-outlined text-text-secondary">arrow_back</span>
        </button>
        <h1 class="font-body text-md font-medium text-text-primary">持仓详情</h1>
        <button
          class="w-10 h-10 flex items-center justify-center active:opacity-80 transition-opacity"
          @click="router.push('/')"
        >
          <span class="material-symbols-outlined text-text-secondary">home</span>
        </button>
      </div>
    </header>

    <!-- 页面状态 -->
    <PageStateComp v-if="pageState !== 'ready'" :state="pageState" @retry="handleRetry" />

    <!-- 主内容 -->
    <main
      v-if="pageState === 'ready' && holding"
      class="pt-20 pb-8 px-gutter space-y-md max-w-[600px] mx-auto"
    >
      <!-- 持仓名称 + 类型注释 -->
      <div v-if="holding" class="flex items-baseline justify-between px-sm">
        <div class="flex items-baseline gap-2 flex-wrap">
          <h2 class="font-body text-lg font-medium text-text-primary">{{ holding.name }}</h2>
          <div class="flex items-center gap-2 font-body text-xs text-text-tertiary">
            <span class="flex items-center gap-0.5">
              <span class="inline-block w-[6px] h-[6px] rounded-full" :class="currencyColorClass"></span>
              {{ currencyLabel }}
            </span>
            <span class="flex items-center gap-0.5">
              <span class="inline-block w-[6px] h-[6px] rounded-full" :class="typeColorClass"></span>
              {{ typeLabel }}
            </span>
          </div>
        </div>
      </div>

      <!-- Hero 主卡：年分红 + 累计分红 + 息率 -->
      <section v-if="!isCrypto" class="bg-card-bg rounded-xl p-lg card-shadow border border-border-light/40 relative overflow-hidden">
        <div class="absolute -right-8 -top-8 w-40 h-40 rounded-full bg-brand-light/40 pointer-events-none"></div>
        <div class="relative z-10">
          <!-- 预测年分红 和 累计已获分红 并排 -->
          <div class="grid grid-cols-2 gap-md">
            <div>
              <p class="font-body text-xs text-text-tertiary mb-1">预测年分红</p>
              <div class="flex items-baseline gap-1">
                <span class="font-display text-3xl font-semibold text-text-primary leading-none">{{ annualDividend }}</span>
                <span class="font-body text-sm text-text-tertiary">元</span>
              </div>
            </div>
            <div>
              <p class="font-body text-xs text-text-tertiary mb-1">累计已获分红</p>
              <div class="flex items-baseline gap-1">
                <span class="font-display text-xl font-semibold text-text-primary leading-none mt-[5px]">{{ totalDividendFormatted }}</span>
                <span class="font-body text-sm text-text-tertiary mt-[5px]">元</span>
              </div>
            </div>
          </div>
          <!-- 息率双列：内联在数字下方 -->
            <div v-if="hasDividends" class="flex items-center gap-3 mt-md pt-md border-t border-border-light/40">
            <div class="flex items-center gap-1">
              <span class="font-body text-[10px] text-text-tertiary">成本息率</span>
              <span class="font-display text-xs font-semibold"
                    :class="holding.dividendRate === -1 ? 'text-success' : 'text-brand'">
                {{ dividendRateDisplay }}
              </span>
            </div>
            <span class="w-px h-3 bg-border-light"></span>
            <div class="flex items-center gap-1">
              <span class="font-body text-[10px] text-text-tertiary">股价息率</span>
              <span class="font-display text-xs font-semibold"
                    :class="holding.priceDividendRate === -1 ? 'text-success' : 'text-brand'">
                {{ priceDividendRateDisplay }}
              </span>
            </div>
          </div>
        </div>
      </section>

      <!-- Hero 副卡：市值 + 成本 + 份额等辅助数据 -->
      <section class="bg-card-bg rounded-xl p-md card-shadow border border-border-light/40">
        <div class="grid grid-cols-[1fr_auto_1fr] gap-0">
          <div class="pr-md">
            <p class="font-body text-xs text-text-tertiary">总市值</p>
            <p class="font-display text-md font-semibold text-text-primary mt-0.5 whitespace-nowrap">
              <template v-if="marketValueFormatted === '--'">--</template>
              <template v-else>¥{{ marketValueFormatted }}<span class="font-body text-xs text-text-tertiary ml-0.5">元</span></template>
            </p>
            <p v-if="profit" class="font-body text-[11px] mt-0.5 whitespace-nowrap"
               :class="profit.amount >= 0 ? 'text-pos' : 'text-neg'">
              {{ profit.amount >= 0 ? '+' : '-' }}¥{{ Math.abs(profit.amount).toFixed(2) }}
              <span class="text-text-tertiary">（{{ profit.rate >= 0 ? '+' : '' }}{{ profit.rate.toFixed(2) }}%）</span>
            </p>
            <p v-else-if="isCrypto && !hasPrice" class="font-body text-[10px] text-text-tertiary mt-0.5">暂无价格，暂按成本记</p>
          </div>
          <div class="w-px bg-border-light/60"></div>
          <div class="pl-md min-w-0">
            <p class="font-body text-xs text-text-tertiary">
              {{ !hasPrice ? '暂无价格' : (isCrypto ? (priceAge ? `价格 ${priceAge}` : '实时价格') : priceDateFormatted + ' 收盘价') }}
            </p>
            <p class="font-display text-sm font-semibold text-text-primary truncate mt-[6px]">
              {{ !hasPrice ? '--' : (isCrypto ? `${latestPriceFormatted} USDT` : `¥${latestPriceFormatted} × ${sharesFormatted}份`) }}
            </p>
            <p v-if="isCrypto && hasPrice" class="font-body text-[11px] text-text-tertiary mt-0.5">
              汇率 1 USDT ≈ {{ impliedRate }} CNY
            </p>
            <button v-if="isCrypto"
                    class="mt-1 inline-flex items-center gap-0.5 font-body text-[11px] text-brand active:opacity-70 disabled:opacity-50"
                    :disabled="refreshing"
                    @click="refreshPrice">
              <span class="material-symbols-outlined text-[13px]" :class="{ 'animate-spin': refreshing }">refresh</span>
              {{ refreshing ? '刷新中' : '刷新价格' }}
            </button>
          </div>
        </div>
        <div class="my-md h-px bg-border-light/60"></div>
        <div class="grid grid-cols-[1fr_auto_1fr] gap-0">
          <div class="pr-md">
            <p class="font-body text-xs text-text-tertiary">持仓数量</p>
            <p class="font-display text-md font-semibold text-text-primary mt-0.5">
              {{ sharesFormatted }}<span class="font-body text-xs text-text-tertiary ml-0.5">{{ isCrypto ? '枚' : '份' }}</span>
            </p>
          </div>
          <div class="w-px bg-border-light/60"></div>
          <div class="pl-md">
            <p class="font-body text-xs text-text-tertiary">
              当前成本
              <span v-if="holding.costEstimated"
                    class="ml-1 text-[10px] text-[#f7931a] bg-[#f7931a]/10 px-1 py-0.5 rounded">估算</span>
            </p>
            <p class="font-display text-md font-semibold text-text-primary mt-0.5">
              {{ costPerShareDisplay }}<span v-if="holding.costPerShare > 0" class="font-body text-xs text-text-tertiary ml-0.5">{{ isCrypto ? '/枚' : '/份' }}</span>
            </p>
            <p v-if="isCrypto && costInUsdt" class="font-body text-[10px] text-text-tertiary mt-0.5">≈ {{ costInUsdt }} USDT/枚</p>
            <p v-if="holding.costEstimated" class="font-body text-[10px] text-text-tertiary mt-0.5">成本按录入价估算</p>
          </div>
        </div>
        <!-- 归属账户：让"这笔资产在哪个账户"一眼可见 -->
        <div class="flex justify-between items-center mt-md pt-md border-t border-border-light/40">
          <span class="font-body text-xs text-text-tertiary">归属账户</span>
          <span class="font-body text-sm font-medium" :class="holdingAccountName ? 'text-text-primary' : 'text-text-tertiary'">
            {{ holdingAccountName || '未归属（编辑持仓可设置）' }}
          </span>
        </div>
      </section>

      <!-- 分红回本进度 + 分红预测合并 -->
      <section v-if="hasDividends" class="bg-card-bg rounded-xl p-md card-shadow border border-border-light/40">
        <div class="flex justify-between items-center">
          <h3 class="font-body text-sm font-medium text-text-primary">分红回本进度</h3>
          <span class="font-display text-md font-semibold text-brand">{{ holding.dividendRecoveryRate }}%</span>
        </div>
        <!-- 进度条 -->
        <div class="relative w-full h-3 bg-progress-bg rounded-full overflow-hidden mt-md">
          <div
            class="absolute top-0 left-0 h-full bg-brand transition-all duration-1000 ease-out rounded-full"
            :style="{ width: progressWidth + '%' }"
          ></div>
        </div>
        <!-- 回本网格 + 复投合并为同一区域 -->
        <div class="grid grid-cols-2 gap-x-md gap-y-sm mt-md">
          <div class="flex justify-between items-center border-b border-border-light/40 pb-2">
            <span class="font-body text-xs text-text-tertiary">净投入</span>
            <span class="font-body text-sm text-text-primary">¥{{ netInvestmentFormatted }}</span>
          </div>
          <div class="flex justify-between items-center border-b border-border-light/40 pb-2">
            <span class="font-body text-xs text-text-tertiary">已收回</span>
            <span class="font-body text-sm font-medium text-brand">¥{{ totalDividendFormatted }}</span>
          </div>
          <div class="flex justify-between items-center pb-2">
            <span class="font-body text-xs text-text-tertiary">剩余待回收</span>
            <span class="font-body text-sm text-text-primary">¥{{ remainingRecovery }}</span>
          </div>
          <div class="flex justify-between items-center pb-2">
            <span class="font-body text-xs text-text-tertiary">预计回本</span>
            <span class="font-body text-sm text-text-primary">{{ holding.estimatedRecoveryYears }} 年</span>
          </div>
          <!-- 复投行：用 border-t 与上面 4 行分隔 -->
          <div v-if="holding.reinvestRecoveryYears && holding.reinvestRecoveryYears < 999"
               class="col-span-2 flex items-center justify-between pt-0 -mt-[9px] border-t border-border-light/30">
            <div class="flex items-center gap-1" style="padding-top: 4px;">
              <span class="material-symbols-outlined text-brand text-[14px]">recycling</span>
              <span class="font-body text-xs text-text-tertiary">分红复投预计</span>
            </div>
            <div class="text-right" style="padding-top: 4px;">
              <span class="font-display text-sm font-semibold text-brand">
                ~{{ holding.reinvestRecoveryYears }} 年
              </span>
              <span v-if="holding.estimatedRecoveryYears - holding.reinvestRecoveryYears > 0"
                    class="font-body text-[10px] text-success ml-1">
                节约 {{ (holding.estimatedRecoveryYears - holding.reinvestRecoveryYears).toFixed(0) }} 年
              </span>
            </div>
          </div>
        </div>

        <!-- 分隔线 + 分红预测区域 -->
        <div class="pt-md border-t border-border-light mt-md">
          <div class="flex justify-between items-center mb-3">
            <h4 class="font-body text-xs font-medium text-text-primary">分红预测</h4>
            <div class="flex bg-card-alt p-0.5 rounded-lg gap-0.5">
              <button
                class="text-[9px] px-2 py-1 rounded transition-all duration-200 font-body"
                :class="forecastTab === '12m'
                  ? 'bg-brand text-white'
                  : 'text-text-tertiary hover:text-text-primary'"
                @click="switchForecastTab('12m')"
              >
                近12月
              </button>
              <button
                class="text-[9px] px-2 py-1 rounded transition-all duration-200 font-body"
                :class="forecastTab === '5y'
                  ? 'bg-brand text-white'
                  : 'text-text-tertiary hover:text-text-primary'"
                @click="switchForecastTab('5y')"
              >
                未来5年
              </button>
            </div>
          </div>
          <!-- 时间轴：圆点 + 绝对定位连线（修复半边线问题） -->
          <div class="relative" v-if="forecastSeries.length >= 2">
            <!-- 圆点行 -->
            <div class="flex items-end justify-between h-14 mb-3 relative z-[1]">
              <div v-for="(pt, idx) in forecastSeries" :key="idx"
                   class="flex flex-col items-center gap-2 min-w-0"
                   :style="{ width: (100 / forecastSeries.length) + '%' }">
                <span v-if="shouldShowValue(idx, forecastSeries.length)"
                      class="font-body text-xs text-text-tertiary tabular-nums whitespace-nowrap font-medium"
                      style="margin-bottom: 4px;">
                  ¥{{ pt.value.toLocaleString() }}
                </span>
                <span v-else style="height: 20px; margin-bottom: 4px;"></span>
                <div class="w-2.5 h-2.5 rounded-full"
                     :class="idx === forecastSeries.length - 1 ? 'bg-brand' : 'bg-brand-dim'">
                </div>
                <span class="font-body text-[10px] text-text-tertiary">{{ pt.label }}</span>
              </div>
            </div>
            <!-- 水平连线 -->
            <div class="absolute left-0 right-0 top-[26px] h-px bg-border-light z-0"></div>
            <div class="flex items-center gap-1.5 relative z-[1] mt-1">
              <span class="text-brand text-sm">📈</span>
              <span class="font-body text-xs text-text-tertiary">预计{{ forecastTab === '5y' ? '五年' : '十二月' }}分红总额增长{{ trendPercentage }}%</span>
            </div>
          </div>
          <div v-else class="flex items-center gap-1.5 py-3">
            <span class="text-brand text-sm">📈</span>
            <span class="font-body text-xs text-text-tertiary">预计未来五年分红总额将增长{{ trendPercentage }}%</span>
          </div>
        </div>
      </section>

      <!-- 分红复投开关 -->
      <section v-if="hasDividends" class="bg-card-bg rounded-xl p-md card-shadow border border-border-light/40">
        <div class="flex items-center justify-between">
          <div>
            <h3 class="font-body text-sm font-medium text-text-primary">分红复投</h3>
            <p class="font-body text-xs text-text-tertiary mt-0.5">开启后，分红到账时自动买入该标的份额</p>
          </div>
          <button
            class="relative w-11 h-6 rounded-full transition-colors duration-200 shrink-0 ml-3"
            :class="holding?.dividendReinvest ? 'bg-brand' : 'bg-card-alt'"
            :disabled="reinvestSaving"
            @click="toggleDividendReinvest"
          >
            <span
              class="absolute top-[2px] w-5 h-5 bg-white rounded-full shadow-sm transition-transform duration-200"
              :class="holding?.dividendReinvest ? 'left-[22px]' : 'left-[2px]'"
            />
          </button>
        </div>
      </section>

      <!-- 定投计划（加密币也支持：365 天 + USDT 金额 + 交易所账户扣款） -->
      <section class="bg-card-bg rounded-xl p-md card-shadow border border-border-light/40 space-y-md">
        <div class="flex justify-between items-center">
          <h3 class="font-body text-sm font-medium text-text-primary">
            定投计划
          </h3>
        </div>
        <template v-if="dcaPlans.length > 0">
          <div
            v-for="plan in dcaPlans"
            :key="plan.id"
            class="bg-card-alt/60 rounded-lg p-md space-y-sm cursor-pointer hover:bg-card-alt transition-colors"
            @click="goToDcaPlanDetail(plan.id)"
          >
            <div class="flex justify-between items-center">
              <span class="font-body text-sm font-medium text-text-primary">
                {{ plan.frequency === 'daily' ? '每日' : plan.frequency === 'weekly' ? '每周' : plan.frequency === 'biweekly' ? '双周' : '每月' }} {{ isCrypto ? plan.amount + ' USDT' : '¥' + plan.amount }}
              </span>
              <span
                class="flex items-center gap-[2px] text-[10px] px-2 py-0.5 rounded-full whitespace-nowrap font-body"
                :class="plan.status === 'active' ? 'bg-brand-light text-brand' : plan.status === 'paused' ? 'bg-gold-soft text-gold-strong' : 'bg-card-alt text-text-tertiary'"
              >
                <span class="material-symbols-outlined text-[10px]">{{ plan.status === 'active' ? 'play_arrow' : plan.status === 'paused' ? 'pause' : 'stop' }}</span>
                {{ plan.status === 'active' ? '活跃中' : plan.status === 'paused' ? '已暂停' : '已终止' }}
              </span>
            </div>
            <div class="flex justify-between font-body text-xs text-text-tertiary">
              <span>已执行 {{ plan.totalExecutions }} 期</span>
              <span>累计 {{ isCrypto ? plan.totalInvested + ' USDT' : '¥' + plan.totalInvested.toLocaleString() }}</span>
            </div>
            <div class="flex gap-sm mt-sm">
              <button
                class="flex-1 h-8 rounded-lg bg-brand text-white text-[11px] font-medium transition-colors active:scale-95"
                @click.stop="openExecuteSheet(plan.id)"
              >
                执行一期
              </button>
              <button
                class="flex-1 h-8 rounded-lg bg-card-alt text-text-secondary text-[11px] font-medium transition-colors active:scale-95"
                @click.stop="goToDcaPlanDetail(plan.id)"
              >
                查看详情
              </button>
            </div>
          </div>
        </template>
        <button
          v-else
          class="w-full py-lg rounded-xl border-2 border-dashed border-border-light text-text-tertiary font-body text-sm hover:border-brand/50 hover:text-brand transition-colors active:scale-[0.98] flex items-center justify-center gap-2"
          @click="showCreateSheet = true"
        >
          <span class="material-symbols-outlined text-lg">add</span>
          设置定投计划
        </button>
      </section>

      <!-- 操作按钮：横排标签样式（flex 自适应，加密币 4 个 / 基金 5 个都不换行） -->
      <div class="flex gap-sm">
        <button
          class="flex-1 min-w-0 flex flex-col items-center justify-center gap-1 bg-card-bg rounded-xl py-md card-shadow border border-border-light/40 active:scale-[0.95] transition-all duration-150"
          @click="goToTradeDetail"
        >
          <span class="material-symbols-outlined text-brand text-lg">receipt_long</span>
          <span class="font-body text-[10px] font-medium text-text-primary">交易明细</span>
        </button>
        <button
          class="flex-1 min-w-0 flex flex-col items-center justify-center gap-1 bg-card-bg rounded-xl py-md card-shadow border border-border-light/40 active:scale-[0.95] transition-all duration-150"
          @click="goAddTrade"
        >
          <span class="material-symbols-outlined text-brand text-lg">add_circle</span>
          <span class="font-body text-[10px] font-medium text-text-primary">添加交易</span>
        </button>
        <button
          v-if="!isCrypto"
          class="flex-1 min-w-0 flex flex-col items-center justify-center gap-1 bg-card-bg rounded-xl py-md card-shadow border border-border-light/40 active:scale-[0.95] transition-all duration-150"
          @click="showDividendHistory"
        >
          <span class="material-symbols-outlined text-brand text-lg">history_edu</span>
          <span class="font-body text-[10px] font-medium text-text-primary">分红记录</span>
        </button>
        <button
          class="flex-1 min-w-0 flex flex-col items-center justify-center gap-1 bg-card-bg rounded-xl py-md card-shadow border border-border-light/40 active:scale-[0.95] transition-all duration-150"
          @click="showEditHolding"
        >
          <span class="material-symbols-outlined text-brand text-lg">edit_square</span>
          <span class="font-body text-[10px] font-medium text-text-primary">编辑持仓</span>
        </button>
        <button
          class="flex-1 min-w-0 flex flex-col items-center justify-center gap-1 bg-card-bg rounded-xl py-md card-shadow border border-border-light/40 active:scale-[0.95] transition-all duration-150"
          @click="confirmDelete"
        >
          <span class="material-symbols-outlined text-error text-lg">delete</span>
          <span class="font-body text-[10px] font-medium text-error">删除持仓</span>
        </button>
      </div>

      <!-- 底部 slogan 分隔线 -->
      <div class="flex items-center gap-2 pt-sm pb-lg">
        <span class="flex-1 h-px bg-border-light/60"></span>
        <span class="font-body text-xs text-text-tertiary">🌱 正如照料花园，财富也需耐心培育</span>
        <span class="flex-1 h-px bg-border-light/60"></span>
      </div>
    </main>

    <!-- 无底部导航（二级页面） -->

    <!-- Edit Holding Bottom Sheet -->
    <Teleport to="body">
      <Transition name="fade">
        <div v-if="showEditSheet" class="fixed inset-0 z-modal-backdrop bg-black/40" @click="showEditSheet = false"></div>
      </Transition>

      <Transition name="slide-up">
        <div v-if="showEditSheet"
             class="fixed bottom-0 left-0 right-0 z-modal bg-card-bg rounded-t-2xl px-gutter py-lg shadow-elevated max-w-[600px] mx-auto"
             :style="{ maxHeight: '80vh', overflowY: 'auto' }">
          <!-- Drag handle -->
          <div class="w-10 h-1 bg-border-light rounded-full mx-auto mb-lg"></div>

          <h3 class="font-body text-md font-medium text-text-primary mb-md">编辑持仓</h3>

          <!-- Name -->
          <label class="font-body text-xs text-text-tertiary mb-sm block">名称</label>
          <input v-model="editName" type="text"
                 class="w-full h-11 rounded-xl bg-card-alt px-md text-text-primary font-body text-sm outline-none mb-lg transition-colors focus:ring-2 focus:ring-brand" />

          <!-- Cost Algorithm -->
           <label class="font-body text-xs text-text-tertiary mb-sm block">成本算法</label>
           <div class="flex gap-sm mb-lg">
             <button v-for="opt in (['diluted', 'diluted_only', 'weighted_avg'] as const)" :key="opt"
                     class="flex-1 h-10 rounded-lg font-body text-sm transition-all"
                     :class="editAlgorithm === opt
                       ? 'bg-brand text-white shadow-card'
                       : 'bg-card-alt text-text-secondary hover:bg-card-alt/80'"
                     @click="editAlgorithm = opt">
               {{ opt === 'diluted' ? '分红摊薄' : opt === 'diluted_only' ? '摊薄成本' : '加权平均' }}
             </button>
           </div>

          <!-- Shares -->
          <label class="font-body text-xs text-text-tertiary mb-sm block">持有份额</label>
          <input v-model.number="editShares" type="number" step="0.01" min="0"
                 class="w-full h-11 rounded-xl bg-card-alt px-md text-text-primary font-body text-sm outline-none mb-lg transition-colors focus:ring-2 focus:ring-brand" />

          <!-- Cost Per Share -->
          <label class="font-body text-xs text-text-tertiary mb-sm block">每份成本 (¥)</label>
          <input v-model.number="editCostPerShare" type="number" step="0.0001" min="0"
                 class="w-full h-11 rounded-xl bg-card-alt px-md text-text-primary font-body text-sm outline-none mb-lg transition-colors focus:ring-2 focus:ring-brand" />

          <!-- Fee Rates -->
          <div class="grid grid-cols-2 gap-md mb-lg">
            <div>
              <label class="font-body text-xs text-text-tertiary mb-sm block">买入费率 (%)</label>
              <input v-model.number="editBuyFeeRate" type="number" step="0.01" min="0"
                     class="w-full h-11 rounded-xl bg-card-alt px-md text-text-primary font-body text-sm outline-none transition-colors focus:ring-2 focus:ring-brand" />
            </div>
            <div>
              <label class="font-body text-xs text-text-tertiary mb-sm block">卖出费率 (%)</label>
              <input v-model.number="editSellFeeRate" type="number" step="0.01" min="0"
                     class="w-full h-11 rounded-xl bg-card-alt px-md text-text-primary font-body text-sm outline-none transition-colors focus:ring-2 focus:ring-brand" />
            </div>
          </div>

          <!-- Asset Category -->
          <label class="font-body text-xs text-text-tertiary mb-sm block">资产分类</label>
          <div class="grid grid-cols-3 gap-sm mb-lg">
            <button @click="editCategory=''" :class="editCategory==='' ? 'bg-brand text-white shadow-card' : 'bg-card-alt text-text-secondary hover:bg-card-alt/80'" class="h-10 rounded-lg font-body text-sm transition-all">
              不分类
            </button>
            <button @click="editCategory='us_stock'" :class="editCategory==='us_stock' ? 'bg-brand text-white shadow-card' : 'bg-card-alt text-text-secondary hover:bg-card-alt/80'" class="h-10 rounded-lg font-body text-sm transition-all">
              📈 美股
            </button>
            <button @click="editCategory='gold'" :class="editCategory==='gold' ? 'bg-brand text-white shadow-card' : 'bg-card-alt text-text-secondary hover:bg-card-alt/80'" class="h-10 rounded-lg font-body text-sm transition-all">
              🥇 黄金
            </button>
            <button @click="editCategory='dividend'" :class="editCategory==='dividend' ? 'bg-brand text-white shadow-card' : 'bg-card-alt text-text-secondary hover:bg-card-alt/80'" class="h-10 rounded-lg font-body text-sm transition-all">
              📋 红利
            </button>
            <button @click="editCategory='crypto'" :class="editCategory==='crypto' ? 'bg-brand text-white shadow-card' : 'bg-card-alt text-text-secondary hover:bg-card-alt/80'" class="h-10 rounded-lg font-body text-sm transition-all">
              🪙 加密
            </button>
          </div>

          <!-- 归属账户：按本位币过滤，USDT 账户只能挂加密资产 -->
          <label class="font-body text-xs text-text-tertiary mb-sm block">归属账户</label>
          <div class="grid grid-cols-3 gap-sm mb-lg">
            <button v-for="acc in editAvailableAccounts" :key="acc.id" type="button"
                    class="h-10 rounded-lg font-body text-sm transition-all truncate px-2"
                    :class="editAccountId === acc.id ? 'bg-brand text-white shadow-card' : 'bg-card-alt text-text-secondary hover:bg-card-alt/80'"
                    @click="editAccountId = editAccountId === acc.id ? '' : acc.id">
              {{ acc.name }}{{ acc.isDefault ? ' ·默认' : '' }}
            </button>
          </div>

          <!-- Actions -->
          <div class="flex gap-md mt-xl">
            <button class="flex-1 h-12 rounded-xl bg-card-alt text-text-secondary font-body text-sm font-medium transition-colors active:scale-[0.98]"
                    @click="showEditSheet = false">
              取消
            </button>
            <button class="flex-1 h-12 rounded-xl bg-brand text-white font-body text-sm font-medium transition-colors active:scale-[0.98] flex items-center justify-center gap-sm disabled:opacity-50"
                    :disabled="editSaving"
                    @click="saveEditHolding">
              <span v-if="editSaving" class="material-symbols-outlined animate-spin text-lg">progress_activity</span>
              <span>{{ editSaving ? '保存中...' : '保存' }}</span>
            </button>
          </div>
        </div>
      </Transition>
    </Teleport>

    <!-- Delete Confirm Dialog -->
    <Teleport to="body">
      <Transition name="fade">
        <div v-if="showDeleteConfirm" class="fixed inset-0 z-modal-backdrop bg-black/40" @click="showDeleteConfirm = false"></div>
      </Transition>

      <Transition name="scale-up">
        <div v-if="showDeleteConfirm"
             class="fixed inset-0 z-modal flex items-center justify-center"
             @click.self="showDeleteConfirm = false">
          <div class="bg-card-bg rounded-2xl px-xl py-lg mx-gutter max-w-sm w-full shadow-elevated">
            <div class="flex flex-col items-center text-center">
              <div class="w-12 h-12 rounded-full bg-error/10 flex items-center justify-center mb-md">
                <span class="material-symbols-outlined text-2xl text-error">delete_forever</span>
              </div>
              <h3 class="font-body text-md font-medium text-text-primary mb-sm">确认删除</h3>
              <p class="font-body text-sm text-text-tertiary mb-xl">删除后数据将不可恢复，确定要继续吗？</p>
              <div class="flex gap-md w-full">
                <button class="flex-1 h-12 rounded-xl bg-card-alt text-text-secondary font-body text-sm font-medium transition-colors active:scale-[0.98]"
                        @click="showDeleteConfirm = false">
                  取消
                </button>
                <button class="flex-1 h-12 rounded-xl bg-error text-white font-body text-sm font-medium transition-colors active:scale-[0.98] flex items-center justify-center gap-sm"
                        @click="doDelete">
                  <span class="material-symbols-outlined">delete</span>
                  <span>删除</span>
                </button>
              </div>
            </div>
          </div>
        </div>
      </Transition>
    </Teleport>

    <!-- DCA Create Sheet -->
    <Teleport to="body">
      <Transition name="fade">
        <div v-if="showCreateSheet" class="fixed inset-0 z-modal-backdrop bg-black/40" @click="showCreateSheet = false"></div>
      </Transition>

      <Transition name="scale-up">
        <div v-if="showCreateSheet" class="fixed inset-0 z-modal flex items-center justify-center px-gutter" @click.self="showCreateSheet = false">
          <DcaPlanSheet
            v-if="holding"
            :holding-id="holding.id"
            :holding-name="holding.name"
            :holding-code="holding.code"
            :trading-market="marketOf(holding)"
            @close="showCreateSheet = false"
            @saved="handleDcaSaved"
          />
        </div>
      </Transition>
    </Teleport>

    <!-- DCA Execute Sheet -->
    <Teleport to="body">
      <Transition name="fade">
        <div v-if="showExecuteSheet" class="fixed inset-0 z-modal-backdrop bg-black/40" @click="showExecuteSheet = false"></div>
      </Transition>

      <Transition name="scale-up">
        <div v-if="showExecuteSheet" class="fixed inset-0 z-modal flex items-center justify-center px-gutter" @click.self="showExecuteSheet = false">
          <DcaExecuteSheet
            :plan-id="selectedPlanId"
            :holding-name="dcaPlans.find(p => p.id === selectedPlanId)?.holdingName || ''"
            :amount="dcaPlans.find(p => p.id === selectedPlanId)?.amount || 0"
            :trading-market="dcaPlans.find(p => p.id === selectedPlanId)?.tradingMarket || 'fund'"
            @close="showExecuteSheet = false"
            @executed="handleDcaExecuted"
          />
        </div>
      </Transition>
    </Teleport>

    <ToastNotification :message="toastMsg" :type="toastType" @close="toastMsg = null" />
  </div>
</template>

<style scoped>
.fade-enter-active { transition: opacity 0.2s ease; }
.fade-leave-active { transition: opacity 0.15s ease; }
.fade-enter-from,
.fade-leave-to { opacity: 0; }

.slide-up-enter-active { transition: transform 0.25s ease-out; }
.slide-up-leave-active { transition: transform 0.2s ease-in; }
.slide-up-enter-from { transform: translateY(100%); }
.slide-up-leave-to { transform: translateY(100%); }

.scale-up-enter-active { transition: transform 0.2s ease, opacity 0.2s ease; }
.scale-up-leave-active { transition: transform 0.15s ease, opacity 0.15s ease; }
.scale-up-enter-from { transform: scale(0.9); opacity: 0; }
.scale-up-leave-to { transform: scale(0.9); opacity: 0; }
</style>
