#!/usr/bin/env python3
"""Unit tests for P-31 MCP pool isolation, recovery budget, catalog cache,
OAuth refresh lock and terminal error classification (stdlib unittest)."""

import json
import os
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import daemon  # noqa: E402
import transport.http as http_mod  # noqa: E402
from transport.http import HTTPTransport, MCPError  # noqa: E402


class _FakeSession:
    def __init__(self, name):
        self.name = name
        self.last_activity = time.time()
        self.stopped = False

    def is_alive(self):
        return True

    def stop(self):
        self.stopped = True


class PoolIsolationTests(unittest.TestCase):
    def test_pool_key_isolates_connections_and_evicts_only_target(self):
        pool = daemon.MCPPool(on_empty=lambda: None)
        made = []

        def fake_make(name, cfg):
            session = _FakeSession(name)
            made.append(session)
            return session

        pool._make_session = fake_make
        orig_get = daemon.config.get_server
        daemon.config.get_server = lambda name: {"command": "fake", "enabled": True}
        try:
            a1 = pool.get("srv", "pool-a")
            a2 = pool.get("srv", "pool-a")
            b1 = pool.get("srv", "pool-b")
        finally:
            daemon.config.get_server = orig_get
        self.assertIs(a1, a2)
        self.assertIsNot(a1, b1)
        self.assertEqual(pool.alive_servers("pool-a"), ["srv"])
        self.assertEqual(pool.alive_servers("pool-b"), ["srv"])
        pool.evict("srv", "pool-a")
        self.assertTrue(a1.stopped)
        self.assertFalse(b1.stopped)
        self.assertEqual(pool.alive_servers("pool-a"), [])
        self.assertEqual(pool.alive_servers("pool-b"), ["srv"])


class RecoveryTests(unittest.TestCase):
    def _pool_with_session(self):
        pool = daemon.MCPPool(on_empty=lambda: None)
        session = _FakeSession("srv")
        pool.get = lambda name, pool_key="": session
        evicted = []
        pool.evict = lambda name, pool_key="": evicted.append((pool_key, name))
        return pool, session, evicted

    def test_terminal_timeout_and_http_500_are_not_retried(self):
        for code in ("TIMEOUT", "CONNECTION_ERROR"):
            pool, _, evicted = self._pool_with_session()
            calls = []

            def fn(_session):
                calls.append(1)
                raise MCPError(code, "boom", status=500 if code == "CONNECTION_ERROR" else None)

            with self.assertRaises(MCPError):
                pool.call_with_retry("srv", fn, "pk")
            self.assertEqual(len(calls), 1, code)
            self.assertEqual(evicted, [], code)

    def test_session_expired_reconnects_once_then_succeeds(self):
        pool, _, evicted = self._pool_with_session()
        calls = []

        def fn(_session):
            calls.append(1)
            if len(calls) == 1:
                raise MCPError("SESSION_EXPIRED", "expired")
            return "ok"

        self.assertEqual(pool.call_with_retry("srv", fn, "pk"), "ok")
        self.assertEqual(len(calls), 2)
        self.assertEqual(evicted, [("pk", "srv")])

    def test_recovery_budget_is_bounded_for_repeated_closed_connections(self):
        pool, _, evicted = self._pool_with_session()
        calls = []

        def fn(_session):
            calls.append(1)
            raise MCPError("CONNECTION_CLOSED", "closed")

        with self.assertRaises(MCPError):
            pool.call_with_retry("srv", fn, "pk")
        self.assertEqual(len(calls), 3)  # initial + 2 retries
        self.assertLessEqual(len(calls), daemon.RECOVERY_MAX_ATTEMPTS)
        self.assertEqual(len(evicted), 2)

    def test_session_expired_is_retried_at_most_once(self):
        pool, _, _ = self._pool_with_session()
        calls = []

        def fn(_session):
            calls.append(1)
            raise MCPError("SESSION_EXPIRED", "expired")

        with self.assertRaises(MCPError):
            pool.call_with_retry("srv", fn, "pk")
        self.assertEqual(len(calls), 2)


class ToolsCacheTests(unittest.TestCase):
    def _server(self):
        server = daemon.DaemonServer("/tmp/test-port-p31", "/tmp/test-pid-p31")
        return server

    def test_tools_cache_hit_live_bypass_refresh_and_ttl_expiry(self):
        server = self._server()
        calls = []

        def fake_call(name, fn, pool_key=""):
            calls.append((name, pool_key))
            return fn(_FakeSession(name))

        class _S:
            def list_tools(self):
                return [{"name": "search"}]

        fake_session = _S()
        server.pool.call_with_retry = lambda name, fn, pool_key="": (
            calls.append((name, pool_key)) or fn(fake_session)
        )
        evicted = []
        server.pool.evict = lambda name, pool_key="": evicted.append((name, pool_key))

        first = server.handle_request({"cmd": "tools", "server": "srv", "pool_key": "pk"})
        second = server.handle_request({"cmd": "tools", "server": "srv", "pool_key": "pk"})
        self.assertTrue(first["ok"])
        self.assertNotIn("cached", first["result"])
        self.assertTrue(second["result"].get("cached"))
        self.assertEqual(len(calls), 1)

        live = server.handle_request(
            {"cmd": "tools", "server": "srv", "pool_key": "pk", "live": True})
        self.assertNotIn("cached", live["result"])
        self.assertEqual(len(calls), 2)

        server.handle_request(
            {"cmd": "tools", "server": "srv", "pool_key": "pk", "refresh": True})
        self.assertEqual(evicted, [("srv", "pk")])
        self.assertEqual(len(calls), 3)

        key = server._cache_key("pk", "srv")
        server._tools_cache[key] = (time.time() - daemon.TOOLS_CACHE_TTL_SECONDS - 1, [])
        again = server.handle_request({"cmd": "tools", "server": "srv", "pool_key": "pk"})
        self.assertNotIn("cached", again["result"])
        self.assertEqual(len(calls), 4)

    def test_error_invalidates_cached_tools_for_pool_key(self):
        server = self._server()
        server._store_tools_cache(("pk", "srv"), [{"name": "search"}])

        def failing_call(name, fn, pool_key=""):
            raise MCPError("AUTH_REQUIRED", "401")

        server.pool.call_with_retry = failing_call
        resp = server.handle_request(
            {"cmd": "call", "server": "srv", "tool": "x", "pool_key": "pk"})
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["code"], "AUTH_REQUIRED")
        self.assertIsNone(server._cached_tools(("pk", "srv")))


class _FakeResponse:
    def __init__(self, body=None, status=200, headers=None, text=None):
        self._body = body
        self.status_code = status
        self.headers = headers or {}
        self.text = text if text is not None else json.dumps(body or {})

    def json(self):
        if self._body is None:
            raise ValueError("no json")
        return self._body


class _FakeHttpx:
    class TimeoutException(Exception):
        pass

    class HTTPError(Exception):
        pass

    def __init__(self, handler):
        self.handler = handler
        self.calls = 0

    def post(self, url, **kwargs):
        self.calls += 1
        return self.handler(url, **kwargs)


class TransportTests(unittest.TestCase):
    def setUp(self):
        self._orig_httpx = http_mod.httpx
        self._orig_oauth_dir = http_mod.OAUTH_DIR

    def tearDown(self):
        http_mod.httpx = self._orig_httpx
        http_mod.OAUTH_DIR = self._orig_oauth_dir

    def test_http_500_timeout_and_401_are_terminal_codes(self):
        transport = HTTPTransport({"url": "https://mcp.example"}, "srv")

        http_mod.httpx = _FakeHttpx(lambda url, **kw: _FakeResponse(status=500, text="boom"))
        with self.assertRaises(MCPError) as ctx:
            transport.list_tools()
        self.assertEqual(ctx.exception.code, "CONNECTION_ERROR")
        self.assertFalse(ctx.exception.retryable)
        self.assertEqual(ctx.exception.status, 500)

        def raise_timeout(url, **kw):
            raise http_mod.httpx.TimeoutException("slow")

        http_mod.httpx = _FakeHttpx(raise_timeout)
        with self.assertRaises(MCPError) as ctx:
            transport.call_tool("search", {})
        self.assertEqual(ctx.exception.code, "TIMEOUT")
        self.assertFalse(ctx.exception.retryable)

        http_mod.httpx = _FakeHttpx(lambda url, **kw: _FakeResponse(status=401, text="no"))
        with self.assertRaises(MCPError) as ctx:
            transport.call_tool("search", {})
        self.assertEqual(ctx.exception.code, "AUTH_REQUIRED")
        self.assertFalse(ctx.exception.retryable)
        self.assertEqual(server_status(ctx.exception), 401)

    def test_session_expired_reconnects_once(self):
        transport = HTTPTransport({"url": "https://mcp.example"}, "srv")
        transport._session_id = "old-session"
        calls = []

        def handler(url, **kw):
            body = kw.get("json", {})
            method = body.get("method", "")
            calls.append(method)
            if method == "tools/list":
                # First tools/list sees the stale session -> 404; second succeeds.
                if calls.count("tools/list") == 1:
                    return _FakeResponse(status=404, text="session gone")
                return _FakeResponse(body={"jsonrpc": "2.0", "id": 1, "result": {"tools": [{"name": "search"}]}})
            if body.get("id") is not None:
                return _FakeResponse(body={"jsonrpc": "2.0", "id": body.get("id"), "result": {}})
            return _FakeResponse(body={})

        http_mod.httpx = _FakeHttpx(handler)
        tools = transport.list_tools()
        self.assertEqual(tools, [{"name": "search"}])
        self.assertEqual(calls.count("initialize"), 2)
        self.assertEqual(calls.count("tools/list"), 2)
        self.assertEqual(transport._session_id, None)

    def test_parallel_oauth_refresh_uses_one_network_call(self):
        tmp = tempfile.TemporaryDirectory()
        http_mod.OAUTH_DIR = tmp.name
        old_tokens = {
            "access_token": "old",
            "refresh_token": "r1",
            "expires_at": 0,
            "token_endpoint": "https://auth.example/token",
            "client_id": "cid",
            "client_secret": "sec",
            "resource": "https://mcp.example",
        }
        http_mod._save_oauth_tokens("srv", old_tokens)
        holder = {"count": 0, "forms": []}
        lock = threading.Lock()

        def handler(url, **kw):
            with lock:
                holder["count"] += 1
                holder["forms"].append(kw.get("data"))
            time.sleep(0.08)
            return _FakeResponse(body={
                "access_token": "new-access",
                "refresh_token": "r2",
                "expires_in": 3600,
            })

        http_mod.httpx = _FakeHttpx(handler)
        transport = HTTPTransport(
            {"url": "https://mcp.example", "oauth": {"clientId": "cid"}}, "srv")
        results = []
        errors = []

        def worker():
            try:
                results.append(transport._oauth_refresh(old_tokens))
            except Exception as exc:  # noqa: BLE001 - test collects failures
                errors.append(exc)

        threads = [threading.Thread(target=worker) for _ in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=5)
        try:
            self.assertEqual(errors, [])
            self.assertEqual(holder["count"], 1)
            self.assertTrue(all(r and r["access_token"] == "new-access" for r in results))
            saved = http_mod._load_oauth_tokens("srv")
            self.assertEqual(saved["access_token"], "new-access")
            self.assertEqual(saved["refresh_token"], "r2")
            self.assertEqual(saved["generation"], 1)
            self.assertEqual(holder["forms"][0]["grant_type"], "refresh_token")
        finally:
            tmp.cleanup()


    def test_repeated_session_expired_is_terminal_after_one_reconnect(self):
        transport = HTTPTransport({"url": "https://mcp.example"}, "srv")
        transport._session_id = "old-session"
        calls = []

        def handler(url, **kw):
            body = kw.get("json", {})
            method = body.get("method", "")
            calls.append(method)
            if method == "tools/list":
                return _FakeResponse(status=404, text="session gone")
            if body.get("id") is not None:
                return _FakeResponse(body={"jsonrpc": "2.0", "id": body.get("id"), "result": {}})
            return _FakeResponse(body={})

        http_mod.httpx = _FakeHttpx(handler)
        with self.assertRaises(MCPError) as ctx:
            transport.list_tools()
        self.assertEqual(ctx.exception.code, "CONNECTION_ERROR")
        self.assertFalse(ctx.exception.retryable)
        self.assertEqual(calls.count("initialize"), 2)
        self.assertEqual(calls.count("tools/list"), 2)

    def test_parallel_reactive_oauth_calls_share_one_refresh(self):
        tmp = tempfile.TemporaryDirectory()
        http_mod.OAUTH_DIR = tmp.name
        expired = {
            "access_token": "old",
            "refresh_token": "r1",
            "expires_at": 1,
            "token_endpoint": "https://auth.example/token",
            "client_id": "cid",
        }
        http_mod._save_oauth_tokens("srv", expired)
        holder = {"count": 0}
        lock = threading.Lock()

        def handler(url, **kw):
            with lock:
                holder["count"] += 1
            time.sleep(0.06)
            return _FakeResponse(body={"access_token": "fresh", "refresh_token": "r2", "expires_in": 3600})

        http_mod.httpx = _FakeHttpx(handler)
        transport = HTTPTransport(
            {"url": "https://mcp.example", "oauth": {"clientId": "cid"}}, "srv")
        results = []
        errors = []

        def worker():
            try:
                results.append(transport._oauth_access_token(force_refresh=True))
            except Exception as exc:  # noqa: BLE001 - test collects failures
                errors.append(exc)

        threads = [threading.Thread(target=worker) for _ in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=5)
        try:
            self.assertEqual(errors, [])
            self.assertEqual(holder["count"], 1)
            self.assertEqual(results, ["fresh", "fresh"])
        finally:
            tmp.cleanup()

    def test_reactive_refresh_failure_does_not_return_stale_token(self):
        tmp = tempfile.TemporaryDirectory()
        http_mod.OAUTH_DIR = tmp.name
        expired = {
            "access_token": "expired",
            "refresh_token": "r1",
            "expires_at": 1,
            "token_endpoint": "https://auth.example/token",
            "client_id": "cid",
        }
        http_mod._save_oauth_tokens("srv", expired)

        def fail(url, **kw):
            raise http_mod.httpx.HTTPError("network down")

        http_mod.httpx = _FakeHttpx(fail)
        transport = HTTPTransport(
            {"url": "https://mcp.example", "oauth": {"clientId": "cid"}}, "srv")
        try:
            with self.assertRaises(MCPError) as ctx:
                transport._oauth_access_token(force_refresh=True)
            self.assertEqual(ctx.exception.code, "AUTH_REQUIRED")
        finally:
            tmp.cleanup()


def server_status(exc):
    return getattr(exc, "status", None)


if __name__ == "__main__":
    unittest.main(verbosity=2)
