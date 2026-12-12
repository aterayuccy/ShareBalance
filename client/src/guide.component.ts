import { Component, EventEmitter, Input, Output } from '@angular/core'

@Component({
  selector: 'app-guide',
  standalone: true,
  templateUrl: './guide.component.html',
  styleUrl: './guide.component.css'
})
export class GuideComponent {
  @Input({required: true}) lang!: 'en' | 'zh'
  @Output() home = new EventEmitter<void>()

  t(en: string, zh: string) {
    return this.lang === 'zh' ? zh : en
  }

  returnHome(event: MouseEvent) {
    if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
    event.preventDefault()
    this.home.emit()
  }
}
