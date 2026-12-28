#!/usr/bin/env node
'use strict';

/**
 * QishuiCookieTool --bridge <dir>
 *
 * 按 MuoniumPlayer 的 QishuiLoginBridge 协议工作：
 *   state.json   工具写：phase / token / scanUrl / cookie / message / errorCode / updatedAt / pid
 *   command.json 模组写：{"action":"refresh"|"ack"|"stop"}
 *
 * 扫码实现参考 zihe114514/qishui-api 与 zihe114514/qishui-reverse-report：
 *   GET  /passport/web/get_qrcode/
 *   POST /passport/web/check_qrconnect/
 */

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { spawn } = require('child_process');

// 汽水/抖音是国内接口，直连通常比走用户代理更稳：代理出口 IP 常被多人共享，
// Passport 的 check_qrconnect 很容易按出口 IP 触发「访问太频繁」。
// 必须在第一次 fetch 之前设置，Node 22 的 NODE_USE_ENV_PROXY 才会读到。
{
  const list = (process.env.NO_PROXY || process.env.no_proxy || '').split(/[,;\s]+/).filter(Boolean);
  for (const domain of ['qishui.com', '.qishui.com', 'douyinpic.com', '.douyinpic.com']) {
    if (!list.some(x => x === '*' || x === domain)) list.push(domain);
  }
  process.env.NO_PROXY = list.join(',');
}

const PC_API = 'https://api.qishui.com';
const WEB_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36';
const PASSPORT_FIXED = {
  passport_jssdk_version: '2.4.13',
  p_js_v: '2.4.13',
  p_js_t: 'pro',
  passport_jssdk_type: 'normal',
  is_from_ttaccountsdk: '1',
  aid: '386088',
  language: 'zh',
  account_sdk_source: 'web',
  next: 'https://api.qishui.com',
  need_logo: 'false',
  need_short_url: 'false',
  is_frontier: 'true',
  is_new_login: '1',
  iid: '27960026095955',
  p_bd: '1.0.0.41',
  p_zt: '3.3.5',
  p_ver: '1.0.29',
  device_platform: 'PC',
  version_code: '3.5.2',
};

function argValue(flag) {
  const i = process.argv.indexOf(flag);
  return i >= 0 && i + 1 < process.argv.length ? process.argv[i + 1] : null;
}

const bridgeDir = argValue('--bridge')
  || path.join(process.cwd(), 'config', 'xingyu', 'qishui-bridge');
fs.mkdirSync(bridgeDir, { recursive: true });
const stateFile = path.join(bridgeDir, 'state.json');
const commandFile = path.join(bridgeDir, 'command.json');
const debugFile = path.join(bridgeDir, 'debug.log');

function debugLog(tag, value) {
  try {
    const line = `[${new Date().toISOString()}] ${tag} ${typeof value === 'string' ? value : JSON.stringify(value)}\n`;
    if (fs.existsSync(debugFile) && fs.statSync(debugFile).size > 256 * 1024) fs.unlinkSync(debugFile);
    fs.appendFileSync(debugFile, line, 'utf8');
  } catch (_) {}
}

const state = {
  phase: 'starting',
  token: '',
  scanUrl: '',
  cookie: '',
  message: '正在启动汽水取码工具…',
  errorCode: 0,
  updatedAt: Date.now(),
  pid: process.pid,
};

let cookies = new Map();   // name -> value，累计 Set-Cookie
let qrToken = '';
let qrCookieHeader = '';
let expireAtSec = 0;
let pollingTimer = null;
let pendingPoll = false;
let mfaOpened = false;
let resend = false;
let bizParams = '';
let rateLimitHits = 0;
let nextPollAt = 0;
let rotateTimer = null;
let idleSince = 0;
let stopping = false;

function saveState() {
  state.updatedAt = Date.now();
  state.pid = process.pid;
  const tmp = `${stateFile}.${process.pid}.tmp`;
  try {
    fs.writeFileSync(tmp, JSON.stringify(state), 'utf8');
    fs.renameSync(tmp, stateFile);
  } catch (err) {
    // 模组那边每 300ms 轮询一次，写失败就下个心跳再试。
  }
}

function setPhase(phase, message, errorCode = 0) {
  state.phase = phase;
  state.message = message || '';
  state.errorCode = errorCode;
  saveState();
}

function randomNumeric(len) {
  let s = '';
  while (s.length < len) s += String(Math.floor(Math.random() * 10));
  return s;
}

function randomMsToken() {
  return crypto.randomBytes(88).toString('base64');
}

const deviceId = (() => {
  const f = path.join(os.tmpdir(), 'qishui-cookie-tool-device.txt');
  try {
    if (fs.existsSync(f)) return fs.readFileSync(f, 'utf8').trim() || randomNumeric(16);
    const v = randomNumeric(16);
    fs.writeFileSync(f, v, 'utf8');
    return v;
  } catch (_) {
    return randomNumeric(16);
  }
})();
const installId = randomNumeric(15);
const verifyPortraitId = crypto.randomUUID() + '.login';

function collectSetCookie(headers) {
  const list = typeof headers.getSetCookie === 'function'
    ? headers.getSetCookie()
    : (headers.get('set-cookie') ? [headers.get('set-cookie')] : []);
  for (const raw of list) {
    const pair = String(raw).split(';')[0].trim();
    const eq = pair.indexOf('=');
    if (eq > 0) cookies.set(pair.slice(0, eq).trim(), pair.slice(eq + 1).trim());
  }
}

function cookieHeader() {
  return Array.from(cookies.entries()).map(([k, v]) => `${k}=${v}`).join('; ');
}

function buildUrl(base, params) {
  const u = new URL(base, PC_API);
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null && v !== '') u.searchParams.set(k, String(v));
  }
  return u.toString();
}

async function request(url, options = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 15000);
  const headers = {
    'User-Agent': WEB_UA,
    'x-tt-passport-verify-portrait': verifyPortraitId,
    ...(options.headers || {}),
  };
  try {
    const res = await fetch(url, {
      method: options.method || 'GET',
      headers,
      body: options.body,
      signal: controller.signal,
      redirect: 'follow',
    });
    collectSetCookie(res.headers);
    const text = await res.text();
    let body = null;
    try { body = text ? JSON.parse(text) : null; } catch (_) { body = null; }
    debugLog(`${options.method || 'GET'} ${new URL(url).pathname}`, {
      status: res.status,
      body: text.slice(0, 1200),
      cookies: Array.from(cookies.keys()),
    });
    return { status: res.status, body, text };
  } finally {
    clearTimeout(timer);
  }
}

function scanUrlFor(token) {
  const host = os.hostname() || 'PC';
  return `https://bff-pc.qishui.com/light/invoke/scan_login?token=${encodeURIComponent(token)}`
    + `&os=Windows&computer_name=${encodeURIComponent(host)}`;
}

function openBrowser(url) {
  if (!url) return;
  try {
    if (process.platform === 'win32') {
      spawn('rundll32.exe', ['url.dll,FileProtocolHandler', url],
        { detached: true, stdio: 'ignore', windowsHide: true }).unref();
    } else if (process.platform === 'darwin') {
      spawn('open', [url], { detached: true, stdio: 'ignore' }).unref();
    } else {
      spawn('xdg-open', [url], { detached: true, stdio: 'ignore' }).unref();
    }
  } catch (_) {
    state.message += '（请手动打开验证链接）';
  }
}

function stopPolling() {
  if (pollingTimer) {
    clearInterval(pollingTimer);
    pollingTimer = null;
  }
  if (rotateTimer) {
    clearTimeout(rotateTimer);
    rotateTimer = null;
  }
}

async function fetchQrCode() {
  stopPolling();
  mfaOpened = false;
  resend = false;
  bizParams = '';
  rateLimitHits = 0;
  nextPollAt = 0;
  idleSince = 0;
  setPhase('starting', '正在向汽水 Passport 申请二维码…');

  const query = {
    ...PASSPORT_FIXED,
    device_id: deviceId,
    install_id: installId,
    msToken: randomMsToken(),
  };
  try {
    const res = await request(buildUrl(`${PC_API}/passport/web/get_qrcode/`, query));
    const data = res.body && (res.body.data || res.body);
    const token = data && data.token ? String(data.token) : '';
    const errCode = data && Number(data.error_code || 0);
    if (!token || errCode !== 0) {
      setPhase('error', `取码失败：${(data && (data.description || data.message)) || '上游未返回 token'}`, errCode || -1);
      return;
    }
    qrToken = token;
    qrCookieHeader = cookieHeader();
    expireAtSec = Number(data.expire_time || 0);
    state.token = token;
    state.scanUrl = scanUrlFor(token);
    state.cookie = '';
    setPhase('waiting', '请使用抖音 App 或汽水音乐 App 扫码登录');

    // 基础轮询 10 秒：实测 5 秒时第 4 次必触发上游 error_code:7，
    // 10 秒连续轮询 9 次（跨两张码）零限流；心跳仍每 2 秒只写本地 state.json。
    pollingTimer = setInterval(() => {
      if (Date.now() < nextPollAt) return;
      void pollQrStatus();
    }, 10000);
    void pollQrStatus();
  } catch (err) {
    setPhase('error', `取码请求失败：${err.message}`, -2);
  }
}

async function pollQrStatus() {
  if (stopping || pendingPoll || !qrToken || state.phase === 'confirmed') return;
  if (expireAtSec && Math.floor(Date.now() / 1000) > expireAtSec && state.phase === 'waiting') {
    stopPolling();
    setPhase('expired', '二维码已过期，请重新获取');
    return;
  }
  pendingPoll = true;
  try {
    const query = {
      passport_jssdk_version: PASSPORT_FIXED.passport_jssdk_version,
      p_js_v: PASSPORT_FIXED.p_js_v,
      p_js_t: PASSPORT_FIXED.p_js_t,
      passport_jssdk_type: PASSPORT_FIXED.passport_jssdk_type,
      is_from_ttaccountsdk: PASSPORT_FIXED.is_from_ttaccountsdk,
      aid: PASSPORT_FIXED.aid,
      language: PASSPORT_FIXED.language,
      account_sdk_source: PASSPORT_FIXED.account_sdk_source,
      device_id: deviceId,
      install_id: installId,
      iid: PASSPORT_FIXED.iid,
      msToken: randomMsToken(),
    };
    const form = {
      need_logo: PASSPORT_FIXED.need_logo,
      need_short_url: PASSPORT_FIXED.need_short_url,
      is_frontier: PASSPORT_FIXED.is_frontier,
      token: qrToken,
      is_new_login: PASSPORT_FIXED.is_new_login,
      next: PASSPORT_FIXED.next,
    };
    if (resend) form.is_resend = 'true';
    if (bizParams) form.biz_params = bizParams;
    const res = await request(buildUrl(`${PC_API}/passport/web/check_qrconnect/`, query), {
      method: 'POST',
      headers: {
        'Content-Type': 'application/x-www-form-urlencoded',
        Cookie: cookieHeader() || qrCookieHeader,
      },
      body: new URLSearchParams(form).toString(),
    });
    const data = (res.body && (res.body.data || res.body)) || {};
    const errCode = Number(data.error_code || 0);
    const status = String(data.status || '');
    const description = String(data.description || data.message || '');

    if (errCode === 0 || errCode === 2046) {
      rateLimitHits = 0;
      nextPollAt = 0;
    }

    if (errCode === 7 || description.includes('频繁')) {
      // 实测：error_code:7 是 check_qrconnect 的滑动速率窗口（约 15~20 秒超 3~4 次），
      // 一旦触发，同一张二维码继续退避轮询也难以恢复，必须换新码。
      // 10 秒基础轮询已把触发概率降到接近 0；万一撞到，停 20 秒让窗口清空后自动换码。
      rateLimitHits = Math.min(4, rateLimitHits + 1);
      const cooldownMs = 20000;
      nextPollAt = Date.now() + cooldownMs;
      setPhase('waiting', '上游限流，20 秒后自动换一张新二维码…', errCode || 7);
      if (!rotateTimer) {
        rotateTimer = setTimeout(() => {
          rotateTimer = null;
          rateLimitHits = 0;
          nextPollAt = 0;
          stopPolling();
          void fetchQrCode();
        }, cooldownMs);
      }
      return;
    }

    if (errCode === 2046) {
      if (!mfaOpened) {
        mfaOpened = true;
        resend = true;
        openBrowser(data.verify_url || '');
      }
      if (data.biz_params) bizParams = String(data.biz_params);
      setPhase('mfa', '上游要求二次验证，请在弹出的浏览器窗口中完成验证后稍候', 2046);
      return;
    }
    if (errCode !== 0) {
      stopPolling();
      setPhase('error', `扫码状态查询失败：${description || '上游错误'}`, errCode);
      return;
    }
    if (status === '3' || status === 'confirmed' || status === 'success') {
      const ck = cookieHeader();
      if (!/(?:^|;\s*)(?:sessionid|sessionid_ss|sid_tt|sid_guard|uid_tt)=/i.test(ck)) {
        setPhase('error', '确认成功但没拿到会话 Cookie，请重试扫码', -3);
        return;
      }
      stopPolling();
      state.phase = 'confirmed';
      state.cookie = ck;
      state.message = '登录成功';
      state.errorCode = 0;
      idleSince = Date.now();
      saveState();
      return;
    }
    if (status === 'scanned') {
      setPhase('scanned', '已扫码，请在手机上确认登录');
    } else if (state.phase !== 'mfa') {
      setPhase('waiting', '请使用抖音 App 或汽水音乐 App 扫码登录');
    }
  } catch (err) {
    // 网络抖动不直接判失败，下个周期继续；心跳仍保持新鲜。
    if (state.phase === 'waiting') state.message = '等待扫码（网络重试中…）';
    saveState();
  } finally {
    pendingPoll = false;
  }
}

function goIdle() {
  stopPolling();
  mfaOpened = false;
  resend = false;
  bizParams = '';
  rateLimitHits = 0;
  nextPollAt = 0;
  qrToken = '';
  state.token = '';
  state.scanUrl = '';
  state.cookie = '';
  state.errorCode = 0;
  idleSince = Date.now();
  setPhase('idle', '空闲中，等待下一次扫码');
}

function readCommand() {
  try {
    if (!fs.existsSync(commandFile)) return null;
    const raw = fs.readFileSync(commandFile, 'utf8');
    try { fs.unlinkSync(commandFile); } catch (_) {}
    const obj = JSON.parse(raw.replace(/^\uFEFF/, ''));
    return obj && typeof obj.action === 'string' ? obj.action.toLowerCase() : null;
  } catch (_) {
    return null;
  }
}

function handleCommand(action) {
  if (action === 'stop') {
    stopping = true;
    stopPolling();
    setPhase('stopped', '已停止');
    setTimeout(() => process.exit(0), 100);
    return;
  }
  if (action === 'ack') {
    goIdle();
    return;
  }
  if (action === 'refresh') {
    if (Date.now() < nextPollAt) return;
    void fetchQrCode();
  }
}

// 每 2 秒刷新心跳：模组用 updatedAt 判断进程是否还活着。
setInterval(() => {
  if (stopping) return;
  if (idleSince && state.phase !== 'waiting' && state.phase !== 'scanned'
      && state.phase !== 'mfa' && Date.now() - idleSince > 120000) {
    stopping = true;
    stopPolling();
    setPhase('stopped', '空闲超时，工具已退出');
    setTimeout(() => process.exit(0), 100);
    return;
  }
  saveState();
}, 2000);

setInterval(() => {
  if (stopping) return;
  const action = readCommand();
  if (action) handleCommand(action);
}, 500);

try { fs.unlinkSync(commandFile); } catch (_) {}
saveState();
void fetchQrCode();
