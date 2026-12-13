-- Scope remains the existing authenticated membership. Only owner functions can write.
ALTER TABLE wealth.space ADD COLUMN demo boolean NOT NULL DEFAULT false;
CREATE TABLE wealth.revision (
    space_id uuid NOT NULL REFERENCES wealth.space,
    seq bigint NOT NULL CHECK(seq>0),
    domain text NOT NULL CHECK(domain IN ('coverage','investment','plan','review')),
    payload jsonb NOT NULL,
    actor uuid NOT NULL REFERENCES wealth.principal,
    saved_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    PRIMARY KEY(space_id,seq)
);
CREATE INDEX revision_domain ON wealth.revision(space_id,domain,seq DESC);
CREATE UNIQUE INDEX investment_revision ON wealth.revision(space_id,(payload->>'revision')) WHERE domain='investment';
CREATE TRIGGER freeze_revision BEFORE UPDATE OR DELETE ON wealth.revision
    FOR EACH ROW EXECUTE FUNCTION wealth.reject_edit();
ALTER TABLE wealth.revision ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_revision ON wealth.revision FOR SELECT TO wealth_app
    USING(space_id IN (SELECT space_id FROM wealth.membership));
GRANT SELECT ON wealth.revision TO wealth_app;

CREATE FUNCTION wealth.begin_write(s uuid) RETURNS uuid LANGUAGE sql SECURITY DEFINER
    SET search_path=pg_catalog AS $$ SELECT wealth.lock_writer(s) $$;
CREATE FUNCTION wealth.record_change(s uuid, d text, body jsonb) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE who uuid; n bigint;
BEGIN
    who:=wealth.lock_writer(s);
    SELECT coalesce(max(seq),0)+1 INTO n FROM wealth.revision WHERE space_id=s;
    INSERT INTO wealth.revision(space_id,seq,domain,payload,actor) VALUES(s,n,d,body,who);
    RETURN n;
END $$;

-- A display has only an opaque display handle. Its derived identity digest never
-- works as the bearer sent by the display. An ordinary reader has no write grant.
CREATE TABLE wealth.device (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    space_id uuid NOT NULL REFERENCES wealth.space,
    issuer uuid NOT NULL REFERENCES wealth.principal,
    principal_id uuid UNIQUE NOT NULL REFERENCES wealth.principal,
    kind text NOT NULL CHECK(kind IN ('DISPLAY','READER')),
    label text NOT NULL CHECK(length(trim(label)) BETWEEN 1 AND 60),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz
);
ALTER TABLE wealth.device ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_devices ON wealth.device FOR SELECT TO wealth_app
    USING(space_id IN (SELECT space_id FROM wealth.membership WHERE can_post));
GRANT SELECT ON wealth.device TO wealth_app;

CREATE OR REPLACE FUNCTION wealth.authenticate(digest bytea) RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog AS $$
    SELECT t.principal_id FROM wealth.access_token t LEFT JOIN wealth.device d ON d.principal_id=t.principal_id
    WHERE t.token_hash=digest AND t.expires_at>statement_timestamp() AND t.revoked_at IS NULL
      AND (d.id IS NULL OR (d.revoked_at IS NULL AND d.expires_at>statement_timestamp() AND EXISTS(
        SELECT 1 FROM wealth.membership m WHERE m.space_id=d.space_id AND m.principal_id=d.issuer AND m.can_post)))
$$;
CREATE FUNCTION wealth.add_device(s uuid, label text, typ text, hours int, digest bytea) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE actor uuid; subject uuid:=gen_random_uuid(); until_at timestamptz; handle uuid;
BEGIN
    actor:=wealth.lock_writer(s);
    IF hours NOT BETWEEN 1 AND 720 THEN RAISE EXCEPTION 'hours' USING ERRCODE='WX422'; END IF;
    until_at:=statement_timestamp()+make_interval(hours=>hours);
    INSERT INTO wealth.principal VALUES(subject);
    INSERT INTO wealth.membership(space_id,principal_id,can_post) VALUES(s,subject,false);
    INSERT INTO wealth.device(space_id,issuer,principal_id,kind,label,expires_at)
        VALUES(s,actor,subject,typ,label,until_at) RETURNING id INTO handle;
    INSERT INTO wealth.access_token(token_hash,principal_id,expires_at)
        VALUES(CASE WHEN typ='DISPLAY' THEN sha256(digest) ELSE digest END,subject,until_at);
    RETURN handle;
END $$;
CREATE FUNCTION wealth.display_space(digest bytea) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER
SET search_path=pg_catalog AS $$
    SELECT space_id FROM wealth.device WHERE kind='DISPLAY' AND principal_id=wealth.authenticate(sha256(digest))
$$;
CREATE FUNCTION wealth.revoke_device(s uuid, handle uuid) RETURNS void LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog AS $$
BEGIN
    PERFORM wealth.lock_writer(s);
    UPDATE wealth.device SET revoked_at=coalesce(revoked_at,statement_timestamp()) WHERE space_id=s AND id=handle;
    IF NOT FOUND THEN RAISE EXCEPTION 'device' USING ERRCODE='WX404'; END IF;
END $$;
REVOKE ALL ON FUNCTION wealth.begin_write(uuid),wealth.record_change(uuid,text,jsonb),
    wealth.add_device(uuid,text,text,int,bytea),wealth.display_space(bytea),wealth.revoke_device(uuid,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION wealth.begin_write(uuid),wealth.record_change(uuid,text,jsonb),
    wealth.add_device(uuid,text,text,int,bytea),wealth.display_space(bytea),wealth.revoke_device(uuid,uuid) TO wealth_app;
CREATE OR REPLACE VIEW wealth.schema_version AS SELECT 6 AS version;
