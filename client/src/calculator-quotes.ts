import { canonicalSymbol } from './rebalance.js'

interface Quote {
  symbol: string
  price: number
  currency: string
}

export interface StockQuote extends Quote {
  fx: number | null
}

// Share each currency quote within a refresh so all holdings use the same rate.
export function quoteBatch() {
  const cache = new Map<string, Promise<Quote>>()
  async function fetchQuote(symbol: string): Promise<Quote> {
    const url = new URL('api/quote.php', document.baseURI)
    url.searchParams.set('symbol', symbol)
    const response = await fetch(url, { signal: AbortSignal.timeout(20000), cache: 'no-store' })
    if (!response.ok) throw new Error('quote_failed')
    const data = await response.json()
    if (typeof data.symbol !== 'string' || typeof data.currency !== 'string' || !data.currency ||
        !Number.isFinite(data.price) || data.price <= 0) throw new Error('quote_invalid')
    return data
  }
  function get(symbol: string) {
    const pending = cache.get(symbol) ?? fetchQuote(symbol)
    cache.set(symbol, pending)
    return pending
  }
  const usdToTwd = async () => (await get('TWD=X')).price
  async function stock(requested: string, base: 'USD' | 'TWD'): Promise<StockQuote> {
    const { symbol, price, currency } = await get(requested)
    let fx: number | null = 1
    if (currency === 'USD') fx = base === 'USD' ? null : await usdToTwd()
    else if (currency !== 'TWD') fx = (await get(currency + 'TWD=X')).price
    return { symbol: canonicalSymbol(symbol), price, currency, fx }
  }
  return { stock, usdToTwd }
}
