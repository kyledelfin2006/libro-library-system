import { useQuery } from '@tanstack/react-query';
import { useRef, useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { changePassword } from '../api/auth';
import { ApiError } from '../api/client';
import { mySummary } from '../api/loans';
import { deleteUser } from '../api/users';
import { useAuth } from '../auth/AuthProvider';
import { ROLE_LABEL, can } from '../auth/permissions';
import { BorrowingHistoryTable } from '../components/BorrowingHistoryTable';
import { PasswordChecklist } from '../components/PasswordChecklist';
import { ProfileForm } from '../components/ProfileForm';
import { PasswordField, TextField } from '../components/TextField';
import { useToast } from '../components/Toast';
import { Button, Dialog, ErrorState, Skeleton } from '../components/ui';
import { describeError, useFocusFirstInvalid } from '../lib/forms';
import { formatPeso } from '../lib/money';
import { isPasswordValid } from '../lib/password';


/**
 * My Account: for students and faculty, a borrowing dashboard (lifetime count, peso balance, history) first; then
 * profile (read, then edit), password change, and a danger zone for students and faculty only.
 */
export function Account() {
  const { user } = useAuth();
  if (!user) return null;
  return (
    <section>
      <h1>My account</h1>
      {can(user.userRole, 'borrowerSummary') && <BorrowingDashboard />}
      <div className="account-grid">
        <Profile />
        <Security />
      </div>
      {can(user.userRole, 'deleteOwnAccount') && <DangerZone />}
    </section>
  );
}

/** One labelled figure; the value shows a skeleton while loading. */
function SummaryTile({ label, value, pending }: { label: string; value: string | number | undefined; pending: boolean }) {
  return (
    <div className="tile">
      <span className="tile-label">{label}</span>
      <span className="tile-value">{pending ? <Skeleton width={64} height={28} /> : (value ?? '-')}</span>
    </div>
  );
}

/** Lifetime borrowed count and current balance in PHP from the server, then the borrowing history table. */
function BorrowingDashboard() {
  const summary = useQuery({ queryKey: ['borrowerSummary'], queryFn: mySummary });
  const data = summary.data;

  return (
    <section aria-labelledby="borrowing-heading">
      <h2 id="borrowing-heading">Borrowing</h2>
      {summary.isError ? (
        <ErrorState error={summary.error} onRetry={() => void summary.refetch()} />
      ) : (
        <div className="tiles">
          <SummaryTile label="Books borrowed (lifetime)" value={data?.lifetimeBorrowedCount} pending={summary.isPending} />
          <SummaryTile label="Current balance" value={data && formatPeso(data.balance)} pending={summary.isPending} />
        </div>
      )}
      {data && data.balance > 0 && (
        <p className="field-hint">
          Pay this balance at the circulation desk.
          {data.overdueLoanCount > 0 && ' Fines on overdue books keep growing each day until you return them.'}
        </p>
      )}
      <h3>Borrowing history</h3>
      <BorrowingHistoryTable />
    </section>
  );
}

function Profile() {
  const { user, refreshUser } = useAuth();
  const { notify } = useToast();
  const [editing, setEditing] = useState(false);
  if (!user) return null;

  return (
    <div className="panel">
      <h2>Profile</h2>
      {!editing ? (
        <>
          <dl className="catalog-card">
            <div><dt>University ID</dt><dd>{user.universityId}</dd></div>
            <div><dt>Name</dt><dd>{user.firstName} {user.middleInitial ? `${user.middleInitial}. ` : ''}{user.lastName}</dd></div>
            <div><dt>Email</dt><dd>{user.email}</dd></div>
            <div><dt>Role</dt><dd>{ROLE_LABEL[user.userRole]}</dd></div>
            {user.userCourse && <div><dt>Course</dt><dd>{user.userCourse}{user.major ? ` / ${user.major}` : ''}</dd></div>}
          </dl>
          <Button variant="secondary" onClick={() => setEditing(true)}>Edit profile</Button>
        </>
      ) : (
        <ProfileForm
          target={user}
          onCancel={() => setEditing(false)}
          onSaved={async (saved) => {
            if (saved) {
              await refreshUser();
              notify('Profile saved.');
            }
            setEditing(false);
          }}
        />
      )}
    </div>
  );
}

function Security() {
  const { user, signIn } = useAuth();
  const { notify } = useToast();
  const form = useRef<HTMLFormElement>(null);
  const [current, setCurrent] = useState('');
  const [next, setNext] = useState('');
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [attempt, setAttempt] = useState(0);
  useFocusFirstInvalid(form, attempt);
  if (!user) return null;

  async function submit(e: FormEvent) {
    e.preventDefault();
    if (saving || !user) return;
    const found: Record<string, string> = {};
    if (!current) found.currentPassword = 'Enter your current password.';
    if (!isPasswordValid(next)) found.newPassword = 'The new password does not meet every requirement below.';
    setErrors(found);
    setFormError(null);
    if (Object.keys(found).length > 0) {
      setAttempt((n) => n + 1);
      return;
    }
    setSaving(true);
    try {
      await changePassword(user.universityId, current, next);
      // A password change revokes every earlier token, so sign in again with the new password for a fresh one.
      await signIn(user.universityId, next);
      setCurrent('');
      setNext('');
      notify('Password changed.');
    } catch (err) {
      if (err instanceof ApiError && Object.keys(err.fieldErrors).length > 0) {
        const { _global, ...fields } = err.fieldErrors;
        setErrors(fields);
        if (_global) setFormError(_global);
        setAttempt((n) => n + 1);
      } else {
        setFormError(describeError(err));
      }
    } finally {
      setSaving(false);
    }
  }

  return (
    <div className="panel">
      <h2>Security</h2>
      <form ref={form} onSubmit={submit} noValidate>
        {formError && <p className="form-error" role="alert">{formError}</p>}
        <PasswordField label="Current password" value={current} onChange={(e) => setCurrent(e.target.value)}
          error={errors.currentPassword} autoComplete="current-password" />
        <PasswordField label="New password" value={next} onChange={(e) => setNext(e.target.value)}
          error={errors.newPassword} autoComplete="new-password" />
        <PasswordChecklist value={next} />
        <Button type="submit" disabled={saving}>{saving ? 'Saving…' : 'Change password'}</Button>
      </form>
    </div>
  );
}

/** Self-delete for students and faculty. The owner must type their university ID; loan history blocks it (409). */
function DangerZone() {
  const { user, signOut } = useAuth();
  const { notify } = useToast();
  const navigate = useNavigate();
  const [open, setOpen] = useState(false);
  const [typed, setTyped] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  if (!user) return null;

  async function confirm() {
    if (!user || typed !== user.universityId || busy) return;
    setBusy(true);
    setError(null);
    try {
      await deleteUser(user.universityId);
      signOut();
      notify('Your account was deleted.');
      navigate('/signin', { replace: true });
    } catch (err) {
      setError(
        err instanceof ApiError && err.code === 'RESOURCE_HAS_HISTORY'
          ? 'Your account has loan history and must be kept. Ask library staff for help.'
          : describeError(err),
      );
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="panel danger-zone">
      <h2>Danger zone</h2>
      <p className="muted">Deleting your account cannot be undone.</p>
      <Button variant="danger" onClick={() => { setTyped(''); setError(null); setOpen(true); }}>Delete my account</Button>
      <Dialog
        open={open}
        title="Delete your account?"
        confirmLabel="Delete account"
        danger
        busy={busy}
        confirmDisabled={typed !== user.universityId}
        onConfirm={() => void confirm()}
        onClose={() => !busy && setOpen(false)}
      >
        <p>Type your University ID <strong>{user.universityId}</strong> to confirm.</p>
        <TextField label="University ID" value={typed} onChange={(e) => setTyped(e.target.value)} autoComplete="off" />
        {typed !== '' && typed !== user.universityId && <p className="field-hint">The ID does not match yet.</p>}
        {error && <p className="form-error" role="alert">{error}</p>}
      </Dialog>
    </div>
  );
}
