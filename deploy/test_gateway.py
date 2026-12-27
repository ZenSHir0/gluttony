import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock
from admin.gateway import Admin


def update(uid, text):
    return {"message": {"from": {"id": uid, "username": "demo"}, "chat": {"id": uid, "type": "private"}, "text": text}}


def click(uid, key):
    msg = update(uid, "")["message"]
    return {"callback_query": {"message": msg, "from": msg["from"], "id": "test", "data": "adm:confirm:" + key}}


class TestGateway(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.api = Mock()
        self.bridge = Mock()
        self.bot = self.instance()

    def instance(self):
        bot = Admin(1, self.api, self.bridge, self.root / "state.db", self.root)
        self.addCleanup(bot.conn.close)
        return bot

    def test_inline_respects_bans_and_never_subscribes(self):
        for kind in ("inline_query", "chosen_inline_result"):
            self.bot.handle({kind: {"from": {"id": 2}, "query": "/stop"}})
        self.assertEqual(self.bridge.send.call_count, 2)
        self.assertIsNone(self.bot.conn.execute("SELECT 1 FROM users WHERE id=2").fetchone())
        self.bot.handle(update(1, "/ban 2"))
        self.bot.handle({"inline_query": {"from": {"id": 2}, "query": "piano"}})
        self.assertEqual(self.bridge.send.call_count, 2)

    def test_owner_only_once(self):
        self.bot.handle(update(2, "/stop"))
        self.assertIsNone(self.bot.pending)
        group = update(1, "/stop")
        group["message"]["chat"]["type"] = "group"
        self.bot.handle(group)
        self.assertIsNone(self.bot.pending)
        for cmd, verb in [("stop","stop"), ("restart","restart"), ("resume","start")]:
            self.bot.handle(update(1, "/" + cmd))
            key = self.bot.pending[0]
            self.bot.handle(click(2, key))
            self.assertFalse((self.root / verb).exists())
            self.bot.handle(click(1, key))
            self.assertTrue((self.root / verb).exists())
            (self.root / verb).unlink()
            self.bot.handle(click(1, key))
            self.assertFalse((self.root / verb).exists())

    def test_ban_persists(self):
        self.bot.handle(update(1, "/ban 2"))
        bot = self.instance()
        bot.handle(update(2, "/start"))
        self.bridge.send.assert_not_called()
        bot.handle(update(1, "/unban 2"))
        bot.handle(update(2, "/start"))
        self.bridge.send.assert_called_once()
        bot.handle(update(1, "/ban 1"))
        self.assertEqual(0, bot.conn.execute("SELECT COUNT(*) FROM users WHERE banned").fetchone()[0])

    def test_confirm_broadcast(self):
        for uid in (1, 2, 3, 4):
            self.bot.handle(update(uid, "/start"))
        self.bot.handle(update(3, "/unsubscribe"))
        self.bot.handle(update(1, "/ban 4"))
        self.bot.handle(update(1, "/broadcast Привет всем"))
        self.assertIsNone(self.bot.sending)
        self.api.reset_mock()
        self.bot.handle(click(1, self.bot.pending[0]))
        self.bot.sending.join(2)
        self.assertEqual([2], [c.kwargs["chat_id"] for c in self.api.call_args_list
                               if c.kwargs.get("text", "").startswith("Привет всем")])


if __name__ == "__main__":
    unittest.main()
