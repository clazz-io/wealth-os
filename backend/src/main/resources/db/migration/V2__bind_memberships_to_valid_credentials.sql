-- The runtime role cannot select stored digests. A claimed principal UUID is insufficient.
ALTER POLICY own_memberships ON wealth.membership
    USING (principal_id = (SELECT wealth.authenticate(decode(
        nullif(current_setting('wealth.credential_digest', true), ''), 'hex'))));

CREATE OR REPLACE VIEW wealth.schema_version AS SELECT 2 AS version;
