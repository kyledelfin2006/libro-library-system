/**
 * Returns the URL when it is an https link to an allowed host, otherwise `null`.
 *
 * React escapes text but does not block `javascript:` or `data:` values in `href`, so any link built from data the UI
 * did not author (such as the generated release history) must pass through here first. Only exact host names and
 * their subdomains are accepted, and credentials in the URL are refused.
 */
export function safeExternalUrl(value: unknown, allowedHosts: readonly string[] = ['github.com']): string | null {
  if (typeof value !== 'string') return null;
  let url: URL;
  try {
    url = new URL(value);
  } catch {
    return null;
  }
  if (url.protocol !== 'https:' || url.username || url.password) return null;
  const host = url.hostname.toLowerCase();
  const allowed = allowedHosts.some((h) => host === h || host.endsWith(`.${h}`));
  return allowed ? url.href : null;
}
