"""Run the packaged app with its own disposable, loopback-only PostgreSQL cluster."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
import uuid

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "backend/target/wealth-os-1.0.0.jar"


def available_port(requested=0):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", requested))
        return sock.getsockname()[1]


def http(base, path, token=None, extra=None, payload=None):
    headers = dict(extra or {})
    if token:
        headers["Authorization"] = "Bearer " + token
    body = payload.encode() if isinstance(payload, str) else None if payload is None else json.dumps(payload).encode()
    if body is not None:
        headers.setdefault("Content-Type", "application/json")
    try:
        response = urlopen(Request(base + path, data=body, headers=headers), timeout=12)
    except HTTPError as error:
        response = error
    with response:
        return response.status, response.headers, response.read()


class Instance:
    def __init__(self, state, port):
        self.state = state
        self.port = available_port(port or 0)
        self.base = f"http://127.0.0.1:{self.port}"
        self.pg_port = available_port()
        while self.pg_port == self.port:
            self.pg_port = available_port()
        self.dsn = f"jdbc:postgresql://127.0.0.1:{self.pg_port}/wealth"
        location = os.getenv("PG_BIN") or (Path(shutil.which("pg_ctl")).parent if shutil.which("pg_ctl") else None)
        if not location:
            raise SystemExit("Set PG_BIN to the PostgreSQL 16 bin directory (initdb, pg_ctl, psql).")
        self.bin = Path(location)
        self.passwords = {role: secrets.token_urlsafe(32) for role in ("bootstrap", "wealth_owner", "wealth_app")}
        self.db_started = False
        self.java = None

    def pg_ctl(self, *args):
        subprocess.run([self.bin/"pg_ctl", "-D", self.state/"db", "-w", *args], check=True)

    def sql(self, statement, role="wealth_owner", db="wealth", variables=None, expect=None):
        env = {**os.environ, "PGHOST": "127.0.0.1", "PGPORT": str(self.pg_port), "PGDATABASE": db,
               "PGUSER": role, "PGPASSWORD": self.passwords[role], **(variables or {})}
        result = subprocess.run([self.bin/"psql", "-X", "-qAt", "-F", "\t", "-v", "ON_ERROR_STOP=1",
                                 "-v", "VERBOSITY=verbose"], input=statement, text=True,
                                capture_output=True, env=env)
        if expect:
            if result.returncode == 0 or expect not in result.stderr:
                raise AssertionError(f"Expected PostgreSQL SQLSTATE {expect}; got {result.stderr}")
        elif result.returncode:
            raise RuntimeError(result.stderr)
        return result.stdout.strip()

    def create_database(self):
        pw = self.state/"init-password"
        pw.write_text(self.passwords["bootstrap"])
        pw.chmod(0o600)
        version = subprocess.check_output([self.bin/"postgres", "-V"], text=True).strip()
        if " 16." not in version:
            raise SystemExit(f"Expected PostgreSQL 16.x, found {version}")
        print(version, flush=True)
        subprocess.run([self.bin/"initdb", "-D", self.state/"db", "-U", "bootstrap",
                        "--auth=scram-sha-256", "--pwfile", pw, "--locale=C", "-E", "UTF8"],
                       stdout=subprocess.DEVNULL, check=True)
        pw.unlink()
        self.pg_ctl("-l", self.state/"postgres.log", "-o",
                    f"-h 127.0.0.1 -p {self.pg_port} -k {self.state}", "start")
        self.db_started = True
        self.sql(r"""
\getenv ownerpw OWNERPW
\getenv apppw APPPW
CREATE ROLE wealth_owner LOGIN PASSWORD :'ownerpw';
CREATE ROLE wealth_app LOGIN PASSWORD :'apppw';
CREATE DATABASE wealth OWNER wealth_owner;
REVOKE ALL ON DATABASE wealth FROM PUBLIC;
GRANT CONNECT ON DATABASE wealth TO wealth_app;
""", role="bootstrap", db="postgres",
                 variables={"OWNERPW": self.passwords["wealth_owner"], "APPPW": self.passwords["wealth_app"]})

    def migrate(self):
        env = {**os.environ, "WEALTH_DB_URL": self.dsn, "WEALTH_OWNER_PASSWORD": self.passwords["wealth_owner"]}
        subprocess.run(["java", "-jar", JAR, "migrate"], check=True, env=env)

    def issue(self, name, kind="PERSONAL"):
        # All provisioned names are fixed synthetic fixtures; psql quotes input variables.
        token = secrets.token_urlsafe(32)
        principal, space = str(uuid.uuid4()), str(uuid.uuid4())
        self.sql(r"""
\getenv subject SUBJECT
\getenv space SPACE
\getenv label LABEL
\getenv kind KIND
\getenv digest DIGEST
BEGIN;
INSERT INTO wealth.principal VALUES (:'subject');
INSERT INTO wealth.space(id,name,kind,demo) VALUES (:'space', :'label', :'kind',true);
INSERT INTO wealth.membership(space_id,principal_id,can_post) VALUES (:'space', :'subject',true);
INSERT INTO wealth.access_token VALUES (decode(:'digest','hex'), :'subject', now()+interval '8 hours', NULL);
COMMIT;
""", variables=dict(SUBJECT=principal, SPACE=space, LABEL=name, KIND=kind,
                    DIGEST=hashlib.sha256(token.encode()).hexdigest()))
        return token, principal, space

    def issue_reader(self, space):
        token = secrets.token_urlsafe(32)
        principal = str(uuid.uuid4())
        self.sql(r"""
\getenv subject SUBJECT
\getenv space SPACE
\getenv digest DIGEST
BEGIN;
INSERT INTO wealth.principal VALUES (:'subject');
INSERT INTO wealth.membership(space_id,principal_id,can_post) VALUES (:'space', :'subject',false);
INSERT INTO wealth.access_token VALUES (decode(:'digest','hex'), :'subject', now()+interval '8 hours', NULL);
COMMIT;
""", variables=dict(SUBJECT=principal, SPACE=space, DIGEST=hashlib.sha256(token.encode()).hexdigest()))
        return token, principal, space

    def start_web(self):
        env = {**os.environ, "WEALTH_DB_URL": self.dsn, "WEALTH_APP_PASSWORD": self.passwords["wealth_app"],
               "WEALTH_BIND": "127.0.0.1", "WEALTH_PORT": str(self.port)}
        env.pop("WEALTH_OWNER_PASSWORD", None)
        with (self.state/"web.log").open("w") as log:
            self.java = subprocess.Popen(["java", "-jar", JAR], env=env, stdout=log, stderr=subprocess.STDOUT)
        for _ in range(200):
            if self.java.poll() is not None:
                raise RuntimeError((self.state/"web.log").read_text()[-6000:])
            try:
                if http(self.base, "/health/ready")[0] == 200:
                    return
            except (URLError, TimeoutError, ConnectionError):
                pass
            time.sleep(0.15)
        raise RuntimeError("Application failed readiness: " + (self.state/"web.log").read_text()[-6000:])

    def stop_database(self):
        if self.db_started:
            self.pg_ctl("-m", "fast", "stop")
            self.db_started = False

    def close(self):
        if self.java and self.java.poll() is None:
            self.java.terminate()
            try:
                self.java.wait(timeout=12)
            except subprocess.TimeoutExpired:
                self.java.kill()
                self.java.wait()
        self.stop_database()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", action="store_true", help="run ledger acceptance then exit")
    parser.add_argument("--port", type=int, help="HTTP port; defaults to an available local port")
    parser.add_argument("--investment-demo", type=Path, help="Directory from the synthetic investment v2 demo")
    parser.add_argument("--journey",type=Path,help="Directory from investment v2 journey")
    args = parser.parse_args()
    if args.journey and args.investment_demo: parser.error("Choose one synthetic source")
    if not JAR.is_file():
        parser.error("Build the frontend and backend first (make build).")
    with tempfile.TemporaryDirectory(prefix="wealth-m2-", dir="/tmp") as directory:
        if args.verify:
            for setting in ("WEALTH_OPENAI_KEY","WEALTH_OPENAI_MODEL"):
                os.environ.pop(setting,None)
        instance = Instance(Path(directory), args.port)
        try:
            instance.create_database()
            instance.migrate()
            identity = instance.issue("我的合成空间")
            instance.start_web()
            if args.verify:
                from acceptance import verify
                verify(instance, identity)
            else:
                from synthetic import load_synthetic
                load_synthetic(instance.base, identity,args.journey)
                if args.investment_demo:
                    from wealth_acceptance import mapping
                    from synthetic import api
                    api(instance.base,identity,"coverage",mapping(args.investment_demo))
                    api(instance.base,identity,"investments",json.loads((args.investment_demo/"m2.json").read_bytes()))
                path = instance.state/"dev-token"
                path.write_text(identity[0])
                path.chmod(0o600)
                mobile = instance.state/"mobile-reader-token"
                mobile.write_text(instance.issue_reader(identity[2])[0])
                mobile.chmod(0o600)
                print(f"Workstation: {instance.base}\nTemporary 8-hour token file: {path}\n"
                      f"Read-only 8-hour mobile token file: {mobile}\n"
                      "Ctrl-C stops this disposable instance.", flush=True)
                if instance.java.wait() != 0:
                    raise RuntimeError("The development server exited unexpectedly.")
        except KeyboardInterrupt:
            pass
        finally:
            instance.close()


if __name__ == "__main__":
    main()
