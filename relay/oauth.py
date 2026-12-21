"""OAuth 2.1 authorization server for the /mcp endpoint.

Sign-in = the 6-digit code shown in the phone app + tapping Allow on the phone.
Clients register with Dynamic Client Registration or a Client ID Metadata Document.
Apps that do neither and arrive with a fixed client_id (for example Muse) must be added
first by the owner with `cli.py add-client`; their redirect_uri must match exactly.
"""
import asyncio
import html
import ipaddress
import json
import re
import secrets
import socket
import time
from urllib.parse import urlencode, urlparse

from fastapi import APIRouter, Request
from fastapi.responses import HTMLResponse, JSONResponse, RedirectResponse

from security import RateLimiter, pkce_ok

BAD_SCHEMES = {"javascript", "data", "file", "vbscript", "about", "blob"}


def redirect_ok(uri):
    try:
        p = urlparse(uri)
    except ValueError:
        return False
    if p.fragment or not p.scheme:
        return False
    scheme = p.scheme.lower()
    if scheme in BAD_SCHEMES:
        return False
    if scheme == "https":
        return bool(p.hostname)
    if scheme == "http":
        return p.hostname in ("localhost", "127.0.0.1", "::1")
    return re.fullmatch(r"[a-z][a-z0-9+.-]*", scheme) is not None  # native app scheme


STATIC_ID = re.compile(r"[A-Za-z0-9._~-]{1,128}")


def static_client_ok(client_id, uris):
    """Owner-added fixed client: plain id (not a URL, not one of ours) and https redirect URIs only."""
    if not isinstance(client_id, str) or not STATIC_ID.fullmatch(client_id) or client_id.startswith("tpcl_"):
        return False
    if not isinstance(uris, list) or not uris or len(uris) > 10:
        return False
    for u in uris:
        if not isinstance(u, str) or len(u) >= 500 or not redirect_ok(u):
            return False
        p = urlparse(u)
        if p.scheme.lower() != "https" or p.username or p.password:
            return False
    return True


def client_id_from_request(form, headers):
    """client_id from the form, or from HTTP Basic auth (client_secret_basic style)."""
    import base64
    from urllib.parse import unquote

    cid = str(form.get("client_id", "") or "")
    auth = headers.get("authorization", "")
    if auth[:6].lower() == "basic ":
        try:
            raw = base64.b64decode(auth[6:].strip(), validate=True).decode("utf-8")
            basic_id = unquote(raw.split(":", 1)[0])
        except (ValueError, UnicodeDecodeError):
            return None
        if cid and basic_id != cid:
            return None
        cid = basic_id
    return cid


def host_is_public(host):
    try:
        infos = socket.getaddrinfo(host, 443, proto=socket.IPPROTO_TCP)
    except OSError:
        return False
    for info in infos:
        ip = ipaddress.ip_address(info[4][0])
        if not ip.is_global:
            return False
    return bool(infos)


async def default_fetcher(url):
    """Fetch a client metadata document (CIMD) safely: https, public host, small, no redirects."""
    import httpx

    host = urlparse(url).hostname or ""
    if not await asyncio.to_thread(host_is_public, host):
        raise ValueError("host not allowed")
    async with httpx.AsyncClient(timeout=5.0, follow_redirects=False) as client:
        async with client.stream("GET", url, headers={"Accept": "application/json"}) as resp:
            if resp.status_code != 200:
                raise ValueError("bad status")
            body = b""
            async for chunk in resp.aiter_bytes():
                body += chunk
                if len(body) > 16384:
                    raise ValueError("too big")
    return json.loads(body)


def _page(title, body, nonce=None):
    script_src = f"'nonce-{nonce}'" if nonce else "'none'"
    css = ("body{margin:0;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:#F8F7F4;color:#1C1C1C}"
           ".w{max-width:420px;margin:48px auto;padding:0 20px}.c{background:#fff;border:1px solid #E8E6E1;border-radius:20px;padding:24px}"
           "h1{font-size:20px;font-weight:600;margin:0 0 6px}p{color:#5F5E5A;font-size:14px;line-height:1.5;margin:6px 0}"
           ".app{font-size:13px;color:#2E6B5E;margin-bottom:14px}"
           "input{width:100%;box-sizing:border-box;font-size:28px;letter-spacing:8px;text-align:center;padding:12px;border:1px solid #DAD8D2;border-radius:14px;margin:16px 0;font-family:ui-monospace,monospace}"
           "button{width:100%;padding:14px;border:0;border-radius:14px;background:#2E6B5E;color:#fff;font-size:16px}"
           ".err{color:#B5473A;font-size:14px}.muted{color:#8A8984;font-size:12px;margin-top:14px}"
           ".spin{width:22px;height:22px;border:2px solid #CFE3DC;border-top-color:#2E6B5E;border-radius:50%;animation:s 1s linear infinite;margin:18px auto}"
           "@keyframes s{to{transform:rotate(360deg)}}")
    headers = {
        "Content-Security-Policy": f"default-src 'none'; style-src 'unsafe-inline'; script-src {script_src}; "
                                   "connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
        "X-Frame-Options": "DENY", "Cache-Control": "no-store", "Referrer-Policy": "no-referrer",
    }
    doc = (f"<!doctype html><html lang=en><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
           f"<title>{html.escape(title)}</title><style>{css}</style></head><body><div class=w><div class=c>{body}</div></div></body></html>")
    return HTMLResponse(doc, headers=headers)


def _oauth_error(error, desc, status=400):
    return JSONResponse({"error": error, "error_description": desc}, status_code=status,
                        headers={"Cache-Control": "no-store"})


def build_router(settings, store, hub, fetcher=None, client_ip=lambda r: "?"):
    router = APIRouter()
    fetch = fetcher or default_fetcher
    reg_limit = RateLimiter(per_min=10, burst=5)
    code_limit = RateLimiter(per_min=10, burst=5)
    base = settings.public_url
    tasks = set()

    def as_metadata():
        return {
            "issuer": base,
            "authorization_endpoint": base + "/authorize",
            "token_endpoint": base + "/token",
            "registration_endpoint": base + "/register",
            "revocation_endpoint": base + "/revoke",
            "response_types_supported": ["code"],
            "grant_types_supported": ["authorization_code", "refresh_token"],
            "code_challenge_methods_supported": ["S256"],
            "token_endpoint_auth_methods_supported": ["none", "client_secret_post", "client_secret_basic"],
            "scopes_supported": ["phone"],
            "client_id_metadata_document_supported": settings.cimd,
        }

    def pr_metadata():
        return {"resource": settings.mcp_url, "authorization_servers": [base],
                "scopes_supported": ["phone"], "bearer_methods_supported": ["header"],
                "resource_name": settings.app_name}

    @router.get("/.well-known/oauth-protected-resource")
    @router.get("/.well-known/oauth-protected-resource/mcp")
    async def protected_resource():
        return JSONResponse(pr_metadata())

    @router.get("/.well-known/oauth-authorization-server")
    @router.get("/.well-known/oauth-authorization-server/mcp")
    @router.get("/.well-known/openid-configuration")
    async def auth_server():
        return JSONResponse(as_metadata())

    @router.post("/register")
    async def register(request: Request):
        if not reg_limit.allow(client_ip(request)) or store.count_clients() > 500:
            return _oauth_error("temporarily_unavailable", "Too many registrations.", 429)
        try:
            body = await request.json()
        except ValueError:
            return _oauth_error("invalid_client_metadata", "Body must be JSON.")
        uris = body.get("redirect_uris") if isinstance(body, dict) else None
        if not isinstance(uris, list) or not uris or len(uris) > 10 or not all(
                isinstance(u, str) and len(u) < 500 and redirect_ok(u) for u in uris):
            return _oauth_error("invalid_redirect_uri", "redirect_uris must be https (or http on localhost).")
        name = str(body.get("client_name") or "AI app")[:80]
        client_id = "tpcl_" + secrets.token_urlsafe(16)
        store.save_client(client_id, name, uris, "dcr")
        return JSONResponse({
            "client_id": client_id, "client_name": name, "redirect_uris": uris,
            "client_id_issued_at": int(time.time()), "token_endpoint_auth_method": "none",
            "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"],
        }, status_code=201)

    async def find_client(client_id):
        if not client_id:
            return None
        if client_id.startswith("https://") and settings.cimd:
            known = store.client(client_id)
            if known and time.time() - known["created"] < 86400:
                return known
            try:
                doc = await fetch(client_id)
            except Exception:
                return None
            uris = doc.get("redirect_uris") if isinstance(doc, dict) else None
            if (not isinstance(doc, dict) or doc.get("client_id") != client_id or not isinstance(uris, list)
                    or not uris or not all(isinstance(u, str) and redirect_ok(u) for u in uris)):
                return None
            store.save_client(client_id, str(doc.get("client_name") or urlparse(client_id).hostname), uris, "cimd")
            return store.client(client_id)
        return store.client(client_id)

    @router.get("/authorize")
    async def authorize(request: Request):
        p = request.query_params
        client = await find_client(p.get("client_id", ""))
        redirect_uri = p.get("redirect_uri", "")
        if client is None:
            return _page("Sign-in error", "<h1>Unknown app</h1><p>This AI app is not registered. Try adding the connector again. If the app does not register itself, the owner has to add it on the server first.</p>")
        if redirect_uri not in client["redirect_uris"]:
            return _page("Sign-in error", "<h1>Wrong return address</h1><p>The app's return address does not match.</p>")

        def back(**err):
            q = dict(err)
            if p.get("state"):
                q["state"] = p["state"]
            sep = "&" if "?" in redirect_uri else "?"
            return RedirectResponse(redirect_uri + sep + urlencode(q), status_code=302)

        if p.get("response_type") != "code":
            return back(error="unsupported_response_type")
        if p.get("code_challenge_method") != "S256" or not p.get("code_challenge"):
            return back(error="invalid_request", error_description="PKCE S256 is required")
        resource = p.get("resource")
        if resource and resource.rstrip("/") not in (settings.mcp_url, base):
            return back(error="invalid_target")
        params = {"client_id": client["client_id"], "redirect_uri": redirect_uri, "state": p.get("state", ""),
                  "code_challenge": p["code_challenge"]}
        req_id = store.new_auth_request(params, client["name"])
        return _code_page(req_id, client["name"], redirect_uri, None)

    def _code_page(req_id, client_name, redirect_uri, error):
        host = urlparse(redirect_uri).hostname or redirect_uri
        err = f"<p class=err>{html.escape(error)}</p>" if error else ""
        body = (f"<div class=app>{html.escape(settings.app_name)}</div>"
                f"<h1>Connect {html.escape(client_name)} to your phone</h1>"
                f"<p>Open {html.escape(settings.app_name)} on your phone, go to Connect, and type the 6-digit code shown there.</p>"
                f"{err}<form method=post action='/authorize'><input type=hidden name=req value='{html.escape(req_id)}'>"
                f"<input name=code inputmode=numeric autocomplete=one-time-code maxlength=7 placeholder='000000' autofocus required>"
                f"<button type=submit>Continue</button></form>"
                f"<p class=muted>After this you'll return to {html.escape(host)}.</p>")
        return _page("Connect to your phone", body)

    @router.post("/authorize")
    async def authorize_code(request: Request):
        form = await request.form()
        req_id = str(form.get("req", ""))
        req = store.auth_request(req_id)
        if req is None:
            return _page("Expired", "<h1>This sign-in expired</h1><p>Go back to your AI app and add the connector again.</p>")
        if req["state"] != "code":
            return _wait_page(req_id, req["client_name"])
        if not code_limit.allow(client_ip(request)):
            return _code_page(req_id, req["client_name"], req["params"]["redirect_uri"], "Too many tries. Wait a minute.")
        if not hub.online:
            return _code_page(req_id, req["client_name"], req["params"]["redirect_uri"],
                              "Your phone is offline. Open the app, check the internet, then try again.")
        if not store.use_code("ai", str(form.get("code", ""))):
            attempts = req["attempts"] + 1
            store.update_auth_request(req_id, attempts=attempts)
            if attempts >= 5:
                store.update_auth_request(req_id, state="denied", redirect=_deny_url(req))
                return _page("Stopped", "<h1>Too many wrong codes</h1><p>Add the connector again to start over.</p>")
            return _code_page(req_id, req["client_name"], req["params"]["redirect_uri"],
                              "That code is wrong or expired. Tap New code in the app.")
        store.update_auth_request(req_id, state="pending_phone")
        task = asyncio.create_task(_ask_phone(req_id, req))
        tasks.add(task)
        task.add_done_callback(tasks.discard)
        return _wait_page(req_id, req["client_name"])

    def _deny_url(req, error="access_denied"):
        p = req["params"]
        q = {"error": error}
        if p.get("state"):
            q["state"] = p["state"]
        return p["redirect_uri"] + ("&" if "?" in p["redirect_uri"] else "?") + urlencode(q)

    async def _ask_phone(req_id, req):
        host = urlparse(req["params"]["redirect_uri"]).hostname or ""
        answer = await hub.ask_ai_approval(req_id, req["client_name"], host)
        # A stale approval cannot authorize against a newly paired phone.
        if store.auth_request(req_id) is None or not store.device() or not answer or not answer["allow"]:
            store.update_auth_request(req_id, state="denied", redirect=_deny_url(req))
            return
        p = req["params"]
        ai_id = store.new_ai(answer["name"] or req["client_name"], "oauth", p["client_id"])
        code = store.new_auth_code(ai_id, p["client_id"], p["redirect_uri"], p["code_challenge"])
        q = {"code": code, "iss": base}
        if p.get("state"):
            q["state"] = p["state"]
        url = p["redirect_uri"] + ("&" if "?" in p["redirect_uri"] else "?") + urlencode(q)
        store.update_auth_request(req_id, state="approved", redirect=url)

    def _wait_page(req_id, client_name):
        nonce = secrets.token_urlsafe(12)
        rid = json.dumps(req_id)
        body = (f"<div class=app>{html.escape(settings.app_name)}</div><h1>Check your phone</h1>"
                f"<p>Tap <b>Allow</b> on your phone to let {html.escape(client_name)} connect.</p><div class=spin></div>"
                f"<p id=msg class=muted>Waiting for your phone...</p>"
                f"<script nonce='{nonce}'>(function(){{var id={rid};function go(){{fetch('/authorize/status?req='+encodeURIComponent(id))"
                f".then(function(r){{return r.json()}}).then(function(d){{if(d.redirect){{location.replace(d.redirect);return}}"
                f"if(d.state==='expired'){{document.getElementById('msg').textContent='This sign-in expired. Add the connector again.';return}}"
                f"setTimeout(go,1500)}}).catch(function(){{setTimeout(go,3000)}})}}go()}})()</script>")
        return _page("Check your phone", body, nonce)

    @router.get("/authorize/status")
    async def authorize_status(req: str = ""):
        r = store.auth_request(req)
        if r is None:
            return JSONResponse({"state": "expired"}, headers={"Cache-Control": "no-store"})
        out = {"state": r["state"]}
        if r["state"] in ("approved", "denied") and r["redirect"]:
            out["redirect"] = r["redirect"]
            store.update_auth_request(req, expires=time.time() + 30)
        return JSONResponse(out, headers={"Cache-Control": "no-store"})

    @router.post("/token")
    async def token(request: Request):
        form = await request.form()
        grant = form.get("grant_type")
        client_id = client_id_from_request(form, request.headers)
        if client_id is None:
            return _oauth_error("invalid_client", "Client authentication is malformed.", 401)
        if grant == "authorization_code":
            row = store.take_auth_code(str(form.get("code", "")))
            if row is None:
                return _oauth_error("invalid_grant", "Code is wrong, used or expired.")
            if row["client_id"] != client_id or row["redirect_uri"] != form.get("redirect_uri"):
                store.revoke_ai(row["ai_id"])
                return _oauth_error("invalid_grant", "Client or redirect_uri mismatch.")
            if not pkce_ok(str(form.get("code_verifier", "")), row["challenge"]):
                store.revoke_ai(row["ai_id"])
                return _oauth_error("invalid_grant", "PKCE check failed.")
            ai_id = row["ai_id"]
        elif grant == "refresh_token":
            ai_id = store.take_refresh(str(form.get("refresh_token", "")), client_id)
            if ai_id is None:
                return _oauth_error("invalid_grant", "Refresh token is wrong, used, expired or revoked.")
        else:
            return _oauth_error("unsupported_grant_type", "Use authorization_code or refresh_token.")
        access, refresh = store.issue_pair(ai_id, client_id, settings.access_ttl, settings.refresh_ttl)
        return JSONResponse({"access_token": access, "token_type": "Bearer", "expires_in": settings.access_ttl,
                             "refresh_token": refresh, "scope": "phone"},
                            headers={"Cache-Control": "no-store", "Pragma": "no-cache"})

    @router.post("/revoke")
    async def revoke(request: Request):
        form = await request.form()
        store.revoke_token(str(form.get("token", "")))
        return JSONResponse({})

    return router

