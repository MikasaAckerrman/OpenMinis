"""HTTP MCP transport — JSON-RPC 2.0 over HTTP POST.

Flow: initialize -> tools/list / tools/call. Supports the streamable-HTTP MCP
endpoints (single POST returning either application/json or an SSE
`text/event-stream` body, both of which we parse for the JSON-RPC reply).

`$ENV_VAR` references in headers (and URL) are expanded from the process
environment so secrets live in env, not the config file. 5-minute timeout.

Errors are raised as `MCPError(code, message)`; main.py renders the unified
{"error","code","server"} envelope.
"""

import contextlib
import errno
import json
import os
import re
import time

try:
    import fcntl
except ImportError:  # pragma: no cover - POSIX guest always has fcntl
    fcntl = None

try:
    import httpx
except ImportError:  # pragma: no cover - the sh wrapper installs httpx first
    httpx = None

TIMEOUT_SECONDS = 300  # 5 min

# $VAR and $$VAR both expand from the process env; the UI picker emits $$VAR to
# make a reference visually explicit. The optional second `$` is consumed in the
# same match (no double-expansion), so $$VAR / $${VAR} resolve identically to
# $VAR / ${VAR}.
_ENV_RE = re.compile(r"\$\$?\{?([A-Za-z_][A-Za-z0-9_]*)\}?")


class MCPError(Exception):
    RETRYABLE_CODES = frozenset(("SESSION_EXPIRED", "CONNECTION_CLOSED", "STDIO_CRASH"))

    def __init__(self, code, message, status=None, retryable=None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status
        self.retryable = (code in self.RETRYABLE_CODES) if retryable is None else retryable


def expand_env(value):
    """Replace $VAR / ${VAR} / $$VAR / $${VAR} with the environment value (empty
    if unset)."""
    if not isinstance(value, str):
        return value
    return _ENV_RE.sub(lambda m: os.environ.get(m.group(1), ""), value)


def _expand_headers(headers):
    out = {}
    for k, v in (headers or {}).items():
        out[k] = expand_env(v)
    return out


def _parse_response(resp):
    """Extract the JSON-RPC object from either a JSON body or an SSE stream."""
    ctype = resp.headers.get("content-type", "")
    text = resp.text
    if "text/event-stream" in ctype:
        # SSE: pull the last `data:` payload that parses as JSON-RPC.
        result = None
        for line in text.splitlines():
            line = line.strip()
            if line.startswith("data:"):
                payload = line[len("data:"):].strip()
                try:
                    result = json.loads(payload)
                except ValueError:
                    continue
        if result is None:
            raise MCPError("PARSE_ERROR", "no JSON-RPC payload in SSE stream")
        return result
    try:
        return json.loads(text)
    except ValueError as exc:
        raise MCPError("PARSE_ERROR", "invalid JSON response: %s" % exc)


# --- OAuth token bridge ------------------------------------------------------
#
# [T-mcp-static-oauth] Servers whose config carries an `oauth` object are
# authorized natively (the app runs the PKCE Authorization Code flow and owns
# the Keychain-backed credentials). The native side materializes a token
# bridge file the guest can read:
#
#     /var/minis/mcp-servers/oauth/<server>.json
#     { "access_token": "...", "expires_at": 1789999999,
#       "refresh_token": "...", "token_endpoint": "https://...",
#       "client_id": "...", "client_secret": "..." }        # secret optional
#
# The transport attaches `Authorization: Bearer <access_token>` and, on 401 or
# a token that is already past `expires_at`, performs a standard
# refresh_token grant against `token_endpoint` and rewrites the bridge file
# (so the native side and later calls see the fresh token). If refresh is
# impossible/fails, AUTH_REQUIRED tells the agent/user to re-authorize in
# Settings → MCP Integrations. The bridge file lives OUTSIDE servers.json on
# purpose: servers.json syncs across devices via iCloud, tokens must not.

OAUTH_DIR = "/var/minis/mcp-servers/oauth"


def _oauth_token_path(server_name):
    return os.path.join(OAUTH_DIR, "%s.json" % server_name)


def _authorize_deeplink(server_name):
    """[T-mcp-oauth-deeplink] Markdown link that jumps straight to the
    server's edit form in the app (where the Authorize button is). The agent
    relays error text verbatim, so chat renders this as a tappable link.
    Server names may contain URL-unsafe chars — percent-encode the path
    segment; the iOS/Android deep-link routers decode it back."""
    from urllib.parse import quote
    return "[Authorize](minis://settings/mcp-servers/%s)" % quote(server_name, safe="")


def _load_oauth_tokens(server_name):
    try:
        with open(_oauth_token_path(server_name), "r", encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def _save_oauth_tokens(server_name, tokens):
    try:
        os.makedirs(OAUTH_DIR, exist_ok=True)
        tmp = _oauth_token_path(server_name) + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(tokens, f)
        os.replace(tmp, _oauth_token_path(server_name))
        try:
            os.chmod(_oauth_token_path(server_name), 0o600)
        except OSError:
            pass
    except OSError:
        pass  # best-effort; next call refreshes again


OAUTH_LOCK_TIMEOUT_SECONDS = 45
OAUTH_LOCK_POLL_SECONDS = 0.05


def _oauth_lock_path(server_name):
    return _oauth_token_path(server_name) + ".lock"


@contextlib.contextmanager
def _oauth_file_lock(server_name, timeout=OAUTH_LOCK_TIMEOUT_SECONDS):
    """Cross-process lock around the guest token refresh ([P-31]/ZC-PP-034).
    fcntl.flock is per open file description, so both threads and separate
    guest processes contend on the same lock file; callers fail closed."""
    if fcntl is None:
        yield False
        return
    fd = None
    try:
        os.makedirs(OAUTH_DIR, exist_ok=True)
        fd = os.open(_oauth_lock_path(server_name), os.O_CREAT | os.O_RDWR, 0o600)
    except OSError:
        fd = None
    if fd is None:
        yield False
        return
    acquired = False
    try:
        deadline = time.time() + max(0.05, float(timeout))
        while True:
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                acquired = True
                break
            except OSError as exc:
                if exc.errno not in (errno.EACCES, errno.EAGAIN):
                    break
                if time.time() >= deadline:
                    break
                time.sleep(OAUTH_LOCK_POLL_SECONDS)
        yield acquired
    finally:
        if acquired:
            try:
                fcntl.flock(fd, fcntl.LOCK_UN)
            except OSError:
                pass
        try:
            os.close(fd)
        except OSError:
            pass


class HTTPTransport:
    def __init__(self, server, server_name):
        self.url = expand_env(server.get("url", ""))
        self.headers = _expand_headers(server.get("headers"))
        self.server_name = server_name
        self.oauth_cfg = server.get("oauth") if isinstance(server.get("oauth"), dict) else None
        self._id = 0
        self._session_id = None

    def _next_id(self):
        self._id += 1
        return self._id

    # -- OAuth helpers -------------------------------------------------------

    def _oauth_access_token(self, force_refresh=False):
        """Current access token for an oauth server, refreshing if expired or
        forced. Raises AUTH_REQUIRED when no usable token can be produced."""
        tokens = _load_oauth_tokens(self.server_name)
        if not tokens or not tokens.get("access_token"):
            raise MCPError("AUTH_REQUIRED", (
                "server '%s' uses OAuth but has no stored token — tap %s to "
                "open its settings page and sign in"
                % (self.server_name, _authorize_deeplink(self.server_name))))
        import time as _time
        expired = False
        exp = tokens.get("expires_at")
        if isinstance(exp, (int, float)) and exp > 0:
            expired = _time.time() > (exp - 60)  # refresh 60s early
        if force_refresh or expired:
            refreshed = self._oauth_refresh(tokens)
            if refreshed:
                return refreshed["access_token"]
            if force_refresh or expired:
                raise MCPError("AUTH_REQUIRED", (
                    "server '%s' OAuth token expired and refresh failed — "
                    "tap %s to re-authorize"
                    % (self.server_name, _authorize_deeplink(self.server_name))))
        return tokens["access_token"]

    def _oauth_refresh(self, tokens):
        """refresh_token grant → rewrite the bridge file. Returns the new token
        dict or None. [P-31] Serialized by a cross-process file lock with a
        generation check so parallel refreshes never race/rotate the family."""
        if httpx is None:
            return None
        if not (tokens.get("refresh_token") and tokens.get("token_endpoint")
                and tokens.get("client_id")):
            return None
        with _oauth_file_lock(self.server_name) as locked:
            if not locked:
                return None
            current = _load_oauth_tokens(self.server_name) or tokens
            if current.get("access_token") != tokens.get("access_token") or \
                    current.get("generation") != tokens.get("generation"):
                # Another process/thread refreshed while we waited; reuse its token.
                if current.get("access_token"):
                    return current
            refresh_token = current.get("refresh_token")
            token_endpoint = current.get("token_endpoint")
            client_id = current.get("client_id")
            if not (refresh_token and token_endpoint and client_id):
                return None
            form = {
                "grant_type": "refresh_token",
                "refresh_token": refresh_token,
                "client_id": client_id,
            }
            if current.get("client_secret"):
                form["client_secret"] = current["client_secret"]
            # [T-mcp-oauth-resource] RFC 8707 Resource Indicator, required by the
            # MCP auth spec on every token request. The native side writes the
            # canonical server URI into the bridge file; reuse it verbatim.
            if current.get("resource"):
                form["resource"] = current["resource"]
            try:
                resp = httpx.post(token_endpoint, data=form, timeout=30)
            except httpx.HTTPError:
                return None
            if resp.status_code >= 400:
                return None
            try:
                payload = resp.json()
            except ValueError:
                return None
            access = payload.get("access_token")
            if not access:
                return None
            new_tokens = dict(current)
            new_tokens["access_token"] = access
            # Some providers rotate the refresh token on every grant.
            if payload.get("refresh_token"):
                new_tokens["refresh_token"] = payload["refresh_token"]
            if payload.get("expires_in"):
                try:
                    new_tokens["expires_at"] = int(time.time()) + int(payload["expires_in"])
                except (TypeError, ValueError):
                    pass
            try:
                new_tokens["generation"] = int(current.get("generation", 0)) + 1
            except (TypeError, ValueError):
                new_tokens["generation"] = 1
            _save_oauth_tokens(self.server_name, new_tokens)
            return new_tokens

    def _post(self, method, params=None, notify=False, _oauth_retried=False):
        if httpx is None:
            raise MCPError("CONNECTION_ERROR", "httpx unavailable")
        body = {"jsonrpc": "2.0", "method": method}
        if not notify:
            body["id"] = self._next_id()
        if params is not None:
            body["params"] = params
        # Force the MCP Streamable HTTP (2025-03-26) required Accept and
        # Content-Type regardless of how the user configured server.headers.
        # setdefault is case-sensitive, so a user-supplied "accept" /
        # "content-type" (any casing) or an incomplete Accept that omits
        # text/event-stream would slip through and some gateways reject it
        # (e.g. 401 "oauth token is not found"). Drop any case-variant of these
        # two keys, then set the canonical values; all other headers
        # (Authorization, etc.) keep their original casing and value.
        headers = {
            k: v for k, v in self.headers.items()
            if k.lower() not in ("accept", "content-type")
        }
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json, text/event-stream"
        # [T-mcp-static-oauth] OAuth servers get their Authorization from the
        # native-materialized token bridge, overriding any static header.
        if self.oauth_cfg is not None:
            headers["Authorization"] = "Bearer %s" % self._oauth_access_token(
                force_refresh=_oauth_retried)
        if self._session_id:
            headers["Mcp-Session-Id"] = self._session_id
        try:
            resp = httpx.post(
                self.url, json=body, headers=headers, timeout=TIMEOUT_SECONDS
            )
        except httpx.TimeoutException:
            raise MCPError("TIMEOUT", "request timed out after %ds" % TIMEOUT_SECONDS,
                           retryable=False)
        except httpx.HTTPError as exc:
            raise MCPError("CONNECTION_CLOSED", str(exc), retryable=True)
        # Capture a session id handed back by the server (streamable-HTTP).
        sid = resp.headers.get("mcp-session-id")
        if sid:
            self._session_id = sid
        # [T-mcp-static-oauth] 401 on an oauth server: refresh once and retry
        # the same request; a second 401 is terminal AUTH_REQUIRED.
        if resp.status_code == 401 and self.oauth_cfg is not None and not _oauth_retried:
            return self._post(method, params=params, notify=notify, _oauth_retried=True)
        if resp.status_code == 401:
            raise MCPError(
                "AUTH_REQUIRED",
                "server '%s' authorization failed (HTTP 401) — tap %s to sign in"
                % (self.server_name, _authorize_deeplink(self.server_name)),
                status=401, retryable=False)
        if resp.status_code == 404 and self._session_id:
            raise MCPError(
                "SESSION_EXPIRED",
                "MCP session expired (HTTP 404) — reconnecting",
                status=404, retryable=True)
        if resp.status_code >= 400:
            raise MCPError(
                "CONNECTION_ERROR", "HTTP %d: %s" % (resp.status_code, resp.text[:200]),
                status=resp.status_code, retryable=False)
        if notify:
            return None
        rpc = _parse_response(resp)
        if isinstance(rpc, dict) and rpc.get("error"):
            err = rpc["error"]
            raise MCPError("MCP_ERROR", err.get("message", json.dumps(err)))
        return rpc.get("result") if isinstance(rpc, dict) else rpc

    def initialize(self):
        result = self._post(
            "initialize",
            {
                "protocolVersion": "2025-06-18",
                "capabilities": {},
                "clientInfo": {"name": "minis-mcp-cli", "version": "1.0.0"},
            },
        )
        # MCP requires a notifications/initialized after a successful init.
        try:
            self._post("notifications/initialized", notify=True)
        except MCPError:
            pass
        return result

    def _request(self, method, params=None):
        """Initialize then run one request; a stale streamable-HTTP session
        (404) reconnects exactly once before surfacing the error."""
        self.initialize()
        try:
            return self._post(method, params)
        except MCPError as exc:
            if exc.code != "SESSION_EXPIRED":
                raise
            self._session_id = None
            self.initialize()
            try:
                return self._post(method, params)
            except MCPError as second:
                if second.code == "SESSION_EXPIRED":
                    raise MCPError(
                        "CONNECTION_ERROR", second.message,
                        status=second.status, retryable=False)
                raise

    def list_tools(self):
        result = self._request("tools/list")
        return (result or {}).get("tools", [])

    def call_tool(self, tool, arguments):
        return self._request("tools/call", {"name": tool, "arguments": arguments or {}})

    def ping(self):
        """Round-trip initialize as a reachability check."""
        self.initialize()
        return True
