// Обновление игры для десктоп-сборки (exe) — зеркало Android UpdateManager.kt:
//   1. прямое скачивание index.html с raw.githubusercontent.com,
//      заголовок Cache-Control: no-cache, таймауты 20с/60с, 3 попытки
//      с задержкой 1000мс * номер попытки;
//   2. sanity-проверка, что это действительно игровая страница;
//   3. SHA-256 записанного файла должен совпасть с скачанными байтами
//      (проверка ДО замены рабочей копии);
//   4. если SHA-256 совпадает с текущим файлом — обновлять нечего;
//   5. иначе атомарная замена (rename) рабочей копии.
// version.json не используется. Модуль чистый Node (без electron) — тестируем.
'use strict';

const crypto = require('crypto');
const fs = require('fs');
const https = require('https');
const { URL } = require('url');

const GAME_INDEX_URL =
  'https://raw.githubusercontent.com/Nort8985/Experiments/main/index.html';
const CONNECT_TIMEOUT_MS = 20000;
const READ_TIMEOUT_MS = 60000;
const MAX_RETRIES = 3;
const RETRY_BASE_DELAY_MS = 1000;
// Как в UpdateManager.kt: Regex("game-version[^>]*>v([0-9][^<]*)<")
const VERSION_BADGE = /game-version[^>]*>v([0-9][^<]*)</;

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function sha256(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex');
}

function sha256File(file) {
  return sha256(fs.readFileSync(file));
}

function parseVersion(html) {
  const m = VERSION_BADGE.exec(html);
  return m ? m[1] : null;
}

/** Отклоняет не-игровые ответы (каптив-порталы, страницы ошибок). */
function looksLikeGame(html) {
  return /<html/i.test(html) && VERSION_BADGE.test(html);
}

/** "1.1.9" < "1.1.13" — числовое сравнение, не строковое. */
function compareVersions(a, b) {
  const pa = String(a).split('.').map((n) => parseInt(n, 10) || 0);
  const pb = String(b).split('.').map((n) => parseInt(n, 10) || 0);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] || 0) - (pb[i] || 0);
    if (d) return d > 0 ? 1 : -1;
  }
  return 0;
}

/**
 * Выбор загружаемой копии игры: обновлённая (userData) побеждает bundled,
 * если её версия >= bundled; устаревшая или битая копия удаляется.
 */
function chooseGameFile(bundled, updated) {
  try {
    const st = fs.statSync(updated);
    if (!st.isFile() || st.size < 10000) {
      try { fs.unlinkSync(updated); } catch (e) { /* ignore */ }
      return bundled;
    }
    const uv = parseVersion(fs.readFileSync(updated, 'utf8'));
    if (!uv) {
      try { fs.unlinkSync(updated); } catch (e) { /* ignore */ }
      return bundled;
    }
    let bv = null;
    try { bv = parseVersion(fs.readFileSync(bundled, 'utf8')); } catch (e) { /* ignore */ }
    if (!bv || compareVersions(uv, bv) >= 0) return updated;
    try { fs.unlinkSync(updated); } catch (e) { /* ignore */ }
    return bundled;
  } catch (e) {
    return bundled; // обновлённой копии нет
  }
}

/** Ошибка -> человекочитаемая причина, как describeError() в Kotlin. */
function describeError(err) {
  if (!err) return 'Неизвестная ошибка';
  if (typeof err === 'string') return err;
  const code = err.code || '';
  if (code === 'ENOTFOUND' || code === 'EAI_AGAIN') {
    return 'Не удалось подключиться к raw.githubusercontent.com — проверьте доступ в интернет';
  }
  if (code === 'ETIMEDOUT' || err.isTimeout) {
    return 'Таймаут: сервер не ответил вовремя';
  }
  if (
    code === 'ERR_TLS_CERT_ALTNAME_INVALID' ||
    code === 'UNABLE_TO_VERIFY_LEAF_SIGNATURE' ||
    code === 'DEPTH_ZERO_SELF_SIGNED_CERT' ||
    code === 'CERT_HAS_EXPIRED' ||
    code.startsWith('ERR_SSL_')
  ) {
    return `Ошибка защищённого соединения (TLS): ${err.message || 'сертификат'}`;
  }
  if (code === 'ECONNREFUSED') {
    return `Не удалось подключиться к серверу: ${err.message || 'соединение отклонено'}`;
  }
  if (err.isHttp) return err.message; // "HTTP 404" и т.п.
  if (err.isUpdater) return err.message; // наши сообщения выше по стеку
  return `Ошибка сети: ${err.message || code || 'неизвестно'}`;
}

/** Одна попытка скачивания. Возвращает { buf, sha }. */
function downloadOnce(url, opts) {
  const connectTimeoutMs = opts.connectTimeoutMs;
  const readTimeoutMs = opts.readTimeoutMs;
  return new Promise((resolve, reject) => {
    let settled = false;
    const fail = (e) => {
      if (!settled) {
        settled = true;
        reject(e);
      }
    };
    let parsed;
    try {
      parsed = new URL(url);
    } catch (e) {
      fail(e);
      return;
    }
    const req = https.get(
      parsed,
      {
        headers: {
          'Cache-Control': 'no-cache',
          'User-Agent': 'SpiderSwing-Updater'
        }
      },
      (res) => {
        const status = res.statusCode || 0;
        if (status >= 300 && status < 400 && res.headers.location) {
          res.resume();
          if (opts.redirectsLeft <= 0) {
            fail(Object.assign(new Error('HTTP ' + status), { isHttp: true }));
            return;
          }
          const next = new URL(res.headers.location, parsed).toString();
          downloadOnce(next, { ...opts, redirectsLeft: opts.redirectsLeft - 1 }).then(
            resolve,
            fail
          );
          return;
        }
        if (status !== 200) {
          res.resume();
          fail(Object.assign(new Error('HTTP ' + status), { isHttp: true }));
          return;
        }
        const chunks = [];
        const hash = crypto.createHash('sha256');
        res.on('data', (c) => {
          chunks.push(c);
          hash.update(c);
        });
        res.on('end', () => {
          if (!settled) {
            settled = true;
            resolve({ buf: Buffer.concat(chunks), sha: hash.digest('hex') });
          }
        });
        res.on('error', fail);
      }
    );
    req.on('error', fail);
    req.setTimeout(connectTimeoutMs, () => {
      const e = Object.assign(new Error('Таймаут соединения'), { isTimeout: true });
      req.destroy(e);
    });
    const totalTimer = setTimeout(() => {
      const e = Object.assign(new Error('Таймаут чтения'), { isTimeout: true });
      req.destroy(e);
    }, readTimeoutMs);
    req.on('close', () => clearTimeout(totalTimer));
  });
}

/**
 * Скачивание с ретраями (MAX_RETRIES, задержка delay * номер попытки).
 * При исчерпании попыток бросает ошибку с реальной причиной и счётчиком —
 * как в UpdateManager.kt: describeError + " (попыток: N)".
 */
async function downloadGame(url, opts) {
  const o = {
    retries: (opts && opts.retries) || MAX_RETRIES,
    delayMs: (opts && opts.delayMs) || RETRY_BASE_DELAY_MS,
    connectTimeoutMs: (opts && opts.connectTimeoutMs) || CONNECT_TIMEOUT_MS,
    readTimeoutMs: (opts && opts.readTimeoutMs) || READ_TIMEOUT_MS,
    redirectsLeft:5
  };
  const target = url || GAME_INDEX_URL;
  let lastErr = null;
  for (let attempt = 1; attempt <= o.retries; attempt++) {
    try {
      return await downloadOnce(target, o);
    } catch (e) {
      lastErr = e;
      if (attempt < o.retries) await sleep(o.delayMs * attempt);
    }
  }
  throw new Error(describeError(lastErr) + ' (попыток: ' + o.retries + ')');
}

module.exports = {
  GAME_INDEX_URL,
  MAX_RETRIES,
  CONNECT_TIMEOUT_MS,
  READ_TIMEOUT_MS,
  RETRY_BASE_DELAY_MS,
  sleep,
  sha256,
  sha256File,
  parseVersion,
  looksLikeGame,
  compareVersions,
  chooseGameFile,
  describeError,
  downloadGame
};
