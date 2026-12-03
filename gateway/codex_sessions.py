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

Since 0.17x codex also keeps an index of its own -- `state_<n>.sqlite`, table
`threads` -- and that is what the VS Code Codex panel lists. The journal file is
the source of truth for the conversation body (paginated history), so:

  * the list merges both (index first: titles/flags come from codex, so the pen
    shows exactly what the panel shows, then any journal the index does not know)
  * a row whose journal is missing is a GHOST: codex itself answers
    `thread/read` with "missing source rollout", and the panel shows it as an
    untitled "new chat" that cannot be opened. `stale_rows()` finds them.
"""
from collections import deque
import glob
import json
import os
import re
import shutil
import sqlite3
import time

# ignore injected harness context when picking a human-readable title
NOISE = re.compile(r"<(environment_context|codex_apps_client_time_context|"
                   r"user_instructions|system_instructions)[^>]*>", re.I)
TS_FMT = "%Y-%m-%dT%H:%M:%S"
# item types codex counts as tool activity in its own history store
TOOL_ITEMS = ("commandExecution", "mcpToolCall", "fileChange", "webSearch",
              "collabAgentToolCall", "dynamicToolCall", "toolSearchCall")


def codex_home(cfg):
    home = (cfg.get("codex_home") or "").strip()
    if not home:
        home = os.environ.get("CODEX_HOME") or os.path.expanduser("~/.codex")
    return os.path.expanduser(home)


def sessions_root(cfg):
    """Where codex keeps its rollouts: $CODEX_HOME/sessions (or the config path)."""
    home = codex_home(cfg)
    roots = [os.path.join(home, "sessions"), os.path.join(home, "archived_sessions")]
    return [r for r in roots if os.path.isdir(r)]


def _newest_db(home, prefix):
    """codex names its stores `state_5.sqlite` / `thread_history_1.sqlite`; the
    highest version wins (falling back to mtime when the name carries no number)."""
    best, rank = "", (-1, -1)
    for path in glob.glob(os.path.join(home, prefix + "*.sqlite")):
        m = re.search(r"_(\d+)\.sqlite$", os.path.basename(path))
        num = int(m.group(1)) if m else -1
        try:
            mtime = int(os.path.getmtime(path))
        except Exception:
            mtime = 0
        score = (num, mtime)
        if score > rank:
            rank, best = score, path
    return best


def state_db(cfg):
    return _newest_db(codex_home(cfg), "state_")


def history_db(cfg):
    return _newest_db(codex_home(cfg), "thread_history_")


def _ro(db):
    """A read-only handle with a short lock wait -- codex writes these constantly."""
    if not db:
        return None
    try:
        con = sqlite3.connect(db, timeout=2.0)
        con.row_factory = None
        con.execute("PRAGMA query_only=1")
        return con
    except Exception:
        return None


def index_rows(cfg):
    """codex's own thread index: one dict per conversation the panel would list.
    None (not []) when there is no usable index, so callers can tell 'no index'
    from 'index says nothing'."""
    con = _ro(state_db(cfg))
    if con is None:
        return None
    try:
        cols = [r[1] for r in con.execute("pragma table_info(threads)")]
        if "rollout_path" not in cols:
            return None
        want = ["id", "rollout_path", "archived", "title", "preview", "name",
                "first_user_message", "cwd", "source", "originator", "cli_version",
                "model", "model_provider", "created_at", "updated_at", "tokens_used",
                "history_mode", "recency_at"]
        have = [c for c in want if c in cols]
        return [dict(zip(have, row))
                for row in con.execute("select %s from threads" % ",".join(have))]
    except Exception:
        return None
    finally:
        con.close()


def history_counts(cfg):
    """thread_id -> (turns, tool calls) straight from codex's history store, which
    beats re-reading a 20 MB journal for a summary line."""
    con = _ro(history_db(cfg))
    if con is None:
        return {}
    out = {}
    try:
        for tid, n in con.execute("select thread_id, count(*) from thread_turns"
                                  " group by thread_id"):
            out.setdefault(tid, [0, 0])[0] = n
        marks = ",".join("?" * len(TOOL_ITEMS))
        for tid, n in con.execute("select thread_id, count(*) from thread_items"
                                  " where item_type in (%s) group by thread_id" % marks,
                                  TOOL_ITEMS):
            out.setdefault(tid, [0, 0])[1] = n
    except Exception:
        pass
    finally:
        con.close()
    return {k: (v[0], v[1]) for k, v in out.items()}


def _journals(cfg):
    """Every rollout journal on disk: realpath -> (path, archived, stat)."""
    out = {}
    for root in sessions_root(cfg):
        archived = "archived" in os.path.basename(root)
        for dirpath, _, names in os.walk(root):
            for n in names:
                if not n.endswith(".jsonl"):
                    continue
                path = os.path.join(dirpath, n)
                try:
                    st = os.stat(path)
                except Exception:
                    continue
                out[os.path.realpath(path)] = (path, archived, st)
    return out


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
    """Newest-first list of the codex conversations recorded on this machine.

    codex's own index (`threads`) is read first: title, cwd, the archived flag and
    the turn/tool counts then match what that machine's Codex panel shows, instead
    of the pen inventing its own title. Journals the index does not know about
    (hand-copied rollouts, an index from another codex build) are still added by
    scanning the files, so nothing disappears from the list.
    """
    limit = max(1, min(int(limit or 30), 200))
    workdir = (workdir or "").strip()
    journals = _journals(cfg)
    counts = history_counts(cfg)
    rows, seen = [], set()
    for r in (index_rows(cfg) or []):
        real = os.path.realpath(r.get("rollout_path") or "")
        hit = journals.get(real)
        if hit is None:
            continue                     # ghost: see stale_rows()
        path, in_archive, st = hit
        seen.add(real)
        tid = r.get("id") or ""
        cwd = r.get("cwd") or ""
        if workdir and cwd != workdir:
            continue
        title = _clean(r.get("name") or r.get("preview")
                       or r.get("first_user_message") or r.get("title") or "", 120)
        turns, calls = counts.get(tid, (0, 0))
        meta = {}
        if not title or not turns:
            meta, t_title, msgs, scalls, tasks, _e = _scan(path)
            title = title or t_title
            turns = turns or tasks or msgs
            calls = calls or scalls
            if not cwd:
                cwd = meta.get("cwd") or ""
        started = int(r.get("created_at") or 0) or int(st.st_mtime)
        rows.append({
            # key is the unique file stem: a resumed session reuses its
            # session id across several rollouts, so id alone is ambiguous
            "key": os.path.basename(real)[:-6],
            "id": tid or _ident(path, meta),
            "session_id": tid,
            "title": title or "(无标题)",
            "cwd": cwd,
            "source": r.get("source") or meta.get("source") or "",
            "originator": r.get("originator") or meta.get("originator") or "",
            "cli": r.get("cli_version") or meta.get("cli_version") or "",
            "model": r.get("model") or r.get("model_provider")
                     or meta.get("model") or meta.get("model_provider") or "",
            "turns": turns,
            "calls": calls,
            "bytes": int(st.st_size),
            "started": started,
            "updated": int(r.get("updated_at") or 0) or int(st.st_mtime),
            "archived": bool(r.get("archived")) or in_archive,
        })
    for real, (path, in_archive, st) in journals.items():
        if real in seen:
            continue
        meta, title, msgs, calls, tasks, ended = _scan(path)
        cwd = meta.get("cwd") or ""
        if workdir and cwd != workdir:
            continue
        started = _epoch(meta.get("timestamp") or "") or int(st.st_mtime)
        rows.append({
            "key": os.path.basename(real)[:-6],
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
            "archived": in_archive,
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


def journal_path(cfg, key):
    """Exact journal path for a list key (the file stem); "" when not on disk."""
    key = (key or "").strip()
    if not key:
        return ""
    want = key if key.endswith(".jsonl") else key + ".jsonl"
    for real, (path, _arch, _st) in _journals(cfg).items():
        if os.path.basename(real) == want:
            return path
    return ""


def thread_id_for(cfg, key):
    """The index id of THIS journal -- "" when it has no index row.

    Strict on purpose. A resumed session keeps its thread id in every rollout it
    ever wrote, so guessing the id from a filename could hand codex the id of a
    LIVE thread when the user pointed at an old, unindexed journal of the same
    conversation. Only the row that names this exact file counts; a row found by
    file name alone is accepted only when it is unambiguous.
    """
    key = (key or "").strip()
    if not key:
        return ""
    want = key if key.endswith(".jsonl") else key + ".jsonl"
    path = journal_path(cfg, key)
    rows = index_rows(cfg) or []
    if path:
        real = os.path.realpath(path)
        for r in rows:
            if os.path.realpath(r.get("rollout_path") or "") == real:
                return r.get("id") or ""
    hits = [(r.get("id") or "") for r in rows
            if os.path.basename(r.get("rollout_path") or "") == want]
    hits = [h for h in hits if h]
    return hits[0] if len(hits) == 1 else ""


def stale_rows(cfg, fresh_s=300):
    """Index rows whose journal is gone: codex lists them but `thread/read` fails
    ("missing source rollout"), which is the untitled ghost chat in the panel.

    Rows touched in the last `fresh_s` seconds are left alone (codex may be
    mid-write), and so is any row whose file still exists somewhere under the
    session roots -- that is a move (archive), not a deletion.
    """
    idx = index_rows(cfg)
    if not idx:
        return []
    names = set(os.path.basename(p) for p in _journals(cfg))
    now = time.time()
    out = []
    for r in idx:
        path = r.get("rollout_path") or ""
        if not path or os.path.exists(path):
            continue
        if os.path.basename(path) in names:
            continue
        mode = r.get("history_mode") or "paginated"
        if mode != "paginated":
            continue
        updated = int(r.get("updated_at") or 0)
        if now - updated < fresh_s:
            continue
        out.append({"id": r.get("id") or "", "path": path,
                    "title": _clean(r.get("preview")
                                    or r.get("first_user_message") or "", 60),
                    "cwd": r.get("cwd") or "", "updated": updated})
    return [r for r in out if r["id"]]


def _rw(db):
    if not db:
        return None
    try:
        con = sqlite3.connect(db, timeout=3.0)
        con.execute("PRAGMA busy_timeout=3000")
        return con
    except Exception:
        return None


def index_is_archived(cfg, tid):
    """Did codex really mark it archived? Trust the index, not the reply."""
    if not tid:
        return False
    for r in (index_rows(cfg) or []):
        if r.get("id") == tid:
            return bool(r.get("archived"))
    return False


def index_has(cfg, tid):
    """Still indexed? codex usually drops the row itself; a build that does not
    must not leave the ghost behind, so callers check instead of trusting."""
    if not tid:
        return False
    for r in (index_rows(cfg) or []):
        if r.get("id") == tid:
            return True
    return False


def index_remove(cfg, ids):
    """Drop codex's index rows for these threads (and their history rows).

    Only used when codex could not do the delete itself (exec-mode agent, an old
    codex without thread/delete). Deleting just the journal file is what produced
    the untitled ghost chats, so the index has to go with it.
    """
    ids = [str(i) for i in (ids or []) if i]
    if not ids:
        return 0
    marks = ",".join("?" * len(ids))
    removed = 0
    con = _rw(state_db(cfg))
    if con is not None:
        try:
            for table, col in (("threads", "id"), ("thread_read_receipts", "thread_id"),
                               ("thread_spawn_edges", "parent_thread_id"),
                               ("thread_spawn_edges", "child_thread_id")):
                try:
                    cur = con.execute("delete from %s where %s in (%s)"
                                      % (table, col, marks), ids)
                    if table == "threads":
                        removed += int(cur.rowcount or 0)
                except Exception:
                    pass
            con.commit()
        except Exception:
            pass
        finally:
            con.close()
    con = _rw(history_db(cfg))
    if con is not None:
        try:
            for table in ("thread_turns", "thread_items", "thread_realtime_items",
                          "thread_history_projection_state"):
                try:
                    con.execute("delete from %s where thread_id in (%s)"
                                % (table, marks), ids)
                except Exception:
                    pass
            con.commit()
        except Exception:
            pass
        finally:
            con.close()
    leg = os.path.join(codex_home(cfg), "session_index.jsonl")
    try:
        if os.path.exists(leg):
            keep, dropped = [], False
            with open(leg, encoding="utf-8", errors="replace") as f:
                for line in f:
                    try:
                        oid = json.loads(line).get("id")
                    except Exception:
                        oid = None
                    if oid in ids:
                        dropped = True
                        continue
                    keep.append(line)
            if dropped:
                tmp = leg + ".veyra.tmp"
                with open(tmp, "w", encoding="utf-8") as f:
                    f.writelines(keep)
                os.replace(tmp, leg)
    except Exception:
        pass
    return removed


def index_archived(cfg, tid, new_path):
    """Keep the index pointed at the moved journal, flagged archived -- what
    codex's own thread/archive does, so the panel neither loses nor dangles it."""
    if not tid:
        return False
    con = _rw(state_db(cfg))
    if con is None:
        return False
    try:
        con.execute("update threads set archived=1, archived_at=?, rollout_path=?"
                    " where id=?", (int(time.time()), new_path, tid))
        con.commit()
        return True
    except Exception:
        return False
    finally:
        con.close()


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
    tid = thread_id_for(cfg, os.path.splitext(os.path.basename(path))[0])
    return {"ok": True, "path": dst, "from": path, "id": tid,
            "index": index_archived(cfg, tid, dst)}


def delete_session(cfg, ident):
    """Journal + codex index row, in that order. Permanent -- the pen asks twice.

    Removing only the file is what left an untitled "new chat" behind on the
    machine that could not be opened; codex still had the thread indexed. The
    agent prefers codex's own thread/delete and only falls back to this.
    """
    path, err = _safe_path(cfg, ident)
    if err:
        return {"ok": False, "error": err}
    tid = thread_id_for(cfg, ident) or thread_id_for(cfg, os.path.basename(path)[:-6])
    try:
        os.remove(path)
    except Exception as e:
        return {"ok": False, "error": repr(e)}
    return {"ok": True, "path": path, "id": tid,
            "index": index_remove(cfg, [tid]) if tid else 0}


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
