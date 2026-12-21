"""No external services or phone required; python -m unittest -v test_security_regressions."""
import asyncio
import json
import os
import tempfile
import unittest
from config import Settings
from mcp_server import McpHandler
from phone_hub import PhoneHub, PhoneError
from store import Store

class StoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "test.db"))
        self.store.pair_device("first")
        self.ai = self.store.new_ai("test", "key")
        self.key = self.store.issue_key(self.ai)
    def tearDown(self):
        self.store.db.close()
        self.tmp.cleanup()
    def test_repair_revokes_keys_and_oauth(self):
        a, r = self.store.issue_pair(self.ai, "client", 3600, 3600)
        self.store.pair_device("second")
        self.assertIsNone(self.store.ai_for_bearer(self.key))
        self.assertIsNone(self.store.ai_for_bearer(a))
        self.assertIsNone(self.store.take_refresh(r, "client"))
        self.assertEqual(self.store.list_ais(), [])
    def test_unpair_revokes_keys(self):
        self.store.unpair()
        self.assertIsNone(self.store.device())
        self.assertIsNone(self.store.ai_for_bearer(self.key))
    def test_wrong_client_does_not_consume_refresh(self):
        _, r = self.store.issue_pair(self.ai, "client", 3600, 3600)
        self.assertIsNone(self.store.take_refresh(r, "wrong"))
        self.assertEqual(self.store.take_refresh(r, "client"), self.ai)
        self.assertIsNone(self.store.take_refresh(r, "client"))

class FakeSocket:
    def __init__(self): self.sent = []
    async def send_text(self, text): self.sent.append(json.loads(text))
    async def close(self, **kw): pass

class AsyncTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.hub = PhoneHub(Settings(reconnect_wait=0))
        self.ws = FakeSocket()
        await self.hub.attach(self.ws)
        self.ai = {"id": "ai", "name": "test"}
    async def test_cancel_forwarded(self):
        t = asyncio.create_task(self.hub.command("tap", {}, self.ai, 10))
        while len(self.ws.sent) < 2: await asyncio.sleep(0)
        t.cancel()
        with self.assertRaises(asyncio.CancelledError): await t
        self.assertEqual(self.ws.sent[-1], {"type":"cancel", "id":self.ws.sent[-2]["id"]})
        self.assertFalse(self.hub.busy.locked())
    async def test_revoked_queued_request_not_sent(self):
        with self.assertRaises(PhoneError) as result:
            await self.hub.command("tap", {}, self.ai, 10, authorized=lambda: False)
        self.assertEqual(result.exception.code, "unauthorized")
        self.assertEqual(len(self.ws.sent), 1)
    async def test_revoke_cancels_active_command(self):
        t = asyncio.create_task(self.hub.command("tap", {}, self.ai, 10))
        while len(self.ws.sent) < 2: await asyncio.sleep(0)
        await self.hub.cancel_ai("ai")
        with self.assertRaises(PhoneError): await t
        self.assertEqual(self.ws.sent[-1]["type"], "cancel")
    async def test_malformed_rpc(self):
        handler = McpHandler(Settings(), self.hub, None, None)
        for params in ([], "invalid", 3):
            res = await handler.handle({"jsonrpc":"2.0","id":1,"method":"initialize","params":params}, self.ai)
            self.assertEqual(res["error"]["code"], -32602)
        res = await handler.handle({"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":[]}}, self.ai)
        self.assertTrue(res["result"]["isError"])
    async def test_malformed_phone_message_ignored(self):
        await self.hub.on_message(self.hub.conn, "[]")
        self.assertTrue(self.hub.online)

if __name__ == "__main__": unittest.main()
