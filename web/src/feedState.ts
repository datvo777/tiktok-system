/**
 * What the feed list shows, worked out from the query's flags. Kept free of React
 * so the order these are checked in can be tested without a DOM.
 */
export type FeedState = 'loading' | 'error' | 'empty' | 'ready' | 'end' | 'loadMoreError';

export function deriveFeedState(query: {
  isPending: boolean;
  isError: boolean;
  isFetchNextPageError: boolean;
  hasNextPage: boolean;
  itemsLength: number;
}): FeedState {
  if (query.isPending) return 'loading';
  if (query.itemsLength === 0) {
    // A failed load is not an empty catalogue.
    if (query.isError) return 'error';
    // The server drops withdrawn videos from a page after cutting it, so a page
    // can be empty while more follow.
    return query.hasNextPage ? 'loading' : 'empty';
  }
  // Stays set while a retry is in flight, so the slide the viewer is on does not
  // vanish from under them and come back if the retry fails too.
  if (query.isFetchNextPageError) return 'loadMoreError';
  return query.hasNextPage ? 'ready' : 'end';
}

/** Videos, plus the slide after the last one that says why the list stops there. */
export function slideCount(itemsLength: number, state: FeedState): number {
  return itemsLength + (state === 'end' || state === 'loadMoreError' ? 1 : 0);
}

/**
 * Whether to ask for the next page without the viewer doing anything: a couple of
 * slides before they run out. Never after that request has failed -- the failure
 * clears `isFetchingNextPage`, which would send it again at once, for as long as
 * the viewer stayed near the end.
 */
export function shouldPrefetch(query: {
  activeIndex: number;
  itemsLength: number;
  hasNextPage: boolean;
  isFetchingNextPage: boolean;
  isFetchNextPageError: boolean;
}): boolean {
  return (
    query.hasNextPage &&
    !query.isFetchingNextPage &&
    !query.isFetchNextPageError &&
    query.activeIndex >= query.itemsLength - 2
  );
}

/**
 * Keeps the first appearance of each video. Pages cut from two different
 * rankings can overlap, and a repeat would be a duplicate React key.
 */
export function dedupeByVideoId<T extends { videoId: string }>(items: T[]): T[] {
  const seen = new Set<string>();
  return items.filter((item) => {
    if (seen.has(item.videoId)) return false;
    seen.add(item.videoId);
    return true;
  });
}
