import { QueryClient } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';
import { ApiError } from '../api';
import { SESSION_LIFETIME_EXCEEDED, clearSessionCache, refreshSession, type RefreshDeps } from '../session';

const unauthenticated = (code?: string) => new ApiError(401, 'Unauthorized', undefined, code);
const run = <T>(fn: () => Promise<T>) => fn();

function deps(over: Partial<RefreshDeps> = {}): RefreshDeps {
  return {
    refresh: vi.fn().mockResolvedValue({}),
    me: vi.fn().mockResolvedValue({}),
    withLock: run,
    ...over,
  };
}

describe('refreshSession', () => {
  it('reports a successful refresh', async () => {
    expect(await refreshSession(deps())).toBe('refreshed');
  });

  it('does nothing when another tab already holds the refresh', async () => {
    const d = deps({ withLock: async () => undefined });

    expect(await refreshSession(d)).toBe('skipped');
    expect(d.refresh).not.toHaveBeenCalled();
  });

  it('does not sign out on a 401 that /me contradicts: the other tab won the race', async () => {
    const d = deps({ refresh: vi.fn().mockRejectedValue(unauthenticated()) });

    expect(await refreshSession(d)).toBe('kept');
    expect(d.me).toHaveBeenCalledTimes(1);
  });

  it('signs out when /me agrees the session is gone', async () => {
    const d = deps({
      refresh: vi.fn().mockRejectedValue(unauthenticated()),
      me: vi.fn().mockRejectedValue(unauthenticated()),
    });

    expect(await refreshSession(d)).toBe('ended');
  });

  it('says so when the session ran its full length, without asking /me', async () => {
    const d = deps({ refresh: vi.fn().mockRejectedValue(unauthenticated(SESSION_LIFETIME_EXCEEDED)) });

    expect(await refreshSession(d)).toBe('ended-lifetime');
    expect(d.me).not.toHaveBeenCalled();
  });

  it('keeps the session on failures that are not a 401', async () => {
    expect(
      await refreshSession(deps({ refresh: vi.fn().mockRejectedValue(new TypeError('Failed to fetch')) })),
    ).toBe('kept');
    expect(
      await refreshSession(deps({ refresh: vi.fn().mockRejectedValue(new ApiError(503, 'down')) })),
    ).toBe('kept');
  });

  it('keeps the session when it cannot even ask /me', async () => {
    const d = deps({
      refresh: vi.fn().mockRejectedValue(unauthenticated()),
      me: vi.fn().mockRejectedValue(new TypeError('Failed to fetch')),
    });

    expect(await refreshSession(d)).toBe('kept');
  });
});

describe('clearSessionCache', () => {
  it('nulls me and drops account-scoped caches while keeping public queries', () => {
    const qc = new QueryClient();
    qc.setQueryData(['me'], { accountId: 'a1' });
    qc.setQueryData(['notifications'], { pages: [{ unreadCount: 3 }] });
    qc.setQueryData(['notificationPreferences'], [{ type: 'NEW_LIKE', enabled: true }]);
    qc.setQueryData(['myVideos', 0], { items: [] });
    qc.setQueryData(['collections'], []);
    qc.setQueryData(['collection', 'c1'], {});
    qc.setQueryData(['saved', 'v1'], true);
    qc.setQueryData(['appealStatus', 'v1'], {});
    qc.setQueryData(['feed', 'FOR_YOU'], { pages: [] });

    clearSessionCache(qc);

    expect(qc.getQueryData(['me'])).toBeNull();
    expect(qc.getQueryData(['notifications'])).toBeUndefined();
    expect(qc.getQueryData(['notificationPreferences'])).toBeUndefined();
    expect(qc.getQueryData(['myVideos', 0])).toBeUndefined();
    expect(qc.getQueryData(['collections'])).toBeUndefined();
    expect(qc.getQueryData(['collection', 'c1'])).toBeUndefined();
    expect(qc.getQueryData(['saved', 'v1'])).toBeUndefined();
    expect(qc.getQueryData(['appealStatus', 'v1'])).toBeUndefined();
    expect(qc.getQueryData(['feed', 'FOR_YOU'])).toEqual({ pages: [] });
  });
});
