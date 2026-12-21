"""SQLite storage. Only hashes of tokens and codes are kept, never the plain values."""
import json
import os
import sqlite3
import threading
import time

from security import h, new_id, new_token, six_digit

SCHEMA = """
CREATE TABLE IF NOT EXISTS device (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  token_hash TEXT NOT NULL, name TEXT, created REAL NOT NULL, last_seen REAL);
CREATE TABLE IF NOT EXISTS codes (
  code_hash TEXT PRIMARY KEY, kind TEXT NOT NULL, expires REAL NOT NULL);
CREATE TABLE IF NOT EXISTS failures (
  kind TEXT PRIMARY KEY, count INTEGER NOT NULL, since REAL NOT NULL);
CREATE TABLE IF NOT EXISTS clients (
  client_id TEXT PRIMARY KEY, name TEXT, redirect_uris TEXT NOT NULL,
  kind TEXT NOT NULL, created REAL NOT NULL);
CREATE TABLE IF NOT EXISTS ais (
  id TEXT PRIMARY KEY, name TEXT NOT NULL, kind TEXT NOT NULL, client_id TEXT,
  created REAL NOT NULL, last_used REAL, revoked INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS tokens (
  hash TEXT PRIMARY KEY, ai_id TEXT NOT NULL, kind TEXT NOT NULL,
  client_id TEXT, expires REAL, created REAL NOT NULL);
CREATE TABLE IF NOT EXISTS auth_codes (
  hash TEXT PRIMARY KEY, ai_id TEXT NOT NULL, client_id TEXT NOT NULL,
  redirect_uri TEXT NOT NULL, challenge TEXT NOT NULL, expires REAL NOT NULL);
CREATE TABLE IF NOT EXISTS auth_requests (
  id TEXT PRIMARY KEY, params TEXT NOT NULL, client_name TEXT NOT NULL,
  expires REAL NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
  redirect TEXT);
"""

PHONE_CODE_TTL = 10 * 60
AI_CODE_TTL = 5 * 60
MAX_FAILURES = {"phone": 10, "ai": 20}


class Store:
    def __init__(self, path):
        folder = os.path.dirname(os.path.abspath(path))
        os.makedirs(folder, exist_ok=True)
        try:
            os.chmod(folder, 0o700)
        except OSError:
            pass
        self.db = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
        self.db.row_factory = sqlite3.Row
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA busy_timeout=5000")
        self.db.executescript(SCHEMA)
        self.lock = threading.RLock()

    def q(self, sql, args=()):
        with self.lock:
            return self.db.execute(sql, args).fetchall()

    def one(self, sql, args=()):
        rows = self.q(sql, args)
        return rows[0] if rows else None

    # ---------- one-time codes (phone setup, AI connect) ----------
    def new_code(self, kind):
        ttl = PHONE_CODE_TTL if kind == "phone" else AI_CODE_TTL
        now = time.time()
        with self.lock:
            self.db.execute("DELETE FROM codes WHERE kind=? OR expires<?", (kind, now))
            code = six_digit()
            self.db.execute("INSERT INTO codes VALUES (?,?,?)", (h(kind + ":" + code), kind, now + ttl))
            self.db.execute("DELETE FROM failures WHERE kind=?", (kind,))
        return code, ttl

    def use_code(self, kind, code):
        """True once for a right, unexpired code. Too many wrong tries kill all codes of that kind."""
        code = "".join(ch for ch in str(code) if ch.isdigit())
        now = time.time()
        with self.lock:
            row = self.one("SELECT expires FROM codes WHERE code_hash=? AND kind=?", (h(kind + ":" + code), kind))
            if row and row["expires"] >= now:
                self.db.execute("DELETE FROM codes WHERE kind=?", (kind,))
                self.db.execute("DELETE FROM failures WHERE kind=?", (kind,))
                return True
            fail = self.one("SELECT count FROM failures WHERE kind=?", (kind,))
            count = (fail["count"] if fail else 0) + 1
            self.db.execute("INSERT OR REPLACE INTO failures VALUES (?,?,?)", (kind, count, now))
            if count >= MAX_FAILURES[kind]:
                self.db.execute("DELETE FROM codes WHERE kind=?", (kind,))
            return False

    def code_active(self, kind):
        return self.one("SELECT 1 FROM codes WHERE kind=? AND expires>=?", (kind, time.time())) is not None

    # ---------- the paired phone ----------
    def pair_device(self, name):
        token = new_token("tpd_")
        with self.lock:
            with self.db:
                self.db.execute("BEGIN IMMEDIATE")
                self._clear_pairing()
                self.db.execute("INSERT INTO device VALUES (1,?,?,?,NULL)", (h(token), name[:60], time.time()))
        return token

    def device_by_token(self, token):
        if not token:
            return None
        return self.one("SELECT * FROM device WHERE token_hash=?", (h(token),))

    def device(self):
        return self.one("SELECT * FROM device")

    def _clear_pairing(self):
        # Run in the caller's transaction. Old phone and AI credentials never cross pairing boundaries.
        for table in ("device", "tokens", "auth_codes", "auth_requests", "codes", "failures"):
            self.db.execute(f"DELETE FROM {table}")
        self.db.execute("UPDATE ais SET revoked=1")

    def unpair(self):
        with self.lock, self.db:
            self.db.execute("BEGIN IMMEDIATE")
            self._clear_pairing()

    def touch_device(self):
        self.q("UPDATE device SET last_seen=?", (time.time(),))

    # ---------- OAuth clients ----------
    def save_client(self, client_id, name, redirect_uris, kind):
        self.q("INSERT OR REPLACE INTO clients VALUES (?,?,?,?,?)",
               (client_id, name[:80], json.dumps(redirect_uris), kind, time.time()))

    def client(self, client_id):
        row = self.one("SELECT * FROM clients WHERE client_id=?", (client_id,))
        if not row:
            return None
        return {"client_id": row["client_id"], "name": row["name"], "kind": row["kind"],
                "redirect_uris": json.loads(row["redirect_uris"]), "created": row["created"]}

    def count_clients(self):
        return self.one("SELECT COUNT(*) AS n FROM clients")["n"]

    def list_clients(self, kind=None):
        rows = self.q("SELECT client_id FROM clients" + (" WHERE kind=?" if kind else ""), (kind,) if kind else ())
        return [self.client(r["client_id"]) for r in rows]

    def remove_client(self, client_id, kind):
        with self.lock:
            return self.db.execute("DELETE FROM clients WHERE client_id=? AND kind=?", (client_id, kind)).rowcount > 0

    # ---------- AIs ----------
    def new_ai(self, name, kind, client_id=None):
        ai_id = new_id("ai_")
        self.q("INSERT INTO ais (id,name,kind,client_id,created) VALUES (?,?,?,?,?)",
               (ai_id, name[:60] or "AI", kind, client_id, time.time()))
        return ai_id

    def ai(self, ai_id):
        return self.one("SELECT * FROM ais WHERE id=?", (ai_id,))

    def list_ais(self):
        rows = self.q("SELECT * FROM ais WHERE revoked=0 ORDER BY created")
        return [{"id": r["id"], "name": r["name"], "kind": r["kind"],
                 "created": r["created"], "last_used": r["last_used"]} for r in rows]

    def revoke_ai(self, ai_id):
        with self.lock:
            found = self.one("SELECT 1 FROM ais WHERE id=? AND revoked=0", (ai_id,))
            self.db.execute("UPDATE ais SET revoked=1 WHERE id=?", (ai_id,))
            self.db.execute("DELETE FROM tokens WHERE ai_id=?", (ai_id,))
            self.db.execute("DELETE FROM auth_codes WHERE ai_id=?", (ai_id,))
        return found is not None

    def rename_ai(self, ai_id, name):
        self.q("UPDATE ais SET name=? WHERE id=? AND revoked=0", (name[:60], ai_id))

    def touch_ai(self, ai_id):
        self.q("UPDATE ais SET last_used=? WHERE id=?", (time.time(), ai_id))

    # ---------- tokens ----------
    def issue_key(self, ai_id):
        key = new_token("tpk_")
        self.q("INSERT INTO tokens VALUES (?,?,?,?,?,?)", (h(key), ai_id, "key", None, None, time.time()))
        return key

    def issue_pair(self, ai_id, client_id, access_ttl, refresh_ttl):
        access, refresh = new_token("tpa_"), new_token("tpr_")
        now = time.time()
        with self.lock:
            self.db.execute("INSERT INTO tokens VALUES (?,?,?,?,?,?)",
                            (h(access), ai_id, "access", client_id, now + access_ttl, now))
            self.db.execute("INSERT INTO tokens VALUES (?,?,?,?,?,?)",
                            (h(refresh), ai_id, "refresh", client_id, now + refresh_ttl, now))
            self.db.execute("DELETE FROM tokens WHERE expires IS NOT NULL AND expires<?", (now,))
        return access, refresh

    def ai_for_bearer(self, token):
        """Access token or access key -> live AI row, else None."""
        if not token:
            return None
        row = self.one(
            "SELECT a.* FROM tokens t JOIN ais a ON a.id=t.ai_id "
            "WHERE t.hash=? AND t.kind IN ('access','key') AND a.revoked=0 "
            "AND (t.expires IS NULL OR t.expires>=?)", (h(token), time.time()))
        return row

    def take_refresh(self, token, client_id):
        """Single use: returns ai_id and deletes the refresh token."""
        with self.lock:
            row = self.one(
                "SELECT t.ai_id FROM tokens t JOIN ais a ON a.id=t.ai_id WHERE t.hash=? AND t.kind='refresh' "
                "AND t.client_id=? AND a.revoked=0 AND t.expires>=?", (h(token), client_id, time.time()))
            if row:
                self.db.execute("DELETE FROM tokens WHERE hash=? AND kind='refresh' AND client_id=?", (h(token), client_id))
        return row["ai_id"] if row else None

    def revoke_token(self, token):
        self.q("DELETE FROM tokens WHERE hash=? AND kind IN ('access','refresh')", (h(token),))

    # ---------- auth codes ----------
    def new_auth_code(self, ai_id, client_id, redirect_uri, challenge):
        code = new_token("tpc_")
        self.q("INSERT INTO auth_codes VALUES (?,?,?,?,?,?)",
               (h(code), ai_id, client_id, redirect_uri, challenge, time.time() + 120))
        return code

    def take_auth_code(self, code):
        with self.lock:
            row = self.one("SELECT * FROM auth_codes WHERE hash=?", (h(code),))
            self.db.execute("DELETE FROM auth_codes WHERE hash=?", (h(code),))
        if not row or row["expires"] < time.time():
            return None
        return dict(row)

    # ---------- pending sign-ins ----------
    def new_auth_request(self, params, client_name):
        req_id = new_token("")
        now = time.time()
        with self.lock:
            self.db.execute("DELETE FROM auth_requests WHERE expires<?", (now,))
            self.db.execute("INSERT INTO auth_requests (id,params,client_name,expires,state) VALUES (?,?,?,?,?)",
                            (req_id, json.dumps(params), client_name, now + 600, "code"))
        return req_id

    def auth_request(self, req_id):
        row = self.one("SELECT * FROM auth_requests WHERE id=?", (str(req_id),))
        if not row or row["expires"] < time.time():
            return None
        d = dict(row)
        d["params"] = json.loads(d["params"])
        return d

    def update_auth_request(self, req_id, **fields):
        keys = list(fields)
        self.q("UPDATE auth_requests SET " + ",".join(k + "=?" for k in keys) + " WHERE id=?",
               [fields[k] for k in keys] + [req_id])

