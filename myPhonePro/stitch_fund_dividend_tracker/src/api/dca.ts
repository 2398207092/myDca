import { get, post, put, del } from './request'

export interface DcaPlanVO {
  id: string
  holdingId: string
  holdingName: string
  holdingCode: string
  amount: number
  frequency: string
  day: number | null
  tradingMarket: string
  /** 扣款账户（可空）：执行时从该账户扣现金/USDT */
  accountId?: string | null
  status: string
  totalInvested: number
  totalShares: number
  totalExecutions: number
  nextExecutionDate: string
  lastExecutedAt: string | null
  startedAt: string
  endedAt: string | null
  createdAt: string
  /** 该计划市场的当年节假日数据是否已配置；false 时定投会被暂停 */
  calendarReady?: boolean
}

export interface CreateDcaPlanReq {
  holdingId: string
  amount: number
  frequency: string
  day?: number | null
  accountId?: string
}

export interface UpdateDcaPlanReq {
  amount?: number
  frequency?: string
  day?: number | null
  status?: string
  /** 空串 = 清除关联账户 */
  accountId?: string
}

export interface DcaExecutionResultVO {
  transactionId: string
  amount: number
  quantity: number
  navPrice: number
  navDate: string | null
  executionDate: string
  holdingName: string
  holdingCode: string
  /** 扣款说明（纯记账 / 已扣款 / 未扣款原因） */
  deductionInfo?: string
}

export interface DcaBudgetVO {
  month: string
  tradingDays: number
  totalAmount: number
  plans: DcaBudgetItem[]
}

export interface DcaBudgetItem {
  holdingName: string
  frequency: string
  amount: number
  executions: number
  budgetAmount: number
  tradingMarket: string
}

export async function getDcaBudget(year: number, month: number): Promise<DcaBudgetVO> {
  return get<DcaBudgetVO>('/dca-plans/budget', { year, month })
}

export async function listDcaPlans(holdingId?: string): Promise<DcaPlanVO[]> {
  return get<DcaPlanVO[]>('/dca-plans', { holdingId })
}

export async function getDcaPlan(id: string): Promise<DcaPlanVO> {
  return get<DcaPlanVO>(`/dca-plans/${id}`)
}

export async function createDcaPlan(req: CreateDcaPlanReq): Promise<DcaPlanVO> {
  return post<DcaPlanVO>('/dca-plans', req)
}

export async function updateDcaPlan(id: string, req: UpdateDcaPlanReq): Promise<DcaPlanVO> {
  return put<DcaPlanVO>(`/dca-plans/${id}`, req)
}

export async function deleteDcaPlan(id: string): Promise<{ success: boolean }> {
  return del<{ success: boolean }>(`/dca-plans/${id}`)
}

export async function executeDcaPlan(id: string): Promise<DcaExecutionResultVO> {
  return post<DcaExecutionResultVO>(`/dca-plans/${id}/execute`)
}
