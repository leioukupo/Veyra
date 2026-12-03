"""Read codex's own session records on this machine.

The pen asks "what conversations does codex already have here?" -- the answer is
the rollout journal the CLI / app-server writes under `~/.codex/sessions`, so this
module only reads files (no protocol assumptions, nothing installed).

Two calls:
  list_sessions(cfg, limit, workdir)    -> newest-first summaries
  session_detail(cfg, ident, max_msgs) -> one session's messages + tool calls

File layout (codex 0.1xx): sessions/YYYY/MM/DD/rollout-<ts>-<thread>[_<n>].jsonl
with one JSON object per line: session_meta / turn_context / response_item /
event_msg. `response_item` carries the messages and function calls.
"""
from collections import deque
import json
import os
import re
import shutil
import time

# ignore injected harness context when picking a human-readable title
NOISE = re.compile(r"<(environment_context|codex_apps_client_time_context|"
                   r"user_instructions|system_instructions)[^>]*>", re.I)
TS_FMT = "%Y-%m-%dT%H:%M:%S"


def sessions_root(cfg):
    """Where codex keeps its rollouts: $CODEX_HOME/sessions (or the config path)."""
    home = (cfg.get("codex_home") or "").strip()
    if not home:
        home = os.environ.get("CODEX_HOME") or os.path.expanduser("~/.codex")
    home = os.path.expanduser(home)
    roots = [os.path.join(home, "sessions"), os.path.join(home, "archived_sessions")]
    return [r for r in roots if os.path.isdir(r)]


def _clean(text, limit):
    t = NOISE.split(text)[0].strip()
    t = " ".join(t.split())
    return t[:limit]


def _text_of(payload):
    out = []
    for c in (payload.get("content") or []):
        if isinstance(c, dict) and c.get("text"):
            out.append(c["text"])
    return "\n".join(out)


def _scan(path, want_title=True, max_lines=6000):
    """One pass: metadata + a title + rough counts. Cheap enough for a few hundred files."""
    meta, title, msgs, calls, tasks, ended = {}, "", 0, 0, 0, 0
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            for n, line in enumerate(f):
                if n > max_lines:
                    break
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                ts = o.get("timestamp") or ""
                if ts:
                    ended = _epoch(ts) or ended
                t = o.get("type")
                p = o.get("payload") or {}
                if t == "session_meta" and not meta:
                    meta = p
                elif t == "response_item" and p.get("type") == "message":
                    role = p.get("role")
                    txt = _text_of(p)
                    if role == "assistant":
                        msgs += 1
                    elif role == "user" and not title and want_title:
                        cand = _clean(txt, 120)
                        if cand:
                            title = cand
                elif t == "response_item" and p.get("type") == "function_call":
                    calls += 1
                elif t == "event_msg" and p.get("type") == "task_started":
                    tasks += 1
    except Exception:
        pass
    return meta, title, msgs, calls, tasks, ended


def _epoch(iso):
    if not iso:
        return 0
    try:
        return int(time.mktime(time.strptime(iso[:19], TS_FMT)))
    except Exception:
        return 0


def _ident(path, meta):
    tid = (meta or {}).get("id") or (meta or {}).get("session_id") or ""
    if tid:
        return tid
    m = re.search(r"rollout-.{19}-([0-9a-f-]{36})", os.path.basename(path))
    return m.group(1) if m else os.path.basename(path)


def list_sessions(cfg, limit=30, workdir=""):
    """Newest-first list of the codex conversations recorded on this machine."""
    limit = max(1, min(int(limit or 30), 200))
    workdir = (workdir or "").strip()
    rows = []
    for root in sessions_root(cfg):
        archived = "archived" in root
        for dirpath, _, names in os.walk(root):
            for n in names:
                if not n.endswith(".jsonl"):
                    continue
                path = os.path.join(dirpath, n)
                try:
                    st = os.stat(path)
                except Exception:
                    continue
                meta, title, msgs, calls, tasks, ended = _scan(path)
                cwd = meta.get("cwd") or ""
                if workdir and cwd != workdir:
                    continue
                started = _epoch(meta.get("timestamp") or "") or int(st.st_mtime)
                rows.append({
                    # key is the unique file stem: a resumed session reuses its
                    # session id across several rollouts, so id alone is ambiguous
                    "key": os.path.splitext(n)[0],
                    "id": _ident(path, meta),
                    "session_id": meta.get("session_id") or "",
                    "title": title or "(无标题)",
                    "cwd": cwd,
                    "source": meta.get("source") or "",
                    "originator": meta.get("originator") or "",
                    "cli": meta.get("cli_version") or "",
                    "model": meta.get("model") or meta.get("model_provider") or "",
                    "turns": tasks or msgs,
                    "calls": calls,
                    "bytes": int(st.st_size),
                    "started": started,
                    "updated": int(st.st_mtime),
                    "archived": archived,
                })
    rows.sort(key=lambda r: -r["updated"])
    return rows[:limit]


def find_file(cfg, ident):
    """File stem (the unique key), an exact session id, or a unique id prefix.

    A resumed session shares one session id across several rollouts: then the
    newest file wins instead of refusing to guess.
    """
    ident = (ident or "").strip()
    if not ident:
        return None
    hits = []
    for root in sessions_root(cfg):
        for dirpath, _, names in os.walk(root):
            for n in names:
                if not n.endswith(".jsonl"):
                    continue
                path = os.path.join(dirpath, n)
                stem = n[:-6]
                if stem == ident or n == ident or n == ident + ".jsonl":
                    return path
                base = _ident(path, {})
                if base == ident or (len(ident) >= 8 and (base.startswith(ident)
                                                         or stem.find(ident) >= 0)):
                    hits.append(path)
    if not hits:
        return None
    return max(hits, key=lambda p: os.path.getmtime(p))


def _safe_path(cfg, ident):
    """Only ever touch a .jsonl inside the sessions roots -- a key that escapes
    (or names something else on disk) is refused, not resolved."""
    path = find_file(cfg, ident)
    if not path:
        return None, "no such codex session"
    real = os.path.realpath(path)
    if not real.endswith(".jsonl"):
        return None, "not a session file"
    for root in sessions_root(cfg):
        if real.startswith(os.path.realpath(root) + os.sep):
            return real, None
    return None, "path is outside the sessions directory"


def archive_session(cfg, ident):
    """Move the rollout into archived_sessions/, keeping its dated subpath.

    The pen's list still shows it (flagged 已归档) -- that is what codex itself
    does with a session you archive, and nothing is lost.
    """
    path, err = _safe_path(cfg, ident)
    if err:
        return {"ok": False, "error": err}
    roots = sessions_root(cfg)
    src_root = None
    for r in roots:
        if path.startswith(os.path.realpath(r) + os.sep):
            src_root = os.path.realpath(r)
            break
    if src_root is None:
        return {"ok": False, "error": "unknown session root"}
    if "archived" in os.path.basename(src_root):
        return {"ok": True, "already": True, "path": path}
    home = os.path.dirname(src_root)
    dst_root = os.path.join(home, "archived_sessions")
    rel = os.path.relpath(path, src_root)
    dst = os.path.join(dst_root, rel)
    try:
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        stem, ext = os.path.splitext(dst)
        n = 1
        while os.path.exists(dst):
            n += 1
            dst = "%s.%d%s" % (stem, n, ext)
        shutil.move(path, dst)
    except Exception as e:
        return {"ok": False, "error": repr(e)}
    return {"ok": True, "path": dst, "from": path}


def delete_session(cfg, ident):
    """Delete the rollout file. Permanent -- the pen asks twice before sending."""
    path, err = _safe_path(cfg, ident)
    if err:
        return {"ok": False, "error": err}
    try:
        os.remove(path)
    except Exception as e:
        return {"ok": False, "error": repr(e)}
    return {"ok": True, "path": path}


def session_detail(cfg, ident, max_msgs=60, skip=0):
    """One window of the conversation: user/assistant messages plus tool calls.

    A long session is read in windows. `skip` = how many items sit before the
    window; **`skip < 0` means "the last `max_msgs` items"**, which is what the pen
    and the web page open with -- a chat is read from its newest part, and earlier
    windows are pulled by scrolling up. Only the window itself is kept in memory
    (a ring buffer in tail mode), while `total` counts every item in the file, so
    the caller can say "已显示 1545-1604 / 共 1604" instead of a vague "showed some".
    """
    path = find_file(cfg, ident)
    if not path:
        return None
    max_msgs = max(4, min(int(max_msgs or 60), 400))
    tail = int(skip or 0) < 0
    skip = 0 if tail else max(0, int(skip or 0))
    need = skip + max_msgs
    meta, _t, _m, _c, _k, ended = _scan(path, want_title=False)
    items, total, first_user = [], 0, ""
    buf = deque(maxlen=max_msgs) if tail else None

    def take(o, role, txt):
        """Count every item; keep only the ones inside the requested window."""
        nonlocal total, first_user
        total += 1
        if role == "user" and not first_user:
            first_user = txt          # the title must not move with the window
        entry = {"role": role, "text": txt, "ts": _epoch(o.get("timestamp") or "")}
        if buf is not None:
            buf.append(entry)         # ends up holding the LAST max_msgs items
        elif skip < total <= need:
            items.append(entry)

    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            for line in f:
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                t = o.get("type")
                p = o.get("payload") or {}
                if t == "response_item" and p.get("type") == "message":
                    role = p.get("role")
                    if role not in ("user", "assistant"):
                        continue
                    txt = _clean(_text_of(p), 4000)
                    if not txt:
                        continue
                    take(o, role, txt)
                elif t == "response_item" and p.get("type") == "function_call":
                    take(o, "tool",
                         str(p.get("name", "?")) + " " + str(p.get("arguments") or "")[:160])
    except Exception:
        pass
    if buf is not None:
        items = list(buf)
        skip = max(0, total - len(items))
    st = os.stat(path)
    return {
        "id": _ident(path, meta),
        "title": _clean(first_user or meta.get("cwd") or "", 120),
        "cwd": meta.get("cwd") or "",
        "source": meta.get("source") or "",
        "cli": meta.get("cli_version") or "",
        "model": meta.get("model") or meta.get("model_provider") or "",
        "started": _epoch(meta.get("timestamp") or "") or int(st.st_mtime),
        "updated": int(st.st_mtime),
        "bytes": int(st.st_size),
        "ended": ended,
        "messages": items,
        # paging: scroll up asks with skip = skip - window, scroll down with
        # skip = skip + count; both are absolute indexes into the session
        "skip": skip,
        "count": len(items),
        "total": total,
        "has_before": skip > 0,
        "has_more": total > skip + len(items),
        "truncated": total > skip + len(items),   # older callers read this one
    }
