import { get, post, put, del } from './request'

export interface HoldingItem {
  id: string
  name: string
  code: string
  type: string
  costAlgorithm: string
  shares: number
  costPerShare: number
  cost: number
  marketValue: number
  latestPrice: number
  priceDate: string
  predictedDividend: number
  dividendRate: number
  priceDividendRate: number
  totalDividendReceived: number
  netInvestment: number
  /** USDT 口径成本（加密币专用，按成交汇率累加，不随行情重算） */
  costUsdt?: number | null
  netInvestmentUsdt?: number | null
  dividendRecoveryRate: number
  estimatedRecoveryYears: number
  reinvestRecoveryYears: number
  color: string
  assetCategory?: string
  dividendReinvest?: boolean
  buyFeeRate?: number
  sellFeeRate?: number
  /** CNY / USDT */
  quoteCurrency?: string
  /** 归属账户（USDT 账户只能挂加密资产） */
  accountId?: string | null
  /** 原始报价（如 USDT 价），CNY 标的为 null */
  quotePrice?: number | null
  /** 成本是否为估算 */
  costEstimated?: boolean
  priceSource?: string | null
  priceUpdatedAt?: string | null
}

export interface CreateHoldingReq {
  name: string
  code: string
  type: string
  costAlgorithm?: string
  shares: number
  cost: number
  assetCategory?: string
  buyFeeRate?: number
  sellFeeRate?: number
  /** CNY / USDT；加密币填 USDT 才会被价格任务刷新 */
  quoteCurrency?: string
  /** 成本为估算值（如从冷钱包转入） */
  costEstimated?: boolean
  /** 归属账户：USDT 账户只能挂加密资产，CNY 账户挂人民币资产 */
  accountId?: string
}

export interface HoldingSearchResult {
  code: string
  name: string
  type: string
  pinyin: string
  netWorth: string
  fullName: string
}

export interface UpdateHoldingReq {
  name?: string
  costAlgorithm?: string
  shares?: number
  costPerShare?: number
  assetCategory?: string
  buyFeeRate?: number
  sellFeeRate?: number
  /** 空串 = 清除归属；USDT 账户只能挂加密资产 */
  accountId?: string
}

export interface ForecastPoint {
  label: string
  value: number
}

export interface ForecastData {
  holdingId: string
  period: string
  series: ForecastPoint[]
  trendPercentage: number
}

export async function listHoldings(type?: string, keyword?: string): Promise<HoldingItem[]> {
  return get<HoldingItem[]>('/holdings', { type, keyword })
}

export async function getHolding(id: string): Promise<HoldingItem> {
  return get<HoldingItem>(`/holdings/${id}`)
}

export async function createHolding(req: CreateHoldingReq): Promise<HoldingItem> {
  return post<HoldingItem>('/holdings', req)
}

export async function searchHoldings(keyword: string): Promise<HoldingSearchResult[]> {
  return get<HoldingSearchResult[]>('/holdings/search', { keyword })
}

export async function updateHolding(id: string, req: UpdateHoldingReq): Promise<HoldingItem> {
  return put<HoldingItem>(`/holdings/${id}`, req)
}

export async function deleteHolding(id: string): Promise<{ success: boolean }> {
  return del<{ success: boolean }>(`/holdings/${id}`)
}

export async function getForecast(id: string, period: string = '12m'): Promise<ForecastData> {
  return get<ForecastData>(`/holdings/${id}/forecast`, { period })
}

export interface DividendInfo {
  annualDividendPerShare: number
  unitText: string
  source: string
}

export async function getDividendInfo(code: string, type?: string, method?: string, horizon?: string): Promise<DividendInfo> {
  return get<DividendInfo>('/holdings/dividend-info', { code, type, method, horizon })
}

export interface NavByDateResult {
  unitNav: number
  navDate: string
  newRecordCount: number
}

/** 按日期查询本地基金净值（当日之前最近一条；仅读本地 fund_nav_records，不触发外部 API） */
export async function getNavByDate(code: string, date?: string): Promise<NavByDateResult | null> {
  return get<NavByDateResult | null>('/holdings/nav', { code, date })
}

export async function updateHoldingCategory(id: string, assetCategory: string): Promise<HoldingItem> {
  return put<HoldingItem>(`/holdings/${id}/category`, { assetCategory })
}

export async function updateDividendReinvest(id: string, dividendReinvest: boolean): Promise<HoldingItem> {
  return put<HoldingItem>(`/holdings/${id}/dividend-reinvest`, { dividendReinvest })
}

export interface HoldingChangeDetail {
  holdingId: string
  name: string
  code: string
  change: number
  percent: number
  currentValue: number
  pastValue: number
  /** 计算口径：fund=基金真实收益 / manual=手动资产余额差 / nav=无流水按净值估算 */
  basis?: string
}

export interface PeriodChange {
  change: number
  percent: number
  pastValue: number
  details: HoldingChangeDetail[]
}

export interface ValueChangeResult {
  currentValue: number
  periods: Record<string, PeriodChange>
}

export async function getValueChange(): Promise<ValueChangeResult> {
  return get<ValueChangeResult>('/holdings/value-change')
}
