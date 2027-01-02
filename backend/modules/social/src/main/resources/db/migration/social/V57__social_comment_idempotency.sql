-- Comment idempotency: a client that times out and retries POST /comments (or /replies) with the
-- same Idempotency-Key gets the original comment back instead of a second, identical one and a
-- second notification. Same pattern as upload's create idempotency (V36).
--
-- The key is scoped to the account, so two people cannot collide on a key they both picked.
ALTER TABLE social.comment ADD COLUMN idempotency_key VARCHAR(200);

-- Partial: comments posted without a key do not take part, and cost nothing here.
CREATE UNIQUE INDEX comment_account_idempotency_uq
    ON social.comment (account_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
