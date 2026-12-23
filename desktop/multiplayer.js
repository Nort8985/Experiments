// Мультиплеер: host-сервер (HTTP long-poll) + клиент. Чистый Node, без
// зависимостей — чтобы работать в Electron (main-процесс) и чтобы его же
// протокол можно было повторить в Kotlin (Android) и покрыть юнит-тестами.
//
// Протокол (один эндпоинт /mp, query-параметры, JSON-ответы):
//   op=join&name=..&sk=..      -> {ok, sid, id, players, seq, started}
//   op=send&sid=..&d=<json>    -> {ok}           (ретранслируется всем)
//   op=poll&sid=..&since=N&wait=W -> {ok, events, seq}   (long-poll)
//   op=bye&sid=..              -> {ok}
//   op=ping                    -> {ok, v}
//
// Код комнаты = зашифрованный адрес (IPv4 + порт) в Crockford-base32:
// гость вводит код — и сам подключается к хосту, никакого публичного
// сервера не нужно (работает в одной локальной сети).

'use strict';

const http = require('http');
const os = require('os');

const DEFAULT_PORT = 27183;
const PROTO = 1;
const MAX_PLAYERS = 8;
const MAX_MSG_BYTES = 4096;
const SKIN_KEYS = ['classic', 'gwen', 'miles', '2099', 'symbiote'];

// ---------------------------------------------------------------------------
// Код комнаты: 8 байт [proto, ip0..ip3, portHi, portLo, checksum] -> base32
// ---------------------------------------------------------------------------

const B32_ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ'; // Crockford: без I/L/O/U
const B32_LOOKUP = (() => {
  const m = {};
  for (let i = 0; i < B32_ALPHABET.length; i++) m[B32_ALPHABET[i]] = i;
  // Опечатки: O -> 0, I/L -> 1 (стандарт Crockford).
  m['O'] = 0; m['I'] = 1; m['L'] = 1;
  return m;
})();

function bytesToBase32(bytes) {
  let bits = 0;
  let value = 0;
  let out = '';
  for (const b of bytes) {
    value = (value << 8) | b;
    bits += 8;
    while (bits >= 5) {
      out += B32_ALPHABET[(value >>> (bits - 5)) & 31];
      bits -= 5;
    }
  }
  if (bits > 0) out += B32_ALPHABET[(value << (5 - bits)) & 31];
  return out;
}

function base32ToBytes(str) {
  let bits = 0;
  let value = 0;
  const out = [];
  for (const ch of str) {
    const v = B32_LOOKUP[ch];
    if (v === undefined) throw new Error('Недопустимый символ в коде комнаты: ' + ch);
    value = (value << 5) | v;
    bits += 5;
    if (bits >= 8) {
      out.push((value >>> (bits - 8)) & 255);
      bits -= 8;
    }
  }
  return Buffer.from(out);
}

function formatCode(raw) {
  // Группы 4-4-5: ABCD-EFGH-JKLMN (13 символов).
  return raw.slice(0, 4) + '-' + raw.slice(4, 8) + '-' + raw.slice(8, 13);
}

function encodeCode(ip, port) {
  const parts = String(ip).split('.');
  if (parts.length !== 4) throw new Error('Некорректный IP: ' + ip);
  const nums = parts.map((p) => Number(p));
  if (nums.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) {
    throw new Error('Некорректный IP: ' + ip);
  }
  port = Number(port);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error('Некорректный порт: ' + port);
  }
  const buf = Buffer.alloc(8);
  buf[0] = PROTO;
  buf[1] = nums[0]; buf[2] = nums[1]; buf[3] = nums[2]; buf[4] = nums[3];
  buf[5] = (port >> 8) & 255;
  buf[6] = port & 255;
  let sum = 0;
  for (let i = 0; i < 7; i++) sum = (sum + buf[i]) & 255;
  buf[7] = sum;
  return formatCode(bytesToBase32(buf));
}

const CYR_TO_LATIN = {
  'А': 'A', 'В': 'B', 'Е': 'E', 'К': 'K', 'М': 'M', 'Н': 'H',
  'О': 'O', 'Р': 'P', 'С': 'C', 'Т': 'T', 'Х': 'X', 'У': 'Y', 'І': 'I'
};

function decodeCode(code) {
  // Кириллица-двойники (русская раскладка), регистр и разделители -> чистые13.
  const normalized = String(code || '')
    .toUpperCase()
    .replace(/[А-ЯЁІ]/g, (ch) => CYR_TO_LATIN[ch] || '');
  const raw = normalized.replace(/[^0-9A-Z]/g, '');
  if (raw.length !== 13) {
    throw new Error(
      'Код комнаты должен содержать 13 символов (XXXX-XXXX-XXXXX), получено: ' + raw.length
    );
  }
  const bytes = base32ToBytes(raw);
  if (bytes.length < 8) throw new Error('Код комнаты повреждён');
  const buf = Buffer.from(bytes.slice(0, 8));
  if (buf[0] !== PROTO) throw new Error('Неизвестная версия кода комнаты');
  let sum = 0;
  for (let i = 0; i < 7; i++) sum = (sum + buf[i]) & 255;
  if (sum !== buf[7]) throw new Error('Код комнаты неверен — проверьте раскладку');
  const ip = [buf[1], buf[2], buf[3], buf[4]].join('.');
  const port = (buf[5] << 8) | buf[6];
  if (port < 1) throw new Error('Код комнаты неверен — проверьте раскладку');
  return { ip, port };
}

// Локальный IPv4 хоста (для LAN-кода); без внешних адресов.
function lanAddress() {
  const ifaces = os.networkInterfaces();
  for (const name of Object.keys(ifaces)) {
    for (const iface of ifaces[name] || []) {
      if (iface.family === 'IPv4' && !iface.internal) return iface.address;
    }
  }
  return '127.0.0.1';
}

function randomId() {
  return require('crypto').randomBytes(6).toString('hex');
}

// ---------------------------------------------------------------------------
// Host: HTTP-сервер комнаты (одна комната на процесс)
// ---------------------------------------------------------------------------

class Host {
  constructor(opts = {}) {
    this.port = opts.port != null ? opts.port : DEFAULT_PORT;
    this.ttlMs = opts.ttlMs != null ? opts.ttlMs : 15000;
    this.server = null;
    this.sessions = new Map(); // sid -> {id, name, lastSeen}
    this.waiters = [];         // {res, since, timer}
    this.log = [];             // события с seq
    this.seq = 0;
    this.started = false;
    this.gcTimer = null;
  }

  start() {
    return new Promise((resolve, reject) => {
      this.server = http.createServer((req, res) => this._onRequest(req, res));
      this.server.on('error', reject);
      this.server.listen(this.port, '0.0.0.0', () => {
        this.port = this.server.address().port;
        const gcEvery = Math.max(250, Math.min(4000, Math.floor(this.ttlMs / 2)));
        this.gcTimer = setInterval(() => this._gc(), gcEvery);
        if (this.gcTimer.unref) this.gcTimer.unref();
        const ip = lanAddress();
        let code;
        try {
          code = encodeCode(ip, this.port);
        } catch (e) {
          this.stop();
          reject(e);
          return;
        }
        resolve({ ip, port: this.port, code });
      });
    });
  }

  stop() {
    if (this.gcTimer) clearInterval(this.gcTimer);
    this.gcTimer = null;
    for (const w of this.waiters) {
      clearTimeout(w.timer);
      try { w.res.end(JSON.stringify({ ok: true, events: [], seq: this.seq })); } catch (e) { /* ignore */ }
    }
    this.waiters = [];
    if (this.server) {
      try { this.server.close(); } catch (e) { /* ignore */ }
      try { this.server.closeAllConnections && this.server.closeAllConnections(); } catch (e) { /* ignore */ }
      this.server = null;
    }
    this.sessions.clear();
  }

  _json(res, obj, status = 200) {
    const body = JSON.stringify(obj);
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store, no-cache, must-revalidate',
      'Access-Control-Allow-Origin': '*'
    });
    res.end(body);
  }

  _onRequest(req, res) {
    let url;
    try {
      url = new URL(req.url, 'http://localhost');
    } catch (e) {
      this._json(res, { ok: false, err: 'bad request' }, 400);
      return;
    }
    if (req.method === 'OPTIONS') {
      res.writeHead(204, {
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Allow-Methods': 'GET, OPTIONS',
        'Access-Control-Allow-Headers': '*'
      });
      res.end();
      return;
    }
    const op = url.searchParams.get('op') || '';
    try {
      if (op === 'ping') return this._json(res, { ok: true, v: PROTO });
      if (op === 'join') return this._opJoin(url, res);
      if (op === 'send') return this._opSend(url, res);
      if (op === 'poll') return this._opPoll(url, res);
      if (op === 'bye') return this._opBye(url, res);
      this._json(res, { ok: false, err: 'unknown op' }, 400);
    } catch (e) {
      this._json(res, { ok: false, err: (e && e.message) || 'error' }, 500);
    }
  }

  _roster() {
    return [...this.sessions.values()].map((s) => ({ id: s.id, name: s.name, skin: s.skin || null }));
  }

  _opJoin(url, res) {
    if (this.started) {
      return this._json(res, { ok: false, err: 'Комната уже играет — подключиться нельзя' }, 409);
    }
    if (this.sessions.size >= MAX_PLAYERS) {
      return this._json(res, { ok: false, err: 'Комната заполнена (макс. ' + MAX_PLAYERS + ')' }, 409);
    }
    let name = url.searchParams.get('name') || 'Игрок';
    name = String(name).replace(/[<>&"']/g, '').slice(0, 16) || 'Игрок';
    let skin = null;
    const skm = /^([a-z0-9]+)\.([01])\.([01])$/.exec(String(url.searchParams.get('sk') || ''));
    if (skm && SKIN_KEYS.includes(skm[1])) skin = { key: skm[1], mask: +skm[2], suit: +skm[3] };
    const sid = randomId();
    const id = sid;
    this.sessions.set(sid, { id, name, skin, lastSeen: Date.now() });
    this._broadcast({ t: 'join', id, name, players: this._roster() });
    return this._json(res, {
      ok: true,
      sid,
      id,
      name,
      players: this._roster(),
      seq: this.seq,
      started: this.started
    });
  }

  _session(url) {
    const sid = url.searchParams.get('sid') || '';
    const s = this.sessions.get(sid);
    if (!s) throw new Error('Сессия не найдена — переподключитесь');
    s.lastSeen = Date.now();
    return s;
  }

  _opSend(url, res) {
    const s = this._session(url);
    const d = url.searchParams.get('d') || '';
    if (d.length > MAX_MSG_BYTES) return this._json(res, { ok: false, err: 'слишком большое сообщение' }, 413);
    let msg;
    try {
      msg = JSON.parse(d);
    } catch (e) {
      return this._json(res, { ok: false, err: 'некорректный JSON' }, 400);
    }
    if (!msg || typeof msg !== 'object' || typeof msg.t !== 'string') {
      return this._json(res, { ok: false, err: 'нет типа сообщения' }, 400);
    }
    // Лобби закрывается стартом: событие start помечает комнату играющей.
    if (msg.t === 'start') this.started = true;
    this._broadcast({ ...msg, id: s.id, from: s.name });
    return this._json(res, { ok: true, seq: this.seq });
  }

  _opPoll(url, res) {
    const s = this._session(url);
    const since = Number(url.searchParams.get('since') || 0) || 0;
    let wait = Number(url.searchParams.get('wait') || 0) || 0;
    wait = Math.min(Math.max(wait, 0), 10000);
    const events = this.log.filter((e) => e.seq > since);
    if (events.length > 0 || wait === 0) {
      return this._json(res, { ok: true, events, seq: this.seq });
    }
    // Long-poll: держим ответ до появления событий или таймаута.
    const waiter = { res, since, timer: null };
    waiter.timer = setTimeout(() => {
      const i = this.waiters.indexOf(waiter);
      if (i >= 0) this.waiters.splice(i, 1);
      try { this._json(res, { ok: true, events: [], seq: this.seq }); } catch (e) { /* ignore */ }
    }, wait);
    this.waiters.push(waiter);
  }

  _opBye(url, res) {
    const sid = url.searchParams.get('sid') || '';
    if (this.sessions.has(sid)) {
      const s = this.sessions.get(sid);
      this.sessions.delete(sid);
      this._broadcast({ t: 'bye', id: s.id });
    }
    return this._json(res, { ok: true });
  }

  _broadcast(event) {
    event.seq = ++this.seq;
    this.log.push(event);
    if (this.log.length > 256) this.log.splice(0, this.log.length - 256);
    const waiting = this.waiters;
    this.waiters = [];
    for (const w of waiting) {
      clearTimeout(w.timer);
      const events = this.log.filter((e) => e.seq > w.since);
      try { this._json(w.res, { ok: true, events, seq: this.seq }); } catch (e) { /* ignore */ }
    }
  }

  _gc() {
    const now = Date.now();
    for (const [sid, s] of this.sessions) {
      if (now - s.lastSeen > this.ttlMs) {
        this.sessions.delete(sid);
        this._broadcast({ t: 'bye', id: s.id, reason: 'timeout' });
      }
    }
  }
}

// ---------------------------------------------------------------------------
// Клиент: подключение к хосту по адресу (из кода комнаты)
// ---------------------------------------------------------------------------

function httpGet({ ip, port, params, timeoutMs = 5000 }) {
  return new Promise((resolve, reject) => {
    const qs = new URLSearchParams(params).toString();
    const req = http.get(
      { host: ip, port, path: '/mp?' + qs, timeout: timeoutMs },
      (res) => {
        let body = '';
        res.setEncoding('utf8');
        res.on('data', (c) => { body += c; });
        res.on('end', () => {
          try {
            const obj = JSON.parse(body);
            if (obj && obj.ok === false) {
              const err = new Error(obj.err || 'Ошибка сервера');
              err.serverError = true;
              reject(err);
            } else {
              resolve(obj);
            }
          } catch (e) {
            reject(new Error('Сервер вернул некорректный ответ'));
          }
        });
      }
    );
    req.on('timeout', () => {
      req.destroy(new Error('Таймаут подключения к хосту'));
    });
    req.on('error', (e) => {
      reject(e);
    });
  });
}

class Client {
  constructor() {
    this.ip = null;
    this.port = null;
    this.sid = null;
    this.id = null;
    this.since = 0;
    this.polling = false;
    this.closed = false;
    this.consecutiveErrors = 0;
    this.lastStatus = null;
    this.onEvent = null;   // (event) => void
    this.onStatus = null;  // (status) => void  status: 'connected'|'lost'|'closed'
  }

  _setStatus(status) {
    if (this.lastStatus === status) return;
    this.lastStatus = status;
    if (this.onStatus) this.onStatus(status);
  }

  connect({ ip, port, name, sk = '', timeoutMs = 4000 }) {
    this.ip = ip;
    this.port = Number(port);
    this.closed = false;
    return httpGet({
      ip: this.ip,
      port: this.port,
      params: { op: 'join', name: name || 'Игрок', sk: sk || '' },
      timeoutMs
    }).then((r) => {
      this.sid = r.sid;
      this.id = r.id;
      this.since = r.seq || 0;
      this.consecutiveErrors = 0;
      return r;
    });
  }

  send(obj) {
    if (!this.sid || this.closed) return Promise.resolve(null);
    return httpGet({
      ip: this.ip,
      port: this.port,
      params: { op: 'send', sid: this.sid, d: JSON.stringify(obj) },
      timeoutMs: 3000
    }).catch(() => null); // состояние шлём периодически — потеря не критична
  }

  async pollOnce(waitMs = 4000) {
    const r = await httpGet({
      ip: this.ip,
      port: this.port,
      params: { op: 'poll', sid: this.sid, since: String(this.since), wait: String(waitMs) },
      timeoutMs: waitMs + 4000
    });
    this.since = r.seq || this.since;
    this.consecutiveErrors = 0;
    this._setStatus('connected');
    for (const ev of r.events || []) {
      if (this.onEvent) this.onEvent(ev);
    }
    return r;
  }

  startPolling() {
    if (this.polling) return;
    this.polling = true;
    const loop = async () => {
      while (!this.closed) {
        try {
          await this.pollOnce(4000);
        } catch (e) {
          if (this.closed) break;
          this.consecutiveErrors++;
          if (this.consecutiveErrors === 1) this._setStatus('lost');
          if (this.consecutiveErrors >= 4) {
            // Связь потеряна окончательно — сообщаем игре.
            if (this.onEvent) {
              this.onEvent({ t: 'net_error', err: 'Связь с хостом потеряна' });
            }
            this._setStatus('lost');
            break;
          }
          await new Promise((r) => setTimeout(r, 700));
        }
      }
      this.polling = false;
    };
    loop();
  }

  close() {
    if (this.closed) return;
    this.closed = true;
    if (this.sid) {
      httpGet({
        ip: this.ip,
        port: this.port,
        params: { op: 'bye', sid: this.sid },
        timeoutMs: 2000
      }).catch(() => null);
    }
    this.sid = null;
    this._setStatus('closed');
  }
}

module.exports = {
  DEFAULT_PORT,
  encodeCode,
  decodeCode,
  lanAddress,
  Host,
  Client,
  httpGet
};
