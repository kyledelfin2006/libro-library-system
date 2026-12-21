import { safeExternalUrl } from './safeUrl';

describe('safeExternalUrl', () => {
  it('accepts https links to GitHub', () => {
    expect(safeExternalUrl('https://github.com/o/r/releases/tag/v1.0.0')).toBe('https://github.com/o/r/releases/tag/v1.0.0');
    expect(safeExternalUrl('https://api.github.com/x')).toBe('https://api.github.com/x');
  });

  it('rejects script and data URLs', () => {
    expect(safeExternalUrl('javascript:alert(1)')).toBeNull();
    expect(safeExternalUrl('JaVaScRiPt:alert(1)')).toBeNull();
    expect(safeExternalUrl('data:text/html,<script>alert(1)</script>')).toBeNull();
    expect(safeExternalUrl('vbscript:msgbox(1)')).toBeNull();
  });

  it('rejects plain http, other hosts, lookalike hosts and embedded credentials', () => {
    expect(safeExternalUrl('http://github.com/o/r')).toBeNull();
    expect(safeExternalUrl('https://evil.example/o/r')).toBeNull();
    expect(safeExternalUrl('https://github.com.evil.example/o/r')).toBeNull();
    expect(safeExternalUrl('https://notgithub.com/o/r')).toBeNull();
    expect(safeExternalUrl('https://user:pass@github.com/o/r')).toBeNull();
  });

  it('rejects values that are not URLs', () => {
    expect(safeExternalUrl('')).toBeNull();
    expect(safeExternalUrl('/relative/path')).toBeNull();
    expect(safeExternalUrl(undefined)).toBeNull();
    expect(safeExternalUrl(42)).toBeNull();
  });
});
