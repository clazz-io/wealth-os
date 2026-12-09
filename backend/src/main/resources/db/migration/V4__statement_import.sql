CREATE TABLE wealth.statement_import (
    space_id uuid NOT NULL REFERENCES wealth.space,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    provider text NOT NULL,
    statement_ref text NOT NULL,
    account_id text NOT NULL,
    starts_on date NOT NULL,
    ends_on date NOT NULL,
    opening_fen bigint NOT NULL,
    closing_fen bigint NOT NULL,
    rows jsonb NOT NULL,
    receipts jsonb,
    staged_by uuid NOT NULL REFERENCES wealth.principal,
    confirmed_by uuid REFERENCES wealth.principal,
    confirmed_at timestamptz,
    PRIMARY KEY (space_id,id),
    UNIQUE (space_id,provider,account_id,statement_ref),
    FOREIGN KEY (space_id,account_id) REFERENCES wealth.account,
    CHECK (starts_on <= ends_on)
);
ALTER TABLE wealth.statement_import ENABLE ROW LEVEL SECURITY;
CREATE POLICY visible_statements ON wealth.statement_import FOR SELECT TO wealth_app
    USING (space_id IN (SELECT space_id FROM wealth.membership));
GRANT SELECT ON wealth.statement_import TO wealth_app;

CREATE FUNCTION wealth.stage_statement(s uuid, p text, ref text, account text, first_day date, last_day date,
                                        opening bigint, closing bigint, normalized jsonb)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE actor uuid; batch wealth.statement_import;
BEGIN
    actor := wealth.lock_writer(s);
    IF NOT EXISTS (SELECT 1 FROM wealth.account a WHERE a.space_id=s AND a.id=account
                   AND a.class IN ('ASSET','LIABILITY')) THEN
        RAISE EXCEPTION 'statement account unavailable' USING ERRCODE='WX422';
    END IF;
    SELECT * INTO batch FROM wealth.statement_import
        WHERE space_id=s AND provider=p AND account_id=account AND statement_ref=ref;
    IF FOUND THEN
        IF ROW(batch.starts_on,batch.ends_on,batch.opening_fen,batch.closing_fen,batch.rows)
            IS DISTINCT FROM ROW(first_day,last_day,opening,closing,normalized) THEN
            RAISE EXCEPTION 'statement reference conflict' USING ERRCODE='WX409';
        END IF;
        RETURN batch.id;
    END IF;
    INSERT INTO wealth.statement_import(space_id,provider,statement_ref,account_id,starts_on,ends_on,
                                       opening_fen,closing_fen,rows,staged_by)
        VALUES(s,p,ref,account,first_day,last_day,opening,closing,normalized,actor)
        RETURNING id INTO batch.id;
    RETURN batch.id;
END $$;
REVOKE ALL ON FUNCTION wealth.stage_statement(uuid,text,text,text,date,date,bigint,bigint,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.stage_statement(uuid,text,text,text,date,date,bigint,bigint,jsonb) TO wealth_app;

CREATE FUNCTION wealth.confirm_statement(s uuid, batch_id uuid, reviewed jsonb)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE actor uuid; batch wealth.statement_import; line jsonb; counter text; amount numeric;
        receipt record; new_receipts jsonb := '[]'; external_id text;
BEGIN
    actor := wealth.lock_writer(s);
    SELECT * INTO batch FROM wealth.statement_import WHERE space_id=s AND id=batch_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'statement unavailable' USING ERRCODE='WX404'; END IF;
    IF EXISTS (SELECT 1 FROM jsonb_object_keys(reviewed) key
        WHERE NOT EXISTS (SELECT 1 FROM jsonb_array_elements(batch.rows) r WHERE r->>'externalId'=key)) THEN
        RAISE EXCEPTION 'unexpected review mapping' USING ERRCODE='WX422';
    END IF;
    IF batch.receipts IS NOT NULL THEN
        IF EXISTS (
            SELECT 1 FROM jsonb_array_elements(batch.receipts) r JOIN jsonb_array_elements(batch.rows) b
                ON (b->>'externalId')=(r->>'externalId')
            WHERE coalesce(reviewed->>(b->>'externalId'),b->>'counterAccountId')
                IS DISTINCT FROM r->>'counterAccountId'
        ) THEN
            RAISE EXCEPTION 'review already committed' USING ERRCODE='WX409';
        END IF;
        RETURN;
    END IF;

    FOR line IN SELECT * FROM jsonb_array_elements(batch.rows) LOOP
        external_id := line->>'externalId';
        counter := coalesce(reviewed->>external_id,line->>'counterAccountId');
        amount := (line->>'amountFen')::numeric;
        IF counter IS NULL OR counter=batch.account_id THEN
            RAISE EXCEPTION 'counter account required' USING ERRCODE='WX422';
        END IF;
        SELECT * INTO receipt FROM wealth.post_event(
            s, 'statement/'||batch.provider||'/'||batch.account_id||'/'||external_id,
            (line->>'bookedOn')::date,line->>'label','JOURNAL',null,
            jsonb_build_array(jsonb_build_object('accountId',batch.account_id,'amountFen',amount::text),
                              jsonb_build_object('accountId',counter,'amountFen',(-amount)::text)));
        new_receipts := new_receipts || jsonb_build_object('externalId',external_id,'eventId',receipt.event_id,
                       'created',receipt.created,'counterAccountId',counter);
    END LOOP;
    UPDATE wealth.statement_import SET receipts=new_receipts,confirmed_by=actor,
           confirmed_at=statement_timestamp() WHERE space_id=s AND id=batch_id;
END $$;
REVOKE ALL ON FUNCTION wealth.confirm_statement(uuid,uuid,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.confirm_statement(uuid,uuid,jsonb) TO wealth_app;

CREATE OR REPLACE VIEW wealth.schema_version AS SELECT 4 AS version;
