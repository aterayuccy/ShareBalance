import {
  afterNextRender, Component, computed, ElementRef, EventEmitter, inject,
  Injector, Input, OnChanges, OnDestroy, Output, signal, SimpleChanges, ViewChild
} from '@angular/core'
import { accountRequest } from './account-api'

export interface PortfolioDraft {
  rows: {symbol: string; quantity: string; weight: string}[]
  cashFlow: string
  baseCurrency: 'TWD' | 'USD'
}

interface PortfolioSummary {
  id: number
  name: string
  savedAt: string | null
  symbols: string[]
  count: number
}

type Prompt = {kind: 'name' | 'copy' | 'delete'} | {kind: 'switch'; id: number | null}
type Message = 'saved' | 'deleted' | 'failed' | 'invalid' | 'name' | 'missing'

function emptyDraft(): PortfolioDraft { return {rows: [], cashFlow: '0', baseCurrency: 'TWD'} }

// Compare editable fields only. Quotes and API response key order can change on refresh.
function draftKey(draft: PortfolioDraft) {
  return JSON.stringify([draft.cashFlow, draft.baseCurrency, draft.rows.map(row => [row.symbol, row.quantity, row.weight])])
}

const dateOptions: Intl.DateTimeFormatOptions = {
  year: 'numeric', month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit'
}
const dates = {en: new Intl.DateTimeFormat('en-US', dateOptions), zh: new Intl.DateTimeFormat('zh-TW', dateOptions)}

function labelKey(summary: PortfolioSummary) {
  return summary.name ? 'name:' + summary.name : 'time:' + (summary.savedAt ?? '').slice(0, 16)
}

@Component({
  selector: 'app-saved-portfolio',
  standalone: true,
  templateUrl: './saved-portfolio.component.html',
  styleUrl: './saved-portfolio.component.css'
})
export class SavedPortfolioComponent implements OnChanges, OnDestroy {
  @Input({required: true}) accountId!: number
  @Input({required: true}) lang!: 'en' | 'zh'
  @Input({required: true}) set draft(value: PortfolioDraft) { this.editing.set(value) }
  @Input() managing = false
  @Output() home = new EventEmitter<void>()
  @Output() loaded = new EventEmitter<PortfolioDraft>()
  @ViewChild('modal', {static: true}) private modal!: ElementRef<HTMLDialogElement>
  @ViewChild('heading') private heading?: ElementRef<HTMLElement>
  private readonly injector = inject(Injector)
  private readonly editing = signal(emptyDraft())
  private readonly baseline = signal(draftKey(emptyDraft()))
  private readonly activeId = signal<number | null>(null)
  private generation = 0

  readonly portfolios = signal<PortfolioSummary[]>([])
  private readonly labelCounts = computed(() => {
    const counts = new Map<string, number>()
    for (const item of this.portfolios()) {
      const key = labelKey(item)
      counts.set(key, (counts.get(key) ?? 0) + 1)
    }
    return counts
  })
  readonly current = computed(() => this.portfolios().find(item => item.id === this.activeId()))
  readonly newName = signal('')
  readonly dirty = computed(() => draftKey(this.editing()) !== this.baseline() || (!this.current() && !!this.newName()))
  readonly portfolioName = computed(() => this.current()?.name ?? this.newName())
  readonly prompt = signal<Prompt | null>(null)
  readonly nameInput = signal('')
  readonly busy = signal(false)
  readonly message = signal<Message | null>(null)
  readonly success = computed(() => {
    const status = this.message()
    return status === 'saved' || status === 'deleted' ? status : null
  })
  readonly listed = signal(false)

  ngOnChanges(changes: SimpleChanges) {
    if (changes['accountId']) {
      this.generation++
      this.activeId.set(null)
      this.baseline.set(draftKey(emptyDraft()))
      this.newName.set('')
      this.portfolios.set([])
      this.busy.set(false)
    }
    if (!changes['accountId'] && !changes['managing']) return
    this.prompt.set(null)
    this.modal?.nativeElement.close()
    this.message.set(null)
    if (this.managing) {
      this.listed.set(false)
      void this.fetchList()
    }
  }
  ngOnDestroy() { this.generation++ }

  t(en: string, zh: string) { return this.lang === 'zh' ? zh : en }
  savedTime(item: PortfolioSummary) {
    return item.savedAt ? dates[this.lang].format(new Date(item.savedAt)) : this.t('Original portfolio', '原有組合')
  }
  label(summary: PortfolioSummary) {
    const title = summary.name || this.savedTime(summary)
    return (this.labelCounts().get(labelKey(summary)) ?? 0) > 1 ? title + ' · #' + summary.id : title
  }
  currentLabel() {
    const summary = this.current()
    return summary ? this.label(summary) : this.newName() || this.t('New portfolio', '新組合')
  }
  holdingsText(item: PortfolioSummary) {
    if (!item.count) return this.t('No holdings', '尚無持股')
    const symbols = item.symbols.join(this.t(', ', '、'))
    return item.count > item.symbols.length
      ? this.t(symbols + ' · ' + item.count + ' holdings', symbols + ' 等 ' + item.count + ' 檔')
      : symbols
  }
  messageText(message: Message) {
    switch (message) {
      case 'saved': return this.t('Portfolio saved.', '已儲存組合。')
      case 'deleted': return this.t('Portfolio deleted.', '已刪除組合。')
      case 'invalid': return this.t('Check the shares, weights and cash amount.', '請確認股數、期望比例與金額。')
      case 'name': return this.t('Use a single line of up to 80 characters.', '請輸入單行名稱，最多 80 個字。')
      case 'missing': return this.t('This portfolio no longer exists. Refresh the list and try again.', '這個組合已被刪除，請重新整理清單。')
      case 'failed': return this.t('Could not access your portfolios. Please try again.', '無法存取組合，請稍後再試。')
    }
  }

  private async run(work: (generation: number) => Promise<void>) {
    if (this.busy()) return
    this.busy.set(true)
    this.message.set(null)
    const generation = this.generation
    try { await work(generation) }
    catch (error) {
      if (generation !== this.generation) return
      const code = error instanceof Error ? error.message : ''
      switch (code) {
        case 'portfolio_invalid': this.message.set('invalid'); break
        case 'portfolio_name_invalid': this.message.set('name'); break
        case 'portfolio_not_found': this.message.set('missing'); break
        default: this.message.set('failed')
      }
    } finally {
      if (this.generation === generation) {
        this.busy.set(false)
        if (this.refreshPending) void this.fetchList()
      }
    }
  }
  private refreshPending = false
  fetchList() {
    this.refreshPending = this.busy() && this.managing
    if (this.refreshPending || !this.managing) return

    return this.run(async generation => {
      const {portfolios} = await accountRequest<{portfolios: PortfolioSummary[]}>('portfolios')
      if (this.generation !== generation) return
      if (this.activeId() !== null && !portfolios.some(item => item.id === this.activeId())) {
        this.newName.set(this.current()?.name ?? '')
        this.activeId.set(null)
        this.baseline.set(draftKey(emptyDraft()))
      }
      this.portfolios.set(portfolios)
      this.listed.set(true)
    })
  }
  private upsert(summary: PortfolioSummary) {
    this.portfolios.update(items => [...items.filter(item => item.id !== summary.id), summary].sort((a, b) =>
      (b.savedAt ?? '').localeCompare(a.savedAt ?? '') || b.id - a.id))
  }
  private async writeDraft(generation: number, copyName?: string) {
    const draft = this.editing()
    // Only updating an existing portfolio sends an id. Even an unnamed copy is a new record.
    const id = this.activeId()
    const data = copyName !== undefined || id === null ? {name: copyName ?? this.newName()} : {id}
    const {summary} = await accountRequest<{summary: PortfolioSummary}>('portfolio-save', {...data, portfolio: draft})
    if (this.generation !== generation) return
    this.upsert(summary)
    this.activeId.set(summary.id)
    this.newName.set('')
    this.baseline.set(draftKey(draft))
    this.message.set('saved')
  }
  save() {
    if (this.busy()) return
    if (this.current()) this.openPrompt({kind: 'copy'})
    else void this.run(generation => this.writeDraft(generation))
  }

  requestSwitch(id: number | null) {
    if (this.busy()) return
    if (id !== null && id === this.activeId()) {
      this.home.emit()
      return
    }
    if (this.dirty()) this.openPrompt({kind: 'switch', id})
    else void this.switchTo(id, false)
  }
  switchTo(id: number | null, saveFirst: boolean) {
    return this.run(async generation => {
      const fromList = this.managing
      const previous = draftKey(this.editing())
      if (saveFirst) await this.writeDraft(generation)
      if (generation !== this.generation) return
      let draft = emptyDraft()
      let selected: PortfolioSummary | null = null
      if (id !== null) {
        const result = await accountRequest<{summary: PortfolioSummary; portfolio: PortfolioDraft}>('portfolio-get', undefined, {id})
        if (generation !== this.generation) return
        draft = result.portfolio
        selected = result.summary
      }
      if (fromList !== this.managing) return
      // An edit made while the server was loading a selection still needs the user's decision.
      if (previous !== draftKey(this.editing())) {
        this.openPrompt({kind: 'switch', id})
        return
      }
      if (selected) this.upsert(selected)
      this.changeDraft(id, draft)
      this.closePrompt()
      if (this.managing) this.home.emit()
      else this.heading?.nativeElement.focus()
    })
  }
  private changeDraft(id: number | null, draft: PortfolioDraft) {
    this.activeId.set(id)
    this.baseline.set(draftKey(draft))
    this.newName.set('')
    this.message.set(null)
    this.loaded.emit(draft)
  }

  openPrompt(prompt: Prompt) {
    this.message.set(null)
    if (prompt.kind === 'name') this.nameInput.set(this.portfolioName())
    if (prompt.kind === 'copy') this.nameInput.set('')
    this.prompt.set(prompt)
    afterNextRender(() => {
      if (this.prompt() && !this.modal.nativeElement.open) this.modal.nativeElement.showModal()
    }, {injector: this.injector})
  }
  closePrompt() {
    this.modal.nativeElement.close()
    this.prompt.set(null)
  }
  cancelPrompt(event?: Event) {
    event?.preventDefault()
    if (this.busy()) return
    this.closePrompt()
    this.message.set(null)
    this.heading?.nativeElement.focus()
  }
  submitName(event: Event) {
    event.preventDefault()
    const kind = this.prompt()?.kind
    if (this.busy() || (kind !== 'name' && kind !== 'copy')) return
    const name = this.nameInput().trim()
    if ([...name].length > 80) { this.message.set('name'); return }
    const id = this.activeId()
    void this.run(async generation => {
      if (kind === 'copy') {
        await this.writeDraft(generation, name)
      } else if (id === null) {
        this.newName.set(name)
      } else {
        const {summary} = await accountRequest<{summary: PortfolioSummary}>('portfolio-rename', {id, name})
        if (this.generation !== generation) return
        this.upsert(summary)
      }
      if (this.generation !== generation) return
      this.closePrompt()
      this.heading?.nativeElement.focus()
    })
  }
  remove() {
    const id = this.activeId()
    if (!this.portfolioName() || this.prompt()?.kind !== 'delete') return
    void this.run(async generation => {
      if (id !== null) {
        await accountRequest('portfolio-delete', {id})
        if (generation !== this.generation) return
        this.portfolios.update(items => items.filter(item => item.id !== id))
      }
      this.changeDraft(null, emptyDraft())
      this.closePrompt()
      this.heading?.nativeElement.focus()
      this.message.set('deleted')
    })
  }
}
