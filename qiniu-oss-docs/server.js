'use strict';

const http = require('http');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const HOST = '0.0.0.0';
const PORT = Number(process.env.PORT || 8000);
const INDEX_HTML = path.join(__dirname, 'index.html');

// ---------------------------------------------------------------------------
// Configuration: env keys are the default; UI can override in memory only.
// ---------------------------------------------------------------------------
const hasEnvKeys = Boolean(process.env.QINIU_ACCESS_KEY && process.env.QINIU_SECRET_KEY);
const cfg = {
  ak: process.env.QINIU_ACCESS_KEY || '',
  sk: process.env.QINIU_SECRET_KEY || '',
  scheme: process.env.QINIU_SCHEME || 'http',
};

const domainCache = new Map(); // bucket -> { domains: string[], ts: number }
const DOMAIN_TTL = 10 * 60 * 1000;

// ---------------------------------------------------------------------------
// Qiniu helpers
// ---------------------------------------------------------------------------
function urlsafeB64(buf) {
  return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_');
}

function signRequest(sk, pathWithQuery, body) {
  const signingStr = pathWithQuery + '\n' + (body || '');
  const sign = urlsafeB64(crypto.createHmac('sha1', sk).update(signingStr).digest());
  return sign;
}

function qboxAuth(pathWithQuery, body) {
  return 'QBox ' + cfg.ak + ':' + signRequest(cfg.sk, pathWithQuery, body);
}

async function qiniuApi(host, pathWithQuery, { method = 'GET', body = '' } = {}) {
  if (!cfg.ak || !cfg.sk) throw new Error('未配置七牛云 AccessKey / SecretKey');
  const res = await fetch('https://' + host + pathWithQuery, {
    method,
    headers: {
      Authorization: qboxAuth(pathWithQuery, body),
      'Content-Type': 'application/x-www-form-urlencoded',
      'User-Agent': 'qiniu-oss-docs/1.0',
    },
    body: method === 'POST' ? body : undefined,
  });
  const text = await res.text();
  let data = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch (_) {
    data = text;
  }
  if (!res.ok) {
    const msg = data && typeof data === 'object' ? (data.error || JSON.stringify(data)) : String(text || res.status);
    throw new Error('七牛云接口错误 (' + res.status + '): ' + msg);
  }
  return data;
}

function listBuckets() {
  return qiniuApi('uc.qiniuapi.com', '/buckets');
}

async function listDomains(bucket) {
  const cached = domainCache.get(bucket);
  if (cached && Date.now() - cached.ts < DOMAIN_TTL && cached.domains.length) {
    return cached.domains;
  }
  const pathWithQuery = '/v2/domains?tbl=' + encodeURIComponent(bucket);
  const domains = await qiniuApi('uc.qiniuapi.com', pathWithQuery);
  const list = Array.isArray(domains) ? domains : [];
  domainCache.set(bucket, { domains: list, ts: Date.now() });
  return list;
}

function listFiles(bucket, { marker = '', prefix = '', limit = 50 } = {}) {
  const params = new URLSearchParams();
  params.set('bucket', bucket);
  params.set('limit', String(Math.min(Math.max(Number(limit) || 50, 1), 200)));
  if (prefix) params.set('prefix', prefix);
  if (marker) params.set('marker', marker);
  const pathWithQuery = '/list?' + params.toString();
  return qiniuApi('rsf.qiniuapi.com', pathWithQuery, { method: 'POST' });
}

function encodeKeyPath(key) {
  return '/' + String(key).split('/').map(encodeURIComponent).join('/');
}

async function buildSignedDownloadUrl(bucket, key, scheme) {
  const domains = await listDomains(bucket);
  const host = domains[0];
  if (!host) throw new Error('该空间没有绑定的外链域名');
  const p = encodeKeyPath(key);
  const deadline = Math.floor(Date.now() / 1000) + 3600;
  // Qiniu signs the full URL including scheme and host for private downloads,
  // with NO trailing newline (unlike management API tokens).
  const signingStr = scheme + '://' + host + p + '?e=' + deadline;
  const sign = urlsafeB64(crypto.createHmac('sha1', cfg.sk).update(signingStr).digest());
  const token = cfg.ak + ':' + sign;
  const fileName = String(key).split('/').pop();
  return scheme + '://' + host + p
    + '?e=' + deadline
    + '&token=' + token
    + '&attname=' + encodeURIComponent(fileName);
}

// ---------------------------------------------------------------------------
// HTTP helpers
// ---------------------------------------------------------------------------
function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => {
      size += c.length;
      if (size > 1024 * 1024) {
        reject(new Error('请求体过大'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

async function handleApi(req, res, pathname, searchParams) {
  try {
    if (pathname === '/api/status') {
      return sendJson(res, 200, {
        configured: Boolean(cfg.ak && cfg.sk),
        fromEnv: hasEnvKeys,
        scheme: cfg.scheme,
      });
    }

    if (pathname === '/api/config') {
      if (req.method !== 'POST') return sendJson(res, 405, { error: '方法不支持' });
      const body = JSON.parse((await readBody(req)) || '{}');
      const ak = String(body.ak || '').trim();
      const sk = String(body.sk || '').trim();
      const scheme = body.scheme === 'http' ? 'http' : 'https';
      if (!ak || !sk) return sendJson(res, 400, { error: 'AccessKey 和 SecretKey 不能为空' });
      cfg.ak = ak;
      cfg.sk = sk;
      cfg.scheme = scheme;
      domainCache.clear();
      // Verify the credentials by listing buckets.
      const buckets = await listBuckets();
      return sendJson(res, 200, { ok: true, buckets });
    }

    if (pathname === '/api/buckets') {
      const buckets = await listBuckets();
      return sendJson(res, 200, { buckets });
    }

    if (pathname === '/api/files') {
      const bucket = searchParams.get('bucket') || '';
      if (!bucket) return sendJson(res, 400, { error: '缺少 bucket 参数' });
      const data = await listFiles(bucket, {
        marker: searchParams.get('marker') || '',
        prefix: searchParams.get('prefix') || '',
        limit: searchParams.get('limit') || 50,
      });
      const items = (data && data.items ? data.items : []).map((it) => ({
        key: it.key,
        fsize: it.fsize || 0,
        mimeType: it.mimeType || '',
        putTimeMs: it.putTime ? Math.floor(it.putTime / 10000) : null,
      }));
      return sendJson(res, 200, { items, marker: data && data.marker ? data.marker : '', hasMore: Boolean(data && data.marker) });
    }

    if (pathname === '/api/download') {
      const bucket = searchParams.get('bucket') || '';
      const key = searchParams.get('key') || '';
      if (!bucket || !key) return sendJson(res, 400, { error: '缺少 bucket 或 key 参数' });
      const url = await buildSignedDownloadUrl(bucket, key, cfg.scheme);
      res.writeHead(302, { Location: url, 'Cache-Control': 'no-store' });
      return res.end();
    }

    return sendJson(res, 404, { error: '接口不存在' });
  } catch (err) {
    return sendJson(res, 500, { error: err && err.message ? err.message : String(err) });
  }
}

const server = http.createServer((req, res) => {
  const parsed = new URL(req.url, 'http://localhost');
  const pathname = parsed.pathname;

  if (pathname.startsWith('/api/')) {
    handleApi(req, res, pathname, parsed.searchParams);
    return;
  }

  if (pathname === '/' || pathname === '/index.html') {
    fs.readFile(INDEX_HTML, (err, buf) => {
      if (err) {
        sendJson(res, 500, { error: '页面文件缺失' });
        return;
      }
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
      res.end(buf);
    });
    return;
  }

  sendJson(res, 404, { error: 'Not Found' });
});

server.listen(PORT, HOST, () => {
  console.log('qiniu-oss-docs listening on http://' + HOST + ':' + PORT);
});

process.on('unhandledRejection', (err) => {
  console.error('unhandledRejection:', err && err.message ? err.message : err);
});
