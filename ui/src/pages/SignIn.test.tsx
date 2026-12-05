import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, vi } from 'vitest';
import { setAccessToken } from '../api/client';
import { renderAt } from '../test/render';

function json(status: number, body: unknown, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), { status, headers });
}

function renderApp(path = '/signin') {
  return renderAt(path, null);
}

const me = (over: Record<string, unknown> = {}) => ({
  universityId: '2025-4321', firstName: 'Alex', lastName: 'Rivera', middleInitial: null, email: 'a@x.edu',
  userRole: 'STUDENT', userCourse: 'IT', major: 'SE', mustChangePassword: false, ...over,
});

afterEach(() => {
  vi.restoreAllMocks();
  setAccessToken(null);
});

describe('sign in', () => {
  it('validates the University ID format and focuses the first invalid field', async () => {
    const user = userEvent.setup();
    renderApp();
    await user.type(screen.getByLabelText('University ID'), '123');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    expect(await screen.findByText(/like 2025-4321/)).toBeInTheDocument();
    await waitFor(() => expect(screen.getByLabelText('University ID')).toHaveFocus());
  });

  it('toggles password visibility from the keyboard', async () => {
    const user = userEvent.setup();
    renderApp();
    const field = screen.getByLabelText('Password');
    expect(field).toHaveAttribute('type', 'password');
    await user.tab(); // ID
    await user.tab(); // password
    await user.tab(); // toggle
    await user.keyboard('{Enter}');
    expect(field).toHaveAttribute('type', 'text');
  });

  it('shows a wrong-password message without exposing details', async () => {
    const user = userEvent.setup();
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(401, { error: 'Unauthorized', details: 'Bad credentials' })));
    renderApp();
    await user.type(screen.getByLabelText('University ID'), '2025-4321');
    await user.type(screen.getByLabelText('Password'), 'nope');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('not correct');
  });

  it('shows a 429 countdown and disables the button', async () => {
    const user = userEvent.setup();
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(429, { error: 'Too Many Requests', details: 'x' }, { 'Retry-After': '42' })));
    renderApp();
    await user.type(screen.getByLabelText('University ID'), '2025-4321');
    await user.type(screen.getByLabelText('Password'), 'whatever');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    expect(await screen.findByText(/try again in 42 seconds/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Sign in' })).toBeDisabled();
  });

  it('loads the profile after login and lands on the role home', async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn((url: string) => {
      if (url === '/app/auth/login') {
        return Promise.resolve(json(200, { success: true, data: { accessToken: 't', tokenType: 'Bearer', expiresIn: 900, mustChangePassword: false } }));
      }
      if (url === '/app/users/me') return Promise.resolve(json(200, { success: true, data: me() }));
      if (url.startsWith('/app/books/genre')) return Promise.resolve(json(200, { success: true, data: {} }));
      return Promise.resolve(json(200, { success: true, data: { content: [], number: 0, size: 12, totalElements: 0, totalPages: 0 } }));
    });
    vi.stubGlobal('fetch', fetchMock);
    renderApp();
    await user.type(screen.getByLabelText('University ID'), '2025-4321');
    await user.type(screen.getByLabelText('Password'), 'Library#2026');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    expect(await screen.findByRole('heading', { name: 'Catalog' })).toBeInTheDocument();
    expect(fetchMock.mock.calls.map((c) => c[0])).toContain('/app/users/me');
  });

  it('keeps a user with a reset password on the change-password screen', async () => {
    const user = userEvent.setup();
    vi.stubGlobal(
      'fetch',
      vi
        .fn()
        .mockResolvedValueOnce(json(200, { success: true, data: { accessToken: 't', tokenType: 'Bearer', expiresIn: 900, mustChangePassword: true } }))
        .mockResolvedValueOnce(json(200, { success: true, data: me({ mustChangePassword: true }) })),
    );
    renderApp();
    await user.type(screen.getByLabelText('University ID'), '2025-4321');
    await user.type(screen.getByLabelText('Password'), 'Temp#1234');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    expect(await screen.findByText(/reset by library staff/)).toBeInTheDocument();
  });

  it('redirects protected routes to sign-in when signed out', async () => {
    renderApp('/catalog');
    expect(await screen.findByRole('heading', { name: 'Sign in to the library' })).toBeInTheDocument();
  });
});

describe('demo accounts', () => {
  afterEach(() => {
    vi.unstubAllEnvs();
    vi.unstubAllGlobals();
  });

  it('stays hidden unless the build enables it', () => {
    renderApp();
    expect(screen.queryByRole('heading', { name: 'or try a demo account' })).toBeNull();
    expect(screen.queryByText('2025-0001')).toBeNull();
  });

  it('offers only the public patron accounts', () => {
    vi.stubEnv('VITE_DEMO_ACCOUNTS', 'true');
    renderApp();
    const cards = screen.getAllByRole('button', { name: /demo account/ });
    expect(cards.map((c) => c.textContent)).toEqual([
      expect.stringContaining('Student'), expect.stringContaining('Faculty'),
    ]);
    expect(screen.getByText("Sample data, reset regularly. Staff accounts aren't public.")).toBeInTheDocument();
  });

  it('fills the form, marks the card, and moves focus to Sign in without signing in', async () => {
    vi.stubEnv('VITE_DEMO_ACCOUNTS', 'true');
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const user = userEvent.setup();
    renderApp();
    const faculty = screen.getByRole('button', { name: /Faculty/ });
    await user.click(faculty);

    expect(screen.getByLabelText('University ID')).toHaveValue('2025-0002');
    expect(screen.getByLabelText('Password')).toHaveValue('DemoPatron@2026');
    expect(faculty).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByText('Faculty account filled in. Press Sign in to continue.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Sign in' })).toHaveFocus();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('clears the selection when the user edits a field', async () => {
    vi.stubEnv('VITE_DEMO_ACCOUNTS', 'true');
    const user = userEvent.setup();
    renderApp();
    const student = screen.getByRole('button', { name: /Student/ });
    await user.click(student);
    await user.type(screen.getByLabelText('University ID'), '9');

    expect(student).toHaveAttribute('aria-pressed', 'false');
    expect(screen.getByText("Sample data, reset regularly. Staff accounts aren't public.")).toBeInTheDocument();
  });

  it('signs in with the filled demo credentials through the normal login', async () => {
    vi.stubEnv('VITE_DEMO_ACCOUNTS', 'true');
    const fetchMock = vi.fn((url: string) => {
      if (url === '/app/auth/login') {
        return Promise.resolve(json(200, { success: true, data: { accessToken: 't', tokenType: 'Bearer', expiresIn: 900, mustChangePassword: false } }));
      }
      if (url === '/app/users/me') return Promise.resolve(json(200, { success: true, data: me({ universityId: '2025-0001' }) }));
      if (url.startsWith('/app/books/genre')) return Promise.resolve(json(200, { success: true, data: {} }));
      return Promise.resolve(json(200, { success: true, data: { content: [], number: 0, size: 12, totalElements: 0, totalPages: 0 } }));
    });
    vi.stubGlobal('fetch', fetchMock);
    const user = userEvent.setup();
    renderApp();
    await user.click(screen.getByRole('button', { name: /Student/ }));
    await user.click(screen.getByRole('button', { name: 'Sign in' }));

    expect(await screen.findByRole('heading', { name: 'Catalog' })).toBeInTheDocument();
    const login = fetchMock.mock.calls.find((c) => c[0] === '/app/auth/login') as unknown as [string, RequestInit];
    expect(JSON.parse(login[1].body as string)).toEqual({ universityId: '2025-0001', password: 'DemoPatron@2026' });
  });
});
