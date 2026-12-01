export interface CalculationRow {
  symbol: string
  weight: string | number
  quantity: string | number
  price: number
  currency: string
  fx: number
}
export function canonicalSymbol(value: string): string
export function rateToBase(twdRate: number, baseCurrency: string, usdToTwd: number | null, sourceCurrency: string): number
export function rebalance(rows: CalculationRow[], cashFlow: number | string, lang?: string): {
  rows: {symbol: string, finalValue: number, deltaShares: number}[]
}
