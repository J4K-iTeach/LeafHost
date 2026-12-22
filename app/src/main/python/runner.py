"""LeafHost Python bot runner (Chaquopy, bundled + pip-installed packages).

Each bot runs in its own thread inside the single embedded CPython
interpreter. Stop is cooperative: templates check LEAFHOST_STOP, and
user code can do the same. A bot that ignores the stop flag keeps its
thread until it returns or the app process is restarted (Force Restart
Engine in Settings restarts the app process).
"""

import json
import os
import signal
import runpy
import sys
import threading
import traceback

_bots = {}          # bot_id -> {"stop": Event, "thread": Thread}
_lock = threading.Lock()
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


def _emit(callback, bot_id, level, message):
    try:
        callback.onLog(bot_id, level, str(message))
    except Exception:
        pass


def _install_router():
    global _router_installed
    if _router_installed:
        return
    sys.stdout = _LogRouter(sys.stdout, "INFO")
    sys.stderr = _LogRouter(sys.stderr, "ERROR")
    _router_installed = True


def is_running(bot_id):
    with _lock:
        entry = _bots.get(bot_id)
        return bool(entry and entry["thread"].is_alive())


def running_ids():
    with _lock:
        return [bid for bid, e in _bots.items() if e["thread"].is_alive()]


def stop_bot(bot_id):
    with _lock:
        entry = _bots.get(bot_id)
    if entry:
        entry["stop"].set()
        return True
    return False


def start_bot(bot_id, folder, env_json, callback, entry="main.py"):
    """Start the entry file inside a structured bot project folder."""
    _install_router()
    _install_signal_guards()
    with _lock:
        existing = _bots.get(bot_id)
        if existing and existing["thread"].is_alive():
            return False
        stop_event = threading.Event()
        thread = threading.Thread(
            target=_run,
            args=(bot_id, folder, env_json, callback, stop_event, entry),
            name="leafhost-" + bot_id,
            daemon=True,
        )
        _bots[bot_id] = {"stop": stop_event, "thread": thread}
    thread.start()
    return True


def _run(bot_id, folder, env_json, callback, stop_event, entry="main.py"):
    _install_signal_guards()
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
        if stop_event.is_set():
            _emit(callback, bot_id, "WARN", "Bot stopped")
        else:
            _emit(callback, bot_id, "OK", "Bot finished")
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
        try:
            callback.onExit(bot_id, error)
        except Exception:
            pass
