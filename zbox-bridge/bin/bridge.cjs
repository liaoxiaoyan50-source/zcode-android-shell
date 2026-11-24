#!/opt/zbox/node/bin/node
// ZBox Bridge v2 — ZCode Protocol (app-server stdio) 客户端 + HTTP/SSE 服务
// WebView(APK) <-> SSE + POST <-> {id,method,params} <-> zbox app-server
'use strict';
const http = require('http');
const crypto = require('crypto');
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');
const readline = require('readline');

const PORT = parseInt(process.env.ZBOX_BRIDGE_PORT || '32123', 10);
const HOST = '127.0.0.1';
const WORKSPACE = process.env.ZBOX_WORKSPACE || '/workspace';
const RUNTIME = process.env.ZBOX_RUNTIME || '/opt/zbox/runtime/zcode.cjs';
const NODE_BIN = process.env.ZBOX_NODE || '/opt/zbox/node/bin/node';
const MODEL = process.env.ZBOX_MODEL || ''; // "providerId/modelId"，可选
const MAX_EVENTS = 800;
// 登录流程最长等待时间（官方 CLI 轮询默认也在这个量级）
const LOGIN_TIMEOUT_MS = 10 * 60 * 1000;

const state = {
  proc: null, rl: null, ready: false, nextId: 1,
  pending: new Map(),            // id -> {resolve, reject, timer}
  sessions: new Map(),           // sessionId -> {model, mode}
  currentSession: null,
  subscribed: new Set(),         // 已建立 session/subscribe 的会话
  authCache: null,               // {at, value} 授权探测结果缓存
  running: false,
  loginChild: null, loginTimer: null, authed: false,
  events: [], clients: new Set(), seq: 0,
  history: [],                   // {role, text}
};

function pushEvent(event) {
  state.seq += 1;
  const e = { seq: state.seq, event };
  state.events.push(e);
  if (state.events.length > MAX_EVENTS) state.events.shift();
  for (const res of state.clients) { try { res.write(`data: ${JSON.stringify(e)}\n\n`); } catch (_) {} }
}

// ---------- ZCode Protocol (app-server stdio) ----------

function procStart() {
  if (state.proc) return;
  state.proc = spawn(NODE_BIN, [RUNTIME, 'app-server'], {
    cwd: WORKSPACE,
    env: process.env,
    stdio: ['pipe', 'pipe', 'pipe'],
  });
  state.proc.on('exit', (code) => {
    pushEvent({ src: 'bridge', phase: 'server_exit', code });
    state.proc = null; state.ready = false;
    // 关键：agent 进程退出（登录成功 kill 重启 / 崩溃重启）后，旧会话在新进程里
    // 已不存在。不清理的话 ensureSession 会继续返回 stale sessionId，
    // 之后所有 /send 都 500，直到重启 App（登录后发消息必失败的根因之一）。
    state.currentSession = null;
    state.subscribed.clear();
    // 自动重启
    setTimeout(procStart, 1500);
  });
  state.rl = readline.createInterface({ input: state.proc.stdout });
  state.rl.on('line', (line) => {
    const t = line.trim(); if (!t) return;
    let m; try { m = JSON.parse(t); } catch (_) { return; }
    if (m.id !== undefined && (m.result !== undefined || m.error !== undefined)) {
      const p = state.pending.get(m.id);
      if (p) {
        state.pending.delete(m.id);
        clearTimeout(p.timer);
        if (m.error) p.reject(Object.assign(new Error(m.error.message || 'protocol error'), { code: m.error.code, data: m.error.data }));
        else p.resolve(m.result);
      }
      return;
    }
    if (m.method === 'session/event') {
      const ev = m.params || {};
      handleSessionEvent(ev);
      return;
    }
    // 服务端 → 客户端请求。
    // 注意：session/requestRuntimePreferences 是**必须应答**的协议请求，服务端会等待
    // 客户端回包；一律回 -32601 会让 session/create 在 15s 后抛
    // "Client request timed out"，进而使 startTurn 永久卡在 running。
    if (m.method !== undefined && m.id !== undefined && m.result === undefined && m.error === undefined) {
      respondToServerRequest(m);
      return;
    }
    // 其他通知（startup/* 等）忽略
  });
  state.proc.stderr.on('data', (d) => {
    const s = String(d);
    if (s.trim()) pushEvent({ src: 'server_stderr', detail: s.slice(0, 300) });
  });
}

// 服务端 → 客户端请求的应答。
// runtimePreferences 的 schema 里绝大多数字段带 .default()，只有少数是必填，
// 所以这里给出「最小合法对象」，其余交给服务端默认值。
function respondToServerRequest(m) {
  let payload;
  switch (m.method) {
    case 'session/requestRuntimePreferences':
      payload = { nativeSearchEnhancementsEnabled: true };
      break;
    case 'interaction/requestPermission':
      // 手机壳没有交互式授权 UI，一律拒绝（安全默认），事件推给前端展示。
      pushEvent({ src: 'bridge', phase: 'permission', detail: 'permission request denied (no UI)' });
      payload = { decision: 'deny' };
      break;
    case 'interaction/requestUserInput':
      payload = { cancelled: true };
      break;
    case 'interaction/requestCredentialCipher':
    case 'interaction/requestProviderRuntimeHeaders':
    case 'interaction/requestOfficialMcpAuthHeaders':
      // 这些是给「桌面端有凭据存储」的场景用的；手机壳不提供，回空对象让服务端走降级。
      payload = {};
      break;
    default:
      // 未知请求：仍然回 -32601，但这条路径已不再是 runtimePreferences 的必经之路。
      try {
        state.proc.stdin.write(JSON.stringify({
          id: m.id,
          error: { code: -32601, message: 'method not implemented: ' + m.method },
        }) + '\n');
      } catch (_) {}
      return;
  }
  try {
    state.proc.stdin.write(JSON.stringify({ id: m.id, result: payload }) + '\n');
  } catch (_) {}
}

function rpc(method, params, timeoutMs = 120000) {
  if (!state.proc) procStart();
  const id = state.nextId++;
  const msg = JSON.stringify({ id, method, params }) + '\n';
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      state.pending.delete(id);
      reject(new Error('timeout: ' + method));
    }, timeoutMs);
    state.pending.set(id, { resolve, reject, timer });
    try { state.proc.stdin.write(msg); } catch (e) { clearTimeout(timer); state.pending.delete(id); reject(e); }
  });
}

function handleSessionEvent(ev) {
  const type = ev.type || '';
  // 归一化为 UI 事件
  const p = ev.payload || {};
  if (type === 'session.titleUpdated') pushEvent({ src: 'session', phase: 'title', title: (p.title || '').slice(0, 80) });
  else if (type === 'turn.started') { state.running = true; pushEvent({ src: 'session', phase: 'thinking', model: modelOf(ev) }); }
  else if (type === 'turn.completed') { state.running = false; pushEvent({ src: 'session', phase: 'done' }); }
  else if (type === 'turn.failed') {
    state.running = false;
    const err = p.error || {};
    // 官方 turn.failed 的 error 带 code/message/detail，例如
    // {code:"CONFIGURATION_ERROR", message:"Select a model before continuing"}
    // 原实现只透传 message/detail，丢掉 code，用户无法区分「没选模型」和「网络失败」。
    pushEvent({
      src: 'session',
      phase: 'failed',
      code: (err.code || '').slice(0, 60),
      error: (err.message || '').slice(0, 300),
      detail: (err.detail || err.underlyingErrorMessage || '').slice(0, 400),
      retryable: !!(err.attribution && err.attribution.retryable),
    });
  }
  else if (/message|text|delta/i.test(type)) pushEvent({ src: 'session', kind: 'text', text: JSON.stringify(p).slice(0, 4000), type });
  else if (/tool/i.test(type)) pushEvent({ src: 'session', kind: 'tool', type, detail: JSON.stringify(p).slice(0, 1200) });
  else if (type === 'permission.requested' || /permission/i.test(type)) pushEvent({ src: 'session', phase: 'permission', type, detail: JSON.stringify(p).slice(0, 800) });
}

function modelOf(ev) {
  try {
    const ms = ev.payload && ev.payload.intent && ev.payload.intent.modelSelection;
    return ms ? `${ms.providerId}/${ms.modelId}` : '';
  } catch (_) { return ''; }
}

async function ensureSession() {
  if (state.currentSession) return state.currentSession;
  const params = { workspace: { workspacePath: WORKSPACE, workspaceKey: WORKSPACE } };
  if (MODEL) {
    const i = MODEL.indexOf('/');
    params.model = { providerId: MODEL.slice(0, i), modelId: MODEL.slice(i + 1) };
  }
  try {
    const r = await rpc('session/create', params);
    state.currentSession = r.session ? r.session.sessionId : (r.sessionId || null);
  } catch (e) {
    // 别把失败结果缓存成 currentSession，否则后续每一轮都会拿一个无效 id 继续失败。
    state.currentSession = null;
    throw e;
  }
  pushEvent({ src: 'bridge', phase: 'session_created', sessionId: state.currentSession, model: MODEL });
  await subscribeSession(state.currentSession);
  return state.currentSession;
}

// 与官方 zserver 对齐：app-server **不会**主动推送 session/event，
// 必须先调用 session/subscribe 建立订阅（deliveryKind 取值见官方
// zcodeDeliveryKindSchema：desktop-continuous | web-remote-replayable）。
// 缺少这一步时 turn.started / turn.completed / turn.failed 全部收不到，
// UI 永远停在「思考中」，也永远看不到助手回复。
async function subscribeSession(sessionId) {
  if (!sessionId || state.subscribed.has(sessionId)) return;
  try {
    await rpc('session/subscribe', {
      sessionId,
      deliveryKind: 'desktop-continuous',
      includeSnapshot: true,
    }, 20000);
    state.subscribed.add(sessionId);
    pushEvent({ src: 'bridge', phase: 'subscribed', sessionId });
  } catch (e) {
    // 订阅失败不阻断发送，但必须让用户看见，否则又是静默降级
    pushEvent({
      src: 'bridge',
      phase: 'subscribe_failed',
      detail: String(e && e.message || e).slice(0, 200),
    });
  }
}

async function startTurn(prompt) {
  if (state.running) throw new Error('turn in progress');
  const sid = await ensureSession();
  state.running = true;
  pushEvent({ src: 'bridge', phase: 'spawn', prompt: prompt.slice(0, 200) });
  state.history.push({ role: 'user', text: prompt });
  try {
    // session/send 的回包语义是「受理回执」而不是「turn 完成」；turn 是否结束
    // 由 session/event（turn.completed/failed）驱动。但 runtime 在部分路径上
    // 会等整轮处理完才回包（实测有超过 120s 的长 turn），默认 120s 超时会把
    // 「还在跑的 turn」误判成失败提前解锁。放宽到 30 分钟，超时视为真正卡死。
    return await rpc('session/send', { sessionId: sid, inputId: 'in_' + Date.now(), content: prompt }, 30 * 60 * 1000);
  } catch (e) {
    // 关键：rpc 失败/超时后必须把 running 复位，否则 UI 永远停在「思考中」，
    // 且后续所有 /send 都会被 'turn in progress' 拒绝，直到进程重启。
    state.running = false;
    state.history.pop();
    pushEvent({
      src: 'bridge',
      phase: 'error',
      detail: 'send failed: ' + String(e && e.message || e).slice(0, 300),
    });
    throw e;
  }
}

// ---------- HTTP/SSE ----------

// 访问控制，对齐官方 zserver 的思路（官方对 /ws*、/api/* 校验 token）。
// 本服务只监听 127.0.0.1，但浏览器里的任意网页仍可跨域向本机发请求
// （DNS rebinding / 恶意页面），而 /send 能让 agent 在 root chroot 里执行命令。
// 因此：
//   1) CORS 不再回通配 *，只允许本地来源；
//   2) 有副作用的接口要求 token（启动时由 App 生成、经环境注入，并同步进
//      WebView 加载 URL 的 ?token=）；/token 免鉴权端点已移除——原先任何
//      带 INTERNET 权限的本机 App 都能 GET /token 拿到常量 token 驱动 root agent。
const LOCAL_ORIGIN_RE = /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?$/;
const BRIDGE_TOKEN = process.env.ZBOX_BRIDGE_TOKEN || crypto.randomBytes(16).toString('hex');
// 兜底：环境变量缺失或为空时，上面会生成随机 token（不对外暴露），
// 此时 App 侧拿不到它 → WebView 无法鉴权 → UI 会白屏而不是「无鉴权可用」。
// 这是刻意的失败模式：宁可 UI 起不来，也不留一个空 token 可通过的本地服务。
if (!BRIDGE_TOKEN) {
  console.error('[bridge] FATAL: BRIDGE_TOKEN 为空，拒绝以无鉴权状态启动');
  process.exit(1);
}
// 只读且无副作用，允许免 token（前端每 3s 轮询，避免其被 CORS 预检拖慢）
const PUBLIC_PATHS = new Set(['/status', '/auth']);

function readBody(req) {
  return new Promise((resolve) => {
    let b = '';
    req.on('data', (c) => { b += c; if (b.length > 1e6) req.destroy(); });
    req.on('end', () => { try { resolve(JSON.parse(b || '{}')); } catch (_) { resolve({}); } });
  });
}

function originAllowed(origin) {
  // 无 Origin 头：同源/非浏览器客户端（curl、WebView file://），放行
  if (!origin) return true;
  // Origin:"null" 来自 file:// 或沙箱页面——本机任意恶意 App 都能构造，
  // 不再放行（合法 UI 由 MainActivity 带 http 来源加载，不会出现 "null"）
  if (origin === 'null') return false;
  return LOCAL_ORIGIN_RE.test(origin);
}

function tokenOk(req, url) {
  if (PUBLIC_PATHS.has(url.pathname)) return true;
  const t = req.headers['x-bridge-token'] || url.searchParams.get('token');
  // 恒定时间比较：普通 === 会在第一个不同字节处提前返回，泄漏前缀匹配长度。
  // bridge 只听 127.0.0.1，但同设备任意 App 也能访问 loopback，理论上可借
  // 时序差异逐字节枚举 token。timingSafeEqual 要求等长入参，长度不同直接判否
  // （长度本身不是秘密：token 固定 32 个 hex 字符）。
  return timingSafeEqual(String(t ?? ''), BRIDGE_TOKEN);
}

// 等长则恒定时间比较；长度不同立即返回 false（不泄漏内容）。
function timingSafeEqual(a, b) {
  const ab = Buffer.from(a, 'utf8');
  const bb = Buffer.from(b, 'utf8');
  if (ab.length !== bb.length) return false;
  return crypto.timingSafeEqual(ab, bb);
}

const server = http.createServer(async (req, res) => {
  const origin = req.headers.origin;
  if (!originAllowed(origin)) {
    res.writeHead(403, { 'Content-Type': 'application/json' });
    return res.end('{"error":"origin not allowed"}');
  }
  if (origin) {
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Vary', 'Origin');
  }
  res.setHeader('Access-Control-Allow-Headers', 'Content-Type, X-Bridge-Token');
  res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
  if (req.method === 'OPTIONS') { res.writeHead(204); return res.end(); }

  const url = new URL(req.url, `http://127.0.0.1:${PORT}`);

  // /token 免鉴权端点已移除：token 由 App 生成、经 zboot 注入本进程环境，
  // 并通过 WebView 加载 URL 的 ?token= 交给自家 UI。

  if (!tokenOk(req, url)) {
    res.writeHead(401, { 'Content-Type': 'application/json' });
    return res.end('{"error":"unauthorized"}');
  }

  if (url.pathname === '/events') {
    res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', Connection: 'keep-alive' });
    for (const e of state.events) { try { res.write(`data: ${JSON.stringify(e)}\n\n`); } catch (_) {} }
    state.clients.add(res);
    req.on('close', () => state.clients.delete(res));
    return;
  }

  if (req.method === 'POST' && url.pathname === '/send') {
    const body = await readBody(req);
    const prompt = (body.prompt || '').trim();
    if (!prompt) { res.writeHead(400); return res.end('{"error":"empty prompt"}'); }
    try {
      await startTurn(prompt);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end('{"ok":true}');
    } catch (e) {
      // 'turn in progress' 是守卫拒绝而非真实失败：此时另一个 turn 正在跑，
      // 无条件复位 running 会把守卫打穿，让第三个 /send 并发进入同一会话。
      if (String(e && e.message) !== 'turn in progress') state.running = false;
      res.writeHead(409);
      return res.end(JSON.stringify({ error: String(e.message || e).slice(0, 300) }));
    }
  }

  if (url.pathname === '/status') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ running: state.running, seq: state.seq, history: state.history, workspace: WORKSPACE, ready: state.ready }));
  }

  if (req.method === 'POST' && url.pathname === '/stop') {
    // 与官方 zserver 对齐：停止成功后必须把会话状态收敛回 idle。
    // 原实现只发 RPC 不碰 state.running，一旦 turn.completed 没到达（事件层漏收），
    // running 就永久为 true，后续所有 /send 都被 'turn in progress' 拒绝。
    try { if (state.currentSession) await rpc('session/stop', { sessionId: state.currentSession }, 8000); } catch (_) {}
    state.running = false;
    pushEvent({ src: 'bridge', phase: 'stopped' });
    res.writeHead(200); return res.end('{"ok":true}');
  }

  if (req.method === 'POST' && url.pathname === '/login') {
    // 先清理已退出的子进程引用：Node 的 ChildProcess 在 exit 后 kill 是无效信号，
    // 但若 exit 回调因任何原因未跑到（例如进程被 kill -9），loginChild 会永久非空，
    // 后续 /login 全部被 409 挡住，而 /cancel 又没有入口 —— 实测出现过双 login 进程。
    if (state.loginChild && state.loginChild.exitCode !== null) {
      state.loginChild = null;
    }
    if (state.loginChild) { res.writeHead(409); return res.end('{"error":"login in progress"}'); }
    const lc = spawn(NODE_BIN, [RUNTIME, 'login', '--no-browser'], { cwd: WORKSPACE, env: process.env, stdio: ['ignore', 'pipe', 'pipe'] });
    state.loginChild = lc;
    // 超时兜底：登录流程最长 10 分钟，超时主动终止，避免进程永久挂着占资源
    const loginTimer = setTimeout(() => {
      pushEvent({ src: 'login', phase: 'timeout' });
      try { lc.kill('SIGTERM'); } catch (_) {}
      setTimeout(() => { try { lc.kill('SIGKILL'); } catch (_) {} }, 3000);
    }, LOGIN_TIMEOUT_MS);
    state.loginTimer = loginTimer;

    let gotUrl = false;
    lc.stdout.on('data', (d) => {
      const m = String(d).match(/https:\/\/[^\s]*(z\.ai|bigmodel)[^\s]*/);
      if (m) { gotUrl = true; pushEvent({ src: 'login', phase: 'url', url: m[0] }); }
    });
    lc.stderr.on('data', (d) => pushEvent({ src: 'login', detail: String(d).slice(0, 300) }));
    lc.on('error', (e) => {
      clearTimeout(loginTimer);
      state.loginChild = null;
      pushEvent({ src: 'login', phase: 'failed', detail: String(e && e.message || e).slice(0, 200) });
    });
    lc.on('exit', (code) => {
      clearTimeout(loginTimer);
      state.loginChild = null;
      state.loginTimer = null;
      // 只有拿到过 URL 才谈得上「登录成功/失败」；否则是启动就挂了
      const phase = code === 0 ? 'success' : (gotUrl ? 'failed' : 'error');
      pushEvent({ src: 'login', phase, code });
      // 登录成功后通知前端刷新授权状态（缓存要失效，否则仍显示 false）
      if (code === 0) {
        state.authCache = null;
        if (state.proc) { try { state.proc.kill(); } catch (_) {} }
      }
    });
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end('{"ok":true,"pending":true}');
  }

  // 取消登录：原实现没有该入口，用户点了登录就只能等超时
  if (req.method === 'POST' && url.pathname === '/login/cancel') {
    if (!state.loginChild) { res.writeHead(200); return res.end('{"ok":true,"pending":false}'); }
    try { state.loginChild.kill('SIGTERM'); } catch (_) {}
    if (state.loginTimer) { clearTimeout(state.loginTimer); state.loginTimer = null; }
    state.loginChild = null;
    pushEvent({ src: 'login', phase: 'cancelled' });
    res.writeHead(200); return res.end('{"ok":true,"pending":false}');
  }

  if (url.pathname === '/auth') {
    // 与官方口径对齐：授权为真的判据是「agent 侧确实存在可用模型」，
    // 而不是「凭据文件存在」。凭据文件存在但解不开/已过期时，旧实现谎报 authed=true，
    // 前端显示绿灯但实际调不通，用户完全看不出问题在哪。
    const status = await probeAuthStatus();
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({
      authed: status.authed,
      loginPending: !!state.loginChild,
      // 供前端区分「没登录」和「登录了但无授权模型」两种失败
      modelsAvailable: status.modelsAvailable,
      credentialsPresent: status.credentialsPresent,
    }));
  }

  if (req.method === 'POST' && url.pathname === '/model') {
    const body = await readBody(req);
    // body.model = "providerId/modelId"
    try {
      const sid = await ensureSession();
      const [providerId, modelId] = (body.model || '').split('/');
      await rpc('session/setModel', { sessionId: sid, model: { providerId, modelId } });
      pushEvent({ src: 'bridge', phase: 'model_set', model: body.model });
      res.writeHead(200); return res.end('{"ok":true}');
    } catch (e) { res.writeHead(500); return res.end(JSON.stringify({ error: String(e.message || e).slice(0, 200) })); }
  }

  res.writeHead(404); res.end('not found');
});

// 崩溃日志写入 ZCODE_LOG_DIR（生产环境）；心跳仅调试用（ZBOX_BRIDGE_HEARTBEAT=1）
const crashLog = path.join(process.env.ZCODE_LOG_DIR || '/root/.zcode/log', 'bridge-crash.log');
process.on('uncaughtException', (e) => { try { fs.appendFileSync(crashLog, 'UNCAUGHT: ' + (e.stack || e) + '\n'); } catch (_) {} process.exit(1); });
process.on('unhandledRejection', (e) => { try { fs.appendFileSync(crashLog, 'REJECTION: ' + (e && (e.stack || e.message || e)) + '\n'); } catch (_) {} });
if (process.env.ZBOX_BRIDGE_HEARTBEAT === '1') {
  setInterval(() => { try { fs.appendFileSync(crashLog, 'HB pid=' + process.pid + '\n'); } catch (_) {} }, 30000);
}

// 与官方 server 对齐的授权探测：向 agent 询问当前可用模型。
// 官方 UI 判断「能否开始对话」用的是模型可用性，不是凭据文件是否存在。
//
// 重要：必须复用 ensureSession，不能另起一个 session/create——
// 否则会与正常发送流程争抢 agent 状态，实测导致 session 创建挂起、seq 卡住。
// 结果缓存 5s，避免前端每 3s 轮询时反复打 RPC。
const AUTH_CACHE_MS = 5000;
async function probeAuthStatus() {
  const credentialsPresent = credentialsFileExists();
  const now = Date.now();
  if (state.authCache && (now - state.authCache.at) < AUTH_CACHE_MS) {
    return { ...state.authCache.value, credentialsPresent };
  }
  let modelsAvailable = 0;
  try {
    const sid = await ensureSession();
    if (sid) {
      const r = await rpc('session/read', { sessionId: sid }, 15000);
      const avail = (r && r.model && Array.isArray(r.model.available)) ? r.model.available : [];
      modelsAvailable = avail.length;
    }
  } catch (_) {
    modelsAvailable = 0;
  }
  const value = { authed: modelsAvailable > 0, modelsAvailable };
  state.authCache = { at: now, value };
  return { ...value, credentialsPresent };
}

function credentialsFileExists() {
  const dataBase = process.env.ZCODE_DATA_BASE_DIR || '/root/.zcode';
  const candidates = [
    path.join(dataBase, '.zcode/v2/credentials.json'),
    path.join(dataBase, 'v2/credentials.json'),
  ];
  return candidates.some((p) => { try { return fs.existsSync(p); } catch (_) { return false; } });
}

server.listen(PORT, HOST, () => {
  console.log(`[zbox-bridge] listening on http://${HOST}:${PORT} ws=${WORKSPACE} model=${MODEL || '(default)'}`);
  fs.writeFileSync(path.join(__dirname, 'bridge.pid'), String(process.pid));
  // 只作为启动提示，不再作为授权真值（真值见 probeAuthStatus）
  state.authed = credentialsFileExists();
  if (state.authed) console.log('[zbox-bridge] existing credentials found');
  procStart();
});
