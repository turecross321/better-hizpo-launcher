import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import { WebSocketServer } from 'ws';
import { AdbTunnelServer } from './adb-tunnel.mjs';
import {
  buildCarPrompt,
  discoverInstalledProviders,
  listThreads,
  parseStructuredReply,
  showThread,
  startOrSendThread,
} from './t3-runner.mjs';

const PORT = Number(process.env.CAR_BRIDGE_PORT || 8765);
const HOST = process.env.CAR_BRIDGE_HOST || '0.0.0.0';
const ADB_TUNNEL_PORT = Number(process.env.CAR_BRIDGE_ADB_PORT || 15555);
const PROJECT_DIR = process.env.CAR_BRIDGE_PROJECT || path.join(os.homedir(), 'projects', 'hizpo-re');
const CONFIG_DIR = path.join(os.homedir(), '.config', 'car-bridge');
const CACHE_DIR = path.join(os.homedir(), '.cache', 'car-bridge');
const STAGED_DIR = path.join(CACHE_DIR, 'staged');
const CONFIG_PATH = path.join(CONFIG_DIR, 'config.json');
const MODELS_PATH = path.join(CONFIG_DIR, 'models.json');

fs.mkdirSync(CONFIG_DIR, { recursive: true });
fs.mkdirSync(STAGED_DIR, { recursive: true });

function loadOrCreateConfig() {
  if (fs.existsSync(CONFIG_PATH)) {
    return JSON.parse(fs.readFileSync(CONFIG_PATH, 'utf8'));
  }
  const cfg = {
    token: crypto.randomBytes(24).toString('base64url'),
    defaultProvider: 'antigravity',
    defaultModel: 'gemini-4-neon',
    defaultOptions: [],
    defaultWorkspaceMode: 'direct',
  };
  fs.writeFileSync(CONFIG_PATH, JSON.stringify(cfg, null, 2), { mode: 0o600 });
  return cfg;
}

const DEFAULT_MODELS_CATALOG = [
  { id: 'neon', label: 'Gemini 4 Neon', provider: 'antigravity', model: 'gemini-4-neon', options: [] },
  { id: 'hydrogen', label: 'Gemini 4 Hydrogen', provider: 'antigravity', model: 'gemini-4-hydrogen', options: [] },
  { id: 'carbon', label: 'Gemini 4 Carbon', provider: 'antigravity', model: 'gemini-4-carbon', options: [] },
  { id: 'claude-sonnet', label: 'Claude Sonnet', provider: 'claude', model: 'claude-sonnet-4-5', options: [] },
  { id: 'claude-opus', label: 'Claude Opus', provider: 'claude', model: 'claude-opus-4-1', options: [] },
  { id: 'codex', label: 'OpenAI Codex', provider: 'codex', model: 'gpt-5-codex', options: [] },
];

function loadOrCreateModels() {
  if (fs.existsSync(MODELS_PATH)) {
    try {
      return JSON.parse(fs.readFileSync(MODELS_PATH, 'utf8'));
    } catch {}
  }
  fs.writeFileSync(MODELS_PATH, JSON.stringify(DEFAULT_MODELS_CATALOG, null, 2));
  return DEFAULT_MODELS_CATALOG;
}

const config = loadOrCreateConfig();
let modelsCatalog = loadOrCreateModels();

/** @type {Map<string, any>} */
const stagedBuilds = new Map();
/** @type {Map<string, any>} */
const threadState = new Map();
/** @type {Set<import('ws').WebSocket>} */
const eventClients = new Set();

const adbTunnel = new AdbTunnelServer({ listenHost: '127.0.0.1', listenPort: ADB_TUNNEL_PORT });
adbTunnel.start();

function broadcast(event, payload) {
  const msg = JSON.stringify({ event, ts: Date.now(), ...payload });
  for (const client of eventClients) {
    if (client.readyState === 1) {
      try { client.send(msg); } catch {}
    }
  }
}

adbTunnel.on('status', (status) => {
  broadcast('adb_status', { adb: status });
  if (status.connected) {
    // Proactively connect adb daemon on Pi 5 so agents see the device immediately
    runShell('adb', ['connect', status.listenAddr], 10000).catch(() => {});
  }
});

function runShell(bin, args, timeoutMs = 120000, cwd = PROJECT_DIR) {
  return new Promise((resolve, reject) => {
    const child = spawn(bin, args, { cwd, stdio: ['ignore', 'pipe', 'pipe'] });
    let stdout = '';
    let stderr = '';
    const timer = setTimeout(() => {
      child.kill('SIGTERM');
      reject(new Error(`${bin} timed out`));
    }, timeoutMs);
    child.stdout.on('data', (d) => { stdout += d.toString('utf8'); });
    child.stderr.on('data', (d) => { stderr += d.toString('utf8'); });
    child.on('error', (err) => { clearTimeout(timer); reject(err); });
    child.on('close', (code) => {
      clearTimeout(timer);
      resolve({ code, stdout, stderr });
    });
  });
}

function sha256File(filePath) {
  const hash = crypto.createHash('sha256');
  hash.update(fs.readFileSync(filePath));
  return hash.digest('hex');
}

function stageApkOutputs({ threadId, targets, spoken, summary, baseDir = PROJECT_DIR }) {
  const buildId = `b_${Date.now()}_${crypto.randomBytes(3).toString('hex')}`;
  const outDir = path.join(STAGED_DIR, buildId);
  fs.mkdirSync(outDir, { recursive: true });

  const candidates = [];
  if (targets.includes('launcher') || targets.length === 0) {
    candidates.push({
      target: 'launcher',
      pkg: 'dev.hizpo.launcher',
      src: path.join(baseDir, 'launcher', 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk'),
    });
  }
  if (targets.includes('aa-receiver')) {
    candidates.push({
      target: 'aa-receiver',
      pkg: 'dev.hizpo.aa',
      src: path.join(baseDir, 'aa-receiver', 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk'),
    });
  }

  const artifacts = [];
  for (const c of candidates) {
    if (!fs.existsSync(c.src)) continue;
    const dst = path.join(outDir, `${c.target}.apk`);
    fs.copyFileSync(c.src, dst);
    const stat = fs.statSync(dst);
    artifacts.push({
      target: c.target,
      packageName: c.pkg,
      filePath: dst,
      sizeBytes: stat.size,
      sha256: sha256File(dst),
      mtimeMs: stat.mtimeMs,
    });
  }

  if (artifacts.length === 0) return null;

  const build = {
    buildId,
    threadId,
    createdAt: new Date().toISOString(),
    spoken,
    summary,
    artifacts: artifacts.map(({ filePath, ...pub }) => pub),
    _files: Object.fromEntries(artifacts.map((a) => [a.target, a.filePath])),
    appliedAt: null,
  };
  stagedBuilds.set(buildId, build);
  return build;
}

async function applyStagedBuild(build) {
  if (!adbTunnel.isConnected()) {
    throw new Error('Head unit ADB tunnel is not connected');
  }
  const addr = adbTunnel.status().listenAddr;
  await runShell('adb', ['connect', addr], 15000);
  const stateRes = await runShell('adb', ['-s', addr, 'get-state'], 10000);
  if (stateRes.code !== 0) {
    throw new Error(`ADB device not ready: ${stateRes.stderr.trim() || stateRes.stdout.trim()}`);
  }

  const results = [];
  for (const art of build.artifacts) {
    const apkPath = build._files[art.target];
    if (!apkPath || !fs.existsSync(apkPath)) {
      throw new Error(`Staged APK missing for ${art.target}`);
    }
    const installRes = await runShell('adb', ['-s', addr, 'install', '-r', apkPath], 120000);
    if (installRes.code !== 0) {
      throw new Error(`adb install failed for ${art.target}: ${installRes.stderr || installRes.stdout}`);
    }

    if (art.target === 'launcher') {
      await runShell('adb', ['-s', addr, 'shell', 'cmd package compile -m speed -f dev.hizpo.launcher'], 60000).catch(() => {});
      await runShell('adb', ['-s', addr, 'shell', 'am force-stop dev.hizpo.launcher'], 15000).catch(() => {});
      await runShell(
        'adb',
        ['-s', addr, 'shell', 'am start -a android.intent.action.MAIN -c android.intent.category.HOME -n dev.hizpo.launcher/.HomeActivity'],
        15000,
      );
    } else if (art.target === 'aa-receiver') {
      await runShell('adb', ['-s', addr, 'shell', 'cmd package compile -m speed -f dev.hizpo.aa'], 60000).catch(() => {});
      await runShell('adb', ['-s', addr, 'shell', 'pm disable-user --user 0 com.zjinnova.zlink'], 15000).catch(() => {});
      await runShell('adb', ['-s', addr, 'shell', 'am force-stop dev.hizpo.aa'], 15000).catch(() => {});
      await runShell('adb', ['-s', addr, 'shell', 'am start-foreground-service -n dev.hizpo.aa/.AaService'], 15000).catch(() => {});
    }
    results.push({ target: art.target, status: 'installed' });
  }
  build.appliedAt = new Date().toISOString();
  return results;
}

async function transcribeAudioBase64(audioBase64, mimeType = 'audio/mp4') {
  const whisperBin = process.env.WHISPER_BIN || '/usr/local/bin/whisper-cli';
  const whisperModel = process.env.WHISPER_MODEL || path.join(os.homedir(), '.cache', 'whisper', 'ggml-base.en.bin');
  if (!fs.existsSync(whisperBin) || !fs.existsSync(whisperModel)) {
    throw new Error('Server-side Whisper STT is not installed yet; send transcribed text from the phone/head unit or install whisper-cli.');
  }
  const tmpId = crypto.randomBytes(6).toString('hex');
  const ext = mimeType.includes('wav') ? 'wav' : mimeType.includes('ogg') ? 'ogg' : 'm4a';
  const rawPath = path.join(os.tmpdir(), `car-audio-${tmpId}.${ext}`);
  const wavPath = path.join(os.tmpdir(), `car-audio-${tmpId}.wav`);
  fs.writeFileSync(rawPath, Buffer.from(audioBase64, 'base64'));
  try {
    if (ext !== 'wav') {
      const ff = await runShell('ffmpeg', ['-y', '-i', rawPath, '-ar', '16000', '-ac', '1', wavPath], 30000);
      if (ff.code !== 0) throw new Error(`ffmpeg failed: ${ff.stderr}`);
    } else {
      fs.copyFileSync(rawPath, wavPath);
    }
    const prompt = 'Hizpo launcher, NavMatcher, BentoView, CarStageView, aa-receiver, SoftAP, RadioController, StalkKeys, Gradle, ADB, logcat, Neon, Hydrogen, Claude, Codex.';
    const res = await runShell(
      whisperBin,
      ['-m', whisperModel, '-f', wavPath, '--no-timestamps', '-nt', '--prompt', prompt],
      60000,
    );
    if (res.code !== 0) throw new Error(`whisper failed: ${res.stderr}`);
    return res.stdout.trim();
  } finally {
    try { fs.unlinkSync(rawPath); } catch {}
    try { fs.unlinkSync(wavPath); } catch {}
  }
}

const AUTH_FAILS = new Map(); // ip -> { count, bannedUntil }
const MAX_AUTH_FAILS = 5;
const BAN_MS = 15 * 60 * 1000;

function clientIp(req) {
  const cf = req.headers['cf-connecting-ip'];
  if (typeof cf === 'string' && cf.trim()) return cf.trim();
  const xff = req.headers['x-forwarded-for'];
  if (typeof xff === 'string' && xff.trim()) return xff.split(',')[0].trim();
  return req.socket?.remoteAddress || 'unknown';
}

function isBanned(ip) {
  const rec = AUTH_FAILS.get(ip);
  if (!rec) return false;
  if (Date.now() > rec.bannedUntil) {
    AUTH_FAILS.delete(ip);
    return false;
  }
  return rec.count >= MAX_AUTH_FAILS;
}

function recordAuthFail(ip) {
  const now = Date.now();
  const rec = AUTH_FAILS.get(ip) || { count: 0, bannedUntil: 0 };
  rec.count += 1;
  if (rec.count >= MAX_AUTH_FAILS) {
    rec.bannedUntil = now + BAN_MS;
    console.warn(`[car-bridge] banned ${ip} for 15m after ${rec.count} failed auth attempts`);
  }
  AUTH_FAILS.set(ip, rec);
}

function clearAuthFail(ip) {
  AUTH_FAILS.delete(ip);
}

function safeTokenEquals(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const ba = Buffer.from(a, 'utf8');
  const bb = Buffer.from(b, 'utf8');
  if (ba.length !== bb.length) return false;
  return crypto.timingSafeEqual(ba, bb);
}

function checkAuth(req) {
  const ip = clientIp(req);
  if (isBanned(ip)) return false;
  const auth = req.headers.authorization || '';
  const bearer = auth.startsWith('Bearer ') ? auth.slice(7).trim() : '';
  if (safeTokenEquals(bearer, config.token)) {
    clearAuthFail(ip);
    return true;
  }
  recordAuthFail(ip);
  return false;
}

async function listT3Projects() {
  const py = [
    'import json, os, sqlite3',
    'db = os.path.expanduser("~/.t3/userdata/statev2.sqlite")',
    'out = []',
    'if os.path.exists(db):',
    '  conn = sqlite3.connect(f"file:{db}?mode=ro", uri=True)',
    '  cols = [r[1] for r in conn.execute("PRAGMA table_info(projection_projects)").fetchall()]',
    '  for row in conn.execute("SELECT * FROM projection_projects").fetchall():',
    '    d = dict(zip(cols, row))',
    '    out.append({"id": d.get("id"), "title": d.get("title") or d.get("name"), "cwd": d.get("workspace_root") or d.get("cwd")})',
    'print(json.dumps(out))',
  ].join('\n');
  try {
    const res = await runShell('python3', ['-c', py], 5000);
    if (res.code === 0) {
      const parsed = JSON.parse(res.stdout.trim() || '[]');
      if (Array.isArray(parsed) && parsed.length > 0) return parsed;
    }
  } catch {}
  return [{ id: 'default', title: path.basename(PROJECT_DIR), cwd: PROJECT_DIR }];
}

function readJsonBody(req, maxBytes = 25 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > maxBytes) {
        reject(new Error('Request body too large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (chunks.length === 0) return resolve({});
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
      } catch {
        reject(new Error('Invalid JSON body'));
      }
    });
    req.on('error', reject);
  });
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'X-Content-Type-Options': 'nosniff',
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

const server = http.createServer(async (req, res) => {
  const urlObj = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
  const pathname = urlObj.pathname;

  if (!checkAuth(req)) {
    return sendJson(res, 401, { error: 'Unauthorized' });
  }

  if (req.method === 'GET' && pathname === '/api/health') {
    return sendJson(res, 200, { ok: true, service: 'car-bridge', version: '0.2.0' });
  }

  try {
    if (req.method === 'GET' && pathname === '/api/status') {
      return sendJson(res, 200, {
        adb: adbTunnel.status(),
        defaults: {
          provider: config.defaultProvider,
          model: config.defaultModel,
          options: config.defaultOptions,
          workspaceMode: config.defaultWorkspaceMode,
        },
        installedProviders: discoverInstalledProviders(),
        stagedBuilds: [...stagedBuilds.values()].map(({ _files, ...pub }) => pub),
        activeThreads: Object.fromEntries(threadState),
      });
    }

    if (req.method === 'GET' && pathname === '/api/models') {
      const installed = new Set(discoverInstalledProviders());
      return sendJson(res, 200, {
        installedProviders: [...installed],
        defaults: {
          provider: config.defaultProvider,
          model: config.defaultModel,
          options: config.defaultOptions,
          workspaceMode: config.defaultWorkspaceMode,
        },
        models: modelsCatalog.map((m) => ({ ...m, available: installed.has(m.provider) })),
      });
    }

    if (req.method === 'PUT' && pathname === '/api/models/default') {
      const body = await readJsonBody(req);
      if (body.provider) config.defaultProvider = String(body.provider);
      if (body.model) config.defaultModel = String(body.model);
      if (Array.isArray(body.options)) config.defaultOptions = body.options.map(String);
      if (body.workspaceMode === 'direct' || body.workspaceMode === 'worktree') {
        config.defaultWorkspaceMode = body.workspaceMode;
      }
      if (Array.isArray(body.models)) {
        modelsCatalog = body.models;
        fs.writeFileSync(MODELS_PATH, JSON.stringify(modelsCatalog, null, 2));
      }
      fs.writeFileSync(CONFIG_PATH, JSON.stringify(config, null, 2), { mode: 0o600 });
      broadcast('defaults_updated', { defaults: {
        provider: config.defaultProvider,
        model: config.defaultModel,
        options: config.defaultOptions,
        workspaceMode: config.defaultWorkspaceMode,
      } });
      return sendJson(res, 200, { ok: true, defaults: {
        provider: config.defaultProvider,
        model: config.defaultModel,
        options: config.defaultOptions,
        workspaceMode: config.defaultWorkspaceMode,
      } });
    }

    if (req.method === 'GET' && pathname === '/api/projects') {
      const projects = await listT3Projects();
      return sendJson(res, 200, { projects, defaultProjectDir: PROJECT_DIR });
    }

    if (req.method === 'GET' && pathname === '/api/threads') {
      const projectDir = urlObj.searchParams.get('projectDir') || PROJECT_DIR;
      const threads = await listThreads(projectDir);
      return sendJson(res, 200, { threads, states: Object.fromEntries(threadState) });
    }

    const threadShowMatch = pathname.match(/^\/api\/threads\/([^/]+)$/);
    if (req.method === 'GET' && threadShowMatch) {
      const threadId = decodeURIComponent(threadShowMatch[1]);
      const data = await showThread(threadId);
      return sendJson(res, 200, { thread: data, state: threadState.get(threadId) || null });
    }

    if (req.method === 'POST' && pathname === '/api/prompt') {
      const body = await readJsonBody(req);
      let userText = (body.text || '').trim();
      if (!userText && body.audioBase64) {
        broadcast('job_state', { state: 'transcribing', threadId: body.threadId || null });
        userText = await transcribeAudioBase64(body.audioBase64, body.mimeType);
      }
      if (!userText) {
        return sendJson(res, 400, { error: 'Provide text or audioBase64' });
      }

      const provider = body.provider || config.defaultProvider;
      const model = body.model || config.defaultModel;
      const options = Array.isArray(body.options) ? body.options : config.defaultOptions;
      const workspaceMode = body.workspaceMode || config.defaultWorkspaceMode;
      const threadId = body.threadId || null;
      const worktreeBranch = !threadId && workspaceMode === 'worktree'
        ? `car/${new Date().toISOString().slice(0, 10)}-${crypto.randomBytes(2).toString('hex')}`
        : null;

      broadcast('job_state', {
        state: 'thinking',
        threadId,
        provider,
        model,
        transcript: userText,
      });

      const promptText = buildCarPrompt({
        userText,
        adbConnected: adbTunnel.isConnected(),
        adbAddr: adbTunnel.status().listenAddr,
        isApproval: false,
        isFollowUp: Boolean(threadId),
        workspaceMode,
      });

      const projectDir = (body.projectDir && fs.existsSync(body.projectDir)) ? body.projectDir : PROJECT_DIR;
      const result = await startOrSendThread({
        threadId,
        projectDir,
        message: promptText,
        provider,
        model,
        options,
        worktreeBranch,
      });

      const parsed = parseStructuredReply(result.reply);
      const state = {
        threadId: result.threadId,
        status: parsed.mode === 'PLAN' ? 'plan_ready' : 'answered',
        mode: parsed.mode,
        targets: parsed.targets,
        spoken: parsed.spoken,
        fullReply: parsed.fullReply,
        transcript: userText,
        provider,
        model,
        workspaceMode,
        updatedAt: new Date().toISOString(),
      };
      threadState.set(result.threadId, state);
      broadcast('job_result', state);
      return sendJson(res, 200, state);
    }

    const approveMatch = pathname.match(/^\/api\/threads\/([^/]+)\/approve$/);
    if (req.method === 'POST' && approveMatch) {
      const threadId = decodeURIComponent(approveMatch[1]);
      const body = await readJsonBody(req);
      const prev = threadState.get(threadId) || {};
      const workspaceMode = body.workspaceMode || prev.workspaceMode || config.defaultWorkspaceMode;
      const provider = body.provider || prev.provider || config.defaultProvider;
      const model = body.model || prev.model || config.defaultModel;
      const options = Array.isArray(body.options) ? body.options : config.defaultOptions;

      broadcast('job_state', {
        state: 'building',
        threadId,
        provider,
        model,
        workspaceMode,
      });

      const useNewWorktreeThread = workspaceMode === 'worktree' && prev.workspaceMode !== 'worktree';
      const worktreeBranch = useNewWorktreeThread
        ? `car/${new Date().toISOString().slice(0, 10)}-${crypto.randomBytes(2).toString('hex')}`
        : null;

      const approvalPrompt = buildCarPrompt({
        userText: '',
        adbConnected: adbTunnel.isConnected(),
        adbAddr: adbTunnel.status().listenAddr,
        isApproval: true,
        workspaceMode,
        approvalNote: useNewWorktreeThread
          ? `Approved plan from thread ${threadId}:\n${prev.fullReply || ''}\n${body.note || ''}`
          : body.note,
      });

      const result = await startOrSendThread({
        threadId: useNewWorktreeThread ? null : threadId,
        message: approvalPrompt,
        provider,
        model,
        options,
        worktreeBranch,
      });

      const parsed = parseStructuredReply(result.reply);
      const staged = stageApkOutputs({
        threadId: result.threadId,
        targets: parsed.targets,
        spoken: parsed.spoken,
        summary: parsed.fullReply,
      });

      const state = {
        threadId: result.threadId,
        status: staged ? 'build_ready' : 'completed',
        mode: parsed.mode,
        targets: parsed.targets,
        spoken: parsed.spoken,
        fullReply: parsed.fullReply,
        provider,
        model,
        workspaceMode,
        build: staged ? (({ _files, ...pub }) => pub)(staged) : null,
        updatedAt: new Date().toISOString(),
      };
      threadState.set(result.threadId, state);
      broadcast(staged ? 'build_ready' : 'job_result', state);
      return sendJson(res, 200, state);
    }

    if (req.method === 'GET' && pathname === '/api/builds') {
      return sendJson(res, 200, {
        builds: [...stagedBuilds.values()].map(({ _files, ...pub }) => pub),
      });
    }

    const apkMatch = pathname.match(/^\/api\/builds\/([^/]+)\/apk\/(launcher|aa-receiver)$/);
    if (req.method === 'GET' && apkMatch) {
      const build = stagedBuilds.get(apkMatch[1]);
      const apkPath = build?._files?.[apkMatch[2]];
      if (!apkPath || !fs.existsSync(apkPath)) {
        return sendJson(res, 404, { error: 'APK not found' });
      }
      const stat = fs.statSync(apkPath);
      res.writeHead(200, {
        'Content-Type': 'application/vnd.android.package-archive',
        'Content-Length': stat.size,
        'Content-Disposition': `attachment; filename="${apkMatch[2]}-${build.buildId}.apk"`,
      });
      fs.createReadStream(apkPath).pipe(res);
      return;
    }

    const applyMatch = pathname.match(/^\/api\/builds\/([^/]+)\/apply$/);
    if (req.method === 'POST' && applyMatch) {
      const build = stagedBuilds.get(applyMatch[1]);
      if (!build) return sendJson(res, 404, { error: 'Build not found' });
      broadcast('apply_state', { state: 'applying', buildId: build.buildId, threadId: build.threadId });
      const results = await applyStagedBuild(build);
      broadcast('apply_state', { state: 'applied', buildId: build.buildId, threadId: build.threadId, results });
      return sendJson(res, 200, { ok: true, buildId: build.buildId, results });
    }

    if (req.method === 'GET' && pathname === '/api/adb/status') {
      return sendJson(res, 200, adbTunnel.status());
    }

    return sendJson(res, 404, { error: 'Not found' });
  } catch (err) {
    console.error(`[car-bridge] ${req.method} ${pathname} error:`, err);
    broadcast('job_error', { path: pathname, error: err.message });
    return sendJson(res, 500, { error: err.message });
  }
});

const wss = new WebSocketServer({ noServer: true });

server.on('upgrade', (req, socket, head) => {
  const urlObj = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
  if (!checkAuth(req)) {
    socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
    socket.destroy();
    return;
  }
  if (urlObj.pathname === '/ws/adb-tunnel' || urlObj.pathname === '/ws/events') {
    wss.handleUpgrade(req, socket, head, (ws) => {
      if (urlObj.pathname === '/ws/adb-tunnel') {
        adbTunnel.attachPhoneSocket(ws);
      } else {
        eventClients.add(ws);
        ws.send(JSON.stringify({
          event: 'hello',
          ts: Date.now(),
          adb: adbTunnel.status(),
          defaults: {
            provider: config.defaultProvider,
            model: config.defaultModel,
            workspaceMode: config.defaultWorkspaceMode,
          },
        }));
        ws.on('close', () => eventClients.delete(ws));
      }
    });
  } else {
    socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
    socket.destroy();
  }
});

server.listen(PORT, HOST, () => {
  console.log(`[car-bridge] listening on http://${HOST}:${PORT}`);
  console.log(`[car-bridge] project: ${PROJECT_DIR}`);
  console.log(`[car-bridge] adb tunnel: 127.0.0.1:${ADB_TUNNEL_PORT}`);
  console.log(`[car-bridge] config: ${CONFIG_PATH}`);
});

process.on('SIGTERM', () => {
  adbTunnel.stop();
  server.close(() => process.exit(0));
});
