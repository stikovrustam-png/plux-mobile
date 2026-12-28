#!/usr/bin/env python3
"""Сервер Plux: аккаунты (Google), ники, деньги, онлайн. Только стандартная библиотека."""
import json, os, re, secrets, sqlite3, threading, time, urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DB = os.environ.get('PLUX_DB', '/var/lib/plux/plux.db')
CLIENT_ID = os.environ.get('GOOGLE_CLIENT_ID', '')
SLOTS, START_MONEY, TTL = 40, 750, 45   # мест, стартовые деньги, секунд без пинга = вышел
lock = threading.Lock()
online = {}                             # id аккаунта -> время последнего пинга
state, chat = {}, []                    # где кто стоит и последние сообщения

db = sqlite3.connect(DB, check_same_thread=False)
db.row_factory = sqlite3.Row
db.execute('''CREATE TABLE IF NOT EXISTS players(
  id INTEGER PRIMARY KEY, google_id TEXT UNIQUE NOT NULL, email TEXT NOT NULL,
  nick TEXT UNIQUE COLLATE NOCASE, gender TEXT, money INTEGER NOT NULL,
  level INTEGER NOT NULL DEFAULT 1, token TEXT UNIQUE)''')
db.commit()


class Fail(Exception):
    def __init__(self, code, text):
        self.code, self.text = code, text


def google_user(id_token):
    if not CLIENT_ID:
        raise Fail(503, 'На сервере не задан GOOGLE_CLIENT_ID')
    url = 'https://oauth2.googleapis.com/tokeninfo?' + urllib.parse.urlencode({'id_token': id_token})
    try:
        d = json.load(urllib.request.urlopen(url, timeout=10))
    except Exception:
        raise Fail(401, 'Google не подтвердил вход')
    if d.get('aud') != CLIENT_ID or d.get('email_verified') != 'true':
        raise Fail(401, 'Google не подтвердил вход')
    return d['sub'], d['email']


def profile(p):
    return {'id': p['id'], 'nick': p['nick'], 'gender': p['gender'], 'money': p['money'], 'level': p['level']}


def count():
    now = time.time()
    for k in [k for k, t in online.items() if now - t > TTL]:
        del online[k]
    return {'online': len(online), 'slots': SLOTS}


def player(token):
    p = db.execute('SELECT * FROM players WHERE token=?', (token,)).fetchone() if token else None
    if not p:
        raise Fail(401, 'Войдите заново')
    return p


def login(body, token):
    sub, email = google_user(str(body.get('id_token', '')))
    new = secrets.token_urlsafe(32)
    with lock:
        db.execute('INSERT OR IGNORE INTO players(google_id,email,money) VALUES(?,?,?)', (sub, email, START_MONEY))
        db.execute('UPDATE players SET token=?, email=? WHERE google_id=?', (new, email, sub))
        db.commit()
        return dict(profile(player(new)), token=new)


def set_nick(body, token):
    nick, gender = str(body.get('nick', '')), body.get('gender')
    if not re.fullmatch(r'[A-Za-zА-Яа-яЁё]{2,15}_[A-Za-zА-Яа-яЁё]{2,15}', nick) or gender not in ('male', 'female'):
        raise Fail(400, 'Ник вида Имя_Фамилия')
    with lock:
        p = player(token)
        if p['nick']:
            raise Fail(409, 'У аккаунта уже есть ник')
        try:
            db.execute('UPDATE players SET nick=?, gender=? WHERE id=?', (nick, gender, p['id']))
            db.commit()
        except sqlite3.IntegrityError:
            raise Fail(409, 'Этот ник занят')
        return profile(player(token))


def register(body, token):
    """Персонаж без Google: ключ остаётся в телефоне."""
    nick, gender = str(body.get('nick', '')), body.get('gender')
    if not re.fullmatch(r'[A-Za-z]{2,15}_[A-Za-z]{2,15}', nick) or gender not in ('male', 'female'):
        raise Fail(400, 'Ник вида Имя_Фамилия, английскими буквами')
    new = secrets.token_urlsafe(32)
    with lock:
        try:
            db.execute('INSERT INTO players(google_id,email,nick,gender,money,token) VALUES(?,?,?,?,?,?)',
                       ('guest:' + secrets.token_hex(16), '', nick, gender, START_MONEY, new))
            db.commit()
        except sqlite3.IntegrityError:
            raise Fail(409, 'Этот ник занят')
        return dict(profile(player(new)), token=new)


def ping(body, token):
    with lock:
        p = player(token)
        if p['id'] not in online and count()['online'] >= SLOTS:
            raise Fail(503, 'Сервер заполнен')
        me = p['id']
        online[me] = time.time()
        try:
            st = {k: round(float(body[k]), 2) for k in ('x', 'y', 'z', 'r')}
            st.update(id=me, nick=p['nick'], gender=p['gender'], a=str(body.get('a', ''))[:32])
            state[me] = st
        except (KeyError, TypeError, ValueError):
            pass
        last = chat[-1][0] if chat else 0
        text = str(body.get('msg') or '').strip()[:120]
        if text:
            chat.append((last + 1, me, '%s: %s' % (p['nick'], text)))
            del chat[:-30]
        after = body.get('after')
        new = [t for i, who, t in chat if isinstance(after, int) and i > after and who != me]
        c = count()
        others = [s for k, s in state.items() if k != me and k in online]
        return dict(c, me=profile(p), players=others, chat=new, last=chat[-1][0] if chat else 0)


def leave(body, token):
    with lock:
        online.pop(player(token)['id'], None)
        return count()


POST = {'/register': register, '/login': login, '/nick': set_nick, '/ping': ping, '/leave': leave}


class H(BaseHTTPRequestHandler):
    timeout = 15

    def send(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        for k, v in (('Content-Type', 'application/json; charset=utf-8'), ('Content-Length', str(len(data))),
                     ('Access-Control-Allow-Origin', '*'), ('Access-Control-Allow-Headers', 'Content-Type, Authorization')):
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def do_OPTIONS(self):
        self.send(200, {})

    def do_GET(self):
        with lock:
            self.send(200, count()) if self.path == '/online' else self.send(404, {'error': 'Нет такого адреса'})

    def do_POST(self):
        try:
            fn = POST.get(self.path)
            n = int(self.headers.get('Content-Length') or 0)
            if not fn or not 0 <= n <= 8192:
                raise Fail(404, 'Нет такого адреса')
            body = json.loads(self.rfile.read(n) or b'{}')
            if not isinstance(body, dict):
                raise Fail(400, 'Неверный запрос')
            self.send(200, fn(body, (self.headers.get('Authorization') or '')[7:]))
        except Fail as e:
            self.send(e.code, {'error': e.text})
        except ValueError:
            self.send(400, {'error': 'Неверный запрос'})


if __name__ == '__main__':
    ThreadingHTTPServer(('127.0.0.1', int(os.environ.get('PORT', 8080))), H).serve_forever()
