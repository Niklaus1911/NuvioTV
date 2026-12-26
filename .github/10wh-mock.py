"""Mock backend (8098) and addon (8099). usage: mock.py backend|addon <port> <mode ok|hang|drop|err|revoked> <latency_ms> <logfile>
Next to the log: ctl.json {"locks": {"1": true}, "profiles": [1, 2]} and, if state.json exists, a small stateful account."""
import json, os, sys, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
role, port, mode, lat, logf = sys.argv[1], int(sys.argv[2]), sys.argv[3], int(sys.argv[4]) / 1000, sys.argv[5]
D = os.path.dirname(logf); CTL, STATE = os.path.join(D, "ctl.json"), os.path.join(D, "state.json"); LOCK = threading.Lock()
UID = "00000000-0000-4000-8000-000000000001"
USER = {"id": UID, "aud": "authenticated", "email": "bench@example.com", "role": "authenticated"}
PNG = bytes.fromhex("89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c6360f8cfc0f01f0005050102cfa0ee1c0000000049454e44ae426082")
CATS = [{"type": t, "id": f"c{i}", "name": f"Catalog {i}"} for i, t in enumerate(["movie", "series"] * 4)]

def load(p):
    try:
        with open(p) as f: return json.load(f)
    except (OSError, ValueError): return None

def rpc(name, b):
    """Returns the body, or None for 404 (function not on this server)."""
    c = load(CTL) or {}
    if name == "sync_pull_profile_locks" and "locks" in c: return [{"profile_index": int(k), "pin_enabled": v} for k, v in c["locks"].items()]
    if name == "sync_pull_profiles" and "profiles" in c: return [{"profile_index": i, "name": f"P{i}"} for i in c["profiles"]]
    if name == "verify_profile_pin": return [{"unlocked": b.get("p_pin") == "1234", "retry_after_seconds": 0}]
    if name == "get_sync_owner": return UID
    with LOCK:
        s = load(STATE)
        if s is None: return None
        def save():
            with open(STATE + ".new", "w") as f: json.dump(s, f)
            os.replace(STATE + ".new", STATE)
            return ""
        if name == "GET addons": return [dict(a, user_id=UID, profile_id=1) for a in s["addons"]]
        if name == "sync_push_profiles" and "profiles" in s: s["profiles"] = [[x["profile_index"], x["name"]] for x in b["p_profiles"]]; return save()
        if name == "sync_pull_profiles" and "profiles" in s: return [{"profile_index": i, "name": n} for i, n in s["profiles"]]
        if name == "GET plugins": return []
        if name == "sync_push_addons": s["addons"] = b["p_addons"]; return save()
        if name in ("sync_push_provider_credentials", "sync_seed_provider_credentials"):
            for r in b["p_credentials"]:
                if name.startswith("sync_push") or r["provider"] not in s["creds"]: s["creds"][r["provider"]] = r["credential_json"]
            return save()
        if name == "sync_pull_provider_credentials": return [{"provider": k, "credential_json": v} for k, v in s["creds"].items()]
        if name == "sync_push_profile_settings_blob": s["settings"] = b["p_settings_json"]; return save()
        if name == "sync_pull_profile_settings_blob": return [{"profile_id": 1, "settings_json": s["settings"]}] if s.get("settings") else []
        if name == "sync_push_library_items":
            for r in b["p_items"]: s["library"][r["content_id"]] = r
            return save()
        if name == "sync_pull_library": return [] if b.get("p_offset") else list(s["library"].values())
        if name == "sync_push_watch_progress":
            for r in b["p_entries"]: s["progress"][r["progress_key"]] = dict(r, user_id=UID)
            return save()
        if name == "sync_pull_watch_progress": return list(s["progress"].values())
        if name.endswith("_delta_cursor"): return 1
        if name.endswith("_delta") or name in ("sync_pull_watched_items", "sync_pull_collections", "sync_pull_media_servers"): return []
        if name in ("sync_push_watched_items", "sync_push_profiles"): return ""
    return None

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def go(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b""
        with open(logf, "a") as f: f.write(f"{time.time()*1000:.0f} {role} {self.command} {self.path}\n")
        p = self.path
        if mode == "hang" and not p.startswith("/img"): time.sleep(120); return
        time.sleep(lat)
        if mode == "drop": self.close_connection = True; self.connection.close(); return
        code, body, ct = 200, None, "application/json"
        if role == "backend":
            if mode == "err": code, body = 500, {"message": "down"}
            elif mode == "revoked" and p.startswith("/auth/v1/token"): code, body = 400, {"code": 400, "error_code": "refresh_token_not_found", "msg": "Invalid Refresh Token: Refresh Token Not Found"}
            elif mode == "revoked": code, body = 403, {"code": 403, "error_code": "session_not_found", "msg": "Session from session_id claim in JWT does not exist"}
            elif p.startswith("/auth/v1/user"): body = USER
            elif p.startswith("/auth/v1/logout"): code, body = 204, b""
            elif p.startswith("/auth/v1/token"): body = {"access_token": f"a{time.time()}", "refresh_token": f"r{time.time()}", "expires_in": (load(CTL) or {}).get("ttl", 3600), "token_type": "bearer", "user": USER}
            else:
                name = p.split("?")[0].rsplit("/", 1)[1]
                try: b = json.loads(raw) if raw else {}
                except ValueError: b = {}
                body = rpc(name if "/rpc/" in p else f"{self.command} {name}", b)
                if body is None: code, body = 404, {"code": "PGRST202", "message": "not found"}
                elif body == "": body = b"null"
        elif p.startswith("/img"): body, ct = PNG, "image/png"
        elif p.endswith("/manifest.json"):
            k = p.split("/")[1]; bench = k == "bench"
            body = {"id": f"{k}.addon", "version": "1.0.0", "name": k, "description": "b", "types": ["movie", "series"], "resources": ["catalog"] if bench else ["stream"], "idPrefixes": ["tt"], "catalogs": CATS if bench else []}
        elif "/catalog/" in p:
            t = "series" if "/series/" in p else "movie"; c = p.rsplit("/", 1)[1][:-5]
            body = {"metas": [{"id": f"tt9{c[1:]}{i:05d}", "type": t, "name": f"{c} title {i}", "poster": f"http://10.0.2.2:8099/img/{c}{i}.png", "background": f"http://10.0.2.2:8099/img/b{c}{i}.png", "description": "text " * 30, "releaseInfo": "2020"} for i in range(40)]}
        else: code, body = 404, {}
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(code); self.send_header("Content-Type", ct); self.send_header("Content-Length", str(len(data))); self.end_headers(); self.wfile.write(data)
    do_GET = do_POST = do_PATCH = do_DELETE = do_HEAD = go

class S(ThreadingHTTPServer): daemon_threads = True; allow_reuse_address = True; request_queue_size = 128
S(("0.0.0.0", port), H).serve_forever()
