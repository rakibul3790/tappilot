"""TapPilot relay: MCP endpoint for AIs + WebSocket for the phone.

Run with ONE worker only (the phone link lives in memory):
    uvicorn app:app --host 127.0.0.1 --port 8792 --workers 1
"""
import json
import logging
import os

from fastapi import FastAPI, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse, PlainTextResponse, Response

from config import VERSION, Settings, load_dotenv
from mcp_server import McpHandler
from oauth import build_router
from phone_hub import PhoneError, PhoneHub
from security import RateLimiter
from store import Store

log = logging.getLogger("tappilot")


def create_app(settings=None, fetcher=None):
    settings = settings or Settings()
    store = Store(settings.db_path)
    hub = PhoneHub(settings)
    limiter = RateLimiter(per_min=settings.rate_per_min, burst=10)
    pair_limit = RateLimiter(per_min=6, burst=3)
    mcp = McpHandler(settings, hub, store, limiter)

    def client_ip(request):
        if settings.trust_proxy:
            real = request.headers.get("x-real-ip")
            if real:
                return real
        return request.client.host if request.client else "?"

    app = FastAPI(title=settings.app_name + " relay", version=VERSION, docs_url=None, redoc_url=None, openapi_url=None)
    app.state.settings, app.state.store, app.state.hub = settings, store, hub
    app.include_router(build_router(settings, store, hub, fetcher, client_ip))

    # ---------- phone requests over the WebSocket ----------
    async def phone_rpc(method, params):
        if method == "new_ai_code":
            code, ttl = store.new_code("ai")
            return {"code": code, "expires_in": ttl, "mcp_url": settings.mcp_url}
        if method == "create_key":
            name = str(params.get("name") or "AI")[:60]
            ai_id = store.new_ai(name, "key")
            return {"id": ai_id, "name": name, "key": store.issue_key(ai_id), "mcp_url": settings.mcp_url}
        if method == "list_ais":
            return {"ais": store.list_ais()}
        if method == "revoke_ai":
            ai_id = str(params.get("id", ""))
            revoked = store.revoke_ai(ai_id)
            await hub.cancel_ai(ai_id)
            return {"revoked": revoked}
        if method == "rename_ai":
            store.rename_ai(str(params.get("id", "")), str(params.get("name", "")))
            return {"ok": True}
        if method == "unpair":
            store.unpair()
            return {"ok": True}
        raise PhoneError("unknown_method", method)

    hub.rpc_handler = phone_rpc

    @app.get("/")
    async def root():
        return PlainTextResponse(f"{settings.app_name} relay {VERSION} is running.")

    @app.get("/healthz")
    async def healthz():
        return {"ok": True, "version": VERSION, "phone_online": hub.online, "paired": store.device() is not None}

    @app.post("/phone/pair")
    async def phone_pair(request: Request):
        if not pair_limit.allow(client_ip(request)):
            return JSONResponse({"error": "too_many_tries"}, status_code=429)
        try:
            body = await request.json()
        except ValueError:
            body = {}
        if not isinstance(body, dict) or not store.use_code("phone", str(body.get("code", ""))):
            return JSONResponse({"error": "wrong_code", "message": "The setup code is wrong or expired."}, status_code=400)
        token = store.pair_device(str(body.get("device_name") or "Phone"))
        await hub.kick()  # an older paired phone loses its link
        return JSONResponse({"token": token, "app_name": settings.app_name, "mcp_url": settings.mcp_url,
                             "relay": settings.public_url, "version": VERSION},
                            headers={"Cache-Control": "no-store"})

    @app.websocket("/phone/ws")
    async def phone_ws(ws: WebSocket):
        auth = ws.headers.get("authorization", "")
        token = auth[7:] if auth.lower().startswith("bearer ") else ""
        if store.device_by_token(token) is None:
            await ws.close(code=4401)
            return
        await ws.accept()
        conn = await hub.attach(ws)
        store.touch_device()
        log.info("phone connected (conn %s)", conn)
        try:
            while True:
                text = await ws.receive_text()
                if len(text) > 12_000_000:
                    continue
                if store.device_by_token(token) is None:  # unpaired meanwhile
                    await ws.close(code=4401)
                    break
                await hub.on_message(conn, text)
        except WebSocketDisconnect:
            pass
        except Exception:
            log.exception("phone socket error")
        finally:
            hub.detach(conn)
            log.info("phone disconnected (conn %s)", conn)

    # ---------- MCP ----------
    def unauthorized():
        meta = settings.public_url + "/.well-known/oauth-protected-resource/mcp"
        return JSONResponse({"error": "unauthorized"}, status_code=401, headers={
            "WWW-Authenticate": f'Bearer realm="{settings.app_name}", resource_metadata="{meta}", scope="phone"'})

    @app.post("/mcp")
    async def mcp_post(request: Request):
        auth = request.headers.get("authorization", "")
        token = auth[7:].strip() if auth.lower().startswith("bearer ") else request.headers.get("x-tappilot-key", "")
        ai = store.ai_for_bearer(token)
        if ai is None:
            return unauthorized()
        try:
            msg = json.loads(await request.body())
        except ValueError:
            return JSONResponse({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Parse error"}},
                                status_code=400)
        ai = {"id": ai["id"], "name": ai["name"], "bearer": token}
        if isinstance(msg, list):
            out = [r for r in [await mcp.handle(m, ai) for m in msg[:20]] if r is not None]
            return JSONResponse(out) if out else Response(status_code=202)
        res = await mcp.handle(msg, ai)
        if res is None:
            return Response(status_code=202)
        return JSONResponse(res)

    @app.get("/mcp")
    @app.delete("/mcp")
    async def mcp_other():
        return Response(status_code=405, headers={"Allow": "POST"})

    return app


def _from_env():
    load_dotenv(os.environ.get("TAPPILOT_ENV_FILE", os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env")))
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    return create_app(Settings())


app = _from_env() if os.environ.get("TAPPILOT_NO_AUTOAPP") != "1" else None

