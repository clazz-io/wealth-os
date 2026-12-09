CREATE SCHEMA wealth;
REVOKE ALL ON SCHEMA wealth FROM PUBLIC;
GRANT USAGE ON SCHEMA wealth TO wealth_app;

CREATE TABLE wealth.principal (
    id uuid PRIMARY KEY
);
CREATE TABLE wealth.access_token (
    token_hash bytea PRIMARY KEY CHECK (octet_length(token_hash) = 32),
    principal_id uuid NOT NULL REFERENCES wealth.principal,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz
);
CREATE FUNCTION wealth.authenticate(digest bytea) RETURNS uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog AS $$
    SELECT principal_id FROM wealth.access_token
    WHERE token_hash = digest AND expires_at > statement_timestamp() AND revoked_at IS NULL
$$;
REVOKE ALL ON FUNCTION wealth.authenticate(bytea) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.authenticate(bytea) TO wealth_app;

CREATE TABLE wealth.space (
    id uuid PRIMARY KEY,
    name text NOT NULL CHECK (length(trim(name)) BETWEEN 1 AND 80),
    kind text NOT NULL CHECK (kind IN ('PERSONAL','FAMILY'))
);
CREATE TABLE wealth.membership (
    space_id uuid NOT NULL REFERENCES wealth.space,
    principal_id uuid NOT NULL REFERENCES wealth.principal,
    PRIMARY KEY (space_id, principal_id)
);
CREATE INDEX ON wealth.membership (principal_id, space_id);
CREATE TABLE wealth.account (
    space_id uuid NOT NULL REFERENCES wealth.space,
    id text NOT NULL,
    class text NOT NULL CHECK (class IN ('ASSET','LIABILITY','EQUITY','INCOME','EXPENSE')),
    PRIMARY KEY (space_id, id)
);
-- M0 uses CNY fen. An event and its postings become immutable at commit.
CREATE TABLE wealth.event (
    space_id uuid NOT NULL REFERENCES wealth.space,
    id text NOT NULL,
    source_ref text NOT NULL CHECK (length(trim(source_ref)) > 0),
    booked_on date NOT NULL,
    currency text NOT NULL DEFAULT 'CNY' CHECK (currency = 'CNY'),
    created_xid xid8 NOT NULL DEFAULT pg_current_xact_id(),
    PRIMARY KEY (space_id, id),
    UNIQUE (space_id, source_ref)
);
CREATE TABLE wealth.posting (
    space_id uuid NOT NULL,
    event_id text NOT NULL,
    line_no integer NOT NULL CHECK (line_no > 0),
    account_id text NOT NULL,
    -- Debit positive, credit negative. Refunds reverse the original signs.
    amount_fen bigint NOT NULL CHECK (amount_fen <> 0),
    PRIMARY KEY (space_id, event_id, line_no),
    FOREIGN KEY (space_id, event_id) REFERENCES wealth.event,
    FOREIGN KEY (space_id, account_id) REFERENCES wealth.account
);
CREATE INDEX ON wealth.posting (space_id, account_id);

CREATE FUNCTION wealth.check_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.created_xid <> pg_current_xact_id() OR
       (SELECT count(*) < 2 OR sum(amount_fen) <> 0 FROM wealth.posting
        WHERE space_id = NEW.space_id AND event_id = NEW.id) THEN
        RAISE EXCEPTION 'journal event must contain balanced postings' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER balanced_event AFTER INSERT ON wealth.event
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION wealth.check_event();

CREATE FUNCTION wealth.check_new_posting() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM wealth.event WHERE space_id = NEW.space_id
                   AND id = NEW.event_id AND created_xid = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'postings require a new event in the same transaction' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER new_posting BEFORE INSERT ON wealth.posting
    FOR EACH ROW EXECUTE FUNCTION wealth.check_new_posting();
-- Also guards writers that switch deferred constraints to immediate mid-transaction.
CREATE FUNCTION wealth.check_posting_balance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT sum(amount_fen) FROM wealth.posting
        WHERE space_id = NEW.space_id AND event_id = NEW.event_id) <> 0 THEN
        RAISE EXCEPTION 'journal postings do not balance' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER balanced_postings AFTER INSERT ON wealth.posting
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION wealth.check_posting_balance();

CREATE FUNCTION wealth.reject_edit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'posted ledger is append-only' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER immutable_event BEFORE UPDATE OR DELETE ON wealth.event
    FOR EACH ROW EXECUTE FUNCTION wealth.reject_edit();
CREATE TRIGGER immutable_posting BEFORE UPDATE OR DELETE ON wealth.posting
    FOR EACH ROW EXECUTE FUNCTION wealth.reject_edit();

ALTER TABLE wealth.membership ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_memberships ON wealth.membership FOR SELECT TO wealth_app
    USING (principal_id = nullif(current_setting('wealth.principal_id', true), '')::uuid);
ALTER TABLE wealth.space ENABLE ROW LEVEL SECURITY;
CREATE POLICY visible_spaces ON wealth.space FOR SELECT TO wealth_app
    USING (id IN (SELECT space_id FROM wealth.membership));
ALTER TABLE wealth.account ENABLE ROW LEVEL SECURITY;
ALTER TABLE wealth.event ENABLE ROW LEVEL SECURITY;
ALTER TABLE wealth.posting ENABLE ROW LEVEL SECURITY;
CREATE POLICY visible_accounts ON wealth.account FOR SELECT TO wealth_app
    USING (space_id IN (SELECT space_id FROM wealth.membership));
CREATE POLICY visible_events ON wealth.event FOR SELECT TO wealth_app
    USING (space_id IN (SELECT space_id FROM wealth.membership));
CREATE POLICY visible_postings ON wealth.posting FOR SELECT TO wealth_app
    USING (space_id IN (SELECT space_id FROM wealth.membership));

CREATE VIEW wealth.schema_version AS SELECT 1 AS version;
GRANT SELECT ON wealth.space, wealth.membership, wealth.account, wealth.event,
    wealth.posting, wealth.schema_version TO wealth_app;
