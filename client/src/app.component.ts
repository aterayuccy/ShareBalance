import { ChangeDetectionStrategy, ChangeDetectorRef, Component, ElementRef, HostListener, OnInit, ViewChild, inject } from '@angular/core';
import { CalculatorComponent } from './calculator.component';
import { AccountApiError, AccountSession, accountRequest, getSession } from './account-api';

type Mode = 'login' | 'register' | 'account' | 'rename' | 'password' | 'delete';
type Lang = 'en' | 'zh';
const copy = {
  en: {
    brand: 'Share Balance', menu: 'Open menu', accountMenu: 'Account menu', manage: 'Account management',
    language: 'Language', theme: 'Theme', light: 'Light', dark: 'Dark', access: 'Register / Sign in',
    login: 'Sign in', register: 'Register', logout: 'Sign out', name: 'Username', newName: 'New username',
    pass: 'Password', currentPass: 'Current password', newPass: 'New password', rename: 'Change username',
    passwordChange: 'Change password', remove: 'Delete account', close: 'Close', cancel: 'Cancel',
    deleteWarning: 'Deleting your account permanently removes your username and all your saved portfolios. Enter your current password to confirm.',
    passHint: 'Use at least 12 letters and digits, with at least one of each.',
    busy: 'Please wait…', confirmDelete: 'Permanently delete account', save: 'Save changes',
    renamed: 'Username updated.', passwordChanged: 'Password updated.',
    username_invalid: 'Use 1–40 letters, numbers, periods, hyphens or underscores for your username.',
    username_taken: 'That username is already in use.', password_invalid: 'Enter a valid new password.',
    credentials_invalid: 'The username or password is incorrect.', current_password_invalid: 'The current password is incorrect.',
    auth_required: 'Please sign in to continue.', csrf_invalid: 'Your session changed. Please try again.',
    rate_limited: 'Too many attempts. Please try again later.', request_invalid: 'Check the fields and try again.',
    server_error: 'The account service could not complete the request. Please try again.'
  },
  zh: {
    brand: '股數平衡器', menu: '開啟選單', accountMenu: '帳號選單', manage: '帳號管理',
    language: '語系', theme: '色系', light: '淺色', dark: '深色', access: '註冊／登入',
    login: '登入', register: '註冊', logout: '登出', name: '使用者名稱', newName: '新使用者名稱',
    pass: '密碼', currentPass: '目前密碼', newPass: '新密碼', rename: '更改使用者名稱',
    passwordChange: '更改密碼', remove: '刪除帳號', close: '關閉', cancel: '取消',
    deleteWarning: '刪除後，帳號和所有已儲存的投資組合都會永久移除。請輸入目前密碼以確認。',
    passHint: '密碼限英文字母與數字，至少 12 碼，兩者至少各一碼。',
    busy: '處理中…', confirmDelete: '永久刪除帳號', save: '儲存變更',
    renamed: '使用者名稱已更新。', passwordChanged: '密碼已更新。',
    username_invalid: '使用者名稱限 1～40 個字元，可用文字、數字、半形句點、連字號或底線。',
    username_taken: '這個使用者名稱已有人使用。', password_invalid: '請依密碼規則輸入新密碼。',
    credentials_invalid: '使用者名稱或密碼有誤。', current_password_invalid: '目前密碼有誤。',
    auth_required: '請重新登入後繼續。', csrf_invalid: '登入狀態已變更，請重試。',
    rate_limited: '嘗試次數過多，請稍後再試。', request_invalid: '請檢查欄位後再試一次。',
    server_error: '目前無法完成帳號操作，請稍後再試。'
  }
} as const;
type Message = keyof typeof copy.en;

function readPreference(key: string): string | null {
  try { return localStorage.getItem('sharebalance.' + key); } catch { return null; }
}
function savePreference(key: string, value: string): void {
  try { localStorage.setItem('sharebalance.' + key, value); } catch { /* Still usable for this page. */ }
}

@Component({
  selector: 'app-root',
  standalone: true,
  imports: [CalculatorComponent],
  changeDetection: ChangeDetectionStrategy.Default,
  templateUrl: './app.component.html',
  styleUrl: './app.component.css'
})
export class AppComponent implements OnInit {
  @ViewChild('dialog', { static: true }) private dialog!: ElementRef<HTMLDialogElement>;
  @ViewChild('menuWrap', { static: true }) private menuWrap!: ElementRef<HTMLElement>;
  @ViewChild('menuButton', { static: true }) private menuButton!: ElementRef<HTMLButtonElement>;
  @ViewChild('accountForm') private form?: ElementRef<HTMLFormElement>;
  private readonly cd = inject(ChangeDetectorRef);
  private message: Message | null = null;
  lang: Lang = readPreference('language') === 'zh' ? 'zh' : 'en';
  theme: 'light' | 'dark' = readPreference('theme') === 'dark' ? 'dark' : 'light';
  username: string | null = null;
  accountId: number | null = null;
  mode: Mode = 'login';
  busy = false;
  dialogOpen = false;
  menuOpen = false;
  successful = false;

  get t() { return copy[this.lang]; }
  get notice() { return this.message ? this.t[this.message] : ''; }
  get initial() { return Array.from(this.username ?? '')[0] ?? ''; }
  get submitLabel() {
    if (this.busy) return this.t.busy;
    if (this.mode === 'login' || this.mode === 'register') return this.t[this.mode];
    return this.mode === 'delete' ? this.t.confirmDelete : this.t.save;
  }

  ngOnInit() {
    document.documentElement.lang = this.lang === 'en' ? 'en' : 'zh-Hant';
    document.documentElement.dataset['theme'] = this.theme;
    // Guest calculation is usable even if the session endpoint is temporarily unavailable.
    void getSession().catch(() => {});
  }

  @HostListener('window:sharebalance:session', ['$event'])
  sessionChanged(event: Event) {
    const session = (event as CustomEvent<AccountSession>).detail;
    const changed = this.username !== session.username || this.accountId !== session.accountId;
    this.username = session.username;
    this.accountId = session.accountId;
    if (changed && this.dialogOpen && !this.busy) this.selectMode(this.username ? 'account' : 'login');
    this.cd.markForCheck();
  }
  changeLanguage(value: string) {
    this.lang = value === 'zh' ? 'zh' : 'en';
    document.documentElement.lang = this.lang === 'en' ? 'en' : 'zh-Hant';
    savePreference('language', this.lang);
  }
  changeTheme(value: string) {
    this.theme = value === 'dark' ? 'dark' : 'light';
    document.documentElement.dataset['theme'] = this.theme;
    savePreference('theme', this.theme);
  }
  @HostListener('document:pointerdown', ['$event'])
  outsideMenu(event: PointerEvent) {
    if (this.menuOpen && !this.menuWrap.nativeElement.contains(event.target as Node)) this.menuOpen = false;
  }
  leaveMenu(event: FocusEvent) {
    if (event.relatedTarget && !this.menuWrap.nativeElement.contains(event.relatedTarget as Node)) this.menuOpen = false;
  }
  dismissMenu() {
    this.menuOpen = false;
    this.menuButton.nativeElement.focus();
  }
  openAccount() {
    this.menuOpen = false;
    this.dialogOpen = true;
    this.selectMode(this.username ? 'account' : 'login');
    this.cd.detectChanges();
    this.dialog.nativeElement.showModal();
  }
  selectMode(mode: Mode) {
    this.form?.nativeElement.reset();
    this.mode = mode;
    this.message = null;
    this.successful = false;
  }
  closeDialog() { this.dialog.nativeElement.close(); }
  cancelDialog(event: Event) { if (this.busy) event.preventDefault(); }
  onDialogClosed() {
    this.dialogOpen = false;
    this.message = null;
    this.menuButton.nativeElement.focus();
  }
  private showError(error: unknown) {
    const key = error instanceof AccountApiError ? error.code : 'server_error';
    this.message = Object.hasOwn(copy.en, key) ? key as Message : 'server_error';
    this.successful = false;
  }
  async logout() {
    if (this.busy) return;
    this.busy = true;
    try {
      await accountRequest<AccountSession>('logout', {});
      this.dismissMenu();
      this.message = null;
    } catch (error) { this.showError(error); }
    finally { this.busy = false; this.cd.markForCheck(); }
  }
  async submit(event: Event) {
    event.preventDefault();
    if (this.busy) return;
    const fields = new FormData(event.target as HTMLFormElement);
    const name = String(fields.get('username') ?? '').trim();
    const currentPassword = String(fields.get('password') ?? '');
    const newPassword = String(fields.get('newPassword') ?? '');
    const action = this.mode;
    if (action === 'account') return;
    if ((action === 'password' || action === 'register') && !/^(?=.*[a-zA-Z])(?=.*[0-9])[a-zA-Z0-9]{12,}$/.test(newPassword)) {
      this.showError(new AccountApiError('password_invalid'));
      return;
    }
    let data: Record<string, unknown>;
    switch (action) {
      case 'login': data = { username: name, password: currentPassword }; break;
      case 'register': data = { username: name, password: newPassword }; break;
      case 'rename': data = { username: name, currentPassword }; break;
      case 'password': data = { currentPassword, newPassword }; break;
      case 'delete': data = { currentPassword }; break;
    }
    this.busy = true;
    this.message = null;
    try {
      await accountRequest<AccountSession>(action, data);
      if (action === 'rename' || action === 'password') {
        this.selectMode('account');
        this.successful = true;
        this.message = action === 'rename' ? 'renamed' : 'passwordChanged';
      } else {
        this.closeDialog();
      }
    } catch (error) {
      if (!this.username && action !== 'login' && action !== 'register') this.selectMode('login');
      this.showError(error);
    } finally { this.busy = false; this.cd.markForCheck(); }
  }
}
