"""LeafHost Python bot runner (Chaquopy, bundled + pip-installed packages).

Each bot runs in its own thread inside the single embedded CPython
interpreter. Stop is cooperative: templates check LEAFHOST_STOP, and
user code can do the same. A bot that ignores the stop flag keeps its
thread until it returns or the app process is restarted (Force Restart
Engine in Settings restarts the app process).
"""

import json
import os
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
