import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, vi } from 'vitest';
import { fail, ok, pageOf, patron, renderAt, routeFetch, staffUser } from '../test/render';

afterEach(() => vi.unstubAllGlobals());

const summary = (over: Record<string, unknown> = {}) => ({
  lifetimeBorrowedCount: 27, activeLoanCount: 1, overdueLoanCount: 1, balance: 35, currency: 'PHP',
  asOf: '2026-12-05T14:02:11', ...over,
});

const historyLoan = (over: Record<string, unknown> = {}) => ({
  loanId: 1, borrowerUniversityId: '2025-4321', bookId: 9, bookTitle: 'Emma', borrowedAt: '2006-12-01T10:00:00',
  dueAt: '2006-12-15T10:00:00', returnedAt: '2006-12-05T10:00:00', status: 'RETURNED', overdue: false,
  outcome: 'RETURNED_ON_TIME', fine: null, ...over,
});

describe('borrowing dashboard', () => {
  it('shows the lifetime count, the peso balance, and the history log', async () => {
    routeFetch({
      '/app/loans/me/summary': () => ok(summary()),
      '/app/loans/me': () => ok(pageOf([
        historyLoan(),
        historyLoan({ loanId: 2, bookTitle: 'Dune', borrowedAt: '2006-12-03T10:00:00', dueAt: '2006-12-17T10:00:00',
          returnedAt: '2007-01-29T10:00:00', outcome: 'RETURNED_LATE', fine: { amount: 19.99, settled: false, settlement: null } }),
        historyLoan({ loanId: 3, bookTitle: 'Ulysses', returnedAt: null, status: 'ACTIVE', overdue: true, outcome: 'OVERDUE',
          fine: { amount: 15, settled: false, settlement: null } }),
      ], { size: 12 })),
    });
    renderAt('/account');

    expect(await screen.findByText('27')).toBeInTheDocument();
    expect(screen.getByText('₱35.00')).toBeInTheDocument();
    expect(screen.getByText(/Pay this balance at the circulation desk\./)).toBeInTheDocument();

    const table = await screen.findByRole('table');
    expect(within(table).getAllByRole('columnheader').map((h) => h.textContent))
      .toEqual(['Book Name', 'Borrowed', 'Returned', 'Status']);
    const emma = within(table).getByRole('row', { name: /Emma/ });
    expect(within(emma).getByText('12-1-2006')).toBeInTheDocument();
    expect(within(emma).getByText('12-5-2006')).toBeInTheDocument();
    expect(within(emma).getByText('Successful')).toBeInTheDocument();
    const dune = within(table).getByRole('row', { name: /Dune/ });
    expect(within(dune).getByText('1-29-2007')).toBeInTheDocument();
    expect(within(dune).getByText('Overdue')).toBeInTheDocument();
    expect(within(dune).getByText(/₱19\.99 fine/)).toBeInTheDocument();
    const ulysses = within(table).getByRole('row', { name: /Ulysses/ });
    expect(within(ulysses).getByText('Not returned')).toBeInTheDocument();
  });

  it('shows a zero balance without the payment note', async () => {
    routeFetch({
      '/app/loans/me/summary': () => ok(summary({ lifetimeBorrowedCount: 0, activeLoanCount: 0, overdueLoanCount: 0, balance: 0 })),
      '/app/loans/me': () => ok(pageOf([], { size: 12 })),
    });
    renderAt('/account');

    expect(await screen.findByText('₱0.00')).toBeInTheDocument();
    expect(screen.queryByText(/circulation desk/)).toBeNull();
    expect(await screen.findByText('No loan history yet.')).toBeInTheDocument();
  });

  it('marks settled fines as paid or waived', async () => {
    routeFetch({
      '/app/loans/me/summary': () => ok(summary({ balance: 0, overdueLoanCount: 0 })),
      '/app/loans/me': () => ok(pageOf([
        historyLoan({ outcome: 'RETURNED_LATE', fine: { amount: 10, settled: true, settlement: 'WAIVED' } }),
      ], { size: 12 })),
    });
    renderAt('/account');

    expect(await screen.findByText(/₱10\.00 fine, waived/)).toBeInTheDocument();
  });

  it('offers retry when the summary cannot be read', async () => {
    routeFetch({
      '/app/loans/me/summary': () => fail(500),
      '/app/loans/me': () => ok(pageOf([], { size: 12 })),
    });
    renderAt('/account');

    expect(await screen.findByRole('button', { name: 'Try again' })).toBeInTheDocument();
  });

  it('is not shown to library staff, who have no borrowing summary', async () => {
    const mock = routeFetch({});
    renderAt('/account', staffUser);

    expect(screen.getByRole('heading', { name: 'My account' })).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: 'Borrowing' })).toBeNull();
    await waitFor(() => expect(mock.mock.calls.some((c) => c[0].includes('/app/loans/me/summary'))).toBe(false));
  });
});

describe('my account', () => {
  it('shows the profile read-only first, with the role label', async () => {
    renderAt('/account', staffUser);
    expect(screen.getByText('Librarian')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Edit profile' })).toBeInTheDocument();
    expect(screen.queryByLabelText('First name')).toBeNull();
  });

  it('sends only the changed profile fields and refreshes the profile', async () => {
    const mock = routeFetch({
      '/app/users/2025-4321': (_u, init) =>
        init?.method === 'PATCH' ? ok({ ...patron, email: 'new@x.edu' }) : ok(patron),
      '/app/users/me': () => ok({ ...patron, email: 'new@x.edu' }),
    });
    const user = userEvent.setup();
    renderAt('/account');
    await user.click(screen.getByRole('button', { name: 'Edit profile' }));
    const email = screen.getByLabelText('Email');
    await user.clear(email);
    await user.type(email, 'new@x.edu');
    await user.click(screen.getByRole('button', { name: 'Save profile' }));
    expect(await screen.findByText('Profile saved.')).toBeInTheDocument();
    const patch = mock.mock.calls.find((c) => c[1]?.method === 'PATCH')!;
    expect(JSON.parse(patch[1]!.body as string)).toEqual({ email: 'new@x.edu' });
    expect(await screen.findByText('new@x.edu')).toBeInTheDocument();
  });

  it('maps server field errors onto fields and focuses the first one', async () => {
    routeFetch({
      '/app/users/2025-4321': () => fail(400, { fieldErrors: { email: 'Email already in use' } }),
    });
    const user = userEvent.setup();
    renderAt('/account');
    await user.click(screen.getByRole('button', { name: 'Edit profile' }));
    await user.clear(screen.getByLabelText('First name'));
    await user.type(screen.getByLabelText('First name'), 'Alexa');
    await user.click(screen.getByRole('button', { name: 'Save profile' }));
    expect(await screen.findByText('Email already in use')).toBeInTheDocument();
    await waitFor(() => expect(screen.getByLabelText('Email')).toHaveFocus());
  });

  it('validates the new password against the policy before calling the API', async () => {
    const mock = routeFetch({});
    const user = userEvent.setup();
    renderAt('/account');
    await user.type(screen.getByLabelText('Current password'), 'Old#Pass123');
    await user.type(screen.getByLabelText('New password'), 'weak');
    await user.click(screen.getByRole('button', { name: 'Change password' }));
    expect(screen.getByText(/does not meet every requirement/)).toBeInTheDocument();
    // The borrowing dashboard reads its own data; no password request may be sent.
    expect(mock.mock.calls.filter((c) => c[0].includes('/password'))).toEqual([]);
  });

  it('changes the password, signs in again with the new one, and clears the fields', async () => {
    // The change revokes the current token, so the page signs in again for a fresh one.
    const mock = routeFetch({
      '/app/users/2025-4321/password': () => ok(null),
      '/app/auth/login': () => ok({ accessToken: 'fresh', tokenType: 'Bearer', expiresIn: 900, mustChangePassword: false }),
      '/app/users/me': () => ok(patron),
    });
    const user = userEvent.setup();
    renderAt('/account');
    await user.type(screen.getByLabelText('Current password'), 'Old#Pass123');
    await user.type(screen.getByLabelText('New password'), 'New#Pass456');
    await user.click(screen.getByRole('button', { name: 'Change password' }));
    expect(await screen.findByText('Password changed.')).toBeInTheDocument();
    expect(screen.getByLabelText('New password')).toHaveValue('');
    const login = mock.mock.calls.find(([url]) => String(url).endsWith('/app/auth/login'));
    expect(JSON.parse(String(login?.[1]?.body))).toEqual({ universityId: '2025-4321', password: 'New#Pass456' });
  });

  it('shows the danger zone to students only, and staff get no delete control', () => {
    const { unmount } = renderAt('/account');
    expect(screen.getByRole('button', { name: 'Delete my account' })).toBeInTheDocument();
    unmount();
    renderAt('/account', staffUser);
    expect(screen.queryByRole('button', { name: 'Delete my account' })).toBeNull();
  });

  it('requires typing the university ID before delete is enabled, then signs out', async () => {
    const mock = routeFetch({ '/app/users/2025-4321': () => ok(null) });
    const user = userEvent.setup();
    renderAt('/account');
    await user.click(screen.getByRole('button', { name: 'Delete my account' }));
    const dialog = await screen.findByRole('dialog');
    const confirm = within(dialog).getByRole('button', { name: 'Delete account' });
    expect(confirm).toBeDisabled();
    await user.type(within(dialog).getByLabelText('University ID'), '2025-4321');
    expect(confirm).toBeEnabled();
    await user.click(confirm);
    expect(await screen.findByRole('heading', { name: 'Sign in to the library' })).toBeInTheDocument();
    expect(mock.mock.calls.some((c) => c[1]?.method === 'DELETE')).toBe(true);
  });

  it('explains that an account with loan history must be kept', async () => {
    routeFetch({ '/app/users/2025-4321': () => fail(409, { code: 'RESOURCE_HAS_HISTORY' }) });
    const user = userEvent.setup();
    renderAt('/account');
    await user.click(screen.getByRole('button', { name: 'Delete my account' }));
    const dialog = await screen.findByRole('dialog');
    await user.type(within(dialog).getByLabelText('University ID'), '2025-4321');
    await user.click(within(dialog).getByRole('button', { name: 'Delete account' }));
    expect(await within(dialog).findByText(/loan history and must be kept/)).toBeInTheDocument();
  });
});
