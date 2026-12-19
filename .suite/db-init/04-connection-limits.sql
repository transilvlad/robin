-- Connection budgets: a webmail login flood or an Admin burst cannot take the
-- connections Robin needs for SQL authentication, lookups and queue claims.
-- Idempotent. Existing installations apply it once with psql; see
-- doc/developer/suite-operations.md.
\set ON_ERROR_STOP on
ALTER ROLE robin_roundcube CONNECTION LIMIT 40;
ALTER ROLE robin_admin CONNECTION LIMIT 60;
ALTER ROLE robin_monitor CONNECTION LIMIT 10;

-- PostgreSQL 16+ keeps reserved_connections slots for this role's members.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'pg_use_reserved_connections') THEN
    EXECUTE 'GRANT pg_use_reserved_connections TO robin_mta, robin_mailbox';
  END IF;
END $$;
