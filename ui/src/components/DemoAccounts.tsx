import { DEMO_ACCOUNTS, type DemoAccount } from '../lib/demoAccounts';

/**
 * "Or try a demo account": one card per demo patron. Picking a card fills the sign-in form; it never signs in by
 * itself, so the normal validation and sign-in path stay the only way in.
 */
export function DemoAccounts({ selected, onPick }: { selected: string | null; onPick: (account: DemoAccount) => void }) {
  const picked = DEMO_ACCOUNTS.find((a) => a.universityId === selected);
  return (
    <section className="demo-accounts" aria-labelledby="demo-accounts-heading">
      <h2 id="demo-accounts-heading" className="demo-divider">
        <span>or try a demo account</span>
      </h2>
      <div className="demo-grid">
        {DEMO_ACCOUNTS.map((account) => (
          <button
            key={account.universityId}
            type="button"
            className="demo-card"
            aria-pressed={account.universityId === selected}
            onClick={() => onPick(account)}
          >
            <span className="demo-avatar" aria-hidden="true">{account.role[0]}</span>
            <span className="demo-text">
              <span className="demo-role">{account.role}</span>
              <span className="demo-id">{account.universityId}</span>
            </span>
            <span className="visually-hidden"> demo account: fill in the sign-in form</span>
          </button>
        ))}
      </div>
      <p className="field-hint demo-status" aria-live="polite">
        {picked
          ? `${picked.role} account filled in. Press Sign in to continue.`
          : "Sample data, reset regularly. Staff accounts aren't public."}
      </p>
    </section>
  );
}
