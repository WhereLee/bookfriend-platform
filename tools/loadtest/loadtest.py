#!/usr/bin/env python3
"""BookFriend gateway M5 load test tool (stdlib only, Python 3.11+).

Four layers (architecture §15.7):
  a  in-flight SSE streams: 500 -> 1k -> 2k -> 3k -> 5k concurrent streams
  b  gateway overhead: direct mock upstream vs through gateway (TTFT p95 delta)
  c  same-wallet concurrency: hold+settle with zero overdraft and hold-latency p95
  d  fault injection: upstream 429, stream truncation, circuit breaker, Redis outage

The script provisions a fresh reader per scenario through the public APIs (OPS account
adjusts credits, reader creates a service token), then verifies wallet == ledger and no
negative balance via the reader APIs. See tools/loadtest/README.md for the exact runbook.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import math
import re
import ssl
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter
from dataclasses import dataclass
from typing import Any
from urllib.parse import urlparse

DEFAULT_GATEWAY = "http://127.0.0.1:8080"
DEFAULT_MOCK_URL = "http://127.0.0.1:18090/v1"
DEFAULT_MOCK_CONTROL = "http://127.0.0.1:18090/__mock/control"
DEFAULT_OPS_EMAIL = "ops@bookfriend.local"
DEFAULT_OPS_PASSWORD = "BookFriend#2026"
DEFAULT_MOCK_KEY = "mock-upstream-key"
LOADTEST_PASSWORD = "LoadTest#2026"
# Seed pricing: input 2 CNY/M tokens, output 8 CNY/M tokens; mock usage is 17 prompt + 9 completion.
EXPECTED_COST_MICROS = 106


def eprint(*args: Any) -> None:
    print(*args, file=sys.stderr, flush=True)


# --------------------------------------------------------------------------- sync helpers


def http_sync(
    method: str,
    url: str,
    headers: dict[str, str] | None = None,
    json_body: Any | None = None,
    timeout: float = 15.0,
) -> tuple[int, Any]:
    data = None
    request_headers = {"Accept": "application/json"}
    if json_body is not None:
        data = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
        request_headers["Content-Type"] = "application/json"
    if headers:
        request_headers.update(headers)
    request = urllib.request.Request(url, data=data, method=method, headers=request_headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read()
            return response.status, _decode_json(raw)
    except urllib.error.HTTPError as error:
        raw = error.read()
        return error.code, _decode_json(raw)


def _decode_json(raw: bytes) -> Any:
    if not raw:
        return None
    try:
        return json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return raw.decode("utf-8", errors="replace")


def error_code_of(body: Any) -> str | None:
    if isinstance(body, dict):
        error = body.get("error")
        if isinstance(error, dict):
            code = error.get("code")
            return str(code) if code is not None else None
    return None


def error_message_of(body: Any) -> str | None:
    if isinstance(body, dict):
        error = body.get("error")
        if isinstance(error, dict) and error.get("message") is not None:
            return str(error["message"])
    return None


@dataclass
class Target:
    scheme: str
    host: str
    port: int
    host_header: str

    @classmethod
    def parse(cls, url: str) -> "Target":
        parsed = urlparse(url)
        scheme = parsed.scheme or "http"
        host = parsed.hostname or "127.0.0.1"
        port = parsed.port or (443 if scheme == "https" else 80)
        host_header = host if parsed.port is None else f"{host}:{parsed.port}"
        return cls(scheme, host, port, host_header)

    def ssl_context(self):
        if self.scheme != "https":
            return None
        return ssl.create_default_context()


# --------------------------------------------------------------------------- provisioning


@dataclass
class Provisioned:
    user_id: int
    email: str
    access_token: str
    refresh_token: str
    service_token: str
    credit_micros: int


class Platform:
    def __init__(self, args: argparse.Namespace):
        self.gateway = args.gateway.rstrip("/")
        self.ops_email = args.ops_email
        self.ops_password = args.ops_password
        self.ops_token = self._login(self.ops_email, self.ops_password)

    def _login(self, email: str, password: str) -> str:
        status, body = http_sync(
            "POST", self.gateway + "/api/auth/login", json_body={"email": email, "password": password}
        )
        if status != 200 or not isinstance(body, dict):
            raise RuntimeError(f"login failed for {email}: status={status} body={body}")
        return body["accessToken"]

    def provision(self, tag: str, credit_micros: int) -> Provisioned:
        email = f"loadtest-{tag}-{uuid.uuid4().hex[:8]}@loadtest.local"
        status, body = http_sync(
            "POST",
            self.gateway + "/api/auth/register",
            json_body={"email": email, "password": LOADTEST_PASSWORD},
        )
        if status != 201:
            raise RuntimeError(f"register failed: status={status} body={body}")
        user_id = int(body["user"]["id"])
        access_token = body["accessToken"]
        refresh_token = body["refreshToken"]

        remaining = credit_micros
        while remaining > 0:
            chunk = min(remaining, 90_000_000)
            status, adjust = http_sync(
                "POST",
                self.gateway + "/api/ops/wallet-adjustments",
                headers={
                    "Authorization": f"Bearer {self.ops_token}",
                    "Idempotency-Key": f"loadtest-{uuid.uuid4()}",
                },
                json_body={
                    "userId": user_id,
                    "bucket": "PACK",
                    "amountMicros": chunk,
                    "reason": f"loadtest credit ({tag})",
                },
            )
            if status != 201:
                raise RuntimeError(f"wallet adjustment failed: status={status} body={adjust}")
            remaining -= chunk

        status, token = http_sync(
            "POST",
            self.gateway + "/api/service-tokens",
            headers={"Authorization": f"Bearer {access_token}"},
            json_body={"name": f"loadtest-{tag}"},
        )
        if status != 201:
            raise RuntimeError(f"service token creation failed: status={status} body={token}")
        return Provisioned(
            user_id=user_id,
            email=email,
            access_token=access_token,
            refresh_token=refresh_token,
            service_token=token["token"],
            credit_micros=credit_micros,
        )

    def ensure_channel_capacity(self, min_capacity: int) -> list[dict[str, Any]]:
        """Raises ACTIVE channel maxConcurrency through the ops API so channel guards do not reject the wave."""
        status, channels = http_sync(
            "GET",
            self.gateway + "/api/ops/channels",
            headers={"Authorization": f"Bearer {self.ops_token}"},
        )
        if status != 200:
            raise RuntimeError(f"channel list failed: status={status} body={channels}")
        changes: list[dict[str, Any]] = []
        for channel in channels:
            current = int(channel.get("maxConcurrency", 0))
            if channel.get("status") != "ACTIVE" or current >= min_capacity:
                continue
            patch_status, patched = http_sync(
                "PATCH",
                self.gateway + f"/api/ops/channels/{channel['id']}",
                headers={"Authorization": f"Bearer {self.ops_token}"},
                json_body={"maxConcurrency": min_capacity},
            )
            if patch_status != 200:
                raise RuntimeError(
                    f"channel capacity update failed for {channel['id']}: status={patch_status} body={patched}"
                )
            changes.append({"channelId": channel["id"], "from": current, "to": min_capacity})
        return changes

    def wallet(self, user: Provisioned) -> dict[str, Any]:
        status, body = http_sync(
            "GET", self.gateway + "/api/wallet", headers={"Authorization": f"Bearer {user.access_token}"}
        )
        if status != 200:
            raise RuntimeError(f"wallet read failed: status={status} body={body}")
        return body

    def ledger_sum(self, user: Provisioned) -> tuple[int, int]:
        total = 0
        count = 0
        before_id: int | None = None
        while True:
            query = "?limit=200" + (f"&beforeId={before_id}" if before_id is not None else "")
            status, page = http_sync(
                "GET",
                self.gateway + "/api/wallet/ledger" + query,
                headers={"Authorization": f"Bearer {user.access_token}"},
            )
            if status != 200:
                raise RuntimeError(f"ledger read failed: status={status} body={page}")
            items = page.get("items", [])
            for item in items:
                if item.get("accountType") in ("USER_PACK", "USER_SUBSCRIPTION"):
                    total += int(item["amountMicros"])
                    count += 1
            before_id = page.get("nextBeforeId")
            if before_id is None:
                break
        return total, count

    def usage(self, user: Provisioned, limit: int = 50) -> list[dict[str, Any]]:
        status, page = http_sync(
            "GET",
            self.gateway + f"/api/usage/requests?limit={limit}",
            headers={"Authorization": f"Bearer {user.access_token}"},
        )
        if status != 200:
            raise RuntimeError(f"usage read failed: status={status} body={page}")
        return page.get("items", [])

    def verify_wallet_and_ledger(
        self, user: Provisioned, expected_balance: int, *, verify_ledger: bool = True
    ) -> dict[str, Any]:
        wallet = self.wallet(user)
        sub_balance = int(wallet["subBalanceMicros"])
        pack_balance = int(wallet["packBalanceMicros"])
        held = int(wallet["subHeldMicros"]) + int(wallet["packHeldMicros"])
        available = int(wallet["totalAvailableMicros"])
        result: dict[str, Any] = {
            "subBalanceMicros": sub_balance,
            "packBalanceMicros": pack_balance,
            "heldMicros": held,
            "availableMicros": available,
            "expectedBalanceMicros": expected_balance,
        }
        if held != 0:
            raise AssertionError(f"wallet still has held funds after run: {result}")
        if sub_balance < 0 or pack_balance < 0 or available < 0:
            raise AssertionError(f"negative wallet balance: {result}")
        if sub_balance + pack_balance != expected_balance:
            raise AssertionError(f"unexpected final balance: {result}")
        if available != expected_balance:
            raise AssertionError(f"available != balance with no holds: {result}")
        if verify_ledger:
            ledger_total, ledger_entries = self.ledger_sum(user)
            result["ledgerSumMicros"] = ledger_total
            result["ledgerEntries"] = ledger_entries
            if ledger_total != expected_balance:
                raise AssertionError(f"wallet {expected_balance} != ledger sum {ledger_total}")
        return result


# --------------------------------------------------------------------------- async HTTP/SSE


def percentile(values: list[float], p: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    index = math.ceil(p / 100.0 * len(ordered)) - 1
    index = max(0, min(index, len(ordered) - 1))
    return round(ordered[index], 2)


async def stream_chat(
    target: Target,
    path: str,
    bearer: str,
    payload: dict[str, Any],
    timeout: float = 120.0,
    extra_headers: dict[str, str] | None = None,
) -> dict[str, Any]:
    started = time.perf_counter()
    writer: asyncio.StreamWriter | None = None
    status = 0
    ttft_ms: float | None = None
    error_code: str | None = None
    error_message: str | None = None
    has_done = False
    truncated_chunked = False
    body_bytes = 0
    try:
        async with asyncio.timeout(timeout):
            if target.ssl_context() is None:
                reader, writer = await asyncio.open_connection(target.host, target.port)
            else:
                reader, writer = await asyncio.open_connection(
                    target.host, target.port, ssl=target.ssl_context()
                )
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            header_lines = [
                f"POST {path} HTTP/1.1",
                f"Host: {target.host_header}",
                "Content-Type: application/json",
                "Accept: text/event-stream",
                f"Authorization: Bearer {bearer}",
                f"Content-Length: {len(body)}",
                "Connection: close",
            ]
            for key, value in (extra_headers or {}).items():
                header_lines.append(f"{key}: {value}")
            writer.write(("\r\n".join(header_lines) + "\r\n\r\n").encode("utf-8") + body)
            await writer.drain()

            status_line = await reader.readline()
            if not status_line:
                return {
                    "status": 0,
                    "error_code": "EMPTY_RESPONSE",
                    "ttft_ms": None,
                    "total_ms": round((time.perf_counter() - started) * 1000, 2),
                    "done": False,
                }
            parts = status_line.decode("latin-1").strip().split(" ", 2)
            status = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
            headers: dict[str, str] = {}
            while True:
                line = await reader.readline()
                if not line or line in (b"\r\n", b"\n"):
                    break
                name, _, value = line.decode("latin-1").partition(":")
                headers[name.strip().lower()] = value.strip()

            chunked = "chunked" in headers.get("transfer-encoding", "").lower()
            content_type = headers.get("content-type", "").lower()
            content_length = headers.get("content-length")

            async def consume(data: bytes) -> None:
                nonlocal ttft_ms, has_done, body_bytes, error_code, error_message
                if not data:
                    return
                if ttft_ms is None:
                    ttft_ms = round((time.perf_counter() - started) * 1000, 2)
                body_bytes += len(data)
                if b"[DONE]" in data:
                    has_done = True
                if error_code is None and "application/json" in content_type:
                    parsed = _decode_json(data)
                    if isinstance(parsed, dict):
                        error_code = error_code_of(parsed)
                        error_message = error_message_of(parsed)

            if "text/event-stream" not in content_type and status != 200:
                collected = bytearray()
                if chunked:
                    while True:
                        size_line = await reader.readline()
                        if not size_line:
                            break
                        size = int(size_line.split(b";")[0].strip() or b"0", 16)
                        if size == 0:
                            break
                        collected.extend(await reader.readexactly(size))
                        await reader.readexactly(2)
                else:
                    collected.extend(await reader.read())
                await consume(bytes(collected))
            elif chunked:
                while True:
                    size_line = await reader.readline()
                    if not size_line:
                        truncated_chunked = True
                        break
                    try:
                        size = int(size_line.split(b";")[0].strip(), 16)
                    except ValueError:
                        truncated_chunked = True
                        break
                    if size == 0:
                        while True:
                            trailer = await reader.readline()
                            if not trailer or trailer in (b"\r\n", b"\n"):
                                break
                        break
                    try:
                        data = await reader.readexactly(size)
                    except asyncio.IncompleteReadError:
                        truncated_chunked = True
                        break
                    await consume(data)
                    try:
                        await reader.readexactly(2)
                    except asyncio.IncompleteReadError:
                        truncated_chunked = True
                        break
            else:
                if content_length is not None:
                    try:
                        data = await reader.readexactly(int(content_length))
                        await consume(data)
                    except asyncio.IncompleteReadError as incomplete:
                        truncated_chunked = True
                        await consume(incomplete.partial)
                else:
                    while True:
                        data = await reader.read(8192)
                        if not data:
                            break
                        await consume(data)
    except TimeoutError:
        error_code = "CLIENT_TIMEOUT"
    except Exception as exc:  # connection reset / refused etc. recorded as a failed request
        error_code = type(exc).__name__
        error_message = str(exc)[:200]
    finally:
        if writer is not None:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass
    total_ms = round((time.perf_counter() - started) * 1000, 2)
    if status == 200 and error_code is None and not has_done:
        error_code = "STREAM_TRUNCATED" if truncated_chunked else "NO_DONE"
    return {
        "status": status,
        "error_code": error_code if status != 200 or error_code else None,
        "error_message": error_message,
        "ttft_ms": ttft_ms,
        "total_ms": total_ms,
        "done": has_done,
        "bytes": body_bytes,
    }


def summarize(results: list[dict[str, Any]], duration_s: float | None = None) -> dict[str, Any]:
    status_counts = Counter(str(r["status"]) for r in results)
    error_codes = Counter(r["error_code"] for r in results if r.get("error_code"))
    successful = [
        r
        for r in results
        if r["status"] == 200 and r.get("done") and not r.get("error_code")
    ]
    ttfts = [r["ttft_ms"] for r in results if r.get("ttft_ms") is not None]
    totals = [r["total_ms"] for r in results if r.get("total_ms") is not None]
    summary: dict[str, Any] = {
        "requests": len(results),
        "successful": len(successful),
        "success_rate": round(len(successful) / len(results), 4) if results else 0.0,
        "status_counts": dict(sorted(status_counts.items())),
        "error_codes": dict(sorted(error_codes.items())),
        "ttft_ms": {
            "p50": percentile([r["ttft_ms"] for r in successful if r.get("ttft_ms") is not None], 50),
            "p95": percentile([r["ttft_ms"] for r in successful if r.get("ttft_ms") is not None], 95),
            "p99": percentile([r["ttft_ms"] for r in successful if r.get("ttft_ms") is not None], 99),
        },
        "total_ms": {
            "p50": percentile([r["total_ms"] for r in successful if r.get("total_ms") is not None], 50),
            "p95": percentile([r["total_ms"] for r in successful if r.get("total_ms") is not None], 95),
            "p99": percentile([r["total_ms"] for r in successful if r.get("total_ms") is not None], 99),
        },
        "ttft_ms_all": {
            "p50": percentile(ttfts, 50),
            "p95": percentile(ttfts, 95),
            "p99": percentile(ttfts, 99),
        },
        "total_ms_all": {
            "p50": percentile(totals, 50),
            "p95": percentile(totals, 95),
            "p99": percentile(totals, 99),
        },
    }
    if duration_s is not None and duration_s > 0:
        summary["duration_s"] = round(duration_s, 3)
        summary["success_per_s"] = round(len(successful) / duration_s, 1)
    return summary


async def run_concurrent(
    target: Target,
    path: str,
    bearer: str | list[str],
    payload: dict[str, Any],
    total: int,
    concurrency: int,
    timeout: float = 120.0,
) -> tuple[list[dict[str, Any]], float]:
    semaphore = asyncio.Semaphore(max(1, concurrency))
    results: list[dict[str, Any]] = [None] * total  # type: ignore[list-item]
    bearers = [bearer] if isinstance(bearer, str) else bearer
    if not bearers:
        raise ValueError("at least one bearer token is required")

    async def worker(index: int) -> None:
        async with semaphore:
            result = await stream_chat(target, path, bearers[index % len(bearers)], payload, timeout)
            if isinstance(bearer, list):
                result["user_index"] = index % len(bearers)
            results[index] = result

    started = time.perf_counter()
    await asyncio.gather(*(worker(i) for i in range(total)))
    return results, time.perf_counter() - started


def verify_user_pool(
    platform: Platform,
    users: list[Provisioned],
    calls: list[dict[str, Any]],
    credit_micros: int,
    *,
    verify_ledger: bool = True,
    prior_successes: list[int] | None = None,
) -> dict[str, Any]:
    """Verifies each pooled wallet = credit - (prior + current successes) * 106 and returns totals."""
    level_successes = Counter()
    for call in calls:
        if call["status"] == 200 and call.get("done") and not call.get("error_code"):
            level_successes[call.get("user_index", 0)] += 1
    cumulative = list(prior_successes) if prior_successes is not None else [0] * len(users)
    total_balance = 0
    total_ledger = 0
    balances = []
    for index, user in enumerate(users):
        cumulative[index] += level_successes[index]
        expected = credit_micros - cumulative[index] * EXPECTED_COST_MICROS
        verified = platform.verify_wallet_and_ledger(user, expected, verify_ledger=verify_ledger)
        balance = verified["packBalanceMicros"] + verified["subBalanceMicros"]
        balances.append(balance)
        total_balance += balance
        total_ledger += verified.get("ledgerSumMicros", balance)
    return {
        "users": len(users),
        "allVerified": True,
        "levelSuccessesPerUserMin": min(level_successes.values()) if users else 0,
        "levelSuccessesPerUserMax": max(level_successes.values()) if users else 0,
        "totalFinalBalanceMicros": total_balance,
        "totalLedgerSumMicros": total_ledger,
        "minFinalBalanceMicros": min(balances) if balances else 0,
        "_cumulative": cumulative,
    }


# --------------------------------------------------------------------------- prometheus hold histogram


PROM_LINE = re.compile(r"^([a-zA-Z_:][a-zA-Z0-9_:]*)\{([^}]*)\}\s+([0-9eE+.\-]+)$")


def scrape_hold_histogram(base: str) -> dict[str, Any]:
    try:
        with urllib.request.urlopen(base + "/actuator/prometheus", timeout=10) as response:
            text = response.read().decode("utf-8", errors="replace")
    except Exception:
        return {"buckets": {}, "count": 0.0, "sum": 0.0}
    buckets: dict[float, float] = {}
    count = 0.0
    total = 0.0
    for line in text.splitlines():
        if line.startswith("#") or not line.strip():
            continue
        match = PROM_LINE.match(line.strip())
        if not match:
            continue
        name, labels, value = match.groups()
        if 'result="ok"' not in labels:
            continue
        try:
            numeric = float(value)
        except ValueError:
            continue
        if name == "bf_gateway_wallet_hold_seconds_bucket":
            le_match = re.search(r'le="([^"]+)"', labels)
            if le_match:
                buckets[float(le_match.group(1))] = numeric
        elif name == "bf_gateway_wallet_hold_seconds_count":
            count = numeric
        elif name == "bf_gateway_wallet_hold_seconds_sum":
            total = numeric
    return {"buckets": buckets, "count": count, "sum": total}


def histogram_delta(before: dict[str, Any], after: dict[str, Any], label: str) -> dict[str, Any]:
    delta_count = max(0.0, after["count"] - before["count"])
    delta_sum = max(0.0, after["sum"] - before["sum"])
    delta_buckets = {}
    for le, value in after["buckets"].items():
        previous = before["buckets"].get(le, 0.0)
        delta_buckets[le] = max(0.0, value - previous)

    def quantile(q: float) -> float | None:
        if delta_count <= 0:
            return None
        target = delta_count * q
        for le in sorted(delta_buckets):
            if delta_buckets[le] >= target:
                return round(le * 1000.0, 2) if math.isfinite(le) else None
        return None

    return {
        "metric": f"{label} (bf_gateway_wallet_hold_seconds, result=ok)",
        "count": int(round(delta_count)),
        "mean_ms": round(delta_sum / delta_count * 1000.0, 3) if delta_count > 0 else None,
        "p95_ms_bucket_upper": quantile(0.95),
        "p99_ms_bucket_upper": quantile(0.99),
    }


# --------------------------------------------------------------------------- mock control


def set_mock_control(control_url: str, key: str, payload: dict[str, Any]) -> dict[str, Any]:
    status, body = http_sync(
        "POST", control_url, headers={"X-Mock-Control-Key": f"Bearer {key}"}, json_body=payload
    )
    if status != 200:
        raise RuntimeError(f"mock control failed: status={status} body={body}")
    return body


# --------------------------------------------------------------------------- layer A


def chat_payload(model: str, max_tokens: int, stream: bool = True) -> dict[str, Any]:
    return {
        "model": model,
        "stream": stream,
        "stream_options": {"include_usage": True},
        "max_tokens": max_tokens,
        "messages": [{"role": "user", "content": "hi"}],
    }


async def layer_a(args: argparse.Namespace) -> dict[str, Any]:
    platform = Platform(args)
    target = Target.parse(args.gateway)
    levels = [int(x) for x in args.concurrency_list.split(",") if x.strip()]
    channel_changes = platform.ensure_channel_capacity(args.channel_capacity)
    eprint(f"[A] channel capacity adjustments: {channel_changes}")
    eprint(f"[A] provisioning {args.users} reader wallets (credit={args.credit_micros} each) ...")
    users = [platform.provision(f"a{u}", args.credit_micros) for u in range(args.users)]
    bearers = [u.service_token for u in users]
    results: list[dict[str, Any]] = []
    cumulative = [0] * len(users)
    for concurrency in levels:
        payload = chat_payload(args.model, args.max_tokens)
        before_hist = scrape_hold_histogram(args.gateway)
        eprint(f"[A] concurrency={concurrency} starting ...")
        calls, duration = await run_concurrent(
            target, "/v1/chat/completions", bearers, payload, concurrency, concurrency, args.timeout
        )
        after_hist = scrape_hold_histogram(args.gateway)
        summary = summarize(calls, duration)
        summary["concurrency"] = concurrency
        wallet_summary = verify_user_pool(
            platform,
            users,
            calls,
            args.credit_micros,
            verify_ledger=args.verify_ledger,
            prior_successes=cumulative,
        )
        cumulative = wallet_summary.pop("_cumulative")
        summary["wallet"] = wallet_summary
        summary["hold_latency"] = histogram_delta(before_hist, after_hist, "wallet_hold")
        results.append(summary)
        eprint(
            f"[A] concurrency={concurrency} success={summary['successful']}/{summary['requests']} "
            f"ttft p95={summary['ttft_ms']['p95']}ms total p95={summary['total_ms']['p95']}ms "
            f"rps={summary.get('success_per_s')}"
        )
    return {
        "layer": "A",
        "model": args.model,
        "maxTokens": args.max_tokens,
        "users": args.users,
        "channelCapacityAdjustments": channel_changes,
        "levels": results,
    }

# --------------------------------------------------------------------------- layer B


async def layer_b(args: argparse.Namespace) -> dict[str, Any]:
    platform = Platform(args)
    gateway = Target.parse(args.gateway)
    mock = Target.parse(args.mock_url)
    mock_parsed_path = urlparse(args.mock_url).path.rstrip("/")
    mock_path = (mock_parsed_path + "/chat/completions") if mock_parsed_path else "/chat/completions"
    payload = chat_payload(args.model, args.max_tokens)
    set_mock_control(
        args.mock_control_url,
        args.mock_key,
        {"ttftMs": args.ttft_ms, "chunkIntervalMs": 0, "forceStatus": 0, "abortAfterChunks": 0},
    )
    try:
        eprint(f"[B] direct mock: {args.requests} requests, concurrency={args.concurrency}, ttft={args.ttft_ms}ms")
        direct_calls, direct_duration = await run_concurrent(
            mock,
            mock_path,
            args.mock_key,
            payload,
            args.requests,
            args.concurrency,
            args.timeout,
        )
        direct = summarize(direct_calls, direct_duration)

        channel_changes = platform.ensure_channel_capacity(args.channel_capacity)
        eprint(f"[B] provisioning {args.users} reader wallets for gateway run ...")
        users = [platform.provision(f"b{u}", args.credit_micros) for u in range(args.users)]
        bearers = [u.service_token for u in users]
        eprint(f"[B] through gateway: {args.requests} requests, concurrency={args.concurrency}")
        gateway_calls, gateway_duration = await run_concurrent(
            gateway,
            "/v1/chat/completions",
            bearers,
            payload,
            args.requests,
            args.concurrency,
            args.timeout,
        )
        via_gateway = summarize(gateway_calls, gateway_duration)
        via_gateway["wallet"] = verify_user_pool(
            platform, users, gateway_calls, args.credit_micros, verify_ledger=args.verify_ledger
        )
        deltas = {}
        for metric in ("ttft_ms", "total_ms"):
            deltas[metric] = {}
            for q in ("p50", "p95", "p99"):
                g = via_gateway.get(metric, {}).get(q)
                d = direct.get(metric, {}).get(q)
                deltas[metric][q] = round(g - d, 2) if g is not None and d is not None else None
        return {
            "layer": "B",
            "model": args.model,
            "users": args.users,
            "concurrency": args.concurrency,
            "requests": args.requests,
            "mockTtftMs": args.ttft_ms,
            "channelCapacityAdjustments": channel_changes,
            "direct": direct,
            "gateway": via_gateway,
            "overhead_ms": deltas,
        }
    finally:
        set_mock_control(
            args.mock_control_url,
            args.mock_key,
            {"ttftMs": 0, "chunkIntervalMs": 0, "forceStatus": 0, "abortAfterChunks": 0},
        )

# --------------------------------------------------------------------------- layer C


async def layer_c(args: argparse.Namespace) -> dict[str, Any]:
    platform = Platform(args)
    target = Target.parse(args.gateway)
    levels = [int(x) for x in args.c_concurrency_list.split(",") if x.strip()]
    payload = chat_payload(args.model, args.max_tokens, stream=not args.non_stream)
    channel_changes = platform.ensure_channel_capacity(args.channel_capacity)
    eprint(f"[C] channel capacity adjustments: {channel_changes}")
    results: list[dict[str, Any]] = []
    for concurrency in levels:
        for mode in ("generous", "tight"):
            if mode == "generous":
                credit = args.generous_credit_micros
            else:
                credit = max(EXPECTED_COST_MICROS, EXPECTED_COST_MICROS * max(1, concurrency // 50))
            eprint(f"[C] concurrency={concurrency} mode={mode} credit={credit} micros ...")
            user = platform.provision(f"c{concurrency}{mode[0]}", credit)
            before_hist = scrape_hold_histogram(args.gateway)
            calls, duration = await run_concurrent(
                target,
                "/v1/chat/completions",
                user.service_token,
                payload,
                concurrency,
                concurrency,
                args.timeout,
            )
            after_hist = scrape_hold_histogram(args.gateway)
            summary = summarize(calls, duration)
            insufficient = sum(1 for r in calls if r["status"] == 402)
            server_errors = sum(1 for r in calls if r["status"] >= 500 or r["status"] == 0)
            if server_errors:
                raise AssertionError(f"unexpected 5xx/transport errors in layer C: {summary['status_counts']}")
            if summary["successful"] + insufficient != concurrency:
                raise AssertionError(
                    f"unexpected response mix: success={summary['successful']} 402={insufficient} "
                    f"statuses={summary['status_counts']}"
                )
            if mode == "generous" and summary["successful"] != concurrency:
                raise AssertionError(f"generous credit should allow all requests: {summary['status_counts']}")
            if mode == "tight" and insufficient == 0:
                raise AssertionError("tight credit scenario did not produce any 402")
            expected_balance = credit - summary["successful"] * EXPECTED_COST_MICROS
            summary["concurrency"] = concurrency
            summary["mode"] = mode
            summary["creditMicros"] = credit
            summary["insufficientBalance402"] = insufficient
            summary["expectedBalanceMicros"] = expected_balance
            summary["wallet"] = platform.verify_wallet_and_ledger(
                user, expected_balance, verify_ledger=args.verify_ledger
            )
            summary["hold_latency"] = histogram_delta(before_hist, after_hist, "wallet_hold")
            results.append(summary)
            eprint(
                f"[C] concurrency={concurrency} mode={mode} success={summary['successful']} 402={insufficient} "
                f"final={summary['wallet']['packBalanceMicros']} hold p95<={summary['hold_latency']['p95_ms_bucket_upper']}ms"
            )
    return {
        "layer": "C",
        "model": args.model,
        "maxTokens": args.max_tokens,
        "channelCapacityAdjustments": channel_changes,
        "scenarios": results,
    }


# --------------------------------------------------------------------------- layer D


async def layer_d(args: argparse.Namespace) -> dict[str, Any]:
    platform = Platform(args)
    target = Target.parse(args.gateway)
    scenarios = [s.strip() for s in args.scenarios.split(",") if s.strip()]
    payload = chat_payload(args.model, args.max_tokens)
    report: dict[str, Any] = {"layer": "D", "model": args.model, "scenarios": {}}

    if "truncate" in scenarios:
        eprint("[D] scenario stream-truncate ...")
        user = platform.provision("dtrunc", args.credit_micros)
        set_mock_control(args.mock_control_url, args.mock_key, {"abortAfterChunks": 1})
        calls = []
        try:
            for _ in range(3):
                calls.append(await stream_chat(target, "/v1/chat/completions", user.service_token, payload, args.timeout))
        finally:
            set_mock_control(args.mock_control_url, args.mock_key, {"abortAfterChunks": 0})
        if any(call["status"] != 200 or call["done"] for call in calls):
            raise AssertionError(f"truncated streams should finish 200 without [DONE]: {calls}")
        await asyncio.sleep(0.3)
        usage = platform.usage(user, 10)
        truncated = [item for item in usage if item.get("status") == "UPSTREAM_FAILED"]
        if len(truncated) < 3:
            raise AssertionError(f"expected 3 UPSTREAM_FAILED requests after truncation, got: {usage}")
        charged = sum(int(item.get("costMicros") or 0) for item in usage)
        if any(int(item.get("costMicros") or 0) <= 0 for item in truncated[:3]):
            raise AssertionError(f"truncated requests must settle by estimate (>0): {truncated}")
        wallet = platform.verify_wallet_and_ledger(user, user.credit_micros - charged, verify_ledger=True)
        report["scenarios"]["stream-truncate"] = {
            "client_results": [
                {"status": c["status"], "done": c["done"], "bytes": c["bytes"], "total_ms": c["total_ms"]}
                for c in calls
            ],
            "usage": [
                {
                    "status": item.get("status"),
                    "settleStatus": item.get("settleStatus"),
                    "usageSource": item.get("usageSource"),
                    "costMicros": item.get("costMicros"),
                    "errorCode": item.get("errorCode"),
                }
                for item in usage[:3]
            ],
            "chargedMicros": charged,
            "wallet": wallet,
        }

    if "circuit" in scenarios:
        eprint("[D] scenario circuit-breaker ...")
        user = platform.provision("dcirc", args.credit_micros)
        set_mock_control(args.mock_control_url, args.mock_key, {"forceStatus": 500})
        try:
            trip_calls, trip_duration = await run_concurrent(
                target, "/v1/chat/completions", user.service_token, payload, 12, 2, args.timeout
            )
            probe_calls = []
            for _ in range(6):
                probe_calls.append(
                    await stream_chat(target, "/v1/chat/completions", user.service_token, payload, args.timeout)
                )
        finally:
            set_mock_control(args.mock_control_url, args.mock_key, {"forceStatus": 0})
        fast_fail = sum(
            1
            for call in probe_calls
            if call.get("status") in (502, 503) and "上游通道" in (call.get("error_message") or "")
        )
        if fast_fail == 0:
            raise AssertionError(
                f"circuit breaker did not fast-fail while open: {[c.get('error_message') for c in probe_calls]}"
            )
        await asyncio.sleep(args.circuit_wait_seconds)
        # Half-open requires permitted-number-of-calls successes (>=2 in default config) to close again.
        recovery_probes = []
        consecutive_successes = 0
        for _ in range(6):
            started = time.perf_counter()
            probe = await stream_chat(target, "/v1/chat/completions", user.service_token, payload, args.timeout)
            elapsed = round((time.perf_counter() - started) * 1000, 2)
            recovery_probes.append(
                {
                    "status": probe["status"],
                    "done": probe["done"],
                    "error_code": probe.get("error_code"),
                    "total_ms": elapsed,
                    "ttft_ms": probe.get("ttft_ms"),
                }
            )
            if probe["status"] == 200 and probe["done"]:
                consecutive_successes += 1
                if consecutive_successes >= 2:
                    break
            else:
                consecutive_successes = 0
                await asyncio.sleep(1.0)
        if consecutive_successes < 2:
            raise AssertionError(f"circuit breaker did not recover after wait duration: {recovery_probes}")
        successes = sum(1 for p in recovery_probes if p["status"] == 200 and p["done"])
        wallet = platform.verify_wallet_and_ledger(
            user, user.credit_micros - successes * EXPECTED_COST_MICROS, verify_ledger=True
        )
        report["scenarios"]["circuit-breaker"] = {
            "trip": summarize(trip_calls, trip_duration),
            "probes_while_open": [
                {
                    "status": c["status"],
                    "error_code": c.get("error_code"),
                    "error_message": c.get("error_message"),
                    "total_ms": c["total_ms"],
                }
                for c in probe_calls
            ],
            "fast_fail_count": fast_fail,
            "wait_seconds": args.circuit_wait_seconds,
            "recovered": True,
            "recovery_probes": recovery_probes,
            "wallet": wallet,
        }

    if "429" in scenarios:
        eprint("[D] scenario upstream-429 ...")
        user = platform.provision("d429", args.credit_micros)
        set_mock_control(args.mock_control_url, args.mock_key, {"forceStatus": 429})
        try:
            limited = await stream_chat(target, "/v1/chat/completions", user.service_token, payload, args.timeout)
        finally:
            set_mock_control(args.mock_control_url, args.mock_key, {"forceStatus": 0})
        if limited["status"] != 429 or limited.get("error_code") != "RATE_LIMITED":
            raise AssertionError(f"expected one mapped 429 RATE_LIMITED: {limited}")
        wallet_after_error = platform.verify_wallet_and_ledger(
            user, user.credit_micros, verify_ledger=False
        )
        # Restore breaker statistics: 2 failure records (2 attempts) + 3 successes stays below 50%.
        recovery_calls = []
        for _ in range(3):
            recovery_calls.append(
                await stream_chat(target, "/v1/chat/completions", user.service_token, payload, args.timeout)
            )
        if not all(c["status"] == 200 and c["done"] for c in recovery_calls):
            raise AssertionError(f"gateway did not recover after single 429: {recovery_calls}")
        wallet = platform.verify_wallet_and_ledger(
            user, user.credit_micros - 3 * EXPECTED_COST_MICROS, verify_ledger=True
        )
        report["scenarios"]["upstream-429"] = {
            "mapped": {
                "status": limited["status"],
                "error_code": limited.get("error_code"),
                "error_message": limited.get("error_message"),
                "total_ms": limited["total_ms"],
            },
            "wallet_after_error": wallet_after_error,
            "recovery_successes": len(recovery_calls),
            "wallet": wallet,
        }

    if "redis" in scenarios:
        eprint("[D] scenario redis-outage ...")
        user = platform.provision("dredis", args.credit_micros)
        before_usage = len(platform.usage(user, 50))
        stop_cmd = args.redis_stop_cmd
        start_cmd = args.redis_start_cmd
        if not stop_cmd:
            raise RuntimeError("--redis-stop-cmd is required for the redis scenario")
        subprocess.run(stop_cmd, shell=True, check=True)
        await asyncio.sleep(args.redis_down_wait)
        try:
            calls, duration = await run_concurrent(
                target, "/v1/chat/completions", user.service_token, payload, args.redis_requests, 5, args.timeout
            )
        finally:
            if start_cmd:
                subprocess.run(start_cmd, shell=True, check=False)
                await asyncio.sleep(args.redis_down_wait)
        summary = summarize(calls, duration)
        if args.expect_redis_503:
            if summary["status_counts"].get("503") != args.redis_requests:
                raise AssertionError(f"expected all 503 during Redis outage: {summary}")
            if next(iter(summary["error_codes"]), None) != "DEPENDENCY_UNAVAILABLE":
                raise AssertionError(f"expected DEPENDENCY_UNAVAILABLE fail-closed: {summary}")
        after_usage = len(platform.usage(user, 50)) if start_cmd else before_usage
        if args.expect_redis_503 and after_usage != before_usage:
            raise AssertionError("Redis outage must fail closed without creating chat requests")
        wallet = platform.verify_wallet_and_ledger(user, user.credit_micros, verify_ledger=False) if start_cmd else None
        report["scenarios"]["redis-outage"] = {
            "summary": summary,
            "usage_count_before": before_usage,
            "usage_count_after": after_usage,
            "wallet": wallet,
        }
    return report


# --------------------------------------------------------------------------- CLI


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="BookFriend gateway load test (layers A/B/C/D)")
    parser.add_argument("layer", choices=["a", "b", "c", "d"])
    parser.add_argument("--gateway", default=DEFAULT_GATEWAY)
    parser.add_argument("--mock-url", default=DEFAULT_MOCK_URL)
    parser.add_argument("--mock-control-url", default=DEFAULT_MOCK_CONTROL)
    parser.add_argument("--mock-key", default=DEFAULT_MOCK_KEY)
    parser.add_argument("--model", default="bf-mock-1")
    parser.add_argument("--max-tokens", type=int, default=16)
    parser.add_argument("--ops-email", default=DEFAULT_OPS_EMAIL)
    parser.add_argument("--ops-password", default=DEFAULT_OPS_PASSWORD)
    parser.add_argument("--credit-micros", type=int, default=50_000_000)
    parser.add_argument("--concurrency-list", default="500,1000,2000,3000,5000")
    parser.add_argument("--c-concurrency-list", default="500,1000", help="layer C same-wallet concurrency levels")
    parser.add_argument("--concurrency", type=int, default=64)
    parser.add_argument("--users", type=int, default=16, help="reader/service-token pool size for layers A/B")
    parser.add_argument("--channel-capacity", type=int, default=6000, help="ensure ACTIVE channels allow this concurrency")
    parser.add_argument("--requests", type=int, default=1000)
    parser.add_argument("--ttft-ms", type=int, default=100)
    parser.add_argument("--generous-credit-micros", type=int, default=1_000_000)
    parser.add_argument("--non-stream", action="store_true")
    parser.add_argument("--timeout", type=float, default=180.0)
    parser.add_argument("--verify-ledger", action="store_true", default=True)
    parser.add_argument("--no-verify-ledger", dest="verify_ledger", action="store_false")
    parser.add_argument("--scenarios", default="429,truncate,circuit")
    parser.add_argument("--circuit-wait-seconds", type=float, default=11.0)
    parser.add_argument("--redis-requests", type=int, default=10)
    parser.add_argument("--expect-redis-503", action="store_true")
    parser.add_argument("--redis-stop-cmd", help="shell command executed before the Redis-outage wave")
    parser.add_argument("--redis-start-cmd", help="shell command executed after the Redis-outage wave")
    parser.add_argument("--redis-down-wait", type=float, default=1.5)
    parser.add_argument("--output", help="write raw JSON result to this path")
    return parser


def main() -> int:
    args = build_parser().parse_args()
    try:
        if args.layer == "a":
            result = asyncio.run(layer_a(args))
        elif args.layer == "b":
            result = asyncio.run(layer_b(args))
        elif args.layer == "c":
            result = asyncio.run(layer_c(args))
        else:
            result = asyncio.run(layer_d(args))
    except AssertionError as failure:
        eprint(f"LOADTEST ASSERTION FAILED: {failure}")
        return 2
    text = json.dumps(result, ensure_ascii=False, indent=2, sort_keys=False)
    print(text)
    if args.output:
        with open(args.output, "w", encoding="utf-8") as handle:
            handle.write(text + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
