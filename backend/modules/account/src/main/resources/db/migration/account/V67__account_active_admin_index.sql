-- Serves the active-admin existence check (AccountJpaRepository.existsAnotherActiveAdmin)
-- so guarding the last active admin touches only admin rows instead of scanning every
-- active user account. Predicate normalisation matches RoleParser.parse.
CREATE INDEX account_active_admin_idx
    ON account.account (account_id)
    WHERE state = 'ACTIVE'
      AND upper(roles) ~ '(^|,)[[:space:]]*ADMIN[[:space:]]*(,|$)';
