import { Component, computed, EventEmitter, Input, Output, signal } from '@angular/core'
import { canonicalSymbol, rateToBase, rebalance, type CalculationRow } from './rebalance.js'
import { quoteBatch, type StockQuote } from './calculator-quotes'
import { SavedPortfolioComponent, type PortfolioDraft } from './saved-portfolio.component'

type Lang = 'en' | 'zh'
type BaseCurrency = 'TWD' | 'USD'
type Message = {en: string; zh: string}
interface Holding {
  symbol: string
  quantity: string
  weight: string
  quote?: StockQuote
}
interface DisplayRow {
  holding: Holding
  rate: number | null
  value: number | null
  weight: number | null
  desired: number | null
  shares: number | null
}

@Component({
  selector: 'app-calculator',
  standalone: true,
  imports: [SavedPortfolioComponent],
  templateUrl: './calculator.component.html',
  styleUrl: './calculator.component.css'
})
export class CalculatorComponent {
  @Input() managing = false
  @Output() home = new EventEmitter<void>()
  readonly language = signal<Lang>('en')
  readonly ownerId = signal<number | null>(null)
  readonly symbol = signal('')
  readonly cash = signal('0')
  readonly base = signal<BaseCurrency>('TWD')
  readonly holdings = signal<Holding[]>([])
  readonly pendingSearch = signal(false)
  readonly refreshing = signal(false)
  readonly notice = signal<Message | null>(null)
  private readonly usdToTwd = signal<number | null>(null)
  private generation = 0
  private fxRequest = 0
  @Input() set lang(value: Lang) { this.language.set(value) }
  @Input() set accountId(value: number | null) {
    if (this.ownerId() !== null && this.ownerId() !== value) {
      this.generation++
      this.fxRequest++
      this.holdings.set([])
      this.cash.set('0')
      this.usdToTwd.set(null)
      this.base.set('TWD')
      this.notice.set(null)
      this.symbol.set('')
      this.pendingSearch.set(false)
      this.refreshing.set(false)
    }
    this.ownerId.set(value)
  }

  readonly draft = computed<PortfolioDraft>(() => ({
    baseCurrency: this.base(),
    cashFlow: this.cash(),
    rows: this.holdings().map(({symbol, quantity, weight}) => ({symbol, quantity, weight}))
  }))

  readonly view = computed(() => {
    const calcRows: CalculationRow[] = []
    const rows: DisplayRow[] = this.holdings().map(holding => {
      const quote = holding.quote
      let rate: number | null = null
      if (quote) {
        const twdRate = quote.currency === 'USD' ? this.usdToTwd() ?? quote.fx : quote.fx
        if (quote.currency === this.base()) rate = 1
        else if (twdRate !== null && (this.base() === 'TWD' || this.usdToTwd())) {
          rate = rateToBase(twdRate, this.base(), this.usdToTwd(), quote.currency)
        }
      }
      if (quote && rate !== null) {
        calcRows.push({ ...holding, price: quote.price, currency: quote.currency, fx: rate })
      }
      const quantity = Number(holding.quantity)
      const value = rate !== null && quote && holding.quantity.trim() !== '' && Number.isFinite(quantity) && quantity >= 0
        ? quantity * quote.price * rate : null
      return {holding, rate, value, weight: null, desired: null, shares: null}
    })
    const total = rows.every(row => row.value !== null && Number.isFinite(row.value))
      ? rows.reduce((sum, row) => sum + row.value!, 0) : null
    rows.forEach(row => { row.weight = total === null ? null : total > 0 ? row.value! / total * 100 : 0 })
    const sum = total !== null && this.cash() !== '' ? total + Number(this.cash()) : NaN
    const adjusted = Number.isFinite(sum) && sum >= 0 ? sum : null
    let error = ''
    if (rows.length && calcRows.length === rows.length && calcRows.every(r => r.weight !== '') && this.cash() !== '') {
      try {
        const result = rebalance(calcRows, this.cash(), this.language())
        result.rows.forEach((r, i) => {
          rows[i].desired = r.finalValue
          rows[i].shares = r.deltaShares
        })
      } catch (e) { error = e instanceof Error ? e.message : this.t('Invalid values.', '輸入數值無效。') }
    }
    return {rows, total, adjusted, error}
  })

  t(en: string, zh: string) { return this.language() === 'zh' ? zh : en }
  format(value: number, digits = 2) {
    return value.toLocaleString(this.t('en-US', 'zh-TW'), {maximumFractionDigits: digits})
  }
  money(value: number | null) {
    return value === null ? '—' : (this.base() === 'USD' ? 'US$ ' : 'NT$ ') + this.format(value, this.base() === 'USD' ? 2 : 0)
  }
  trade(shares: number | null) {
    if (shares === null) return '—'
    if (Math.abs(shares) < 1e-10) return this.t('No change', '不需調整')
    const amount = this.format(Math.abs(shares))
    return shares > 0 ? this.t('Buy ' + amount, '增加 ' + amount + ' 股') : this.t('Sell ' + amount, '減少 ' + amount + ' 股')
  }

  async add(event: Event) {
    event.preventDefault()
    const symbol = canonicalSymbol(this.symbol())
    if (!symbol || this.pendingSearch()) return
    this.notice.set(null)
    if (this.holdings().some(row => row.symbol === symbol)) {
      this.notice.set({en: symbol + ' is already in this portfolio.', zh: symbol + ' 已在組合中。'})
      return
    }
    this.pendingSearch.set(true)
    const generation = this.generation
    try {
      const batch = quoteBatch()
      const quote = await batch.stock(symbol, this.base())
      if (generation !== this.generation) return
      if (quote.currency === 'USD' && quote.fx !== null) this.usdToTwd.set(quote.fx)
      if (this.holdings().some(row => row.symbol === quote.symbol)) {
        this.notice.set({en: quote.symbol + ' is already in this portfolio.', zh: quote.symbol + ' 已在組合中。'})
        return
      }
      this.holdings.update(rows => [...rows, {symbol: quote.symbol, quantity: '0', weight: '', quote}])
      this.symbol.set('')
      if (!this.usdToTwd() && this.needsUsdRate()) await this.updateUsd(batch, ++this.fxRequest)
    } catch {
      if (generation === this.generation) this.notice.set({
        en: 'Could not get a quote for ' + symbol + '. Check the symbol or try again.',
        zh: symbol + ' 無法取得報價，請確認代號或稍後再試。'
      })
    } finally {
      if (generation === this.generation) this.pendingSearch.set(false)
    }
  }

  update(symbol: string, field: 'weight' | 'quantity', value: string) {
    this.holdings.update(rows => rows.map(row => row.symbol === symbol ? {...row, [field]: value} : row))
  }
  remove(symbol: string) {
    this.holdings.update(rows => rows.filter(row => row.symbol !== symbol))
  }
  async selectCurrency(currency: string) {
    if (currency !== 'TWD' && currency !== 'USD') return
    this.base.set(currency)
    this.notice.set(null)
    const request = ++this.fxRequest
    if (this.needsUsdRate()) await this.updateUsd(quoteBatch(), request)
  }
  private needsUsdRate() {
    return this.holdings().some(({quote}) => quote &&
      (this.base() === 'USD' ? quote.currency !== 'USD' : quote.currency === 'USD'))
  }
  private async updateUsd(batch: ReturnType<typeof quoteBatch>, request: number) {
    try {
      const rate = await batch.usdToTwd()
      if (request === this.fxRequest) this.usdToTwd.set(rate)
    } catch {
      if (request === this.fxRequest) this.notice.set({
        en: 'Could not update the USD exchange rate. Refresh prices and exchange rates to retry.',
        zh: '美元匯率更新失敗，請按「更新股價與匯率」重試。'
      })
    }
  }
  async refresh() {
    if (this.refreshing()) return
    this.refreshing.set(true)
    this.notice.set(null)
    const generation = this.generation
    const batch = quoteBatch()
    const stocks = this.holdings().map(async ({symbol}) => {
      try { return [symbol, await batch.stock(symbol, this.base())] as const }
      catch { return [symbol, undefined] as const }
    })
    const updated = await Promise.all(stocks)
    if (generation !== this.generation) return
    const quotes = new Map(updated)
    this.holdings.update(rows => rows.map(row => ({...row, quote: quotes.get(row.symbol) ?? row.quote})))
    if (this.needsUsdRate()) await this.updateUsd(batch, ++this.fxRequest)
    if (generation !== this.generation) return
    const failed = updated.filter(([, q]) => !q).map(([s]) => s).join(', ')
    if (failed) this.notice.set({en: 'Quote unavailable: ' + failed, zh: '暫時無法更新報價：' + failed})
    this.refreshing.set(false)
  }
  restore(draft: PortfolioDraft) {
    this.generation++
    this.fxRequest++
    this.refreshing.set(false)
    this.pendingSearch.set(false)
    this.notice.set(null)
    this.usdToTwd.set(null)
    this.symbol.set('')
    this.cash.set(String(draft.cashFlow))
    this.base.set(draft.baseCurrency)
    this.holdings.set(draft.rows.map(({symbol, quantity, weight}) => ({
      symbol, quantity: String(quantity), weight: String(weight)
    })))
    if (draft.rows.length) void this.refresh()
  }
}
