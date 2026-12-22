'use strict';
/*
 * LeafHost Node supervisor. Runs inside the :node process (Node can start
 * only once per process). Loads every desired Node/TypeScript bot, routes
 * console output per bot with AsyncLocalStorage, and talks to the main
 * process through files (simplest reliable IPC):
 *   <files>/node-desired.json  main -> supervisor : {bots:[botId,...]}
 *   <files>/node-state.json    supervisor -> main : {pid,running,errors}
 *   <files>/node-logs.log      supervisor -> main : botId\tlevel\tmessage
 * Stop is cooperative: main removes the bot from desired + writes
 * bots/<id>/.stop ; templates poll leafhost.shouldStop(). Restart stops
 * the old instance totally first (BotEngine then re-adds it to desired
 * once the supervisor confirms the stop; a legacy .restart marker is
 * handled the same way). On stop the supervisor calls the bot module's
 * exported stop() when it provides one (the Telegraf template stops
 * polling, the discord.js template destroys the client) and keeps the
 * bot in a `stopping` set until that hook settles (bounded 5s), so a
 * new instance can never start while the old one still polls. Timers
 * created by a bot (setTimeout/setInterval) are tracked per instance
 * and cleared on stop, so interval bots stop even without a stop()
 * hook. Honest limit: bots share this in-process Node runtime, so a
 * promise or network operation already in flight cannot be cancelled
 * from here; it finishes on its own and its generation is stale, so
 * it cannot restart or replace the new instance. Restarting the Node
 * engine kills the whole :node process from the main process.
 */
const fs = require('fs');
const path = require('path');
const { AsyncLocalStorage } = require('async_hooks');

const FILES = process.argv[2] || process.cwd();
const BOTS = path.join(FILES, 'bots');
const DESIRED = path.join(FILES, 'node-desired.json');
const STATE = path.join(FILES, 'node-state.json');
const LOGFILE = path.join(FILES, 'node-logs.log');
const als = new AsyncLocalStorage();
const running = new Map(); // botId -> {startedAt, restarts, env, dir,
                           //           gen, file, stopHook}
const stopping = new Set(); // botIds whose stop hook has not settled yet;
                            // startBot refuses while an id is in here, so
                            // a restart can never overlap two pollers
let nextGen = 0;
const errors = {};

function clean(s) { return String(s == null ? '' : s).replace(/[\t\r\n]+/g, ' ').slice(0, 2000); }
// Spam-proof log pipeline: identical lines coalesce into a repeat count,
// unique-line floods are sampled per bot (ERROR always passes), and the
// file is written in batches instead of one appendFileSync per line, so
// a bot spamming console.log cannot stall the event loop or fill disk.
let perfMode = process.env.LEAFHOST_PERF || 'hypersonic';
const logBuffer = [];
let logDropped = 0;
const lastLogByKey = new Map(); // key -> {count, at}
const rateByBot = new Map();    // botId -> {windowStart, count, dropped}
function flushLogs() {
  if (!logBuffer.length && !logDropped) return;
  const lines = logBuffer.splice(0, logBuffer.length);
  if (logDropped > 0) {
    lines.push('leafhost\tWARN\tLog rate limit: ' + logDropped +
      ' additional lines were sampled. Bots continue to run.');
    logDropped = 0;
  }
  try { fs.appendFileSync(LOGFILE, lines.join('\n') + '\n'); } catch (e) {}
}
setInterval(flushLogs, 25); // ERROR flushes immediately in log()
function log(botId, level, message) {
  let msg = clean(message);
  // One formal format: strip any timestamp/level the bot printed
  // itself so LeafHost never duplicates them, e.g.
  // "[22:56:52] [INFO] Tick" becomes "Tick" at INFO.
  for (let i = 0; i < 4; i++) {
    const before = msg;
    msg = msg.replace(/^\[?(?:\d{4}-\d{2}-\d{2}[T ])?\d{1,2}:\d{2}:\d{2}(?:\.\d+)?\]?\s*(?:[-|]\s*)?/, '');
    const m = msg.match(/^\[?(INFO|WARN|WARNING|ERROR|OK|MSG|DB|DEBUG|TRACE)\]?(?:\s*[:\-|]\s*|\s+)(?=\S)/);
    if (m) {
      level = m[1] === 'WARNING' ? 'WARN'
        : (m[1] === 'DEBUG' || m[1] === 'TRACE') ? 'INFO' : m[1];
      msg = msg.slice(m[0].length);
    }
    if (msg === before) break;
  }
  if (!msg) return;
  const now = Date.now();
  const key = botId + '|' + level + '|' + msg;
  const prev = lastLogByKey.get(key);
  if (prev && now - prev.at < 10000) {
    prev.count++; prev.at = now;
    if (prev.count % 100 === 0) {
      logBuffer.push(clean(botId) + '\t' + level + '\t' + msg +
        '  (x' + prev.count + ')');
    }
    return;
  }
  if (lastLogByKey.size > 4000) lastLogByKey.clear();
  lastLogByKey.set(key, { count: 1, at: now });
  if (level !== 'ERROR' && botId !== 'leafhost') {
    let r = rateByBot.get(botId);
    if (!r || now - r.windowStart >= 1000) {
      r = { windowStart: now, count: 0, dropped: 0 };
      rateByBot.set(botId, r);
    }
    const limit = perfMode === 'hypersonic' ? 1000 : 300;
    if (++r.count > limit) { logDropped++; return; }
  }
  if (logBuffer.length >= 5000 && level !== 'ERROR') { logDropped++; return; }
  logBuffer.push(clean(botId) + '\t' + level + '\t' + msg);
  if (level === 'ERROR' || logBuffer.length >= 500) flushLogs();
}
function writeState() {
  const r = {};
  for (const [id, st] of running) r[id] = st.startedAt;
  try {
    fs.writeFileSync(STATE + '.tmp', JSON.stringify({
      pid: process.pid, running: r, stopping: Array.from(stopping), errors }));
    fs.renameSync(STATE + '.tmp', STATE);
  } catch (e) {}
}
function readJson(file, fallback) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch (e) { return fallback; }
}
function readEnv(dir) {
  const env = {};
  try {
    for (const line of fs.readFileSync(path.join(dir, 'env.properties'), 'utf8').split('\n')) {
      const t = line.trim();
      if (!t || t.startsWith('#')) continue;
      const eq = t.indexOf('=');
      if (eq > 0) env[t.slice(0, eq).trim()] = t.slice(eq + 1).trim();
    }
  } catch (e) {}
  return env;
}

// Per-bot console routing. Async context survives timers/promises/fetch.
const origLog = console.log, origError = console.error, origWarn = console.warn;
function fmt(args) {
  return args.map(a => {
    if (typeof a === 'string') return a;
    try { return JSON.stringify(a); } catch (e) { return String(a); }
  }).join(' ');
}
console.log = (...args) => { const s = als.getStore(); log(s ? s.botId : 'leafhost', 'INFO', fmt(args)); };
console.info = console.log;
console.warn = (...args) => { const s = als.getStore(); log(s ? s.botId : 'leafhost', 'WARN', fmt(args)); };
console.error = (...args) => { const s = als.getStore(); log(s ? s.botId : 'leafhost', 'ERROR', fmt(args)); };

global.leafhost = {
  env(key, fallback) {
    const s = als.getStore();
    if (s && s.env[key]) return s.env[key];
    return process.env[key] || fallback || '';
  },
  shouldStop() {
    const s = als.getStore();
    if (!s) return false;
    // A replaced instance (instant restart) must stop: its generation
    // is no longer the running one.
    const cur = running.get(s.botId);
    if (!cur || cur.gen !== s.gen) return true;
    return fs.existsSync(path.join(s.dir, '.stop')) || !desiredSet.has(s.botId);
  },
  get perf() { return perfMode; },
  get botDir() { const s = als.getStore(); return s ? s.dir : FILES; },
  get botId() { const s = als.getStore(); return s ? s.botId : ''; },
};

let desiredSet = new Set();
// Per-instance timer tracking: timers created inside a bot's async
// context are registered to that instance and cleared on stop.
const origSetTimeout = setTimeout, origSetInterval = setInterval;
const origClearTimeout = clearTimeout, origClearInterval = clearInterval;
function trackTimer(id) {
  const store = als.getStore();
  if (store) {
    const st = running.get(store.botId);
    if (st && st.gen === store.gen) st.timers.add(id);
  }
  return id;
}
global.setTimeout = (fn, ms, ...args) => trackTimer(origSetTimeout(fn, ms, ...args));
global.setInterval = (fn, ms, ...args) => trackTimer(origSetInterval(fn, ms, ...args));
global.clearTimeout = id => { origClearTimeout(id); };
global.clearInterval = id => { origClearInterval(id); };
function fileFromCommand(cmd) {
  for (const tok of String(cmd || '').trim().split(/\s+/)) {
    const s = tok.replace(/["']/g, '').replace(/^\.\//, '');
    if (/\.(js|mjs|cjs|ts)$/i.test(s)) return s;
  }
  return '';
}
function entryFile(dir) {
  // 1) Entry chosen in LeafHost (bot.json), e.g. src/index.js.
  const meta = readJson(path.join(dir, 'bot.json'), null);
  if (meta && meta.entry) {
    const f = path.join(dir, meta.entry);
    if (fs.existsSync(f) && /\.(js|mjs|cjs|ts)$/i.test(f)) {
      return { file: f, ts: f.endsWith('.ts') };
    }
  }
  // 2) package.json main / scripts.start, Procfile.
  const pkg = readJson(path.join(dir, 'package.json'), null);
  const fromPkg = pkg && (pkg.main || fileFromCommand(pkg.scripts && pkg.scripts.start));
  if (fromPkg) {
    const f = path.join(dir, fromPkg);
    if (fs.existsSync(f)) return { file: f, ts: f.endsWith('.ts') };
  }
  try {
    const proc = fs.readFileSync(path.join(dir, 'Procfile'), 'utf8');
    for (const line of proc.split('\n')) {
      const f = fileFromCommand(line.slice(line.indexOf(':') + 1));
      if (f && fs.existsSync(path.join(dir, f))) {
        return { file: path.join(dir, f), ts: f.endsWith('.ts') };
      }
    }
  } catch (e) {}
  // 3) Known structured locations.
  const candidates = ['index.ts', 'index.js', 'bot.ts', 'bot.js', 'main.ts',
    'main.js', 'app.js', 'server.js', 'src/index.ts', 'src/index.js',
    'src/bot.ts', 'src/bot.js', 'src/main.ts', 'src/main.js',
    'app/index.js', 'bot/index.js'];
  for (const cand of candidates) {
    const f = path.join(dir, cand);
    if (fs.existsSync(f)) return { file: f, ts: cand.endsWith('.ts') };
  }
  return null;
}
function compileTs(dir, entryFilePath) {
  // Transpile every .ts file, preserving the folder structure, so
  // relative imports (./commands/hello, ../utils/text) keep working.
  const sucrase = require(path.join(__dirname, 'sucrase'));
  const buildDir = path.join(dir, '.leafhost-build');
  const skip = new Set(['node_modules', '.leafhost-build', '.leafhost-packages', '.git']);
  function walk(cur) {
    for (const name of fs.readdirSync(cur)) {
      if (skip.has(name)) continue;
      const full = path.join(cur, name);
      const st = fs.statSync(full);
      if (st.isDirectory()) walk(full);
      else if (name.endsWith('.ts')) {
        const rel = path.relative(dir, full).replace(/\.ts$/, '.js');
        const outFile = path.join(buildDir, rel);
        fs.mkdirSync(path.dirname(outFile), { recursive: true });
        const src = fs.readFileSync(full, 'utf8');
        fs.writeFileSync(outFile,
          sucrase.transform(src, { transforms: ['typescript', 'imports'] }).code);
      } else if (/\.(js|mjs|cjs|json)$/.test(name)) {
        const rel = path.relative(dir, full);
        const outFile = path.join(buildDir, rel);
        fs.mkdirSync(path.dirname(outFile), { recursive: true });
        fs.copyFileSync(full, outFile);
      }
    }
  }
  walk(dir);
  return path.join(buildDir,
    path.relative(dir, entryFilePath).replace(/\.ts$/, '.js'));
}
function clearBotCache(dir) {
  // Fresh code on the next start: drop every cached module loaded
  // from this bot's folder (entry, local modules, its node_modules,
  // and compiled TypeScript output under .leafhost-build).
  const prefix = dir.endsWith(path.sep) ? dir : dir + path.sep;
  for (const key of Object.keys(require.cache)) {
    if (key.startsWith(prefix)) delete require.cache[key];
  }
}
function stopBot(botId) {
  const st = running.get(botId);
  if (!st) return false;
  // Mark stopped first: shouldStop() turns true for the old instance
  // at once, and a late crash report from it is generation-stale. The id
  // stays in `stopping` until the stop hook settles (bounded 5s), and
  // startBot refuses meanwhile: total polling cancel before any restart.
  running.delete(botId);
  stopping.add(botId);
  // Clear every timer this instance created: interval/timeout bots
  // stop here even when they export no stop() hook.
  if (st.timers) {
    for (const id of st.timers) {
      origClearTimeout(id);
      origClearInterval(id);
    }
    st.timers.clear();
  }
  writeState();
  let settled = false;
  const done = () => {
    if (settled) return;
    settled = true;
    stopping.delete(botId);
    clearBotCache(st.dir);
    writeState();
    schedulePoll(); // desired bot (restart) starts at once, not on poll
  };
  const timer = origSetTimeout(done, 5000);
  if (timer.unref) timer.unref();
  if (typeof st.stopHook === 'function') {
    try {
      // Run inside the bot's async context so leafhost.env/botDir and
      // console routing resolve to this bot inside the hook.
      const p = als.run({ botId, env: st.env, dir: st.dir, gen: st.gen },
        () => st.stopHook());
      if (p && typeof p.then === 'function') {
        p.then(() => { origClearTimeout(timer); done(); },
               e => {
                 log(botId, 'WARN',
                   'Bot stop function reported an error: ' + (e && e.message));
                 origClearTimeout(timer); done();
               });
      } else {
        origClearTimeout(timer); done();
      }
    } catch (e) {
      log(botId, 'WARN', 'Bot stop function reported an error: ' +
        (e && e.message));
      origClearTimeout(timer); done();
    }
  } else {
    origClearTimeout(timer); done();
  }
  return true;
}
function startBot(botId) {
  if (running.has(botId) || stopping.has(botId)) return;
  const dir = path.join(BOTS, botId);
  const entry = entryFile(dir);
  if (!entry) { log(botId, 'ERROR', 'No entry file found (index.js, src/index.js, package.json main). Choose an entry in bot Overview.'); errors[botId] = 'no entry file'; writeState(); return; }
  try { fs.unlinkSync(path.join(dir, '.stop')); } catch (e) {}
  const env = readEnv(dir);
  const gen = ++nextGen;
  const st = { startedAt: Date.now(), restarts: 0, env, dir, gen,
    file: entry.file, stopHook: null, timers: new Set() };
  running.set(botId, st);
  delete errors[botId];
  writeState();
  log(botId, 'INFO', 'Node bot started (' + path.relative(dir, entry.file) + ').');
  als.run({ botId, env, dir, gen }, () => {
    try {
      for (const k of Object.keys(env)) process.env[k] = env[k];
      process.env.LEAFHOST_PERF = perfMode;
      process.chdir(dir);
      // Project node_modules must resolve even for compiled TS output.
      try {
        const Module = require('module');
        const nm = path.join(dir, 'node_modules');
        if (!Module.globalPaths.includes(nm)) Module.globalPaths.push(nm);
        if (process.env.NODE_PATH !== nm) {
          process.env.NODE_PATH = nm;
          Module._initPaths();
        }
      } catch (e) {}
      const file = entry.ts ? compileTs(dir, entry.file) : entry.file;
      st.file = file;
      clearBotCache(dir);
      const mod = require(file);
      // Stop contract: module.exports = { stop } (or a default export
      // with stop, or onStop). Templates stop Telegraf polling /
      // destroy the discord.js client from here.
      const hook = mod && (mod.stop || mod.onStop ||
        (mod.default && (mod.default.stop || mod.default.onStop)));
      if (typeof hook === 'function') st.stopHook = hook;
      if (mod && typeof mod.start === 'function') {
        const p = mod.start();
        if (p && typeof p.catch === 'function') {
          p.catch(e => botCrashed(botId, e, gen));
        }
      }
    } catch (e) { botCrashed(botId, e, gen); }
  });
}
function botCrashed(botId, e, gen) {
  const st = running.get(botId);
  // A crash from a replaced/stopped instance must not kill the
  // newer run or schedule an auto-restart for it.
  if (gen != null && (!st || st.gen !== gen)) return;
  const restarts = st ? st.restarts : 0;
  running.delete(botId);
  if (st) clearBotCache(st.dir);
  errors[botId] = String(e && e.stack ? e.stack : (e && e.message ? e.message : e));
  // Full stack trace, one formal ERROR line per frame, so Copy error
  // in the app captures the complete crash.
  for (const line of errors[botId].split('\n')) {
    if (line.trim()) log(botId, 'ERROR', line);
  }
  writeState();
  if (desiredSet.has(botId) && restarts < 5) {
    const delay = Math.min(60, Math.pow(2, restarts + 1)) * 1000;
    log(botId, 'WARN', 'Bot crashed. Automatic restart ' + (restarts + 1) +
      ' of 5 in ' + (delay / 1000) + ' seconds. Use Copy error in Logs ' +
      'to copy the full error.');
    origSetTimeout(() => {
      if (!desiredSet.has(botId)) return;
      // Already running again (manual start/restart beat the backoff):
      // do not restart it a second time.
      if (running.has(botId) || stopping.has(botId)) return;
      startBot(botId);
      const cur = running.get(botId);
      if (cur) cur.restarts = restarts + 1;
    }, delay);
  }
}
process.on('uncaughtException', e => {
  const s = als.getStore();
  if (s) botCrashed(s.botId, e, s.gen);
  else { log('leafhost', 'ERROR', 'Node supervisor error: ' + (e && e.message)); writeState(); }
});
process.on('unhandledRejection', e => {
  const s = als.getStore();
  if (s) botCrashed(s.botId, e instanceof Error ? e : new Error(String(e)), s.gen);
  else log('leafhost', 'ERROR', 'Node unhandled rejection: ' + String(e));
});

let pollTimer = null;
function schedulePoll(delayMs) {
  if (pollTimer) return; // debounce bursts of file events into one poll
  pollTimer = origSetTimeout(() => { pollTimer = null; poll(); },
    delayMs == null ? 5 : delayMs);
  if (pollTimer.unref) pollTimer.unref();
}
function poll() {
  let desired;
  try {
    desired = JSON.parse(fs.readFileSync(DESIRED, 'utf8'));
  } catch (e) {
    if (fs.existsSync(DESIRED)) {
      // Half-written desired file (watch fired mid-write): keep the
      // previous desired set, never read it as "stop everything",
      // and retry shortly. The fallback poll covers a corrupt file.
      try {
        if (Date.now() - fs.statSync(DESIRED).mtimeMs < 1000) schedulePoll(25);
      } catch (ignored) {}
      return;
    }
    desired = { bots: [] };
  }
  if (desired.perf) perfMode = desired.perf;
  desiredSet = new Set(desired.bots || []);
  // Restart markers first: stop the old instance totally; the fresh
  // instance starts on a later poll only after the stop hook settles
  // (stopping set), never overlapping two pollers. Marker consumed either way.
  for (const id of desiredSet) {
    const marker = path.join(BOTS, id, '.restart');
    if (fs.existsSync(marker)) {
      try { fs.unlinkSync(marker); } catch (e) {}
      log(id, 'INFO', 'Restarting bot.');
      stopBot(id);
    }
  }
  for (const id of desiredSet) {
    if (!running.has(id) && !stopping.has(id)) startBot(id);
  }
  for (const id of Array.from(running.keys())) {
    if (!desiredSet.has(id)) {
      // Stale restart marker for a stopped bot: consume it so a
      // later start is a plain start, not an immediate restart.
      try { fs.unlinkSync(path.join(BOTS, id, '.restart')); } catch (e) {}
      stopBot(id);
    }
  }
}
// Event-driven desired/marker changes (V0.5.1): watch the files
// directory for node-desired.json (written atomically by the main
// process) and the bots tree for .restart/.stop markers, so start,
// stop and restart react in milliseconds instead of on a 100ms poll.
// fs.watch recursive is supported on Linux/Android; any watcher
// failure leaves the slower fallback poll in charge. writeState is
// already called immediately on every start/stop/crash/hook settle.
let botsWatcher = null;
function setupWatchers() {
  try {
    const w = fs.watch(FILES, (event, filename) => {
      if (!filename || filename === 'node-desired.json') schedulePoll();
    });
    if (w.unref) w.unref();
    w.on('error', () => {});
  } catch (e) {}
  if (!botsWatcher) {
    try {
      botsWatcher = fs.watch(BOTS, { recursive: true }, (event, filename) => {
        if (filename && /(^|[\\/])\.(restart|stop)$/.test(filename)) {
          schedulePoll();
        }
      });
      if (botsWatcher.unref) botsWatcher.unref();
      botsWatcher.on('error', () => { botsWatcher = null; });
    } catch (e) { botsWatcher = null; }
  }
}
log('leafhost', 'OK', 'Node ' + process.version + ' engine ready.');
writeState();
poll();
setupWatchers();
setInterval(() => { if (!botsWatcher) setupWatchers(); poll(); }, 250);
setInterval(writeState, 2000);
// Keep event loop alive even with zero bots.
setInterval(() => {}, 60000);
