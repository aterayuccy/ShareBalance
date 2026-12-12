import { Component, Input } from '@angular/core'

@Component({
  selector: 'app-guide',
  standalone: true,
  templateUrl: './guide.component.html',
  styleUrl: './guide.component.css'
})
export class GuideComponent {
  @Input({required: true}) lang!: 'en' | 'zh'

  t(en: string, zh: string) {
    return this.lang === 'zh' ? zh : en
  }
}
