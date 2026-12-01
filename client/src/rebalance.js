export const canonicalSymbol = (value) => /^\d{4,6}$/.test(value.trim()) ? `${value.trim()}.TW` : value.trim().toUpperCase()
const numeric = (value) => String(value).trim() !== '' && Number.isFinite(Number(value))

export function rateToBase(twdRate, baseCurrency, usdToTwd, sourceCurrency) {
  if (!numeric(twdRate) || Number(twdRate) <= 0) throw new Error('標的匯率尚未取得，請更新股價與匯率。')
  if (sourceCurrency === baseCurrency) return 1
  if (baseCurrency === 'TWD') return Number(twdRate)
  if (baseCurrency === 'USD') {
    if (!numeric(usdToTwd) || Number(usdToTwd) <= 0) throw new Error('美元匯率尚未取得，請更新股價與匯率。')
    return Number(twdRate) / Number(usdToTwd)
  }
  throw new Error('請選擇計價幣種。')
}

export function rebalance(rows, cashFlow, lang = 'zh') {
  const error = (en, zh) => new Error(lang === 'en' ? en : zh)
  if (!rows.length) throw error('Add at least one stock.', '請至少新增一檔股票。')
  if (!numeric(cashFlow)) throw error('Enter a valid cash amount.', '本次資金變動必須是有效數字。')
  const symbols = new Set()
  const holdings = rows.map((row, index) => {
    const symbol = canonicalSymbol(row.symbol)
    if (!symbol) throw error(`Enter a symbol for row ${index + 1}.`, `第 ${index + 1} 檔請輸入股票代號。`)
    if (symbols.has(symbol)) throw error(`Combine the duplicate entries for ${symbol}.`, `${symbol} 重複，請合併為一筆持股。`)
    symbols.add(symbol)
    if (!numeric(row.weight) || Number(row.weight) < 0 || Number(row.weight) > 100) throw error(`Desired weight for ${symbol} must be between 0 and 100%.`, `${symbol} 的期望比例須介於 0～100%。`)
    if (!numeric(row.quantity) || Number(row.quantity) < 0) throw error(`Current shares for ${symbol} must be zero or greater.`, `${symbol} 的現有股數須大於或等於 0。`)
    if (![row.price, row.fx].every(value => numeric(value) && Number(value) > 0)) throw error(`Update the price and exchange rate for ${symbol}.`, `${symbol} 請更新股價與匯率。`)
    if (!row.currency.trim()) throw error(`Missing quote currency for ${symbol}.`, `${symbol} 報價缺少幣種。`)
    const unitValue = Number(row.price) * Number(row.fx)
    return { ...row, symbol, weight: Number(row.weight), quantity: Number(row.quantity), unitValue, currentValue: Number(row.quantity) * unitValue }
  })
  const totalWeight = holdings.reduce((sum, row) => sum + row.weight, 0)
  if (Math.abs(totalWeight - 100) > 0.000001) throw error(`Desired weights must total 100%. Current total: ${Number(totalWeight.toFixed(6))}%.`, `期望比例合計須為 100%，目前為 ${Number(totalWeight.toFixed(6))}%。`)
  const currentTotal = holdings.reduce((sum, row) => sum + row.currentValue, 0)
  const targetTotal = currentTotal + Number(cashFlow)
  if (targetTotal < 0) throw error('Withdrawal exceeds the current portfolio value.', '提取金額不可超過現有持股總值。')
  if (!Number.isFinite(targetTotal) || holdings.some(row => !Number.isFinite(row.unitValue) || !Number.isFinite(row.currentValue))) throw error('Input values are too large.', '輸入數值過大，請調整後再計算。')
  const results = holdings.map(row => {
    const idealShares = targetTotal * row.weight / 100 / row.unitValue
    const targetShares = idealShares
    const deltaShares = targetShares - row.quantity
    const finalValue = targetShares * row.unitValue
    return { ...row, idealShares, targetShares, deltaShares, tradeValue: deltaShares * row.unitValue, finalValue, actualWeight: targetTotal ? finalValue / targetTotal * 100 : 0 }
  })
  const remainingCash = Math.max(0, targetTotal - results.reduce((sum, row) => sum + row.finalValue, 0))
  return { rows: results, currentTotal, targetTotal, remainingCash, buys: results.reduce((sum, row) => sum + Math.max(0, row.tradeValue), 0), sells: results.reduce((sum, row) => sum + Math.max(0, -row.tradeValue), 0) }
}
