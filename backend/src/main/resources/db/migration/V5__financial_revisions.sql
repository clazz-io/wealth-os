-- Account fields are a projection of the latest declaration. Keep both sides of every change.
CREATE TABLE wealth.opening_revision (
    space_id uuid NOT NULL,
    command_id uuid NOT NULL,
    account_id text NOT NULL,
    previous_on date,
    previous_fen bigint,
    opening_on date NOT NULL,
    opening_fen bigint NOT NULL,
    reason text NOT NULL,
    evidence text[] NOT NULL,
    base_version bigint NOT NULL,
    author uuid NOT NULL REFERENCES wealth.principal,
    recorded_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    PRIMARY KEY (space_id,command_id),
    UNIQUE (space_id,base_version),
    FOREIGN KEY (space_id,account_id) REFERENCES wealth.account
);
ALTER TABLE wealth.opening_revision ENABLE ROW LEVEL SECURITY;
CREATE POLICY visible_openings ON wealth.opening_revision FOR SELECT TO wealth_app
    USING (space_id IN (SELECT space_id FROM wealth.membership));
GRANT SELECT ON wealth.opening_revision TO wealth_app;
CREATE TRIGGER immutable_opening BEFORE UPDATE OR DELETE ON wealth.opening_revision
    FOR EACH ROW EXECUTE FUNCTION wealth.reject_edit();

CREATE FUNCTION wealth.declare_opening(s uuid, cmd uuid, code text, day date, amount bigint, why text, base bigint)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE actor uuid; a wealth.account; prior wealth.opening_revision; capital text;
        item record; delta numeric; chunk numeric; event text; proof text[] := '{}';
BEGIN
    actor := wealth.lock_writer(s);
    SELECT * INTO prior FROM wealth.opening_revision WHERE space_id=s AND command_id=cmd;
    IF FOUND THEN
        IF ROW(prior.account_id,prior.opening_on,prior.opening_fen,prior.reason,prior.base_version)
            IS DISTINCT FROM ROW(code,day,amount,why,base) THEN
            RAISE EXCEPTION 'opening command conflict' USING ERRCODE='WX409';
        END IF;
        RETURN false;
    END IF;
    IF (SELECT ledger_version FROM wealth.space WHERE id=s) IS DISTINCT FROM base THEN
        RAISE EXCEPTION 'ledger changed' USING ERRCODE='WX409';
    END IF;
    SELECT * INTO a FROM wealth.account WHERE space_id=s AND id=code;
    IF NOT FOUND THEN RAISE EXCEPTION 'unknown account' USING ERRCODE='WX404'; END IF;
    IF cmd IS NULL OR a.class NOT IN ('ASSET','LIABILITY') OR day IS NULL OR amount IS NULL
       OR why IS NULL OR length(trim(why)) NOT BETWEEN 1 AND 160
       OR EXISTS (SELECT FROM wealth.ledger_line l WHERE l.space_id=s AND l.account_id=code AND
                  l.economic_kind <> 'OPENING' AND l.booked_on < day) THEN
        RAISE EXCEPTION 'invalid opening' USING ERRCODE='WX422';
    END IF;

    -- Never reverse a joint opening wholesale. Offset just this account against equity,
    -- on the original day, then establish exactly the new amount on the requested day.
    -- All intermediate projections are invisible outside the committing transaction.
    FOR item IN
        SELECT d, sum(fen) AS adjustment FROM (
            SELECT l.booked_on AS d,-l.fen AS fen FROM wealth.ledger_line l
                WHERE l.space_id=s AND l.account_id=code AND l.economic_kind='OPENING'
            UNION ALL SELECT day,amount::numeric
        ) adjustments GROUP BY d HAVING sum(fen)<>0 ORDER BY d
    LOOP
        IF capital IS NULL THEN
            SELECT id INTO capital FROM wealth.account WHERE space_id=s AND report_group='CAPITAL'
                ORDER BY id LIMIT 1;
            IF capital IS NULL THEN
                capital := 'opening_' || replace(gen_random_uuid()::text,'-','');
                PERFORM wealth.register_account(s,capital,'期初权益','CAPITAL',NULL,NULL);
            END IF;
        END IF;
        UPDATE wealth.account SET opening_on=item.d, opening_fen=amount WHERE space_id=s AND id=code;
        delta := item.adjustment;
        WHILE delta<>0 LOOP
            chunk := greatest(-9223372036854775807::numeric,least(9223372036854775807::numeric,delta));
            SELECT event_id INTO event FROM wealth.post_event(
                s,'opening/'||cmd::text||'/'||gen_random_uuid()::text,item.d,'期初调整 · '||a.id,'OPENING',NULL,
                jsonb_build_array(jsonb_build_object('accountId',code,'amountFen',chunk::text),
                                  jsonb_build_object('accountId',capital,'amountFen',(-chunk)::text)));
            proof := array_append(proof,event);
            delta := delta-chunk;
        END LOOP;
    END LOOP;
    UPDATE wealth.account SET opening_on=day,opening_fen=amount WHERE space_id=s AND id=code;
    INSERT INTO wealth.opening_revision(space_id,command_id,account_id,previous_on,previous_fen,
        opening_on,opening_fen,reason,evidence,base_version,author)
        VALUES(s,cmd,code,a.opening_on,a.opening_fen,day,amount,why,proof,base,actor);
    UPDATE wealth.space SET ledger_version=ledger_version+1 WHERE id=s;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION wealth.declare_opening(uuid,uuid,text,date,bigint,text,bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.declare_opening(uuid,uuid,text,date,bigint,text,bigint) TO wealth_app;

-- Each confirmed source line is immutable. A statement can observe a transfer already
-- booked by the other bank or an explicitly identified payment channel.
CREATE TABLE wealth.observation (
    space_id uuid NOT NULL,
    batch_id uuid NOT NULL,
    external_id text NOT NULL,
    event_id text NOT NULL,
    prior_event_id text,
    reason text,
    ordinal bigint GENERATED ALWAYS AS IDENTITY,
    PRIMARY KEY (space_id,batch_id,external_id),
    UNIQUE (space_id,batch_id,event_id),
    FOREIGN KEY (space_id,batch_id) REFERENCES wealth.statement_import,
    FOREIGN KEY (space_id,event_id) REFERENCES wealth.event,
    FOREIGN KEY (space_id,prior_event_id) REFERENCES wealth.event
);
CREATE INDEX observation_event ON wealth.observation(space_id,event_id);
CREATE INDEX observation_source ON wealth.observation(space_id,external_id,ordinal DESC);
ALTER TABLE wealth.observation ENABLE ROW LEVEL SECURITY;
CREATE POLICY visible_observations ON wealth.observation FOR SELECT TO wealth_app
    USING (space_id IN (SELECT space_id FROM wealth.membership));
GRANT SELECT ON wealth.observation TO wealth_app;
CREATE TRIGGER immutable_observation BEFORE UPDATE OR DELETE ON wealth.observation
    FOR EACH ROW EXECUTE FUNCTION wealth.reject_edit();
INSERT INTO wealth.observation(space_id,batch_id,external_id,event_id)
    SELECT b.space_id,b.id,r->>'externalId',r->>'eventId'
    FROM wealth.statement_import b CROSS JOIN LATERAL jsonb_array_elements(b.receipts) r
    ORDER BY b.confirmed_at,b.id;
ALTER TABLE wealth.statement_import ADD COLUMN resolution jsonb;
CREATE FUNCTION wealth.resolve_statement(s uuid,batch_id uuid,reviewed jsonb,links jsonb,
                                         replacements jsonb,why text,base bigint)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE actor uuid; batch wealth.statement_import; line jsonb; counter text; amount numeric;
        ext text; target text; previous text; current_event text; prior_day date;
        already_reversed boolean; oldrecord record; was_created boolean;
        source text; choices jsonb; new_receipts jsonb := '[]';
BEGIN
    actor := wealth.lock_writer(s);
    SELECT * INTO batch FROM wealth.statement_import WHERE space_id=s AND id=batch_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'statement unavailable' USING ERRCODE='WX404'; END IF;
    IF jsonb_typeof(reviewed) IS DISTINCT FROM 'object' OR jsonb_typeof(links) IS DISTINCT FROM 'object'
       OR jsonb_typeof(replacements) IS DISTINCT FROM 'object' OR EXISTS (
          SELECT 1 FROM jsonb_object_keys(reviewed||links||replacements) key
          WHERE NOT EXISTS (SELECT 1 FROM jsonb_array_elements(batch.rows) r WHERE r->>'externalId'=key)) THEN
        RAISE EXCEPTION 'unexpected review mapping' USING ERRCODE='WX422';
    END IF;
    IF links <> '{}'::jsonb OR replacements <> '{}'::jsonb THEN
        IF base IS NULL OR why IS NULL OR length(trim(why)) NOT BETWEEN 1 AND 160 THEN
            RAISE EXCEPTION 'explicit version and reason required' USING ERRCODE='WX422';
        END IF;
        choices := jsonb_build_object('links',links,'replacements',replacements,'reason',why,'version',base::text);
    END IF;
    IF batch.receipts IS NOT NULL THEN
        IF batch.resolution IS DISTINCT FROM choices OR EXISTS (
            SELECT 1 FROM jsonb_array_elements(batch.receipts) r JOIN jsonb_array_elements(batch.rows) b
                ON (b->>'externalId')=(r->>'externalId')
            WHERE coalesce(reviewed->>(b->>'externalId'),b->>'counterAccountId')
                IS DISTINCT FROM r->>'counterAccountId'
        ) THEN
            RAISE EXCEPTION 'review already committed' USING ERRCODE='WX409';
        END IF;
        RETURN;
    END IF;
    IF base IS NOT NULL AND (SELECT ledger_version FROM wealth.space WHERE id=s) <> base THEN
        RAISE EXCEPTION 'ledger changed' USING ERRCODE='WX409';
    END IF;
    FOR line IN SELECT * FROM jsonb_array_elements(batch.rows) LOOP
        ext := line->>'externalId';
        counter := coalesce(reviewed->>ext,line->>'counterAccountId');
        amount := (line->>'amountFen')::numeric;
        target := links->>ext;
        previous := replacements->>ext;
        IF counter IS NULL OR counter=batch.account_id THEN
            RAISE EXCEPTION 'counter account required' USING ERRCODE='WX422';
        END IF;
        SELECT o.event_id,btrim(r->>'counterAccountId') AS counter_account,
               raw->>'label' AS title,raw->>'bookedOn' AS day,raw->>'amountFen' AS fen
        INTO oldrecord
        FROM wealth.observation o JOIN wealth.statement_import b ON (o.space_id,o.batch_id)=(b.space_id,b.id)
        CROSS JOIN LATERAL jsonb_array_elements(b.receipts) r
        CROSS JOIN LATERAL jsonb_array_elements(b.rows) raw
        WHERE o.space_id=s AND o.external_id=ext AND b.provider=batch.provider AND b.account_id=batch.account_id
          AND r->>'externalId'=ext AND raw->>'externalId'=ext
        ORDER BY o.ordinal DESC LIMIT 1;
        current_event := oldrecord.event_id;
        was_created := false;
        source := 'statement/'||batch.provider||'/'||batch.account_id||'/'||ext;
        IF previous IS NOT NULL THEN
            IF previous IS DISTINCT FROM current_event THEN
                RAISE EXCEPTION 'replacement must identify latest observed event' USING ERRCODE='WX409';
            END IF;
            SELECT e.booked_on,EXISTS(SELECT FROM wealth.event u WHERE u.space_id=s AND u.reverses_id=e.id)
                INTO prior_day,already_reversed FROM wealth.event e
                WHERE e.space_id=s AND e.id=previous AND e.kind='JOURNAL';
            IF NOT FOUND THEN RAISE EXCEPTION 'cannot replace this event' USING ERRCODE='WX409'; END IF;
            IF NOT already_reversed THEN
                PERFORM wealth.post_event(s,'revision/undo/'||batch.id::text||'/'||ext,prior_day,
                                          '机构修订冲销','REVERSAL',previous,NULL);
            END IF;
            source := 'revision/post/'||batch.id::text||'/'||ext;
            current_event := NULL;
        ELSIF current_event IS NOT NULL THEN
            IF ROW(oldrecord.day,oldrecord.fen,oldrecord.title,oldrecord.counter_account)
                 IS DISTINCT FROM ROW(line->>'bookedOn',line->>'amountFen',line->>'label',counter)
               OR (target IS NOT NULL AND target<>current_event)
               OR EXISTS(SELECT FROM wealth.event u WHERE u.space_id=s AND u.reverses_id=current_event) THEN
                RAISE EXCEPTION 'source changed or reversed; explicit replacement required' USING ERRCODE='WX409';
            END IF;
        END IF;

        IF target IS NOT NULL THEN
            -- An ID and audit reason are mandatory; matching amount/date alone never authorizes reuse.
            -- Require both sides, allowing at most three days of bank posting delay.
            IF NOT EXISTS (
                SELECT 1 FROM wealth.event e JOIN wealth.posting p ON p.space_id=e.space_id AND p.event_id=e.id
                WHERE e.space_id=s AND e.id=target AND e.kind='JOURNAL'
                  AND abs(e.booked_on-(line->>'bookedOn')::date)<=3
                  AND NOT EXISTS(SELECT FROM wealth.event r WHERE r.space_id=s AND r.reverses_id=e.id)
                GROUP BY e.id HAVING count(*)=2 AND
                  bool_or(p.account_id=batch.account_id AND p.amount_fen=amount) AND
                  bool_or(p.account_id=counter AND p.amount_fen=-amount)
            ) OR EXISTS (
                SELECT FROM wealth.observation o JOIN wealth.statement_import b ON (o.space_id,o.batch_id)=(b.space_id,b.id)
                WHERE o.space_id=s AND o.event_id=target AND b.provider=batch.provider
                    AND b.account_id=batch.account_id AND o.external_id<>ext
            ) THEN
                RAISE EXCEPTION 'invalid evidence link' USING ERRCODE='WX409';
            END IF;
            current_event := target;
        ELSIF current_event IS NULL THEN
            SELECT event_id,created INTO current_event,was_created FROM wealth.post_event(
                s,source,(line->>'bookedOn')::date,line->>'label','JOURNAL',NULL,
                jsonb_build_array(jsonb_build_object('accountId',batch.account_id,'amountFen',amount::text),
                                  jsonb_build_object('accountId',counter,'amountFen',(-amount)::text)));
            IF NOT was_created THEN
                RAISE EXCEPTION 'unobserved source collision' USING ERRCODE='WX409';
            END IF;
        END IF;
        INSERT INTO wealth.observation(space_id,batch_id,external_id,event_id,prior_event_id,reason)
            VALUES(s,batch.id,ext,current_event,previous,CASE WHEN target IS NOT NULL OR previous IS NOT NULL THEN why END);
        new_receipts := new_receipts || jsonb_build_object('externalId',ext,'eventId',current_event,
                       'created',was_created,'counterAccountId',counter);
    END LOOP;
    UPDATE wealth.statement_import SET receipts=new_receipts,confirmed_by=actor,
           confirmed_at=statement_timestamp(),resolution=choices WHERE space_id=s AND id=batch_id;
    IF choices IS NOT NULL THEN
        UPDATE wealth.space SET ledger_version=ledger_version+1 WHERE id=s;
    END IF;
END $$;
REVOKE ALL ON FUNCTION wealth.resolve_statement(uuid,uuid,jsonb,jsonb,jsonb,text,bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.resolve_statement(uuid,uuid,jsonb,jsonb,jsonb,text,bigint) TO wealth_app;

-- Legacy M2 clients keep the original wire shape and receive the same conflict checks.
CREATE OR REPLACE FUNCTION wealth.confirm_statement(s uuid, batch_id uuid, reviewed jsonb)
RETURNS void LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog AS $$
    SELECT wealth.resolve_statement(s,batch_id,reviewed,'{}'::jsonb,'{}'::jsonb,NULL,NULL);
$$;
CREATE OR REPLACE VIEW wealth.schema_version AS SELECT 5 AS version;
-- A payment receipt is evidence only. It has no independent opening/closing balances
-- and must never issue postings, even if the actual card statement has not arrived.
CREATE TABLE wealth.channel_receipt (
    space_id uuid NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    provider text NOT NULL,
    external_id text NOT NULL,
    account_id text NOT NULL,
    event_id text NOT NULL,
    receipt_day date NOT NULL,
    label text NOT NULL,
    amount_fen bigint NOT NULL CHECK (amount_fen<>0),
    reason text NOT NULL,
    author uuid NOT NULL REFERENCES wealth.principal,
    recorded_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    PRIMARY KEY (space_id,id),
    UNIQUE (space_id,provider,account_id,external_id),
    UNIQUE (space_id,provider,event_id),
    FOREIGN KEY (space_id,account_id) REFERENCES wealth.account,
    FOREIGN KEY (space_id,event_id) REFERENCES wealth.event
);
ALTER TABLE wealth.channel_receipt ENABLE ROW LEVEL SECURITY;
CREATE POLICY visible_channel_receipts ON wealth.channel_receipt FOR SELECT TO wealth_app
    USING (space_id IN (SELECT space_id FROM wealth.membership));
GRANT SELECT ON wealth.channel_receipt TO wealth_app;
CREATE TRIGGER immutable_channel_receipt BEFORE UPDATE OR DELETE ON wealth.channel_receipt
    FOR EACH ROW EXECUTE FUNCTION wealth.reject_edit();

CREATE FUNCTION wealth.attach_receipts(s uuid,provider_id text,why text,base bigint,receipts jsonb)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE actor uuid; prior wealth.channel_receipt; item jsonb; added integer:=0;
        ext text; target text; funding text; title text; amount bigint; day date;
BEGIN
    actor := wealth.lock_writer(s);
    IF provider_id IS NULL OR provider_id NOT IN ('wechat','alipay')
       OR why IS NULL OR length(trim(why)) NOT BETWEEN 1 AND 160 OR base IS NULL
       OR jsonb_typeof(receipts) IS DISTINCT FROM 'array' OR jsonb_array_length(receipts) NOT BETWEEN 1 AND 500 THEN
        RAISE EXCEPTION 'invalid receipt metadata' USING ERRCODE='WX422';
    END IF;
    FOR item IN SELECT * FROM jsonb_array_elements(receipts) LOOP
        ext := item->>'externalId'; target := item->>'eventId'; funding := item->>'accountId';
        day := (item->>'bookedOn')::date; title := item->>'label'; amount := (item->>'amountFen')::bigint;
        IF ext IS NULL OR ext !~ '^[A-Za-z0-9_-]{1,64}$' OR day IS NULL OR amount IS NULL OR amount=0
           OR title IS NULL OR length(trim(title)) NOT BETWEEN 1 AND 120 THEN
            RAISE EXCEPTION 'invalid receipt' USING ERRCODE='WX422';
        END IF;
        SELECT * INTO prior FROM wealth.channel_receipt c WHERE c.space_id=s AND c.provider=provider_id
            AND c.external_id=ext AND c.account_id=funding;
        IF FOUND THEN
            IF ROW(prior.receipt_day,prior.label,prior.amount_fen,prior.event_id,prior.reason)
                IS DISTINCT FROM ROW(day,title,amount,target,why) THEN
                RAISE EXCEPTION 'receipt identity conflict' USING ERRCODE='WX409';
            END IF;
            CONTINUE;
        END IF;
        IF base<>(SELECT ledger_version FROM wealth.space WHERE id=s)
           OR EXISTS (SELECT FROM wealth.channel_receipt c WHERE c.space_id=s AND c.provider=provider_id AND c.event_id=target)
           OR NOT EXISTS (
               SELECT FROM wealth.ledger_line l WHERE l.space_id=s AND l.account_id=funding AND l.event_id=target
                  AND l.kind='JOURNAL' AND l.report_group IN ('LIQUID','CREDIT_CARD')
                  AND abs(l.booked_on-day)<=3
                  AND NOT EXISTS(SELECT FROM wealth.event r WHERE r.space_id=s AND r.reverses_id=target)
               GROUP BY l.event_id HAVING sum(l.fen)=amount
           ) THEN
            RAISE EXCEPTION 'receipt mismatch' USING ERRCODE='WX409';
        END IF;
        INSERT INTO wealth.channel_receipt(space_id,provider,external_id,account_id,event_id,receipt_day,
                                          label,amount_fen,reason,author)
            VALUES(s,provider_id,ext,funding,target,day,title,amount,why,actor);
        added:=added+1;
    END LOOP;
    IF added>0 THEN UPDATE wealth.space SET ledger_version=ledger_version+1 WHERE id=s; END IF;
    RETURN added;
END $$;
REVOKE ALL ON FUNCTION wealth.attach_receipts(uuid,text,text,bigint,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.attach_receipts(uuid,text,text,bigint,jsonb) TO wealth_app;
