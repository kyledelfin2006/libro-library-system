/**
 * Public demo patrons (docs/guides/demo-accounts.md). Their password is published on purpose: they are patron-only
 * accounts with synthetic data. Staff credentials are never listed here.
 */
export interface DemoAccount {
  role: 'Student' | 'Faculty';
  universityId: string;
}

export const DEMO_PASSWORD = 'DemoPatron@2026';

export const DEMO_ACCOUNTS: readonly DemoAccount[] = [
  { role: 'Student', universityId: '2025-0001' },
  { role: 'Faculty', universityId: '2025-0002' },
];

/** The panel shows only in builds made with VITE_DEMO_ACCOUNTS=true, such as the public demo. */
export function demoAccountsEnabled(): boolean {
  return import.meta.env.VITE_DEMO_ACCOUNTS === 'true';
}
