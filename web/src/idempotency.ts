/**
 * Idempotency-Keys for one composer. Sending the same text again after a failure reuses the key, so a
 * post the server saved before the client gave up is handed back instead of being posted twice.
 */
export function createSubmitKeys(newKey: () => string = randomKey) {
  let last: { text: string; key: string } | null = null;
  return {
    keyFor(text: string): string {
      if (last?.text !== text) last = { text, key: newKey() };
      return last.key;
    },
    /** After a success, or a refusal of the key: the next send is a new post. */
    reset(): void {
      last = null;
    },
  };
}

/** Not crypto.randomUUID, which only exists on HTTPS and localhost. */
function randomKey(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('');
}
