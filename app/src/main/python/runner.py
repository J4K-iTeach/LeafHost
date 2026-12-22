"""LeafHost Python bot runner (Chaquopy, bundled + pip-installed packages).

Each bot runs in its own thread inside the single embedded CPython
interpreter. Stop is cooperative: templates check LEAFHOST_STOP, and
user code can do the same. A bot that ignores the stop flag keeps its
thread until it returns or the app process is restarted (Force Restart
Engine in Settings restarts the app process).

Single-instance rule (V0.4.6): start_bot NEVER replaces a live or
still-exiting instance. The claim is registered under the lock before
the thread starts, stop_bot records the stopped generation (so a launch
claim that raced ahead of a stop can never register afterwards) and
joins the bot thread, and restart waits for the old thread to exit
before the new instance is claimed. Two instances of one bot therefore
never poll Telegram/Discord at the same time (no Conflict storm).
"""

import gc
import json
import os
import signal
import runpy
import sys
import threading
import traceback

_bots = {}          # bot_id -> {"stop": Event, "thread": Thread,
                    #            "generation": int, "state": str,
                    #            "exited": Event}
_lock = threading.Lock()
_stopped_generation = {}  # bot_id -> highest generation a stop cancelled
_conflict_counts = {}     # bot_id -> suppressed Telegram Conflict lines
_thread_bot = {}    # thread ident -> (bot_id, callback)
_router_installed = False


class _LogRouter:
    """Routes print()/stderr from bot threads to that bot's log bridge."""

    def __init__(self, fallback, level):
        self._fallback = fallback
        self._level = level
        self._buffers = {}

    def write(self, text):
        if not text:
            return 0
        ident = threading.get_ident()
        target = _thread_bot.get(ident)
        if target is None:
            try:
                self._fallback.write(text)
            except Exception:
                pass
            return len(text)
        bot_id, callback = target
        buf = self._buffers.get(ident, "") + text
        if len(buf) > 65536 and "\n" not in buf:
            buf = buf[-8192:]  # one endless line cannot eat RAM
        while "\n" in buf:
            line, buf = buf.split("\n", 1)
            if line.strip():
                _emit(callback, bot_id, self._level, line.rstrip())
        self._buffers[ident] = buf
        return len(text)

    def flush(self):
        ident = threading.get_ident()
        buf = self._buffers.pop(ident, "")
        target = _thread_bot.get(ident)
        if buf.strip() and target is not None:
            _emit(target[1], target[0], self._level, buf.rstrip())
        try:
            self._fallback.flush()
        except Exception:
            pass

    def isatty(self):
        return False


# ---- signal guards for non-main bot threads -------------------------------
# Bots run in worker threads of the shared embedded interpreter, never in
# the main thread. CPython only allows signal.set_wakeup_fd / signal.signal
# in the main thread, and asyncio's Unix loop raises RuntimeError from
# add_signal_handler elsewhere -- which crashed python-telegram-bot's
# run_polling() (and can hit discord.py / pyrogram / telethon) on device.
# These thread-aware guards are installed once for the whole interpreter:
# calls from the main thread behave exactly as stock, calls from a bot
# thread become safe no-ops. They are deliberately NOT restored per bot,
# because other bots may still be running in the shared interpreter.
# Stopping a bot still works through the LEAFHOST_STOP event, not signals.
_signal_guards_installed = False


def _is_main_thread():
    return threading.current_thread() is threading.main_thread()


def _install_signal_guards():
    global _signal_guards_installed
    if _signal_guards_installed:
        return
    _signal_guards_installed = True
    orig_set_wakeup_fd = signal.set_wakeup_fd
    orig_signal = signal.signal

    def guarded_set_wakeup_fd(fd, *, warn_on_full_buffer=True):
        if not _is_main_thread():
            return -1
        return orig_set_wakeup_fd(fd, warn_on_full_buffer=warn_on_full_buffer)

    def guarded_signal(signalnum, handler):
        if not _is_main_thread():
            # Pretend the previous handler was the default; libraries only
            # use the return value to restore it later, which is also a
            # guarded no-op from a bot thread.
            return signal.SIG_DFL
        return orig_signal(signalnum, handler)

    signal.set_wakeup_fd = guarded_set_wakeup_fd
    signal.signal = guarded_signal
    try:
        import asyncio
        import asyncio.unix_events as unix_events

        loop_cls = unix_events._UnixSelectorEventLoop
        orig_add = loop_cls.add_signal_handler
        orig_remove = loop_cls.remove_signal_handler

        def guarded_add_signal_handler(self, sig, callback, *args):
            if not _is_main_thread():
                return None
            return orig_add(self, sig, callback, *args)

        def guarded_remove_signal_handler(self, sig):
            if not _is_main_thread():
                return False
            return orig_remove(self, sig)

        loop_cls.add_signal_handler = guarded_add_signal_handler
        loop_cls.remove_signal_handler = guarded_remove_signal_handler
    except Exception:
        # No Unix event loop class (e.g. non-POSIX): the signal.* guards
        # above still cover set_wakeup_fd/signal.signal callers.
        pass


# Batched log bridge: print-spam must not make one Chaquopy/Java call
# per line. Lines queue up and a flusher thread delivers them in
# batches (every 50ms or 100 lines; ERROR flushes immediately).
# Identical consecutive lines coalesce into a repeat count here too;
# LogStore on the Java side coalesces/samples again as a second guard.
import collections as _collections

_log_queue = _collections.deque()
_log_queue_lock = threading.Lock()
_log_flusher_started = False
_LOG_QUEUE_CAP = 10000


def _flush_logs():
    while True:
        # Accumulate briefly so identical spam coalesces into one (xN)
        # line instead of many small batches.
        threading.Event().wait(0.05)
        batch = []
        with _log_queue_lock:
            while _log_queue and len(batch) < 5000:
                batch.append(_log_queue.popleft())
        for callback, bot_id, level, message, count in batch:
            try:
                if count > 1:
                    message = message + "  (x" + str(count) + ")"
                callback.onLog(bot_id, level, message)
            except Exception:
                pass
        # Backlog drains back-to-back after the accumulate window.


def _emit(callback, bot_id, level, message):
    global _log_flusher_started
    message = str(message)
    # Telegram Conflict storm guard for existing bots too (templates have
    # their own concise handler): another instance polling the same token
    # must not flood the log with the same error dozens of times.
    if "Conflict" in message and "getUpdates" in message:
        with _lock:
            n = _conflict_counts.get(bot_id, 0) + 1
            _conflict_counts[bot_id] = n
        if n == 1 or n % 30 == 0:
            message = ("WARN Telegram Conflict: another instance is polling "
                       "this token; this instance backs off (x" + str(n) + ")")
            level = "WARN"
        else:
            return
    if len(message) > 2000:
        message = message[:2000] + "..."
    with _log_queue_lock:
        if not _log_flusher_started:
            _log_flusher_started = True
            t = threading.Thread(target=_flush_logs,
                                 name="leafhost-log-flush", daemon=True)
            t.start()
        # Coalesce identical consecutive lines from the same bot.
        if _log_queue:
            last = _log_queue[-1]
            if last[1] == bot_id and last[2] == level and last[3] == message:
                last[4] += 1  # coalesced; delivered once with (xN)
                return
        if len(_log_queue) >= _LOG_QUEUE_CAP and level != "ERROR":
            return  # sampled under extreme flood; bot keeps running
        _log_queue.append([callback, bot_id, level, message, 1])


def _install_router():
    global _router_installed
    if _router_installed:
        return
    sys.stdout = _LogRouter(sys.stdout, "INFO")
    sys.stderr = _LogRouter(sys.stderr, "ERROR")
    _router_installed = True


def _entry_alive(entry):
    """Claimed (starting), running or stopping counts as alive: only a
    fully exited entry may be replaced by a new instance."""
    return bool(entry) and not entry["exited"].is_set()


def is_running(bot_id):
    with _lock:
        return _entry_alive(_bots.get(bot_id))


def running_ids():
    with _lock:
        return [bid for bid, e in _bots.items() if _entry_alive(e)]


def stop_bot(bot_id, generation=0, timeout=5.0):
    """Signal the bot to stop, fence its generation, and JOIN its thread.

    Returns True once no instance of this bot is alive. Joining is
    bounded (default 5s) and happens on the caller's thread; BotEngine
    calls this from a side thread / restart waiter, so the UI already
    showed Stopped/Restarting instantly. A template bot cancels polling
    via its 0.1s watcher + stop_running() and exits almost at once.
    Code ignoring LEAFHOST_STOP keeps its thread past the timeout; the
    entry stays claimed, so no duplicate instance can start meanwhile.
    `generation` is BotEngine's post-stop generation: any launch claim
    at or below it that raced ahead of this stop is refused.
    """
    with _lock:
        entry = _bots.get(bot_id)
        try:
            gen = int(generation or 0)
        except Exception:
            gen = 0
        if gen > _stopped_generation.get(bot_id, -1):
            _stopped_generation[bot_id] = gen
        if entry:
            entry["state"] = "stopping"
    if not entry:
        return True
    entry["stop"].set()
    thread = entry["thread"]
    if thread is not None and thread is not threading.current_thread():
        thread.join(timeout)
    return entry["exited"].is_set()


def is_stopping(bot_id):
    """True while a signalled bot thread is still exiting."""
    with _lock:
        entry = _bots.get(bot_id)
    return bool(_entry_alive(entry) and entry["stop"].is_set())


def wait_stopped(bot_id, timeout=5.0):
    """Join the current entry's thread for up to `timeout` seconds.

    Returns True if no bot thread for this id is alive afterwards.
    Only the thread that was current when this was called is joined.
    """
    with _lock:
        entry = _bots.get(bot_id)
    if entry is None:
        return True
    thread = entry["thread"]
    if thread is threading.current_thread():
        return False
    if thread is not None:
        thread.join(timeout)
    return entry["exited"].is_set()


def _is_current(bot_id, entry):
    with _lock:
        return _bots.get(bot_id) is entry


_perf_tuned = False


def _apply_perf_tuning(mode):
    """Interpreter tuning for spam-heavy bots on a phone CPU.

    Hypersonic: shorter thread-switch interval so many bot threads and
    asyncio handlers interleave smoothly, and lazier GC thresholds so
    message bursts are not paused by constant gen0 collections.
    Applied once; the interpreter is shared by every Python bot.
    """
    global _perf_tuned
    if _perf_tuned:
        return
    _perf_tuned = True
    try:
        if mode == "hypersonic":
            sys.setswitchinterval(0.001)
            gc.set_threshold(2000, 20, 20)
        else:
            sys.setswitchinterval(0.005)
            gc.set_threshold(700, 10, 10)
    except Exception:
        pass


def start_bot(bot_id, folder, env_json, callback, entry="main.py",
              generation=0):
    """Claim and start the one instance of this bot.

    Returns False (no-op) when an instance is already starting, running
    or still stopping, or when a stop already cancelled this generation.
    The claim is registered under the lock BEFORE the thread starts, so
    concurrent start/resume/watchdog calls cannot both pass the check.
    """
    _install_router()
    _install_signal_guards()
    with _lock:
        try:
            gen = int(generation or 0)
        except Exception:
            gen = 0
        if gen and gen <= _stopped_generation.get(bot_id, -1):
            return False  # a stop raced ahead of this launch claim
        existing = _bots.get(bot_id)
        if _entry_alive(existing):
            return False  # single instance: never replace a live bot
        _conflict_counts.pop(bot_id, None)
        stop_event = threading.Event()
        record = {"stop": stop_event, "thread": None,
                  "generation": generation, "state": "starting",
                  "exited": threading.Event()}
        thread = threading.Thread(
            target=_run,
            args=(bot_id, folder, env_json, callback, stop_event, entry,
                  record),
            name="leafhost-" + bot_id,
            daemon=True,
        )
        record["thread"] = thread
        _bots[bot_id] = record
    thread.start()
    return True


def _run(bot_id, folder, env_json, callback, stop_event, entry="main.py",
         record=None):
    _install_signal_guards()
    if record is not None:
        record["state"] = "running"
    _thread_bot[threading.get_ident()] = (bot_id, callback)
    error = ""
    try:
        env = {}
        try:
            env = json.loads(env_json or "{}")
        except Exception:
            env = {}
        # Shared interpreter note: os.environ is process-wide, so BOT_ENV
        # (per-bot globals) is the reliable source; os.environ is set as a
        # convenience for libraries that read it directly.
        for key, value in env.items():
            os.environ[str(key)] = str(value)
        _apply_perf_tuning(env.get("LEAFHOST_PERF", "hypersonic"))
        os.environ["LEAFHOST_BOT_DIR"] = folder
        # pip-installed packages for this bot (Packages tab), then the
        # bot folder itself first so local modules win.
        packages_dir = os.path.join(folder, ".leafhost-packages")
        # Remove other bots' package folders so imports resolve to this
        # bot's installed packages, then put this bot first: entry dir,
        # project folder, pip packages, then bundled site-packages.
        sys.path[:] = [p for p in sys.path
                       if os.path.basename(p.rstrip("/")) != ".leafhost-packages"
                       and p != folder]
        entry_path = os.path.join(folder, entry or "main.py")
        entry_dir = os.path.dirname(entry_path)
        if os.path.isdir(packages_dir):
            sys.path.insert(0, packages_dir)
            # Process .pth files like site-packages does (namespace pkgs).
            try:
                for name in sorted(os.listdir(packages_dir)):
                    if name.endswith(".pth"):
                        with open(os.path.join(packages_dir, name)) as fh:
                            for line in fh:
                                line = line.strip()
                                if line and not line.startswith("#") \
                                        and not line.startswith("import "):
                                    extra = os.path.join(packages_dir, line)
                                    if os.path.isdir(extra) and extra not in sys.path:
                                        sys.path.insert(0, extra)
            except Exception:
                pass
        sys.path.insert(0, folder)
        if entry_dir and entry_dir != folder:
            sys.path.insert(0, entry_dir)
        # Working directory is the project root so relative data paths
        # (data.db, data/, assets) resolve inside the structured project.
        # Note: cwd is process-wide in the shared interpreter; bots should
        # prefer LEAFHOST_BOT_DIR for absolute paths.
        try:
            os.chdir(folder)
        except Exception:
            pass
        try:
            import importlib
            importlib.invalidate_caches()
        except Exception:
            pass
        main_py = entry_path
        if not os.path.isfile(main_py):
            raise FileNotFoundError(
                "Entry file not found: " + str(entry)
                + " (choose another entry in bot Overview)")
        init_globals = {
            "LEAFHOST_STOP": stop_event,
            "LEAFHOST_BOT_DIR": folder,
            "BOT_ENV": env,
            "LEAFHOST_ENTRY": entry,
        }
        _emit(callback, bot_id, "INFO", "Bot started (Python " + sys.version.split()[0] + ", entry " + str(entry) + ")")
        runpy.run_path(main_py, init_globals=init_globals, run_name="__main__")
        # A replaced (stale) instance stays silent: the newer run owns
        # the log and the state now.
        if record is None or _is_current(bot_id, record):
            if not stop_event.is_set():
                _emit(callback, bot_id, "OK", "Bot finished")
            # Stopped case: BotEngine already logged "Bot stopped"
            # immediately when Stop was pressed; do not duplicate it.
    except SystemExit as exc:
        code = exc.code
        if code not in (None, 0):
            error = "SystemExit: " + str(code)
            _emit(callback, bot_id, "ERROR", error)
    except BaseException:
        error = traceback.format_exc()
        for line in error.rstrip().splitlines():
            _emit(callback, bot_id, "ERROR", line)
    finally:
        _thread_bot.pop(threading.get_ident(), None)
        # Generation/identity check: only the current entry reports its
        # exit. A dying instance replaced by an instant restart must
        # not clobber the newer run's state or desired-running entry.
        is_current = record is None or _is_current(bot_id, record)
        if record is not None:
            record["state"] = "exited"
            record["exited"].set()
        if is_current:
            with _lock:
                if record is not None and _bots.get(bot_id) is record:
                    _bots.pop(bot_id, None)
            generation = record.get("generation", 0) if record else 0
            try:
                callback.onExit(bot_id, error, generation)
            except Exception:
                try:
                    callback.onExit(bot_id, error)
                except Exception:
                    pass
