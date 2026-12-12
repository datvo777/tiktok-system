import { describe, expect, it } from 'vitest';
import { dedupeByVideoId, deriveFeedState, shouldPrefetch, slideCount } from '../feedState';

const loaded = {
  isPending: false,
  isError: false,
  isFetchNextPageError: false,
  hasNextPage: true,
  itemsLength: 20,
};

describe('deriveFeedState', () => {
  it('is loading until the first page answers', () => {
    expect(deriveFeedState({ ...loaded, isPending: true, hasNextPage: false, itemsLength: 0 })).toBe(
      'loading',
    );
  });

  it('tells a failed first load apart from an empty catalogue', () => {
    const nothing = { ...loaded, hasNextPage: false, itemsLength: 0 };
    expect(deriveFeedState({ ...nothing, isError: true })).toBe('error');
    expect(deriveFeedState(nothing)).toBe('empty');
  });

  it('keeps loading when a page came back empty but more follow', () => {
    expect(deriveFeedState({ ...loaded, itemsLength: 0 })).toBe('loading');
  });

  it('is ready while more pages follow and ends when none do', () => {
    expect(deriveFeedState(loaded)).toBe('ready');
    expect(deriveFeedState({ ...loaded, hasNextPage: false })).toBe('end');
  });

  it('reports a failed next page rather than ready or end', () => {
    const failed = { ...loaded, isError: true, isFetchNextPageError: true };
    expect(deriveFeedState(failed)).toBe('loadMoreError');
    expect(deriveFeedState({ ...failed, hasNextPage: false })).toBe('loadMoreError');
  });

  // A background refetch that fails leaves the videos already on screen usable.
  it('does not replace a loaded list with an error when a refetch fails', () => {
    expect(deriveFeedState({ ...loaded, isError: true })).toBe('ready');
    expect(deriveFeedState({ ...loaded, isError: true, hasNextPage: false })).toBe('end');
  });
});

describe('slideCount', () => {
  it('adds a closing slide only at the end of the list or after a failed page', () => {
    expect(slideCount(20, 'ready')).toBe(20);
    expect(slideCount(20, 'end')).toBe(21);
    expect(slideCount(20, 'loadMoreError')).toBe(21);
    expect(slideCount(0, 'empty')).toBe(0);
    expect(slideCount(0, 'error')).toBe(0);
    expect(slideCount(0, 'loading')).toBe(0);
  });
});

describe('shouldPrefetch', () => {
  const nearEnd = {
    activeIndex: 18,
    itemsLength: 20,
    hasNextPage: true,
    isFetchingNextPage: false,
    isFetchNextPageError: false,
  };

  it('asks for the next page two slides before the last video', () => {
    expect(shouldPrefetch({ ...nearEnd, activeIndex: 17 })).toBe(false);
    expect(shouldPrefetch(nearEnd)).toBe(true);
  });

  it('does not ask while a request is running or there is nothing more', () => {
    expect(shouldPrefetch({ ...nearEnd, isFetchingNextPage: true })).toBe(false);
    expect(shouldPrefetch({ ...nearEnd, hasNextPage: false })).toBe(false);
  });

  it('does not repeat a request that failed, even on the closing slide', () => {
    expect(shouldPrefetch({ ...nearEnd, isFetchNextPageError: true })).toBe(false);
    expect(shouldPrefetch({ ...nearEnd, activeIndex: 20, isFetchNextPageError: true })).toBe(false);
  });

  it('moves past a page that came back empty', () => {
    expect(shouldPrefetch({ ...nearEnd, activeIndex: 0, itemsLength: 0 })).toBe(true);
  });
});

describe('dedupeByVideoId', () => {
  it('keeps the first appearance of each video and the order', () => {
    const items = [
      { videoId: 'a', page: 0 },
      { videoId: 'b', page: 0 },
      { videoId: 'a', page: 1 },
      { videoId: 'c', page: 1 },
    ];
    expect(dedupeByVideoId(items)).toEqual([items[0], items[1], items[3]]);
  });
});
