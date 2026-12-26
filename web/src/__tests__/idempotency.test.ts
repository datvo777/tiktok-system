import { describe, expect, it } from 'vitest';
import { createSubmitKeys } from '../idempotency';

describe('createSubmitKeys', () => {
  const counting = () => {
    let n = 0;
    return createSubmitKeys(() => `key-${++n}`);
  };

  it('keeps the key while the same text is sent again', () => {
    const keys = counting();
    expect(keys.keyFor('hello')).toBe('key-1');
    expect(keys.keyFor('hello')).toBe('key-1');
  });

  it('takes a new key once the text changes', () => {
    const keys = counting();
    keys.keyFor('hello');
    expect(keys.keyFor('hello!')).toBe('key-2');
  });

  it('takes a new key after a reset, even for the same text', () => {
    const keys = counting();
    keys.keyFor('hello');
    keys.reset();
    expect(keys.keyFor('hello')).toBe('key-2');
  });

  it('makes distinct keys on its own', () => {
    expect(createSubmitKeys().keyFor('a')).not.toBe(createSubmitKeys().keyFor('a'));
  });
});
