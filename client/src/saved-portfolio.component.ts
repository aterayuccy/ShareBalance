import { Component, EventEmitter, Input, OnChanges, OnDestroy, Output, SimpleChanges, signal } from '@angular/core'
import { accountRequest } from './account-api'

export interface PortfolioDraft {
  rows: {symbol: string; quantity: string; weight: string}[]
  cashFlow: string
  baseCurrency: 'TWD' | 'USD'
}

type Notice = 'saved' | 'loaded' | 'deleted' | 'empty' | 'failed' | 'invalid'

@Component({
  selector: 'app-saved-portfolio',
  standalone: true,
  template: `
    <section [attr.aria-label]="t('Saved portfolio', '已儲存的組合')">
      <h2>{{ t('Saved portfolio', '已儲存的組合') }}</h2>
      <div class="actions">
        <button type="button" (click)="save()" [disabled]="busy()">{{ t('Save portfolio', '儲存組合') }}</button>
        <button type="button" (click)="read(true)" [disabled]="busy() || exists() === false">{{ t('Load', '載入') }}</button>
        @if (exists()) {
          <button type="button" class="delete" (click)="confirmDelete.set(true)" [disabled]="busy() || confirmDelete()">
            {{ t('Delete', '刪除') }}
          </button>
        }
      </div>
      @if (confirmDelete()) {
        <p>{{ t('Delete your saved portfolio?', '要刪除已儲存的組合嗎？') }}</p>
        <div class="actions">
          <button type="button" (click)="confirmDelete.set(false)" [disabled]="busy()">{{ t('Cancel', '取消') }}</button>
          <button type="button" class="delete" (click)="remove()" [disabled]="busy()">{{ t('Delete saved portfolio', '刪除已儲存的組合') }}</button>
        </div>
      }
      @if (notice(); as message) { <p role="status">{{ messageText(message) }}</p> }
    </section>`,
  styles: [`
    section { border-top: 1px solid var(--border); padding-top: 15px; }
    h2 { font-size: .98rem; margin: 0 0 10px; }
    .actions { display: flex; flex-wrap: wrap; gap: 6px; }
    button { padding: .5rem .75rem; color: var(--accent); font-weight: 600; background: var(--surface-alt); border: 1px solid var(--border); border-radius: 9px; }
    button:enabled:hover { border-color: currentColor; }
    button:disabled { opacity: .55; }
    .delete { color: var(--danger); }
    p { color: var(--muted); margin: 8px 0; font-size: .87rem; }
  `]
})
export class SavedPortfolioComponent implements OnChanges, OnDestroy {
  @Input({required: true}) accountId!: number
  @Input({required: true}) lang!: 'en' | 'zh'
  @Input({required: true}) draft!: PortfolioDraft
  @Output() loaded = new EventEmitter<PortfolioDraft>()
  readonly exists = signal<boolean | null>(null)
  readonly busy = signal(false)
  readonly confirmDelete = signal(false)
  readonly notice = signal<Notice | null>(null)
  private generation = 0

  ngOnChanges(changes: SimpleChanges) {
    if (!changes['accountId']) return
    this.generation++
    this.exists.set(null)
    this.busy.set(false)
    void this.read(false)
  }
  ngOnDestroy() { this.generation++ }

  t(en: string, zh: string) { return this.lang === 'zh' ? zh : en }
  messageText(message: Notice) {
    switch (message) {
      case 'saved': return this.t('Portfolio saved.', '已儲存組合。')
      case 'loaded': return this.t('Portfolio loaded.', '已載入組合。')
      case 'deleted': return this.t('Saved portfolio deleted.', '已刪除已儲存的組合。')
      case 'empty': return this.t('No saved portfolio yet.', '尚未儲存組合。')
      case 'invalid': return this.t('Check the shares, weights and cash amount before saving.', '請確認股數、期望比例與金額後再儲存。')
      case 'failed': return this.t('Could not access your saved portfolio. Please try again.', '無法存取已儲存的組合，請稍後再試。')
    }
  }

  private async run(operation: (generation: number) => Promise<void>) {
    if (this.busy()) return
    const generation = this.generation
    this.busy.set(true)
    this.confirmDelete.set(false)
    this.notice.set(null)
    try { await operation(generation) }
    catch (error) {
      if (this.generation === generation) {
        this.notice.set(error instanceof Error && error.message === 'portfolio_invalid' ? 'invalid' : 'failed')
      }
    } finally { if (this.generation === generation) this.busy.set(false) }
  }

  async read(load: boolean) {
    await this.run(async generation => {
      const {portfolio} = await accountRequest<{portfolio: PortfolioDraft | null}>('portfolio')
      if (this.generation !== generation) return
      this.exists.set(portfolio !== null)
      if (load && portfolio) {
        this.loaded.emit(portfolio)
        this.notice.set('loaded')
      } else if (load) this.notice.set('empty')
    })
  }

  async save() {
    await this.run(async generation => {
      await accountRequest('portfolio', {portfolio: this.draft})
      if (this.generation !== generation) return
      this.exists.set(true)
      this.notice.set('saved')
    })
  }

  async remove() {
    if (!this.confirmDelete()) return
    await this.run(async generation => {
      await accountRequest('portfolio', {portfolio: null})
      if (this.generation !== generation) return
      this.exists.set(false)
      this.notice.set('deleted')
    })
  }
}
