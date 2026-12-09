-- Existing memberships remain read-only until their owner explicitly grants posting.
ALTER TABLE wealth.membership ADD COLUMN can_post boolean NOT NULL DEFAULT false;
ALTER TABLE wealth.space ADD COLUMN ledger_version bigint NOT NULL DEFAULT 0;
ALTER TABLE wealth.account
    ADD COLUMN label text,
    ADD COLUMN report_group text NOT NULL DEFAULT 'UNCLASSIFIED',
    ADD COLUMN opening_on date,
    ADD COLUMN opening_fen bigint,
    ADD CHECK ((opening_on IS NULL) = (opening_fen IS NULL)),
    ADD CHECK (opening_on IS NULL OR class IN ('ASSET','LIABILITY')),
    ADD CHECK (report_group = 'UNCLASSIFIED' OR class = CASE report_group
        WHEN 'LIQUID' THEN 'ASSET' WHEN 'INVESTMENT' THEN 'ASSET' WHEN 'OTHER_ASSET' THEN 'ASSET'
        WHEN 'CREDIT_CARD' THEN 'LIABILITY' WHEN 'DEBT' THEN 'LIABILITY' WHEN 'CAPITAL' THEN 'EQUITY' WHEN 'REVENUE' THEN 'INCOME'
        WHEN 'CONSUMPTION' THEN 'EXPENSE' WHEN 'FINANCE_FEE' THEN 'EXPENSE' ELSE 'INVALID' END);
ALTER TABLE wealth.event
    ADD COLUMN kind text NOT NULL DEFAULT 'LEGACY' CHECK (kind IN ('LEGACY','OPENING','JOURNAL','REVERSAL')),
    ADD COLUMN label text,
    ADD COLUMN reverses_id text,
    ADD COLUMN posted_by uuid REFERENCES wealth.principal,
    ADD FOREIGN KEY (space_id,reverses_id) REFERENCES wealth.event(space_id,id),
    ADD UNIQUE (space_id,reverses_id),
    ADD CHECK ((kind = 'REVERSAL') = (reverses_id IS NOT NULL));
CREATE INDEX ON wealth.event (space_id,booked_on,id);

-- Called only inside the two owner functions. Lock membership until commit so revocation
-- and posting are ordered. Serialize space writes so replay checks see the last commit.
CREATE FUNCTION wealth.lock_writer(s uuid) RETURNS uuid
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE actor uuid; allowed boolean;
BEGIN
    actor := wealth.authenticate(decode(nullif(current_setting('wealth.credential_digest',true),''),'hex'));
    SELECT can_post INTO allowed FROM wealth.membership
        WHERE space_id=s AND principal_id=actor FOR SHARE;
    IF NOT FOUND THEN RAISE EXCEPTION 'unavailable space' USING ERRCODE='WX404'; END IF;
    IF NOT allowed THEN RAISE EXCEPTION 'read-only membership' USING ERRCODE='WX403'; END IF;
    PERFORM 1 FROM wealth.space WHERE id=s FOR UPDATE;
    RETURN actor;
END $$;
REVOKE ALL ON FUNCTION wealth.lock_writer(uuid) FROM PUBLIC;

CREATE FUNCTION wealth.register_account(s uuid, code text, title text, grp text, start_day date, initial bigint)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE old wealth.account; cls text;
BEGIN
    PERFORM wealth.lock_writer(s);
    SELECT * INTO old FROM wealth.account WHERE space_id=s AND id=code;
    IF FOUND THEN
        IF ROW(old.label,old.report_group,old.opening_on,old.opening_fen)
            IS DISTINCT FROM ROW(title,grp,start_day,initial) THEN
            RAISE EXCEPTION 'account definition conflict' USING ERRCODE='WX409';
        END IF;
        RETURN false;
    END IF;
    cls := CASE WHEN grp IN ('LIQUID','INVESTMENT','OTHER_ASSET') THEN 'ASSET'
        WHEN grp='CAPITAL' THEN 'EQUITY' WHEN grp IN ('CREDIT_CARD','DEBT') THEN 'LIABILITY'
        WHEN grp='REVENUE' THEN 'INCOME' WHEN grp IN ('CONSUMPTION','FINANCE_FEE') THEN 'EXPENSE' END;
    IF cls IS NULL OR code IS NULL OR code !~ '^[a-zA-Z0-9_-]{1,64}$' OR title IS NULL OR (trim(title)='' OR length(title)>100)
        OR (start_day IS NULL) <> (initial IS NULL) OR (initial IS NOT NULL AND cls NOT IN ('ASSET','LIABILITY')) THEN
        RAISE EXCEPTION 'invalid account' USING ERRCODE='WX422';
    END IF;
    INSERT INTO wealth.account(space_id,id,class,label,report_group,opening_on,opening_fen)
        VALUES(s,code,cls,title,grp,start_day,initial);
    UPDATE wealth.space SET ledger_version=ledger_version+1 WHERE id=s;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION wealth.register_account(uuid,text,text,text,date,bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.register_account(uuid,text,text,text,date,bigint) TO wealth_app;

CREATE FUNCTION wealth.post_event(s uuid, ref text, day date, title text, typ text, original text, lines jsonb)
RETURNS TABLE(event_id text, created boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE actor uuid; prior wealth.event; parent wealth.event; saved jsonb; new_id text;
BEGIN
    actor := wealth.lock_writer(s);
    IF ref IS NULL OR ref <> trim(ref) OR length(ref) NOT BETWEEN 1 AND 200 OR title IS NULL OR (trim(title)='' OR length(title)>120)
       OR day IS NULL OR typ NOT IN ('JOURNAL','OPENING','REVERSAL') OR (typ='REVERSAL') <> (original IS NOT NULL) THEN
        RAISE EXCEPTION 'invalid event header' USING ERRCODE='WX422';
    END IF;
    SELECT * INTO prior FROM wealth.event WHERE space_id=s AND source_ref=ref;
    IF FOUND THEN
        IF typ <> 'REVERSAL' THEN
            SELECT jsonb_agg(jsonb_build_object('accountId',p.account_id,'amountFen',p.amount_fen::text) ORDER BY p.line_no)
                INTO saved FROM wealth.posting p WHERE p.space_id=s AND p.event_id=prior.id;
        END IF;
        IF ROW(prior.booked_on,prior.label,prior.kind,prior.reverses_id) IS DISTINCT FROM ROW(day,title,typ,original)
            OR (typ <> 'REVERSAL' AND saved IS DISTINCT FROM lines) THEN
            RAISE EXCEPTION 'source reference conflict' USING ERRCODE='WX409';
        END IF;
        RETURN QUERY SELECT prior.id,false;
        RETURN;
    END IF;
    IF typ='REVERSAL' THEN
        SELECT * INTO parent FROM wealth.event WHERE space_id=s AND id=original;
        IF NOT FOUND THEN RAISE EXCEPTION 'unavailable event' USING ERRCODE='WX404'; END IF;
        IF parent.kind='REVERSAL' OR EXISTS(SELECT 1 FROM wealth.event WHERE space_id=s AND reverses_id=original) THEN
            RAISE EXCEPTION 'already reversed or reversal event' USING ERRCODE='WX409';
        END IF;
        IF day < parent.booked_on THEN RAISE EXCEPTION 'reversal predates original' USING ERRCODE='WX422'; END IF;
        -- The positive inverse of the smallest bigint needs two same-account lines.
        SELECT jsonb_agg(jsonb_build_object('accountId',p.account_id,'amountFen',r.fen::text) ORDER BY p.line_no,r.n)
            INTO lines FROM wealth.posting p CROSS JOIN LATERAL unnest(
                CASE WHEN p.amount_fen = '-9223372036854775808'::bigint THEN ARRAY[9223372036854775807::numeric,1]
                     ELSE ARRAY[-p.amount_fen::numeric] END) WITH ORDINALITY r(fen,n)
            WHERE p.space_id=s AND p.event_id=original;
    END IF;
    IF jsonb_typeof(lines) IS DISTINCT FROM 'array' OR jsonb_array_length(lines) < 2
       OR (typ <> 'REVERSAL' AND jsonb_array_length(lines) > 100) THEN
        RAISE EXCEPTION 'invalid posting count' USING ERRCODE='WX422';
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(lines) l
        LEFT JOIN wealth.account a ON a.space_id=s AND a.id=l->>'accountId'
        WHERE a.id IS NULL OR l->>'amountFen' IS NULL OR l->>'amountFen' !~ '^-?[1-9][0-9]{0,18}$'
           OR day < a.opening_on OR (typ='OPENING' AND (a.class IN ('INCOME','EXPENSE')
                OR (a.class IN ('ASSET','LIABILITY') AND a.opening_on IS DISTINCT FROM day))))
       OR (SELECT sum((l->>'amountFen')::numeric) FROM jsonb_array_elements(lines) l) <> 0 THEN
        RAISE EXCEPTION 'invalid or unbalanced postings' USING ERRCODE='WX422';
    END IF;
    new_id := gen_random_uuid()::text;
    INSERT INTO wealth.event(space_id,id,source_ref,booked_on,label,kind,reverses_id,posted_by)
        VALUES(s,new_id,ref,day,title,typ,original,actor);
    INSERT INTO wealth.posting(space_id,event_id,line_no,account_id,amount_fen)
        SELECT s,new_id,n,l->>'accountId',(l->>'amountFen')::bigint
        FROM jsonb_array_elements(lines) WITH ORDINALITY AS t(l,n);
    UPDATE wealth.space SET ledger_version=ledger_version+1 WHERE id=s;
    RETURN QUERY SELECT new_id,true;
END $$;
REVOKE ALL ON FUNCTION wealth.post_event(uuid,text,date,text,text,text,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.post_event(uuid,text,date,text,text,text,jsonb) TO wealth_app;

CREATE VIEW wealth.ledger_line WITH (security_invoker=true) AS
SELECT p.space_id, p.event_id, p.line_no, p.account_id, p.amount_fen::numeric AS fen,
       a.class, a.report_group, e.booked_on, e.kind, coalesce(e.label,e.source_ref) AS label,
       coalesce(parent.kind,e.kind) AS economic_kind
FROM wealth.posting p
JOIN wealth.account a ON (a.space_id,a.id)=(p.space_id,p.account_id)
JOIN wealth.event e ON (e.space_id,e.id)=(p.space_id,p.event_id)
LEFT JOIN wealth.event parent ON (parent.space_id,parent.id)=(e.space_id,e.reverses_id);

CREATE VIEW wealth.card_payment WITH (security_invoker=true) AS
SELECT space_id,event_id,bool_or(class <> 'EXPENSE' AND report_group <> 'CREDIT_CARD') AS mixed
FROM wealth.ledger_line GROUP BY space_id,event_id
HAVING bool_or(report_group='CREDIT_CARD') AND bool_or(report_group='CONSUMPTION');

-- Both totals and drill-down use the same signed contribution and time basis.
CREATE VIEW wealth.metric_line WITH (security_invoker=true) AS
SELECT l.space_id,l.event_id,l.account_id,l.booked_on,l.label,m.metric,m.period,m.delta
FROM wealth.ledger_line l CROSS JOIN LATERAL (VALUES
    ('income',true,CASE WHEN class='INCOME' THEN -fen END),
    ('consumption',true,CASE WHEN report_group='CONSUMPTION' THEN fen END),
    ('financial_fees',true,CASE WHEN report_group='FINANCE_FEE' THEN fen END),
    ('liquid_assets',false,CASE WHEN report_group='LIQUID' THEN fen END),
    ('liquid_change_excluding_opening',true,CASE WHEN report_group='LIQUID' AND economic_kind <> 'OPENING' THEN fen END),
    ('investment_assets',false,CASE WHEN report_group='INVESTMENT' THEN fen END),
    ('liabilities',false,CASE WHEN class='LIABILITY' THEN -fen END),
    ('net_worth',false,CASE WHEN class IN ('ASSET','LIABILITY') THEN fen END),
    ('surplus',true,CASE WHEN class IN ('INCOME','EXPENSE') THEN -fen END)
) AS m(metric,period,delta) WHERE m.delta IS NOT NULL
UNION ALL
SELECT l.space_id,l.event_id,l.account_id,l.booked_on,l.label,'credit_consumption',true,l.fen
FROM wealth.ledger_line l JOIN wealth.card_payment card USING (space_id,event_id)
WHERE l.report_group='CONSUMPTION' AND NOT card.mixed;
GRANT SELECT ON wealth.ledger_line, wealth.card_payment, wealth.metric_line TO wealth_app;
CREATE OR REPLACE VIEW wealth.schema_version AS SELECT 3 AS version;
