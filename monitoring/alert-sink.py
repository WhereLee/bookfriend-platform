#!/usr/bin/env python3
"""Bookfriend 告警演练桩（仅演练使用，不属于生产链路）。

同时扮演两个角色，便于本地/隔离 Compose 做端到端演练：
1. webhook sink：接收 Alertmanager POST /alerts，记录收到的 payload 与本地接收时间（用于计算通知延迟）；
2. 合成指标源：GET /metrics 暴露可由演练脚本注入的 gauge/counter 序列，供 Prometheus 抓取并触发真实告警规则。

端点：
  GET  /healthz   健康检查与当前状态摘要
  GET  /metrics   Prometheus 文本格式指标
  POST /alerts    Alertmanager webhook 接收（记录 payload）
  POST /inject    注入指标：metric=<name>&value=<float>[&labels=k=v,k2=v2]（表单或 JSON）
  POST /reset     清空已记录的 webhook 事件与注入状态（便于重复演练）
  GET  /events    返回已记录的 webhook 事件（含 received_at 等）与当前指标，供演练脚本校验/取证

只依赖 Python 标准库；不记录任何密钥（本桩不接收密钥）。
"""

from __future__ import annotations

import argparse
import json
import math
import re
import sys
import threading
import time
import urllib.parse
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

METRIC_NAME = re.compile(r"^[a-zA-Z_:][a-zA-Z0-9_:]*$")
LABEL_NAME = re.compile(r"^[a-zA-Z_][a-zA-Z0-9_]*$")
MAX_BODY_BYTES = 2 * 1024 * 1024
MAX_METRICS = 200
MAX_LABELS = 16

lock = threading.Lock()
webhook_events: list[dict] = []
injections: list[dict] = []
metrics: dict[tuple[str, tuple[tuple[str, str], ...]], float] = {}


def utc_iso(ts: float) -> str:
    return datetime.fromtimestamp(ts, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def parse_labels(raw: str) -> tuple[tuple[str, str], ...]:
    raw = (raw or "").strip()
    if not raw:
        return ()
    if raw.startswith("{"):
        try:
            decoded = json.loads(raw)
        except json.JSONDecodeError as error:
            raise ValueError(f"invalid labels JSON: {error}") from error
        if not isinstance(decoded, dict):
            raise ValueError("labels JSON must be an object")
        pairs = [(str(k), str(v)) for k, v in decoded.items()]
    else:
        pairs = []
        for item in raw.split(","):
            item = item.strip()
            if not item:
                continue
            if "=" not in item:
                raise ValueError(f"invalid label pair: {item!r} (expected k=v)")
            key, value = item.split("=", 1)
            pairs.append((key.strip(), value.strip()))
    if len(pairs) > MAX_LABELS:
        raise ValueError(f"too many labels (max {MAX_LABELS})")
    for key, value in pairs:
        if not LABEL_NAME.match(key):
            raise ValueError(f"invalid label name: {key!r}")
        if any(ch in value for ch in ('"', "\\", "\n", "\r")):
            raise ValueError(f"label value for {key!r} contains unsupported characters")
    return tuple(sorted(pairs))


def label_key(metric: str, labels: tuple[tuple[str, str], ...]) -> tuple[str, tuple[tuple[str, str], ...]]:
    return (metric, labels)


def format_series_key(metric: str, labels: tuple[tuple[str, str], ...]) -> str:
    if not labels:
        return metric
    joined = ",".join(f'{key}="{value}"' for key, value in labels)
    return f"{metric}{{{joined}}}"


def render_metrics() -> str:
    lines = [
        "# HELP alert_drill_stub_up Bookfriend alerting drill stub is up.",
        "# TYPE alert_drill_stub_up gauge",
        "alert_drill_stub_up 1",
    ]
    with lock:
        items = sorted(metrics.items(), key=lambda kv: (kv[0][0], kv[0][1]))
        for (metric, labels), value in items:
            if math.isfinite(value) and value == int(value):
                rendered = str(int(value))
            else:
                rendered = repr(value)
            lines.append(f"{format_series_key(metric, labels)} {rendered}")
    return "\n".join(lines) + "\n"


def current_state() -> dict:
    with lock:
        return {
            "received_at": time.time(),
            "webhook_events": [dict(event) for event in webhook_events],
            "injections": [dict(item) for item in injections],
            "metrics": [
                {"metric": metric, "labels": dict(labels), "value": value}
                for (metric, labels), value in sorted(metrics.items(),
                                                      key=lambda kv: (kv[0][0], kv[0][1]))
            ],
        }


class Handler(BaseHTTPRequestHandler):
    server_version = "BookfriendAlertSink/1.0"

    def log_message(self, fmt: str, *args) -> None:  # noqa: A003 - 标准库签名
        sys.stderr.write(f"[alert-sink] {self.address_string()} - {fmt % args}\n")

    def _send(self, status: int, body: bytes, content_type: str) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _send_json(self, status: int, payload: dict) -> None:
        self._send(status, json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                   "application/json; charset=utf-8")

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length") or "0")
        if length < 0 or length > MAX_BODY_BYTES:
            raise ValueError(f"request body too large (max {MAX_BODY_BYTES} bytes)")
        return self.rfile.read(length) if length else b""

    def do_GET(self) -> None:  # noqa: N802 - 标准库命名
        parsed = urllib.parse.urlsplit(self.path)
        if parsed.path == "/healthz":
            state = current_state()
            self._send_json(200, {
                "status": "ok",
                "webhook_events": len(state["webhook_events"]),
                "metrics": len(state["metrics"]),
            })
            return
        if parsed.path == "/metrics":
            self._send(200, render_metrics().encode("utf-8"),
                       "text/plain; version=0.0.4; charset=utf-8")
            return
        if parsed.path == "/events":
            self._send_json(200, current_state())
            return
        if parsed.path == "/":
            self._send_json(200, {
                "service": "bookfriend-alert-sink",
                "purpose": "alert drill only (webhook sink + synthetic metrics target)",
                "endpoints": ["/healthz", "/metrics", "/alerts", "/inject", "/reset", "/events"],
            })
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self) -> None:  # noqa: N802 - 标准库命名
        parsed = urllib.parse.urlsplit(self.path)
        try:
            body = self._read_body()
            if parsed.path == "/alerts":
                self.handle_alert(body)
            elif parsed.path == "/inject":
                self.handle_inject(parsed.query, body)
            elif parsed.path == "/reset":
                self.handle_reset()
            else:
                self._send_json(404, {"error": "not found"})
        except ValueError as error:
            self._send_json(400, {"error": str(error)})
        except Exception as error:  # noqa: BLE001 - 演练桩需返回明确错误
            self._send_json(500, {"error": f"{type(error).__name__}: {error}"})

    def handle_alert(self, body: bytes) -> None:
        received_at = time.time()
        try:
            payload = json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise ValueError(f"invalid Alertmanager webhook JSON: {error}") from error
        if not isinstance(payload, dict):
            raise ValueError("webhook payload must be a JSON object")
        alerts = payload.get("alerts")
        if not isinstance(alerts, list):
            raise ValueError("webhook payload missing alerts[]")
        with lock:
            sequence = len(webhook_events) + 1
            event = {
                "sequence": sequence,
                "received_at": received_at,
                "received_at_iso": utc_iso(received_at),
                "receiver": payload.get("receiver"),
                "status": payload.get("status"),
                "alerts": [
                    {
                        "status": alert.get("status"),
                        "labels": alert.get("labels") or {},
                        "annotations": alert.get("annotations") or {},
                        "startsAt": alert.get("startsAt"),
                        "endsAt": alert.get("endsAt"),
                        "generatorURL": alert.get("generatorURL"),
                        "fingerprint": alert.get("fingerprint"),
                    }
                    for alert in alerts
                    if isinstance(alert, dict)
                ],
                "groupLabels": payload.get("groupLabels") or {},
                "commonLabels": payload.get("commonLabels") or {},
                "commonAnnotations": payload.get("commonAnnotations") or {},
                "externalURL": payload.get("externalURL"),
                "version": payload.get("version"),
                "groupKey": payload.get("groupKey"),
                "payload": payload,
            }
            webhook_events.append(event)
        names = ",".join(
            sorted({(alert.get("labels") or {}).get("alertname", "?") for alert in event["alerts"]})
        )
        sys.stderr.write(
            f"[alert-sink] webhook seq={sequence} status={event['status']} "
            f"receiver={event['receiver']} alerts=[{names}]\n"
        )
        self._send_json(200, {"received": True, "sequence": sequence,
                              "received_at": received_at, "received_at_iso": event["received_at_iso"]})

    def handle_inject(self, query: str, body: bytes) -> None:
        fields: dict[str, str] = {}
        if body:
            content_type = (self.headers.get("Content-Type") or "").lower()
            text = body.decode("utf-8")
            if "application/json" in content_type or text.lstrip().startswith("{"):
                try:
                    decoded = json.loads(text)
                except json.JSONDecodeError as error:
                    raise ValueError(f"invalid inject JSON: {error}") from error
                if not isinstance(decoded, dict):
                    raise ValueError("inject JSON must be an object")
                fields = {str(k): str(v) for k, v in decoded.items() if k != "labels"}
                if "labels" in decoded:
                    fields["labels"] = json.dumps(decoded["labels"])
            else:
                fields = {k: v[-1] for k, v in urllib.parse.parse_qs(text, keep_blank_values=True).items()}
        for key, values in urllib.parse.parse_qs(query, keep_blank_values=True).items():
            if key not in fields:
                fields[key] = values[-1]
        metric = fields.get("metric", "").strip()
        if not METRIC_NAME.match(metric):
            raise ValueError("metric is required and must be a valid Prometheus metric name")
        raw_value = fields.get("value", "0").strip()
        try:
            value = float(raw_value)
        except ValueError as error:
            raise ValueError(f"value must be numeric: {raw_value!r}") from error
        if not math.isfinite(value):
            raise ValueError("value must be finite")
        labels = parse_labels(fields.get("labels", ""))
        injected_at = time.time()
        with lock:
            if len(metrics) >= MAX_METRICS and label_key(metric, labels) not in metrics:
                raise ValueError(f"too many metrics (max {MAX_METRICS})")
            metrics[label_key(metric, labels)] = value
            injections.append({
                "injected_at": injected_at,
                "injected_at_iso": utc_iso(injected_at),
                "metric": metric,
                "labels": dict(labels),
                "value": value,
            })
        self._send_json(200, {
            "ok": True,
            "series": format_series_key(metric, labels),
            "value": value,
            "injected_at": injected_at,
            "injected_at_iso": utc_iso(injected_at),
        })

    def handle_reset(self) -> None:
        reset_at = time.time()
        with lock:
            webhook_events.clear()
            injections.clear()
            metrics.clear()
        self._send_json(200, {"ok": True, "reset_at": reset_at, "reset_at_iso": utc_iso(reset_at)})


def main() -> int:
    parser = argparse.ArgumentParser(description="Bookfriend alert drill stub (webhook sink + metrics source)")
    parser.add_argument("--bind", default="127.0.0.1", help="listen address (default 127.0.0.1)")
    parser.add_argument("--port", type=int, default=9099, help="listen port (default 9099)")
    args = parser.parse_args()
    server = ThreadingHTTPServer((args.bind, args.port), Handler)
    server.daemon_threads = True
    sys.stderr.write(f"[alert-sink] listening on http://{args.bind}:{args.port} (drill only)\n")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
