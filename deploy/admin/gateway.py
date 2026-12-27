"""Independent Telegram control plane. Only the gateway consumes getUpdates."""
import json
import os
import re
import secrets
import socket
import sqlite3
import subprocess
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

RUN = Path("/run/gluttonygw")
DB = Path("/var/lib/gluttonygw/users.db")
MENU = """🛠 Управление Gluttony

/status — состояние сервиса
/restart — перезапустить
/stop — остановить
/resume — запустить
/users — последние пользователи
/bans — список банов
/ban ID — заблокировать
/unban ID — снять бан
/broadcast текст — предпросмотр рассылки
/cancelbroadcast — остановить рассылку"""
ACTIONS = {"stop": "Остановить", "restart": "Перезапустить", "start": "Запустить"}
COMMANDS = {"admin", "status", "restart", "stop", "resume", "users", "bans",
            "ban", "unban", "broadcast", "cancelbroadcast"}


def telegram(token):
    def call(method, **params):
        req = urllib.request.Request("https://api.telegram.org/bot" + token + "/" + method,
                                     json.dumps(params).encode(), {"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=35 if method == "getUpdates" else 8) as resp:
                data = json.load(resp)
        except urllib.error.HTTPError as err:
            if err.code != 429 or threading.current_thread() is threading.main_thread():
                raise
            delay = json.load(err).get("parameters", {}).get("retry_after", 1)
            time.sleep(min(60, max(1, delay)))
            with urllib.request.urlopen(req, timeout=8) as resp:
                data = json.load(resp)
        if not data.get("ok"):
            raise OSError("Telegram rejected request")
        return data["result"]
    return call


class Bridge:
    def __init__(self):
        path = RUN / "updates.sock"
        path.unlink(missing_ok=True)
        self.server = socket.socket(socket.AF_UNIX)
        self.server.bind(str(path))
        path.chmod(0o660)
        self.server.listen(1)
        self.client = None
        self.lock = threading.Lock()
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            client, _ = self.server.accept()
            client.settimeout(0.25)
            with self.lock:
                if self.client:
                    self.client.close()
                self.client = client

    def send(self, update):
        with self.lock:
            if self.client:
                try:
                    self.client.sendall(json.dumps(update, ensure_ascii=False).encode() + b"\n")
                    return True
                except OSError:
                    self.client.close()
                    self.client = None
        return False


class Admin:
    def __init__(self, owner, call, bridge, db=DB, run=RUN):
        self.owner, self.call, self.bridge = owner, call, bridge
        self.db, self.run = db, run
        self.conn = sqlite3.connect(db)
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("""CREATE TABLE IF NOT EXISTS users(
            id INTEGER PRIMARY KEY, name TEXT DEFAULT '', seen INTEGER DEFAULT 0,
            banned INTEGER DEFAULT 0, subscribed INTEGER DEFAULT 1)""")
        self.conn.commit()
        self.pending = None
        self.sending = None
        self.cancel = threading.Event()
        self.last_notice = 0

    def tell(self, text, buttons=None):
        opts = {"reply_markup": {"inline_keyboard": buttons}} if buttons else {}
        self.call("sendMessage", chat_id=self.owner, text=text, **opts)

    @staticmethod
    def button(label, data):
        return {"text": label, "callback_data": "adm:" + data}

    def handle(self, update):
        inline = update.get("inline_query") or update.get("chosen_inline_result")
        if inline:
            sender = inline.get("from", {})
            uid = sender.get("id")
            if not uid or sender.get("is_bot"):
                return
            if uid != self.owner and (os.getenv("GLUTTONY_TELEGRAM_OPEN", "true").lower() == "false"
                    or self.conn.execute("SELECT 1 FROM users WHERE id=? AND banned", (uid,)).fetchone()):
                return
            self.bridge.send(update)
            return
        cb = update.get("callback_query", {})
        msg = cb.get("message", {}) if cb else update.get("message", {})
        sender = (cb or msg).get("from", {})
        chat = msg.get("chat", {})
        uid = sender.get("id")
        if not uid or sender.get("is_bot") or chat.get("type") != "private" or chat.get("id") != uid:
            return
        text = msg.get("text", "").strip() if not cb else ""
        parts = text.split(maxsplit=1)
        cmd = parts[0][1:].split("@")[0].lower() if text.startswith("/") else ""
        arg = parts[1] if len(parts) == 2 else ""
        data = cb.get("data", "")
        if data.startswith("adm:"):
            if uid != self.owner:
                return
            cmd = data[4:]
            try:
                self.call("answerCallbackQuery", callback_query_id=cb["id"])
            except OSError:
                pass
            if cmd.startswith("confirm:"):
                self.confirm(cmd[8:])
                return
            if cmd == "cancel":
                self.pending = None
                self.tell("Отменено.")
                return
            if cmd not in COMMANDS:
                return
        if cmd in COMMANDS:
            if uid == self.owner and not msg.get("forward_origin"):
                self.command(cmd, arg)
            return
        if uid != self.owner and os.getenv("GLUTTONY_TELEGRAM_OPEN", "true").lower() == "false":
            return
        row = self.conn.execute("SELECT banned FROM users WHERE id=?", (uid,)).fetchone()
        if row and row[0] and uid != self.owner:
            return
        with self.conn:
            self.conn.execute("""INSERT INTO users(id,name,seen) VALUES(?,?,?)
                ON CONFLICT(id) DO UPDATE SET name=excluded.name,seen=excluded.seen""",
                (uid, sender.get("username", "")[:64], int(time.time())))
            if cmd in {"subscribe", "unsubscribe"}:
                self.conn.execute("UPDATE users SET subscribed=? WHERE id=?", (cmd == "subscribe", uid))
        if cmd in {"subscribe", "unsubscribe"}:
            self.call("sendMessage", chat_id=uid, text="Рассылка включена." if cmd == "subscribe" else "Рассылка отключена.")
            return
        if not self.bridge.send(update) and time.monotonic() - self.last_notice > 3:
            self.last_notice = time.monotonic()
            self.call("sendMessage", chat_id=uid, text="Бот временно недоступен. Попробуй позже.")

    def command(self, cmd, arg):
        if cmd == "admin":
            self.tell(MENU, [[self.button("📊 Статус", "status"), self.button("👥 Пользователи", "users")],
                             [self.button("▶️ Запуск", "resume"), self.button("🔄 Рестарт", "restart")],
                             [self.button("⛔ Стоп", "stop"), self.button("🚫 Баны", "bans")]])
        elif cmd == "status":
            state = subprocess.run(["/usr/bin/systemctl", "is-active", "gluttony.service"],
                                   capture_output=True, text=True, timeout=4).stdout.strip()
            total, banned = self.conn.execute("SELECT count(nullif(seen,0)), total(banned) FROM users").fetchone()
            self.tell(f"Сервис — {state}\nПользователей — {total}\nЗаблокировано — {int(banned)}")
        elif cmd in {"users", "bans"}:
            page = int(arg) if re.fullmatch("[1-9][0-9]{0,5}", arg) else 1
            query = "SELECT id,name,banned FROM users WHERE " + ("banned=1" if cmd == "bans" else "seen>0")
            rows = self.conn.execute(query + " ORDER BY seen DESC,id LIMIT 21 OFFSET ?", ((page-1)*20,)).fetchall()
            lines = [f"{uid} {'@'+name if name else ''} {'🚫' if banned else ''}" for uid,name,banned in rows[:20]]
            if len(rows) > 20:
                lines.append(f"Дальше — /{cmd} {page+1}")
            self.tell("\n".join(lines) or "Список пуст.")
        elif cmd in {"ban", "unban"}:
            if not re.fullmatch("[1-9][0-9]{0,15}", arg) or int(arg) == self.owner:
                self.tell("Укажи ID другого пользователя из /users.")
                return
            with self.conn:
                self.conn.execute("""INSERT INTO users(id,banned) VALUES(?,?)
                    ON CONFLICT(id) DO UPDATE SET banned=excluded.banned""", (int(arg), cmd == "ban"))
            self.tell(("Заблокирован " if cmd == "ban" else "Разблокирован ") + arg)
        elif cmd == "cancelbroadcast":
            self.cancel.set()
            self.tell("Рассылка остановится после текущего сообщения.")
        else:
            action = "start" if cmd == "resume" else cmd
            if action == "broadcast":
                if not arg or len(arg) > 3500:
                    self.tell("Отправь /broadcast и текст до 3500 символов.")
                    return
                count = self.conn.execute("SELECT count(*) FROM users WHERE seen>0 AND NOT banned AND subscribed AND id!=?", (self.owner,)).fetchone()[0]
                preview = f"Получателей сейчас — {count}. Отправить?\n\n{arg}\n\n/unsubscribe — отключить рассылку"
            elif action in ACTIONS:
                preview = ACTIONS[action] + " сервис? При остановке текущие задания и ссылки будут потеряны."
            else:
                return
            key = secrets.token_hex(8)
            self.pending = (key, time.monotonic()+120, action, arg)
            self.tell(preview, [[self.button("Подтвердить", "confirm:"+key), self.button("Отмена", "cancel")]])

    def confirm(self, key):
        if not self.pending or key != self.pending[0] or time.monotonic() > self.pending[1]:
            self.tell("Кнопка устарела. Повтори команду.")
            return
        _, _, action, arg = self.pending
        self.pending = None
        if action in ACTIONS:
            (self.run / action).touch(exist_ok=False)
            self.tell("Команда передана. Проверь /status через несколько секунд.")
        elif action == "broadcast":
            if self.sending and self.sending.is_alive():
                self.tell("Рассылка уже идёт.")
                return
            self.cancel.clear()
            self.sending = threading.Thread(target=self.broadcast, args=(arg,), daemon=True)
            self.sending.start()

    def broadcast(self, body):
        sent = failed = 0
        db = sqlite3.connect(self.db)
        try:
            ids = [row[0] for row in db.execute("SELECT id FROM users WHERE seen>0 AND NOT banned AND subscribed AND id!=?", (self.owner,))]
            for uid in ids:
                if self.cancel.is_set():
                    break
                if not db.execute("SELECT 1 FROM users WHERE id=? AND NOT banned AND subscribed", (uid,)).fetchone():
                    continue
                try:
                    self.call("sendMessage", chat_id=uid, text=body+"\n\n/unsubscribe — отключить рассылку")
                    sent += 1
                except (OSError, ValueError):
                    failed += 1
                self.cancel.wait(0.25)
            self.tell(f"Отправлено — {sent}. Ошибок — {failed}.")
        finally:
            db.close()


def main():
    owner = int(os.environ["GLUTTONY_ADMIN_ID"])
    token = (Path(os.environ["CREDENTIALS_DIRECTORY"]) / "telegram.token").read_text().strip()
    if owner <= 0 or not re.fullmatch(r"[0-9]+:[\w-]+", token):
        raise SystemExit("Check admin configuration")
    call = telegram(token)
    admin = Admin(owner, call, Bridge())
    offset = 0
    while True:
        try:
            updates = call("getUpdates", offset=offset, timeout=25, limit=30,
                           allowed_updates=["message","callback_query","inline_query","chosen_inline_result"])
            for update in updates:
                offset = update["update_id"] + 1
                admin.handle(update)
        except Exception as error:
            print("Gateway error", type(error).__name__, flush=True)
            time.sleep(2)


if __name__ == "__main__":
    main()
